package tw.nekomimi.nekogram.settings;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Rich stateless phone API for the local telegram-tt UI (velo32,
 * CONTRACT.md). Every request carries its account index; nothing here
 * switches the phone's selected account, touches the phone screen, or
 * loads all accounts at startup. Reads that need exact Telegram shapes
 * (dialogs page, history window, search, members, folders) are direct
 * MTProto calls on that account; mutations with verified-send logic
 * already proven in the tool layer (send/edit/delete/forward/react/
 * press/join/leave/block/pin/mute/archive/sticker/gif) reuse
 * {@link VeloMcpTools#callDataTool} with the same safety locks
 * (explicit target, confirm=true injected only for the destructive
 * actions this API itself exposes as explicit user actions in the UI).
 *
 * Dialog ids are Telegram Android style: user = +user_id, basic group
 * = -chat_id, channel/supergroup = -channel_id (NOT the telegram-tt
 * -(10^12+id) form; the laptop adapter translates).
 */
public class VeloPhoneApi {

    private VeloPhoneApi() {
    }

    /** Returns a response for contract routes, or null. */
    public static VeloHttp.Response handle(VeloHttp.Request request)
            throws Exception {
        String uri = request.uri;
        boolean get = request.method == VeloHttp.Method.GET;
        boolean post = request.method == VeloHttp.Method.POST;
        switch (uri) {
            case "/api/tg/dialogs":
                return get ? dialogs(request) : null;
            case "/api/tg/history":
                return get ? history(request) : null;
            case "/api/tg/message":
                return get ? message(request) : null;
            case "/api/tg/messages_by_id":
                return post ? messagesById(request) : null;
            case "/api/tg/peer":
                return get ? peer(request) : null;
            case "/api/tg/me":
                return get ? me(request) : null;
            case "/api/tg/folders":
                return get ? folders(request) : null;
            case "/api/tg/members":
                return get ? members(request) : null;
            case "/api/tg/search":
                return get ? search(request) : null;
            case "/api/tg/search_messages":
                return get ? searchMessages(request) : null;
            case "/api/tg/send":
                return post ? send(request) : null;
            case "/api/tg/send_media":
                return post ? sendMedia(request) : null;
            case "/api/tg/edit":
                return post ? edit(request) : null;
            case "/api/tg/delete":
                return post ? delete(request) : null;
            case "/api/tg/forward":
                return post ? forward(request) : null;
            case "/api/tg/read":
                return post ? read(request) : null;
            case "/api/tg/typing":
                return post ? typing(request) : null;
            case "/api/tg/draft":
                return post ? draft(request)
                        : (get ? draftGet(request) : null);
            case "/api/tg/react":
                return post ? react(request) : null;
            case "/api/tg/press_button":
                return post ? pressButton(request) : null;
            case "/api/tg/pin":
                return post ? pin(request) : null;
            case "/api/tg/vote":
                return post ? vote(request) : null;
            case "/api/tg/report":
                return post ? report(request) : null;
            case "/api/tg/join":
                return post ? join(request) : null;
            case "/api/tg/leave":
                return post ? leave(request) : null;
            case "/api/tg/block":
                return post ? block(request) : null;
            case "/api/tg/dialog_flags":
                return post ? dialogFlags(request) : null;
            case "/api/tg/folder_edit":
                return post ? folderEdit(request) : null;
            case "/api/tg/folder_delete":
                return post ? folderDelete(request) : null;
            case "/api/tg/folders_order":
                return post ? foldersOrder(request) : null;
            case "/api/tg/stickers":
                return get ? stickers(request) : null;
            case "/api/tg/gifs":
                return get ? gifs(request) : null;
            case "/api/tg/send_sticker":
                return post ? sendStickerGif(request, true) : null;
            case "/api/tg/send_gif":
                return post ? sendStickerGif(request, false) : null;
            case "/api/tg/changes":
                return get ? changes(request) : null;
            default:
                return null;
        }
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    static boolean validAccount(int account) {
        return account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT
                && UserConfig.getInstance(account).isClientActivated();
    }

    private static int accountOf(VeloHttp.Request request) {
        return parseInt(request.param("account"), -1);
    }

    private static int accountOf(JSONObject body) {
        return body.has("account") ? body.optInt("account", -1) : -1;
    }

    private static VeloHttp.Response badAccount() {
        return VeloHttp.Response.error(VeloHttp.Status.BAD_REQUEST,
                "invalid_arguments",
                "account is missing or not logged in");
    }

    private static VeloHttp.Response ok(JSONObject body) throws Exception {
        body.put("ok", true);
        return VeloHttp.Response.json(body);
    }

    private static VeloHttp.Response fail(String message) {
        return fail(null, message);
    }

    /** velo36: structured {ok:false, error, code} on every failure. */
    private static VeloHttp.Response fail(String code, String message) {
        String text = message == null ? "failed" : message;
        String derived = code;
        if (derived == null || derived.isEmpty()) {
            String m = text.toLowerCase(Locale.US);
            if (m.contains("not visible") || m.contains("not found")) {
                derived = "not_found";
            } else if (m.contains("is required") || m.contains("missing")
                    || m.contains("invalid")) {
                derived = "invalid_arguments";
            } else if (m.contains("timeout") || m.contains("timed out")) {
                derived = "timeout";
            } else if (m.contains("confirm")) {
                derived = "safety_refused";
            } else {
                derived = "telegram_error";
            }
        }
        return VeloHttp.Response.error(VeloHttp.Status.BAD_REQUEST,
                derived, text);
    }

    static int parseInt(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    static long parseLong(String value, long fallback) {
        try {
            return value == null ? fallback : Long.parseLong(value.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String str(String value) {
        return value == null ? "" : value;
    }

    /** Raw MTProto request on one account, bounded wait. */
    private static class Sync {
        TLObject response;
        String error;
    }

    private static Sync sendSync(int account, TLObject req, int timeoutSeconds) {
        Sync result = new Sync();
        if (Thread.currentThread().isInterrupted()) {
            result.error = "interrupted";
            return result;
        }
        CountDownLatch latch = new CountDownLatch(1);
        ConnectionsManager.getInstance(account).sendRequest(req,
                (response, error) -> {
                    result.response = response;
                    result.error = error == null ? null
                            : (error.text == null ? "server error" : error.text);
                    latch.countDown();
                });
        try {
            if (!latch.await(timeoutSeconds, TimeUnit.SECONDS)
                    && result.response == null && result.error == null) {
                result.error = "timeout after " + timeoutSeconds + "s";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (result.response == null && result.error == null) {
                result.error = "interrupted";
            }
        }
        return result;
    }

    /** InputPeer for a dialog id, loading the peer first when needed. */
    private static TLRPC.InputPeer inputPeer(int account, long dialogId) {
        if (dialogId == 0) {
            return null;
        }
        // velo36: monoforum ids preserved, tt/Bot-API forms normalized.
        dialogId = normalizeDialogId(account, dialogId);
        MessagesController controller = MessagesController.getInstance(account);
        TLRPC.InputPeer peer = controller.getInputPeer(dialogId);
        if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
            VeloAiTools.ensurePeer(account, dialogId);
            peer = controller.getInputPeer(dialogId);
        }
        if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
            peer = VeloAiTools.inputPeerForDialog(account, dialogId);
        }
        return peer;
    }

    private static boolean isChannel(int account, long dialogId) {
        if (dialogId >= 0) {
            return false;
        }
        TLRPC.Chat chat = MessagesController.getInstance(account)
                .getChat(-dialogId);
        return chat != null && ChatObject.isChannel(chat);
    }

    /**
     * Runs one proven data tool for this account and returns its JSON.
     * The tool layer enforces explicit targets and confirm flags; the
     * caller of this helper has already named the target explicitly in
     * the contract request.
     */
    private static JSONObject tool(int account, String name, JSONObject args)
            throws Exception {
        args.put("account", account);
        return VeloMcpTools.callDataTool(name, args);
    }

    private static VeloHttp.Response toolResponse(JSONObject result)
            throws Exception {
        if (result == null) {
            return fail("tool returned nothing");
        }
        if (!result.optBoolean("ok", false)) {
            return fail(result.optString("code", "telegram_error"),
                    result.optString("error", "failed"));
        }
        return ok(result);
    }

    // ------------------------------------------------------------------
    // Serializers (contract shapes)
    // ------------------------------------------------------------------

    public static JSONObject userJson(TLRPC.User user) throws Exception {
        JSONObject o = new JSONObject();
        if (user == null) {
            return o;
        }
        o.put("id", user.id);
        o.put("first_name", str(user.first_name));
        o.put("last_name", str(user.last_name));
        String username = UserObject.getPublicUsername(user);
        o.put("username", username == null ? str(user.username) : username);
        o.put("phone", str(user.phone));
        o.put("bot", user.bot);
        o.put("premium", user.premium);
        o.put("verified", user.verified);
        o.put("scam", user.scam);
        o.put("fake", user.fake);
        o.put("deleted", user.deleted);
        o.put("support", user.support);
        o.put("contact", user.contact);
        o.put("self", user.self);
        boolean online = user.status instanceof TLRPC.TL_userStatusOnline;
        o.put("online", online);
        o.put("last_seen", user.status == null ? 0 : user.status.expires);
        o.put("has_photo", user.photo != null
                && !(user.photo instanceof TLRPC.TL_userProfilePhotoEmpty));
        return o;
    }

    public static JSONObject chatJson(TLRPC.Chat chat) throws Exception {
        JSONObject o = new JSONObject();
        if (chat == null) {
            return o;
        }
        o.put("id", -chat.id);
        o.put("type", ChatObject.isChannel(chat)
                ? (chat.megagroup ? "supergroup" : "channel") : "group");
        o.put("title", str(chat.title));
        String username = ChatObject.getPublicUsername(chat);
        o.put("username", username == null ? str(chat.username) : username);
        o.put("members_count", chat.participants_count);
        o.put("verified", chat.verified);
        o.put("scam", chat.scam);
        o.put("fake", chat.fake);
        o.put("forum", chat.forum);
        o.put("monoforum", chat.monoforum);
        o.put("broadcast", chat.broadcast);
        o.put("megagroup", chat.megagroup);
        o.put("left", chat.left);
        o.put("kicked", chat.kicked);
        o.put("creator", chat.creator);
        o.put("has_photo", chat.photo != null
                && !(chat.photo instanceof TLRPC.TL_chatPhotoEmpty));
        o.put("linked_chat_id", 0);
        return o;
    }

    private static JSONArray usersJson(ArrayList<TLRPC.User> users)
            throws Exception {
        JSONArray out = new JSONArray();
        HashSet<Long> seen = new HashSet<>();
        if (users != null) {
            for (TLRPC.User user : users) {
                if (user != null && seen.add(user.id)) {
                    out.put(userJson(user));
                }
            }
        }
        return out;
    }

    private static JSONArray chatsJson(ArrayList<TLRPC.Chat> chats)
            throws Exception {
        JSONArray out = new JSONArray();
        HashSet<Long> seen = new HashSet<>();
        if (chats != null) {
            for (TLRPC.Chat chat : chats) {
                if (chat != null && seen.add(chat.id)) {
                    out.put(chatJson(chat));
                }
            }
        }
        return out;
    }

    private static String entityType(TLRPC.MessageEntity entity) {
        String name = entity.getClass().getSimpleName();
        if (name.startsWith("TL_messageEntity")) {
            name = name.substring("TL_messageEntity".length());
        } else if (name.startsWith("TL_inputMessageEntity")) {
            name = name.substring("TL_inputMessageEntity".length());
        }
        if (name.isEmpty()) {
            return "unknown";
        }
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private static JSONArray entitiesJson(ArrayList<TLRPC.MessageEntity> entities)
            throws Exception {
        JSONArray out = new JSONArray();
        if (entities == null) {
            return out;
        }
        for (TLRPC.MessageEntity entity : entities) {
            if (entity == null) {
                continue;
            }
            JSONObject o = new JSONObject();
            o.put("type", entityType(entity));
            o.put("offset", entity.offset);
            o.put("length", entity.length);
            if (entity instanceof TLRPC.TL_messageEntityTextUrl) {
                o.put("url", str(((TLRPC.TL_messageEntityTextUrl) entity).url));
            } else if (entity.url != null && !entity.url.isEmpty()) {
                o.put("url", entity.url);
            }
            if (entity instanceof TLRPC.TL_messageEntityMentionName) {
                o.put("user_id",
                        ((TLRPC.TL_messageEntityMentionName) entity).user_id);
            }
            if (entity instanceof TLRPC.TL_messageEntityCustomEmoji) {
                o.put("document_id",
                        ((TLRPC.TL_messageEntityCustomEmoji) entity).document_id);
            }
            if (entity.language != null && !entity.language.isEmpty()) {
                o.put("language", entity.language);
            }
            out.put(o);
        }
        return out;
    }

    private static JSONArray buttonsJson(TLRPC.Message message)
            throws Exception {
        JSONArray rows = new JSONArray();
        if (message == null || message.reply_markup == null) {
            return rows;
        }
        if (message.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
            for (TL_keyboard.KeyboardInlineButtonRow row
                    : ((TLRPC.TL_replyInlineMarkup) message.reply_markup).rows) {
                JSONArray rowJson = new JSONArray();
                for (TL_keyboard.KeyboardInlineButton button : row.buttons) {
                    JSONObject o = new JSONObject();
                    o.put("text", str(button.text));
                    TL_keyboard.TL_inlineButtonTypeCallback callback =
                            org.telegram.messenger.utils.tlutils.TLKeyboardHelper
                                    .getType(button,
                                            TL_keyboard.TL_inlineButtonTypeCallback.class);
                    TL_keyboard.TL_inlineButtonTypeUrl url =
                            org.telegram.messenger.utils.tlutils.TLKeyboardHelper
                                    .getType(button,
                                            TL_keyboard.TL_inlineButtonTypeUrl.class);
                    TL_keyboard.TL_inlineButtonTypeWebView webView =
                            org.telegram.messenger.utils.tlutils.TLKeyboardHelper
                                    .getType(button,
                                            TL_keyboard.TL_inlineButtonTypeWebView.class);
                    TL_keyboard.TL_inlineButtonTypeSwitchInline switchInline =
                            org.telegram.messenger.utils.tlutils.TLKeyboardHelper
                                    .getType(button,
                                            TL_keyboard.TL_inlineButtonTypeSwitchInline.class);
                    if (callback != null) {
                        o.put("type", "callback");
                        o.put("data", callback.data == null ? ""
                                : Base64.encodeToString(callback.data,
                                        Base64.NO_WRAP));
                    } else if (url != null) {
                        o.put("type", "url");
                        o.put("url", str(url.url));
                    } else if (webView != null) {
                        o.put("type", "webview");
                        o.put("url", str(webView.url));
                    } else if (switchInline != null) {
                        o.put("type", "switch_inline");
                        o.put("query", str(switchInline.query));
                    } else {
                        o.put("type", "other");
                    }
                    rowJson.put(o);
                }
                rows.put(rowJson);
            }
        } else if (message.reply_markup instanceof TLRPC.TL_replyKeyboardMarkup) {
            for (TL_keyboard.KeyboardButtonRow row
                    : ((TLRPC.TL_replyKeyboardMarkup) message.reply_markup).rows) {
                JSONArray rowJson = new JSONArray();
                for (TL_keyboard.KeyboardButton button : row.buttons) {
                    JSONObject o = new JSONObject();
                    o.put("text", str(button.text));
                    o.put("type", "reply_keyboard");
                    rowJson.put(o);
                }
                rows.put(rowJson);
            }
        }
        return rows;
    }

    private static JSONObject documentMediaJson(TLRPC.Document document)
            throws Exception {
        JSONObject o = new JSONObject();
        String kind = VeloAiMedia.kindOfDocument(document);
        o.put("kind", kind);
        o.put("document_id", document.id);
        o.put("size", document.size);
        o.put("mime", str(document.mime_type));
        o.put("duration", VeloAiMedia.durationOf(document));
        o.put("thumb_available", document.thumbs != null
                && !document.thumbs.isEmpty());
        String fileName = str(document.file_name);
        if (document.attributes != null) {
            for (TLRPC.DocumentAttribute attr : document.attributes) {
                if (attr instanceof TLRPC.TL_documentAttributeFilename
                        && attr.file_name != null) {
                    fileName = attr.file_name;
                }
                if (attr instanceof TLRPC.TL_documentAttributeVideo
                        || attr instanceof TLRPC.TL_documentAttributeImageSize) {
                    o.put("width", attr.w);
                    o.put("height", attr.h);
                    if (attr.duration > 0) {
                        o.put("duration", (int) attr.duration);
                    }
                }
                if (attr instanceof TLRPC.TL_documentAttributeSticker) {
                    o.put("alt", str(attr.alt));
                    if (attr.stickerset != null) {
                        o.put("pack_id", attr.stickerset.id);
                        o.put("pack_short_name",
                                str(attr.stickerset.short_name));
                    }
                }
                if (attr instanceof TLRPC.TL_documentAttributeAudio) {
                    o.put("title", str(attr.title));
                    o.put("performer", str(attr.performer));
                    o.put("voice", attr.voice);
                    if (attr.duration > 0) {
                        o.put("duration", (int) attr.duration);
                    }
                }
            }
        }
        o.put("file_name", fileName);
        return o;
    }

    private static JSONObject photoMediaJson(TLRPC.Photo photo)
            throws Exception {
        JSONObject o = new JSONObject();
        o.put("kind", "photo");
        o.put("photo_id", photo.id);
        TLRPC.PhotoSize best = photo.sizes == null ? null
                : FileLoader.getClosestPhotoSizeWithSize(photo.sizes, 1280);
        o.put("width", best == null ? 0 : best.w);
        o.put("height", best == null ? 0 : best.h);
        o.put("size", best == null ? 0 : best.size);
        o.put("mime", "image/jpeg");
        o.put("thumb_available", photo.sizes != null && photo.sizes.size() > 1);
        return o;
    }

    private static JSONObject mediaJson(TLRPC.Message message)
            throws Exception {
        if (message == null || message.media == null
                || message.media instanceof TLRPC.TL_messageMediaEmpty) {
            return null;
        }
        TLRPC.MessageMedia media = message.media;
        if (media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null) {
            return photoMediaJson(media.photo);
        }
        if (media.document != null) {
            return documentMediaJson(media.document);
        }
        JSONObject o = new JSONObject();
        if (media instanceof TLRPC.TL_messageMediaPoll) {
            TLRPC.TL_messageMediaPoll pollMedia =
                    (TLRPC.TL_messageMediaPoll) media;
            o.put("kind", "poll");
            JSONObject poll = new JSONObject();
            if (pollMedia.poll != null) {
                poll.put("question", pollMedia.poll.question == null ? ""
                        : str(pollMedia.poll.question.text));
                poll.put("closed", pollMedia.poll.closed);
                poll.put("multiple_choice", pollMedia.poll.multiple_choice);
                poll.put("quiz", pollMedia.poll.quiz);
                JSONArray options = new JSONArray();
                HashMap<String, TLRPC.PollAnswerVoters> votersByOption =
                        new HashMap<>();
                if (pollMedia.results != null
                        && pollMedia.results.results != null) {
                    for (TLRPC.PollAnswerVoters voters
                            : pollMedia.results.results) {
                        if (voters.option != null) {
                            votersByOption.put(Base64.encodeToString(
                                    voters.option, Base64.NO_WRAP), voters);
                        }
                    }
                }
                if (pollMedia.poll.answers != null) {
                    for (TLRPC.PollAnswer answer : pollMedia.poll.answers) {
                        JSONObject option = new JSONObject();
                        option.put("text", answer.text == null ? ""
                                : str(answer.text.text));
                        String key = answer.option == null ? ""
                                : Base64.encodeToString(answer.option,
                                        Base64.NO_WRAP);
                        option.put("option", key);
                        TLRPC.PollAnswerVoters voters = votersByOption.get(key);
                        option.put("voters", voters == null ? 0 : voters.voters);
                        option.put("chosen", voters != null && voters.chosen);
                        options.put(option);
                    }
                }
                poll.put("options", options);
                poll.put("total_voters", pollMedia.results == null ? 0
                        : pollMedia.results.total_voters);
            }
            o.put("poll", poll);
            return o;
        }
        if (media instanceof TLRPC.TL_messageMediaWebPage
                && media.webpage != null) {
            o.put("kind", "webpage");
            o.put("url", str(media.webpage.url));
            o.put("display_url", str(media.webpage.display_url));
            o.put("site_name", str(media.webpage.site_name));
            o.put("title", str(media.webpage.title));
            o.put("description", str(media.webpage.description));
            o.put("author", str(media.webpage.author));
            o.put("thumb_available", media.webpage.photo != null
                    || media.webpage.document != null);
            if (media.webpage.photo != null) {
                o.put("photo", photoMediaJson(media.webpage.photo));
            }
            if (media.webpage.document != null) {
                o.put("document", documentMediaJson(media.webpage.document));
            }
            return o;
        }
        if (media.geo != null) {
            o.put("kind", "location");
            o.put("lat", media.geo.lat);
            o.put("lon", media.geo._long);
            if (media instanceof TLRPC.TL_messageMediaVenue) {
                o.put("title", str(media.title));
                o.put("address", str(media.address));
            }
            return o;
        }
        if (media instanceof TLRPC.TL_messageMediaContact) {
            o.put("kind", "contact");
            o.put("phone", str(media.phone_number));
            o.put("first_name", str(media.first_name));
            o.put("last_name", str(media.last_name));
            o.put("user_id", media.user_id);
            o.put("vcard", str(media.vcard));
            return o;
        }
        if (media.game != null) {
            o.put("kind", "game");
            o.put("title", str(media.game.title));
            o.put("description", str(media.game.description));
            o.put("thumb_available", media.game.photo != null
                    || media.game.document != null);
            return o;
        }
        if (media instanceof TLRPC.TL_messageMediaInvoice) {
            o.put("kind", "invoice");
            o.put("title", str(media.title));
            o.put("description", str(media.description));
            o.put("currency", str(media.currency));
            o.put("total_amount", media.total_amount);
            return o;
        }
        if (media instanceof TLRPC.TL_messageMediaDice) {
            o.put("kind", "dice");
            o.put("emoticon", str(((TLRPC.TL_messageMediaDice) media).emoticon));
            o.put("value", ((TLRPC.TL_messageMediaDice) media).value);
            return o;
        }
        // Anything else Telegram displays: name it honestly instead of
        // dropping it, so the UI can show a placeholder with the kind.
        String name = media.getClass().getSimpleName();
        o.put("kind", name.replace("TL_messageMedia", "")
                .toLowerCase(Locale.US));
        o.put("thumb_available", false);
        return o;
    }

    /** Contract message object. Text/entities only; never media bytes. */
    public static JSONObject messageJson(int account, TLRPC.Message message)
            throws Exception {
        JSONObject o = new JSONObject();
        if (message == null) {
            return o;
        }
        o.put("id", message.id);
        o.put("chat_id", message.peer_id == null ? 0
                : DialogObject.getPeerDialogId(message.peer_id));
        o.put("date", message.date);
        o.put("out", message.out);
        o.put("sender_id", message.from_id == null ? 0
                : DialogObject.getPeerDialogId(message.from_id));
        o.put("text", str(message.message));
        o.put("entities", entitiesJson(message.entities));
        o.put("reply_to_id", message.reply_to == null ? 0
                : message.reply_to.reply_to_msg_id);
        if (message.reply_to != null
                && message.reply_to.quote_text != null
                && !message.reply_to.quote_text.isEmpty()) {
            o.put("reply_quote", message.reply_to.quote_text);
        }
        if (message.fwd_from == null) {
            o.put("forward", JSONObject.NULL);
        } else {
            JSONObject forward = new JSONObject();
            forward.put("from_id", message.fwd_from.from_id == null ? 0
                    : DialogObject.getPeerDialogId(message.fwd_from.from_id));
            forward.put("from_name", str(message.fwd_from.from_name));
            forward.put("date", message.fwd_from.date);
            forward.put("channel_post", message.fwd_from.channel_post);
            o.put("forward", forward);
        }
        o.put("views", message.views);
        o.put("forwards", message.forwards);
        JSONArray reactions = new JSONArray();
        if (message.reactions != null && message.reactions.results != null) {
            for (TLRPC.ReactionCount count : message.reactions.results) {
                JSONObject reaction = new JSONObject();
                if (count.reaction instanceof TLRPC.TL_reactionEmoji) {
                    reaction.put("reaction",
                            str(((TLRPC.TL_reactionEmoji) count.reaction).emoticon));
                } else if (count.reaction
                        instanceof TLRPC.TL_reactionCustomEmoji) {
                    reaction.put("reaction", "");
                    reaction.put("custom_emoji_id",
                            ((TLRPC.TL_reactionCustomEmoji) count.reaction)
                                    .document_id);
                } else if (count.reaction
                        instanceof TLRPC.TL_reactionPaid) {
                    // velo38: paid (stars) reactions were dropped.
                    reaction.put("reaction", "");
                    reaction.put("type", "paid");
                } else {
                    continue;
                }
                reaction.put("count", count.count);
                reaction.put("chosen", count.chosen);
                reactions.put(reaction);
            }
        }
        o.put("reactions", reactions);
        o.put("buttons", buttonsJson(message));
        JSONObject media = mediaJson(message);
        o.put("media", media == null ? JSONObject.NULL : media);
        o.put("edit_date", message.edit_date);
        o.put("pinned", message.pinned);
        o.put("grouped_id", message.grouped_id);
        o.put("via_bot", str(message.via_bot_name));
        o.put("post_author", str(message.post_author));
        o.put("mentioned", message.mentioned);
        o.put("silent", message.silent);
        if (message.action != null) {
            o.put("action", message.action.getClass().getSimpleName()
                    .replace("TL_messageAction", "")
                    .toLowerCase(Locale.US));
        }
        return o;
    }

    private static JSONArray messagesJson(int account,
                                          ArrayList<TLRPC.Message> messages)
            throws Exception {
        JSONArray out = new JSONArray();
        if (messages != null) {
            for (TLRPC.Message message : messages) {
                if (message != null) {
                    out.put(messageJson(account, message));
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    private static VeloHttp.Response dialogs(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        int limit = clamp(parseInt(request.param("limit"), 100), 1, 100);
        int offsetDate = parseInt(request.param("offset_date"), 0);
        int offsetId = parseInt(request.param("offset_id"), 0);
        long offsetPeer = parseLong(request.param("offset_peer"), 0);
        boolean archived = "1".equals(request.param("archived"));
        int folder = archived ? 1
                : parseInt(request.param("folder"), 0);
        // velo33: warm local state truly in background. ensureDialogsLoaded
        // sleep-polls up to ~27 s; calling it inline blocked every first
        // dialogs request per account (accounts that "never load").
        final int warmFolder = Math.max(0, folder);
        new Thread(() -> VeloAiTools.ensureDialogsLoaded(account, warmFolder),
                "VeloWarmDialogs").start();

        TLRPC.TL_messages_getDialogs req = new TLRPC.TL_messages_getDialogs();
        req.folder_id = folder;
        req.offset_date = offsetDate;
        req.offset_id = offsetId;
        req.limit = limit;
        req.hash = 0;
        if (offsetPeer != 0) {
            TLRPC.InputPeer peer = inputPeer(account, offsetPeer);
            req.offset_peer = peer == null
                    ? new TLRPC.TL_inputPeerEmpty() : peer;
        } else {
            req.offset_peer = new TLRPC.TL_inputPeerEmpty();
        }
        if (folder != 0) {
            req.flags |= 2; // folder_id present (FLAG_1)
        }
        Sync result = sendSync(account, req, 25);
        if (result.error != null
                || !(result.response instanceof TLRPC.messages_Dialogs)) {
            return fail("could not load dialogs"
                    + (result.error == null ? "" : ": " + result.error));
        }
        TLRPC.messages_Dialogs page = (TLRPC.messages_Dialogs) result.response;
        MessagesController controller = MessagesController.getInstance(account);
        controller.putUsers(page.users, false);
        controller.putChats(page.chats, false);

        HashMap<Long, TLRPC.User> usersById = new HashMap<>();
        for (TLRPC.User user : page.users) {
            usersById.put(user.id, user);
        }
        HashMap<Long, TLRPC.Chat> chatsById = new HashMap<>();
        for (TLRPC.Chat chat : page.chats) {
            chatsById.put(chat.id, chat);
        }
        HashMap<String, TLRPC.Message> topByKey = new HashMap<>();
        for (TLRPC.Message message : page.messages) {
            long did = message.peer_id == null ? 0
                    : DialogObject.getPeerDialogId(message.peer_id);
            topByKey.put(did + ":" + message.id, message);
        }
        // Folder membership from local filter state (alwaysShow lists).
        HashMap<Long, JSONArray> folderIdsByDialog = new HashMap<>();
        try {
            for (MessagesController.DialogFilter filter
                    : controller.getDialogFilters()) {
                if (filter.id == 0 || filter.alwaysShow == null) {
                    continue;
                }
                for (Long did : filter.alwaysShow) {
                    JSONArray ids = folderIdsByDialog.get(did);
                    if (ids == null) {
                        ids = new JSONArray();
                        folderIdsByDialog.put(did, ids);
                    }
                    ids.put(filter.id);
                }
            }
        } catch (Throwable ignored) {
        }

        JSONArray dialogs = new JSONArray();
        long nowSeconds = System.currentTimeMillis() / 1000;
        TLRPC.Dialog last = null;
        TLRPC.Message lastTop = null;
        for (TLRPC.Dialog dialog : page.dialogs) {
            DialogObject.initDialog(dialog);
            long did = dialog.id;
            if (did == 0 && dialog.peer != null) {
                did = DialogObject.getPeerDialogId(dialog.peer);
            }
            // velo37: never report the virtual Velo-AI dialog
            // (4242424242) in get_dialogs_page, matching list_chats.
            if (VeloAiDialog.isVeloAiDialog(did)) {
                continue;
            }
            JSONObject o = new JSONObject();
            o.put("chat_id", did);
            TLRPC.User user = did > 0 ? usersById.get(did) : null;
            if (user == null && did > 0) {
                user = controller.getUser(did);
            }
            TLRPC.Chat chat = did < 0 ? chatsById.get(-did) : null;
            if (chat == null && did < 0) {
                chat = controller.getChat(-did);
            }
            String type;
            String title;
            String username;
            JSONObject peerJson;
            if (user != null) {
                type = user.bot ? "bot" : "user";
                title = (str(user.first_name) + " "
                        + str(user.last_name)).trim();
                username = str(user.username);
                peerJson = userJson(user);
            } else if (chat != null) {
                type = ChatObject.isChannel(chat)
                        ? (chat.megagroup ? "supergroup" : "channel")
                        : "group";
                title = str(chat.title);
                username = str(chat.username);
                peerJson = chatJson(chat);
            } else {
                type = did > 0 ? "user" : "group";
                title = String.valueOf(did);
                username = "";
                peerJson = new JSONObject();
                peerJson.put("id", did);
            }
            o.put("peer_type", type);
            o.put("title", title);
            o.put("username", username);
            o.put("unread_count", dialog.unread_count);
            o.put("unread_mentions", dialog.unread_mentions_count);
            o.put("unread_reactions", dialog.unread_reactions_count);
            o.put("read_inbox_max_id", dialog.read_inbox_max_id);
            o.put("read_outbox_max_id", dialog.read_outbox_max_id);
            o.put("pinned", dialog.pinned);
            o.put("archived", dialog.folder_id == 1);
            o.put("folder_id", dialog.folder_id);
            boolean muted = dialog.notify_settings != null
                    && dialog.notify_settings.mute_until > nowSeconds;
            try {
                muted = muted || controller.isDialogMuted(did);
            } catch (Throwable ignored) {
            }
            o.put("muted", muted);
            o.put("unread_mark", dialog.unread_mark);
            JSONArray folderIds = folderIdsByDialog.get(did);
            o.put("folder_ids", folderIds == null ? new JSONArray() : folderIds);
            if (dialog.draft != null
                    && dialog.draft instanceof TLRPC.TL_draftMessage
                    && dialog.draft.message != null
                    && !dialog.draft.message.isEmpty()) {
                JSONObject draft = new JSONObject();
                draft.put("text", dialog.draft.message);
                draft.put("date", dialog.draft.date);
                draft.put("entities", entitiesJson(dialog.draft.entities));
                o.put("draft", draft);
            } else {
                o.put("draft", JSONObject.NULL);
            }
            TLRPC.Message top = topByKey.get(did + ":" + dialog.top_message);
            o.put("last_message", top == null ? JSONObject.NULL
                    : messageJson(account, top));
            o.put("peer", peerJson);
            dialogs.put(o);
            last = dialog;
            lastTop = top;
        }

        JSONObject out = new JSONObject();
        out.put("dialogs", dialogs);
        out.put("users", usersJson(page.users));
        out.put("chats", chatsJson(page.chats));
        int total = page.count > 0 ? page.count : dialogs.length();
        out.put("total", total);
        if (last != null) {
            long lastDid = last.id != 0 ? last.id
                    : DialogObject.getPeerDialogId(last.peer);
            out.put("next_offset_date", lastTop != null ? lastTop.date
                    : last.last_message_date);
            out.put("next_offset_id", last.top_message);
            out.put("next_offset_peer", lastDid);
        } else {
            out.put("next_offset_date", 0);
            out.put("next_offset_id", 0);
            out.put("next_offset_peer", 0);
        }
        boolean fullyLoaded = dialogs.length() < limit
                || page instanceof TLRPC.TL_messages_dialogs;
        out.put("is_fully_loaded", fullyLoaded);
        return ok(out);
    }

    private static VeloHttp.Response history(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = parseLong(request.param("chat"), 0);
        int limit = clamp(parseInt(request.param("limit"), 50), 1, 100);
        int offsetId = parseInt(request.param("offset_id"), 0);
        int addOffset = parseInt(request.param("add_offset"), 0);
        if (chatId == 0) {
            return fail("chat is required");
        }
        TLRPC.InputPeer peer = inputPeer(account, chatId);
        if (peer == null) {
            return fail("chat " + chatId + " is not visible to this account");
        }
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = peer;
        req.offset_id = offsetId;
        req.add_offset = addOffset;
        req.limit = limit;
        req.hash = 0;
        // Text first: this returns message JSON only, never media bytes.
        // Media loads in parallel through /api/tg/media on its own lane.
        Sync result = sendSync(account, req, 25);
        if (result.error != null
                || !(result.response instanceof TLRPC.messages_Messages)) {
            return fail("could not load history"
                    + (result.error == null ? "" : ": " + result.error));
        }
        TLRPC.messages_Messages page =
                (TLRPC.messages_Messages) result.response;
        MessagesController controller = MessagesController.getInstance(account);
        controller.putUsers(page.users, false);
        controller.putChats(page.chats, false);
        JSONObject out = new JSONObject();
        out.put("messages", messagesJson(account, page.messages));
        out.put("users", usersJson(page.users));
        out.put("chats", chatsJson(page.chats));
        out.put("count", page.count > 0 ? page.count : page.messages.size());
        return ok(out);
    }

    private static JSONObject messageBundle(int account, long chatId,
                                            ArrayList<Integer> ids)
            throws Exception {
        JSONObject out = new JSONObject();
        JSONArray messages = new JSONArray();
        HashMap<Long, TLRPC.User> users = new HashMap<>();
        HashMap<Long, TLRPC.Chat> chats = new HashMap<>();
        // Network fetch in one request where possible; local/history
        // fallback per missing id (bot/private chats included).
        ArrayList<Integer> missing = new ArrayList<>(ids);
        TLObject req;
        if (isChannel(account, chatId)) {
            TLRPC.Chat chat = MessagesController.getInstance(account)
                    .getChat(-chatId);
            TLRPC.TL_channels_getMessages get =
                    new TLRPC.TL_channels_getMessages();
            get.channel = MessagesController.getInputChannel(chat);
            get.id.addAll(ids);
            req = get;
        } else {
            TLRPC.TL_messages_getMessages get =
                    new TLRPC.TL_messages_getMessages();
            get.id.addAll(ids);
            req = get;
        }
        Sync result = sendSync(account, req, 20);
        if (result.response instanceof TLRPC.messages_Messages) {
            TLRPC.messages_Messages page =
                    (TLRPC.messages_Messages) result.response;
            MessagesController controller =
                    MessagesController.getInstance(account);
            controller.putUsers(page.users, false);
            controller.putChats(page.chats, false);
            for (TLRPC.User user : page.users) {
                users.put(user.id, user);
            }
            for (TLRPC.Chat chat : page.chats) {
                chats.put(chat.id, chat);
            }
            HashMap<Integer, TLRPC.Message> byId = new HashMap<>();
            for (TLRPC.Message message : page.messages) {
                byId.put(message.id, message);
            }
            for (Integer id : ids) {
                TLRPC.Message message = byId.get(id);
                if (message != null) {
                    messages.put(messageJson(account, message));
                    missing.remove(id);
                }
            }
        }
        for (Integer id : missing) {
            TLRPC.Message message =
                    VeloAiTools.loadMessageForWeb(account, chatId, id);
            if (message != null) {
                messages.put(messageJson(account, message));
            }
        }
        out.put("messages", messages);
        out.put("users", usersJson(new ArrayList<>(users.values())));
        out.put("chats", chatsJson(new ArrayList<>(chats.values())));
        return out;
    }

    private static VeloHttp.Response message(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = parseLong(request.param("chat"), 0);
        int messageId = parseInt(request.param("message_id"), 0);
        if (chatId == 0 || messageId == 0) {
            return fail("chat and message_id are required");
        }
        ArrayList<Integer> ids = new ArrayList<>();
        ids.add(messageId);
        JSONObject bundle = messageBundle(account, chatId, ids);
        JSONArray messages = bundle.optJSONArray("messages");
        if (messages == null || messages.length() == 0) {
            return VeloHttp.Response.error(VeloHttp.Status.NOT_FOUND,
                    "message is not visible to this account");
        }
        JSONObject out = new JSONObject();
        out.put("message", messages.getJSONObject(0));
        out.put("users", bundle.optJSONArray("users"));
        out.put("chats", bundle.optJSONArray("chats"));
        return ok(out);
    }

    private static VeloHttp.Response messagesById(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = body.optLong("chat", 0);
        JSONArray idsJson = body.optJSONArray("ids");
        if (chatId == 0 || idsJson == null || idsJson.length() == 0) {
            return fail("chat and ids are required");
        }
        ArrayList<Integer> ids = new ArrayList<>();
        for (int i = 0; i < idsJson.length() && ids.size() < 100; i++) {
            int id = idsJson.optInt(i, 0);
            if (id != 0) {
                ids.add(id);
            }
        }
        return ok(messageBundle(account, chatId, ids));
    }

    private static VeloHttp.Response peer(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        long id = parseLong(request.param("id"), 0);
        if (id == 0) {
            return fail("id is required");
        }
        TLObject object = VeloAiTools.ensurePeer(account, id);
        if (object == null) {
            return VeloHttp.Response.error(VeloHttp.Status.NOT_FOUND,
                    "peer is not visible to this account");
        }
        JSONObject out = new JSONObject();
        if (object instanceof TLRPC.User) {
            out.put("user", userJson((TLRPC.User) object));
        } else if (object instanceof TLRPC.Chat) {
            out.put("chat", chatJson((TLRPC.Chat) object));
        }
        // Full info via the proven chat_info tool, reshaped to contract.
        JSONObject args = new JSONObject();
        args.put("chat", String.valueOf(id));
        JSONObject info = tool(account, "chat_info", args);
        JSONObject full = new JSONObject();
        if (info != null && info.optBoolean("ok", false)) {
            full.put("about", info.optString("bio",
                    info.optString("description", "")));
            full.put("members_count", info.optInt("members", 0));
            full.put("online_count", info.optInt("online_count", 0));
            full.put("linked_chat_id",
                    info.optLong("linked_discussion_id", 0));
            full.put("blocked", info.optBoolean("blocked_by_me", false));
            full.put("personal_channel_id",
                    info.optLong("personal_channel_id", 0));
            if (info.has("birthday")) {
                full.put("birthday", info.optJSONObject("birthday"));
            } else {
                full.put("birthday", JSONObject.NULL);
            }
            full.put("pinned_msg_id", info.optInt("pinned_msg_id", 0));
            full.put("common_chats_count",
                    info.optInt("common_groups_count", 0));
            full.put("can_view_participants",
                    info.optBoolean("can_view_participants", false));
            // Keep the richer tool fields available to the adapter too.
            full.put("info", info);
        }
        out.put("full", full);
        return ok(out);
    }

    private static VeloHttp.Response me(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        TLRPC.User self = UserConfig.getInstance(account).getCurrentUser();
        if (self == null) {
            return fail("account has no user loaded");
        }
        JSONObject user = userJson(self);
        user.put("phone", str(UserConfig.getInstance(account).getClientPhone()));
        JSONObject out = new JSONObject();
        out.put("user", user);
        return ok(out);
    }

    private static VeloHttp.Response folders(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        MessagesController controller = MessagesController.getInstance(account);
        JSONArray folders = new JSONArray();
        ArrayList<MessagesController.DialogFilter> filters =
                new ArrayList<>(controller.getDialogFilters());
        boolean hasReal = false;
        for (MessagesController.DialogFilter filter : filters) {
            if (filter.id != 0) {
                hasReal = true;
                break;
            }
        }
        if (hasReal) {
            for (MessagesController.DialogFilter filter : filters) {
                if (filter.id == 0) {
                    continue;
                }
                JSONObject o = new JSONObject();
                o.put("id", filter.id);
                o.put("title", str(filter.name));
                JSONArray chatIds = new JSONArray();
                if (filter.alwaysShow != null) {
                    for (Long did : filter.alwaysShow) {
                        chatIds.put(did.longValue());
                    }
                }
                o.put("chat_ids", chatIds);
                JSONArray pinnedIds = new JSONArray();
                if (filter.pinnedDialogs != null) {
                    for (int i = 0; i < filter.pinnedDialogs.size(); i++) {
                        pinnedIds.put(filter.pinnedDialogs.keyAt(i));
                    }
                }
                o.put("pinned_ids", pinnedIds);
                o.put("emoticon", str(filter.emoticon));
                folders.put(o);
            }
        } else {
            // Non-selected account whose filters were never loaded:
            // ask the server directly instead of reporting none.
            Sync result = sendSync(account,
                    new TLRPC.TL_messages_getDialogFilters(), 20);
            if (result.response instanceof TLRPC.TL_messages_dialogFilters) {
                TLRPC.TL_messages_dialogFilters remote =
                        (TLRPC.TL_messages_dialogFilters) result.response;
                for (TLRPC.DialogFilter filter : remote.filters) {
                    if (filter.id == 0
                            || filter instanceof TLRPC.TL_dialogFilterDefault) {
                        continue;
                    }
                    JSONObject o = new JSONObject();
                    o.put("id", filter.id);
                    o.put("title", filter.title == null ? ""
                            : str(filter.title.text));
                    JSONArray chatIds = new JSONArray();
                    if (filter.include_peers != null) {
                        for (TLRPC.InputPeer peer : filter.include_peers) {
                            chatIds.put(DialogObject.getPeerDialogId(peer));
                        }
                    }
                    o.put("chat_ids", chatIds);
                    JSONArray pinnedIds = new JSONArray();
                    if (filter.pinned_peers != null) {
                        for (TLRPC.InputPeer peer : filter.pinned_peers) {
                            pinnedIds.put(DialogObject.getPeerDialogId(peer));
                        }
                    }
                    o.put("pinned_ids", pinnedIds);
                    o.put("emoticon", str(filter.emoticon));
                    folders.put(o);
                }
            } else if (result.error != null) {
                return fail("could not load folders: " + result.error);
            }
        }
        JSONObject out = new JSONObject();
        out.put("folders", folders);
        return ok(out);
    }

    private static VeloHttp.Response members(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = parseLong(request.param("chat"), 0);
        String filter = request.param("filter");
        if (filter == null || filter.isEmpty()) {
            filter = "recent";
        }
        int offset = Math.max(0, parseInt(request.param("offset"), 0));
        int limit = clamp(parseInt(request.param("limit"), 100), 1, 200);
        if (chatId == 0) {
            return fail("chat is required");
        }
        TLObject object = VeloAiTools.ensurePeer(account, chatId);
        if (!(object instanceof TLRPC.Chat)) {
            return fail("members needs a group, supergroup or channel");
        }
        TLRPC.Chat chat = (TLRPC.Chat) object;
        MessagesController controller = MessagesController.getInstance(account);
        JSONArray members = new JSONArray();
        int total = 0;
        if (ChatObject.isChannel(chat)) {
            TLRPC.TL_channels_getParticipants req =
                    new TLRPC.TL_channels_getParticipants();
            req.channel = MessagesController.getInputChannel(chat);
            req.offset = offset;
            req.limit = limit;
            req.hash = 0;
            switch (filter.toLowerCase(Locale.US)) {
                case "admins":
                    req.filter = new TLRPC.TL_channelParticipantsAdmins();
                    break;
                case "bots":
                    req.filter = new TLRPC.TL_channelParticipantsBots();
                    break;
                case "search": {
                    TLRPC.TL_channelParticipantsSearch search =
                            new TLRPC.TL_channelParticipantsSearch();
                    search.q = str(request.param("q"));
                    req.filter = search;
                    break;
                }
                default:
                    req.filter = new TLRPC.TL_channelParticipantsRecent();
                    break;
            }
            Sync result = sendSync(account, req, 25);
            if (result.error != null
                    || !(result.response
                            instanceof TLRPC.channels_ChannelParticipants)) {
                return fail("could not load members"
                        + (result.error == null ? "" : ": " + result.error));
            }
            TLRPC.channels_ChannelParticipants participants =
                    (TLRPC.channels_ChannelParticipants) result.response;
            controller.putUsers(participants.users, false);
            controller.putChats(participants.chats, false);
            HashMap<Long, TLRPC.User> usersById = new HashMap<>();
            for (TLRPC.User user : participants.users) {
                usersById.put(user.id, user);
            }
            total = participants.count;
            for (TLRPC.ChannelParticipant participant
                    : participants.participants) {
                long userId = participant.peer != null
                        ? DialogObject.getPeerDialogId(participant.peer)
                        : participant.user_id;
                String role = participant
                        instanceof TLRPC.TL_channelParticipantCreator
                        ? "owner"
                        : participant instanceof TLRPC.TL_channelParticipantAdmin
                                ? "admin"
                                : participant instanceof TLRPC.TL_channelParticipantBanned
                                        ? (participant.left ? "left" : "restricted")
                                        : "member";
                JSONObject o = new JSONObject();
                TLRPC.User user = usersById.get(userId);
                o.put("user", user == null
                        ? new JSONObject().put("id", userId)
                        : userJson(user));
                o.put("role", role);
                o.put("rank", str(participant.rank));
                members.put(o);
            }
        } else {
            TLRPC.TL_messages_getFullChat req =
                    new TLRPC.TL_messages_getFullChat();
            req.chat_id = chat.id;
            Sync result = sendSync(account, req, 25);
            if (result.error != null
                    || !(result.response instanceof TLRPC.TL_messages_chatFull)) {
                return fail("could not load members"
                        + (result.error == null ? "" : ": " + result.error));
            }
            TLRPC.TL_messages_chatFull full =
                    (TLRPC.TL_messages_chatFull) result.response;
            controller.putUsers(full.users, false);
            controller.putChats(full.chats, false);
            HashMap<Long, TLRPC.User> usersById = new HashMap<>();
            for (TLRPC.User user : full.users) {
                usersById.put(user.id, user);
            }
            if (full.full_chat != null
                    && full.full_chat.participants != null) {
                ArrayList<TLRPC.ChatParticipant> all =
                        full.full_chat.participants.participants;
                total = all.size();
                for (int i = offset; i < all.size()
                        && members.length() < limit; i++) {
                    TLRPC.ChatParticipant participant = all.get(i);
                    String role = participant
                            instanceof TLRPC.TL_chatParticipantCreator
                            ? "owner"
                            : participant instanceof TLRPC.TL_chatParticipantAdmin
                                    ? "admin" : "member";
                    JSONObject o = new JSONObject();
                    TLRPC.User user = usersById.get(participant.user_id);
                    o.put("user", user == null
                            ? new JSONObject().put("id", participant.user_id)
                            : userJson(user));
                    o.put("role", role);
                    o.put("rank", str(participant.rank));
                    members.put(o);
                }
            }
        }
        JSONObject out = new JSONObject();
        out.put("members", members);
        out.put("total", total);
        return ok(out);
    }

    private static VeloHttp.Response search(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        String query = str(request.param("q")).trim();
        if (query.startsWith("@")) {
            query = query.substring(1);
        }
        if (query.isEmpty()) {
            return fail("q is required");
        }
        TLRPC.TL_contacts_search req = new TLRPC.TL_contacts_search();
        req.q = query;
        req.limit = 50;
        Sync result = sendSync(account, req, 20);
        if (result.error != null
                || !(result.response instanceof TLRPC.TL_contacts_found)) {
            return fail("search failed"
                    + (result.error == null ? "" : ": " + result.error));
        }
        TLRPC.TL_contacts_found found =
                (TLRPC.TL_contacts_found) result.response;
        MessagesController controller = MessagesController.getInstance(account);
        controller.putUsers(found.users, false);
        controller.putChats(found.chats, false);
        HashMap<Long, TLRPC.User> usersById = new HashMap<>();
        for (TLRPC.User user : found.users) {
            usersById.put(user.id, user);
        }
        HashMap<Long, TLRPC.Chat> chatsById = new HashMap<>();
        for (TLRPC.Chat chat : found.chats) {
            chatsById.put(chat.id, chat);
        }
        JSONArray users = new JSONArray();
        JSONArray chats = new JSONArray();
        HashSet<Long> seen = new HashSet<>();
        ArrayList<TLRPC.Peer> ordered = new ArrayList<>();
        ordered.addAll(found.my_results);
        int myCount = ordered.size();
        ordered.addAll(found.results);
        for (int i = 0; i < ordered.size(); i++) {
            long did = DialogObject.getPeerDialogId(ordered.get(i));
            if (did == 0 || !seen.add(did)) {
                continue;
            }
            if (did > 0) {
                TLRPC.User user = usersById.get(did);
                if (user != null) {
                    JSONObject o = userJson(user);
                    o.put("joined", i < myCount);
                    users.put(o);
                }
            } else {
                TLRPC.Chat chat = chatsById.get(-did);
                if (chat != null) {
                    JSONObject o = chatJson(chat);
                    o.put("joined", i < myCount || !ChatObject.isNotInChat(chat));
                    chats.put(o);
                }
            }
        }
        JSONObject out = new JSONObject();
        out.put("chats", chats);
        out.put("users", users);
        return ok(out);
    }

    private static VeloHttp.Response searchMessages(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        String query = str(request.param("q"));
        long chatId = parseLong(request.param("chat"), 0);
        int offsetId = parseInt(request.param("offset_id"), 0);
        int limit = clamp(parseInt(request.param("limit"), 50), 1, 100);
        if (query.isEmpty()) {
            return fail("q is required");
        }
        Sync result;
        if (chatId != 0) {
            TLRPC.InputPeer peer = inputPeer(account, chatId);
            if (peer == null) {
                return fail("not_found",
                        "chat is not visible to this account");
            }
            TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
            req.q = query;
            req.filter = new TLRPC.TL_inputMessagesFilterEmpty();
            req.limit = limit;
            req.offset_id = offsetId;
            req.peer = peer;
            // velo36: never send an empty saved-reaction filter.
            req.saved_reaction = null;
            result = sendSync(account, req, 25);
        } else {
            // velo36: messages.search with empty peer is not global;
            // messages.searchGlobal is the global API.
            TLRPC.TL_messages_searchGlobal req =
                    new TLRPC.TL_messages_searchGlobal();
            req.q = query;
            req.filter = new TLRPC.TL_inputMessagesFilterEmpty();
            req.limit = limit;
            req.offset_id = offsetId;
            req.offset_peer = new TLRPC.TL_inputPeerEmpty();
            result = sendSync(account, req, 25);
        }
        if (result.error != null
                || !(result.response instanceof TLRPC.messages_Messages)) {
            return fail("search failed"
                    + (result.error == null ? "" : ": " + result.error));
        }
        TLRPC.messages_Messages page =
                (TLRPC.messages_Messages) result.response;
        MessagesController controller = MessagesController.getInstance(account);
        controller.putUsers(page.users, false);
        controller.putChats(page.chats, false);
        JSONObject out = new JSONObject();
        out.put("messages", messagesJson(account, page.messages));
        out.put("users", usersJson(page.users));
        out.put("chats", chatsJson(page.chats));
        out.put("total", page.count > 0 ? page.count : page.messages.size());
        int nextOffsetId = 0;
        if (!page.messages.isEmpty()) {
            nextOffsetId = page.messages.get(page.messages.size() - 1).id;
        }
        out.put("next_offset_id", nextOffsetId);
        return ok(out);
    }

    // ------------------------------------------------------------------
    // Mutations
    // ------------------------------------------------------------------

    /** Verified-send result reshaped to {message:{id,chat_id,...}}. */
    private static VeloHttp.Response sendResult(int account, long chatId,
                                                JSONObject result)
            throws Exception {
        if (result == null || !result.optBoolean("ok", false)) {
            return fail(result == null ? "send failed"
                    : result.optString("error", "send failed"));
        }
        JSONObject out = new JSONObject();
        int messageId = result.optInt("message_id", 0);
        if (messageId > 0 && chatId != 0) {
            TLRPC.Message message =
                    VeloAiTools.loadMessageForWeb(account, chatId, messageId);
            if (message != null) {
                out.put("message", messageJson(account, message));
            }
        }
        if (!out.has("message")) {
            JSONObject stub = new JSONObject();
            stub.put("id", messageId);
            stub.put("chat_id", chatId);
            stub.put("date", System.currentTimeMillis() / 1000);
            stub.put("out", true);
            out.put("message", stub);
        }
        out.put("verified", result.optBoolean("verified", messageId > 0));
        return ok(out);
    }

    private static VeloHttp.Response send(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = body.optLong("chat", 0);
        String text = body.optString("text", "");
        if (chatId == 0 || text.isEmpty()) {
            return fail("chat and text are required");
        }
        JSONObject args = new JSONObject();
        args.put("chat", String.valueOf(chatId));
        args.put("text", text);
        int replyTo = body.optInt("reply_to", 0);
        if (replyTo != 0) {
            args.put("reply_to", replyTo);
        }
        // Note: explicit entities from the adapter are accepted in the
        // contract but the tool layer parses markdown/entities itself;
        // plain text from tt carries no markdown, so this is lossless
        // for the core flow. Entities are echoed back on the message.
        return sendResult(account, chatId, tool(account, "send_message", args));
    }

    /** One parsed multipart part. */
    private static class Part {
        String name = "";
        String fileName = "";
        String contentType = "";
        byte[] data = new byte[0];
    }

    private static ArrayList<Part> parseMultipart(byte[] body, String boundary) {
        ArrayList<Part> parts = new ArrayList<>();
        byte[] marker = ("--" + boundary).getBytes(StandardCharsets.UTF_8);
        ArrayList<Integer> starts = new ArrayList<>();
        for (int i = 0; i + marker.length <= body.length; i++) {
            boolean match = true;
            for (int j = 0; j < marker.length; j++) {
                if (body[i + j] != marker[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                starts.add(i);
                i += marker.length - 1;
            }
        }
        for (int s = 0; s + 1 < starts.size(); s++) {
            int start = starts.get(s) + marker.length;
            int end = starts.get(s + 1);
            // Skip CRLF after boundary; a trailing "--" ends the body.
            if (start + 1 < body.length && body[start] == '-'
                    && body[start + 1] == '-') {
                continue;
            }
            if (start + 1 < body.length && body[start] == '\r'
                    && body[start + 1] == '\n') {
                start += 2;
            }
            // Part data ends before the CRLF preceding the next boundary.
            int dataEnd = end;
            if (dataEnd >= 2 && body[dataEnd - 2] == '\r'
                    && body[dataEnd - 1] == '\n') {
                dataEnd -= 2;
            }
            int headerEnd = -1;
            for (int i = start; i + 3 < dataEnd; i++) {
                if (body[i] == '\r' && body[i + 1] == '\n'
                        && body[i + 2] == '\r' && body[i + 3] == '\n') {
                    headerEnd = i;
                    break;
                }
            }
            if (headerEnd < 0) {
                continue;
            }
            String headers = new String(body, start, headerEnd - start,
                    StandardCharsets.UTF_8);
            Part part = new Part();
            for (String line : headers.split("\r\n")) {
                String lower = line.toLowerCase(Locale.US);
                if (lower.startsWith("content-disposition:")) {
                    for (String token : line.split(";")) {
                        String trimmed = token.trim();
                        if (trimmed.startsWith("name=\"")
                                && trimmed.endsWith("\"")) {
                            part.name = trimmed.substring(6,
                                    trimmed.length() - 1);
                        } else if (trimmed.startsWith("filename=\"")
                                && trimmed.endsWith("\"")) {
                            part.fileName = trimmed.substring(10,
                                    trimmed.length() - 1);
                        }
                    }
                } else if (lower.startsWith("content-type:")) {
                    part.contentType = line.substring(
                            line.indexOf(':') + 1).trim();
                }
            }
            int dataStart = headerEnd + 4;
            int length = Math.max(0, dataEnd - dataStart);
            part.data = new byte[length];
            System.arraycopy(body, dataStart, part.data, 0, length);
            parts.add(part);
        }
        return parts;
    }

    private static VeloHttp.Response sendMedia(VeloHttp.Request request)
            throws Exception {
        String contentType = str(request.header("content-type"));
        String boundary = null;
        for (String token : contentType.split(";")) {
            String trimmed = token.trim();
            if (trimmed.startsWith("boundary=")) {
                boundary = trimmed.substring("boundary=".length())
                        .replace("\"", "");
            }
        }
        if (boundary == null || boundary.isEmpty()) {
            return fail("multipart boundary is required");
        }
        Map<String, Part> parts = new LinkedHashMap<>();
        for (Part part : parseMultipart(request.body, boundary)) {
            parts.put(part.name, part);
        }
        Part accountPart = parts.get("account");
        int account = accountPart == null ? -1 : parseInt(
                new String(accountPart.data, StandardCharsets.UTF_8), -1);
        if (!validAccount(account)) {
            return badAccount();
        }
        Part chatPart = parts.get("chat");
        long chatId = chatPart == null ? 0 : parseLong(
                new String(chatPart.data, StandardCharsets.UTF_8), 0);
        Part filePart = parts.get("file");
        if (chatId == 0 || filePart == null || filePart.data.length == 0) {
            return fail("chat and file are required");
        }
        String caption = parts.containsKey("caption")
                ? new String(parts.get("caption").data, StandardCharsets.UTF_8)
                : "";
        int replyTo = parts.containsKey("reply_to") ? parseInt(
                new String(parts.get("reply_to").data, StandardCharsets.UTF_8), 0)
                : 0;
        String fileName = filePart.fileName == null
                || filePart.fileName.isEmpty()
                ? "file.bin"
                : filePart.fileName.replaceAll("[^A-Za-z0-9._-]", "_");
        File dir = new File(ApplicationLoader.applicationContext.getCacheDir(),
                "velo_uploads");
        dir.mkdirs();
        File file = new File(dir,
                System.currentTimeMillis() + "_" + fileName);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(filePart.data);
        }
        try {
            boolean isPhoto = filePart.contentType != null
                    && filePart.contentType.startsWith("image/")
                    && !filePart.contentType.contains("gif")
                    && !filePart.contentType.contains("webp");
            JSONObject args = new JSONObject();
            args.put("chat", String.valueOf(chatId));
            args.put("path", file.getAbsolutePath());
            args.put("caption", caption);
            if (replyTo != 0) {
                args.put("reply_to", replyTo);
            }
            JSONObject result = tool(account,
                    isPhoto ? "send_photo" : "send_file", args);
            return sendResult(account, chatId, result);
        } finally {
            try {
                file.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    private static VeloHttp.Response edit(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        JSONObject args = new JSONObject();
        args.put("chat", String.valueOf(body.optLong("chat", 0)));
        args.put("message_id", body.optInt("message_id", 0));
        args.put("text", body.optString("text", ""));
        return toolResponse(tool(account, "edit_message", args));
    }

    private static VeloHttp.Response delete(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        JSONObject args = new JSONObject();
        args.put("chat", String.valueOf(body.optLong("chat", 0)));
        args.put("message_ids", body.optJSONArray("ids"));
        args.put("revoke", body.optBoolean("revoke", true));
        // The UI delete action is the explicit user order; the tool
        // layer's confirm lock is satisfied here, never guessed.
        args.put("confirm", true);
        return toolResponse(tool(account, "delete_messages", args));
    }

    private static VeloHttp.Response forward(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        JSONObject args = new JSONObject();
        args.put("from_chat", String.valueOf(body.optLong("from_chat", 0)));
        args.put("to_chat", String.valueOf(body.optLong("to_chat", 0)));
        args.put("message_ids", body.optJSONArray("ids"));
        args.put("drop_author", body.optBoolean("hide_sender", false));
        return toolResponse(tool(account, "forward_messages", args));
    }

    private static VeloHttp.Response read(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = body.optLong("chat", 0);
        int maxId = body.optInt("max_id", 0);
        if (chatId == 0) {
            return fail("chat is required");
        }
        if (maxId <= 0) {
            // No explicit max: proven mark_read (top message) path.
            JSONObject args = new JSONObject();
            args.put("chat", String.valueOf(chatId));
            return toolResponse(tool(account, "mark_read", args));
        }
        TLObject req;
        if (isChannel(account, chatId)) {
            TLRPC.Chat chat = MessagesController.getInstance(account)
                    .getChat(-chatId);
            TLRPC.TL_channels_readHistory read =
                    new TLRPC.TL_channels_readHistory();
            read.channel = MessagesController.getInputChannel(chat);
            read.max_id = maxId;
            req = read;
        } else {
            TLRPC.InputPeer peer = inputPeer(account, chatId);
            if (peer == null) {
                return fail("chat is not visible to this account");
            }
            TLRPC.TL_messages_readHistory read =
                    new TLRPC.TL_messages_readHistory();
            read.peer = peer;
            read.max_id = maxId;
            req = read;
        }
        Sync result = sendSync(account, req, 20);
        if (result.error != null) {
            return fail("could not mark read: " + result.error);
        }
        final long did = chatId;
        final int top = maxId;
        VeloAiTools.runOnUiAndWait(() -> MessagesController
                .getInstance(account)
                .markDialogAsRead(did, top, 0, 0, false, 0, 0, true, 0), 10);
        JSONObject out = new JSONObject();
        out.put("read", true);
        out.put("chat_id", chatId);
        out.put("max_id", maxId);
        return ok(out);
    }

    private static VeloHttp.Response typing(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = body.optLong("chat", 0);
        String action = body.optString("action", "typing");
        if (chatId == 0) {
            return fail("chat is required");
        }
        TLRPC.InputPeer peer = inputPeer(account, chatId);
        if (peer == null) {
            return fail("chat is not visible to this account");
        }
        TLRPC.TL_messages_setTyping req = new TLRPC.TL_messages_setTyping();
        req.peer = peer;
        switch (action) {
            case "cancel":
                req.action = new TLRPC.TL_sendMessageCancelAction();
                break;
            case "record_audio":
            case "voice":
                req.action = new TLRPC.TL_sendMessageRecordAudioAction();
                break;
            case "upload_photo":
                req.action = new TLRPC.TL_sendMessageUploadPhotoAction();
                break;
            case "upload_video":
                req.action = new TLRPC.TL_sendMessageUploadVideoAction();
                break;
            case "upload_document":
            case "upload_file":
                req.action = new TLRPC.TL_sendMessageUploadDocumentAction();
                break;
            case "choose_sticker":
                req.action = new TLRPC.TL_sendMessageChooseStickerAction();
                break;
            default:
                req.action = new TLRPC.TL_sendMessageTypingAction();
                break;
        }
        Sync result = sendSync(account, req, 10);
        if (result.error != null) {
            return fail("could not send typing: " + result.error);
        }
        JSONObject out = new JSONObject();
        out.put("typing", true);
        return ok(out);
    }

    private static VeloHttp.Response draft(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = body.optLong("chat", 0);
        String text = body.optString("text", "");
        if (chatId == 0) {
            return fail("chat is required");
        }
        TLRPC.InputPeer peer = inputPeer(account, chatId);
        if (peer == null) {
            return fail("chat is not visible to this account");
        }
        TLRPC.TL_messages_saveDraft req = new TLRPC.TL_messages_saveDraft();
        req.peer = peer;
        req.message = text;
        Sync result = sendSync(account, req, 15);
        if (result.error != null) {
            return fail("could not save draft: " + result.error);
        }
        JSONObject out = new JSONObject();
        out.put("draft_saved", true);
        return ok(out);
    }

    /** GET /api/tg/draft?account=&chat= -> {draft:{text,date}|null} */
    private static VeloHttp.Response draftGet(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = normalizeDialogId(account, parseLong(request.param("chat"), 0));
        if (chatId == 0) {
            return fail("chat is required");
        }
        TLRPC.DraftMessage draft = MediaDataController.getInstance(account)
                .getDraft(chatId, 0);
        JSONObject out = new JSONObject();
        out.put("chat_id", chatId);
        if (draft instanceof TLRPC.TL_draftMessage
                && draft.message != null && !draft.message.isEmpty()) {
            JSONObject o = new JSONObject();
            o.put("text", draft.message);
            o.put("date", draft.date);
            o.put("entities", entitiesJson(draft.entities));
            out.put("draft", o);
        } else {
            out.put("draft", JSONObject.NULL);
        }
        return ok(out);
    }

    private static VeloHttp.Response react(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        JSONObject args = new JSONObject();
        args.put("chat", String.valueOf(body.optLong("chat", 0)));
        args.put("message_id", body.optInt("message_id", 0));
        args.put("emoji", body.optString("reaction", ""));
        return toolResponse(tool(account, "react", args));
    }

    private static VeloHttp.Response pressButton(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = body.optLong("chat", 0);
        int messageId = body.optInt("message_id", 0);
        String data = body.optString("data", "");
        if (chatId == 0 || messageId == 0) {
            return fail("chat and message_id are required");
        }
        // Contract identifies the button by callback data (base64, as
        // serialized in message buttons); the tool presses by index.
        TLRPC.Message message =
                VeloAiTools.loadMessageForWeb(account, chatId, messageId);
        if (message == null || message.reply_markup == null) {
            return fail("message has no buttons");
        }
        int index = -1;
        int counter = 0;
        if (message.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
            for (TL_keyboard.KeyboardInlineButtonRow row
                    : ((TLRPC.TL_replyInlineMarkup) message.reply_markup).rows) {
                for (TL_keyboard.KeyboardInlineButton button : row.buttons) {
                    TL_keyboard.TL_inlineButtonTypeCallback callback =
                            org.telegram.messenger.utils.tlutils.TLKeyboardHelper
                                    .getType(button,
                                            TL_keyboard.TL_inlineButtonTypeCallback.class);
                    if (callback != null && callback.data != null
                            && data.equals(Base64.encodeToString(
                                    callback.data, Base64.NO_WRAP))) {
                        index = counter;
                    }
                    counter++;
                }
            }
        }
        if (index < 0) {
            return fail("button with that data was not found");
        }
        JSONObject args = new JSONObject();
        args.put("chat", String.valueOf(chatId));
        args.put("message_id", messageId);
        args.put("button_index", index);
        return toolResponse(tool(account, "press_button", args));
    }

    /**
     * telegram-tt encodes channel ids as -(10^12+id) in some shapes;
     * this API uses Android dialog ids (-channel_id). Accept both.
     * velo36: a monoforum dialog id has the same -(10^12+channel_id)
     * shape and must be preserved, so normalization is account-aware
     * (see VeloAiTools.normalizeDialogId).
     */
    private static long normalizeDialogId(int account, long chatId) {
        return VeloAiTools.normalizeDialogId(account, chatId);
    }

    /**
     * POST /api/tg/pin {account, chat, message_id, unpin?}
     * One TL_messages_updatePinnedMessage covers private, basic group
     * and channel/supergroup (same call MessagesController.pinMessage
     * makes); silent so pinning from the web UI does not notify.
     */
    private static VeloHttp.Response pin(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = normalizeDialogId(account, body.optLong("chat", 0));
        int messageId = body.optInt("message_id", 0);
        boolean unpin = body.optBoolean("unpin", false);
        if (chatId == 0 || messageId == 0) {
            return fail("chat and message_id are required");
        }
        TLRPC.InputPeer peer = inputPeer(account, chatId);
        if (peer == null) {
            return fail("chat is not visible to this account");
        }
        TLRPC.TL_messages_updatePinnedMessage req =
                new TLRPC.TL_messages_updatePinnedMessage();
        req.peer = peer;
        req.id = messageId;
        req.unpin = unpin;
        req.silent = true;
        req.pm_oneside = false;
        Sync result = sendSync(account, req, 15);
        if (result.error != null) {
            return fail("could not " + (unpin ? "unpin" : "pin")
                    + " message: " + result.error);
        }
        if (result.response instanceof TLRPC.Updates) {
            MessagesController.getInstance(account)
                    .processUpdates((TLRPC.Updates) result.response, false);
        }
        ArrayList<Integer> ids = new ArrayList<>();
        ids.add(messageId);
        MessagesStorage.getInstance(account).updatePinnedMessages(
                chatId, ids, !unpin, -1, 0, false, null);
        JSONObject out = new JSONObject();
        out.put("pinned", !unpin);
        out.put("message_id", messageId);
        return ok(out);
    }

    /**
     * POST /api/tg/vote {account, chat, message_id, options:[...]}
     * Each option is either the base64 option bytes this API
     * serializes in message media.poll.options[].option, or the
     * numeric answer index the laptop adapter emits ("0", "1", ...).
     * An empty options array retracts the vote (Telegram semantics).
     */
    private static VeloHttp.Response vote(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = normalizeDialogId(account, body.optLong("chat", 0));
        int messageId = body.optInt("message_id", 0);
        if (chatId == 0 || messageId == 0) {
            return fail("chat and message_id are required");
        }
        TLRPC.InputPeer peer = inputPeer(account, chatId);
        if (peer == null) {
            return fail("chat is not visible to this account");
        }
        JSONArray wanted = body.optJSONArray("options");
        ArrayList<byte[]> options = new ArrayList<>();
        if (wanted != null && wanted.length() > 0) {
            // Load the poll once so index-form options and base64
            // options both resolve against the real answers.
            ArrayList<TLRPC.PollAnswer> answers = null;
            TLRPC.Message message =
                    VeloAiTools.loadMessageForWeb(account, chatId, messageId);
            if (message != null
                    && message.media instanceof TLRPC.TL_messageMediaPoll
                    && ((TLRPC.TL_messageMediaPoll) message.media).poll != null) {
                answers = ((TLRPC.TL_messageMediaPoll) message.media)
                        .poll.answers;
            }
            for (int i = 0; i < wanted.length(); i++) {
                String raw = wanted.optString(i, "");
                byte[] resolved = null;
                if (answers != null) {
                    for (int a = 0; a < answers.size(); a++) {
                        TLRPC.PollAnswer answer = answers.get(a);
                        if (answer == null || answer.option == null) {
                            continue;
                        }
                        if (raw.equals(String.valueOf(a))
                                || raw.equals(Base64.encodeToString(
                                        answer.option, Base64.NO_WRAP))) {
                            resolved = answer.option;
                            break;
                        }
                    }
                }
                if (resolved == null && !raw.isEmpty()) {
                    try {
                        resolved = Base64.decode(raw, Base64.NO_WRAP);
                    } catch (Exception ignored) {
                        resolved = null;
                    }
                }
                if (resolved == null || resolved.length == 0) {
                    return fail("unknown poll option: " + raw);
                }
                options.add(resolved);
            }
        }
        TLRPC.TL_messages_sendVote req = new TLRPC.TL_messages_sendVote();
        req.peer = peer;
        req.msg_id = messageId;
        req.options = options;
        Sync result = sendSync(account, req, 15);
        if (result.error != null) {
            return fail("could not vote: " + result.error);
        }
        if (result.response instanceof TLRPC.Updates) {
            MessagesController.getInstance(account)
                    .processUpdates((TLRPC.Updates) result.response, false);
        }
        JSONObject out = new JSONObject();
        out.put("voted", true);
        out.put("message_id", messageId);
        out.put("options_count", options.size());
        return ok(out);
    }


    /**
     * POST /api/tg/report {account, chat, message_id?, reason?,
     * option_path?, explanation?, confirm:true}
     *
     * ONE report for ONE explicit target (a message, or the whole
     * peer when message_id is omitted). There is deliberately no
     * bulk/mass mode and no account loop. This drives the modern
     * messages.report option-bytes flow exactly as the app's own
     * ReportBottomSheet does: start with option=new byte[0], pick
     * the server-provided option matching the requested reason (or
     * the option_path entries, level by level), and submit the
     * free-text explanation at the AddComment stage when Telegram
     * offers one. Only reportResultReported counts as success.
     * Intermediate stages submit nothing, so when Telegram needs a
     * sub-option choice or a required explanation the error says so
     * (reported=false, with the exact option texts) and the same
     * call can be retried safely. Telegram errors are verbatim.
     */
    private static VeloHttp.Response report(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return reportFail("invalid_arguments",
                    "account is missing or not logged in");
        }
        // velo38 audit: bulk-shaped fields are refused outright, at
        // this layer too. One call = one report, by construction.
        for (String bulk : new String[]{"message_ids", "chat_ids",
                "links", "accounts"}) {
            if (body.has(bulk) && !body.isNull(bulk)) {
                return reportFail("invalid_arguments",
                        "report refused: \"" + bulk + "\" is a bulk "
                                + "field; report takes ONE explicit "
                                + "target (chat + optional message_id) "
                                + "per call. There is no bulk/mass "
                                + "reporting.");
            }
        }
        if (!body.optBoolean("confirm", false)) {
            return reportFail("safety_refused",
                    "report refused: confirm=true is required. One "
                            + "explicit target per call only; there "
                            + "is no bulk reporting.");
        }
        long chatId = normalizeDialogId(account, body.optLong("chat", 0));
        Object messageIdArg = body.opt("message_id");
        if (messageIdArg != null
                && !(messageIdArg instanceof Number)) {
            return reportFail("invalid_arguments",
                    "report: message_id must be a positive integer, "
                            + "got \"" + messageIdArg + "\"");
        }
        int messageId = body.optInt("message_id", 0);
        if (messageId < 0) {
            return reportFail("invalid_arguments",
                    "report: message_id must not be negative (got "
                            + messageId + "); omit it to report the "
                            + "whole chat");
        }
        if (chatId == 0) {
            return reportFail("invalid_arguments",
                    "report: chat is required (one explicit target)");
        }
        // velo38 audit: self / Saved Messages / Velo-AI are refused
        // here as well as in the MCP layer (defense in depth: this
        // endpoint must be safe on its own).
        if (chatId == UserConfig.getInstance(account)
                .getClientUserId()) {
            return reportFail("invalid_arguments",
                    "report refused: the target is your own account "
                            + "/ Saved Messages");
        }
        if (chatId == 4242424242L) {
            return reportFail("safety_refused",
                    "report refused: the Velo-AI chat itself is not "
                            + "a valid report target");
        }
        String reason = normalizeReportReason(body.optString("reason", ""));
        JSONArray pathArg = body.optJSONArray("option_path");
        ArrayList<String> optionPath = new ArrayList<>();
        if (pathArg != null) {
            for (int i = 0; i < pathArg.length(); i++) {
                Object rawEntry = pathArg.opt(i);
                String entry = rawEntry instanceof String
                        ? ((String) rawEntry).trim() : "";
                if (entry.isEmpty()) {
                    return reportFail("invalid_arguments",
                            "report: option_path[" + i + "] is "
                                    + "empty; every entry must be an "
                                    + "exact Telegram option text");
                }
                optionPath.add(entry);
            }
        }
        if (reason.isEmpty() && optionPath.isEmpty()) {
            return reportFail("invalid_arguments",
                    "reason is required (spam|fake|violence|"
                            + "child_abuse|pornography|copyright|"
                            + "illegal_drugs|personal_details|"
                            + "geo_irrelevant|other), or option_path "
                            + "with the exact server option texts");
        }
        if (!reason.isEmpty() && reportReasonKeywords(reason) == null) {
            return reportFail("invalid_arguments",
                    "unknown report reason \""
                            + body.optString("reason", "")
                            + "\" (spam|fake|violence|child_abuse|"
                            + "pornography|copyright|illegal_drugs|"
                            + "personal_details|geo_irrelevant|other)");
        }
        String explanation = body.optString("explanation", "").trim();
        if (explanation.length() > 1024) {
            return reportFail("invalid_arguments",
                    "report: explanation is " + explanation.length()
                            + " chars; the cap is 1024. Shorten it "
                            + "and retry (nothing was submitted)");
        }
        TLRPC.InputPeer peer = inputPeer(account, chatId);
        if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
            return reportFail("not_found",
                    "report: chat " + chatId + " is not visible to "
                            + "this account (could not be resolved)");
        }
        byte[] option = new byte[0];
        String comment = "";
        JSONArray chosen = new JSONArray();
        boolean explanationSent = false;
        for (int step = 0; step < 6; step++) {
            TLRPC.TL_messages_report req = new TLRPC.TL_messages_report();
            req.peer = peer;
            if (messageId > 0) {
                req.id.add(messageId);
            }
            req.option = option;
            req.message = comment;
            // velo38 audit: 10 s per step (max 6 steps = 60 s) so
            // the whole flow fits the 120 s MCP report timeout.
            Sync result = sendSync(account, req, 10);
            if (result.error != null) {
                String errText = result.error;
                if (errText.startsWith("timeout")
                        || errText.startsWith("interrupted")) {
                    // The request may have reached Telegram and the
                    // report may already be filed: say so honestly
                    // instead of claiming reported=false.
                    JSONObject err = reportError("timeout",
                            "report timed out waiting for Telegram ("
                                    + errText + "); the report may "
                                    + "already have been filed. Do "
                                    + "not blindly retry: a second "
                                    + "call could file a duplicate "
                                    + "report.", chosen);
                    err.put("reported", "unknown");
                    return VeloHttp.Response.json(
                            VeloHttp.Status.BAD_REQUEST, err);
                }
                JSONObject err = reportError("telegram_error",
                        result.error, chosen);
                if ("MESSAGE_ID_REQUIRED".equals(result.error)
                        && messageId == 0) {
                    err.put("hint", "Telegram requires a message for "
                            + "this peer: retry with message_id or a "
                            + "post link");
                }
                err.put("reported", false);
                return VeloHttp.Response.json(
                        VeloHttp.Status.BAD_REQUEST, err);
            }
            if (result.response
                    instanceof TLRPC.TL_reportResultReported) {
                JSONObject out = new JSONObject();
                out.put("reported", true);
                out.put("account", account);
                out.put("chat_id", chatId);
                out.put("message_id", messageId);
                if (!reason.isEmpty()) {
                    out.put("reason", reason);
                }
                out.put("option_path_chosen", chosen);
                out.put("explanation_sent", explanationSent);
                if (!explanation.isEmpty() && !explanationSent) {
                    out.put("note", "Telegram accepted the report "
                            + "without offering a comment stage, so "
                            + "the explanation could not be attached");
                }
                out.put("server_result", "reportResultReported");
                return ok(out);
            }
            if (result.response
                    instanceof TLRPC.TL_reportResultAddComment) {
                TLRPC.TL_reportResultAddComment add =
                        (TLRPC.TL_reportResultAddComment) result.response;
                if (!add.optional && explanation.trim().isEmpty()) {
                    JSONObject err = reportError(
                            "explanation_required",
                            "Telegram requires a written explanation "
                                    + "for this report; nothing was "
                                    + "submitted yet. Retry the same "
                                    + "call with explanation=\"...\"",
                            chosen);
                    err.put("reported", false);
                    return VeloHttp.Response.json(
                            VeloHttp.Status.BAD_REQUEST, err);
                }
                option = add.option == null ? new byte[0] : add.option;
                comment = explanation;
                explanationSent = !explanation.isEmpty();
                continue;
            }
            if (result.response
                    instanceof TLRPC.TL_reportResultChooseOption) {
                TLRPC.TL_reportResultChooseOption choose =
                        (TLRPC.TL_reportResultChooseOption)
                                result.response;
                String wanted = chosen.length() < optionPath.size()
                        ? optionPath.get(chosen.length()) : null;
                TLRPC.TL_messageReportOption picked = null;
                if (wanted != null) {
                    picked = matchReportOptionText(choose.options,
                            wanted);
                } else if (!reason.isEmpty()
                        && chosen.length() == 0) {
                    // velo38 audit: the reason is auto-matched ONLY
                    // at the first ChooseOption level. Deeper levels
                    // are sub-choices the reason does not name, so
                    // they require an explicit option_path instead
                    // of a keyword guess.
                    picked = matchReportReasonOption(choose.options,
                            reason);
                }
                if (picked == null) {
                    JSONObject err = reportError(
                            "report_option_choice_required",
                            (wanted != null
                                    ? "option_path entry \"" + wanted
                                            + "\" did not match any "
                                            + "option Telegram offered"
                                    : chosen.length() > 0
                                            ? "Telegram asks for a "
                                                    + "sub-option; the "
                                                    + "reason is only "
                                                    + "auto-matched at "
                                                    + "the first level, "
                                                    + "so this level "
                                                    + "needs an "
                                                    + "explicit choice"
                                            : "could not match reason "
                                                    + "\"" + reason
                                                    + "\" to an option "
                                                    + "Telegram offered")
                                    + "; nothing was submitted yet. "
                                    + "Retry with option_path = "
                                    + "option_path_chosen plus one "
                                    + "exact text from options",
                            chosen);
                    err.put("reported", false);
                    err.put("title",
                            choose.title == null ? "" : choose.title);
                    JSONArray options = new JSONArray();
                    if (choose.options != null) {
                        for (TLRPC.TL_messageReportOption opt
                                : choose.options) {
                            if (opt != null && opt.text != null) {
                                options.put(opt.text);
                            }
                        }
                    }
                    err.put("options", options);
                    return VeloHttp.Response.json(
                            VeloHttp.Status.BAD_REQUEST, err);
                }
                chosen.put(picked.text == null ? "" : picked.text);
                option = picked.option == null
                        ? new byte[0] : picked.option;
                comment = "";
                continue;
            }
            JSONObject err = reportError("telegram_error",
                    "unexpected report response: "
                            + (result.response == null ? "null"
                                    : result.response.getClass()
                                            .getSimpleName()),
                    chosen);
            return VeloHttp.Response.json(
                    VeloHttp.Status.BAD_REQUEST, err);
        }
        JSONObject err = reportError("telegram_error",
                "report flow did not finish within 6 steps; "
                        + "nothing was confirmed reported", chosen);
        return VeloHttp.Response.json(VeloHttp.Status.BAD_REQUEST, err);
    }

    /**
     * velo38 audit: every report failure goes through here (or
     * {@link #reportFail}) so the shape is always
     * {ok:false, error, code, reported:false, option_path_chosen}
     * when nothing was submitted. The timeout path overrides
     * reported to "unknown" (the report may have been filed).
     */
    private static JSONObject reportError(String code, String message,
                                          JSONArray chosen)
            throws Exception {
        JSONObject err = new JSONObject();
        err.put("ok", false);
        err.put("error", message == null ? "failed" : message);
        err.put("code", code);
        err.put("reported", false);
        err.put("option_path_chosen",
                chosen == null ? new JSONArray() : chosen);
        return err;
    }

    /** reportError as an HTTP response, for pre-flow failures. */
    private static VeloHttp.Response reportFail(String code,
                                                String message)
            throws Exception {
        return VeloHttp.Response.json(VeloHttp.Status.BAD_REQUEST,
                reportError(code, message, new JSONArray()));
    }

    /** Canonical reason name, or "" when none was given. */
    private static String normalizeReportReason(String raw) {
        if (raw == null) {
            return "";
        }
        String key = raw.trim().toLowerCase(Locale.US)
                .replaceAll("[^a-z]", "");
        switch (key) {
            case "":
                return "";
            case "spam":
                return "spam";
            case "fake":
            case "fakeaccount":
            case "scam":
                return "fake";
            case "violence":
            case "violent":
                return "violence";
            case "childabuse":
            case "child":
                return "child_abuse";
            case "pornography":
            case "porn":
            case "adult":
            case "adultcontent":
                return "pornography";
            case "copyright":
                return "copyright";
            case "illegaldrugs":
            case "drugs":
                return "illegal_drugs";
            case "personaldetails":
            case "personal":
                return "personal_details";
            case "geoirrelevant":
            case "geo":
                return "geo_irrelevant";
            case "other":
                return "other";
            default:
                return key;
        }
    }

    /**
     * Option-text keywords per reason (English first, then Persian
     * and Russian, since Telegram localizes the option texts).
     * Null for an unknown reason.
     */
    private static String[] reportReasonKeywords(String reason) {
        switch (reason) {
            case "spam":
                return new String[]{"spam", "اسپم", "هرزنامه", "спам"};
            case "fake":
                return new String[]{"fake", "جعلی", "تقلبی", "фейк",
                        "scam", "کلاهبرداری"};
            case "violence":
                return new String[]{"violence", "violent", "خشونت",
                        "насили"};
            case "child_abuse":
                return new String[]{"child abuse", "child",
                        "سوءاستفاده از کودک", "کودک", "детск"};
            case "pornography":
                return new String[]{"pornography", "porn",
                        "adult content", "مستهجن", "پورن",
                        "محتوای بزرگسال", "порнограф"};
            case "copyright":
                return new String[]{"copyright", "کپی‌رایت",
                        "کپی رایت", "حق نشر", "авторск"};
            case "illegal_drugs":
                return new String[]{"illegal drugs", "drugs",
                        "مواد مخدر", "مخدر", "наркотик"};
            case "personal_details":
                return new String[]{"personal details", "personal",
                        "اطلاعات شخصی", "حریم خصوصی",
                        "личные данные"};
            case "geo_irrelevant":
                return new String[]{"geo", "location",
                        "موقعیت جغرافیایی", "гео"};
            case "other":
                return new String[]{"other", "سایر", "دیگر",
                        "другое", "прочее"};
            default:
                return null;
        }
    }

    /** Exact (case-insensitive) match, else unique substring match. */
    private static TLRPC.TL_messageReportOption matchReportOptionText(
            ArrayList<TLRPC.TL_messageReportOption> options,
            String wanted) {
        if (options == null || wanted == null) {
            return null;
        }
        String needle = wanted.trim().toLowerCase(Locale.US);
        TLRPC.TL_messageReportOption substring = null;
        int substringCount = 0;
        for (TLRPC.TL_messageReportOption opt : options) {
            if (opt == null || opt.text == null) {
                continue;
            }
            String text = opt.text.trim().toLowerCase(Locale.US);
            if (text.equals(needle)) {
                return opt;
            }
            if (text.contains(needle) || needle.contains(text)) {
                substring = opt;
                substringCount++;
            }
        }
        return substringCount == 1 ? substring : null;
    }

    /**
     * Best keyword match for a reason; null when nothing matches or
     * two options tie (the caller then asks for an explicit
     * option_path instead of guessing).
     */
    private static TLRPC.TL_messageReportOption matchReportReasonOption(
            ArrayList<TLRPC.TL_messageReportOption> options,
            String reason) {
        String[] keywords = reportReasonKeywords(reason);
        if (options == null || keywords == null) {
            return null;
        }
        TLRPC.TL_messageReportOption best = null;
        int bestScore = 0;
        boolean tie = false;
        for (TLRPC.TL_messageReportOption opt : options) {
            if (opt == null || opt.text == null) {
                continue;
            }
            String text = opt.text.trim().toLowerCase(Locale.US);
            int score = 0;
            for (int i = 0; i < keywords.length; i++) {
                String keyword = keywords[i].toLowerCase(Locale.US);
                int base = text.equals(keyword) ? 100
                        : text.startsWith(keyword) ? 60
                        : text.contains(keyword) ? 30 : 0;
                if (base > 0) {
                    score = Math.max(score, base + keyword.length()
                            + (keywords.length - i));
                }
            }
            if (score > bestScore) {
                best = opt;
                bestScore = score;
                tie = false;
            } else if (score > 0 && score == bestScore) {
                tie = true;
            }
        }
        return tie ? null : best;
    }

    private static VeloHttp.Response join(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        String chat = body.has("username")
                ? body.optString("username", "")
                : String.valueOf(body.optLong("chat", 0));
        if (chat.isEmpty() || "0".equals(chat)) {
            return fail("chat or username is required");
        }
        JSONObject args = new JSONObject();
        args.put("chat", chat);
        return toolResponse(tool(account, "join_chat", args));
    }

    private static VeloHttp.Response leave(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        JSONObject args = new JSONObject();
        args.put("chat", String.valueOf(body.optLong("chat", 0)));
        args.put("confirm", true);
        return toolResponse(tool(account, "leave_chat", args));
    }

    private static VeloHttp.Response block(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        boolean blocked = body.optBoolean("blocked", true);
        JSONObject args = new JSONObject();
        args.put("chat", String.valueOf(body.optLong("chat", 0)));
        args.put("confirm", true);
        return toolResponse(tool(account,
                blocked ? "block_user" : "unblock_user", args));
    }

    private static VeloHttp.Response dialogFlags(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = body.optLong("chat", 0);
        if (chatId == 0) {
            return fail("chat is required");
        }
        JSONObject out = new JSONObject();
        out.put("chat_id", chatId);
        if (body.has("pinned")) {
            JSONObject args = new JSONObject();
            args.put("chat", String.valueOf(chatId));
            args.put("pinned", body.optBoolean("pinned"));
            JSONObject result = tool(account, "set_dialog_pin", args);
            if (!result.optBoolean("ok", false)) {
                return fail(result.optString("error", "pin failed"));
            }
            out.put("pinned", body.optBoolean("pinned"));
        }
        if (body.has("archived")) {
            JSONObject args = new JSONObject();
            args.put("chat", String.valueOf(chatId));
            args.put("archived", body.optBoolean("archived"));
            JSONObject result = tool(account, "set_dialog_archive", args);
            if (!result.optBoolean("ok", false)) {
                return fail(result.optString("error", "archive failed"));
            }
            out.put("archived", body.optBoolean("archived"));
        }
        if (body.has("muted")) {
            JSONObject args = new JSONObject();
            args.put("chat", String.valueOf(chatId));
            args.put("muted", body.optBoolean("muted"));
            JSONObject result = tool(account, "set_dialog_mute", args);
            if (!result.optBoolean("ok", false)) {
                return fail(result.optString("error", "mute failed"));
            }
            out.put("muted", body.optBoolean("muted"));
        }
        if (body.has("unread_mark")) {
            boolean unread = body.optBoolean("unread_mark");
            if (unread) {
                TLRPC.InputPeer peer = inputPeer(account, chatId);
                final long did = chatId;
                VeloAiTools.runOnUiAndWait(() -> MessagesController
                        .getInstance(account)
                        .markDialogAsUnread(did, peer, 0), 10);
            } else {
                JSONObject args = new JSONObject();
                args.put("chat", String.valueOf(chatId));
                JSONObject result = tool(account, "mark_read", args);
                if (!result.optBoolean("ok", false)) {
                    return fail(result.optString("error", "mark read failed"));
                }
            }
            out.put("unread_mark", unread);
        }
        return ok(out);
    }

    private static MessagesController.DialogFilter findFilter(
            int account, int folderId) {
        for (MessagesController.DialogFilter filter
                : MessagesController.getInstance(account).getDialogFilters()) {
            if (filter.id == folderId) {
                return filter;
            }
        }
        return null;
    }

    private static VeloHttp.Response folderEdit(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        MessagesController controller = MessagesController.getInstance(account);
        int folderId = body.optInt("id", 0);
        String title = body.optString("title", "").trim();
        JSONArray chatIds = body.optJSONArray("chat_ids");
        MessagesController.DialogFilter filter =
                folderId > 0 ? findFilter(account, folderId) : null;
        boolean created = false;
        if (filter == null) {
            if (title.isEmpty()) {
                return fail("title is required for a new folder");
            }
            int newId = 1;
            for (MessagesController.DialogFilter existing
                    : controller.getDialogFilters()) {
                newId = Math.max(newId, existing.id + 1);
            }
            filter = new MessagesController.DialogFilter();
            filter.id = newId;
            filter.name = title;
            filter.flags = 0;
            filter.color = -1;
            created = true;
        } else if (!title.isEmpty()) {
            filter.name = title;
        }
        if (chatIds != null) {
            ArrayList<Long> wanted = new ArrayList<>();
            for (int i = 0; i < chatIds.length(); i++) {
                long did = chatIds.optLong(i, 0);
                if (did != 0) {
                    wanted.add(did);
                    // Peers must be resolvable for the server push.
                    VeloAiTools.ensurePeer(account, did);
                }
            }
            filter.alwaysShow = wanted;
        }
        final MessagesController.DialogFilter target = filter;
        final boolean isNew = created;
        boolean localDone = VeloAiTools.runOnUiAndWait(() -> {
            if (isNew) {
                controller.addFilter(target, false);
            } else {
                controller.onFilterUpdate(target);
            }
            MessagesStorage.getInstance(account)
                    .saveDialogFilter(target, false, true);
        }, 15);
        if (!localDone) {
            return fail("folder was not saved locally");
        }
        String error = VeloAiTools.pushDialogFilter(account, filter);
        if (error != null) {
            return fail("folder saved locally but server rejected it: "
                    + error);
        }
        JSONObject out = new JSONObject();
        out.put("id", filter.id);
        out.put("title", str(filter.name));
        out.put("created", created);
        return ok(out);
    }

    private static VeloHttp.Response folderDelete(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        int folderId = body.optInt("id", 0);
        MessagesController.DialogFilter filter = findFilter(account, folderId);
        if (filter == null) {
            return fail("folder " + folderId + " not found");
        }
        TLRPC.TL_messages_updateDialogFilter req =
                new TLRPC.TL_messages_updateDialogFilter();
        req.id = folderId;
        // No filter object + flags 0 = delete (same as the folder UI).
        Sync result = sendSync(account, req, 20);
        if (result.error != null) {
            return fail("could not delete folder: " + result.error);
        }
        final MessagesController.DialogFilter target = filter;
        VeloAiTools.runOnUiAndWait(() -> {
            MessagesController.getInstance(account).removeFilter(target);
            MessagesStorage.getInstance(account).deleteDialogFilter(target);
        }, 10);
        JSONObject out = new JSONObject();
        out.put("deleted", true);
        out.put("id", folderId);
        return ok(out);
    }

    private static VeloHttp.Response foldersOrder(VeloHttp.Request request)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        JSONArray ids = body.optJSONArray("ids");
        if (ids == null || ids.length() == 0) {
            return fail("ids are required");
        }
        TLRPC.TL_messages_updateDialogFiltersOrder req =
                new TLRPC.TL_messages_updateDialogFiltersOrder();
        for (int i = 0; i < ids.length(); i++) {
            req.order.add(ids.optInt(i, 0));
        }
        Sync result = sendSync(account, req, 20);
        if (result.error != null) {
            return fail("could not reorder folders: " + result.error);
        }
        // Reflect the order locally so the phone UI matches.
        VeloAiTools.runOnUiAndWait(() -> {
            ArrayList<MessagesController.DialogFilter> filters =
                    MessagesController.getInstance(account).getDialogFilters();
            for (int i = 0; i < ids.length(); i++) {
                MessagesController.DialogFilter filter =
                        findFilter(account, ids.optInt(i, 0));
                if (filter != null) {
                    filter.order = i;
                }
            }
            java.util.Collections.sort(filters,
                    (a, b) -> Integer.compare(a.order, b.order));
            MessagesStorage.getInstance(account).saveDialogFiltersOrder();
        }, 10);
        JSONObject out = new JSONObject();
        out.put("ordered", true);
        return ok(out);
    }

    // ------------------------------------------------------------------
    // Stickers / GIFs (registered media_id, no preview waiting)
    // ------------------------------------------------------------------

    private static JSONArray registerDocuments(int account,
            ArrayList<TLRPC.Document> documents, int limit) throws Exception {
        JSONArray out = new JSONArray();
        if (documents == null) {
            return out;
        }
        for (TLRPC.Document document : documents) {
            if (out.length() >= limit || document == null || document.id == 0) {
                continue;
            }
            String kind = VeloAiMedia.kindOfDocument(document);
            VeloAiMedia.Item item = VeloAiMedia.register(kind,
                    VeloAiMedia.describeDocument(document), null, document,
                    null, "");
            JSONObject o = documentMediaJson(document);
            // velo36: stable doc<document_id> media_id + pack metadata
            // (title/short_name/index) for deterministic pack order.
            o.put("media_id", item.id);
            JSONObject pack = VeloAiTools.stickerPackJson(
                    account, document, item);
            if (pack != null) {
                o.put("pack", pack);
            }
            out.put(o);
        }
        return out;
    }

    private static VeloHttp.Response stickers(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        String query = str(request.param("q")).trim();
        int limit = clamp(parseInt(request.param("limit"), 50), 1, 100);
        ArrayList<TLRPC.Document> documents = new ArrayList<>();
        if (query.isEmpty()) {
            MediaDataController controller =
                    MediaDataController.getInstance(account);
            ArrayList<TLRPC.Document> recent = controller.getRecentStickers(
                    MediaDataController.TYPE_IMAGE);
            if (recent == null || recent.isEmpty()) {
                // velo36: direct server fetch (cold false-empty fix).
                recent = VeloAiTools.fetchRecentStickersDirect(account);
            }
            if (recent != null) {
                documents.addAll(recent);
            }
        } else {
            TLRPC.TL_messages_searchStickers req =
                    new TLRPC.TL_messages_searchStickers();
            req.q = query;
            req.emoticon = "";
            req.limit = limit;
            req.offset = 0;
            req.hash = 0;
            Sync result = sendSync(account, req, 20);
            if (result.error != null) {
                return fail("sticker search failed: " + result.error);
            }
            if (result.response instanceof TLRPC.TL_messages_foundStickers) {
                documents.addAll(((TLRPC.TL_messages_foundStickers)
                        result.response).stickers);
            }
        }
        JSONObject out = new JSONObject();
        out.put("stickers", registerDocuments(account, documents, limit));
        return ok(out);
    }

    private static VeloHttp.Response gifs(VeloHttp.Request request)
            throws Exception {
        int account = accountOf(request);
        if (!validAccount(account)) {
            return badAccount();
        }
        String query = str(request.param("q")).trim();
        int limit = clamp(parseInt(request.param("limit"), 50), 1, 100);
        ArrayList<TLRPC.Document> documents = new ArrayList<>();
        if (query.isEmpty()) {
            MediaDataController controller =
                    MediaDataController.getInstance(account);
            ArrayList<TLRPC.Document> saved = controller.getRecentGifs();
            if (saved == null || saved.isEmpty()) {
                saved = VeloAiTools.fetchSavedGifsDirect(account);
            }
            if (saved != null) {
                documents.addAll(saved);
            }
        } else {
            String botUsername =
                    MessagesController.getInstance(account).gifSearchBot;
            if (botUsername == null || botUsername.isEmpty()) {
                botUsername = "gif";
            }
            // Resolve the GIF bot through the proven search tool path:
            // a username resolve via contacts, then inline results.
            TLRPC.TL_contacts_resolveUsername resolve =
                    new TLRPC.TL_contacts_resolveUsername();
            resolve.username = botUsername;
            Sync resolved = sendSync(account, resolve, 20);
            TLRPC.User bot = null;
            if (resolved.response instanceof TLRPC.TL_contacts_resolvedPeer) {
                TLRPC.TL_contacts_resolvedPeer peer =
                        (TLRPC.TL_contacts_resolvedPeer) resolved.response;
                MessagesController.getInstance(account)
                        .putUsers(peer.users, false);
                for (TLRPC.User user : peer.users) {
                    if (user.bot) {
                        bot = user;
                        break;
                    }
                }
            }
            if (bot == null) {
                return fail("GIF search bot @" + botUsername + " not found");
            }
            TLRPC.TL_messages_getInlineBotResults req =
                    new TLRPC.TL_messages_getInlineBotResults();
            req.query = query;
            req.bot = MessagesController.getInstance(account).getInputUser(bot);
            req.offset = "";
            req.peer = new TLRPC.TL_inputPeerEmpty();
            Sync result = sendSync(account, req, 25);
            if (result.error != null
                    || !(result.response instanceof TLRPC.messages_BotResults)) {
                return fail("GIF search failed"
                        + (result.error == null ? "" : ": " + result.error));
            }
            for (TLRPC.BotInlineResult inline
                    : ((TLRPC.messages_BotResults) result.response).results) {
                if (inline.document != null) {
                    documents.add(inline.document);
                }
            }
        }
        JSONObject out = new JSONObject();
        out.put("gifs", registerDocuments(account, documents, limit));
        return ok(out);
    }

    private static VeloHttp.Response sendStickerGif(VeloHttp.Request request,
                                                    boolean sticker)
            throws Exception {
        JSONObject body = request.jsonBody();
        int account = accountOf(body);
        if (!validAccount(account)) {
            return badAccount();
        }
        long chatId = body.optLong("chat", 0);
        String mediaId = body.optString("media_id", "");
        if (chatId == 0 || mediaId.isEmpty()) {
            return fail("chat and media_id are required");
        }
        JSONObject args = new JSONObject();
        args.put("chat", String.valueOf(chatId));
        args.put("media_id", mediaId);
        int replyTo = body.optInt("reply_to", 0);
        if (replyTo != 0) {
            args.put("reply_to", replyTo);
        }
        JSONObject result = tool(account,
                sticker ? "send_sticker" : "send_gif", args);
        return sendResult(account, chatId, result);
    }

    // ------------------------------------------------------------------
    // Live changes (upgraded: sequenced events, long-poll lane)
    // ------------------------------------------------------------------

    private static VeloHttp.Response changes(VeloHttp.Request request)
            throws Exception {
        int account = parseInt(request.param("account"), -1);
        long since = parseLong(request.param("since"), -1);
        long wait = parseLong(request.param("wait"), 25000);
        if (wait < 0) {
            wait = 0;
        }
        if (wait > 25000) {
            wait = 25000;
        }
        long dialogId = parseLong(request.param("dialog"), 0);
        JSONObject out = new JSONObject();
        if (account >= 0 && !validAccount(account)) {
            return badAccount();
        }
        if (account >= 0) {
            VeloWebEvents.ensureObserving(account);
        } else {
            // Sidebar badges: observe every logged-in account lazily.
            // This registers observers only; it does not load dialogs
            // or switch accounts.
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (validAccount(a)) {
                    VeloWebEvents.ensureObserving(a);
                }
            }
        }
        if (since < 0) {
            out.put("events", new JSONArray());
            out.put("seq", VeloWebEvents.currentSeq());
            out.put("changed", false);
        } else {
            JSONArray events = VeloWebEvents.awaitEvents(account, since, wait);
            out.put("events", events);
            out.put("seq", VeloWebEvents.currentSeq());
            out.put("changed", events.length() > 0);
        }
        // Legacy fields for the old web UI.
        out.put("version", account >= 0 ? VeloWebEvents.version(account) : 0);
        JSONArray typing = new JSONArray();
        if (account >= 0 && dialogId != 0) {
            for (String name : VeloWebEvents.typingNames(account, dialogId)) {
                typing.put(name);
            }
        }
        out.put("typing", typing);
        return ok(out);
    }
}
