package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.os.PowerManager;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;

/**
 * MCP tool surface (velo26, completed velo34): every tool the laptop
 * agent can call over
 * http://phone-ip:9010. This class only (a) describes the tools with JSON
 * Schemas for tools/list, (b) enforces the MCP safety locks in code, and
 * (c) delegates execution to {@link VeloAiTools} on the MCP worker thread
 * with MCP strict mode on. The brain is the caller's agent; VeloGram only
 * executes and reports honest, verified results.
 *
 * Safety locks (enforced here AND inside VeloAiTools/VeloAiUi):
 * 1. Screenshot tools return the image only to the MCP caller. There is
 *    no code path that sends a screenshot to any Telegram chat.
 * 2. send_message/send_photo/send_file/send_sticker/send_gif/
 *    forward_messages require an explicitly named target (exact username
 *    or numeric dialog id) in the call itself. Missing/ambiguous targets
 *    are refused with the candidate list; nothing is ever guessed.
 * 3. delete_messages/delete_chat_history/leave_chat and destructive UI
 *    taps require confirm=true. Log out / account deletion are not
 *    exposed as tools at all.
 * 4. Authentication (Bearer token) is enforced by VeloMcpServer.
 * 5. report files ONE Telegram report for ONE explicitly named
 *    target (post link, or chat + message_id, or whole chat) with
 *    confirm=true. There is no bulk/mass reporting mode and no
 *    loop over accounts, by design.
 * 6. Add-Account login tools (velo40, {@link VeloLogin}):
 *    login_start requires confirm=true and an explicit phone
 *    number; the code/password are accepted only as tool arguments
 *    from the caller (never read from any chat, never logged or
 *    echoed); one flow at a time with a 10-minute expiry and
 *    login_cancel; the selected account is switched only with
 *    switch_to_account=true. Log out / account deletion remain
 *    unexposed.
 */
public class VeloMcpTools {

    private static final String CHAT =
            "target chat, REQUIRED and explicit: exact username without @ "
                    + "(e.g. \"somechannel\") or numeric dialog id, or "
                    + "\"saved\" for Saved Messages. Dialog ids are "
                    + "phone-side: user/bot = +user_id, basic group = "
                    + "-chat_id, channel/supergroup = -channel_id (NOT the "
                    + "Bot-API -100... form; that form and telegram-tt "
                    + "-(10^12+id) are accepted and normalized; a "
                    + "monoforum direct-messages id (same shape, from "
                    + "chat_info) is preserved verbatim). A t.me link "
                    + "also works (t.me/<channel>?direct = direct "
                    + "messages). Empty "
                    + "values and \"this chat\"/\"here\"/\"current\" are "
                    + "refused: the server never guesses a target.";
    private static final String CHAT_ID =
            "numeric dialog id (phone-side: user/bot +user_id, basic "
                    + "group -chat_id, channel/supergroup -channel_id). "
                    + "Alternative: pass chat=exact username instead.";
    private static final String ACCOUNT =
            "optional logged-in account SLOT index (from "
                    + "list_accounts; slots are non-contiguous \u2014 "
                    + "removed accounts leave gaps \u2014 so pass the "
                    + "exact account value, never a list position). "
                    + "Stateless per request: it selects which account "
                    + "executes THIS call and never switches the account "
                    + "selected on the phone (only switch_account and the "
                    + "UI-control tools touch the phone). Default: the "
                    + "currently selected account.";
    /** Decoded base64 upload cap; larger files: put the file on the
     *  phone and pass path instead. */
    private static final int MAX_UPLOAD_BYTES = 32 * 1024 * 1024;

    // ------------------------------------------------------------------
    // Tool definitions for tools/list (MCP format)
    // ------------------------------------------------------------------

    public static JSONArray definitions() {
        JSONArray tools = new JSONArray();
        try {
            tools.put(def("list_accounts",
                    "List all logged-in accounts: account (SLOT index in the app's account table \u2014 non-contiguous, gaps are removed accounts; logged_in_accounts is the count, not the highest slot), phone, name, which one is current, and used (true for the app's Used Accounts; used_accounts counts them). used_only=true lists only Used Accounts. Pass the exact account/slot value to other tools. Read-only.",
                    props(prop("used_only", "boolean", "true for only Used Accounts (used=true)")), req()));
            tools.put(def("current_account",
                    "The currently selected account (index, phone, name, id). Read-only.",
                    props(), req()));
            tools.put(def("switch_account",
                    "Switch the app to another logged-in account by index (from list_accounts) or exact phone (digits, no + or spaces). Verified by the app before success is reported.",
                    props(prop("account", "integer", ACCOUNT),
                            prop("phone", "string", "phone number with country code, no + and no spaces")),
                    req()));
            // ---- velo40: Add-Account (login) tools ----
            tools.put(def("login_start",
                    "ADD ACCOUNT: start logging in a NEW account with an explicit phone number (country code + digits; + and spaces allowed). Requires confirm=true, only when the user explicitly gave this exact number. Telegram sends a login code (result: state=awaiting_code, code_type app|sms|call|email|..., code_length, code_delivery, resend_timeout_seconds); then ask the user for the code and call login_code. The code is ONLY ever taken from the login_code argument: never read it from any chat (including Telegram service messages) and never guess it. One login flow at a time (login_status shows it, login_cancel aborts, it expires after 10 minutes). A number already logged in is refused with its slot (code already_logged_in, nothing sent). The phone's selected account is NOT switched unless switch_to_account=true. Optional first_name/last_name are used only if the number is brand-new (sign-up); if omitted you will be asked via state=awaiting_signup. Sometimes Telegram logs straight in without a code (state=done with the verified account). Telegram errors are verbatim with a structured code (phone_number_banned, phone_number_invalid, flood_wait + flood_wait_seconds, ...).",
                    props(prop("phone", "string", "explicit phone number with country code, e.g. +989121234567 (required)"),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation that the user gave this exact number to log in"),
                            prop("first_name", "string", "optional: name for a brand-new account (sign-up), only as the user chose it"),
                            prop("last_name", "string", "optional: last name for a brand-new account"),
                            prop("switch_to_account", "boolean", "true to also switch the phone's selected account to the new account after login (default false: selected account unchanged)")),
                    req("phone", "confirm")));
            tools.put(def("login_code",
                    "ADD ACCOUNT step 2: submit the login code the USER gave you for the flow started by login_start. The code is accepted only from this argument; never read codes from chats or service messages, and it is never echoed back. Outcomes: state=done (verified account: account slot, phone, name; then confirm with list_accounts), state=awaiting_password (two-step verification: ask the user for the password, call login_password; password_hint included), state=awaiting_signup (brand-new number: ask the user for a name, call login_signup), or a structured error (phone_code_invalid: flow kept, re-check or login_resend; phone_code_expired: flow cleared, login_start again; flood_wait + flood_wait_seconds).",
                    props(prop("code", "string", "the login code exactly as the user gave it (required)")),
                    req("code")));
            tools.put(def("login_password",
                    "ADD ACCOUNT step 3 (only when login_code returned state=awaiting_password): submit the account's two-step verification password exactly as the USER gave it. Accepted only from this argument, never read from any chat, never echoed back. Outcomes: state=done (verified account), or password_hash_invalid (flow kept; ask the user to re-check), phone_password_flood / flood_wait with flood_wait_seconds.",
                    props(prop("password", "string", "two-step verification password as the user gave it (required)")),
                    req("password")));
            tools.put(def("login_signup",
                    "ADD ACCOUNT final step for a BRAND-NEW number (only when state=awaiting_signup): create the account with the first/last name the USER chose; never invent a name. If Telegram requires Terms acceptance (terms_popup/terms_text in the awaiting_signup result), show terms_text to the user and pass accept_terms=true only with their explicit consent. Outcomes: state=done (verified new account) or firstname_invalid/lastname_invalid (flow kept).",
                    props(prop("first_name", "string", "first name for the new account, as the user chose it (required)"),
                            prop("last_name", "string", "optional last name"),
                            prop("accept_terms", "boolean", "true only with the user's explicit consent to Telegram's Terms (terms_text)")),
                    req("first_name")));
            tools.put(def("login_resend",
                    "ADD ACCOUNT: ask Telegram to send another login code for the in-progress flow (state must be awaiting_code; respect resend_timeout_seconds from login_start). Returns the new code_type/code_length/code_delivery; the previous code may stop working. Structured Telegram errors verbatim (flood_wait + flood_wait_seconds, phone_code_expired clears the flow).",
                    props(), req()));
            tools.put(def("login_status",
                    "ADD ACCOUNT: current login flow state (idle|awaiting_code|awaiting_password|awaiting_signup), phone, reserved account slot, expires_in_seconds, code delivery info / password_hint, plus logged_in_accounts, account_slots_total, selected_account and last_result of the most recent finished/cancelled/expired flow. Read-only; never contains the code or password.",
                    props(), req()));
            tools.put(def("login_cancel",
                    "ADD ACCOUNT: abort the in-progress login flow (also tells Telegram to cancel the code). No account is added and the selected account is not changed. Safe to call when idle (cancelled=false).",
                    props(), req()));
            tools.put(def("list_chats",
                    "List dialogs (chats) of an account, newest first: id, title, type (user/bot/group/supergroup/channel/monoforum), unread counts, pinned, folder_id, last_message_date. The app-internal virtual Velo-AI dialog (4242424242) is excluded, same as get_dialogs_page. folder_id filters by chat folder (0=all chats; get folder ids from manage_folders). unread_only=true keeps only chats with unread messages/mentions. Paginate with offset. Read-only.",
                    props(prop("limit", "integer", "how many chats, default 30, max 100"),
                            prop("folder_id", "integer", "chat folder id, default 0 (all chats)"),
                            prop("unread_only", "boolean", "true for only chats with unread messages/mentions"),
                            prop("offset", "integer", "pagination offset, default 0"),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("get_current_chat",
                    "The chat currently open on screen (or last opened): id, title, type. Use it to resolve targets, then pass the id explicitly to other tools. Read-only.",
                    props(), req()));
            tools.put(def("chat_info",
                    "Complete profile info for one user/bot/group/channel: names, usernames, bio/about, birthday and age (users), personal channel, linked discussion group, phone if visible, premium/verified/scam/fake flags, bot info, member count, description, and for channels monoforum (direct messages) availability and price. Read-only; works for public chats that are not joined.",
                    props(prop("chat", "string", CHAT),
                            prop("account", "integer", ACCOUNT)),
                    req("chat")));
            tools.put(def("get_members",
                    "List members of a group/supergroup/channel straight from Telegram: user_id, name, username, role (owner/admin/member/member (you)/restricted), bot/premium/verified flags. filter: admins (default), recent, bots, search (needs query). Paginate with offset+limit (max 200). If Telegram hides the list for non-members, the verbatim server error is returned; names are never invented. Read-only.",
                    props(prop("chat", "string", CHAT),
                            prop("filter", "string", "\"admins\" (default), \"recent\", \"bots\" or \"search\""),
                            prop("query", "string", "search text, required for filter=search"),
                            prop("limit", "integer", "how many, default 100, max 200"),
                            prop("offset", "integer", "pagination offset, default 0"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat")));
            tools.put(def("read_messages",
                    "Read messages of one chat, newest first, with pagination: limit (default 20, max 100), before_id=oldest_id of the previous page for older messages; repeat until has_more=false to reach the first message. Each message: id, sender, text, date, media kind, reply_to (+snippet), inline buttons, hyperlink entities, reactions, and for channel posts views/forwards. Works for public channels that are not joined. direct=true on a channel reads its direct-messages (monoforum) instead; sender selects one sender thread (channel managers). Read-only.",
                    props(prop("chat", "string", CHAT),
                            prop("limit", "integer", "how many messages, default 20, max 100"),
                            prop("before_id", "integer", "only messages older than this id (use oldest_id of the previous page)"),
                            prop("direct", "boolean", "true to read a channel's direct messages (monoforum)"),
                            prop("sender", "string", "with direct=true: username or id of one sender (managers only)"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat")));
            tools.put(def("send_message",
                    "Send a text message to an EXPLICITLY named chat (exact username or numeric dialog id; \"saved\" = Saved Messages). There is deliberately no default/current-chat target: a missing or ambiguous target is refused and the candidates are listed. Server-verified: returns message_id. reply_to quotes a message in that chat. direct=true sends a channel direct message (monoforum); sender replies to one sender (managers). If the chat charges paid stars the send is refused unless allow_paid_stars=true.",
                    props(prop("chat", "string", CHAT),
                            prop("text", "string", "the exact message text (required)"),
                            prop("reply_to", "integer", "optional message id to reply to, in that chat"),
                            prop("direct", "boolean", "true for a channel direct message (monoforum)"),
                            prop("sender", "string", "with direct=true: sender to reply to (managers only)"),
                            prop("allow_paid_stars", "boolean", "true only with the user's explicit consent to pay stars"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "text")));
            tools.put(def("edit_message",
                    "Edit the text of one of the user's own messages in an explicitly named chat. Server-verified. The chat must be named in the call (exact username or dialog id).",
                    props(prop("chat", "string", CHAT),
                            prop("message_id", "integer", "id of the message to edit (required)"),
                            prop("text", "string", "the new message text (required)"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "message_id", "text")));
            tools.put(def("delete_messages",
                    "DESTRUCTIVE: delete messages in an explicitly named chat. Requires confirm=true in the call, otherwise refused. revoke=true (default) deletes for everyone where Telegram allows; false deletes only locally/for the user. Server response is verified and reported honestly (verified flag).",
                    props(prop("chat", "string", CHAT),
                            propArray("message_ids", "message ids to delete (required)"),
                            prop("revoke", "boolean", "true to delete for everyone where allowed (default true)"),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this destructive call"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "message_ids", "confirm")));
            tools.put(def("delete_chat_history",
                    "DESTRUCTIVE: delete the whole history of an explicitly named chat (the chat itself stays). Requires confirm=true. revoke=true also deletes for everyone where allowed.",
                    props(prop("chat", "string", CHAT),
                            prop("revoke", "boolean", "true to delete for everyone where allowed (default false)"),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this destructive call"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "confirm")));
            tools.put(def("leave_chat",
                    "DESTRUCTIVE: leave an explicitly named group/supergroup/channel. Requires confirm=true. Membership loss is verified with the server before success is reported.",
                    props(prop("chat", "string", CHAT),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this destructive call"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "confirm")));
            tools.put(def("set_dialog_pin",
                    "Pin or unpin an explicitly named chat in the chat list (pinned=true/false). Resulting dialog state is verified and reported back (verified flag).",
                    props(prop("chat", "string", CHAT),
                            prop("pinned", "boolean", "true to pin, false to unpin"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "pinned")));
            tools.put(def("set_dialog_mute",
                    "Mute (forever) or unmute notifications for an explicitly named chat (muted=true/false). Verified via the local mute state before success is reported.",
                    props(prop("chat", "string", CHAT),
                            prop("muted", "boolean", "true to mute forever, false to unmute"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "muted")));
            tools.put(def("set_dialog_archive",
                    "Archive an explicitly named chat (move to the Archived folder) or unarchive it (archived=true/false). Verified by folder membership before success is reported.",
                    props(prop("chat", "string", CHAT),
                            prop("archived", "boolean", "true to archive, false to unarchive"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "archived")));
            tools.put(def("block_user",
                    "DESTRUCTIVE: block a user in a private chat (explicit username/dialog id). Requires confirm=true. Post-call block state is reported honestly (verified flag).",
                    props(prop("chat", "string", CHAT),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this destructive call"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "confirm")));
            tools.put(def("unblock_user",
                    "Unblock a user in a private chat (explicit username/dialog id). Requires confirm=true. Post-call block state is reported honestly (verified flag).",
                    props(prop("chat", "string", CHAT),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this destructive call"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "confirm")));
            tools.put(def("mark_read",
                    "Mark one explicitly named chat as read. The chat must be named (exact username or dialog id); there is no current-chat fallback over MCP. Optional max_id marks read only up to that message id (server-verified readHistory); without max_id the whole chat is marked read.",
                    props(prop("chat", "string", CHAT),
                            prop("max_id", "integer", "optional: mark read only up to this message id"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat")));
            tools.put(def("get_allowed_reactions",
                    "Read-only: which reactions are actually allowed in one explicitly named chat (channel posts, supergroups, groups, private/bot, Saved Messages; direct=true for a channel's direct messages). Call this BEFORE react: it returns mode (all|some|none), source (server|cache|default_private), allowed_reactions (emoji entries with title/premium/inactive/enabled, custom-emoji entries with custom_emoji_id as a string), custom_emoji_allowed (arbitrary custom emoji; in mode=some only the listed custom ids), paid_reactions_available (stars), max_user_reactions and reactions_limit. With message_id it also returns current_reactions (including paid {type:\"paid\",count,chosen_by_me}), chosen_by_me and can_react (can_react=false carries can_react_reason: not_member|kicked|banned_reactions|banned_messages|reactions_disabled|service_message; can_react_in_chat reports write permission even without message_id). The chat's own restriction is fetched fresh from Telegram; if that fails a cached restriction is used (source=cache), and if neither exists the call errors instead of guessing.",
                    props(prop("chat", "string", CHAT),
                            prop("message_id", "integer", "optional: also report this message's current reactions, your chosen ones and can_react"),
                            prop("direct", "boolean", "true for a channel's direct messages (monoforum)"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat")));
            tools.put(def("react",
                    "React to a message in an explicitly named chat (channel posts included), validated against get_allowed_reactions before anything is sent: a reaction the chat does not allow fails with code reaction_not_allowed (allowed list embedded) and nothing is sent. Exactly one of emoji / custom_emoji_id / paid_stars_count. action: add (default when emoji/custom/paid is given; merges with your existing chosen reactions up to max_user_reactions, replacing the earliest at the cap), remove (removes only that emoji/custom), clear (default when emoji=\"\"; removes all your non-paid reactions). Paid stars reactions additionally require paid_reactions_available in that chat AND allow_paid_stars=true (explicit consent); without either, nothing is spent. Result is verified by re-fetching the message: reactions_after, chosen_by_me, verified (true only when the intended state is shown).",
                    props(prop("chat", "string", CHAT),
                            prop("message_id", "integer", "message id (required)"),
                            prop("emoji", "string", "reaction emoji, e.g. a heart; empty string clears your reactions (backward compatible)"),
                            prop("custom_emoji_id", "string", "custom emoji document id as a string (from get_allowed_reactions / message reactions)"),
                            prop("action", "string", "add|remove|clear (default: add if emoji/custom/paid given, clear if emoji=\"\")"),
                            prop("direct", "boolean", "true for a channel's direct messages (monoforum)"),
                            prop("big", "boolean", "true for the big reaction animation (add only)"),
                            prop("paid_stars_count", "integer", "stars to spend on a paid reaction (add only; requires allow_paid_stars=true)"),
                            prop("allow_paid_stars", "boolean", "true only with explicit consent to spend stars"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "message_id")));
            tools.put(def("press_button",
                    "Press an inline button of a bot message in an explicitly named chat. Returns the bot's answer/alert and what changed (edited message / new messages). URL and web-app buttons are NOT opened: result has pressed=false and the url.",
                    props(prop("chat", "string", CHAT),
                            prop("message_id", "integer", "message id carrying the buttons (required)"),
                            prop("button", "string", "button text to press"),
                            prop("button_index", "integer", "button index (0-based, reading order) when text is not given"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "message_id")));
            tools.put(def("forward_messages",
                    "Forward existing messages from an explicitly named source chat to an explicitly named target chat. Both from_chat and to_chat are required (exact username or dialog id; no defaults, no current-chat fallback). drop_author=true hides the original sender, hide_caption=true drops media captions. Verbatim server result with count/ids is returned; success is never faked.",
                    props(prop("from_chat", "string", "source chat: " + CHAT),
                            prop("to_chat", "string", "destination chat: " + CHAT),
                            propArray("message_ids", "message ids in the source chat (required)"),
                            prop("drop_author", "boolean", "true to hide the original sender (default false)"),
                            prop("hide_caption", "boolean", "true to hide media captions (default false)"),
                            prop("direct", "boolean", "true to forward into a channel's direct messages (monoforum)"),
                            prop("sender", "string", "with direct=true: sender thread (managers only)"),
                            prop("allow_paid_stars", "boolean", "true only with explicit consent to pay stars"),
                            prop("account", "integer", ACCOUNT)),
                    req("from_chat", "to_chat", "message_ids")));
            tools.put(def("send_photo",
                    "Send a photo to an EXPLICITLY named chat. Provide either path (a file path on the phone) or data_base64 (the image bytes, base64) with file_name; data_base64 is decoded on the phone and sent from there. Server-verified: returns message_id. Optional caption. No default target exists.",
                    props(prop("chat", "string", CHAT),
                            prop("path", "string", "local file path of the image on the phone"),
                            prop("data_base64", "string", "base64-encoded image bytes (alternative to path)"),
                            prop("file_name", "string", "file name for data_base64, e.g. photo.jpg"),
                            prop("caption", "string", "optional caption text"),
                            prop("direct", "boolean", "true for a channel direct message (monoforum)"),
                            prop("sender", "string", "with direct=true: sender to reply to (managers only)"),
                            prop("allow_paid_stars", "boolean", "true only with explicit consent to pay stars"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat")));
            tools.put(def("send_file",
                    "Send a file to an EXPLICITLY named chat as a document. Provide either path (on the phone) or data_base64 with file_name (max 32 MiB decoded; larger files must already be on the phone, pass path). Server-verified: returns message_id. Optional caption. No default target exists.",
                    props(prop("chat", "string", CHAT),
                            prop("path", "string", "local file path on the phone"),
                            prop("data_base64", "string", "base64-encoded file bytes (alternative to path)"),
                            prop("file_name", "string", "file name for data_base64"),
                            prop("caption", "string", "optional caption text"),
                            prop("direct", "boolean", "true for a channel direct message (monoforum)"),
                            prop("sender", "string", "with direct=true: sender to reply to (managers only)"),
                            prop("allow_paid_stars", "boolean", "true only with explicit consent to pay stars"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat")));
            tools.put(def("list_recent_stickers",
                    "List recent stickers of the account. Each item has a media_id; preview images are returned to the caller as image content blocks in the same order. Send one with send_sticker{media_id}. Read-only.",
                    props(prop("limit", "integer", "how many, default 12, max 24"),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("list_saved_gifs",
                    "List saved GIFs of the account. Each item has a media_id; preview images are returned to the caller as image content blocks in the same order. Send one with send_gif{media_id}. Read-only.",
                    props(prop("limit", "integer", "how many, default 12, max 24"),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("search_gifs",
                    "Search GIFs by query. Each result has a media_id; preview images are returned to the caller as image content blocks in the same order. Send one with send_gif{media_id}. Read-only.",
                    props(prop("query", "string", "search text (required)"),
                            prop("limit", "integer", "how many, default 12, max 24"),
                            prop("account", "integer", ACCOUNT)),
                    req("query")));
            tools.put(def("send_sticker",
                    "Send a sticker by media_id (from list_recent_stickers or search results) to an EXPLICITLY named chat. Server-verified for Telegram documents. No default target exists.",
                    props(prop("chat", "string", CHAT),
                            prop("media_id", "string", "stable media_id like \"doc123456\" from list_sticker_packs/search_stickers/list_recent_stickers (required)"),
                            prop("reply_to", "integer", "optional message id to reply to"),
                            prop("direct", "boolean", "true for a channel direct message (monoforum)"),
                            prop("sender", "string", "with direct=true: sender to reply to (managers only)"),
                            prop("allow_paid_stars", "boolean", "true only with explicit consent to pay stars"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "media_id")));
            tools.put(def("send_gif",
                    "Send a GIF by media_id (from list_saved_gifs/search_gifs) to an EXPLICITLY named chat, with optional caption. Server-verified for Telegram documents. No default target exists.",
                    props(prop("chat", "string", CHAT),
                            prop("media_id", "string", "media_id like \"m3\" (required)"),
                            prop("caption", "string", "optional caption text"),
                            prop("reply_to", "integer", "optional message id to reply to"),
                            prop("direct", "boolean", "true for a channel direct message (monoforum)"),
                            prop("sender", "string", "with direct=true: sender to reply to (managers only)"),
                            prop("allow_paid_stars", "boolean", "true only with explicit consent to pay stars"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "media_id")));
            tools.put(def("take_screenshot",
                    "Capture a FRESH screenshot of the phone screen and return the image ONLY to this MCP caller as an image content block. It is NEVER sent to any Telegram chat and has no send target parameter at all. With chat (exact username or dialog id) that chat is opened on screen first, then captured; without chat the current screen is captured as-is. Fails with a clear error on protected/secret screens.",
                    props(prop("chat", "string", "optional chat to open on screen before capturing: exact username or dialog id"),
                            prop("wake_screen", "boolean", "default false. A powered-off display renders nothing, so screenshot is black. true briefly wakes the display before capturing (lock screen may still show; never bypasses it). Result reports screen_was_off.")),
                    req()));
            tools.put(def("start_bot",
                    "Start (activate) a bot by its exact username, with an optional deep-link start_param. Server-verified.",
                    props(prop("username", "string", "bot username without @ (required)"),
                            prop("start_param", "string", "optional deep-link parameter"),
                            prop("account", "integer", ACCOUNT)),
                    req("username")));
            tools.put(def("join_chat",
                    "Join a public channel/group by exact username, or by invite link (https://t.me/+...). Membership is verified with the server before joined=true is reported; a false claim is never returned.",
                    props(prop("chat", "string", "username without @, or invite link (required)"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat")));
            tools.put(def("search_messages",
                    "Search message text across all chats (omit chat) or inside one explicitly named chat. Returns matching messages with chat ids.",
                    props(prop("query", "string", "text to find (required)"),
                            prop("chat", "string", "optional exact username or dialog id; omit for a global search"),
                            prop("account", "integer", ACCOUNT)),
                    req("query")));
            tools.put(def("search_chats",
                    "Search only the user's own dialogs by name/username (local). For new public channels/groups/bots use global_search. Read-only.",
                    props(prop("query", "string", "name or username to find (required)"),
                            prop("account", "integer", ACCOUNT)),
                    req("query")));
            tools.put(def("global_search",
                    "Search ALL of Telegram (public channels, groups, bots, users) by name/username. Results include dialog_id (usable directly in read_messages/chat_info/open_chat), type, username, subscriber/member count and joined flag. Workflow: global_search -> chat_info/read_messages on a result -> paginate with before_id. Read-only.",
                    props(prop("query", "string", "name or username to find (required)"),
                            prop("limit", "integer", "how many results, default 20, max 50"),
                            prop("broadcasts", "boolean", "true to return only channels"),
                            prop("bots", "boolean", "true to return only bots"),
                            prop("account", "integer", ACCOUNT)),
                    req("query")));
            tools.put(def("open_chat",
                    "Open one explicitly named chat on the phone screen (make it visible for screenshots and UI control). Accepts exact username, numeric dialog id (including a monoforum direct-messages id from chat_info), or a t.me link (t.me/<channel>?direct opens direct messages). direct=true on a channel opens its direct-messages (monoforum) screen. When the show-agent-work setting is off, nothing is opened and the result honestly reports opened=false with screen_state=show_agent_work_off. Read-only apart from navigation.",
                    props(prop("chat", "string", CHAT),
                            prop("direct", "boolean", "true to open a channel's direct messages (monoforum) screen"),
                            prop("sender", "string", "with direct=true: sender thread (managers only)"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat")));
            tools.put(def("set_profile",
                    "Change the current account's profile. Provide any subset of: first_name/last_name (name), bio, username (without @), photo_path (image path on the phone) or photo_data_base64+photo_file_name. Only provided fields are changed, one server request each; the combined per-field results are returned honestly.",
                    props(prop("first_name", "string", "new first name"),
                            prop("last_name", "string", "new last name"),
                            prop("bio", "string", "new bio/about text"),
                            prop("username", "string", "new username without @"),
                            prop("photo_path", "string", "image file path on the phone"),
                            prop("photo_data_base64", "string", "base64-encoded profile photo bytes"),
                            prop("photo_file_name", "string", "file name for photo_data_base64"),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("manage_folders",
                    "Manage chat folders: action=list (all folders with ids), create (folder_name), add/remove (folder_id + chat as exact username or dialog id). Results are the server folder state.",
                    props(prop("action", "string", "\"list\", \"create\", \"add\" or \"remove\" (required)"),
                            prop("folder_id", "integer", "folder id, needed for add/remove"),
                            prop("folder_name", "string", "folder name, needed for create"),
                            prop("chat", "string", "exact username or dialog id, needed for add/remove"),
                            prop("account", "integer", ACCOUNT)),
                    req("action")));
            // ---- velo34: contract-API tools (stateless per account) ----
            tools.put(def("velo_status",
                    "Server status for orientation: app version, MCP port, tool count, selected account, logged-in account count, used_accounts (how many are marked Used Accounts; list_accounts shows which, used_only=true filters), current live-changes seq cursor (use as since in wait_changes), server time. Read-only, fast. Call this first when unsure what is connected.",
                    props(prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("get_me",
                    "The account's own user object (id, names, username, phone, premium/verified flags, photo presence). Read-only.",
                    props(prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("get_dialogs_page",
                    "One page of dialogs straight from Telegram (messages.getDialogs), newest first, with unread counts, draft, folder_ids, muted/pinned/archived state and last_message. Cursor pagination: pass next_offset_date/next_offset_id/next_offset_peer from the previous result until is_fully_loaded=true. folder_id filters by folder (see list_folders); archived=true reads the Archived folder. The app-internal virtual Velo-AI dialog (4242424242) is excluded, same as list_chats. Read-only.",
                    props(prop("limit", "integer", "page size, default 50, max 100"),
                            prop("offset_date", "integer", "cursor: next_offset_date of previous page"),
                            prop("offset_id", "integer", "cursor: next_offset_id of previous page"),
                            prop("offset_peer", "integer", "cursor: next_offset_peer dialog id of previous page"),
                            prop("folder_id", "integer", "only dialogs in this folder"),
                            prop("archived", "boolean", "true for the Archived folder"),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("read_history",
                    "Fast history page for one chat by dialog id (single messages.getHistory call, text/entities/media metadata only, never media bytes). Newest first. Pagination to the FIRST message: repeat with offset_id = next_offset_id of the previous page until has_more=false. limit default 50, max 100. Works for bot/private chats and public channels not joined. A monoforum direct-messages dialog id (from chat_info) is accepted directly, and direct=true on a channel reads its direct messages (sender selects one sender thread for managers). Read-only.",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            prop("limit", "integer", "page size, default 50, max 100"),
                            prop("offset_id", "integer", "cursor: only messages older than this id (next_offset_id of previous page); omit for newest"),
                            prop("direct", "boolean", "true to read a channel's direct messages (monoforum)"),
                            prop("sender", "string", "with direct=true: sender thread (managers only)"),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("get_message",
                    "Fetch ONE message by id from an explicit chat, full contract shape (text, entities, reply/forward info, reactions, inline buttons with callback data, media metadata incl. poll options). Bot/private messages included. Read-only.",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            prop("message_id", "integer", "message id (required)"),
                            prop("account", "integer", ACCOUNT)),
                    req("message_id")));
            tools.put(def("get_messages_by_id",
                    "Fetch up to 100 messages by id from one explicit chat in one call (missing/invisible ids are simply absent from the result). Same message shape as get_message. Read-only.",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            propArray("message_ids", "message ids to fetch, 1..100 (required)"),
                            prop("account", "integer", ACCOUNT)),
                    req("message_ids")));
            tools.put(def("get_peer",
                    "Full peer object for one dialog id: user/chat object plus full{about, members_count, online_count, linked_chat_id, blocked, pinned_msg_id, common_chats_count, birthday, personal_channel_id}. Read-only.",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("search_peers",
                    "Search people/chats by name or username: your own dialogs first, then global Telegram results, each with dialog id and joined flag. Read-only. (search_chats = own dialogs only, global_search = public only.)",
                    props(prop("query", "string", "name or username to find (required)"),
                            prop("account", "integer", ACCOUNT)),
                    req("query")));
            tools.put(def("search_messages_page",
                    "Search message text with cursor pagination: omit chat/chat_id for global search, or name one chat. Repeat with offset_id = next_offset_id until has_more=false. Returns total count. Read-only.",
                    props(prop("query", "string", "text to find (required)"),
                            prop("chat_id", "integer", "optional chat to search inside: " + CHAT_ID),
                            prop("chat", "string", "optional chat username instead of chat_id"),
                            prop("limit", "integer", "page size, default 50, max 100"),
                            prop("offset_id", "integer", "cursor: next_offset_id of previous page"),
                            prop("account", "integer", ACCOUNT)),
                    req("query")));
            tools.put(def("pin_message",
                    "Pin (pinned=true) or unpin (pinned=false) one message in an explicitly named chat. Silent pin (no notification). Server-verified: Telegram errors are returned verbatim.",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            prop("message_id", "integer", "message id (required)"),
                            prop("pinned", "boolean", "true to pin, false to unpin (required)"),
                            prop("account", "integer", ACCOUNT)),
                    req("message_id", "pinned")));
            tools.put(def("vote_poll",
                    "Vote in a poll message in an explicitly named chat. options: array of option indexes as strings (\"0\", \"1\", ...) or the base64 option values from get_message media.poll.options[].option. Multiple options only for multiple-choice polls. retract=true removes your vote. Server-verified, verbatim Telegram errors.",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            prop("message_id", "integer", "poll message id (required)"),
                            propStringArray("options", "option indexes as strings (\"0\",\"1\") or base64 option values from get_message"),
                            prop("retract", "boolean", "true to retract your vote (options ignored)"),
                            prop("account", "integer", ACCOUNT)),
                    req("message_id")));
            tools.put(def("report",
                    "Report ONE post/message or ONE whole chat to Telegram, from one account (account is optional and defaults to the currently selected account), with Telegram's own report reasons. Target is explicit and single: link (t.me/<username>/<message_id>, private t.me/c/<channel_id>/<message_id>, or t.me/<username> for the whole chat), OR chat/chat_id + message_id, OR chat/chat_id alone for the whole peer. reason: spam|fake|violence|child_abuse|pornography|copyright|illegal_drugs|personal_details|geo_irrelevant|other. explanation is the optional free-text comment: it is submitted when Telegram offers a comment stage (some reasons require it; then the error code is explanation_required and nothing was submitted yet, retry with explanation). Requires confirm=true. There is deliberately NO bulk/mass reporting and no multi-account mode: one call = one report. Success is only reported when Telegram answers reportResultReported (reported=true, option_path_chosen shows the exact server options picked, explanation_sent says whether the comment was attached). The reason is auto-matched only at the first option level; deeper sub-options always need an explicit choice: the error (code report_option_choice_required, reported=false) lists the exact options, retry with option_path = option_path_chosen + one exact option text. On timeout the result is code=timeout with reported=\"unknown\" (the report may already have been filed; do not blindly retry). Telegram errors are verbatim.",
                    props(prop("link", "string", "t.me post/chat link: https://t.me/<username>/<message_id>, https://t.me/c/<channel_id>/<message_id> (private), or https://t.me/<username> (whole chat). Invite links (t.me/+...) cannot be reported."),
                            prop("chat", "string", "alternative to link: " + CHAT),
                            prop("chat_id", "integer", "alternative to link: " + CHAT_ID),
                            prop("message_id", "integer", "message to report, with chat/chat_id; omit to report the whole chat/peer"),
                            prop("reason", "string", "spam|fake|violence|child_abuse|pornography|copyright|illegal_drugs|personal_details|geo_irrelevant|other (required unless option_path is given)"),
                            prop("explanation", "string", "optional free-text explanation/comment for the report, max 1024 chars; submitted when Telegram offers a comment stage (required by Telegram for some reasons)"),
                            propStringArray("option_path", "exact Telegram option texts, level by level from the first choice; use the options list from a report_option_choice_required error"),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this single report"),
                            prop("account", "integer", ACCOUNT)),
                    req("confirm")));
            tools.put(def("send_typing",
                    "Send a typing/action indicator to an explicitly named chat. action: typing (default), cancel, record_audio, upload_photo, upload_video, upload_document, choose_sticker. One shot: Telegram shows it for a few seconds; repeat to keep it alive.",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            prop("action", "string", "typing|cancel|record_audio|upload_photo|upload_video|upload_document|choose_sticker"),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("get_draft",
                    "Read the saved draft text of one explicitly named chat (draft=null when none). Read-only.",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("set_draft",
                    "Save a draft text for one explicitly named chat (shows in the phone app and syncs via Telegram). Empty text clears the draft. Server-verified.",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            prop("text", "string", "draft text; empty string clears (required)"),
                            prop("account", "integer", ACCOUNT)),
                    req("text")));
            tools.put(def("set_dialog_flags",
                    "Set several dialog flags of one explicitly named chat in one call: pinned, archived, muted, unread_mark (booleans; pass at least one). Each applied flag is verified; first failure aborts with its verbatim error. Single-flag tools set_dialog_pin/mute/archive also exist.",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            prop("pinned", "boolean", "pin/unpin in chat list"),
                            prop("archived", "boolean", "archive/unarchive"),
                            prop("muted", "boolean", "mute forever/unmute"),
                            prop("unread_mark", "boolean", "true marks unread, false marks read"),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("list_folders",
                    "List chat folders with id, title, member chat_ids, pinned_ids, emoticon. Read-only. (manage_folders add/remove works per chat; edit_folder replaces membership wholesale.)",
                    props(prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("edit_folder",
                    "Create a folder (omit folder_id, title required) or edit one (folder_id + optional title and/or chat_ids = FULL new membership list, replacing the old one). Editing an existing folder requires confirm=true. Saved locally and pushed to Telegram; server rejection is reported verbatim.",
                    props(prop("folder_id", "integer", "existing folder id; omit to create"),
                            prop("title", "string", "folder title (required when creating)"),
                            propLongArray("chat_ids", "FULL new membership: dialog ids in this folder"),
                            prop("confirm", "boolean", "MUST be true when editing an existing folder"),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("delete_folder",
                    "DESTRUCTIVE: delete one chat folder by folder_id (chats themselves are untouched). Requires confirm=true. Server-verified.",
                    props(prop("folder_id", "integer", "folder id from list_folders (required)"),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this destructive call"),
                            prop("account", "integer", ACCOUNT)),
                    req("folder_id", "confirm")));
            tools.put(def("reorder_folders",
                    "Set the display order of folders: folder_ids in the desired order (from list_folders). Server-verified.",
                    props(propArray("folder_ids", "folder ids in desired display order (required)"),
                            prop("account", "integer", ACCOUNT)),
                    req("folder_ids")));
            tools.put(def("search_stickers",
                    "Search stickers by query/emoji text. Each result has a STABLE media_id (doc<document_id>, same on every call), document_id, alt, and pack {id,title,short_name,count,index} when known; send with send_sticker{chat, media_id, reply_to?}. For a whole pack in order use list_sticker_packs. No preview images in this tool (list_recent_stickers has previews). Read-only.",
                    props(prop("query", "string", "search text or emoji (required)"),
                            prop("limit", "integer", "how many, default 24, max 50"),
                            prop("account", "integer", ACCOUNT)),
                    req("query")));
            tools.put(def("list_sticker_packs",
                    "List the account's installed sticker packs in pack order. Each pack: id, title, short_name, count, installed/archived/official, and stickers[] in PACK ORDER with stable media_id (doc<document_id>), document_id, pack_index and alt \u2014 so 'send the first sticker of pack X' is stickers[0] deterministically. pack=<title or short_name> returns only that pack. Read-only.",
                    props(prop("pack", "string", "optional pack title or short_name to return only that pack"),
                            prop("limit_packs", "integer", "max packs, default 20, max 100"),
                            prop("limit_stickers", "integer", "max stickers per pack, default 50, max 200"),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("send_media",
                    "Send one media/file to an EXPLICITLY named chat, unified: image (jpg/png by mime_type or file_name) is sent as a photo, everything else as a document; as_document=true forces document. Provide data_base64+file_name (max 32 MiB decoded) OR path of a file already on the phone (any size Telegram accepts). Optional caption and reply_to. Server-verified: returns message_id. No default target exists.",
                    props(prop("chat", "string", CHAT),
                            prop("data_base64", "string", "base64-encoded bytes, max 32 MiB decoded"),
                            prop("path", "string", "file path on the phone (alternative to data_base64)"),
                            prop("file_name", "string", "file name, e.g. photo.jpg / report.pdf (required with data_base64)"),
                            prop("mime_type", "string", "optional MIME type, e.g. image/jpeg; guessed from file_name when omitted"),
                            prop("as_document", "boolean", "true to send even images as a document file"),
                            prop("caption", "string", "optional caption text"),
                            prop("reply_to", "integer", "optional message id to reply to"),
                            prop("allow_paid_stars", "boolean", "true only with explicit consent to pay stars"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat")));
            tools.put(def("get_message_media",
                    "Download the media of ONE message (photo/video/audio/voice/file/sticker/GIF, incl. bot and private chats and webpage/game preview media) and return it ONLY to this MCP caller: image/audio content block, or an embedded resource blob for other files, plus a metadata text block (mime, file_name, bytes). It is NEVER sent to any Telegram chat and has no send target. Already-downloaded files return immediately from the phone copy. thumb=true returns the small thumbnail instead. only_if_downloaded=true never starts a download: returns downloaded=false with sizes when the file is not complete on the phone. max_bytes caps the returned size (default 8 MiB, max 32 MiB); larger files error with their real size so you can retry with thumb or a bigger cap. wait_ms bounds download waiting (default 45000).",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            prop("message_id", "integer", "message id carrying the media (required)"),
                            prop("thumb", "boolean", "true for the thumbnail image instead of the full file"),
                            prop("only_if_downloaded", "boolean", "true to only serve the already-downloaded phone copy, never download"),
                            prop("max_bytes", "integer", "max returned bytes, default 8388608, max 33554432"),
                            prop("wait_ms", "integer", "max download wait, default 45000, max 90000"),
                            prop("account", "integer", ACCOUNT)),
                    req("message_id")));
            tools.put(def("get_peer_avatar",
                    "Profile photo of one user/bot/group/channel as an image content block, returned ONLY to this MCP caller, never sent to any chat. Errors clearly when the peer has no photo or it is not downloaded yet (retry). Read-only.",
                    props(prop("chat_id", "integer", CHAT_ID),
                            prop("chat", "string", "alternative to chat_id: " + CHAT),
                            prop("account", "integer", ACCOUNT)),
                    req()));
            tools.put(def("wait_changes",
                    "Live changes feed (long-poll). First call WITHOUT since: returns the current seq cursor immediately. Then call with since=<seq> and wait_ms (default 20000, max 25000): blocks until events arrive or the wait expires, returns events[] (new_message/edit/delete/read/typing/presence/dialog, each with seq, account, chat_id, message/message_ids when known; gap=true means your cursor fell out of the buffer: refetch state) and the new seq to pass next time. account omitted = selected account; account=-1 = ALL logged-in accounts. Read-only; this is how you watch for new messages without polling read_messages.",
                    props(prop("since", "integer", "seq cursor from the previous wait_changes/velo_status; omit to get the current cursor"),
                            prop("wait_ms", "integer", "long-poll wait, default 20000, max 25000"),
                            prop("chat_id", "integer", "optional: typing names are included for this dialog"),
                            prop("account", "integer", ACCOUNT + " Special: -1 = all accounts.")),
                    req()));
            tools.put(def("dump_screen",
                    "FULL UI CONTROL: dump every visible element of the current screen — text, content description, class, bounds [left,top,right,bottom] in screen pixels, clickable/long_clickable/scrollable/editable/enabled/selected/checked flags, and window index — including dialogs, popup menus and bottom sheets when separate-window reading works. If separate windows cannot be read on this device the result says so explicitly (all_windows_readable=false) instead of silently returning only the main window. Elements carry index i for tap/long_press. Read-only.",
                    props(prop("max_elements", "integer", "max elements to return, default 140, max 250"),
                            prop("wake_screen", "boolean", "default false. true briefly wakes a powered-off display before dumping (otherwise elements_total is 0). Never bypasses lock screen.")),
                    req()));
            tools.put(def("tap",
                    "FULL UI CONTROL: tap a UI element by visible text/content description, by element index i from dump_screen, or by screen coordinates x,y. Real touch events, so it works on any element: chat profile header, Members tab, three-dot menu, toggles/switches, sliders, checkboxes, radio buttons, tabs, search fields, media picker, settings pages, admin panels, dialog options and confirm buttons. After the tap the screen is re-read and the result reports whether it changed and what is now visible. DESTRUCTIVE elements (delete/log out/pay/leave/block and Persian equivalents) are REFUSED before dispatch for text, index AND coordinates unless confirm=true (alias allow_destructive=true).",
                    props(prop("text", "string", "visible text or content description to tap"),
                            prop("index", "integer", "element index i from dump_screen"),
                            prop("x", "integer", "screen x coordinate in pixels"),
                            prop("y", "integer", "screen y coordinate in pixels"),
                            prop("confirm", "boolean", "true ONLY when the user explicitly ordered this exact destructive tap"),
                            prop("allow_destructive", "boolean", "alias of confirm")),
                    req()));
            tools.put(def("long_press",
                    "FULL UI CONTROL: long-press an element by text, dump_screen index, or x,y (context menus, message menus). Same destructive confirmation rule as tap (confirm=true required, enforced before dispatch for every addressing mode). Returns the verified new screen.",
                    props(prop("text", "string", "visible text or content description"),
                            prop("index", "integer", "element index i from dump_screen"),
                            prop("x", "integer", "screen x coordinate in pixels"),
                            prop("y", "integer", "screen y coordinate in pixels"),
                            prop("confirm", "boolean", "true ONLY when the user explicitly ordered this exact destructive action"),
                            prop("allow_destructive", "boolean", "alias of confirm")),
                    req()));
            tools.put(def("swipe",
                    "FULL UI CONTROL: swipe/scroll the current screen in a direction (up/down/left/right; up = finger swipe up, content scrolls down) or between two points x1,y1 -> x2,y2. Returns the verified new screen.",
                    props(prop("direction", "string", "\"up\", \"down\", \"left\" or \"right\""),
                            prop("x1", "integer", "start x"), prop("y1", "integer", "start y"),
                            prop("x2", "integer", "end x"), prop("y2", "integer", "end y"),
                            prop("duration_ms", "integer", "swipe duration, default 350, max 3000")),
                    req()));
            tools.put(def("press_back",
                    "FULL UI CONTROL: press Back — dismisses an open menu/dialog/bottom sheet first, otherwise goes to the previous screen. Returns the verified new screen.",
                    props(), req()));
            tools.put(def("type_text",
                    "FULL UI CONTROL: type text into the focused input field (search box, message field, any form; tap the field first if needed). clear_first=true replaces the existing content. Returns the verified new screen with the field's current text.",
                    props(prop("text", "string", "text to type (required)"),
                            prop("clear_first", "boolean", "true to replace the field content")),
                    req("text")));
            tools.put(def("wait_screen",
                    "FULL UI CONTROL: wait until text appears on screen (or, with no text, until the screen changes), up to timeout_ms. Returns found plus the current screen dump. Read-only.",
                    props(prop("text", "string", "text to wait for"),
                            prop("timeout_ms", "integer", "default 5000, max 20000")),
                    req()));
        } catch (Exception e) {
            // definitions() is built once at class load paths; a failure here
            // is a programming error, surfaced as an empty list by the caller.
            throw new IllegalStateException(e);
        }
        return tools;
    }

    private static JSONObject def(String name, String description,
                                    JSONObject properties, JSONArray required)
            throws Exception {
        JSONObject schema = new JSONObject();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", true);
        JSONObject tool = new JSONObject();
        tool.put("name", name);
        tool.put("description", description);
        tool.put("inputSchema", schema);
        return tool;
    }

    private static JSONObject props(JSONObject... items) throws Exception {
        JSONObject properties = new JSONObject();
        for (JSONObject item : items) {
            properties.put(item.getString("__name"), item.getJSONObject("__schema"));
        }
        return properties;
    }

    private static JSONObject prop(String name, String type, String description)
            throws Exception {
        JSONObject schema = new JSONObject();
        schema.put("type", type);
        schema.put("description", description);
        JSONObject wrapper = new JSONObject();
        wrapper.put("__name", name);
        wrapper.put("__schema", schema);
        return wrapper;
    }

    private static JSONObject propArray(String name, String description)
            throws Exception {
        JSONObject schema = new JSONObject();
        schema.put("type", "array");
        JSONObject items = new JSONObject();
        items.put("type", "integer");
        schema.put("items", items);
        schema.put("description", description);
        JSONObject wrapper = new JSONObject();
        wrapper.put("__name", name);
        wrapper.put("__schema", schema);
        return wrapper;
    }

    private static JSONObject propStringArray(String name, String description)
            throws Exception {
        JSONObject schema = new JSONObject();
        schema.put("type", "array");
        JSONObject items = new JSONObject();
        items.put("type", "string");
        schema.put("items", items);
        schema.put("description", description);
        JSONObject wrapper = new JSONObject();
        wrapper.put("__name", name);
        wrapper.put("__schema", schema);
        return wrapper;
    }

    private static JSONObject propLongArray(String name, String description)
            throws Exception {
        // JSON Schema has no int64 type; dialog ids fit in "integer".
        return propArray(name, description);
    }

    private static JSONArray req(String... names) {
        JSONArray required = new JSONArray();
        for (String n : names) {
            required.put(n);
        }
        return required;
    }

    // ------------------------------------------------------------------
    // Execution
    // ------------------------------------------------------------------

    /**
     * Executes one MCP tool call and returns the MCP result object:
     * {content:[{type:text,...} (+ image blocks)], isError, structuredContent?}.
     * Never throws: every failure is an isError result with the real message.
     */
    public static JSONObject callTool(String name, JSONObject args) {
        try {
            if (args == null) {
                args = new JSONObject();
            }
            if (name == null || name.isEmpty()) {
                return errorResult("tool name is missing",
                        "invalid_arguments");
            }
            // velo40 Add-Account login: handled before account
            // resolution on purpose. login_start's "phone" is the
            // NEW number to log in, not an existing account lookup,
            // and the flow runs on its own reserved free slot.
            if (VeloLogin.isLoginTool(name)) {
                return resultToMcp(VeloLogin.call(name, args)
                        .toString());
            }
            int account = "wait_changes".equals(name)
                    && args.optInt("account", 0) == -1
                    ? -1 : resolveAccount(args);

            // Screenshot: image goes ONLY to this caller. This path has no
            // Telegram-send code at all (captureScreenshotOnly only captures).
            if ("take_screenshot".equals(name)) {
                return screenshotResult(account, args);
            }

            if (isContractTool(name)) {
                return contractResult(name, args, account);
            }
            if ("mark_read".equals(name) && args.optInt("max_id", 0) > 0) {
                String safety = explicitTargetError(name, args, "chat",
                        account);
                if (safety != null) {
                    return errorResult(safety, "safety_refused");
                }
                String[] error = new String[1];
                JSONObject idArgs = new JSONObject();
                idArgs.put("chat", args.optString("chat", ""));
                long chatId = resolveChatId(name, idArgs, account, error);
                if (chatId == 0) {
                    return errorResult(error[0], "safety_refused");
                }
                JSONObject body = new JSONObject();
                body.put("account", account);
                body.put("chat", chatId);
                body.put("max_id", args.optInt("max_id", 0));
                JSONObject out = phoneApi(VeloHttp.Method.POST,
                        "/api/tg/read", null, body, error);
                return out == null
                        ? errorResult(error[0], "telegram_error")
                        : resultToMcp(out.toString());
            }
            normalizeChatArg(args, "chat", account);
            normalizeChatArg(args, "from_chat", account);
            normalizeChatArg(args, "to_chat", account);
            String internal = internalName(name);
            if (internal == null) {
                return errorResult("unknown tool: " + name
                        + " (call tools/list for the full list)",
                        "unknown_tool");
            }

            String safetyError = checkSafety(name, args, account);
            if (safetyError != null) {
                return errorResult(safetyError, "safety_refused");
            }

            // Multi-field profile change is four internal tools combined.
            if ("set_profile".equals(name)) {
                return setProfileResult(args, account);
            }

            // Base64 uploads from the laptop: decode on the phone, then the
            // existing filePath tools do the (verified) sending.
            if ("send_photo".equals(name) || "send_file".equals(name)) {
                String decodeError = materializeUpload(args,
                        "send_photo".equals(name) ? "photo.jpg" : "file.bin");
                if (decodeError != null) {
                    return errorResult(decodeError, "invalid_arguments");
                }
            }

            // Destructive UI taps: confirm is the MCP flag name; the tool
            // layer and VeloAiUi accept allow_destructive as well.
            if (("tap".equals(name) || "long_press".equals(name))
                    && args.optBoolean("confirm", false)) {
                args.put("allow_destructive", true);
            }

            // Sticker/GIF lists: preview images queued on this thread are
            // returned to the MCP caller as image content blocks.
            if ("list_recent_stickers".equals(internal)
                    || "list_saved_gifs".equals(internal)
                    || "search_gifs".equals(internal)) {
                String json = runInternalCapture(internal, args, account);
                List<VeloAiController.PendingImage> images =
                        VeloAiController.getInstance().drainThreadImages();
                return withPreviewImages(json, images);
            }

            JSONObject wakeInfo = null;
            if ("dump_screen".equals(name)) {
                wakeInfo = maybeWakeScreen(args);
            }
            String resultJson = runInternal(internal, args, account);
            if (wakeInfo != null) {
                try {
                    JSONObject parsed = new JSONObject(resultJson);
                    parsed.put("screen_was_off",
                            wakeInfo.optBoolean("screen_was_off"));
                    parsed.put("wake_requested",
                            wakeInfo.optBoolean("wake_requested"));
                    parsed.put("screen_on",
                            wakeInfo.optBoolean("screen_on"));
                    resultJson = parsed.toString();
                } catch (Exception ignored) {
                }
            }
            return resultToMcp(resultJson);
        } catch (Exception e) {
            String message = e.getMessage() == null ? "tool call failed"
                    : e.getMessage();
            if ("report".equals(name)
                    && !message.contains("not logged in")) {
                // velo38 audit: an unexpected failure mid-report
                // cannot honestly claim reported=false.
                return errorResult(message + " (the report may "
                        + "already have been filed; do not blindly "
                        + "retry)", "telegram_error", "unknown");
            }
            return errorResult(message,
                    message.contains("not logged in")
                            ? "invalid_arguments" : "telegram_error");
        }
    }

    /**
     * velo28 web API entry point: same execution and safety locks as
     * {@link #callTool}, but returns the plain parsed JSON result (the
     * internal tool object) instead of the MCP envelope. Sticker/GIF
     * preview images (returned to MCP callers as image blocks) are
     * attached as "_images": [{mime, data}] base64 entries in list
     * order. Errors come back as {ok:false, error:"..."}.
     */
    public static JSONObject callDataTool(String name, JSONObject args) {
        try {
            JSONObject result = callTool(name, args);
            JSONArray content = result.optJSONArray("content");
            JSONObject parsed = null;
            JSONArray images = new JSONArray();
            String firstText = "";
            if (content != null) {
                for (int i = 0; i < content.length(); i++) {
                    JSONObject block = content.optJSONObject(i);
                    if (block == null) {
                        continue;
                    }
                    String type = block.optString("type", "");
                    if ("image".equals(type)) {
                        JSONObject img = new JSONObject();
                        img.put("mime", block.optString("mimeType",
                                "image/png"));
                        img.put("data", block.optString("data", ""));
                        images.put(img);
                    } else if ("text".equals(type)) {
                        String text = block.optString("text", "");
                        if (firstText.isEmpty()) {
                            firstText = text;
                        }
                        if (parsed == null) {
                            try {
                                JSONObject candidate = new JSONObject(text);
                                if (candidate.has("ok")) {
                                    parsed = candidate;
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
            }
            JSONObject structured = result.optJSONObject("structuredContent");
            if (structured != null) {
                parsed = structured;
            }
            JSONObject out = parsed != null ? parsed : new JSONObject();
            if (parsed == null) {
                out.put("ok", !result.optBoolean("isError", true));
                out.put("error", firstText.isEmpty() ? "tool failed"
                        : firstText);
                out.put("code", "telegram_error");
            }
            if (images.length() > 0) {
                out.put("_images", images);
            }
            return out;
        } catch (Exception e) {
            JSONObject out = new JSONObject();
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? "tool failed"
                        : e.getMessage());
                out.put("code", "telegram_error");
            } catch (Exception ignored) {
            }
            return out;
        }
    }

// ------------------------------------------------------------------
    // velo34 contract tools: reuse VeloPhoneApi / VeloWebApi in-process
    // via synthetic requests. No duplicated Telegram logic, same safety
    // locks (explicit target, confirm for destructive, media/screenshot
    // bytes only ever return to this caller).
    // ------------------------------------------------------------------

    private static boolean isContractTool(String name) {
        switch (name) {
            case "velo_status":
            case "get_me":
            case "get_dialogs_page":
            case "read_history":
            case "get_message":
            case "get_messages_by_id":
            case "get_peer":
            case "search_peers":
            case "search_messages_page":
            case "pin_message":
            case "vote_poll":
            case "report":
            case "send_typing":
            case "get_draft":
            case "set_draft":
            case "set_dialog_flags":
            case "list_folders":
            case "edit_folder":
            case "delete_folder":
            case "reorder_folders":
            case "search_stickers":
            case "send_media":
            case "get_message_media":
            case "get_peer_avatar":
            case "wait_changes":
                return true;
            default:
                return false;
        }
    }

    /**
     * Bounded per-tool timeout (seconds) enforced by VeloMcpServer.
     * Reads 45, sends/uploads 90, report 120 (6 steps x 10 s plus
     * resolution), media and long-poll follow their own wait
     * parameter plus slack.
     */
    public static long timeoutSeconds(String name, JSONObject args) {
        if (args == null) {
            args = new JSONObject();
        }
        switch (name == null ? "" : name) {
            case "wait_changes":
                return clampLong(args.optLong("wait_ms", 20000) / 1000 + 15,
                        15, 40);
            case "get_message_media":
                return clampLong(args.optLong("wait_ms", 45000) / 1000 + 15,
                        20, 105);
            case "report":
                // velo38 audit: up to 6 report steps x 10 s plus
                // target resolution must fit, with slack.
                return 120;
            case "login_start":
            case "login_code":
            case "login_password":
            case "login_signup":
            case "login_resend":
                // velo40: one bounded 25 s Telegram request (SRP
                // password check may add a getPassword retry) plus
                // on-phone finish/switch work.
                return 90;
            case "login_status":
            case "login_cancel":
                return 30;
            case "react":
            case "get_allowed_reactions":
            case "send_photo":
            case "send_file":
            case "send_media":
            case "forward_messages":
            case "join_chat":
            case "start_bot":
            case "set_profile":
            case "take_screenshot":
                return 90;
            case "velo_status":
            case "get_me":
            case "send_typing":
            case "get_draft":
            case "list_accounts":
            case "current_account":
            case "get_current_chat":
                return 30;
            default:
                return 60;
        }
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * telegram-tt -(10^12+id) and Bot-API -100... -> -channel_id, but
     * a monoforum dialog id (same shape) is preserved (velo36).
     */
    private static long normalizeDialogId(int account, long chatId) {
        return VeloAiTools.normalizeDialogId(account, chatId);
    }

    /** Rewrites a numeric chat argument to canonical dialog-id form. */
    private static void normalizeChatArg(JSONObject args, String key,
                                         int account) {
        String value = args.optString(key, "").trim();
        if (value.isEmpty()) {
            return;
        }
        try {
            long parsed = Long.parseLong(value);
            long normalized = normalizeDialogId(account, parsed);
            if (normalized != parsed) {
                args.put(key, String.valueOf(normalized));
            }
        } catch (Exception ignored) {
            // Username form: leave untouched.
        }
    }

    /**
     * Resolves chat_id/chat to a dialog id, or 0 with error[0] set.
     * Explicit target only: ambiguous values are refused, never guessed.
     */
    private static long resolveChatId(String tool, JSONObject args,
                                      int account, String[] error)
            throws Exception {
        long chatId = args.optLong("chat_id", 0);
        if (chatId != 0) {
            return normalizeDialogId(account, chatId);
        }
        String chat = args.optString("chat", "");
        if (isAmbiguousTarget(chat)) {
            error[0] = tool + " refused: name the chat explicitly with "
                    + "chat_id (numeric dialog id) or chat (exact username "
                    + "without @, or \"saved\"). There is no default or "
                    + "current-chat target over MCP. "
                    + candidatesText(account);
            return 0;
        }
        if (isVeloAiTarget(chat)) {
            error[0] = tool + " refused: the Velo-AI chat itself is not a "
                    + "valid MCP target.";
            return 0;
        }
        String trimmed = chat.trim();
        if (trimmed.equalsIgnoreCase("saved")) {
            return UserConfig.getInstance(account).getClientUserId();
        }
        try {
            return normalizeDialogId(account, Long.parseLong(trimmed));
        } catch (NumberFormatException ignored) {
            // Username: resolve through the proven chat_info tool, which
            // returns the canonical dialog id in "id".
        }
        JSONObject infoArgs = new JSONObject();
        infoArgs.put("chat", trimmed);
        infoArgs.put("account", account);
        JSONObject info = runInternalJson("get_chat_info", infoArgs, account);
        long id = info.optLong("id", 0);
        if (!info.optBoolean("ok", false) || id == 0) {
            error[0] = tool + " refused: chat \"" + trimmed + "\" could "
                    + "not be resolved: "
                    + info.optString("error", "not found");
            return 0;
        }
        return id;
    }

    /**
     * Parses a t.me report target link into {chatArg, messageId}.
     * velo38 audit: EXACT shapes only, nothing guessed:
     *   [user] [user,msg] [user,topic,msg]
     *   [c,id] [c,id,msg] [c,id,topic,msg]
     *   [s,user] [s,user,msg]
     * Every id segment must be a positive number and the username
     * must contain a letter (a purely numeric "username" is not a
     * username). comment=/thread= query params name a discussion
     * comment, not the post itself, so they are rejected with a
     * clear error instead of being silently stripped (which would
     * report the wrong message). Invite links are refused: they
     * name no reportable peer until joined. Null + error[0] on
     * anything else.
     */
    private static String[] parseReportLink(String link, String[] error) {
        String value = link == null ? "" : link.trim();
        String lower = value.toLowerCase(Locale.US);
        if (lower.startsWith("tg://resolve")) {
            String domain = null;
            int post = 0;
            String query = value.substring(
                    Math.min(value.length(), "tg://resolve".length()));
            for (String pair : query.replace('?', '&').split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = pair.substring(0, eq).trim()
                        .toLowerCase(Locale.US);
                String val = pair.substring(eq + 1).trim();
                if (key.equals("comment") || key.equals("thread")) {
                    error[0] = reportCommentLinkError(link);
                    return null;
                } else if (key.equals("domain")) {
                    domain = val;
                } else if (key.equals("post")) {
                    post = parsePositiveId(val);
                    if (post <= 0) {
                        error[0] = "report: tg:// link post must be "
                                + "a positive message id, got \""
                                + val + "\" in \"" + link + "\"";
                        return null;
                    }
                }
            }
            if (domain == null || !isReportUsername(domain)) {
                error[0] = "report: unrecognized link \"" + link
                        + "\" (tg://resolve needs domain=<username> "
                        + "with a letter in it)";
                return null;
            }
            return new String[]{domain, String.valueOf(post)};
        }
        for (String prefix : new String[]{"https://", "http://"}) {
            if (lower.startsWith(prefix)) {
                value = value.substring(prefix.length());
                lower = lower.substring(prefix.length());
                break;
            }
        }
        String rest = null;
        for (String host : new String[]{"t.me/", "telegram.me/",
                "telegram.dog/"}) {
            if (lower.startsWith(host)) {
                rest = value.substring(host.length());
                break;
            }
        }
        if (rest == null) {
            error[0] = "report: link must be a t.me link "
                    + "(t.me/<username>/<message_id> or "
                    + "t.me/c/<channel_id>/<message_id>), got \""
                    + link + "\"";
            return null;
        }
        int hashAt = rest.indexOf('#');
        if (hashAt >= 0) {
            rest = rest.substring(0, hashAt);
        }
        int queryAt = rest.indexOf('?');
        if (queryAt >= 0) {
            String query = rest.substring(queryAt + 1);
            rest = rest.substring(0, queryAt);
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                String key = (eq >= 0 ? pair.substring(0, eq) : pair)
                        .trim().toLowerCase(Locale.US);
                if (key.equals("comment") || key.equals("thread")) {
                    error[0] = reportCommentLinkError(link);
                    return null;
                }
            }
        }
        if (rest.endsWith("/")) {
            rest = rest.substring(0, rest.length() - 1);
        }
        String[] segments = rest.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            segments[i] = segments[i].trim();
            if (segments[i].isEmpty()) {
                error[0] = reportLinkFormError(link);
                return null;
            }
        }
        String first = segments[0];
        if (first.startsWith("+")
                || first.equalsIgnoreCase("joinchat")) {
            error[0] = "report refused: invite links cannot be "
                    + "reported; join/open the chat first, then "
                    + "report by chat id or post link";
            return null;
        }
        if (first.equalsIgnoreCase("c")) {
            // [c,id] [c,id,msg] [c,id,topic,msg]
            if (segments.length < 2 || segments.length > 4) {
                error[0] = reportLinkFormError(link);
                return null;
            }
            long channelId = parsePositiveLong(segments[1]);
            if (channelId <= 0) {
                error[0] = "report: private link channel id is not "
                        + "a positive number: \"" + link + "\"";
                return null;
            }
            int messageId = 0;
            if (segments.length >= 3) {
                messageId = parsePositiveId(
                        segments[segments.length - 1]);
                if (messageId <= 0
                        || (segments.length == 4
                                && parsePositiveId(segments[2]) <= 0)) {
                    error[0] = reportLinkFormError(link);
                    return null;
                }
            }
            return new String[]{String.valueOf(-channelId),
                    String.valueOf(messageId)};
        }
        if (first.equalsIgnoreCase("s")) {
            // [s,user] [s,user,msg]
            if (segments.length < 2 || segments.length > 3
                    || !isReportUsername(segments[1])) {
                error[0] = reportLinkFormError(link);
                return null;
            }
            int messageId = 0;
            if (segments.length == 3) {
                messageId = parsePositiveId(segments[2]);
                if (messageId <= 0) {
                    error[0] = reportLinkFormError(link);
                    return null;
                }
            }
            return new String[]{segments[1],
                    String.valueOf(messageId)};
        }
        // [user] [user,msg] [user,topic,msg]
        if (segments.length > 3 || !isReportUsername(first)) {
            error[0] = "report: link username is not valid (must "
                    + "contain a letter): \"" + link + "\"";
            return null;
        }
        int messageId = 0;
        if (segments.length >= 2) {
            messageId = parsePositiveId(
                    segments[segments.length - 1]);
            if (messageId <= 0
                    || (segments.length == 3
                            && parsePositiveId(segments[1]) <= 0)) {
                error[0] = reportLinkFormError(link);
                return null;
            }
        }
        return new String[]{first, String.valueOf(messageId)};
    }

    private static String reportLinkFormError(String link) {
        return "report: unrecognized link form \"" + link
                + "\" (expected t.me/<username>[/<topic>]"
                + "/<message_id>, t.me/c/<channel_id>[/<topic>]"
                + "/<message_id>, t.me/s/<username>/<message_id>, "
                + "or t.me/<username> for the whole chat)";
    }

    private static String reportCommentLinkError(String link) {
        return "report refused: \"" + link + "\" has a comment=/"
                + "thread= parameter, which names a discussion "
                + "comment, not the post itself. Report the "
                + "comment by its own chat + message_id (the "
                + "discussion group), or drop the parameter to "
                + "report the post.";
    }

    /** Username shape plus at least one letter (not all digits/_). */
    private static boolean isReportUsername(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_]{3,}")) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                return true;
            }
        }
        return false;
    }

    private static int parsePositiveId(String value) {
        long parsed = parsePositiveLong(value);
        return parsed > 0 && parsed <= Integer.MAX_VALUE
                ? (int) parsed : -1;
    }

    private static long parsePositiveLong(String value) {
        if (value == null || !value.matches("[0-9]+")) {
            return -1;
        }
        try {
            long parsed = Long.parseLong(value);
            return parsed > 0 ? parsed : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static VeloHttp.Request synthetic(VeloHttp.Method method,
                                              String uri,
                                              Map<String, String> parms,
                                              JSONObject body) {
        return new VeloHttp.Request(method, uri,
                parms == null ? new LinkedHashMap<>() : parms,
                new LinkedHashMap<>(),
                body == null ? new byte[0]
                        : body.toString().getBytes(StandardCharsets.UTF_8),
                "mcp");
    }

    private static Map<String, String> parms(Object... keyValues) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            if (keyValues[i + 1] != null) {
                map.put(String.valueOf(keyValues[i]),
                        String.valueOf(keyValues[i + 1]));
            }
        }
        return map;
    }

    /**
     * Calls one contract endpoint in-process and returns its JSON, or
     * null with error[0] = verbatim endpoint/Telegram error.
     */
    private static final ThreadLocal<String> LAST_PHONE_ERROR_CODE =
            new ThreadLocal<>();

    private static JSONObject phoneApi(VeloHttp.Method method, String uri,
                                       Map<String, String> parms,
                                       JSONObject body, String[] error)
            throws Exception {
        VeloHttp.Response response = VeloPhoneApi.handle(
                synthetic(method, uri, parms, body));
        if (response == null) {
            error[0] = "internal: no contract route for " + uri;
            return null;
        }
        String text = new String(response.body, StandardCharsets.UTF_8);
        JSONObject parsed;
        try {
            parsed = new JSONObject(text);
        } catch (Exception e) {
            error[0] = "contract endpoint " + uri + " returned HTTP "
                    + response.status + " with a non-JSON body";
            return null;
        }
        if (response.status >= 400 || !parsed.optBoolean("ok", false)) {
            error[0] = parsed.optString("error",
                    "HTTP " + response.status + " from " + uri);
            LAST_PHONE_ERROR_CODE.set(parsed.optString("code",
                    "telegram_error"));
            return null;
        }
        return parsed;
    }

    private static JSONObject contractResult(String name, JSONObject args,
                                             int account) throws Exception {
        String[] error = new String[1];
        JSONObject out;
        switch (name) {
            case "velo_status": {
                out = new JSONObject();
                out.put("ok", true);
                String version = "";
                try {
                    version = ApplicationLoader.applicationContext
                            .getPackageManager().getPackageInfo(
                                    ApplicationLoader.applicationContext
                                            .getPackageName(), 0).versionName;
                } catch (Throwable ignored) {
                }
                out.put("version", version == null ? "" : version);
                out.put("mcp_port", VeloAiConfig.MCP_PORT);
                out.put("tools", definitions().length());
                out.put("selected_account", UserConfig.selectedAccount);
                int loggedIn = 0;
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (UserConfig.getInstance(a).isClientActivated()) {
                        loggedIn++;
                    }
                }
                out.put("logged_in_accounts", loggedIn);
                out.put("used_accounts", VeloAiTools.usedAccountCount());
                out.put("account_slots_total", UserConfig.MAX_ACCOUNT_COUNT);
                out.put("account_slots_note", "account values are SLOT "
                        + "indexes (0.." + (UserConfig.MAX_ACCOUNT_COUNT - 1)
                        + "), non-contiguous: logged_in_accounts is the "
                        + "count of filled slots, not the highest slot. "
                        + "Use list_accounts for the exact slot values.");
                out.put("changes_seq", VeloWebEvents.currentSeq());
                out.put("server_time_ms", System.currentTimeMillis());
                out.put("note", "account params are stateless per request "
                        + "and never switch the phone's selected account; "
                        + "dialog ids: user +id, group -chat_id, channel "
                        + "-channel_id");
                return resultToMcp(out.toString());
            }
            case "get_me":
                out = phoneApi(VeloHttp.Method.GET, "/api/tg/me",
                        parms("account", account), null, error);
                break;
            case "get_dialogs_page": {
                Map<String, String> p = parms("account", account,
                        "limit", clampInt(args.optInt("limit", 50), 1, 100));
                if (args.has("offset_date")) {
                    p.put("offset_date",
                            String.valueOf(args.optInt("offset_date", 0)));
                }
                if (args.has("offset_id")) {
                    p.put("offset_id",
                            String.valueOf(args.optInt("offset_id", 0)));
                }
                if (args.has("offset_peer")) {
                    p.put("offset_peer", String.valueOf(normalizeDialogId(
                            account, args.optLong("offset_peer", 0))));
                }
                if (args.has("folder_id")) {
                    p.put("folder",
                            String.valueOf(args.optInt("folder_id", 0)));
                }
                if (args.optBoolean("archived", false)) {
                    p.put("archived", "1");
                }
                out = phoneApi(VeloHttp.Method.GET, "/api/tg/dialogs",
                        p, null, error);
                break;
            }
            case "read_history": {
                long chatId = resolveChatId(name, args, account, error);
                if (chatId == 0) {
                    return errorResult(error[0], "safety_refused");
                }
                if (args.optBoolean("direct", false)
                        || VeloAiTools.isMonoforumDialog(account, chatId)) {
                    // velo36: monoforum history goes through the proven
                    // read_messages direct path (the plain history
                    // endpoint rejected monoforum ids with
                    // CHAT_ID_INVALID and had no direct flag at all).
                    JSONObject sub = new JSONObject();
                    sub.put("chat", String.valueOf(chatId));
                    sub.put("direct", true);
                    if (args.has("sender")) {
                        sub.put("sender", args.optString("sender", ""));
                    }
                    sub.put("limit", clampInt(args.optInt("limit", 50), 1, 100));
                    int before = args.optInt("offset_id",
                            args.optInt("before_id", 0));
                    if (before != 0) {
                        sub.put("before_id", before);
                    }
                    sub.put("account", account);
                    JSONObject parsed = runInternalJson(
                            "read_messages", sub, account);
                    return resultToMcp(parsed.toString());
                }
                int limit = clampInt(args.optInt("limit", 50), 1, 100);
                int offsetId = args.optInt("offset_id",
                        args.optInt("before_id", 0));
                out = phoneApi(VeloHttp.Method.GET, "/api/tg/history",
                        parms("account", account, "chat", chatId,
                                "limit", limit, "offset_id", offsetId),
                        null, error);
                if (out != null) {
                    JSONArray messages = out.optJSONArray("messages");
                    int oldest = 0;
                    if (messages != null) {
                        for (int i = 0; i < messages.length(); i++) {
                            int id = messages.optJSONObject(i) == null ? 0
                                    : messages.optJSONObject(i)
                                            .optInt("id", 0);
                            if (id > 0 && (oldest == 0 || id < oldest)) {
                                oldest = id;
                            }
                        }
                    }
                    boolean hasMore = messages != null
                            && messages.length() >= limit && oldest > 1
                            && (offsetId == 0 || oldest < offsetId);
                    out.put("chat_id", chatId);
                    out.put("oldest_id", oldest);
                    out.put("next_offset_id", hasMore ? oldest : 0);
                    out.put("has_more", hasMore);
                    if (hasMore) {
                        out.put("pagination_note", "older messages exist: "
                                + "call read_history again with offset_id="
                                + oldest + " (repeat until has_more=false "
                                + "to reach the first message)");
                    }
                }
                break;
            }
            case "get_message": {
                long chatId = resolveChatId(name, args, account, error);
                if (chatId == 0) {
                    return errorResult(error[0], "safety_refused");
                }
                int messageId = args.optInt("message_id", 0);
                if (messageId == 0) {
                    return errorResult(name + ": message_id is required",
                            "invalid_arguments");
                }
                out = phoneApi(VeloHttp.Method.GET, "/api/tg/message",
                        parms("account", account, "chat", chatId,
                                "message_id", messageId), null, error);
                break;
            }
            case "get_messages_by_id": {
                long chatId = resolveChatId(name, args, account, error);
                if (chatId == 0) {
                    return errorResult(error[0], "safety_refused");
                }
                JSONArray ids = args.optJSONArray("message_ids");
                if (ids == null || ids.length() == 0) {
                    return errorResult(name + ": message_ids (1..100) is "
                            + "required", "invalid_arguments");
                }
                JSONObject body = new JSONObject();
                body.put("account", account);
                body.put("chat", chatId);
                body.put("ids", ids);
                out = phoneApi(VeloHttp.Method.POST,
                        "/api/tg/messages_by_id", null, body, error);
                break;
            }
            case "get_peer": {
                long chatId = resolveChatId(name, args, account, error);
                if (chatId == 0) {
                    return errorResult(error[0], "safety_refused");
                }
                out = phoneApi(VeloHttp.Method.GET, "/api/tg/peer",
                        parms("account", account, "id", chatId),
                        null, error);
                break;
            }
            case "search_peers": {
                String query = args.optString("query", "").trim();
                if (query.isEmpty()) {
                    return errorResult(name + ": query is required",
                            "invalid_arguments");
                }
                out = phoneApi(VeloHttp.Method.GET, "/api/tg/search",
                        parms("account", account, "q", query), null, error);
                break;
            }
            case "search_messages_page": {
                String query = args.optString("query", "");
                if (query.trim().isEmpty()) {
                    return errorResult(name + ": query is required",
                            "invalid_arguments");
                }
                Map<String, String> p = parms("account", account,
                        "q", query,
                        "limit", clampInt(args.optInt("limit", 50), 1, 100),
                        "offset_id", args.optInt("offset_id", 0));
                if (args.has("chat_id") || args.has("chat")) {
                    long chatId = resolveChatId(name, args, account, error);
                    if (chatId == 0) {
                        return errorResult(error[0], "safety_refused");
                    }
                    p.put("chat", String.valueOf(chatId));
                }
                out = phoneApi(VeloHttp.Method.GET,
                        "/api/tg/search_messages", p, null, error);
                if (out != null) {
                    JSONArray messages = out.optJSONArray("messages");
                    int next = out.optInt("next_offset_id", 0);
                    boolean hasMore = messages != null
                            && messages.length() >= clampInt(
                                    args.optInt("limit", 50), 1, 100)
                            && next > 0;
                    out.put("has_more", hasMore);
                    if (!hasMore) {
                        out.put("next_offset_id", 0);
                    }
                }
                break;
            }
            case "pin_message": {
                long chatId = resolveChatId(name, args, account, error);
                if (chatId == 0) {
                    return errorResult(error[0], "safety_refused");
                }
                if (!args.has("pinned") || args.optInt("message_id", 0) == 0) {
                    return errorResult(name + ": message_id and pinned "
                            + "(true/false) are required",
                            "invalid_arguments");
                }
                JSONObject body = new JSONObject();
                body.put("account", account);
                body.put("chat", chatId);
                body.put("message_id", args.optInt("message_id", 0));
                body.put("unpin", !args.optBoolean("pinned", true));
                out = phoneApi(VeloHttp.Method.POST, "/api/tg/pin",
                        null, body, error);
                break;
            }
            case "vote_poll": {
                long chatId = resolveChatId(name, args, account, error);
                if (chatId == 0) {
                    return errorResult(error[0], "safety_refused");
                }
                if (args.optInt("message_id", 0) == 0) {
                    return errorResult(name + ": message_id is required",
                            "invalid_arguments");
                }
                JSONArray options = args.optJSONArray("options");
                boolean retract = args.optBoolean("retract", false);
                if (!retract && (options == null || options.length() == 0)) {
                    return errorResult(name + ": options is required "
                            + "(or retract=true to remove your vote)",
                            "invalid_arguments");
                }
                JSONObject body = new JSONObject();
                body.put("account", account);
                body.put("chat", chatId);
                body.put("message_id", args.optInt("message_id", 0));
                body.put("options", retract ? new JSONArray() : options);
                out = phoneApi(VeloHttp.Method.POST, "/api/tg/vote",
                        null, body, error);
                break;
            }
            case "report": {
                // velo38: ONE report, ONE explicit target, ONE
                // account (account optional, default selected).
                // confirm is enforced here AND in the endpoint;
                // there is no bulk mode to fall into. Every
                // failure carries reported=false (nothing was
                // submitted) except a timeout, which the endpoint
                // reports as reported="unknown".
                for (String bulk : new String[]{"message_ids",
                        "chat_ids", "links", "accounts"}) {
                    if (args.has(bulk) && !args.isNull(bulk)) {
                        return reportErrorResult(name + " refused: \""
                                + bulk + "\" is a bulk field; "
                                + "report takes ONE explicit target "
                                + "per call. There is no bulk/mass "
                                + "reporting.",
                                "invalid_arguments");
                    }
                }
                if (!args.optBoolean("confirm", false)) {
                    return reportErrorResult(name + " refused: "
                            + "confirm=true is required. One "
                            + "explicit target per call only (link, "
                            + "or chat + message_id, or whole "
                            + "chat); there is no bulk reporting.",
                            "safety_refused");
                }
                Object messageIdArg = args.opt("message_id");
                if (messageIdArg != null
                        && !(messageIdArg instanceof Number)) {
                    return reportErrorResult(name + ": message_id "
                            + "must be a positive integer, got \""
                            + messageIdArg + "\"",
                            "invalid_arguments");
                }
                int messageId = args.optInt("message_id", 0);
                if (messageId < 0) {
                    return reportErrorResult(name + ": message_id "
                            + "must not be negative (got "
                            + messageId + "); omit it to report "
                            + "the whole chat",
                            "invalid_arguments");
                }
                JSONArray optionPath = args.optJSONArray("option_path");
                if (optionPath != null) {
                    for (int i = 0; i < optionPath.length(); i++) {
                        Object entry = optionPath.opt(i);
                        if (!(entry instanceof String)
                                || ((String) entry).trim().isEmpty()) {
                            return reportErrorResult(name
                                    + ": option_path[" + i + "] is "
                                    + "empty; every entry must be "
                                    + "an exact Telegram option text",
                                    "invalid_arguments");
                        }
                    }
                }
                String explanation = args.optString("explanation", "")
                        .trim();
                if (explanation.length() > 1024) {
                    return reportErrorResult(name + ": explanation "
                            + "is " + explanation.length()
                            + " chars; the cap is 1024. Shorten it "
                            + "and retry (nothing was submitted)",
                            "invalid_arguments");
                }
                String link = args.optString("link", "").trim();
                String chatArg = args.optString("chat", "").trim();
                if (link.isEmpty() && (chatArg.contains("t.me/")
                        || chatArg.contains("telegram.me/")
                        || chatArg.startsWith("tg://"))) {
                    link = chatArg;
                    chatArg = "";
                }
                long chatId;
                if (!link.isEmpty()) {
                    String[] parsed = parseReportLink(link, error);
                    if (parsed == null) {
                        return reportErrorResult(error[0],
                                "invalid_arguments");
                    }
                    int linkMessageId = Integer.parseInt(parsed[1]);
                    if (messageId > 0 && linkMessageId > 0
                            && messageId != linkMessageId) {
                        return reportErrorResult(name + ": message_id "
                                + messageId + " conflicts with the "
                                + "link message " + linkMessageId
                                + "; pass only one target",
                                "invalid_arguments");
                    }
                    if (linkMessageId > 0) {
                        messageId = linkMessageId;
                    }
                    JSONObject idArgs = new JSONObject();
                    idArgs.put("chat", parsed[0]);
                    chatId = resolveChatId(name, idArgs, account, error);
                    if (chatId != 0 && args.optLong("chat_id", 0) != 0
                            && normalizeDialogId(account,
                                    args.optLong("chat_id", 0))
                                    != chatId) {
                        return reportErrorResult(name + ": chat_id "
                                + "conflicts with the link target; "
                                + "pass only one target",
                                "invalid_arguments");
                    }
                    if (chatId != 0 && !chatArg.isEmpty()
                            && !chatArg.equalsIgnoreCase(parsed[0])) {
                        return reportErrorResult(name + ": chat \""
                                + chatArg + "\" conflicts with the "
                                + "link target; pass only one target",
                                "invalid_arguments");
                    }
                } else {
                    chatId = resolveChatId(name, args, account, error);
                }
                if (chatId == 0) {
                    // velo38 audit: a named target that cannot be
                    // resolved is not_found, not a safety refusal.
                    String resolveError = error[0] == null
                            ? "report: target could not be resolved"
                            : error[0];
                    String code = resolveError.contains(
                            "could not be resolved")
                            || resolveError.contains("not found")
                            ? "not_found" : "safety_refused";
                    return reportErrorResult(resolveError, code);
                }
                if (chatId == UserConfig.getInstance(account)
                        .getClientUserId()) {
                    return reportErrorResult(name + " refused: the "
                            + "target is your own account / Saved "
                            + "Messages", "invalid_arguments");
                }
                if (chatId == 4242424242L) {
                    return reportErrorResult(name + " refused: the "
                            + "Velo-AI chat itself is not a valid "
                            + "MCP target", "safety_refused");
                }
                String reason = args.optString("reason", "").trim();
                if (reason.isEmpty() && (optionPath == null
                        || optionPath.length() == 0)) {
                    return reportErrorResult(name + ": reason is "
                            + "required (spam|fake|violence|"
                            + "child_abuse|pornography|copyright|"
                            + "illegal_drugs|personal_details|"
                            + "geo_irrelevant|other), or option_path "
                            + "with exact server option texts",
                            "invalid_arguments");
                }
                JSONObject body = new JSONObject();
                body.put("account", account);
                body.put("chat", chatId);
                body.put("message_id", messageId);
                body.put("reason", reason);
                body.put("explanation", explanation);
                if (optionPath != null) {
                    body.put("option_path", optionPath);
                }
                body.put("confirm", true);
                // Direct handle (not phoneApi) so structured extras
                // (options list, option_path_chosen) reach the caller.
                VeloHttp.Response response = VeloPhoneApi.handle(
                        synthetic(VeloHttp.Method.POST,
                                "/api/tg/report", null, body));
                if (response == null) {
                    return reportErrorResult("internal: no contract "
                            + "route for /api/tg/report",
                            "telegram_error");
                }
                return resultToMcp(new String(response.body,
                        StandardCharsets.UTF_8));
            }
            case "send_typing": {
                long chatId = resolveChatId(name, args, account, error);
                if (chatId == 0) {
                    return errorResult(error[0], "safety_refused");
                }
                String action = args.optString("action", "typing");
                switch (action) {
                    case "typing":
                    case "cancel":
                    case "record_audio":
                    case "upload_photo":
                    case "upload_video":
                    case "upload_document":
                    case "choose_sticker":
                        break;
                    default:
                        return errorResult(name + ": unknown action \""
                                + action + "\" (typing|cancel|record_audio|"
                                + "upload_photo|upload_video|"
                                + "upload_document|choose_sticker)",
                                "invalid_arguments");
                }
                JSONObject body = new JSONObject();
                body.put("account", account);
                body.put("chat", chatId);
                body.put("action", action);
                out = phoneApi(VeloHttp.Method.POST, "/api/tg/typing",
                        null, body, error);
                break;
            }
            case "get_draft": {
                long chatId = resolveChatId(name, args, account, error);
                if (chatId == 0) {
                    return errorResult(error[0], "safety_refused");
                }
                out = phoneApi(VeloHttp.Method.GET, "/api/tg/draft",
                        parms("account", account, "chat", chatId),
                        null, error);
                break;
            }
            case "set_draft": {
                long chatId = resolveChatId(name, args, account, error);
                if (chatId == 0) {
                    return errorResult(error[0], "safety_refused");
                }
                if (!args.has("text")) {
                    return errorResult(name + ": text is required (empty "
                            + "string clears the draft)",
                            "invalid_arguments");
                }
                JSONObject body = new JSONObject();
                body.put("account", account);
                body.put("chat", chatId);
                body.put("text", args.optString("text", ""));
                out = phoneApi(VeloHttp.Method.POST, "/api/tg/draft",
                        null, body, error);
                break;
            }
            case "set_dialog_flags": {
                long chatId = resolveChatId(name, args, account, error);
                if (chatId == 0) {
                    return errorResult(error[0], "safety_refused");
                }
                if (!args.has("pinned") && !args.has("archived")
                        && !args.has("muted") && !args.has("unread_mark")) {
                    return errorResult(name + ": pass at least one of "
                            + "pinned/archived/muted/unread_mark",
                            "invalid_arguments");
                }
                JSONObject body = new JSONObject();
                body.put("account", account);
                body.put("chat", chatId);
                for (String flag : new String[]{"pinned", "archived",
                        "muted", "unread_mark"}) {
                    if (args.has(flag)) {
                        body.put(flag, args.optBoolean(flag, false));
                    }
                }
                out = phoneApi(VeloHttp.Method.POST,
                        "/api/tg/dialog_flags", null, body, error);
                break;
            }
            case "list_folders":
                out = phoneApi(VeloHttp.Method.GET, "/api/tg/folders",
                        parms("account", account), null, error);
                break;
            case "edit_folder": {
                int folderId = args.optInt("folder_id", 0);
                if (folderId > 0 && !args.optBoolean("confirm", false)) {
                    return errorResult(name + " refused: confirm=true is "
                            + "required when editing an existing folder "
                            + "(chat_ids replaces its full membership)",
                            "safety_refused");
                }
                if (folderId == 0
                        && args.optString("title", "").trim().isEmpty()) {
                    return errorResult(name + ": title is required when "
                            + "creating a folder (no folder_id)",
                            "invalid_arguments");
                }
                JSONObject body = new JSONObject();
                body.put("account", account);
                if (folderId > 0) {
                    body.put("id", folderId);
                }
                if (args.has("title")) {
                    body.put("title", args.optString("title", ""));
                }
                JSONArray chatIds = args.optJSONArray("chat_ids");
                if (chatIds != null) {
                    JSONArray normalized = new JSONArray();
                    for (int i = 0; i < chatIds.length(); i++) {
                        normalized.put(normalizeDialogId(account,
                                chatIds.optLong(i, 0)));
                    }
                    body.put("chat_ids", normalized);
                }
                out = phoneApi(VeloHttp.Method.POST, "/api/tg/folder_edit",
                        null, body, error);
                break;
            }
            case "delete_folder": {
                if (args.optInt("folder_id", 0) == 0) {
                    return errorResult(name + ": folder_id is required",
                            "invalid_arguments");
                }
                if (!args.optBoolean("confirm", false)) {
                    return errorResult(name + " refused: confirm=true is "
                            + "required for this destructive action",
                            "safety_refused");
                }
                JSONObject body = new JSONObject();
                body.put("account", account);
                body.put("id", args.optInt("folder_id", 0));
                out = phoneApi(VeloHttp.Method.POST,
                        "/api/tg/folder_delete", null, body, error);
                break;
            }
            case "reorder_folders": {
                JSONArray ids = args.optJSONArray("folder_ids");
                if (ids == null || ids.length() == 0) {
                    return errorResult(name + ": folder_ids is required",
                            "invalid_arguments");
                }
                JSONObject body = new JSONObject();
                body.put("account", account);
                body.put("ids", ids);
                out = phoneApi(VeloHttp.Method.POST,
                        "/api/tg/folders_order", null, body, error);
                break;
            }
            case "search_stickers": {
                String query = args.optString("query", "").trim();
                if (query.isEmpty()) {
                    return errorResult(name + ": query is required (use "
                            + "list_recent_stickers for recent stickers)",
                            "invalid_arguments");
                }
                out = phoneApi(VeloHttp.Method.GET, "/api/tg/stickers",
                        parms("account", account, "q", query, "limit",
                                clampInt(args.optInt("limit", 24), 1, 50)),
                        null, error);
                break;
            }
            case "send_media":
                return sendMediaResult(args, account);
            case "get_message_media":
                return messageMediaResult(args, account);
            case "get_peer_avatar":
                return peerAvatarResult(args, account);
            case "wait_changes": {
                Map<String, String> p = parms("account", account);
                if (args.has("since")) {
                    p.put("since", String.valueOf(
                            args.optLong("since", -1)));
                    p.put("wait", String.valueOf(clampLong(
                            args.optLong("wait_ms", 20000), 0, 25000)));
                }
                if (args.has("chat_id")) {
                    p.put("dialog", String.valueOf(normalizeDialogId(
                            account, args.optLong("chat_id", 0))));
                }
                out = phoneApi(VeloHttp.Method.GET, "/api/tg/changes",
                        p, null, error);
                if (out != null) {
                    out.put("next_since", out.optLong("seq", 0));
                }
                break;
            }
            default:
                return errorResult("unknown tool: " + name,
                        "unknown_tool");
        }
        if (out == null) {
            String code = LAST_PHONE_ERROR_CODE.get();
            LAST_PHONE_ERROR_CODE.remove();
            return errorResult(error[0] == null ? name + " failed"
                    : error[0],
                    code == null || code.isEmpty()
                            ? "telegram_error" : code);
        }
        return resultToMcp(out.toString());
    }

    private static JSONObject sendMediaResult(JSONObject args, int account)
            throws Exception {
        String safety = explicitTargetError("send_media", args, "chat",
                account);
        if (safety != null) {
            return errorResult(safety, "safety_refused");
        }
        normalizeChatArg(args, "chat", account);
        String decodeError = materializeUpload(args, "file.bin");
        if (decodeError != null) {
            return errorResult(decodeError, "invalid_arguments");
        }
        String fileName = args.optString("file_name", "").toLowerCase(
                Locale.US);
        String mime = args.optString("mime_type", "").toLowerCase(
                Locale.US);
        boolean image = mime.equals("image/jpeg") || mime.equals("image/png")
                || fileName.endsWith(".jpg") || fileName.endsWith(".jpeg")
                || fileName.endsWith(".png");
        boolean asPhoto = image && !args.optBoolean("as_document", false);
        JSONObject sub = new JSONObject();
        sub.put("chat", args.optString("chat", ""));
        sub.put("path", args.optString("path", ""));
        if (args.has("caption")) {
            sub.put("caption", args.optString("caption", ""));
        }
        if (args.has("reply_to")) {
            sub.put("reply_to", args.optInt("reply_to", 0));
        }
        if (args.has("allow_paid_stars")) {
            sub.put("allow_paid_stars",
                    args.optBoolean("allow_paid_stars", false));
        }
        sub.put("account", account);
        JSONObject parsed = runInternalJson(
                asPhoto ? "send_photo" : "send_file", sub, account);
        parsed.put("sent_as", asPhoto ? "photo" : "document");
        return resultToMcp(parsed.toString());
    }

    /**
     * Media bytes go ONLY to this MCP caller as content blocks. There is
     * deliberately no parameter or code path that sends them to a chat.
     */
    private static JSONObject messageMediaResult(JSONObject args,
                                                 int account)
            throws Exception {
        String[] error = new String[1];
        long chatId = resolveChatId("get_message_media", args, account,
                error);
        if (chatId == 0) {
            return errorResult(error[0], "safety_refused");
        }
        int messageId = args.optInt("message_id", 0);
        if (messageId == 0) {
            return errorResult("get_message_media: message_id is required",
                    "invalid_arguments");
        }
        long maxBytes = clampLong(args.optLong("max_bytes", 8388608L),
                1024, 33554432L);
        long waitMs = clampLong(args.optLong("wait_ms", 45000), 1000, 90000);
        // velo37: wait_ms must reach the downloader. Before, it only
        // bounded reading an already-open stream, while the media
        // route gave up after 1500 ms and answered "downloading".
        Map<String, String> p = parms("account", account, "chat", chatId,
                "message_id", messageId, "download", "1",
                "wait_ms", waitMs);
        if (args.optBoolean("thumb", false)) {
            p.put("thumb", "1");
        }
        if (args.optBoolean("only_if_downloaded", false)) {
            p.put("peek", "1");
        }
        VeloHttp.Response response = VeloWebApi.handleMediaForMcp(
                synthetic(VeloHttp.Method.GET, "/api/tg/media", p, null));
        if (response.status == 202) {
            // Not downloaded yet (peek, or download just started).
            JSONObject info = parseJsonBody(response);
            info.put("ok", true);
            info.put("downloaded", false);
            info.put("chat_id", chatId);
            info.put("message_id", messageId);
            // velo39: keep the downloader's precise code
            // (download_stalled must not be flattened back to
            // endless "downloading").
            if (!"download_stalled".equals(info.optString("code"))) {
                info.put("code", "downloading");
            }
            info.put("note", "download_stalled".equals(
                    info.optString("code"))
                    ? "download made no progress on the phone; see "
                            + "error. One retry is reasonable; "
                            + "repeated stalls mean this account "
                            + "likely cannot fetch this file"
                    : "file is not complete on the phone yet; "
                    + "retry in a few seconds"
                    + (args.optBoolean("only_if_downloaded", false)
                            ? " (only_if_downloaded=true, so no download "
                                    + "was started; call again without it "
                                    + "to download)"
                            : ""));
            return resultToMcp(info.toString());
        }
        if (response.status >= 400) {
            return errorResult(mediaErrorText(response),
                    mediaErrorCode(response));
        }
        String mime = response.mime == null ? "application/octet-stream"
                : response.mime;
        String fileName = fileNameFromDisposition(
                response.headers.get("Content-Disposition"),
                "file_" + messageId);
        long known = response.streamLength > 0 ? response.streamLength
                : (response.body == null ? 0 : response.body.length);
        if (known > maxBytes) {
            closeQuietly(response.stream);
            return errorResult("get_message_media: file is " + known
                    + " bytes (" + mime + ", " + fileName + "), over "
                    + "max_bytes=" + maxBytes + ". Retry with a larger "
                    + "max_bytes (max 33554432) or thumb=true. The "
                    + "download continues on the phone in the background.",
                    "too_large");
        }
        byte[] bytes = readBounded(response, maxBytes, waitMs);
        if (bytes == null) {
            return errorResult("get_message_media: download did not "
                    + "finish within wait_ms=" + waitMs + " (or exceeded "
                    + "max_bytes=" + maxBytes + "). The file keeps "
                    + "downloading on the phone; retry, or check with "
                    + "only_if_downloaded=true.", "timeout");
        }
        JSONObject meta = new JSONObject();
        meta.put("ok", true);
        meta.put("downloaded", true);
        meta.put("chat_id", chatId);
        meta.put("message_id", messageId);
        meta.put("mime", mime);
        meta.put("file_name", fileName);
        meta.put("bytes", bytes.length);
        meta.put("delivered_to", "MCP caller only");
        meta.put("note", "attached as a content block; NOT sent to any "
                + "Telegram chat");
        JSONObject result = new JSONObject();
        JSONArray content = new JSONArray();
        content.put(textBlock(meta.toString()));
        String data = Base64.encodeToString(bytes, Base64.NO_WRAP);
        if (mime.startsWith("image/")) {
            JSONObject block = new JSONObject();
            block.put("type", "image");
            block.put("data", data);
            block.put("mimeType", mime);
            content.put(block);
        } else if (mime.startsWith("audio/")) {
            JSONObject block = new JSONObject();
            block.put("type", "audio");
            block.put("data", data);
            block.put("mimeType", mime);
            content.put(block);
        } else {
            JSONObject resource = new JSONObject();
            resource.put("uri", "velogram://media/" + account + "/"
                    + chatId + "/" + messageId + "/" + fileName);
            resource.put("mimeType", mime);
            resource.put("blob", data);
            JSONObject block = new JSONObject();
            block.put("type", "resource");
            block.put("resource", resource);
            content.put(block);
        }
        result.put("content", content);
        result.put("isError", false);
        result.put("structuredContent", meta);
        return result;
    }

    private static JSONObject peerAvatarResult(JSONObject args, int account)
            throws Exception {
        String[] error = new String[1];
        long chatId = resolveChatId("get_peer_avatar", args, account,
                error);
        if (chatId == 0) {
            return errorResult(error[0], "safety_refused");
        }
        VeloHttp.Response response = VeloWebApi.handleMediaForMcp(synthetic(
                VeloHttp.Method.GET, "/api/tg/avatar",
                parms("account", account, "id", chatId), null));
        if (response.status >= 400) {
            return errorResult(mediaErrorText(response),
                    mediaErrorCode(response));
        }
        byte[] bytes = readBounded(response, 8388608L, 15000);
        // The web route answers a 1x1 transparent PNG when there is no
        // photo (yet); over MCP that must be an honest error instead.
        if (bytes == null || bytes.length < 200) {
            return errorResult("get_peer_avatar: peer " + chatId + " has "
                    + "no profile photo, or it is not downloaded on the "
                    + "phone yet (retry in a few seconds)",
                    "telegram_error");
        }
        JSONObject meta = new JSONObject();
        meta.put("ok", true);
        meta.put("chat_id", chatId);
        meta.put("bytes", bytes.length);
        meta.put("delivered_to", "MCP caller only");
        JSONObject result = new JSONObject();
        JSONArray content = new JSONArray();
        content.put(textBlock(meta.toString()));
        content.put(imageBlock(bytes));
        result.put("content", content);
        result.put("isError", false);
        result.put("structuredContent", meta);
        return result;
    }

    /** Parses a JSON response from body OR stream; empty/invalid body
     *  yields an empty object, never a JSON parse exception. */
    private static JSONObject parseJsonBody(VeloHttp.Response response) {
        try {
            byte[] bytes = response.body;
            if ((bytes == null || bytes.length == 0)
                    && response.stream != null) {
                java.io.ByteArrayOutputStream out =
                        new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = response.stream.read(buf)) > 0
                        && out.size() < 65536) {
                    out.write(buf, 0, n);
                }
                bytes = out.toByteArray();
            }
            if (bytes == null || bytes.length == 0) {
                return new JSONObject();
            }
            return new JSONObject(new String(bytes,
                    StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    private static String mediaErrorCode(VeloHttp.Response response) {
        String code = parseJsonBody(response).optString("code", "");
        if (!code.isEmpty()) {
            return code;
        }
        if (response.status == 404) {
            return "not_found";
        }
        if (response.status == 503) {
            // velo36: precise code, not telegram_error/downloading.
            return "media_busy";
        }
        return "telegram_error";
    }

    private static String mediaErrorText(VeloHttp.Response response) {
        String message = parseJsonBody(response).optString("error", "");
        if (!message.isEmpty()) {
            return "get_message_media: " + message;
        }
        return "get_message_media: media request failed with HTTP "
                + response.status;
    }

    private static String fileNameFromDisposition(String disposition,
                                                  String fallback) {
        if (disposition != null) {
            int start = disposition.indexOf("filename=\"");
            if (start >= 0) {
                int end = disposition.indexOf('"', start + 10);
                if (end > start + 10) {
                    return disposition.substring(start + 10, end);
                }
            }
        }
        return fallback;
    }

    private static void closeQuietly(InputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Reads a media response body/stream with a hard byte cap and a
     * deadline. Returns null on cap/deadline (caller reports honestly);
     * an already-downloaded file is a plain file stream and returns
     * immediately.
     */
    private static byte[] readBounded(VeloHttp.Response response,
                                      long maxBytes, long waitMs)
            throws Exception {
        if (response.stream == null) {
            byte[] body = response.body == null ? new byte[0]
                    : response.body;
            return body.length > maxBytes ? null : body;
        }
        long deadline = System.currentTimeMillis() + waitMs;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        try {
            int n;
            while ((n = response.stream.read(buffer)) >= 0) {
                if (n == 0) {
                    continue;
                }
                out.write(buffer, 0, n);
                if (out.size() > maxBytes) {
                    return null;
                }
                if (System.currentTimeMillis() > deadline
                        && (response.streamLength <= 0
                                || out.size() < response.streamLength)) {
                    return null;
                }
            }
        } finally {
            closeQuietly(response.stream);
        }
        if (response.streamLength > 0
                && out.size() < response.streamLength) {
            return null;
        }
        return out.toByteArray();
    }

    /** Maps MCP tool names to the existing VeloAiTools names. */
    private static String internalName(String mcpName) {
        switch (mcpName) {
            case "current_account":
                return "get_current_account";
            case "list_chats":
                return "list_dialogs";
            case "chat_info":
                return "get_chat_info";
            case "react":
                return "react_to_message";
            case "get_allowed_reactions":
                return "get_allowed_reactions";
            case "global_search":
                return "search_global";
            case "list_accounts":
            case "switch_account":
            case "get_current_chat":
            case "get_members":
            case "read_messages":
            case "send_message":
            case "edit_message":
            case "delete_messages":
            case "delete_chat_history":
            case "leave_chat":
            case "set_dialog_pin":
            case "set_dialog_mute":
            case "set_dialog_archive":
            case "block_user":
            case "unblock_user":
            case "mark_read":
            case "press_button":
            case "forward_messages":
            case "send_photo":
            case "send_file":
            case "list_recent_stickers":
            case "list_sticker_packs":
            case "list_saved_gifs":
            case "search_gifs":
            case "send_sticker":
            case "send_gif":
            case "start_bot":
            case "join_chat":
            case "search_messages":
            case "search_chats":
            case "open_chat":
            case "manage_folders":
            case "dump_screen":
            case "tap":
            case "long_press":
            case "swipe":
            case "press_back":
            case "type_text":
            case "wait_screen":
                return mcpName;
            default:
                return null;
        }
    }

    private static int resolveAccount(JSONObject args) throws Exception {
        if (args.has("account")) {
            int a = args.optInt("account", UserConfig.selectedAccount);
            if (a < 0 || a >= UserConfig.MAX_ACCOUNT_COUNT
                    || !UserConfig.getInstance(a).isClientActivated()) {
                throw new Exception("account " + a + " is not logged in");
            }
            return a;
        }
        if (args.has("phone")) {
            String phone = args.optString("phone", "")
                    .replace("+", "").replace(" ", "").trim();
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                UserConfig config = UserConfig.getInstance(a);
                if (config.isClientActivated()
                        && phone.equals(config.getClientPhone())) {
                    return a;
                }
            }
            throw new Exception("no logged-in account with phone " + phone);
        }
        return UserConfig.selectedAccount;
    }

    // ------------------------------------------------------------------
    // Safety locks (wrapper layer; the tool layer enforces them again)
    // ------------------------------------------------------------------

    private static boolean isAmbiguousTarget(String value) {
        if (value == null) {
            return true;
        }
        String v = value.trim().toLowerCase(Locale.US);
        return v.isEmpty() || v.equals("this chat") || v.equals("here")
                || v.equals("current") || v.equals("current chat")
                || v.equals("this") || v.equals("same chat");
    }

    private static boolean isVeloAiTarget(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim().toLowerCase(Locale.US);
        return v.equals("velo-ai") || v.equals("velo_ai") || v.equals("veloai")
                || v.equals("4242424242");
    }

    /** Candidate chats listed in refusal errors (never auto-picked). */
    private static String candidatesText(int account) {
        String current = "none remembered";
        try {
            String json = VeloAiTools.execute("get_current_chat",
                    new JSONObject(), account);
            JSONObject parsed = new JSONObject(json);
            if (parsed.optBoolean("ok", false)) {
                current = "\"" + parsed.optString("title", "?") + "\" (id "
                        + parsed.optLong("id", 0) + ")";
            }
        } catch (Throwable ignored) {
        }
        return "Candidates you may name explicitly: current chat " + current
                + ", Saved Messages (chat=\"saved\").";
    }

    private static String explicitTargetError(String tool, JSONObject args,
                                                String key, int account) {
        String value = args.optString(key, "");
        if (isAmbiguousTarget(value)) {
            return tool + " refused: \"" + key + "\" must name the target "
                    + "chat explicitly (exact username without @, or numeric "
                    + "dialog id, or \"saved\"). There is no default or "
                    + "current-chat target over MCP. " + candidatesText(account);
        }
        if (isVeloAiTarget(value)) {
            return tool + " refused: the Velo-AI chat itself is not a valid "
                    + "MCP target. Name a real Telegram chat by exact "
                    + "username or dialog id.";
        }
        return null;
    }

    private static String checkSafety(String name, JSONObject args,
                                      int account) {
        switch (name) {
            case "send_message":
            case "send_photo":
            case "send_file":
            case "send_sticker":
            case "send_gif":
                return explicitTargetError(name, args, "chat", account);
            case "forward_messages": {
                String from = explicitTargetError(name, args, "from_chat", account);
                if (from != null) {
                    return from;
                }
                return explicitTargetError(name, args, "to_chat", account);
            }
            case "delete_messages":
            case "delete_chat_history":
            case "block_user":
            case "unblock_user":
            case "leave_chat": {
                String chatError = explicitTargetError(name, args, "chat", account);
                if (chatError != null) {
                    return chatError;
                }
                if (!args.optBoolean("confirm", false)) {
                    return name + " refused: confirm=true is required for "
                            + "this destructive action. Retry with "
                            + "confirm=true only when the user explicitly "
                            + "ordered this exact action.";
                }
                return null;
            }
            case "edit_message":
            case "react":
            case "get_allowed_reactions":
                return explicitTargetError(name, args, "chat", account);
            default:
                return null;
        }
    }

    // ------------------------------------------------------------------
    // Special paths: screenshot, set_profile, base64 uploads
    // ------------------------------------------------------------------

    /**
     * A powered-off display renders nothing: screenshot is black and
     * dump_screen finds 0 elements. That cannot be faked. With
     * wake_screen=true we briefly wake the display (WakeLock with
     * ACQUIRE_CAUSES_WAKEUP, auto-released); the lock screen is never
     * bypassed. Always reports the real screen state.
     */
    private static JSONObject maybeWakeScreen(JSONObject args)
            throws Exception {
        JSONObject info = new JSONObject();
        boolean wake = args != null
                && args.optBoolean("wake_screen", false);
        info.put("wake_requested", wake);
        try {
            Context context = ApplicationLoader.applicationContext;
            PowerManager pm = (PowerManager) context.getSystemService(
                    Context.POWER_SERVICE);
            boolean on = pm != null && pm.isInteractive();
            info.put("screen_was_off", !on);
            if (wake && !on && pm != null) {
                PowerManager.WakeLock lock = pm.newWakeLock(
                        PowerManager.FULL_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.ON_AFTER_RELEASE,
                        "VeloGram:McpWakeScreen");
                lock.setReferenceCounted(false);
                lock.acquire(15000);
                Thread.sleep(900);
                on = pm.isInteractive();
            }
            info.put("screen_on", on);
        } catch (Exception e) {
            info.put("screen_on", false);
            info.put("wake_error", String.valueOf(e.getMessage()));
        }
        return info;
    }

    private static JSONObject screenshotResult(int account, JSONObject args)
            throws Exception {
        String chat = args.optString("chat", "");
        JSONObject wakeInfo = maybeWakeScreen(args);
        File shot = VeloAiTools.captureScreenshotOnly(account, chat);
        if (shot == null || !shot.isFile()) {
            return errorResult("could not capture the screen (protected "
                    + "screen, navigation failed, or app window not open). "
                    + "Nothing was sent anywhere.", "unavailable");
        }
        byte[] bytes = readAll(shot);
        JSONObject text = new JSONObject();
        text.put("ok", true);
        text.put("screenshot", true);
        text.put("bytes", bytes.length);
        text.put("delivered_to", "MCP caller only");
        boolean black = VeloAiController.lastScreenshotBlack();
        text.put("screen_state", black ? "black_frame"
                : "captured");
        text.put("capture_attempts",
                VeloAiController.lastScreenshotAttempts());
        if (black) {
            text.put("black_note", "every capture attempt was a black "
                    + "frame (window not drawn / display off / protected "
                    + "surface); the image is reported honestly, not "
                    + "faked \u2014 retry, or wake_screen=true if the "
                    + "display may be off");
        }
        text.put("screen_was_off", wakeInfo.optBoolean("screen_was_off"));
        text.put("wake_requested", wakeInfo.optBoolean("wake_requested"));
        text.put("screen_on", wakeInfo.optBoolean("screen_on"));
        if (wakeInfo.optBoolean("screen_was_off")
                && !wakeInfo.optBoolean("wake_requested")) {
            text.put("screen_note", "display was off, so this capture "
                    + "is black; retry with wake_screen=true to briefly "
                    + "wake it (lock screen may still show)");
        }
        text.put("note", "the screenshot is attached as an image content "
                + "block; it was NOT sent to any Telegram chat");
        JSONObject result = new JSONObject();
        JSONArray content = new JSONArray();
        content.put(textBlock(text.toString()));
        content.put(imageBlock(bytes));
        result.put("content", content);
        result.put("isError", false);
        result.put("structuredContent", text);
        return result;
    }

    private static JSONObject setProfileResult(JSONObject args, int account)
            throws Exception {
        JSONObject combined = new JSONObject();
        combined.put("ok", true);
        JSONObject results = new JSONObject();
        boolean any = false;
        boolean allOk = true;

        if (args.has("first_name") || args.has("last_name")) {
            any = true;
            JSONObject sub = new JSONObject();
            sub.put("first_name", args.optString("first_name", ""));
            sub.put("last_name", args.optString("last_name", ""));
            sub.put("account", account);
            JSONObject parsed = runInternalJson("set_profile_name", sub, account);
            results.put("name", parsed);
            allOk = allOk && parsed.optBoolean("ok", false);
        }
        if (args.has("bio")) {
            any = true;
            JSONObject sub = new JSONObject();
            sub.put("bio", args.optString("bio", ""));
            sub.put("account", account);
            JSONObject parsed = runInternalJson("set_profile_bio", sub, account);
            results.put("bio", parsed);
            allOk = allOk && parsed.optBoolean("ok", false);
        }
        if (args.has("username")) {
            any = true;
            JSONObject sub = new JSONObject();
            sub.put("username", args.optString("username", ""));
            sub.put("account", account);
            JSONObject parsed = runInternalJson("set_profile_username", sub, account);
            results.put("username", parsed);
            allOk = allOk && parsed.optBoolean("ok", false);
        }
        String photoPath = args.optString("photo_path", "");
        if (photoPath.isEmpty() && args.has("photo_data_base64")) {
            JSONObject holder = new JSONObject();
            holder.put("data_base64", args.optString("photo_data_base64", ""));
            holder.put("file_name", args.optString("photo_file_name", "photo.jpg"));
            String decodeError = materializeUpload(holder, "photo.jpg");
            photoPath = decodeError == null
                    ? holder.optString("path", "") : "";
            if (decodeError != null) {
                return errorResult("set_profile photo: " + decodeError,
                        "invalid_arguments");
            }
        }
        if (!photoPath.isEmpty()) {
            any = true;
            JSONObject sub = new JSONObject();
            sub.put("path", photoPath);
            sub.put("account", account);
            JSONObject parsed = runInternalJson("set_profile_photo", sub, account);
            results.put("photo", parsed);
            allOk = allOk && parsed.optBoolean("ok", false);
        }
        if (!any) {
            return errorResult("set_profile refused: no fields given; "
                    + "provide at least one of first_name/last_name, bio, "
                    + "username, photo_path/photo_data_base64");
        }
        combined.put("ok", allOk);
        combined.put("results", results);
        JSONObject result = new JSONObject();
        JSONArray content = new JSONArray();
        content.put(textBlock(combined.toString()));
        result.put("content", content);
        result.put("isError", !allOk);
        result.put("structuredContent", combined);
        return result;
    }

    /**
     * If args carry data_base64, decodes it into the app cache and sets
     * args.path to the written file. Returns an error string, or null.
     */
    private static String materializeUpload(JSONObject args, String defaultName)
            throws Exception {
        if (!args.has("data_base64")
                || args.optString("data_base64", "").trim().isEmpty()) {
            String path = args.optString("path", "").trim();
            if (path.isEmpty()) {
                return "no file given: provide path (on the phone) or "
                        + "data_base64 with file_name";
            }
            if (!new File(path).isFile()) {
                return "path does not exist on the phone: " + path;
            }
            return null;
        }
        String raw = args.optString("data_base64", "")
                .replaceAll("\\s", "");
        if (raw.length() > (MAX_UPLOAD_BYTES / 3 + 2) * 4) {
            return "data_base64 is over the 32 MiB decoded limit; put "
                    + "the file on the phone and pass path instead";
        }
        byte[] bytes;
        try {
            bytes = Base64.decode(raw, Base64.NO_WRAP);
        } catch (IllegalArgumentException e) {
            return "data_base64 is not valid base64: " + e.getMessage();
        }
        if (bytes.length > MAX_UPLOAD_BYTES) {
            return "decoded file is " + bytes.length + " bytes, over "
                    + "the 32 MiB data_base64 limit; put the file on "
                    + "the phone and pass path instead";
        }
        String name = args.optString("file_name", defaultName);
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            name = defaultName;
        }
        File dir = new File(
                ApplicationLoader.applicationContext.getCacheDir(),
                "mcp_uploads");
        dir.mkdirs();
        File out = new File(dir, System.currentTimeMillis() + "_" + name);
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(bytes);
        }
        args.put("path", out.getAbsolutePath());
        return null;
    }

    // ------------------------------------------------------------------
    // Internal execution plumbing
    // ------------------------------------------------------------------

    /**
     * Runs one internal tool on this (MCP worker) thread with strict mode
     * on, capturing any preview images queued on this thread so the MCP
     * caller receives them as image blocks.
     */
    private static JSONObject runInternalJson(String internal,
                                                JSONObject args, int account)
            throws Exception {
        VeloAiController.getInstance().beginThreadImageCapture();
        VeloAiTools.setMcpMode(true);
        String json;
        try {
            json = VeloAiTools.execute(internal, args, account);
        } finally {
            VeloAiTools.setMcpMode(false);
        }
        List<VeloAiController.PendingImage> images =
                VeloAiController.getInstance().drainThreadImages();
        JSONObject parsed;
        try {
            parsed = new JSONObject(json);
        } catch (Exception e) {
            parsed = new JSONObject();
            parsed.put("ok", false);
            parsed.put("error", "internal tool returned invalid JSON");
            parsed.put("code", "internal_error");
            parsed.put("raw", json);
        }
        if (!images.isEmpty()) {
            parsed.put("preview_images", images.size());
        }
        return parsed;
    }

    /** Like runInternal but leaves thread-captured images for the caller. */
    private static String runInternalCapture(String internal, JSONObject args,
                                             int account) throws Exception {
        VeloAiController.getInstance().beginThreadImageCapture();
        VeloAiTools.setMcpMode(true);
        try {
            return VeloAiTools.execute(internal, args, account);
        } finally {
            VeloAiTools.setMcpMode(false);
        }
    }

    private static String runInternal(String internal, JSONObject args,
                                      int account) throws Exception {
        VeloAiController.getInstance().beginThreadImageCapture();
        VeloAiTools.setMcpMode(true);
        String json;
        try {
            json = VeloAiTools.execute(internal, args, account);
        } finally {
            VeloAiTools.setMcpMode(false);
        }
        List<VeloAiController.PendingImage> images =
                VeloAiController.getInstance().drainThreadImages();
        if (images.isEmpty()) {
            return json;
        }
        // Re-emit with an image count note; images travel as content blocks.
        try {
            JSONObject parsed = new JSONObject(json);
            parsed.put("preview_images", images.size());
            return parsed.toString();
        } catch (Exception e) {
            return json;
        }
    }

    private static JSONObject resultToMcp(String resultJson) throws Exception {
        JSONObject parsed = new JSONObject(resultJson);
        boolean ok = parsed.optBoolean("ok", false);
        if (!ok && parsed.optString("code", "").isEmpty()) {
            parsed.put("code", "telegram_error");
        }
        JSONObject result = new JSONObject();
        JSONArray content = new JSONArray();
        content.put(textBlock(parsed.toString()));
        result.put("content", content);
        result.put("isError", !ok);
        if (ok) {
            result.put("structuredContent", parsed);
        }
        return result;
    }

    /**
     * Tool call with preview images: used for the sticker/GIF list tools so
     * the MCP caller receives the preview images as image content blocks.
     * (runInternalJson already counted them; here we attach the bytes.)
     */
    private static JSONObject withPreviewImages(String resultJson,
                                                  List<VeloAiController.PendingImage> images)
            throws Exception {
        JSONObject result = new JSONObject();
        JSONArray content = new JSONArray();
        content.put(textBlock(resultJson));
        boolean ok = true;
        try {
            JSONObject parsedJson = new JSONObject(resultJson);
            ok = parsedJson.optBoolean("ok", false);
            if (!ok && parsedJson.optString("code", "").isEmpty()) {
                parsedJson.put("code", "telegram_error");
                resultJson = parsedJson.toString();
                content.put(0, textBlock(resultJson));
            }
        } catch (Exception ignored) {
        }
        for (VeloAiController.PendingImage image : images) {
            if (image.label != null && !image.label.isEmpty()) {
                content.put(textBlock(image.label));
            }
            if (image.file != null && image.file.isFile()) {
                content.put(imageBlock(readAll(image.file)));
            }
        }
        result.put("content", content);
        result.put("isError", !ok);
        return result;
    }

    private static JSONObject textBlock(String text) throws Exception {
        JSONObject block = new JSONObject();
        block.put("type", "text");
        block.put("text", text);
        return block;
    }

    private static JSONObject imageBlock(byte[] bytes) throws Exception {
        JSONObject block = new JSONObject();
        block.put("type", "image");
        block.put("data", Base64.encodeToString(bytes, Base64.NO_WRAP));
        block.put("mimeType", sniffMime(bytes));
        return block;
    }

    private static String sniffMime(byte[] b) {
        if (b.length >= 4 && (b[0] & 0xFF) == 0x89 && b[1] == 'P'
                && b[2] == 'N' && b[3] == 'G') {
            return "image/png";
        }
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) {
            return "image/jpeg";
        }
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F'
                && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B'
                && b[11] == 'P') {
            return "image/webp";
        }
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') {
            return "image/gif";
        }
        return "image/png";
    }

    private static byte[] readAll(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static JSONObject errorResult(String message) {
        return errorResult(message, null);
    }

    /**
     * Structured error: {ok:false, error:"<verbatim message>",
     * code: unknown_tool|invalid_arguments|safety_refused|
     * telegram_error|too_large|timeout}. Telegram's own error text is
     * passed through verbatim in "error".
     */
    /** Report failure before anything was submitted. */
    private static JSONObject reportErrorResult(String message,
                                                String code) {
        return errorResult(message, code, Boolean.FALSE);
    }

    private static JSONObject errorResult(String message, String code) {
        return errorResult(message, code, null);
    }

    private static JSONObject errorResult(String message, String code,
                                          Object reported) {
        try {
            JSONObject text = new JSONObject();
            text.put("ok", false);
            text.put("error", message == null ? "failed" : message);
            // velo36: code is ALWAYS present.
            text.put("code", code == null || code.isEmpty()
                    ? "telegram_error" : code);
            if (reported != null) {
                text.put("reported", reported);
            }
            JSONObject result = new JSONObject();
            JSONArray content = new JSONArray();
            JSONObject block = new JSONObject();
            block.put("type", "text");
            block.put("text", text.toString());
            content.put(block);
            result.put("content", content);
            result.put("isError", true);
            return result;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
