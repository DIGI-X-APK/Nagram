package tw.nekomimi.nekogram.settings;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Looper;
import android.webkit.MimeTypeMap;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.utils.PhotoUtilities;
import org.telegram.messenger.utils.tlutils.TLKeyboardHelper;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The Telegram tools Velo-AI can call. Every tool runs against the user's own
 * account through the real controllers (MessagesController, SendMessagesHelper,
 * ConnectionsManager) and returns a short JSON string. A tool never throws:
 * any failure becomes {"ok":false,"error":"..."}.
 *
 * Destructive tools (delete_messages, delete_chat_history, leave_chat) exist
 * because the user explicitly ordered them. The system prompt is what keeps
 * them safe: they may only run on the user's explicit order in that same
 * message, never on the agent's own initiative. The agent still has no
 * logout tool and never touches the Velo-AI chat itself with them.
 *
 * velo23: reactions, bot inline buttons, join, complete profile info,
 * stickers/GIFs from Telegram with vision previews, media registry +
 * forward via Saved Messages (with/without sender), replies, enriched
 * read_messages (media/buttons/links/reactions/reply-to).
 */
public class VeloAiTools {

    // ------------------------------------------------------------------
    // Tool definitions (OpenAI function-calling format)
    // ------------------------------------------------------------------

    private static final String CHAT_ARG =
            "username without @, or numeric chat id, or \"saved\" for Saved Messages, "
                    + "or \"velo-ai\" for this Velo-AI chat. Omit (or use \"this chat\") "
                    + "for the chat the user is currently in";

    public static JSONArray toolsArray() {
        try {
            JSONArray tools = new JSONArray();
            tools.put(function("get_current_account", "Which account is active now.",
                    obj(), arr()));
            tools.put(function("list_accounts", "All logged-in accounts: index, phone, name, which one is current.",
                    obj(), arr()));
            tools.put(function("switch_account", "Switch to another logged-in account.",
                    obj(prop("account", "integer", "account index number from list_accounts"),
                        prop("phone", "string", "phone number with country code, no + and no spaces")),
                    arr()));
            tools.put(function("list_dialogs", "Recent chats of the current account.",
                    obj(prop("limit", "integer", "how many chats, default 30, max 100")),
                    arr()));
            tools.put(function("read_messages", "Read the last messages of a chat (newest first), including media kind, reply-to, inline buttons, links and reactions.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("limit", "integer", "how many messages, default 20, max 50")),
                    arr()));
            tools.put(function("send_message", "Send a text message to a chat, user or bot.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("text", "string", "the exact message text (required)"),
                        prop("reply_to", "integer", "optional message id to reply to")),
                    arr("text")));
            tools.put(function("start_bot", "Start (activate) a bot.",
                    obj(prop("username", "string", "bot username without @ (required)"),
                        prop("start_param", "string", "optional deep-link parameter")),
                    arr("username")));
            tools.put(function("search_messages", "Search messages by text, in all chats or in one chat.",
                    obj(prop("query", "string", "text to find (required)"),
                        prop("chat", "string", "optional username or numeric chat id; omit for global search, or use \"this chat\" for the chat the user is currently in")),
                    arr("query")));
            tools.put(function("search_chats", "Find chats by name or username.",
                    obj(prop("query", "string", "name or username to find (required)")),
                    arr("query")));
            tools.put(function("get_me", "The current account's own profile: name, username, phone, id.",
                    obj(), arr()));
            tools.put(function("get_current_chat", "The chat the user is currently in (or was last in). Use it to resolve \"this chat\" / \"here\".",
                    obj(), arr()));
            tools.put(function("get_chat_info", "Complete info about a user, bot, group or channel: names, usernames, bio, phone if visible, premium/verified/scam/fake, bot or not, mutual contact, last seen, common groups, description, member count, linked discussion group.",
                    obj(prop("chat", "string", CHAT_ARG)),
                    arr()));
            tools.put(function("set_profile_name", "Change the current account's first and last name.",
                    obj(prop("first_name", "string", "new first name (required)"),
                        prop("last_name", "string", "new last name"),
                        prop("account", "integer", "account index, default is the current account")),
                    arr("first_name")));
            tools.put(function("set_profile_bio", "Change the current account's bio.",
                    obj(prop("bio", "string", "new bio text (required)"),
                        prop("account", "integer", "account index, default is the current account")),
                    arr("bio")));
            tools.put(function("set_profile_username", "Change the current account's username.",
                    obj(prop("username", "string", "new username without @ (required)"),
                        prop("account", "integer", "account index, default is the current account")),
                    arr("username")));
            tools.put(function("set_profile_photo", "Change the current account's profile photo.",
                    obj(prop("path", "string", "local file path to the photo, or the word \"imported\" to use the first photo imported in the Profile Generator (required)"),
                        prop("account", "integer", "account index, default is the current account")),
                    arr("path")));
            tools.put(function("manage_folders", "Manage chat folders.",
                    obj(prop("action", "string", "\"list\", \"create\", \"add\" or \"remove\" (required)"),
                        prop("folder_id", "integer", "folder number, needed for add/remove"),
                        prop("folder_name", "string", "folder name, needed for create"),
                        prop("chat", "string", "username or numeric chat id, needed for add/remove")),
                    arr("action")));
            tools.put(function("mark_read", "Mark a chat as read.",
                    obj(prop("chat", "string", CHAT_ARG)),
                    arr()));
            tools.put(function("forward_messages", "Forward real messages from one chat to another (channels/groups too), or into this Velo-AI chat (to_chat \"velo-ai\" copies the content here).",
                    obj(prop("from_chat", "string", "source chat: " + CHAT_ARG),
                        prop("to_chat", "string", "destination chat: " + CHAT_ARG),
                        propArray("message_ids", "message ids to forward in the source chat (required)"),
                        prop("drop_author", "boolean", "true to hide the original sender, false to keep it (default false)")),
                    arr("message_ids")));
            tools.put(function("forward_media", "Forward a registered media item (photo/GIF/sticker/file the user sent here, or from sticker/GIF lists) to a chat, via Saved Messages.",
                    obj(prop("media_id", "string", "media_id like \"m3\" (required); omit to use the latest media"),
                        prop("to_chat", "string", "destination chat: " + CHAT_ARG),
                        prop("drop_author", "boolean", "true to hide the sender name, false to keep it (default false)"),
                        prop("caption", "string", "optional caption")),
                    arr()));
            tools.put(function("send_photo", "Send a photo from a local file path.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("path", "string", "local file path of the image (required)"),
                        prop("caption", "string", "optional caption text")),
                    arr("path")));
            tools.put(function("send_file", "Send a file from a local file path (sent as a document).",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("path", "string", "local file path (required)"),
                        prop("caption", "string", "optional caption text")),
                    arr("path")));
            tools.put(function("list_recent_stickers", "List recent stickers; previews are shown to you as images in order.",
                    obj(prop("limit", "integer", "how many, default 12, max 24")),
                    arr()));
            tools.put(function("list_saved_gifs", "List saved GIFs; previews are shown to you as images in order.",
                    obj(prop("limit", "integer", "how many, default 12, max 24")),
                    arr()));
            tools.put(function("search_gifs", "Search GIFs by query; previews are shown to you as images in order.",
                    obj(prop("query", "string", "search text (required)"),
                        prop("limit", "integer", "how many, default 12, max 24")),
                    arr("query")));
            tools.put(function("send_sticker", "Send a sticker by media_id (from list_recent_stickers or media the user sent).",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("media_id", "string", "media_id like \"m3\" (required)")),
                    arr("media_id")));
            tools.put(function("send_gif", "Send a GIF by media_id (from list_saved_gifs/search_gifs or media the user sent).",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("media_id", "string", "media_id like \"m3\" (required)"),
                        prop("caption", "string", "optional caption text")),
                    arr("media_id")));
            tools.put(function("react_to_message", "Add or remove an emoji reaction on a message (channel posts too). Empty emoji removes your reaction.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("message_id", "integer", "message id (required)"),
                        prop("emoji", "string", "reaction emoji like \"❤️\" (required; empty string removes)")),
                    arr("message_id", "emoji")));
            tools.put(function("press_button", "Press an inline button of a bot message. Returns the bot's answer/alert; URL buttons return their link.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("message_id", "integer", "message id with the buttons (required)"),
                        prop("button", "string", "button text to press"),
                        prop("button_index", "integer", "button index (0-based, in reading order) if text is not given")),
                    arr("message_id")));
            tools.put(function("join_chat", "Join a public channel/group by username, or join by invite link.",
                    obj(prop("chat", "string", "username without @, or invite link like https://t.me/+AbCdEf (required)")),
                    arr("chat")));
            tools.put(function("view_screenshot", "Capture the current screen and look at it yourself (the image is shown to you). Optionally also send it to a chat.",
                    obj(prop("send_to", "string", "optional chat to also send the screenshot to: " + CHAT_ARG)),
                    arr()));
            tools.put(function("take_screenshot", "Send a screenshot of the user's screen as a photo.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("caption", "string", "optional caption text")),
                    arr()));
            tools.put(function("edit_message", "Edit the text of a message the user sent (or a message they can edit).",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("message_id", "integer", "id of the message to edit (required)"),
                        prop("text", "string", "the new message text (required)")),
                    arr("message_id", "text")));
            tools.put(function("delete_messages", "Delete messages in a chat. Only on the user's explicit order.",
                    obj(prop("chat", "string", CHAT_ARG),
                        propArray("message_ids", "message ids to delete (required)"),
                        prop("revoke", "boolean", "true to delete for everyone where allowed, false to delete only for the user (default true)")),
                    arr("message_ids")));
            tools.put(function("delete_chat_history", "Delete all history of a chat (the chat itself stays). Only on the user's explicit order.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("revoke", "boolean", "true to delete for everyone where allowed (default false)")),
                    arr()));
            tools.put(function("leave_chat", "Leave a group, supergroup or channel. Only on the user's explicit order.",
                    obj(prop("chat", "string", CHAT_ARG)),
                    arr()));
            return tools;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static JSONObject function(String name, String description, JSONObject parameters, JSONArray required) throws Exception {
        JSONObject fn = new JSONObject();
        fn.put("name", name);
        fn.put("description", description);
        parameters.put("type", "object");
        parameters.put("required", required);
        fn.put("parameters", parameters);
        JSONObject tool = new JSONObject();
        tool.put("type", "function");
        tool.put("function", fn);
        return tool;
    }

    private static JSONObject obj(JSONObject... props) throws Exception {
        JSONObject o = new JSONObject();
        JSONObject properties = new JSONObject();
        for (JSONObject p : props) {
            properties.put(p.getString("name"), p);
        }
        o.put("properties", properties);
        return o;
    }

    private static JSONObject prop(String name, String type, String description) throws Exception {
        JSONObject p = new JSONObject();
        p.put("name", name);
        p.put("type", type);
        p.put("description", description);
        return p;
    }

    private static JSONObject propArray(String name, String description) throws Exception {
        JSONObject p = new JSONObject();
        p.put("name", name);
        p.put("type", "array");
        JSONObject items = new JSONObject();
        items.put("type", "integer");
        p.put("items", items);
        p.put("description", description);
        return p;
    }

    private static JSONArray arr(String... items) {
        JSONArray a = new JSONArray();
        for (String s : items) {
            a.put(s);
        }
        return a;
    }

    // ------------------------------------------------------------------
    // Entry point
    // ------------------------------------------------------------------

    /** Executes one tool call. Never throws. */
    public static String execute(String name, JSONObject args, int currentAccount) {
        try {
            if (args == null) {
                args = new JSONObject();
            }
            switch (name) {
                case "get_current_account":
                    return getCurrentAccount();
                case "list_accounts":
                    return listAccounts();
                case "switch_account":
                    return switchAccount(args);
                case "list_dialogs":
                    return listDialogs(args, currentAccount);
                case "read_messages":
                    return readMessages(args, currentAccount);
                case "send_message":
                    return sendMessage(args, currentAccount);
                case "start_bot":
                    return startBot(args, currentAccount);
                case "search_messages":
                    return searchMessages(args, currentAccount);
                case "search_chats":
                    return searchChats(args, currentAccount);
                case "get_me":
                    return getMe(accountFromArgs(args, currentAccount));
                case "get_current_chat":
                    return getCurrentChat(currentAccount);
                case "get_chat_info":
                    return getChatInfo(args, currentAccount);
                case "set_profile_name":
                    return setProfileName(args, currentAccount);
                case "set_profile_bio":
                    return setProfileBio(args, currentAccount);
                case "set_profile_username":
                    return setProfileUsername(args, currentAccount);
                case "set_profile_photo":
                    return setProfilePhoto(args, currentAccount);
                case "manage_folders":
                    return manageFolders(args, currentAccount);
                case "mark_read":
                    return markRead(args, currentAccount);
                case "forward_messages":
                    return forwardMessages(args, currentAccount);
                case "forward_media":
                    return forwardMedia(args, currentAccount);
                case "send_photo":
                    return sendPhoto(args, currentAccount);
                case "send_file":
                    return sendFile(args, currentAccount);
                case "list_recent_stickers":
                    return listRecentStickers(args, currentAccount);
                case "list_saved_gifs":
                    return listSavedGifs(args, currentAccount);
                case "search_gifs":
                    return searchGifs(args, currentAccount);
                case "send_sticker":
                    return sendStickerOrGif(args, currentAccount, true);
                case "send_gif":
                    return sendStickerOrGif(args, currentAccount, false);
                case "react_to_message":
                    return reactToMessage(args, currentAccount);
                case "press_button":
                    return pressButton(args, currentAccount);
                case "join_chat":
                    return joinChat(args, currentAccount);
                case "view_screenshot":
                    return viewScreenshot(args, currentAccount);
                case "take_screenshot":
                    return takeScreenshot(args, currentAccount);
                case "edit_message":
                    return editMessage(args, currentAccount);
                case "delete_messages":
                    return deleteMessages(args, currentAccount);
                case "delete_chat_history":
                    return deleteChatHistory(args, currentAccount);
                case "leave_chat":
                    return leaveChat(args, currentAccount);
                default:
                    return error("unknown tool: " + name);
            }
        } catch (Exception e) {
            return error(e.getMessage() == null ? "failed" : e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static String ok(JSONObject data) throws Exception {
        data.put("ok", true);
        return data.toString();
    }

    private static String ok(String key, Object value) throws Exception {
        JSONObject data = new JSONObject();
        data.put(key, value);
        return ok(data);
    }

    private static String error(String message) {
        try {
            JSONObject data = new JSONObject();
            data.put("ok", false);
            data.put("error", message == null ? "failed" : message);
            return data.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"failed\"}";
        }
    }

    private static int accountFromArgs(JSONObject args, int def) throws Exception {
        if (args.has("account")) {
            int a = args.optInt("account", def);
            if (a < 0 || a >= UserConfig.MAX_ACCOUNT_COUNT
                    || !UserConfig.getInstance(a).isClientActivated()) {
                throw new Exception("account " + a + " is not logged in");
            }
            return a;
        }
        if (args.has("phone")) {
            String phone = args.optString("phone", "").replace("+", "").replace(" ", "").trim();
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                UserConfig config = UserConfig.getInstance(a);
                if (config.isClientActivated() && phone.equals(config.getClientPhone())) {
                    return a;
                }
            }
            throw new Exception("no logged-in account with phone " + phone);
        }
        return def;
    }

    private static String userName(TLRPC.User user) {
        if (user == null) {
            return "";
        }
        String name = (user.first_name == null ? "" : user.first_name) + " "
                + (user.last_name == null ? "" : user.last_name);
        return name.trim();
    }

    private static String chatTitle(int account, long dialogId) {
        if (VeloAiDialog.isVeloAiDialog(dialogId)) {
            return "Velo-AI";
        }
        TLObject obj = MessagesController.getInstance(account).getUserOrChat(dialogId);
        if (obj instanceof TLRPC.User) {
            return userName((TLRPC.User) obj);
        } else if (obj instanceof TLRPC.Chat) {
            String title = ((TLRPC.Chat) obj).title;
            return title == null ? String.valueOf(dialogId) : title;
        }
        return String.valueOf(dialogId);
    }

    private static String dialogType(int account, TLRPC.Dialog dialog) {
        if (dialog.peer instanceof TLRPC.TL_peerUser) {
            TLRPC.User user = MessagesController.getInstance(account).getUser(dialog.id);
            return user != null && user.bot ? "bot" : "user";
        } else if (dialog.peer instanceof TLRPC.TL_peerChat) {
            return "group";
        } else if (dialog.peer instanceof TLRPC.TL_peerChannel) {
            TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialog.id);
            return chat != null && chat.megagroup ? "supergroup" : "channel";
        }
        return "unknown";
    }

    /** A resolved chat: numeric dialog id plus a usable InputPeer. */
    private static class Resolved {
        long dialogId;
        TLRPC.InputPeer inputPeer;
        String title = "";
        String type = "unknown";
        TLRPC.User user;
        TLRPC.Chat chat;

        boolean isVeloAi() {
            return VeloAiDialog.isVeloAiDialog(dialogId);
        }

        boolean isChannel() {
            return chat != null && ChatObject.isChannel(chat);
        }
    }

    private static Resolved resolveChat(int account, String chat) throws Exception {
        if (chat == null || chat.trim().isEmpty()) {
            throw new Exception("chat is empty");
        }
        chat = chat.trim();
        String lower = chat.toLowerCase(Locale.US);
        if (lower.equals("velo-ai") || lower.equals("velo_ai") || lower.equals("veloai")
                || lower.equals("this ai chat") || lower.equals("ai chat")) {
            Resolved r = new Resolved();
            r.dialogId = VeloAiDialog.VELO_AI_USER_ID;
            r.title = "Velo-AI";
            r.type = "bot";
            r.user = VeloAiDialog.ensureVeloAiUser(account);
            return r;
        }
        if (lower.equals("saved") || lower.equals("saved messages")
                || lower.equals("saved_messages") || lower.equals("me")) {
            Resolved r = new Resolved();
            r.dialogId = UserConfig.getInstance(account).getClientUserId();
            r.inputPeer = MessagesController.getInstance(account).getInputPeer(r.dialogId);
            r.title = "Saved Messages";
            r.type = "saved";
            r.user = UserConfig.getInstance(account).getCurrentUser();
            return r;
        }
        if (chat.startsWith("@")) {
            chat = chat.substring(1);
        }
        MessagesController controller = MessagesController.getInstance(account);
        Resolved r = new Resolved();
        if (chat.matches("-?\\d+")) {
            r.dialogId = Long.parseLong(chat);
            if (VeloAiDialog.isVeloAiDialog(r.dialogId)) {
                r.title = "Velo-AI";
                r.type = "bot";
                r.user = VeloAiDialog.ensureVeloAiUser(account);
                return r;
            }
            if (controller.getUserOrChat(r.dialogId) == null) {
                throw new Exception("chat " + chat + " is not in this account's cache; use its username instead");
            }
            r.inputPeer = controller.getInputPeer(r.dialogId);
            fillResolvedTitle(account, r);
            return r;
        }
        // Username: cache first, then the server.
        TLObject cached = controller.getUserOrChat(chat);
        if (cached instanceof TLRPC.User) {
            r.user = (TLRPC.User) cached;
            r.dialogId = r.user.id;
            r.type = r.user.bot ? "bot" : "user";
            r.title = userName(r.user);
            r.inputPeer = controller.getInputPeer(r.dialogId);
            if (r.inputPeer == null) {
                throw new Exception("could not open chat @" + chat);
            }
            return r;
        } else if (cached instanceof TLRPC.Chat) {
            r.chat = (TLRPC.Chat) cached;
            r.dialogId = -r.chat.id;
            r.type = ChatObject.isChannel(r.chat) ? (r.chat.megagroup ? "supergroup" : "channel") : "group";
            r.title = r.chat.title;
            r.inputPeer = controller.getInputPeer(r.dialogId);
            if (r.inputPeer == null) {
                throw new Exception("could not open chat @" + chat);
            }
            return r;
        }
        TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
        req.username = chat;
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null || !(result.response instanceof TLRPC.TL_contacts_resolvedPeer)) {
            throw new Exception("username @" + chat + " not found"
                    + (result.error != null ? ": " + result.error.text : ""));
        }
        TLRPC.TL_contacts_resolvedPeer resolved = (TLRPC.TL_contacts_resolvedPeer) result.response;
        controller.putUsers(resolved.users, false);
        controller.putChats(resolved.chats, false);
        r.dialogId = DialogObject.getPeerDialogId(resolved.peer);
        if (resolved.peer instanceof TLRPC.TL_peerUser) {
            TLRPC.TL_inputPeerUser peer = new TLRPC.TL_inputPeerUser();
            peer.user_id = ((TLRPC.TL_peerUser) resolved.peer).user_id;
            peer.access_hash = resolved.users.isEmpty() ? 0 : resolved.users.get(0).access_hash;
            r.inputPeer = peer;
            if (!resolved.users.isEmpty()) {
                r.user = resolved.users.get(0);
                r.type = r.user.bot ? "bot" : "user";
                r.title = userName(r.user);
            }
        } else if (resolved.peer instanceof TLRPC.TL_peerChannel) {
            TLRPC.TL_inputPeerChannel peer = new TLRPC.TL_inputPeerChannel();
            peer.channel_id = ((TLRPC.TL_peerChannel) resolved.peer).channel_id;
            peer.access_hash = resolved.chats.isEmpty() ? 0 : resolved.chats.get(0).access_hash;
            r.inputPeer = peer;
            if (!resolved.chats.isEmpty()) {
                r.chat = resolved.chats.get(0);
                r.type = r.chat.megagroup ? "supergroup" : "channel";
                r.title = r.chat.title;
            }
        } else if (resolved.peer instanceof TLRPC.TL_peerChat) {
            TLRPC.TL_inputPeerChat peer = new TLRPC.TL_inputPeerChat();
            peer.chat_id = ((TLRPC.TL_peerChat) resolved.peer).chat_id;
            r.inputPeer = peer;
            if (!resolved.chats.isEmpty()) {
                r.chat = resolved.chats.get(0);
                r.type = "group";
                r.title = r.chat.title;
            }
        } else {
            throw new Exception("username @" + chat + " is not a user or chat");
        }
        return r;
    }

    private static void fillResolvedTitle(int account, Resolved r) {
        TLObject obj = MessagesController.getInstance(account).getUserOrChat(r.dialogId);
        if (obj instanceof TLRPC.User) {
            r.user = (TLRPC.User) obj;
            r.type = r.user.bot ? "bot" : "user";
            r.title = userName(r.user);
        } else if (obj instanceof TLRPC.Chat) {
            r.chat = (TLRPC.Chat) obj;
            r.type = ChatObject.isChannel(r.chat) ? (r.chat.megagroup ? "supergroup" : "channel") : "group";
            r.title = r.chat.title;
        }
    }

    /**
     * Resolves a chat argument, defaulting to the chat the user is in (or was
     * last in — persisted, so it survives opening Velo-AI from the chat list).
     * "this chat" / "here" / "current" / empty all mean that chat.
     */
    private static Resolved resolveChatOrCurrent(int account, String chat) throws Exception {
        String c = chat == null ? "" : chat.trim();
        if (c.isEmpty() || c.equalsIgnoreCase("this chat") || c.equalsIgnoreCase("here")
                || c.equalsIgnoreCase("current") || c.equalsIgnoreCase("current chat")
                || c.equalsIgnoreCase("this") || c.equalsIgnoreCase("same chat")) {
            long did = VeloAiController.getInstance().getCurrentChatDialogId();
            if (did == 0) {
                throw new Exception("no chat is currently open and none was named; ask the user which chat");
            }
            Resolved r = new Resolved();
            r.dialogId = did;
            if (MessagesController.getInstance(account).getUserOrChat(did) == null) {
                throw new Exception("the current chat is not available in this account");
            }
            r.inputPeer = MessagesController.getInstance(account).getInputPeer(did);
            fillResolvedTitle(account, r);
            return r;
        }
        return resolveChat(account, c);
    }

    /** Result of parsing markdown text with the app's own entity parser. */
    private static class ParsedText {
        String text;
        ArrayList<TLRPC.MessageEntity> entities;
    }

    private static ParsedText parseEntities(int account, String text) {
        ParsedText parsed = new ParsedText();
        parsed.text = text == null ? "" : text;
        try {
            CharSequence[] holder = new CharSequence[]{parsed.text};
            parsed.entities = MediaDataController.getInstance(account).getEntities(holder, true);
            if (holder[0] != null) {
                parsed.text = holder[0].toString();
            }
        } catch (Throwable ignored) {
        }
        return parsed;
    }

    private static String mimeForFile(File file) {
        try {
            String name = file.getName();
            int dot = name.lastIndexOf('.');
            if (dot >= 0) {
                String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                        name.substring(dot + 1).toLowerCase(Locale.US));
                if (mime != null) {
                    return mime;
                }
            }
        } catch (Throwable ignored) {
        }
        return "application/octet-stream";
    }

    private static class SyncResult {
        TLObject response;
        TLRPC.TL_error error;
    }

    /** Sends a raw MTProto request and waits for the answer (agent thread only). */
    private static SyncResult sendSync(int account, TLObject req, int timeoutSeconds) {
        final SyncResult result = new SyncResult();
        final CountDownLatch latch = new CountDownLatch(1);
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            result.response = response;
            result.error = error;
            latch.countDown();
        });
        boolean answered = false;
        try {
            answered = latch.await(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        if (!answered && result.response == null && result.error == null) {
            result.error = new TLRPC.TL_error();
            result.error.text = "timeout";
        }
        return result;
    }

    /** processUpdates mutates shared state; run it on the stage queue. */
    private static void processUpdatesAsync(int account, TLRPC.Updates updates) {
        if (updates == null) {
            return;
        }
        org.telegram.messenger.Utilities.stageQueue.postRunnable(() ->
                MessagesController.getInstance(account).processUpdates(updates, false));
    }

    /** Runs code on the UI thread and waits (agent thread only; never call from the UI thread). */
    private static boolean runOnUiAndWait(Runnable r, int timeoutSeconds) {
        if (Looper.getMainLooper() == Looper.myLooper()) {
            r.run();
            return true;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        AndroidUtilities.runOnUIThread(() -> {
            try {
                r.run();
            } catch (Throwable t) {
                thrown.set(t);
            } finally {
                latch.countDown();
            }
        });
        try {
            boolean done = latch.await(timeoutSeconds, TimeUnit.SECONDS);
            return done && thrown.get() == null;
        } catch (InterruptedException ignored) {
            return false;
        }
    }

    /** Fetches specific messages of a chat by id (for reply snippets, buttons, forward-into-velo). */
    private static ArrayList<TLRPC.Message> fetchMessages(int account, Resolved r,
                                                          ArrayList<Integer> ids) {
        ArrayList<TLRPC.Message> out = new ArrayList<>();
        if (ids == null || ids.isEmpty() || r.isVeloAi()) {
            return out;
        }
        TLObject req;
        if (r.isChannel()) {
            TLRPC.TL_channels_getMessages get = new TLRPC.TL_channels_getMessages();
            get.channel = MessagesController.getInputChannel(r.chat);
            get.id.addAll(ids);
            req = get;
        } else {
            TLRPC.TL_messages_getMessages get = new TLRPC.TL_messages_getMessages();
            get.id.addAll(ids);
            req = get;
        }
        SyncResult result = sendSync(account, req, 25);
        if (result.response instanceof TLRPC.messages_Messages) {
            TLRPC.messages_Messages messages = (TLRPC.messages_Messages) result.response;
            MessagesController.getInstance(account).putUsers(messages.users, false);
            MessagesController.getInstance(account).putChats(messages.chats, false);
            out.addAll(messages.messages);
        }
        return out;
    }

    private static String messageText(TLRPC.Message m) {
        if (m == null) {
            return "";
        }
        return m.message == null ? "" : m.message;
    }

    /** Media kind + short description of a message, or null for plain text. */
    private static JSONObject mediaJson(TLRPC.Message m) throws Exception {
        if (m == null || m.media == null
                || m.media instanceof TLRPC.TL_messageMediaEmpty) {
            return null;
        }
        JSONObject o = new JSONObject();
        TLRPC.MessageMedia media = m.media;
        if (media.photo != null && media instanceof TLRPC.TL_messageMediaPhoto) {
            o.put("kind", "photo");
        } else if (media.document != null) {
            TLRPC.Document doc = media.document;
            o.put("kind", VeloAiMedia.kindOfDocument(doc));
            String desc = VeloAiMedia.describeDocument(doc);
            if (!desc.isEmpty()) {
                o.put("description", desc);
            }
            int duration = VeloAiMedia.durationOf(doc);
            if (duration > 0) {
                o.put("duration_seconds", duration);
            }
            if (doc.size > 0) {
                o.put("size_bytes", doc.size);
            }
            if (doc.mime_type != null) {
                o.put("mime", doc.mime_type);
            }
        } else if (media instanceof TLRPC.TL_messageMediaPoll) {
            o.put("kind", "poll");
            try {
                TLRPC.TL_messageMediaPoll poll = (TLRPC.TL_messageMediaPoll) media;
                if (poll.poll != null && poll.poll.question != null) {
                    o.put("question", poll.poll.question.text);
                }
            } catch (Throwable ignored) {
            }
        } else if (media.geo != null) {
            o.put("kind", "location");
            o.put("lat", media.geo.lat);
            o.put("lon", media.geo._long);
        } else if (media instanceof TLRPC.TL_messageMediaContact) {
            o.put("kind", "contact");
            o.put("phone", media.phone_number == null ? "" : media.phone_number);
            o.put("name", ((media.first_name == null ? "" : media.first_name) + " "
                    + (media.last_name == null ? "" : media.last_name)).trim());
        } else if (media.webpage != null) {
            o.put("kind", "webpage");
            if (media.webpage.url != null) {
                o.put("url", media.webpage.url);
            }
            if (media.webpage.title != null) {
                o.put("title", media.webpage.title);
            }
        } else if (media.game != null) {
            o.put("kind", "game");
            if (media.game.title != null) {
                o.put("title", media.game.title);
            }
        } else {
            o.put("kind", "media");
        }
        return o;
    }

    /** Inline/reply keyboard buttons of a message as JSON, or null. */
    private static JSONArray buttonsJson(TLRPC.Message m) throws Exception {
        if (m == null || m.reply_markup == null) {
            return null;
        }
        JSONArray list = new JSONArray();
        int index = 0;
        if (m.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
            for (TL_keyboard.KeyboardInlineButtonRow row
                    : ((TLRPC.TL_replyInlineMarkup) m.reply_markup).rows) {
                for (TL_keyboard.KeyboardInlineButton button : row.buttons) {
                    JSONObject o = new JSONObject();
                    o.put("index", index++);
                    o.put("text", button.text == null ? "" : button.text);
                    TL_keyboard.TL_inlineButtonTypeCallback callback = TLKeyboardHelper.getType(
                            button, TL_keyboard.TL_inlineButtonTypeCallback.class);
                    TL_keyboard.TL_inlineButtonTypeUrl url = TLKeyboardHelper.getType(
                            button, TL_keyboard.TL_inlineButtonTypeUrl.class);
                    TL_keyboard.TL_inlineButtonTypeWebView webView = TLKeyboardHelper.getType(
                            button, TL_keyboard.TL_inlineButtonTypeWebView.class);
                    TL_keyboard.TL_inlineButtonTypeSwitchInline switchInline = TLKeyboardHelper.getType(
                            button, TL_keyboard.TL_inlineButtonTypeSwitchInline.class);
                    if (callback != null) {
                        o.put("type", "callback");
                    } else if (url != null) {
                        o.put("type", "url");
                        o.put("url", url.url == null ? "" : url.url);
                    } else if (webView != null) {
                        o.put("type", "webview");
                        o.put("url", webView.url == null ? "" : webView.url);
                    } else if (switchInline != null) {
                        o.put("type", "switch_inline");
                        o.put("query", switchInline.query == null ? "" : switchInline.query);
                    } else {
                        o.put("type", "other");
                    }
                    list.put(o);
                }
            }
        } else if (m.reply_markup instanceof TLRPC.TL_replyKeyboardMarkup) {
            for (TL_keyboard.KeyboardButtonRow row
                    : ((TLRPC.TL_replyKeyboardMarkup) m.reply_markup).rows) {
                for (TL_keyboard.KeyboardButton button : row.buttons) {
                    JSONObject o = new JSONObject();
                    o.put("index", index++);
                    o.put("text", button.text == null ? "" : button.text);
                    o.put("type", "reply_keyboard");
                    list.put(o);
                }
            }
        }
        return list.length() == 0 ? null : list;
    }

    /** Hyperlinks inside a message text. */
    private static JSONArray linksJson(TLRPC.Message m) throws Exception {
        if (m == null || m.entities == null || m.entities.isEmpty()) {
            return null;
        }
        String text = messageText(m);
        JSONArray list = new JSONArray();
        for (TLRPC.MessageEntity entity : m.entities) {
            String url = null;
            if (entity instanceof TLRPC.TL_messageEntityTextUrl) {
                url = ((TLRPC.TL_messageEntityTextUrl) entity).url;
            } else if (entity instanceof TLRPC.TL_messageEntityUrl) {
                int start = Math.max(0, Math.min(text.length(), entity.offset));
                int end = Math.max(start, Math.min(text.length(), entity.offset + entity.length));
                url = text.substring(start, end);
            }
            if (url == null || url.isEmpty()) {
                continue;
            }
            JSONObject o = new JSONObject();
            int start = Math.max(0, Math.min(text.length(), entity.offset));
            int end = Math.max(start, Math.min(text.length(), entity.offset + entity.length));
            o.put("text", text.substring(start, end));
            o.put("url", url);
            list.put(o);
        }
        return list.length() == 0 ? null : list;
    }

    private static JSONObject messageJson(TLRPC.Message m, HashMap<Long, TLRPC.User> users,
                                          HashMap<Long, TLRPC.Chat> chats) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", m.id);
        o.put("date", m.date);
        o.put("outgoing", m.out);
        o.put("text", messageText(m));
        long fromId = 0;
        if (m.from_id instanceof TLRPC.TL_peerUser) {
            fromId = ((TLRPC.TL_peerUser) m.from_id).user_id;
        } else if (m.from_id instanceof TLRPC.TL_peerChannel) {
            fromId = -((TLRPC.TL_peerChannel) m.from_id).channel_id;
        } else if (m.from_id instanceof TLRPC.TL_peerChat) {
            fromId = -((TLRPC.TL_peerChat) m.from_id).chat_id;
        }
        o.put("from_id", fromId);
        if (m.from_id instanceof TLRPC.TL_peerUser && users != null) {
            TLRPC.User u = users.get(fromId);
            o.put("from", u == null ? "" : userName(u));
            if (u != null && u.username != null && !u.username.isEmpty()) {
                o.put("from_username", u.username);
            }
        } else if (fromId < 0 && chats != null) {
            TLRPC.Chat c = chats.get(-fromId);
            o.put("from", c == null ? "" : c.title);
        }
        if (m.post_author != null && !m.post_author.isEmpty()) {
            o.put("post_author", m.post_author);
        }
        JSONObject media = mediaJson(m);
        if (media != null) {
            o.put("media", media);
        }
        if (m.reply_to != null && m.reply_to.reply_to_msg_id != 0) {
            o.put("reply_to_id", m.reply_to.reply_to_msg_id);
            if (m.reply_to.quote_text != null && !m.reply_to.quote_text.isEmpty()) {
                o.put("reply_quote", m.reply_to.quote_text);
            }
        }
        JSONArray buttons = buttonsJson(m);
        if (buttons != null) {
            o.put("buttons", buttons);
        }
        JSONArray links = linksJson(m);
        if (links != null) {
            o.put("links", links);
        }
        if (m.reactions != null && m.reactions.results != null
                && !m.reactions.results.isEmpty()) {
            JSONArray reactions = new JSONArray();
            for (TLRPC.ReactionCount rc : m.reactions.results) {
                JSONObject ro = new JSONObject();
                if (rc.reaction instanceof TLRPC.TL_reactionEmoji) {
                    ro.put("emoji", ((TLRPC.TL_reactionEmoji) rc.reaction).emoticon);
                } else if (rc.reaction instanceof TLRPC.TL_reactionCustomEmoji) {
                    ro.put("custom_emoji_id",
                            ((TLRPC.TL_reactionCustomEmoji) rc.reaction).document_id);
                } else {
                    continue;
                }
                ro.put("count", rc.count);
                if (rc.chosen) {
                    ro.put("chosen_by_me", true);
                }
                reactions.put(ro);
            }
            if (reactions.length() > 0) {
                o.put("reactions", reactions);
            }
        }
        if (m.fwd_from != null) {
            JSONObject fwd = new JSONObject();
            if (m.fwd_from.from_name != null && !m.fwd_from.from_name.isEmpty()) {
                fwd.put("from_name", m.fwd_from.from_name);
            }
            if (m.fwd_from.from_id instanceof TLRPC.TL_peerUser) {
                fwd.put("from_id", ((TLRPC.TL_peerUser) m.fwd_from.from_id).user_id);
            } else if (m.fwd_from.from_id instanceof TLRPC.TL_peerChannel) {
                fwd.put("from_id", -((TLRPC.TL_peerChannel) m.fwd_from.from_id).channel_id);
                if (m.fwd_from.channel_post != 0) {
                    fwd.put("channel_post", m.fwd_from.channel_post);
                }
            }
            if (fwd.length() > 0) {
                o.put("forwarded_from", fwd);
            }
        }
        if (m.views > 0) {
            o.put("views", m.views);
        }
        if (m.forwards > 0) {
            o.put("forwards", m.forwards);
        }
        if (m.edit_date > 0) {
            o.put("edited", true);
        }
        if (m.grouped_id != 0) {
            o.put("grouped_id", m.grouped_id);
        }
        if (m.via_bot_name != null && !m.via_bot_name.isEmpty()) {
            o.put("via_bot", m.via_bot_name);
        }
        return o;
    }

    // ------------------------------------------------------------------
    // Tools: accounts / dialogs / reading / sending
    // ------------------------------------------------------------------

    private static String getCurrentAccount() throws Exception {
        int a = UserConfig.selectedAccount;
        UserConfig config = UserConfig.getInstance(a);
        JSONObject data = new JSONObject();
        data.put("account", a);
        data.put("phone", config.getClientPhone());
        TLRPC.User self = config.getCurrentUser();
        data.put("name", self == null ? "" : userName(self));
        data.put("username", self == null || self.username == null ? "" : self.username);
        return ok(data);
    }

    private static String listAccounts() throws Exception {
        JSONArray list = new JSONArray();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (!config.isClientActivated()) {
                continue;
            }
            JSONObject o = new JSONObject();
            o.put("account", a);
            o.put("phone", config.getClientPhone());
            TLRPC.User self = config.getCurrentUser();
            o.put("name", self == null ? "" : userName(self));
            o.put("username", self == null || self.username == null ? "" : self.username);
            o.put("current", a == UserConfig.selectedAccount);
            list.put(o);
        }
        return ok("accounts", list);
    }

    private static String switchAccount(JSONObject args) throws Exception {
        int account = accountFromArgs(args, UserConfig.selectedAccount);
        if (account == UserConfig.selectedAccount) {
            return ok("switched", false);
        }
        ApplicationLoader.ensureAccountLoaded(account);
        final int target = account;
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        boolean done = runOnUiAndWait(() -> {
            try {
                if (LaunchActivity.instance == null) {
                    throw new Exception("app window is not open right now");
                }
                LaunchActivity.instance.switchToAccount(target, true);
            } catch (Throwable t) {
                failure.set(t);
            }
        }, 20);
        if (!done) {
            return error("switch timed out");
        }
        if (failure.get() != null) {
            return error(failure.get().getMessage());
        }
        JSONObject data = new JSONObject();
        data.put("switched", true);
        data.put("account", target);
        data.put("phone", UserConfig.getInstance(target).getClientPhone());
        return ok(data);
    }

    private static String listDialogs(JSONObject args, int account) throws Exception {
        int limit = Math.max(1, Math.min(100, args.optInt("limit", 30)));
        ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>(
                MessagesController.getInstance(account).getDialogs(0));
        JSONArray list = new JSONArray();
        int n = 0;
        for (TLRPC.Dialog d : dialogs) {
            if (n >= limit) {
                break;
            }
            JSONObject o = new JSONObject();
            o.put("id", d.id);
            o.put("title", chatTitle(account, d.id));
            o.put("type", dialogType(account, d));
            o.put("unread", d.unread_count);
            o.put("last_message_date", d.last_message_date);
            list.put(o);
            n++;
        }
        return ok("dialogs", list);
    }

    private static String readMessages(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("this is the Velo-AI chat itself; its messages are already in your context");
        }
        int limit = Math.max(1, Math.min(50, args.optInt("limit", 20)));
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = r.inputPeer;
        req.limit = limit;
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null || !(result.response instanceof TLRPC.messages_Messages)) {
            return error("could not read messages"
                    + (result.error != null ? ": " + result.error.text : ""));
        }
        TLRPC.messages_Messages messages = (TLRPC.messages_Messages) result.response;
        HashMap<Long, TLRPC.User> users = new HashMap<>();
        for (TLRPC.User u : messages.users) {
            users.put(u.id, u);
        }
        HashMap<Long, TLRPC.Chat> chats = new HashMap<>();
        for (TLRPC.Chat c : messages.chats) {
            chats.put(c.id, c);
        }
        // Reply snippets: fetch replied-to messages that are not in this page.
        HashMap<Integer, TLRPC.Message> byId = new HashMap<>();
        for (TLRPC.Message m : messages.messages) {
            byId.put(m.id, m);
        }
        ArrayList<Integer> missingReplyIds = new ArrayList<>();
        for (TLRPC.Message m : messages.messages) {
            if (m.reply_to != null && m.reply_to.reply_to_msg_id != 0
                    && !byId.containsKey(m.reply_to.reply_to_msg_id)
                    && !missingReplyIds.contains(m.reply_to.reply_to_msg_id)) {
                missingReplyIds.add(m.reply_to.reply_to_msg_id);
            }
        }
        if (!missingReplyIds.isEmpty()) {
            for (TLRPC.Message m : fetchMessages(account, r, missingReplyIds)) {
                byId.put(m.id, m);
            }
        }
        JSONArray list = new JSONArray();
        for (TLRPC.Message m : messages.messages) {
            JSONObject o = messageJson(m, users, chats);
            if (m.reply_to != null && m.reply_to.reply_to_msg_id != 0) {
                TLRPC.Message replied = byId.get(m.reply_to.reply_to_msg_id);
                if (replied != null) {
                    String snippet = messageText(replied);
                    if (snippet.length() > 200) {
                        snippet = snippet.substring(0, 200);
                    }
                    if (!snippet.isEmpty()) {
                        o.put("reply_to_text", snippet);
                    }
                    JSONObject repliedMedia = mediaJson(replied);
                    if (repliedMedia != null) {
                        o.put("reply_to_media", repliedMedia.optString("kind", "media"));
                    }
                }
            }
            list.put(o);
        }
        JSONObject data = new JSONObject();
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        data.put("messages", list);
        return ok(data);
    }

    private static String sendMessage(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        String text = args.getString("text");
        if (text == null || text.trim().isEmpty()) {
            return error("text is empty");
        }
        if (r.isVeloAi()) {
            VeloAiDialog.appendLocalMessage(account, text, false);
            JSONObject data = new JSONObject();
            data.put("sent", true);
            data.put("chat", "Velo-AI");
            return ok(data);
        }
        int replyToId = args.optInt("reply_to", 0);
        MessageObject replyToMsg = null;
        if (replyToId != 0) {
            ArrayList<Integer> ids = new ArrayList<>();
            ids.add(replyToId);
            ArrayList<TLRPC.Message> fetched = fetchMessages(account, r, ids);
            if (!fetched.isEmpty()) {
                replyToMsg = new MessageObject(account, fetched.get(0), false, false);
            }
        }
        final MessageObject finalReply = replyToMsg;
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        boolean done = runOnUiAndWait(() -> {
            try {
                SendMessagesHelper.SendMessageParams params =
                        SendMessagesHelper.SendMessageParams.of(text, r.dialogId);
                params.replyToMsg = finalReply;
                params.notify = true;
                SendMessagesHelper.getInstance(account).sendMessage(params);
            } catch (Throwable t) {
                failure.set(t);
            }
        }, 20);
        if (!done) {
            return error("send timed out");
        }
        if (failure.get() != null) {
            return error(failure.get().getMessage());
        }
        JSONObject data = new JSONObject();
        data.put("sent", true);
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        if (replyToId != 0) {
            data.put("reply_to", replyToId);
        }
        return ok(data);
    }

    private static String startBot(JSONObject args, int account) throws Exception {
        Resolved r = resolveChat(account, args.getString("username"));
        if (r.user == null || !r.user.bot) {
            return error("@" + args.optString("username") + " is not a bot");
        }
        TLRPC.TL_messages_startBot req = new TLRPC.TL_messages_startBot();
        TLRPC.TL_inputUser bot = new TLRPC.TL_inputUser();
        bot.user_id = r.user.id;
        bot.access_hash = r.user.access_hash;
        req.bot = bot;
        req.peer = r.inputPeer;
        req.random_id = Utilities.random.nextLong();
        req.start_param = args.optString("start_param", "");
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null) {
            return error("could not start bot: " + result.error.text);
        }
        JSONObject data = new JSONObject();
        data.put("started", true);
        data.put("bot", r.title);
        data.put("username", r.user.username);
        return ok(data);
    }

    private static String searchMessages(JSONObject args, int account) throws Exception {
        String query = args.getString("query");
        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.q = query;
        req.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        req.limit = 20;
        if (args.has("chat") && !args.optString("chat", "").isEmpty()) {
            Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
            if (r.isVeloAi()) {
                return error("cannot search the Velo-AI chat on the server; it is local only");
            }
            req.peer = r.inputPeer;
        } else {
            req.peer = new TLRPC.TL_inputPeerEmpty();
        }
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null || !(result.response instanceof TLRPC.messages_Messages)) {
            return error("search failed"
                    + (result.error != null ? ": " + result.error.text : ""));
        }
        TLRPC.messages_Messages messages = (TLRPC.messages_Messages) result.response;
        HashMap<Long, TLRPC.User> users = new HashMap<>();
        for (TLRPC.User u : messages.users) {
            users.put(u.id, u);
        }
        HashMap<Long, TLRPC.Chat> chats = new HashMap<>();
        for (TLRPC.Chat c : messages.chats) {
            chats.put(c.id, c);
        }
        JSONArray list = new JSONArray();
        for (TLRPC.Message m : messages.messages) {
            JSONObject o = messageJson(m, users, chats);
            long did = DialogObject.getPeerDialogId(m.peer_id);
            o.put("chat", chatTitle(account, did));
            o.put("chat_id", did);
            list.put(o);
        }
        return ok("results", list);
    }

    private static String searchChats(JSONObject args, int account) throws Exception {
        String query = args.getString("query").toLowerCase(Locale.US).trim();
        if (query.startsWith("@")) {
            query = query.substring(1);
        }
        ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>(
                MessagesController.getInstance(account).getDialogs(0));
        JSONArray list = new JSONArray();
        for (TLRPC.Dialog d : dialogs) {
            if (list.length() >= 10) {
                break;
            }
            String title = chatTitle(account, d.id);
            TLObject obj = MessagesController.getInstance(account).getUserOrChat(d.id);
            String username = "";
            if (obj instanceof TLRPC.User && ((TLRPC.User) obj).username != null) {
                username = ((TLRPC.User) obj).username;
            } else if (obj instanceof TLRPC.Chat && ((TLRPC.Chat) obj).username != null) {
                username = ((TLRPC.Chat) obj).username;
            }
            if (title.toLowerCase(Locale.US).contains(query)
                    || username.toLowerCase(Locale.US).contains(query)) {
                JSONObject o = new JSONObject();
                o.put("id", d.id);
                o.put("title", title);
                o.put("username", username);
                o.put("type", dialogType(account, d));
                o.put("unread", d.unread_count);
                list.put(o);
            }
        }
        if (list.length() == 0) {
            // Not in dialogs: try resolving it as a username directly.
            try {
                Resolved r = resolveChat(account, query);
                JSONObject o = new JSONObject();
                o.put("id", r.dialogId);
                o.put("title", r.title);
                o.put("type", r.type);
                list.put(o);
            } catch (Exception ignored) {
            }
        }
        return ok("chats", list);
    }

    private static String getMe(int account) throws Exception {
        TLRPC.User self = UserConfig.getInstance(account).getCurrentUser();
        if (self == null) {
            return error("account " + account + " has no user loaded");
        }
        JSONObject data = new JSONObject();
        data.put("id", self.id);
        data.put("first_name", self.first_name == null ? "" : self.first_name);
        data.put("last_name", self.last_name == null ? "" : self.last_name);
        data.put("username", self.username == null ? "" : self.username);
        data.put("phone", UserConfig.getInstance(account).getClientPhone());
        data.put("premium", self.premium);
        return ok(data);
    }

    private static String getCurrentChat(int account) throws Exception {
        long did = VeloAiController.getInstance().getCurrentChatDialogId();
        if (did == 0) {
            return error("no chat is currently open and no last chat is remembered");
        }
        JSONObject data = new JSONObject();
        data.put("id", did);
        data.put("title", VeloAiController.getInstance().getCurrentChatTitle());
        data.put("type", VeloAiController.getInstance().getCurrentChatType());
        data.put("currently_open", VeloAiController.getInstance().isCurrentChatOpen());
        return ok(data);
    }

    private static String statusText(TLRPC.User user) {
        if (user == null || user.status == null) {
            return "unknown";
        }
        if (user.status instanceof TLRPC.TL_userStatusOnline) {
            return "online";
        }
        if (user.status instanceof TLRPC.TL_userStatusOffline) {
            return "offline, last seen unix " + user.status.expires;
        }
        if (user.status instanceof TLRPC.TL_userStatusRecently) {
            return "last seen recently";
        }
        if (user.status instanceof TLRPC.TL_userStatusLastWeek) {
            return "last seen within a week";
        }
        if (user.status instanceof TLRPC.TL_userStatusLastMonth) {
            return "last seen within a month";
        }
        return "unknown";
    }

    private static JSONArray usernamesJson(ArrayList<TLRPC.TL_username> usernames, String main) {
        JSONArray list = new JSONArray();
        if (main != null && !main.isEmpty()) {
            list.put(main);
        }
        if (usernames != null) {
            for (TLRPC.TL_username u : usernames) {
                if (u.username != null && !u.username.isEmpty()
                        && !u.username.equals(main)) {
                    list.put(u.username);
                }
            }
        }
        return list;
    }

    /** Complete profile info: full user / full chat / full channel from the server. */
    private static String getChatInfo(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        JSONObject data = new JSONObject();
        data.put("id", r.dialogId);
        data.put("title", r.title);
        data.put("type", r.type);
        MessagesController controller = MessagesController.getInstance(account);
        if (r.isVeloAi()) {
            data.put("note", "Velo-AI itself (local-only assistant chat)");
            return ok(data);
        }
        if (r.user != null) {
            TLRPC.User user = r.user;
            data.put("first_name", user.first_name == null ? "" : user.first_name);
            data.put("last_name", user.last_name == null ? "" : user.last_name);
            data.put("usernames", usernamesJson(user.usernames, user.username));
            data.put("phone", user.phone == null ? "" : user.phone);
            data.put("bot", user.bot);
            data.put("premium", user.premium);
            data.put("verified", user.verified);
            data.put("scam", user.scam);
            data.put("fake", user.fake);
            data.put("restricted", user.restricted);
            data.put("support", user.support);
            data.put("contact", user.contact);
            data.put("mutual_contact", user.mutual_contact);
            data.put("deleted", user.deleted);
            data.put("has_photo", user.photo != null
                    && !(user.photo instanceof TLRPC.TL_userProfilePhotoEmpty));
            data.put("status", statusText(user));
            if (user.bot) {
                data.put("bot_active_users", user.bot_active_users);
            }
            TLRPC.TL_users_getFullUser req = new TLRPC.TL_users_getFullUser();
            req.id = controller.getInputUser(user);
            SyncResult result = sendSync(account, req, 25);
            if (result.response instanceof TLRPC.TL_users_userFull) {
                TLRPC.TL_users_userFull full = (TLRPC.TL_users_userFull) result.response;
                controller.putUsers(full.users, false);
                controller.putChats(full.chats, false);
                if (full.full_user != null) {
                    TLRPC.UserFull uf = full.full_user;
                    data.put("bio", uf.about == null ? "" : uf.about);
                    data.put("common_groups_count", uf.common_chats_count);
                    data.put("blocked_by_me", uf.blocked);
                    data.put("voice_messages_forbidden", uf.voice_messages_forbidden);
                    data.put("contact_require_premium", uf.contact_require_premium);
                    if (uf.personal_channel_id != 0) {
                        data.put("personal_channel_id", -uf.personal_channel_id);
                    }
                    if (uf.bot_info != null) {
                        if (uf.bot_info.description != null) {
                            data.put("bot_description", uf.bot_info.description);
                        }
                        if (uf.bot_info.commands != null && !uf.bot_info.commands.isEmpty()) {
                            JSONArray commands = new JSONArray();
                            for (TLRPC.BotCommand command : uf.bot_info.commands) {
                                JSONObject co = new JSONObject();
                                co.put("command", command.command == null ? "" : command.command);
                                co.put("description", command.description == null ? "" : command.description);
                                commands.put(co);
                            }
                            data.put("bot_commands", commands);
                        }
                    }
                }
            } else if (result.error != null) {
                data.put("full_info_error", result.error.text);
            }
            return ok(data);
        }
        if (r.chat != null) {
            TLRPC.Chat chat = r.chat;
            data.put("usernames", usernamesJson(chat.usernames, chat.username));
            data.put("verified", chat.verified);
            data.put("scam", chat.scam);
            data.put("fake", chat.fake);
            data.put("restricted", chat.restricted);
            data.put("broadcast", chat.broadcast);
            data.put("megagroup", chat.megagroup);
            data.put("forum", chat.forum);
            data.put("creator", chat.creator);
            data.put("left", chat.left);
            data.put("kicked", chat.kicked);
            data.put("noforwards", chat.noforwards);
            data.put("join_to_send", chat.join_to_send);
            data.put("join_request", chat.join_request);
            if (chat.participants_count > 0) {
                data.put("members", chat.participants_count);
            }
            TLObject req;
            if (ChatObject.isChannel(chat)) {
                TLRPC.TL_channels_getFullChannel get = new TLRPC.TL_channels_getFullChannel();
                get.channel = MessagesController.getInputChannel(chat);
                req = get;
            } else {
                TLRPC.TL_messages_getFullChat get = new TLRPC.TL_messages_getFullChat();
                get.chat_id = chat.id;
                req = get;
            }
            SyncResult result = sendSync(account, req, 25);
            if (result.response instanceof TLRPC.TL_messages_chatFull) {
                TLRPC.TL_messages_chatFull full = (TLRPC.TL_messages_chatFull) result.response;
                controller.putUsers(full.users, false);
                controller.putChats(full.chats, false);
                if (full.full_chat != null) {
                    TLRPC.ChatFull cf = full.full_chat;
                    data.put("description", cf.about == null ? "" : cf.about);
                    if (cf.participants_count > 0) {
                        data.put("members", cf.participants_count);
                    }
                    if (cf.admins_count > 0) {
                        data.put("admins_count", cf.admins_count);
                    }
                    if (cf.online_count > 0) {
                        data.put("online_count", cf.online_count);
                    }
                    if (cf.kicked_count > 0) {
                        data.put("kicked_count", cf.kicked_count);
                    }
                    if (cf.banned_count > 0) {
                        data.put("banned_count", cf.banned_count);
                    }
                    if (cf.slowmode_seconds > 0) {
                        data.put("slowmode_seconds", cf.slowmode_seconds);
                    }
                    data.put("can_view_participants", cf.can_view_participants);
                    data.put("participants_hidden", cf.participants_hidden);
                    if (cf.linked_chat_id != 0) {
                        long linkedDialogId = -cf.linked_chat_id;
                        data.put("linked_discussion_id", linkedDialogId);
                        TLRPC.Chat linked = controller.getChat(cf.linked_chat_id);
                        if (linked == null) {
                            for (TLRPC.Chat c : full.chats) {
                                if (c.id == cf.linked_chat_id) {
                                    linked = c;
                                    break;
                                }
                            }
                        }
                        if (linked != null) {
                            data.put("linked_discussion_title",
                                    linked.title == null ? "" : linked.title);
                            data.put("linked_discussion_username",
                                    linked.username == null ? "" : linked.username);
                        }
                        data.put("linked_note", chat.broadcast && !chat.megagroup
                                ? "this is the channel's discussion group; message it with chat = linked_discussion_id"
                                : "linked channel/group; message it with chat = linked_discussion_id");
                    }
                    if (cf.exported_invite instanceof TLRPC.TL_chatInviteExported) {
                        String link = ((TLRPC.TL_chatInviteExported) cf.exported_invite).link;
                        if (link != null && !link.isEmpty()) {
                            data.put("invite_link", link);
                        }
                    }
                }
            } else if (result.error != null) {
                data.put("full_info_error", result.error.text);
            }
            return ok(data);
        }
        return ok(data);
    }

    private static String setProfileName(JSONObject args, int currentAccount) throws Exception {
        int account = accountFromArgs(args, currentAccount);
        TL_account.updateProfile req = new TL_account.updateProfile();
        req.first_name = args.getString("first_name");
        req.last_name = args.optString("last_name", "");
        req.flags |= 1 | 2;
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null) {
            return error("could not change name: " + result.error.text);
        }
        return ok("changed", true);
    }

    private static String setProfileBio(JSONObject args, int currentAccount) throws Exception {
        int account = accountFromArgs(args, currentAccount);
        TL_account.updateProfile req = new TL_account.updateProfile();
        req.about = args.getString("bio");
        req.flags |= 4;
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null) {
            return error("could not change bio: " + result.error.text);
        }
        return ok("changed", true);
    }

    private static String setProfileUsername(JSONObject args, int currentAccount) throws Exception {
        int account = accountFromArgs(args, currentAccount);
        String username = args.getString("username").replace("@", "").trim()
                .toLowerCase(Locale.US);
        TL_account.checkUsername check = new TL_account.checkUsername();
        check.username = username;
        SyncResult checked = sendSync(account, check, 25);
        if (checked.error != null || !(checked.response instanceof TLRPC.TL_boolTrue)) {
            return error("username @" + username + " is not available");
        }
        TL_account.updateUsername update = new TL_account.updateUsername();
        update.username = username;
        SyncResult result = sendSync(account, update, 25);
        if (result.error != null && !"USERNAME_NOT_MODIFIED".equals(result.error.text)) {
            return error("could not change username: " + result.error.text);
        }
        return ok("username", username);
    }

    private static String setProfilePhoto(JSONObject args, int currentAccount) throws Exception {
        int account = accountFromArgs(args, currentAccount);
        String path = args.getString("path");
        File source;
        if ("imported".equalsIgnoreCase(path.trim())) {
            List<File> photos = ProfileSetupController.getInstance().photoFiles();
            if (photos.isEmpty()) {
                return error("no imported photos left; import a .zip in the Profile Generator first");
            }
            source = photos.get(0);
        } else {
            source = new File(path);
            if (!source.isFile()) {
                return error("photo file not found: " + path);
            }
        }
        File temp;
        try {
            temp = prepareSquareJpeg(source);
        } catch (Exception e) {
            return error("bad photo file: " + e.getMessage());
        }
        TLRPC.InputFile uploaded = uploadFileSync(account, temp.getAbsolutePath());
        temp.delete();
        if (uploaded == null) {
            return error("photo upload failed");
        }
        TLRPC.TL_photos_uploadProfilePhoto req = new TLRPC.TL_photos_uploadProfilePhoto();
        req.file = uploaded;
        req.flags |= 1;
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null || !(result.response instanceof TLRPC.TL_photos_photo)) {
            return error("could not set photo"
                    + (result.error != null ? ": " + result.error.text : ""));
        }
        TLRPC.TL_photos_photo photo = (TLRPC.TL_photos_photo) result.response;
        final TLRPC.TL_photos_photo finalPhoto = photo;
        runOnUiAndWait(() -> {
            MessagesController.getInstance(account).putUsers(finalPhoto.users, false);
            TLRPC.User user = MessagesController.getInstance(account)
                    .getUser(UserConfig.getInstance(account).clientUserId);
            if (user != null && finalPhoto.photo instanceof TLRPC.TL_photo) {
                PhotoUtilities.applyPhotoToUser(finalPhoto.photo, user, false);
                UserConfig.getInstance(account).setCurrentUser(user);
                UserConfig.getInstance(account).saveConfig(true);
            }
        }, 20);
        return ok("changed", true);
    }

    /** Uploads a local file and waits for the InputFile (agent thread only). */
    private static TLRPC.InputFile uploadFileSync(int account, String path) {
        final AtomicReference<TLRPC.InputFile> uploaded = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        FileLoader.getInstance(account).uploadFile(path, inputFile -> {
            uploaded.set(inputFile);
            latch.countDown();
        });
        try {
            latch.await(180, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return uploaded.get();
    }

    /** Centre-cropped square JPEG, max 800x800 (same as the Profile Generator). */
    private static File prepareSquareJpeg(File source) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(source.getAbsolutePath(), bounds);
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 800) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        Bitmap bitmap = BitmapFactory.decodeFile(source.getAbsolutePath(), options);
        if (bitmap == null) {
            throw new Exception("bad image");
        }
        int size = Math.min(bitmap.getWidth(), bitmap.getHeight());
        Bitmap square = Bitmap.createBitmap(bitmap,
                (bitmap.getWidth() - size) / 2, (bitmap.getHeight() - size) / 2, size, size);
        if (size > 800) {
            square = Bitmap.createScaledBitmap(square, 800, 800, true);
        }
        File temp = new File(ApplicationLoader.applicationContext.getCacheDir(),
                "velo_ai_avatar_" + System.currentTimeMillis() + ".jpg");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            square.compress(Bitmap.CompressFormat.JPEG, 88, out);
        }
        return temp;
    }

    private static String manageFolders(JSONObject args, int account) throws Exception {
        String action = args.getString("action");
        MessagesController controller = MessagesController.getInstance(account);
        if ("list".equals(action)) {
            JSONArray list = new JSONArray();
            for (MessagesController.DialogFilter f : controller.getDialogFilters()) {
                if (f.id == 0) {
                    continue; // "All chats" is not a real folder.
                }
                JSONObject o = new JSONObject();
                o.put("id", f.id);
                o.put("name", f.name == null ? "" : f.name);
                o.put("chats", f.alwaysShow.size());
                list.put(o);
            }
            return ok("folders", list);
        }
        if ("create".equals(action)) {
            String name = args.optString("folder_name", "").trim();
            if (name.isEmpty()) {
                return error("folder_name is empty");
            }
            int newId = 1;
            for (MessagesController.DialogFilter f : controller.getDialogFilters()) {
                newId = Math.max(newId, f.id + 1);
            }
            MessagesController.DialogFilter filter = new MessagesController.DialogFilter();
            filter.id = newId;
            filter.name = name;
            filter.flags = 0;
            filter.color = -1; // no color (same as the folder editor's unset value)
            final MessagesController.DialogFilter created = filter;
            runOnUiAndWait(() -> {
                controller.addFilter(created, false);
                MessagesStorage.getInstance(account).saveDialogFilter(created, false, true);
            }, 20);
            SyncResult pushed = pushFilterToServer(account, filter);
            if (pushed.error != null) {
                return error("folder created locally but the server rejected it: " + pushed.error.text);
            }
            JSONObject data = new JSONObject();
            data.put("created", true);
            data.put("folder_id", newId);
            data.put("name", name);
            return ok(data);
        }
        if ("add".equals(action) || "remove".equals(action)) {
            int folderId = args.optInt("folder_id", -1);
            MessagesController.DialogFilter filter = null;
            for (MessagesController.DialogFilter f : controller.getDialogFilters()) {
                if (f.id == folderId) {
                    filter = f;
                    break;
                }
            }
            if (filter == null) {
                return error("folder " + folderId + " not found");
            }
            Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
            final MessagesController.DialogFilter target = filter;
            final long did = r.dialogId;
            final boolean add = "add".equals(action);
            runOnUiAndWait(() -> {
                if (add) {
                    if (!target.alwaysShow.contains(did)) {
                        target.alwaysShow.add(did);
                    }
                    target.neverShow.remove(did);
                } else {
                    target.alwaysShow.remove(did);
                    if (!target.neverShow.contains(did)) {
                        target.neverShow.add(did);
                    }
                }
                controller.onFilterUpdate(target);
                MessagesStorage.getInstance(account).saveDialogFilter(target, false, true);
            }, 20);
            SyncResult pushed = pushFilterToServer(account, filter);
            if (pushed.error != null) {
                return error("folder changed locally but the server rejected it: " + pushed.error.text);
            }
            JSONObject data = new JSONObject();
            data.put("done", true);
            data.put("folder", filter.name);
            data.put("chat", r.title);
            return ok(data);
        }
        return error("unknown folder action: " + action);
    }

    /** Sends one folder to the server (same request the folder editor sends). */
    private static SyncResult pushFilterToServer(int account, MessagesController.DialogFilter filter) {
        TLRPC.TL_messages_updateDialogFilter req = new TLRPC.TL_messages_updateDialogFilter();
        req.flags |= 1;
        req.id = filter.id;
        req.filter = new TLRPC.TL_dialogFilter();
        req.filter.contacts = (filter.flags & MessagesController.DIALOG_FILTER_FLAG_CONTACTS) != 0;
        req.filter.non_contacts = (filter.flags & MessagesController.DIALOG_FILTER_FLAG_NON_CONTACTS) != 0;
        req.filter.groups = (filter.flags & MessagesController.DIALOG_FILTER_FLAG_GROUPS) != 0;
        req.filter.broadcasts = (filter.flags & MessagesController.DIALOG_FILTER_FLAG_CHANNELS) != 0;
        req.filter.bots = (filter.flags & MessagesController.DIALOG_FILTER_FLAG_BOTS) != 0;
        req.filter.exclude_muted = (filter.flags & MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_MUTED) != 0;
        req.filter.exclude_read = (filter.flags & MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_READ) != 0;
        req.filter.exclude_archived = (filter.flags & MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) != 0;
        req.filter.id = filter.id;
        req.filter.title = new TLRPC.TL_textWithEntities();
        req.filter.title.text = filter.name == null ? "" : filter.name;
        req.filter.title.entities = filter.entities == null
                ? new ArrayList<>() : filter.entities;
        if (filter.emoticon != null) {
            req.filter.emoticon = filter.emoticon;
            req.filter.flags |= 33554432;
        }
        req.filter.title_noanimate = filter.title_noanimate;
        if (filter.color < 0) {
            req.filter.flags &= ~134217728;
            req.filter.color = 0;
        } else {
            req.filter.flags |= 134217728;
            req.filter.color = filter.color;
        }
        for (Long did : filter.alwaysShow) {
            TLRPC.InputPeer peer = inputPeerForDialog(account, did);
            if (peer != null) {
                req.filter.include_peers.add(peer);
            }
        }
        for (Long did : filter.neverShow) {
            TLRPC.InputPeer peer = inputPeerForDialog(account, did);
            if (peer != null) {
                req.filter.exclude_peers.add(peer);
            }
        }
        for (int i = 0; i < filter.pinnedDialogs.size(); i++) {
            long did = filter.pinnedDialogs.keyAt(i);
            if (DialogObject.isEncryptedDialog(did)) {
                continue;
            }
            TLRPC.InputPeer peer = inputPeerForDialog(account, did);
            if (peer != null) {
                req.filter.pinned_peers.add(peer);
            }
        }
        return sendSync(account, req, 25);
    }

    private static TLRPC.InputPeer inputPeerForDialog(int account, long did) {
        if (DialogObject.isEncryptedDialog(did)) {
            return null;
        }
        MessagesController controller = MessagesController.getInstance(account);
        if (did > 0) {
            TLRPC.User user = controller.getUser(did);
            if (user == null) {
                return null;
            }
            TLRPC.TL_inputPeerUser peer = new TLRPC.TL_inputPeerUser();
            peer.user_id = did;
            peer.access_hash = user.access_hash;
            return peer;
        }
        TLRPC.Chat chat = controller.getChat(-did);
        if (chat == null) {
            return null;
        }
        if (ChatObject.isChannel(chat)) {
            TLRPC.TL_inputPeerChannel peer = new TLRPC.TL_inputPeerChannel();
            peer.channel_id = -did;
            peer.access_hash = chat.access_hash;
            return peer;
        }
        TLRPC.TL_inputPeerChat peer = new TLRPC.TL_inputPeerChat();
        peer.chat_id = -did;
        return peer;
    }

    private static String markRead(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return ok("read", true);
        }
        TLRPC.Dialog dialog = MessagesController.getInstance(account).getDialog(r.dialogId);
        final long did = r.dialogId;
        final int top = dialog == null ? 0 : dialog.top_message;
        runOnUiAndWait(() -> MessagesController.getInstance(account)
                .markDialogAsRead(did, top, 0, 0, false, 0, 0, true, 0), 20);
        JSONObject data = new JSONObject();
        data.put("read", true);
        data.put("chat", r.title);
        return ok(data);
    }

    // ------------------------------------------------------------------
    // Tools: forwarding / media
    // ------------------------------------------------------------------

    private static ArrayList<Integer> idsFromArgs(JSONObject args) {
        ArrayList<Integer> list = new ArrayList<>();
        JSONArray ids = args.optJSONArray("message_ids");
        if (ids != null) {
            for (int i = 0; i < ids.length(); i++) {
                int id = ids.optInt(i, 0);
                if (id != 0) {
                    list.add(id);
                }
            }
        }
        return list;
    }

    private static String forwardMessages(JSONObject args, int account) throws Exception {
        Resolved from = resolveChatOrCurrent(account, args.optString("from_chat", ""));
        Resolved to = resolveChatOrCurrent(account, args.optString("to_chat", ""));
        ArrayList<Integer> ids = idsFromArgs(args);
        if (ids.isEmpty()) {
            return error("message_ids is empty");
        }
        if (from.isVeloAi()) {
            return error("messages in the Velo-AI chat only exist on this phone; "
                    + "use forward_media with the media_id instead");
        }
        if (to.isVeloAi()) {
            // Copy the content into the local Velo-AI chat so the user sees it.
            ArrayList<TLRPC.Message> fetched = fetchMessages(account, from, ids);
            if (fetched.isEmpty()) {
                return error("could not fetch those messages from " + from.title);
            }
            ArrayList<MessageObject> objects = new ArrayList<>();
            for (TLRPC.Message m : fetched) {
                objects.add(new MessageObject(account, m, false, false));
            }
            int copied = VeloAiDialog.handleForwardInto(account, objects, false);
            JSONObject data = new JSONObject();
            data.put("forwarded", copied);
            data.put("from", from.title);
            data.put("to", "Velo-AI");
            return ok(data);
        }
        TLRPC.TL_messages_forwardMessages req = new TLRPC.TL_messages_forwardMessages();
        // from_peer is a real peer only for channels; otherwise empty
        // (same as SendMessagesHelper builds it).
        req.from_peer = from.isChannel() ? from.inputPeer : new TLRPC.TL_inputPeerEmpty();
        req.to_peer = to.inputPeer;
        for (int id : ids) {
            req.id.add(id);
            req.random_id.add(Utilities.random.nextLong());
        }
        req.drop_author = args.optBoolean("drop_author", false);
        SyncResult result = sendSync(account, req, 30);
        if (result.error != null) {
            return error("could not forward: " + result.error.text);
        }
        if (result.response instanceof TLRPC.Updates) {
            processUpdatesAsync(account, (TLRPC.Updates) result.response);
        }
        JSONObject data = new JSONObject();
        data.put("forwarded", ids.size());
        data.put("from", from.title);
        data.put("to", to.title);
        data.put("drop_author", req.drop_author);
        return ok(data);
    }

    /**
     * Forwards a registered media item the way the user designed it: the
     * media is first sent to the account's Saved Messages, then forwarded
     * from there to the target, with or without the sender name.
     */
    private static String forwardMedia(JSONObject args, int account) throws Exception {
        String mediaId = args.optString("media_id", "").trim();
        VeloAiMedia.Item item = mediaId.isEmpty()
                ? VeloAiMedia.latest() : VeloAiMedia.get(mediaId);
        if (item == null) {
            return error(mediaId.isEmpty()
                    ? "no media registered yet; ask the user to send the media here first"
                    : "media " + mediaId + " not found");
        }
        Resolved to = resolveChatOrCurrent(account, args.optString("to_chat", ""));
        boolean dropAuthor = args.optBoolean("drop_author", false);
        String caption = args.has("caption") ? args.optString("caption", "") : item.caption;
        if (to.isVeloAi()) {
            boolean done = appendItemToVeloChat(account, item, caption);
            if (!done) {
                return error("could not put media " + item.id + " into the Velo-AI chat");
            }
            JSONObject data = new JSONObject();
            data.put("forwarded", true);
            data.put("media_id", item.id);
            data.put("to", "Velo-AI");
            return ok(data);
        }
        int savedMessageId = sendItemToSaved(account, item, caption);
        if (savedMessageId == 0) {
            return error("could not upload media " + item.id + " to Saved Messages");
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (to.dialogId == selfId) {
            JSONObject data = new JSONObject();
            data.put("forwarded", true);
            data.put("media_id", item.id);
            data.put("to", "Saved Messages");
            data.put("message_id", savedMessageId);
            return ok(data);
        }
        TLRPC.TL_messages_forwardMessages req = new TLRPC.TL_messages_forwardMessages();
        req.from_peer = new TLRPC.TL_inputPeerEmpty();
        req.to_peer = to.inputPeer;
        req.id.add(savedMessageId);
        req.random_id.add(Utilities.random.nextLong());
        req.drop_author = dropAuthor;
        SyncResult result = sendSync(account, req, 30);
        if (result.error != null) {
            return error("media reached Saved Messages but forwarding failed: "
                    + result.error.text);
        }
        if (result.response instanceof TLRPC.Updates) {
            processUpdatesAsync(account, (TLRPC.Updates) result.response);
        }
        JSONObject data = new JSONObject();
        data.put("forwarded", true);
        data.put("media_id", item.id);
        data.put("kind", item.kind);
        data.put("to", to.title);
        data.put("drop_author", dropAuthor);
        data.put("saved_message_id", savedMessageId);
        return ok(data);
    }

    private static boolean appendItemToVeloChat(int account, VeloAiMedia.Item item,
                                                String caption) {
        if (item.document != null) {
            VeloAiDialog.appendLocalDocument(account, item.document, caption, false);
            return true;
        }
        if (item.photo != null) {
            TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
            media.flags |= 3;
            media.photo = item.photo;
            VeloAiDialog.appendLocalMediaMessage(account, media, caption, null,
                    false, 0, item.path);
            return true;
        }
        if (item.path != null && new File(item.path).isFile()) {
            if ("photo".equals(item.kind)) {
                return VeloAiDialog.appendLocalPhotoFile(account,
                        new File(item.path), caption, false);
            }
            VeloAiDialog.appendLocalMessage(account,
                    "[" + item.kind + " " + item.description + "] "
                            + (caption == null ? "" : caption), false);
            return true;
        }
        return false;
    }

    /**
     * Sends a media item to Saved Messages with a raw sendMedia request and
     * returns the new message id (0 on failure).
     */
    private static int sendItemToSaved(int account, VeloAiMedia.Item item, String caption) {
        try {
            TLRPC.InputMedia media = inputMediaForItem(account, item);
            if (media == null) {
                return 0;
            }
            long selfId = UserConfig.getInstance(account).getClientUserId();
            TLRPC.TL_messages_sendMedia req = new TLRPC.TL_messages_sendMedia();
            req.peer = MessagesController.getInstance(account).getInputPeer(selfId);
            req.media = media;
            ParsedText parsed = parseEntities(account, caption == null ? "" : caption);
            req.message = parsed.text;
            if (parsed.entities != null && !parsed.entities.isEmpty()) {
                req.entities = parsed.entities;
                req.flags |= 8; // entities present
            }
            req.random_id = Utilities.random.nextLong();
            SyncResult result = sendSync(account, req, 60);
            if (result.error != null || !(result.response instanceof TLRPC.Updates)) {
                return 0;
            }
            TLRPC.Updates updates = (TLRPC.Updates) result.response;
            processUpdatesAsync(account, updates);
            return messageIdFromUpdates(updates, req.random_id);
        } catch (Throwable e) {
            return 0;
        }
    }

    private static int messageIdFromUpdates(TLRPC.Updates updates, long randomId) {
        if (updates instanceof TLRPC.TL_updateShortSentMessage) {
            return ((TLRPC.TL_updateShortSentMessage) updates).id;
        }
        if (updates == null || updates.updates == null) {
            return 0;
        }
        int fallback = 0;
        for (TLRPC.Update update : updates.updates) {
            if (update instanceof TL_update.TL_updateMessageID) {
                TL_update.TL_updateMessageID byRandom = (TL_update.TL_updateMessageID) update;
                if (byRandom.random_id == randomId) {
                    return byRandom.id;
                }
                fallback = byRandom.id;
            } else if (update instanceof TL_update.TL_updateNewMessage) {
                TLRPC.Message m = ((TL_update.TL_updateNewMessage) update).message;
                if (m != null && m.id > 0) {
                    fallback = m.id;
                }
            } else if (update instanceof TL_update.TL_updateNewChannelMessage) {
                TLRPC.Message m = ((TL_update.TL_updateNewChannelMessage) update).message;
                if (m != null && m.id > 0) {
                    fallback = m.id;
                }
            }
        }
        return fallback;
    }

    /** Builds the InputMedia for a registered item (uploading local files). */
    private static TLRPC.InputMedia inputMediaForItem(int account, VeloAiMedia.Item item) {
        if (item.document != null && item.document.id != 0) {
            TLRPC.TL_inputMediaDocument media = new TLRPC.TL_inputMediaDocument();
            TLRPC.TL_inputDocument doc = new TLRPC.TL_inputDocument();
            doc.id = item.document.id;
            doc.access_hash = item.document.access_hash;
            doc.file_reference = item.document.file_reference == null
                    ? new byte[0] : item.document.file_reference;
            media.id = doc;
            return media;
        }
        if (item.photo != null && item.photo.id != 0) {
            TLRPC.TL_inputMediaPhoto media = new TLRPC.TL_inputMediaPhoto();
            TLRPC.TL_inputPhoto photo = new TLRPC.TL_inputPhoto();
            photo.id = item.photo.id;
            photo.access_hash = item.photo.access_hash;
            photo.file_reference = item.photo.file_reference == null
                    ? new byte[0] : item.photo.file_reference;
            media.id = photo;
            return media;
        }
        if (item.path == null) {
            return null;
        }
        File file = new File(item.path);
        if (!file.isFile()) {
            return null;
        }
        TLRPC.InputFile uploaded = uploadFileSync(account, file.getAbsolutePath());
        if (uploaded == null) {
            return null;
        }
        if ("photo".equals(item.kind)) {
            TLRPC.TL_inputMediaUploadedPhoto media = new TLRPC.TL_inputMediaUploadedPhoto();
            media.file = uploaded;
            return media;
        }
        TLRPC.TL_inputMediaUploadedDocument media = new TLRPC.TL_inputMediaUploadedDocument();
        media.file = uploaded;
        media.mime_type = mimeForFile(file);
        TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
        name.file_name = file.getName();
        media.attributes.add(name);
        if ("gif".equals(item.kind)) {
            media.attributes.add(new TLRPC.TL_documentAttributeAnimated());
            if (media.mime_type.equals("application/octet-stream")) {
                media.mime_type = "image/gif";
            }
        } else if ("sticker".equals(item.kind)) {
            TLRPC.TL_documentAttributeSticker sticker = new TLRPC.TL_documentAttributeSticker();
            sticker.alt = item.description == null ? "" : item.description;
            sticker.stickerset = new TLRPC.TL_inputStickerSetEmpty();
            media.attributes.add(sticker);
        }
        return media;
    }

    private static String sendPhoto(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        File file = new File(args.getString("path"));
        if (!file.isFile()) {
            return error("photo file not found: " + args.optString("path"));
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return error("not a readable image: " + file.getAbsolutePath());
        }
        String caption = args.optString("caption", "");
        if (r.isVeloAi()) {
            boolean done = VeloAiDialog.appendLocalPhotoFile(account, file, caption, false);
            return done ? ok("sent", true) : error("could not put the photo into the Velo-AI chat");
        }
        ParsedText parsed = parseEntities(account, caption);
        final String finalPath = file.getAbsolutePath();
        final String finalCaption = parsed.text;
        final ArrayList<TLRPC.MessageEntity> finalEntities = parsed.entities;
        final long did = r.dialogId;
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        boolean done = runOnUiAndWait(() -> {
            try {
                SendMessagesHelper.prepareSendingPhoto(AccountInstance.getInstance(account),
                        finalPath, null, did, null, null, null,
                        finalCaption, finalEntities, null, null, 0, null, true, 0);
            } catch (Throwable t) {
                failure.set(t);
            }
        }, 20);
        if (!done) {
            return error("send timed out");
        }
        if (failure.get() != null) {
            return error(failure.get().getMessage());
        }
        JSONObject data = new JSONObject();
        data.put("sent", true);
        data.put("chat", r.title);
        data.put("file", file.getName());
        return ok(data);
    }

    private static String sendFile(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        File file = new File(args.getString("path"));
        if (!file.isFile()) {
            return error("file not found: " + args.optString("path"));
        }
        String mime = mimeForFile(file);
        String caption = args.optString("caption", "");
        if (r.isVeloAi()) {
            VeloAiMedia.Item item = VeloAiMedia.register("file", file.getName(),
                    file.getAbsolutePath(), null, null, caption);
            VeloAiDialog.appendLocalMessage(account,
                    "[file " + file.getName() + " (" + item.id + ")] " + caption, false);
            return ok("sent", true);
        }
        final String finalPath = file.getAbsolutePath();
        final String finalCaption = caption;
        final String finalMime = mime;
        final long did = r.dialogId;
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        boolean done = runOnUiAndWait(() -> {
            try {
                SendMessagesHelper.prepareSendingDocument(AccountInstance.getInstance(account),
                        finalPath, finalPath, null, finalCaption, finalMime, did,
                        null, null, null, null, null, true, 0, null, null, false);
            } catch (Throwable t) {
                failure.set(t);
            }
        }, 20);
        if (!done) {
            return error("send timed out");
        }
        if (failure.get() != null) {
            return error(failure.get().getMessage());
        }
        JSONObject data = new JSONObject();
        data.put("sent", true);
        data.put("chat", r.title);
        data.put("file", file.getName());
        return ok(data);
    }

    // ------------------------------------------------------------------
    // Tools: stickers / GIFs
    // ------------------------------------------------------------------

    /**
     * Registers documents, queues their previews for the model's vision and
     * returns the JSON list. Preview files are downloaded if needed (bounded
     * wait); items without a preview are still listed.
     */
    private static JSONArray registerDocumentsWithPreviews(int account,
                                                           ArrayList<TLRPC.Document> documents,
                                                           int limit) throws Exception {
        JSONArray list = new JSONArray();
        ArrayList<VeloAiMedia.Item> registered = new ArrayList<>();
        for (TLRPC.Document document : documents) {
            if (registered.size() >= limit || document == null || document.id == 0) {
                continue;
            }
            String kind = VeloAiMedia.kindOfDocument(document);
            VeloAiMedia.Item item = VeloAiMedia.register(kind,
                    VeloAiMedia.describeDocument(document), null, document, null, "");
            registered.add(item);
            JSONObject o = new JSONObject();
            o.put("media_id", item.id);
            o.put("kind", kind);
            if (!item.description.isEmpty()) {
                o.put("description", item.description);
            }
            list.put(o);
        }
        // Kick off thumbnail downloads, then wait briefly for the files.
        ArrayList<File> previewFiles = new ArrayList<>();
        for (VeloAiMedia.Item item : registered) {
            File preview = VeloAiDialog.previewFile(account, item.document, null);
            if (preview == null) {
                requestThumbDownload(account, item.document);
            }
            previewFiles.add(preview);
        }
        long deadline = System.currentTimeMillis() + 8000;
        for (int i = 0; i < registered.size(); i++) {
            File preview = previewFiles.get(i);
            while (preview == null && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ignored) {
                    break;
                }
                preview = VeloAiDialog.previewFile(account, registered.get(i).document, null);
            }
            // Always queue exactly one image per item (a placeholder when the
            // preview could not be downloaded) so image order always matches
            // the list order and the model cannot pick the wrong item.
            boolean hasPreview = preview != null;
            VeloAiController.getInstance().queuePendingImage(
                    hasPreview ? preview : placeholderPreviewFile());
            list.getJSONObject(i).put("preview", hasPreview);
        }
        return list;
    }

    /** Gray placeholder so preview image order always matches list order. */
    private static File placeholderPreviewFile() {
        try {
            File file = new File(ApplicationLoader.applicationContext.getCacheDir(),
                    "velo_ai_no_preview.jpg");
            if (!file.isFile() || file.length() == 0) {
                Bitmap bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
                bitmap.eraseColor(0xFF808080);
                try (FileOutputStream out = new FileOutputStream(file)) {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out);
                }
                bitmap.recycle();
            }
            return file;
        } catch (Throwable e) {
            return null;
        }
    }

    private static void requestThumbDownload(int account, TLRPC.Document document) {
        try {
            if (document == null || document.thumbs == null || document.thumbs.isEmpty()) {
                return;
            }
            TLRPC.PhotoSize thumb = FileLoader.getClosestPhotoSizeWithSize(document.thumbs, 320);
            if (thumb == null) {
                return;
            }
            FileLoader.getInstance(account).loadFile(
                    ImageLocation.getForDocument(thumb, document), document, null, 0, 1);
        } catch (Throwable ignored) {
        }
    }

    private static String listRecentStickers(JSONObject args, int account) throws Exception {
        int limit = Math.max(1, Math.min(24, args.optInt("limit", 12)));
        MediaDataController controller = MediaDataController.getInstance(account);
        ArrayList<TLRPC.Document> stickers = controller.getRecentStickers(
                MediaDataController.TYPE_IMAGE);
        if (stickers == null || stickers.isEmpty()) {
            runOnUiAndWait(() -> controller.loadRecents(
                    MediaDataController.TYPE_IMAGE, false, true, false), 10);
            long deadline = System.currentTimeMillis() + 8000;
            while ((stickers == null || stickers.isEmpty())
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(250);
                stickers = controller.getRecentStickers(MediaDataController.TYPE_IMAGE);
            }
        }
        if (stickers == null || stickers.isEmpty()) {
            return error("no recent stickers on this account");
        }
        JSONArray list = registerDocumentsWithPreviews(account, stickers, limit);
        JSONObject data = new JSONObject();
        data.put("stickers", list);
        data.put("note", "previews are attached as images in the same order; "
                + "send one with send_sticker + media_id");
        return ok(data);
    }

    private static String listSavedGifs(JSONObject args, int account) throws Exception {
        int limit = Math.max(1, Math.min(24, args.optInt("limit", 12)));
        MediaDataController controller = MediaDataController.getInstance(account);
        ArrayList<TLRPC.Document> gifs = controller.getRecentGifs();
        if (gifs == null || gifs.isEmpty()) {
            runOnUiAndWait(() -> controller.loadRecents(0, true, true, false), 10);
            long deadline = System.currentTimeMillis() + 8000;
            while ((gifs == null || gifs.isEmpty())
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(250);
                gifs = controller.getRecentGifs();
            }
        }
        if (gifs == null || gifs.isEmpty()) {
            return error("no saved GIFs on this account; use search_gifs");
        }
        JSONArray list = registerDocumentsWithPreviews(account, gifs, limit);
        JSONObject data = new JSONObject();
        data.put("gifs", list);
        data.put("note", "previews are attached as images in the same order; "
                + "send one with send_gif + media_id");
        return ok(data);
    }

    private static String searchGifs(JSONObject args, int account) throws Exception {
        String query = args.getString("query");
        int limit = Math.max(1, Math.min(24, args.optInt("limit", 12)));
        String botUsername = MessagesController.getInstance(account).gifSearchBot;
        if (botUsername == null || botUsername.isEmpty()) {
            botUsername = "gif";
        }
        Resolved bot = resolveChat(account, botUsername);
        if (bot.user == null) {
            return error("GIF search bot @" + botUsername + " not found");
        }
        TLRPC.TL_messages_getInlineBotResults req = new TLRPC.TL_messages_getInlineBotResults();
        req.query = query;
        req.bot = MessagesController.getInstance(account).getInputUser(bot.user);
        req.offset = "";
        req.peer = new TLRPC.TL_inputPeerEmpty();
        SyncResult result = sendSync(account, req, 30);
        if (result.error != null || !(result.response instanceof TLRPC.messages_BotResults)) {
            return error("GIF search failed"
                    + (result.error != null ? ": " + result.error.text : ""));
        }
        TLRPC.messages_BotResults results = (TLRPC.messages_BotResults) result.response;
        ArrayList<TLRPC.Document> documents = new ArrayList<>();
        for (TLRPC.BotInlineResult inline : results.results) {
            if (inline.document != null) {
                documents.add(inline.document);
            }
        }
        if (documents.isEmpty()) {
            return error("no GIFs found for \"" + query + "\"");
        }
        JSONArray list = registerDocumentsWithPreviews(account, documents, limit);
        JSONObject data = new JSONObject();
        data.put("gifs", list);
        data.put("note", "previews are attached as images in the same order; "
                + "send one with send_gif + media_id");
        return ok(data);
    }

    private static String sendStickerOrGif(JSONObject args, int account,
                                           boolean sticker) throws Exception {
        String mediaId = args.optString("media_id", "").trim();
        VeloAiMedia.Item item = mediaId.isEmpty()
                ? VeloAiMedia.latest() : VeloAiMedia.get(mediaId);
        if (item == null) {
            return error("media " + mediaId + " not found; list stickers/GIFs first");
        }
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        String caption = args.optString("caption", "");
        if (r.isVeloAi()) {
            boolean done = appendItemToVeloChat(account, item, caption);
            return done ? ok("sent", true)
                    : error("could not put media " + item.id + " into the Velo-AI chat");
        }
        if (item.document instanceof TLRPC.TL_document) {
            final TLRPC.Document document = item.document;
            final long did = r.dialogId;
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            boolean done = runOnUiAndWait(() -> {
                try {
                    SendMessagesHelper.getInstance(account).sendSticker(document, null, did,
                            null, null, null, null, null, true, 0, 0, false, null,
                            null, 0, 0, null);
                } catch (Throwable t) {
                    failure.set(t);
                }
            }, 20);
            if (!done) {
                return error("send timed out");
            }
            if (failure.get() != null) {
                return error(failure.get().getMessage());
            }
        } else {
            // Local file only: go through Saved Messages + forward.
            int savedId = sendItemToSaved(account, item, caption);
            if (savedId == 0) {
                return error("could not upload media " + item.id);
            }
            TLRPC.TL_messages_forwardMessages req = new TLRPC.TL_messages_forwardMessages();
            req.from_peer = new TLRPC.TL_inputPeerEmpty();
            req.to_peer = r.inputPeer;
            req.id.add(savedId);
            req.random_id.add(Utilities.random.nextLong());
            req.drop_author = true;
            SyncResult result = sendSync(account, req, 30);
            if (result.error != null) {
                return error("could not send: " + result.error.text);
            }
            if (result.response instanceof TLRPC.Updates) {
                MessagesController.getInstance(account)
                        .processUpdates((TLRPC.Updates) result.response, false);
            }
        }
        JSONObject data = new JSONObject();
        data.put("sent", true);
        data.put("media_id", item.id);
        data.put("kind", sticker ? "sticker" : "gif");
        data.put("chat", r.title);
        return ok(data);
    }

    // ------------------------------------------------------------------
    // Tools: reactions / buttons / join
    // ------------------------------------------------------------------

    private static String reactToMessage(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("cannot react in the Velo-AI chat itself (it is local only)");
        }
        int messageId = args.optInt("message_id", 0);
        if (messageId == 0) {
            return error("message_id is missing");
        }
        String emoji = args.optString("emoji", "").trim();
        TLRPC.TL_messages_sendReaction req = new TLRPC.TL_messages_sendReaction();
        req.peer = r.inputPeer;
        req.msg_id = messageId;
        req.add_to_recent = true;
        if (!emoji.isEmpty()) {
            TLRPC.TL_reactionEmoji reaction = new TLRPC.TL_reactionEmoji();
            reaction.emoticon = emoji;
            req.reaction.add(reaction);
            req.flags |= 1; // reaction vector present; without it = clear my reactions
        }
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null) {
            return error("could not react: " + result.error.text);
        }
        if (result.response instanceof TLRPC.Updates) {
            processUpdatesAsync(account, (TLRPC.Updates) result.response);
        }
        JSONObject data = new JSONObject();
        data.put("reacted", true);
        data.put("chat", r.title);
        data.put("message_id", messageId);
        data.put("emoji", emoji);
        return ok(data);
    }

    private static String pressButton(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("buttons in the Velo-AI chat itself cannot be pressed (local only)");
        }
        int messageId = args.optInt("message_id", 0);
        if (messageId == 0) {
            return error("message_id is missing");
        }
        ArrayList<Integer> ids = new ArrayList<>();
        ids.add(messageId);
        ArrayList<TLRPC.Message> fetched = fetchMessages(account, r, ids);
        if (fetched.isEmpty()) {
            return error("message " + messageId + " not found in " + r.title);
        }
        TLRPC.Message message = fetched.get(0);
        if (message.reply_markup == null) {
            return error("that message has no buttons");
        }
        String wantedText = args.optString("button", "").trim();
        int wantedIndex = args.has("button_index") ? args.optInt("button_index", -1) : -1;
        int index = 0;
        if (message.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
            for (TL_keyboard.KeyboardInlineButtonRow row
                    : ((TLRPC.TL_replyInlineMarkup) message.reply_markup).rows) {
                for (TL_keyboard.KeyboardInlineButton button : row.buttons) {
                    boolean match = wantedIndex >= 0
                            ? index == wantedIndex
                            : !wantedText.isEmpty() && button.text != null
                                    && (button.text.equals(wantedText)
                                            || button.text.contains(wantedText));
                    index++;
                    if (!match) {
                        continue;
                    }
                    return pressInlineButton(account, r, messageId, button);
                }
            }
            return error("button not found; read the message to see its buttons");
        }
        if (message.reply_markup instanceof TLRPC.TL_replyKeyboardMarkup) {
            for (TL_keyboard.KeyboardButtonRow row
                    : ((TLRPC.TL_replyKeyboardMarkup) message.reply_markup).rows) {
                for (TL_keyboard.KeyboardButton button : row.buttons) {
                    boolean match = wantedIndex >= 0
                            ? index == wantedIndex
                            : !wantedText.isEmpty() && button.text != null
                                    && (button.text.equals(wantedText)
                                            || button.text.contains(wantedText));
                    index++;
                    if (!match || button.text == null) {
                        continue;
                    }
                    // Reply-keyboard button = send its text as a message.
                    JSONObject sendArgs = new JSONObject();
                    sendArgs.put("chat", String.valueOf(r.dialogId));
                    sendArgs.put("text", button.text);
                    String sent = sendMessage(sendArgs, account);
                    JSONObject data = new JSONObject(sent);
                    data.put("pressed", button.text);
                    return data.toString();
                }
            }
            return error("button not found; read the message to see its buttons");
        }
        return error("that message has no pressable buttons");
    }

    private static String pressInlineButton(int account, Resolved r, int messageId,
                                            TL_keyboard.KeyboardInlineButton button)
            throws Exception {
        String text = button.text == null ? "" : button.text;
        TL_keyboard.TL_inlineButtonTypeUrl url = TLKeyboardHelper.getType(
                button, TL_keyboard.TL_inlineButtonTypeUrl.class);
        if (url != null) {
            JSONObject data = new JSONObject();
            data.put("pressed", text);
            data.put("type", "url");
            data.put("url", url.url == null ? "" : url.url);
            data.put("note", "URL button: link returned, not opened");
            return ok(data);
        }
        TL_keyboard.TL_inlineButtonTypeWebView webView = TLKeyboardHelper.getType(
                button, TL_keyboard.TL_inlineButtonTypeWebView.class);
        if (webView != null) {
            JSONObject data = new JSONObject();
            data.put("pressed", text);
            data.put("type", "webview");
            data.put("url", webView.url == null ? "" : webView.url);
            data.put("note", "web-app button: link returned, not opened");
            return ok(data);
        }
        TL_keyboard.TL_inlineButtonTypeSwitchInline switchInline = TLKeyboardHelper.getType(
                button, TL_keyboard.TL_inlineButtonTypeSwitchInline.class);
        if (switchInline != null) {
            JSONObject data = new JSONObject();
            data.put("pressed", text);
            data.put("type", "switch_inline");
            data.put("query", switchInline.query == null ? "" : switchInline.query);
            return ok(data);
        }
        TL_keyboard.TL_inlineButtonTypeCallback callback = TLKeyboardHelper.getType(
                button, TL_keyboard.TL_inlineButtonTypeCallback.class);
        boolean game = TLKeyboardHelper.isType(button,
                TL_keyboard.TL_inlineButtonTypeGame.class);
        if (callback == null && !game) {
            return error("button \"" + text + "\" is not a pressable callback button");
        }
        if (callback != null && callback.requires_password) {
            return error("button \"" + text + "\" needs the 2FA password; the user must press it");
        }
        TLRPC.TL_messages_getBotCallbackAnswer req =
                new TLRPC.TL_messages_getBotCallbackAnswer();
        req.peer = r.inputPeer;
        req.msg_id = messageId;
        req.game = game;
        if (callback != null && callback.data != null) {
            req.flags |= 1; // data present
            req.data = callback.data;
        }
        SyncResult result = sendSync(account, req, 30);
        if (result.error != null) {
            return error("button press failed: " + result.error.text);
        }
        JSONObject data = new JSONObject();
        data.put("pressed", text);
        data.put("chat", r.title);
        if (result.response instanceof TLRPC.TL_messages_botCallbackAnswer) {
            TLRPC.TL_messages_botCallbackAnswer answer =
                    (TLRPC.TL_messages_botCallbackAnswer) result.response;
            if (answer.message != null && !answer.message.isEmpty()) {
                data.put("bot_answer", answer.message);
                data.put("alert", answer.alert);
            }
            if (answer.url != null && !answer.url.isEmpty()) {
                data.put("url", answer.url);
            }
        }
        data.put("note", "the bot may now edit its message or send a new one; "
                + "read_messages to see the result");
        return ok(data);
    }

    private static String joinChat(JSONObject args, int account) throws Exception {
        String chat = args.getString("chat").trim();
        String hash = inviteHash(chat);
        SyncResult result;
        String joinedTitle = "";
        if (hash != null) {
            TLRPC.TL_messages_importChatInvite req = new TLRPC.TL_messages_importChatInvite();
            req.hash = hash;
            result = sendSync(account, req, 30);
        } else {
            Resolved r = resolveChat(account, chat);
            if (r.chat == null) {
                return error("@" + chat.replace("@", "") + " is not a channel or group");
            }
            joinedTitle = r.title;
            if (!ChatObject.isChannel(r.chat)) {
                return error("basic groups cannot be joined by username; an invite link is needed");
            }
            TLRPC.TL_channels_joinChannel req = new TLRPC.TL_channels_joinChannel();
            req.channel = MessagesController.getInputChannel(r.chat);
            result = sendSync(account, req, 30);
        }
        if (result.error != null) {
            String text = result.error.text == null ? "" : result.error.text;
            if (text.contains("USER_ALREADY_PARTICIPANT")) {
                JSONObject data = new JSONObject();
                data.put("joined", true);
                data.put("already_member", true);
                data.put("chat", joinedTitle);
                return ok(data);
            }
            if (text.contains("INVITE_REQUEST_SENT")) {
                JSONObject data = new JSONObject();
                data.put("joined", false);
                data.put("request_sent", true);
                data.put("chat", joinedTitle);
                data.put("note", "join request sent; an admin must approve it");
                return ok(data);
            }
            return error("could not join: " + text);
        }
        JSONObject data = new JSONObject();
        if (result.response instanceof TLRPC.TL_chatInviteJoinResultOk) {
            TLRPC.Updates updates =
                    ((TLRPC.TL_chatInviteJoinResultOk) result.response).updates;
            if (updates != null) {
                processUpdatesAsync(account, updates);
                if (joinedTitle.isEmpty() && updates.chats != null
                        && !updates.chats.isEmpty()) {
                    joinedTitle = updates.chats.get(0).title;
                    data.put("chat_id", -updates.chats.get(0).id);
                }
            }
            data.put("joined", true);
        } else if (result.response instanceof TLRPC.TL_chatInviteJoinResultWebView) {
            data.put("joined", false);
            data.put("note", "this chat has a guard bot check; the user must open it and pass the check");
        } else {
            data.put("joined", true);
        }
        data.put("chat", joinedTitle);
        return ok(data);
    }

    /** Extracts an invite hash from a t.me/+hash or joinchat link, else null. */
    private static String inviteHash(String chat) {
        String c = chat.trim();
        String lower = c.toLowerCase(Locale.US);
        int joinchat = lower.indexOf("joinchat/");
        if (joinchat >= 0) {
            String hash = c.substring(joinchat + "joinchat/".length());
            return cleanHash(hash);
        }
        int plus = c.indexOf("/+");
        if (plus >= 0 && (lower.contains("t.me") || lower.contains("telegram."))) {
            return cleanHash(c.substring(plus + 2));
        }
        if (c.startsWith("+") && c.length() > 8) {
            return cleanHash(c.substring(1));
        }
        return null;
    }

    private static String cleanHash(String hash) {
        if (hash == null) {
            return null;
        }
        int cut = hash.length();
        for (int i = 0; i < hash.length(); i++) {
            char ch = hash.charAt(i);
            if (ch == '?' || ch == '/' || ch == '#' || ch == ' ') {
                cut = i;
                break;
            }
        }
        hash = hash.substring(0, cut);
        if (hash.isEmpty() || hash.matches("\\d+")) {
            return null;
        }
        return hash;
    }

    // ------------------------------------------------------------------
    // Tools: screenshot / edit / delete / leave
    // ------------------------------------------------------------------

    private static File captureScreenBlocking() {
        File pending = VeloAiController.getInstance().takePendingScreenshot();
        if (pending != null && pending.isFile()) {
            return pending;
        }
        final AtomicReference<File> captured = new AtomicReference<>();
        boolean done = runOnUiAndWait(
                () -> captured.set(VeloAiController.captureCurrentScreen()), 20);
        return done ? captured.get() : null;
    }

    private static String viewScreenshot(JSONObject args, int account) throws Exception {
        File shot = captureScreenBlocking();
        if (shot == null || !shot.isFile()) {
            return error("could not capture the screen (protected screen, or app window not open)");
        }
        VeloAiController.getInstance().queuePendingImage(shot);
        JSONObject data = new JSONObject();
        data.put("screenshot", true);
        data.put("note", "the screenshot image is attached below; look at it");
        if (args.has("send_to") && !args.optString("send_to", "").isEmpty()) {
            Resolved r = resolveChatOrCurrent(account, args.optString("send_to", ""));
            String sent = sendPhotoFile(account, r, shot, "");
            data.put("sent_to", r.title);
            data.put("send_result", new JSONObject(sent));
        }
        return ok(data);
    }

    private static String takeScreenshot(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        File shot = captureScreenBlocking();
        if (shot == null || !shot.isFile()) {
            return error("could not capture the screen (protected screen, or app window not open)");
        }
        return sendPhotoFile(account, r, shot, args.optString("caption", ""));
    }

    private static String sendPhotoFile(int account, Resolved r, File file,
                                        String caption) throws Exception {
        if (r.isVeloAi()) {
            boolean done = VeloAiDialog.appendLocalPhotoFile(account, file, caption, false);
            if (!done) {
                return error("could not put the screenshot into the Velo-AI chat");
            }
            JSONObject data = new JSONObject();
            data.put("sent", true);
            data.put("chat", "Velo-AI");
            return ok(data);
        }
        final String finalPath = file.getAbsolutePath();
        final long did = r.dialogId;
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        boolean done = runOnUiAndWait(() -> {
            try {
                SendMessagesHelper.prepareSendingPhoto(AccountInstance.getInstance(account),
                        finalPath, null, did, null, null, null,
                        caption == null ? "" : caption, null, null, null, 0, null, true, 0);
            } catch (Throwable t) {
                failure.set(t);
            }
        }, 20);
        if (!done) {
            return error("send timed out");
        }
        if (failure.get() != null) {
            return error(failure.get().getMessage());
        }
        JSONObject data = new JSONObject();
        data.put("sent", true);
        data.put("chat", r.title);
        return ok(data);
    }

    private static String editMessage(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("cannot edit messages in the Velo-AI chat itself");
        }
        int messageId = args.optInt("message_id", 0);
        if (messageId == 0) {
            return error("message_id is missing");
        }
        String text = args.optString("text", "");
        if (text.trim().isEmpty()) {
            return error("text is empty");
        }
        ParsedText parsed = parseEntities(account, text);
        TLRPC.TL_messages_editMessage req = new TLRPC.TL_messages_editMessage();
        req.peer = r.inputPeer;
        req.id = messageId;
        req.message = parsed.text;
        req.flags |= 2048; // message present (same as SendMessagesHelper)
        if (parsed.entities != null && !parsed.entities.isEmpty()) {
            req.entities = parsed.entities;
            req.flags |= 8; // entities present (same as SendMessagesHelper)
        }
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null) {
            return error("could not edit message: " + result.error.text);
        }
        if (result.response instanceof TLRPC.Updates) {
            processUpdatesAsync(account, (TLRPC.Updates) result.response);
        }
        JSONObject data = new JSONObject();
        data.put("edited", true);
        data.put("chat", r.title);
        data.put("message_id", messageId);
        return ok(data);
    }

    private static String deleteMessages(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("cannot delete messages in the Velo-AI chat itself");
        }
        ArrayList<Integer> list = idsFromArgs(args);
        if (list.isEmpty()) {
            return error("message_ids is empty");
        }
        boolean revoke = args.optBoolean("revoke", true);
        final long did = r.dialogId;
        final ArrayList<Integer> finalList = list;
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        boolean done = runOnUiAndWait(() -> {
            try {
                // Same call ChatActivity itself makes when the user deletes.
                // revoke=true: for everyone; revoke=false: only for the user
                // (channels/supergroups always delete for everyone).
                MessagesController.getInstance(account).deleteMessages(
                        finalList, null, null, did, 0, revoke, ChatActivity.MODE_DEFAULT);
            } catch (Throwable t) {
                failure.set(t);
            }
        }, 20);
        if (!done) {
            return error("delete timed out");
        }
        if (failure.get() != null) {
            return error(failure.get().getMessage());
        }
        JSONObject data = new JSONObject();
        data.put("deleted", list.size());
        data.put("chat", r.title);
        data.put("for_everyone", revoke || r.isChannel());
        return ok(data);
    }

    private static String deleteChatHistory(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("cannot delete the Velo-AI chat itself");
        }
        boolean revoke = args.optBoolean("revoke", false);
        final long did = r.dialogId;
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        boolean done = runOnUiAndWait(() -> {
            try {
                MessagesController.getInstance(account).deleteDialog(did, 1, revoke);
            } catch (Throwable t) {
                failure.set(t);
            }
        }, 20);
        if (!done) {
            return error("delete timed out");
        }
        if (failure.get() != null) {
            return error(failure.get().getMessage());
        }
        JSONObject data = new JSONObject();
        data.put("deleted", true);
        data.put("chat", r.title);
        data.put("for_everyone", revoke);
        return ok(data);
    }

    private static String leaveChat(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("cannot leave the Velo-AI chat itself");
        }
        if (r.chat == null || "user".equals(r.type) || "bot".equals(r.type)
                || "saved".equals(r.type)) {
            return error("cannot leave a private chat");
        }
        TLRPC.User self = MessagesController.getInstance(account)
                .getUser(UserConfig.getInstance(account).getClientUserId());
        if (self == null) {
            return error("own user is not loaded");
        }
        final long chatId = -r.dialogId;
        final TLRPC.User finalSelf = self;
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        boolean done = runOnUiAndWait(() -> {
            try {
                // Handles both sides: leaveChannel for channels, deleteChatUser
                // for groups — same call ProfileActivity makes to leave.
                MessagesController.getInstance(account)
                        .deleteParticipantFromChat(chatId, finalSelf);
            } catch (Throwable t) {
                failure.set(t);
            }
        }, 20);
        if (!done) {
            return error("leave timed out");
        }
        if (failure.get() != null) {
            return error(failure.get().getMessage());
        }
        JSONObject data = new JSONObject();
        data.put("left", true);
        data.put("chat", r.title);
        return ok(data);
    }
}
