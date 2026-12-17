package tw.nekomimi.nekogram.settings;

import android.telephony.PhoneNumberUtils;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.AuthTokensHelper;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SRPHelper;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.TwoStepVerificationActivity;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import tw.nekomimi.nekogram.BackButtonMenuRecent;
import tw.nekomimi.nekogram.NekoXConfig;
import tw.nekomimi.nekogram.helpers.PasscodeHelper;

/**
 * Add-Account (login) MCP tools (velo40): login_start, login_code,
 * login_password, login_signup, login_resend, login_status,
 * login_cancel.
 *
 * This reuses the app's own login machinery exactly as LoginActivity
 * does: a free slot from the account table (limit
 * {@link UserConfig#MAX_ACCOUNT_COUNT}), auth.sendCode with the app's
 * api_id/api_hash on that slot's ConnectionsManager, auth.signIn with
 * the phone_code_hash, account.getPassword + SRP auth.checkPassword
 * for two-step verification, auth.signUp for a brand-new number, and
 * the same onAuthSuccess bookkeeping (clearConfig, setCurrentUser,
 * saveConfig, storage cleanup, SharedConfig.activeAccounts) so the
 * new account is a normal logged-in account that survives restart.
 *
 * Safety locks (enforced here, in code):
 * 1. login_start requires confirm=true and an explicit phone number
 *    in the call itself. Nothing is guessed.
 * 2. The login code and the two-step password are accepted ONLY as
 *    tool arguments from the MCP caller. They are never read from
 *    any chat (including the Telegram service chat 777000), never
 *    logged, and never echoed back in any result or error.
 * 3. One login flow at a time. A flow expires after 10 minutes
 *    (extended by each successful step) and can be cancelled with
 *    login_cancel, which also sends auth.cancelCode.
 * 4. The phone's selected account is NOT switched unless
 *    switch_to_account=true was passed to login_start.
 * 5. Existing sessions are never touched: login runs on a free slot
 *    only, a number that is already logged in is refused with its
 *    slot, and a slot whose saved config still holds a user is
 *    skipped, never wiped.
 * 6. Success is verified (slot activated, user id matches,
 *    activeAccounts contains the slot) before it is reported.
 *    Telegram errors are returned verbatim with a structured code
 *    (phone_code_invalid, phone_code_expired, flood_wait with
 *    flood_wait_seconds, session_password_needed,
 *    phone_number_banned, ...).
 */
public class VeloLogin {

    private VeloLogin() {
    }

    private static final long FLOW_TTL_MS = 10 * 60 * 1000L;
    private static final int REQUEST_TIMEOUT_SECONDS = 25;

    private static final String STATE_IDLE = "idle";
    private static final String STATE_AWAITING_CODE = "awaiting_code";
    private static final String STATE_AWAITING_PASSWORD =
            "awaiting_password";
    private static final String STATE_AWAITING_SIGNUP =
            "awaiting_signup";
    private static final String STATE_DONE = "done";

    /** The single in-progress login flow, or null. Guarded by LOCK. */
    private static Flow flow;
    /** Last finished flow summary for login_status. Guarded by LOCK. */
    private static JSONObject lastResult;
    private static final Object LOCK = new Object();

    private static class Flow {
        int slot;
        String phone;
        String state;
        String phoneCodeHash;
        String codeType;
        int codeLength;
        String nextType;
        int resendTimeoutSeconds;
        String emailPattern;
        String codeBeginning;
        String fragmentUrl;
        String passwordHint;
        boolean passwordHasRecovery;
        TL_account.Password password;
        TLRPC.TL_help_termsOfService terms;
        String firstName;
        String lastName;
        boolean switchToAccount;
        int selectedAccountBefore;
        long expiresAtMs;
        int codeAttempts;
    }

    public static boolean isLoginTool(String name) {
        switch (name == null ? "" : name) {
            case "login_start":
            case "login_code":
            case "login_password":
            case "login_signup":
            case "login_resend":
            case "login_status":
            case "login_cancel":
                return true;
            default:
                return false;
        }
    }

    /** Executes one login tool; returns {ok:true,...} or a structured
     *  {ok:false,error,code,...}. Never throws, never echoes secrets. */
    public static JSONObject call(String name, JSONObject args) {
        synchronized (LOCK) {
            try {
                if (args == null) {
                    args = new JSONObject();
                }
                expireIfNeeded();
                switch (name) {
                    case "login_start":
                        return start(args);
                    case "login_code":
                        return code(args);
                    case "login_password":
                        return password(args);
                    case "login_signup":
                        return signup(args);
                    case "login_resend":
                        return resend();
                    case "login_status":
                        return status();
                    case "login_cancel":
                        return cancel();
                    default:
                        return error("unknown_tool",
                                "unknown login tool: " + name);
                }
            } catch (Throwable t) {
                // Messages built here never contain the code/password.
                String message = t.getMessage() == null
                        ? "login failed" : t.getMessage();
                return error("telegram_error", message);
            }
        }
    }

    // ------------------------------------------------------------------
    // login_start
    // ------------------------------------------------------------------

    private static JSONObject start(JSONObject args) throws Exception {
        if (!args.optBoolean("confirm", false)) {
            return error("safety_refused",
                    "login_start refused: confirm=true is required. "
                            + "Retry with confirm=true only when the "
                            + "user explicitly gave this exact phone "
                            + "number to log in.");
        }
        String phone = normalizePhone(args.optString("phone", ""));
        if (phone == null) {
            return error("invalid_arguments",
                    "login_start: \"phone\" must be an explicit phone "
                            + "number with country code (digits, "
                            + "optional leading +), 7-15 digits.");
        }
        if (flow != null) {
            JSONObject out = error("login_in_progress",
                    "a login flow is already in progress for phone "
                            + flow.phone + " (state " + flow.state
                            + "). Finish it, or login_cancel first; "
                            + "only one login flow runs at a time.");
            out.put("state", flow.state);
            out.put("phone", flow.phone);
            out.put("account", flow.slot);
            return out;
        }
        int existing = slotOfPhone(phone);
        if (existing >= 0) {
            JSONObject out = error("already_logged_in",
                    "phone " + phone + " is already logged in as "
                            + "account slot " + existing
                            + "; nothing was sent. Use switch_account "
                            + "or pass account=" + existing
                            + " to other tools.");
            out.put("account", existing);
            out.put("phone", phone);
            return out;
        }
        int loggedIn = UserConfig.getActivatedAccountsCount();
        if (loggedIn >= UserConfig.MAX_ACCOUNT_COUNT) {
            JSONObject out = error("account_limit_reached",
                    "account limit reached: " + loggedIn + "/"
                            + UserConfig.MAX_ACCOUNT_COUNT
                            + " accounts logged in; no free slot.");
            out.put("logged_in_accounts", loggedIn);
            out.put("account_slots_total",
                    UserConfig.MAX_ACCOUNT_COUNT);
            return out;
        }
        int slot = freeSlot();
        if (slot < 0) {
            return error("account_limit_reached",
                    "no free account slot (limit "
                            + UserConfig.MAX_ACCOUNT_COUNT + ").");
        }

        Flow f = new Flow();
        f.slot = slot;
        f.phone = phone;
        f.state = STATE_AWAITING_CODE;
        f.firstName = trimOrNull(args.optString("first_name", ""));
        f.lastName = trimOrNull(args.optString("last_name", ""));
        f.switchToAccount = args.optBoolean("switch_to_account", false);
        f.selectedAccountBefore = UserConfig.selectedAccount;
        f.expiresAtMs = System.currentTimeMillis() + FLOW_TTL_MS;

        // Same preparation as the in-app Add Account flow: load the
        // (empty) slot so its config can be saved later, and reset
        // its connection state before auth.sendCode.
        ApplicationLoader.ensureAccountLoaded(slot);
        ConnectionsManager.getInstance(slot).cleanup(false);

        TLRPC.TL_codeSettings settings = new TLRPC.TL_codeSettings();
        // The agent cannot answer flash/missed calls or Firebase
        // checks; the code must arrive as a Telegram app message or
        // SMS/call code the user can read and hand over. This matches
        // the app, which disables app_hash and firebase login.
        settings.allow_flashcall = false;
        settings.allow_missed_call = false;
        settings.allow_app_hash = false;
        settings.allow_firebase = false;
        // Future-auth tokens, exactly like LoginActivity: a number
        // logged out before may log straight back in
        // (auth.sentCodeSuccess) without a code.
        ArrayList<TLRPC.TL_auth_authorization> loginTokens =
                AuthTokensHelper.getSavedLogInTokens();
        if (loginTokens != null) {
            for (int i = 0; i < loginTokens.size(); i++) {
                if (loginTokens.get(i).future_auth_token == null) {
                    continue;
                }
                if (settings.logout_tokens == null) {
                    settings.logout_tokens = new ArrayList<>();
                }
                settings.logout_tokens.add(
                        loginTokens.get(i).future_auth_token);
                if (settings.logout_tokens.size() >= 20) {
                    break;
                }
            }
        }
        ArrayList<TLRPC.TL_auth_loggedOut> tokens =
                AuthTokensHelper.getSavedLogOutTokens();
        if (tokens != null) {
            for (int i = 0; i < tokens.size(); i++) {
                if (settings.logout_tokens == null) {
                    settings.logout_tokens = new ArrayList<>();
                }
                settings.logout_tokens.add(
                        tokens.get(i).future_auth_token);
                if (settings.logout_tokens.size() >= 20) {
                    break;
                }
            }
            AuthTokensHelper.saveLogOutTokens(tokens);
        }
        if (settings.logout_tokens != null
                && !settings.logout_tokens.isEmpty()) {
            settings.flags |= 64;
        }

        TLRPC.TL_auth_sendCode req = new TLRPC.TL_auth_sendCode();
        req.api_id = NekoXConfig.currentAppId();
        req.api_hash = NekoXConfig.currentAppHash();
        req.phone_number = phone;
        req.settings = settings;
        Sync result = sendSync(slot, req,
                ConnectionsManager.RequestFlagFailOnServerErrors
                        | ConnectionsManager.RequestFlagWithoutLogin
                        | ConnectionsManager.RequestFlagTryDifferentDc
                        | ConnectionsManager.RequestFlagEnableUnauthorized);
        if (result.error != null) {
            return telegramError(result.error, null);
        }
        flow = f;
        return handleSentCode(f, result.response, false);
    }

    // ------------------------------------------------------------------
    // login_code
    // ------------------------------------------------------------------

    private static JSONObject code(JSONObject args) throws Exception {
        JSONObject wrong = requireState(STATE_AWAITING_CODE,
                "login_code");
        if (wrong != null) {
            return wrong;
        }
        String code = args.optString("code", "").trim();
        if (code.isEmpty()) {
            return error("invalid_arguments",
                    "login_code: \"code\" is required (the code the "
                            + "user gave you; it is never read from "
                            + "any chat).");
        }
        Flow f = flow;
        f.codeAttempts++;
        TLRPC.TL_auth_signIn req = new TLRPC.TL_auth_signIn();
        req.phone_number = f.phone;
        req.phone_code_hash = f.phoneCodeHash;
        if ("email".equals(f.codeType)) {
            TLRPC.TL_emailVerificationCode verification =
                    new TLRPC.TL_emailVerificationCode();
            verification.code = code;
            req.email_verification = verification;
            req.flags |= 2;
        } else {
            req.phone_code = code;
            req.flags |= 1;
        }
        Sync result = sendSync(f.slot, req,
                ConnectionsManager.RequestFlagFailOnServerErrors
                        | ConnectionsManager.RequestFlagWithoutLogin);
        if (result.error != null) {
            if (result.error.contains("SESSION_PASSWORD_NEEDED")) {
                return beginPasswordStage(f);
            }
            return telegramError(result.error, f);
        }
        return handleAuthorization(f, result.response, false);
    }

    // ------------------------------------------------------------------
    // login_password (two-step verification, SRP)
    // ------------------------------------------------------------------

    private static JSONObject beginPasswordStage(Flow f)
            throws Exception {
        Sync result = sendSync(f.slot, new TL_account.getPassword(),
                ConnectionsManager.RequestFlagFailOnServerErrors
                        | ConnectionsManager.RequestFlagWithoutLogin);
        if (result.error != null) {
            return telegramError(result.error, f);
        }
        TL_account.Password password =
                (TL_account.Password) result.response;
        if (!TwoStepVerificationActivity.canHandleCurrentPassword(
                password, true)) {
            flow = null;
            return error("password_unsupported",
                    "this account's two-step password uses an "
                            + "algorithm this app version cannot "
                            + "handle; log in once in the app UI. "
                            + "The login flow was cleared.");
        }
        f.password = password;
        f.passwordHint = password.hint;
        f.passwordHasRecovery = password.has_recovery;
        f.state = STATE_AWAITING_PASSWORD;
        f.expiresAtMs = System.currentTimeMillis() + FLOW_TTL_MS;
        JSONObject out = baseOk(f);
        out.put("state", STATE_AWAITING_PASSWORD);
        out.put("code", "session_password_needed");
        out.put("password_hint",
                f.passwordHint == null ? "" : f.passwordHint);
        out.put("has_recovery", f.passwordHasRecovery);
        out.put("next", "ask the user for the account's two-step "
                + "verification password, then call "
                + "login_password{password}. The password is only "
                + "ever taken from that argument.");
        return out;
    }

    private static JSONObject password(JSONObject args)
            throws Exception {
        JSONObject wrong = requireState(STATE_AWAITING_PASSWORD,
                "login_password");
        if (wrong != null) {
            return wrong;
        }
        String password = args.optString("password", "");
        if (password.isEmpty()) {
            return error("invalid_arguments",
                    "login_password: \"password\" is required (the "
                            + "two-step password the user gave you).");
        }
        Flow f = flow;
        // SRP exactly as LoginActivity's password view: getX on a
        // background thread (PBKDF2), startCheck, auth.checkPassword.
        // One SRP_ID_INVALID retry with a fresh getPassword, as the
        // app does.
        for (int attempt = 0; attempt < 2; attempt++) {
            TLRPC.PasswordKdfAlgo algo = f.password.current_algo;
            if (!(algo instanceof TLRPC
                    .TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow)) {
                flow = null;
                return error("password_unsupported",
                        "unsupported two-step password algorithm; "
                                + "log in once in the app UI. The "
                                + "login flow was cleared.");
            }
            TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow
                    kdf = (TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow) algo;
            byte[] xBytes = SRPHelper.getX(
                    AndroidUtilities.getStringBytes(password), kdf);
            TLRPC.TL_inputCheckPasswordSRP check = SRPHelper.startCheck(
                    xBytes, f.password.srp_id, f.password.srp_B, kdf);
            if (check == null) {
                return telegramError("PASSWORD_HASH_INVALID", f);
            }
            TLRPC.TL_auth_checkPassword req =
                    new TLRPC.TL_auth_checkPassword();
            req.password = check;
            Sync result = sendSync(f.slot, req,
                    ConnectionsManager.RequestFlagFailOnServerErrors
                            | ConnectionsManager.RequestFlagWithoutLogin);
            if (result.error == null) {
                return handleAuthorization(f, result.response, false);
            }
            if ("SRP_ID_INVALID".equals(result.error) && attempt == 0) {
                Sync fresh = sendSync(f.slot,
                        new TL_account.getPassword(),
                        ConnectionsManager.RequestFlagWithoutLogin);
                if (fresh.error == null
                        && fresh.response instanceof TL_account.Password) {
                    f.password = (TL_account.Password) fresh.response;
                    continue;
                }
            }
            return telegramError(result.error, f);
        }
        return error("telegram_error", "password check failed");
    }

    // ------------------------------------------------------------------
    // login_signup (brand-new number)
    // ------------------------------------------------------------------

    private static JSONObject signup(JSONObject args) throws Exception {
        JSONObject wrong = requireState(STATE_AWAITING_SIGNUP,
                "login_signup");
        if (wrong != null) {
            return wrong;
        }
        Flow f = flow;
        String firstName = trimOrNull(args.optString("first_name", ""));
        if (firstName == null) {
            firstName = f.firstName;
        }
        String lastName = trimOrNull(args.optString("last_name", ""));
        if (lastName == null) {
            lastName = f.lastName;
        }
        if (firstName == null) {
            JSONObject out = error("invalid_arguments",
                    "login_signup: \"first_name\" is required for a "
                            + "new account. Ask the user what name "
                            + "the new account should have; never "
                            + "invent one.");
            out.put("state", STATE_AWAITING_SIGNUP);
            return out;
        }
        if (f.terms != null && f.terms.popup
                && !args.optBoolean("accept_terms", false)) {
            JSONObject out = error("terms_acceptance_required",
                    "Telegram requires accepting its Terms of "
                            + "Service for this new account. Show "
                            + "terms_text to the user and retry "
                            + "login_signup with accept_terms=true "
                            + "only with their explicit consent.");
            out.put("state", STATE_AWAITING_SIGNUP);
            out.put("terms_text",
                    f.terms.text == null ? "" : f.terms.text);
            if (f.terms.min_age_confirm > 0) {
                out.put("min_age_confirm", f.terms.min_age_confirm);
            }
            return out;
        }
        TLRPC.TL_auth_signUp req = new TLRPC.TL_auth_signUp();
        req.phone_number = f.phone;
        req.phone_code_hash =
                f.phoneCodeHash == null ? "" : f.phoneCodeHash;
        req.first_name = firstName;
        req.last_name = lastName == null ? "" : lastName;
        Sync result = sendSync(f.slot, req,
                ConnectionsManager.RequestFlagFailOnServerErrors
                        | ConnectionsManager.RequestFlagWithoutLogin);
        if (result.error != null) {
            return telegramError(result.error, f);
        }
        return handleAuthorization(f, result.response, true);
    }

    // ------------------------------------------------------------------
    // login_resend / login_status / login_cancel
    // ------------------------------------------------------------------

    private static JSONObject resend() throws Exception {
        JSONObject wrong = requireState(STATE_AWAITING_CODE,
                "login_resend");
        if (wrong != null) {
            return wrong;
        }
        Flow f = flow;
        TLRPC.TL_auth_resendCode req = new TLRPC.TL_auth_resendCode();
        req.phone_number = f.phone;
        req.phone_code_hash = f.phoneCodeHash;
        Sync result = sendSync(f.slot, req,
                ConnectionsManager.RequestFlagFailOnServerErrors
                        | ConnectionsManager.RequestFlagWithoutLogin);
        if (result.error != null) {
            return telegramError(result.error, f);
        }
        f.expiresAtMs = System.currentTimeMillis() + FLOW_TTL_MS;
        return handleSentCode(f, result.response, true);
    }

    private static JSONObject status() throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("logged_in_accounts",
                UserConfig.getActivatedAccountsCount());
        out.put("account_slots_total", UserConfig.MAX_ACCOUNT_COUNT);
        out.put("selected_account", UserConfig.selectedAccount);
        if (flow == null) {
            out.put("state", STATE_IDLE);
            if (lastResult != null) {
                out.put("last_result", lastResult);
            }
            return out;
        }
        out.put("state", flow.state);
        out.put("phone", flow.phone);
        out.put("account", flow.slot);
        out.put("expires_in_seconds", Math.max(0,
                (flow.expiresAtMs - System.currentTimeMillis()) / 1000));
        if (STATE_AWAITING_CODE.equals(flow.state)) {
            putCodeInfo(out, flow);
            out.put("code_attempts", flow.codeAttempts);
        }
        if (STATE_AWAITING_PASSWORD.equals(flow.state)) {
            out.put("password_hint",
                    flow.passwordHint == null ? "" : flow.passwordHint);
            out.put("has_recovery", flow.passwordHasRecovery);
        }
        if (STATE_AWAITING_SIGNUP.equals(flow.state)
                && flow.terms != null) {
            out.put("terms_popup", flow.terms.popup);
        }
        return out;
    }

    private static JSONObject cancel() throws Exception {
        if (flow == null) {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("state", STATE_IDLE);
            out.put("cancelled", false);
            out.put("note", "no login flow was in progress");
            return out;
        }
        Flow f = flow;
        flow = null;
        cancelCodeOnServer(f);
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("state", STATE_IDLE);
        out.put("cancelled", true);
        out.put("phone", f.phone);
        out.put("account", f.slot);
        out.put("note", "login flow cancelled; no account was added "
                + "and the selected account was not changed");
        rememberLast(out);
        return out;
    }

    // ------------------------------------------------------------------
    // Response handling
    // ------------------------------------------------------------------

    /** auth.sendCode / auth.resendCode response. */
    private static JSONObject handleSentCode(Flow f, TLObject response,
                                             boolean isResend)
            throws Exception {
        if (response instanceof TLRPC.TL_auth_sentCodeSuccess) {
            TLRPC.auth_Authorization auth =
                    ((TLRPC.TL_auth_sentCodeSuccess) response)
                            .authorization;
            return handleAuthorization(f, auth, false);
        }
        if (response instanceof TLRPC.TL_auth_sentCodePaymentRequired) {
            TLRPC.TL_auth_sentCodePaymentRequired pay =
                    (TLRPC.TL_auth_sentCodePaymentRequired) response;
            f.phoneCodeHash = pay.phone_code_hash;
            JSONObject out = error("payment_required",
                    "Telegram requires a paid SMS verification for "
                            + "this number (store product "
                            + pay.store_product + "); it cannot be "
                            + "completed over MCP. The user can pay "
                            + "in the app UI, or login_cancel.");
            out.put("state", f.state);
            out.put("phone", f.phone);
            out.put("account", f.slot);
            out.put("store_product", pay.store_product);
            out.put("support_email_address",
                    pay.support_email_address);
            out.put("premium_days", pay.premium_days);
            out.put("amount", pay.amount);
            out.put("currency", pay.currency);
            return out;
        }
        if (!(response instanceof TLRPC.auth_SentCode)) {
            flow = null;
            return error("telegram_error",
                    "unexpected auth.sendCode response: "
                            + (response == null ? "null"
                            : response.getClass().getSimpleName()));
        }
        TLRPC.auth_SentCode sent = (TLRPC.auth_SentCode) response;
        f.phoneCodeHash = sent.phone_code_hash;
        f.codeType = codeTypeName(sent.type);
        f.codeLength = sent.type == null ? 0 : sent.type.length;
        f.nextType = nextTypeName(sent.next_type);
        f.resendTimeoutSeconds = sent.timeout;
        f.emailPattern = sent.type == null ? null
                : sent.type.email_pattern;
        f.codeBeginning = sent.type == null ? null
                : sent.type.beginning;
        f.fragmentUrl = sent.type == null ? null : sent.type.url;
        if ("email_setup_required".equals(f.codeType)) {
            flow = null;
            JSONObject out = error("email_setup_required",
                    "Telegram requires setting up a login email for "
                            + "this number before a code can be sent; "
                            + "that step must be done once in the app "
                            + "UI (Add Account). No code was sent and "
                            + "the login flow was cleared.");
            out.put("phone", f.phone);
            return out;
        }
        f.state = STATE_AWAITING_CODE;
        JSONObject out = baseOk(f);
        out.put("state", STATE_AWAITING_CODE);
        out.put("resent", isResend);
        putCodeInfo(out, f);
        out.put("next", "ask the user for the login code and call "
                + "login_code{code}. The code is only ever taken "
                + "from that argument, never read from any chat. "
                + "login_resend asks Telegram for another code"
                + (f.resendTimeoutSeconds > 0
                        ? " (after ~" + f.resendTimeoutSeconds
                                + "s)" : "")
                + "; login_cancel aborts.");
        return out;
    }

    /** auth.signIn / auth.checkPassword / auth.signUp response, or
     *  the authorization inside auth.sentCodeSuccess. */
    private static JSONObject handleAuthorization(Flow f,
                                                  TLObject response,
                                                  boolean afterSignup)
            throws Exception {
        if (response instanceof TLRPC
                .TL_auth_authorizationSignUpRequired) {
            TLRPC.TL_auth_authorizationSignUpRequired required =
                    (TLRPC.TL_auth_authorizationSignUpRequired) response;
            f.terms = required.terms_of_service;
            f.state = STATE_AWAITING_SIGNUP;
            f.expiresAtMs = System.currentTimeMillis() + FLOW_TTL_MS;
            if (f.firstName != null
                    && (f.terms == null || !f.terms.popup)) {
                // The user already supplied the name at login_start
                // and no terms popup blocks it: create the account
                // in the same call.
                JSONObject args = new JSONObject();
                args.put("first_name", f.firstName);
                if (f.lastName != null) {
                    args.put("last_name", f.lastName);
                }
                return signup(args);
            }
            JSONObject out = baseOk(f);
            out.put("state", STATE_AWAITING_SIGNUP);
            out.put("code", "signup_required");
            if (f.terms != null) {
                out.put("terms_popup", f.terms.popup);
                out.put("terms_text",
                        f.terms.text == null ? "" : f.terms.text);
                if (f.terms.min_age_confirm > 0) {
                    out.put("min_age_confirm",
                            f.terms.min_age_confirm);
                }
            }
            out.put("next", "this number has no Telegram account "
                    + "yet. Ask the user what first/last name the "
                    + "new account should have (never invent one)"
                    + (f.terms != null && f.terms.popup
                            ? ", show them terms_text, and call "
                                    + "login_signup{first_name, "
                                    + "last_name, accept_terms:true} "
                                    + "only with their consent"
                            : " and call login_signup{first_name, "
                                    + "last_name}")
                    + ".");
            return out;
        }
        if (!(response instanceof TLRPC.TL_auth_authorization)) {
            return error("telegram_error",
                    "unexpected authorization response: "
                            + (response == null ? "null"
                            : response.getClass().getSimpleName()));
        }
        TLRPC.TL_auth_authorization auth =
                (TLRPC.TL_auth_authorization) response;
        return finishLogin(f, auth, afterSignup);
    }

    /**
     * LoginActivity.onAuthSuccess + needFinishActivity bookkeeping,
     * minus UI navigation: the account becomes a normal logged-in
     * account in its slot. The selected account is switched only
     * when switch_to_account=true was given at login_start.
     */
    private static JSONObject finishLogin(Flow f,
                                          TLRPC.TL_auth_authorization auth,
                                          boolean afterSignup)
            throws Exception {
        final int slot = f.slot;
        final TLRPC.User user = auth.user;
        final AtomicReference<Throwable> failure =
                new AtomicReference<>();
        boolean done = VeloAiTools.runOnUiAndWait(() -> {
            try {
                BackButtonMenuRecent.clearRecentDialogs(slot);
                PasscodeHelper.removePasscodeForAccount(slot);
                MessagesController.getInstance(slot).cleanup();
                ConnectionsManager.getInstance(slot)
                        .setUserId(user.id);
                UserConfig.getInstance(slot).clearConfig();
                MessagesController.getInstance(slot).cleanup();
                UserConfig.getInstance(slot).syncContacts = true;
                UserConfig.getInstance(slot).setCurrentUser(user);
                UserConfig.getInstance(slot).saveConfig(true);
                MessagesStorage.getInstance(slot).cleanup(true);
                ArrayList<TLRPC.User> users = new ArrayList<>();
                users.add(user);
                MessagesStorage.getInstance(slot)
                        .putUsersAndChats(users, null, true, true);
                MessagesController.getInstance(slot)
                        .putUser(user, false);
                ContactsController.getInstance(slot)
                        .checkAppAccount();
                MessagesController.getInstance(slot)
                        .checkPromoInfo(true);
                ConnectionsManager.getInstance(slot)
                        .updateDcSettings();
                MessagesController.getInstance(slot).loadAppConfig();
                MessagesController.getInstance(slot)
                        .loadWebBrowserConfig();
                MessagesController.getInstance(slot)
                        .checkPeerColors(false);
                if (auth.future_auth_token != null) {
                    AuthTokensHelper.saveLogInToken(auth);
                }
                if (afterSignup) {
                    MessagesController.getInstance(slot)
                            .putDialogsEndReachedAfterRegistration();
                }
                MediaDataController.getInstance(slot)
                        .loadStickersByEmojiOrName(
                                AndroidUtilities
                                        .STICKERS_PLACEHOLDER_PACK_NAME,
                                false, true);
                SharedConfig.activeAccounts.add(slot);
                SharedConfig.saveAccounts();
                NotificationCenter.getInstance(slot)
                        .postNotificationName(
                                NotificationCenter.mainUserInfoChanged);
                LocaleController.getInstance()
                        .loadRemoteLanguages(slot);
            } catch (Throwable t) {
                failure.set(t);
            }
        }, 30);
        flow = null;
        if (!done || failure.get() != null) {
            JSONObject out = error("telegram_error",
                    "Telegram authorized the login but finishing it "
                            + "on the phone failed: "
                            + (!done ? "UI thread timeout"
                            : String.valueOf(
                                    failure.get().getMessage()))
                            + ". Check list_accounts before retrying; "
                            + "do not blindly restart the login.");
            out.put("phone", f.phone);
            out.put("account", slot);
            rememberLast(out);
            return out;
        }
        ApplicationLoader.ensureAccountLoaded(slot);

        boolean verified = UserConfig.getInstance(slot)
                .isClientActivated()
                && UserConfig.getInstance(slot).getClientUserId()
                        == user.id
                && SharedConfig.activeAccounts.contains(slot);

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("state", STATE_DONE);
        out.put("logged_in", true);
        out.put("verified", verified);
        if (!verified) {
            out.put("warning", "Telegram authorized the login and "
                    + "the account was saved, but the on-phone "
                    + "verification did not fully confirm it; "
                    + "check list_accounts before relying on it.");
        }
        out.put("account", slot);
        out.put("user_id", user.id);
        out.put("phone", user.phone == null ? f.phone : user.phone);
        out.put("first_name",
                user.first_name == null ? "" : user.first_name);
        out.put("last_name",
                user.last_name == null ? "" : user.last_name);
        out.put("username",
                user.username == null ? "" : user.username);
        out.put("new_account_created", afterSignup);
        out.put("logged_in_accounts",
                UserConfig.getActivatedAccountsCount());
        out.put("account_slots_total", UserConfig.MAX_ACCOUNT_COUNT);
        out.put("selected_account_before", f.selectedAccountBefore);
        boolean switched = false;
        if (f.switchToAccount
                && UserConfig.selectedAccount != slot) {
            final AtomicReference<Throwable> switchFailure =
                    new AtomicReference<>();
            boolean switchDone = VeloAiTools.runOnUiAndWait(() -> {
                try {
                    if (LaunchActivity.instance == null) {
                        throw new Exception(
                                "app window is not open right now");
                    }
                    LaunchActivity.instance
                            .switchToAccount(slot, true);
                } catch (Throwable t) {
                    switchFailure.set(t);
                }
            }, 20);
            switched = switchDone && switchFailure.get() == null
                    && UserConfig.selectedAccount == slot;
            if (!switched) {
                out.put("switch_error", !switchDone
                        ? "switch timed out"
                        : String.valueOf(switchFailure.get() == null
                                ? "selected account did not change"
                                : switchFailure.get().getMessage()));
            }
        }
        out.put("switched", switched);
        out.put("selected_account", UserConfig.selectedAccount);
        out.put("next", "the account is logged in as slot " + slot
                + "; verify with list_accounts. Pass account=" + slot
                + " to other tools to act as this account"
                + (switched ? " (it is now the selected account)."
                        : " (the phone's selected account was not "
                                + "changed)."));
        rememberLast(out);
        return out;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static JSONObject baseOk(Flow f) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("phone", f.phone);
        out.put("account", f.slot);
        out.put("expires_in_seconds", Math.max(0,
                (f.expiresAtMs - System.currentTimeMillis()) / 1000));
        return out;
    }

    private static void putCodeInfo(JSONObject out, Flow f)
            throws Exception {
        out.put("code_type", f.codeType == null ? "" : f.codeType);
        if (f.codeLength > 0) {
            out.put("code_length", f.codeLength);
        }
        if (f.nextType != null) {
            out.put("next_code_type", f.nextType);
        }
        if (f.resendTimeoutSeconds > 0) {
            out.put("resend_timeout_seconds",
                    f.resendTimeoutSeconds);
        }
        if (f.emailPattern != null && !f.emailPattern.isEmpty()) {
            out.put("email_pattern", f.emailPattern);
        }
        if (f.codeBeginning != null && !f.codeBeginning.isEmpty()) {
            out.put("code_beginning", f.codeBeginning);
        }
        if (f.fragmentUrl != null && !f.fragmentUrl.isEmpty()) {
            out.put("fragment_url", f.fragmentUrl);
        }
        out.put("code_delivery", deliveryText(f.codeType));
    }

    private static String deliveryText(String codeType) {
        if (codeType == null) {
            return "unknown";
        }
        switch (codeType) {
            case "app":
                return "Telegram app message on a device already "
                        + "logged in with this number";
            case "sms":
            case "firebase_sms":
                return "SMS to this number";
            case "call":
                return "voice call to this number";
            case "flash_call":
                return "flash call to this number";
            case "missed_call":
                return "missed call; the code is the last digits "
                        + "of the calling number";
            case "fragment_sms":
                return "SMS via Fragment (fragment_url)";
            case "email":
                return "email (email_pattern)";
            case "sms_word":
                return "SMS containing a word (code_beginning)";
            case "sms_phrase":
                return "SMS containing a phrase (code_beginning)";
            default:
                return codeType;
        }
    }

    private static String codeTypeName(
            TLRPC.auth_SentCodeType type) {
        if (type instanceof TLRPC.TL_auth_sentCodeTypeApp) {
            return "app";
        }
        if (type instanceof TLRPC.TL_auth_sentCodeTypeSms) {
            return "sms";
        }
        if (type instanceof TLRPC.TL_auth_sentCodeTypeFirebaseSms) {
            return "firebase_sms";
        }
        if (type instanceof TLRPC.TL_auth_sentCodeTypeCall) {
            return "call";
        }
        if (type instanceof TLRPC.TL_auth_sentCodeTypeFlashCall) {
            return "flash_call";
        }
        if (type instanceof TLRPC.TL_auth_sentCodeTypeMissedCall) {
            return "missed_call";
        }
        if (type instanceof TLRPC.TL_auth_sentCodeTypeFragmentSms) {
            return "fragment_sms";
        }
        if (type instanceof TLRPC.TL_auth_sentCodeTypeEmailCode) {
            return "email";
        }
        if (type instanceof TLRPC
                .TL_auth_sentCodeTypeSetUpEmailRequired) {
            return "email_setup_required";
        }
        if (type instanceof TLRPC.TL_auth_sentCodeTypeSmsWord) {
            return "sms_word";
        }
        if (type instanceof TLRPC.TL_auth_sentCodeTypeSmsPhrase) {
            return "sms_phrase";
        }
        return type == null ? "unknown"
                : type.getClass().getSimpleName();
    }

    private static String nextTypeName(TLRPC.auth_CodeType type) {
        if (type instanceof TLRPC.TL_auth_codeTypeSms) {
            return "sms";
        }
        if (type instanceof TLRPC.TL_auth_codeTypeCall) {
            return "call";
        }
        if (type instanceof TLRPC.TL_auth_codeTypeFlashCall) {
            return "flash_call";
        }
        if (type instanceof TLRPC.TL_auth_codeTypeMissedCall) {
            return "missed_call";
        }
        if (type instanceof TLRPC.TL_auth_codeTypeFragmentSms) {
            return "fragment_sms";
        }
        return null;
    }

    /**
     * Structured Telegram error: verbatim text preserved, stable
     * code, flow kept or cleared exactly as the app UI behaves
     * (wrong code/password keeps the flow; expired code, banned or
     * invalid number clears it).
     */
    private static JSONObject telegramError(String verbatim, Flow f)
            throws Exception {
        String text = verbatim == null ? "server error" : verbatim;
        String code;
        String message;
        boolean clearFlow = false;
        Integer floodWait = null;
        if (text.startsWith("FLOOD_WAIT")) {
            code = "flood_wait";
            floodWait = parseTrailingInt(text);
            message = "Telegram flood limit: wait "
                    + (floodWait == null ? "a while"
                            : floodWait + " seconds")
                    + " before retrying (" + text + ").";
        } else if (text.contains("PHONE_CODE_INVALID")
                || text.contains("PHONE_CODE_EMPTY")
                || text.contains("EMAIL_CODE_INVALID")) {
            code = "phone_code_invalid";
            message = "the login code was rejected (" + text
                    + "). Ask the user to re-check the code and "
                    + "call login_code again, or login_resend for "
                    + "a new code.";
        } else if (text.contains("PHONE_CODE_EXPIRED")
                || text.contains("EMAIL_VERIFY_EXPIRED")) {
            code = "phone_code_expired";
            clearFlow = true;
            message = "the login code expired (" + text
                    + "). The flow was cleared; start again with "
                    + "login_start.";
        } else if (text.contains("PHONE_NUMBER_BANNED")) {
            code = "phone_number_banned";
            clearFlow = true;
            message = "this phone number is banned by Telegram ("
                    + text + "). The flow was cleared.";
        } else if (text.contains("PHONE_NUMBER_INVALID")) {
            code = "phone_number_invalid";
            clearFlow = true;
            message = "Telegram rejected the phone number (" + text
                    + "). Check the country code and digits; the "
                    + "flow was cleared.";
        } else if (text.contains("PHONE_NUMBER_FLOOD")) {
            code = "phone_number_flood";
            clearFlow = true;
            message = "too many login attempts for this number ("
                    + text + "). Wait before trying again; the "
                    + "flow was cleared.";
        } else if (text.contains("PHONE_PASSWORD_FLOOD")) {
            code = "phone_password_flood";
            message = "too many password attempts (" + text
                    + "). Wait before calling login_password "
                    + "again.";
        } else if (text.contains("PASSWORD_HASH_INVALID")) {
            code = "password_hash_invalid";
            message = "the two-step verification password was "
                    + "rejected (" + text + "). Ask the user to "
                    + "re-check it and call login_password again.";
        } else if (text.contains("SESSION_PASSWORD_NEEDED")) {
            code = "session_password_needed";
            message = "this account has two-step verification ("
                    + text + ").";
        } else if (text.contains("FIRSTNAME_INVALID")) {
            code = "firstname_invalid";
            message = "Telegram rejected the first name (" + text
                    + "). Ask the user for another name and call "
                    + "login_signup again.";
        } else if (text.contains("LASTNAME_INVALID")) {
            code = "lastname_invalid";
            message = "Telegram rejected the last name (" + text
                    + "). Ask the user for another name and call "
                    + "login_signup again.";
        } else if (text.startsWith("timeout")) {
            code = "timeout";
            message = "Telegram did not answer in time (" + text
                    + "). The request may still complete on the "
                    + "server; check login_status / list_accounts "
                    + "before retrying.";
        } else {
            code = "telegram_error";
            message = "Telegram error: " + text;
        }
        if (clearFlow) {
            flow = null;
        }
        JSONObject out = error(code, message);
        out.put("telegram_error", text);
        if (floodWait != null) {
            out.put("flood_wait_seconds", floodWait.intValue());
        }
        if (f != null) {
            out.put("phone", f.phone);
            out.put("account", f.slot);
            out.put("state", clearFlow ? STATE_IDLE : f.state);
        }
        return out;
    }

    private static Integer parseTrailingInt(String text) {
        int i = text.length();
        while (i > 0 && Character.isDigit(text.charAt(i - 1))) {
            i--;
        }
        if (i == text.length()) {
            return null;
        }
        try {
            return Integer.parseInt(text.substring(i));
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONObject requireState(String state, String tool)
            throws Exception {
        if (flow == null) {
            JSONObject out = error("no_login_in_progress",
                    tool + ": no login flow is in progress. Start "
                            + "with login_start{phone, confirm:true}.");
            out.put("state", STATE_IDLE);
            return out;
        }
        if (!state.equals(flow.state)) {
            JSONObject out = error("wrong_login_state",
                    tool + ": the login flow is in state "
                            + flow.state + ", not " + state + ". "
                            + nextStepText(flow.state));
            out.put("state", flow.state);
            out.put("phone", flow.phone);
            out.put("account", flow.slot);
            return out;
        }
        return null;
    }

    private static String nextStepText(String state) {
        switch (state) {
            case STATE_AWAITING_CODE:
                return "Call login_code{code} with the code the "
                        + "user gave you.";
            case STATE_AWAITING_PASSWORD:
                return "Call login_password{password} with the "
                        + "two-step password the user gave you.";
            case STATE_AWAITING_SIGNUP:
                return "Call login_signup{first_name, last_name} "
                        + "with the name the user chose.";
            default:
                return "Check login_status.";
        }
    }

    private static void expireIfNeeded() {
        if (flow != null
                && System.currentTimeMillis() > flow.expiresAtMs) {
            Flow f = flow;
            flow = null;
            cancelCodeOnServer(f);
            try {
                JSONObject out = error("login_expired",
                        "the login flow for " + f.phone
                                + " expired after 10 minutes and "
                                + "was cancelled; start again with "
                                + "login_start.");
                out.put("phone", f.phone);
                out.put("account", f.slot);
                rememberLast(out);
            } catch (Exception ignored) {
            }
        }
    }

    private static void cancelCodeOnServer(Flow f) {
        if (f.phoneCodeHash == null
                || !STATE_AWAITING_CODE.equals(f.state)) {
            return;
        }
        try {
            TLRPC.TL_auth_cancelCode req =
                    new TLRPC.TL_auth_cancelCode();
            req.phone_number = f.phone;
            req.phone_code_hash = f.phoneCodeHash;
            ConnectionsManager.getInstance(f.slot).sendRequest(req,
                    (response, error) -> {
                    },
                    ConnectionsManager.RequestFlagFailOnServerErrors
                            | ConnectionsManager.RequestFlagWithoutLogin);
        } catch (Throwable ignored) {
        }
    }

    private static void rememberLast(JSONObject result) {
        try {
            JSONObject copy = new JSONObject(result.toString());
            copy.put("finished_at_ms", System.currentTimeMillis());
            lastResult = copy;
        } catch (Exception ignored) {
        }
    }

    private static JSONObject error(String errorCode, String message) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("error", message);
            out.put("code", errorCode);
        } catch (Exception ignored) {
            // String puts cannot fail; keep error() throw-free so the
            // top-level catch in call() can always report.
        }
        return out;
    }

    /** Digits-only phone with country code, or null when invalid. */
    private static String normalizePhone(String raw) {
        if (raw == null) {
            return null;
        }
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.startsWith("00")) {
            digits = digits.substring(2);
        }
        // A country-code number never starts with 0; a leading 0
        // means a local-format number without its country code.
        if (digits.startsWith("0")
                || digits.length() < 7 || digits.length() > 15) {
            return null;
        }
        return digits;
    }

    private static String trimOrNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** Slot already logged in with this phone, or -1. */
    private static int slotOfPhone(String phone) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (!config.isClientActivated()) {
                continue;
            }
            String userPhone = config.getClientPhone();
            if (userPhone == null || userPhone.isEmpty()) {
                continue;
            }
            boolean same;
            try {
                same = PhoneNumberUtils.compare(phone, userPhone);
            } catch (Throwable t) {
                same = phone.equals(userPhone);
            }
            if (same) {
                return a;
            }
        }
        return -1;
    }

    /**
     * First truly free slot. Like UserConfig.requestAccountSlot,
     * but a candidate whose saved config still holds a user (not
     * loaded into memory) is skipped instead of wiped, so an
     * existing session can never be destroyed by a login.
     */
    private static int freeSlot() {
        if (UserConfig.getActivatedAccountsCount()
                >= UserConfig.getMaxAccountCount()) {
            return -1;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (config.isClientActivated()) {
                continue;
            }
            // A slot whose saved config still holds a user (not
            // loaded into memory) is skipped, never wiped and never
            // resurrected by loading it here.
            if (config.getPreferences().contains("user")) {
                continue;
            }
            return a;
        }
        return -1;
    }

    private static class Sync {
        TLObject response;
        String error;
    }

    /**
     * Bounded MTProto request on the login slot. Interrupts are
     * absorbed until the deadline: abandoning an auth request
     * halfway could leave a server-side session the phone never
     * finished, so the step always completes or times out cleanly.
     */
    private static Sync sendSync(int slot, TLObject req, int flags) {
        Sync result = new Sync();
        CountDownLatch latch = new CountDownLatch(1);
        ConnectionsManager.getInstance(slot).sendRequest(req,
                (response, error) -> {
                    result.response = response;
                    result.error = error == null ? null
                            : (error.text == null ? "server error"
                            : error.text);
                    latch.countDown();
                }, flags);
        long deadline = System.currentTimeMillis()
                + REQUEST_TIMEOUT_SECONDS * 1000L;
        boolean interrupted = false;
        while (result.response == null && result.error == null) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                result.error = "timeout after "
                        + REQUEST_TIMEOUT_SECONDS + "s";
                break;
            }
            try {
                if (latch.await(remaining, TimeUnit.MILLISECONDS)) {
                    break;
                }
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return result;
    }
}
