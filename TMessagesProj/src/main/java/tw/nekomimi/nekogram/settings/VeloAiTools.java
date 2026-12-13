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
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.utils.PhotoUtilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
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
 * logout tool and never touches the Velo-AI chat itself.
 */
public class VeloAiTools {

    // ------------------------------------------------------------------
    // Tool definitions (OpenAI function-calling format)
    // ------------------------------------------------------------------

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
            tools.put(function("read_messages", "Read the last messages of a chat.",
                    obj(prop("chat", "string", "username without @, or numeric chat id. Omit (or use \"this chat\") to read the chat the user is currently in"),
                        prop("limit", "integer", "how many messages, default 20, max 50")),
                    arr()));
            tools.put(function("send_message", "Send a text message to a chat, user or bot.",
                    obj(prop("chat", "string", "username without @, or numeric chat id. Omit (or use \"this chat\") to send to the chat the user is currently in"),
                        prop("text", "string", "the exact message text (required)")),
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
            tools.put(function("get_current_chat", "The chat the user is currently in (the one they were looking at when they opened Velo-AI). Use it to resolve \"this chat\" / \"here\".",
                    obj(), arr()));
            tools.put(function("get_chat_info", "Details of a chat, user, group or channel.",
                    obj(prop("chat", "string", "username without @, or numeric chat id. Omit (or use \"this chat\") for the chat the user is currently in")),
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
                    obj(prop("chat", "string", "username without @, or numeric chat id. Omit (or use \"this chat\") for the chat the user is currently in")),
                    arr()));
            tools.put(function("forward_messages", "Forward messages from one chat to another (or inside the same chat). Works from channels and groups too.",
                    obj(prop("from_chat", "string", "source chat: username without @, or numeric chat id. Omit (or use \"this chat\") for the chat the user is currently in"),
                        prop("to_chat", "string", "destination chat: username without @, or numeric chat id. Omit (or use \"this chat\") to forward inside the current chat"),
                        propArray("message_ids", "message ids to forward in the source chat (required)"),
                        prop("drop_author", "boolean", "true to hide the original sender, false to keep it (default false)")),
                    arr("message_ids")));
            tools.put(function("send_photo", "Send a photo from a local file path.",
                    obj(prop("chat", "string", "username without @, or numeric chat id. Omit (or use \"this chat\") to send to the chat the user is currently in"),
                        prop("path", "string", "local file path of the image (required)"),
                        prop("caption", "string", "optional caption text")),
                    arr("path")));
            tools.put(function("send_file", "Send a file from a local file path (sent as a document).",
                    obj(prop("chat", "string", "username without @, or numeric chat id. Omit (or use \"this chat\") to send to the chat the user is currently in"),
                        prop("path", "string", "local file path (required)"),
                        prop("caption", "string", "optional caption text")),
                    arr("path")));
            tools.put(function("delete_messages", "Delete messages in a chat. Only on the user's explicit order.",
                    obj(prop("chat", "string", "username without @, or numeric chat id. Omit (or use \"this chat\") for the chat the user is currently in"),
                        propArray("message_ids", "message ids to delete (required)"),
                        prop("revoke", "boolean", "true to delete for everyone where allowed (default true)")),
                    arr("message_ids")));
            tools.put(function("delete_chat_history", "Delete all history of a chat (the chat itself stays). Only on the user's explicit order.",
                    obj(prop("chat", "string", "username without @, or numeric chat id. Omit (or use \"this chat\") for the chat the user is currently in"),
                        prop("revoke", "boolean", "true to delete for everyone where allowed (default false)")),
                    arr()));
            tools.put(function("leave_chat", "Leave a group, supergroup or channel. Only on the user's explicit order.",
                    obj(prop("chat", "string", "username without @, or numeric chat id. Omit (or use \"this chat\") to leave the chat the user is currently in")),
                    arr()));
            tools.put(function("take_screenshot", "Take a screenshot of the screen the user was looking at (captured when they tapped the bubble) and send it as a photo.",
                    obj(prop("chat", "string", "username without @, or numeric chat id. Omit (or use \"this chat\") to send to the chat the user is currently in")),
                    arr()));
            tools.put(function("edit_message", "Edit the text of a message the user sent (or a message they can edit).",
                    obj(prop("chat", "string", "username without @, or numeric chat id. Omit (or use \"this chat\") for the chat the user is currently in"),
                        prop("message_id", "integer", "id of the message to edit (required)"),
                        prop("text", "string", "the new message text (required)")),
                    arr("message_id", "text")));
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
                case "send_photo":
                    return sendPhoto(args, currentAccount);
                case "send_file":
                    return sendFile(args, currentAccount);
                case "delete_messages":
                    return deleteMessages(args, currentAccount);
                case "delete_chat_history":
                    return deleteChatHistory(args, currentAccount);
                case "leave_chat":
                    return leaveChat(args, currentAccount);
                case "take_screenshot":
                    return takeScreenshot(args, currentAccount);
                case "edit_message":
                    return editMessage(args, currentAccount);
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
        TLObject obj = MessagesController.getInstance(account).getUserOrChat(dialogId);
        if (obj instanceof TLRPC.User) {
            return userName((TLRPC.User) obj);
        } else if (obj instanceof TLRPC.Chat) {
            return ((TLRPC.Chat) obj).title;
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
    }

    private static Resolved resolveChat(int account, String chat) throws Exception {
        if (chat == null || chat.trim().isEmpty()) {
            throw new Exception("chat is empty");
        }
        chat = chat.trim();
        if (chat.startsWith("@")) {
            chat = chat.substring(1);
        }
        MessagesController controller = MessagesController.getInstance(account);
        Resolved r = new Resolved();
        if (chat.matches("-?\\d+")) {
            r.dialogId = Long.parseLong(chat);
            r.inputPeer = controller.getInputPeer(r.dialogId);
            if (r.inputPeer == null) {
                throw new Exception("chat " + chat + " is not in this account's cache; use its username instead");
            }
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
     * Resolves a chat argument, defaulting to the chat the user was in when
     * they opened Velo-AI. "this chat" / "here" / "current" / empty all mean
     * the current chat. Throws when no chat is open and none was named.
     */
    private static Resolved resolveChatOrCurrent(int account, String chat) throws Exception {
        String c = chat == null ? "" : chat.trim();
        if (c.isEmpty() || c.equalsIgnoreCase("this chat") || c.equalsIgnoreCase("here")
                || c.equalsIgnoreCase("current") || c.equalsIgnoreCase("current chat")
                || c.equalsIgnoreCase("this") || c.equalsIgnoreCase("same chat")) {
            long did = VeloAiController.getInstance().getCurrentChatDialogId();
            if (did == 0) {
                throw new Exception("no chat is currently open; ask the user which chat");
            }
            Resolved r = new Resolved();
            r.dialogId = did;
            r.inputPeer = MessagesController.getInstance(account).getInputPeer(did);
            if (r.inputPeer == null) {
                throw new Exception("the current chat is not available in this account");
            }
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

    /**
     * Parses markdown with the same helper the app uses for sending
     * (MediaDataController.getEntities): the ** / * / ` markers are stripped
     * from the text and the entity list is returned, so the text renders
     * bold/italic/code/links instead of showing raw markdown.
     */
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
        try {
            latch.await(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return result;
    }

    /** Runs code on the UI thread and waits (agent thread only; never call from the UI thread). */
    private static boolean runOnUiAndWait(Runnable r, int timeoutSeconds) {
        if (Looper.getMainLooper() == Looper.myLooper()) {
            r.run();
            return true;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                r.run();
            } finally {
                latch.countDown();
            }
        });
        try {
            return latch.await(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            return false;
        }
    }

    private static String messageText(TLRPC.Message m) {
        if (m == null) {
            return "";
        }
        return m.message == null ? "" : m.message;
    }

    private static JSONObject messageJson(TLRPC.Message m, HashMap<Long, TLRPC.User> users,
                                          HashMap<Long, TLRPC.Chat> chats) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", m.id);
        o.put("date", m.date);
        o.put("text", messageText(m));
        long fromId = 0;
        if (m.from_id instanceof TLRPC.TL_peerUser) {
            fromId = ((TLRPC.TL_peerUser) m.from_id).user_id;
        } else if (m.from_id instanceof TLRPC.TL_peerChannel) {
            fromId = -((TLRPC.TL_peerChannel) m.from_id).channel_id;
        }
        o.put("from_id", fromId);
        if (m.from_id instanceof TLRPC.TL_peerUser && users != null) {
            TLRPC.User u = users.get(fromId);
            o.put("from", u == null ? "" : userName(u));
        } else if (m.from_id instanceof TLRPC.TL_peerChannel && chats != null) {
            TLRPC.Chat c = chats.get(-fromId);
            o.put("from", c == null ? "" : c.title);
        }
        return o;
    }

    // ------------------------------------------------------------------
    // Tools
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
        ArrayList<TLRPC.Dialog> dialogs = MessagesController.getInstance(account).getDialogs(0);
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
        JSONArray list = new JSONArray();
        for (TLRPC.Message m : messages.messages) {
            list.put(messageJson(m, users, chats));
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
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        boolean done = runOnUiAndWait(() -> {
            try {
                SendMessagesHelper.getInstance(account).sendMessage(
                        text, r.dialogId, null, null, null, true,
                        null, null, null, true, 0, null, false);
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
        ArrayList<TLRPC.Dialog> dialogs = MessagesController.getInstance(account).getDialogs(0);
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
        return ok(data);
    }

    private static String getChatInfo(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        JSONObject data = new JSONObject();
        data.put("id", r.dialogId);
        data.put("title", r.title);
        data.put("type", r.type);
        if (r.user != null) {
            data.put("username", r.user.username == null ? "" : r.user.username);
            data.put("phone", r.user.phone == null ? "" : r.user.phone);
        }
        if (r.chat != null) {
            data.put("username", r.chat.username == null ? "" : r.chat.username);
            data.put("members", r.chat.participants_count);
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
        final AtomicReference<TLRPC.InputFile> uploaded = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        FileLoader.getInstance(account).uploadFile(temp.getAbsolutePath(), inputFile -> {
            uploaded.set(inputFile);
            latch.countDown();
        });
        try {
            latch.await(120, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        temp.delete();
        if (uploaded.get() == null) {
            return error("photo upload failed");
        }
        TLRPC.TL_photos_uploadProfilePhoto req = new TLRPC.TL_photos_uploadProfilePhoto();
        req.file = uploaded.get();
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
        MessagesController controller = MessagesController.getInstance(account);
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

    private static String getCurrentChat(int account) throws Exception {
        long did = VeloAiController.getInstance().getCurrentChatDialogId();
        if (did == 0) {
            return error("no chat is currently open");
        }
        JSONObject data = new JSONObject();
        data.put("id", did);
        data.put("title", VeloAiController.getInstance().getCurrentChatTitle());
        data.put("type", VeloAiController.getInstance().getCurrentChatType());
        return ok(data);
    }

    private static String forwardMessages(JSONObject args, int account) throws Exception {
        Resolved from = resolveChatOrCurrent(account, args.optString("from_chat", ""));
        Resolved to = resolveChatOrCurrent(account, args.optString("to_chat", ""));
        if (from.dialogId == VeloAiDialog.VELO_AI_USER_ID) {
            return error("cannot forward from the Velo-AI chat itself (its messages only exist on this phone)");
        }
        JSONArray ids = args.optJSONArray("message_ids");
        if (ids == null || ids.length() == 0) {
            return error("message_ids is empty");
        }
        TLRPC.TL_messages_forwardMessages req = new TLRPC.TL_messages_forwardMessages();
        req.from_peer = from.inputPeer;
        req.to_peer = to.inputPeer;
        for (int i = 0; i < ids.length(); i++) {
            int id = ids.optInt(i, 0);
            if (id == 0) {
                continue;
            }
            req.id.add(id);
            req.random_id.add(Utilities.random.nextLong());
        }
        if (req.id.isEmpty()) {
            return error("message_ids is empty");
        }
        req.drop_author = args.optBoolean("drop_author", false);
        SyncResult result = sendSync(account, req, 30);
        if (result.error != null) {
            return error("could not forward: " + result.error.text);
        }
        JSONObject data = new JSONObject();
        data.put("forwarded", req.id.size());
        data.put("from", from.title);
        data.put("to", to.title);
        return ok(data);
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
        ParsedText caption = parseEntities(account, args.optString("caption", ""));
        final String finalPath = file.getAbsolutePath();
        final String finalCaption = caption.text;
        final ArrayList<TLRPC.MessageEntity> finalEntities = caption.entities;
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

    private static String deleteMessages(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.dialogId == VeloAiDialog.VELO_AI_USER_ID) {
            return error("cannot delete messages in the Velo-AI chat itself");
        }
        JSONArray ids = args.optJSONArray("message_ids");
        if (ids == null || ids.length() == 0) {
            return error("message_ids is empty");
        }
        ArrayList<Integer> list = new ArrayList<>();
        for (int i = 0; i < ids.length(); i++) {
            int id = ids.optInt(i, 0);
            if (id != 0) {
                list.add(id);
            }
        }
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
        return ok(data);
    }

    private static String deleteChatHistory(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.dialogId == VeloAiDialog.VELO_AI_USER_ID) {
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
        return ok(data);
    }

    private static String leaveChat(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if ("user".equals(r.type) || "bot".equals(r.type)) {
            return error("cannot leave a private chat");
        }
        if (r.dialogId == VeloAiDialog.VELO_AI_USER_ID) {
            return error("cannot leave the Velo-AI chat itself");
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

    private static String takeScreenshot(JSONObject args, int account) throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        File shot = VeloAiController.getInstance().takePendingScreenshot();
        if (shot == null || !shot.isFile()) {
            // No screenshot from the bubble tap: capture whatever is on screen
            // right now instead.
            final AtomicReference<File> captured = new AtomicReference<>();
            boolean done = runOnUiAndWait(
                    () -> captured.set(VeloAiController.captureCurrentScreen()), 20);
            if (done) {
                shot = captured.get();
            }
        }
        if (shot == null || !shot.isFile()) {
            return error("could not capture the screen (the current screen may be protected, or the app window is not open)");
        }
        final String finalPath = shot.getAbsolutePath();
        final long did = r.dialogId;
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        boolean done = runOnUiAndWait(() -> {
            try {
                SendMessagesHelper.prepareSendingPhoto(AccountInstance.getInstance(account),
                        finalPath, null, did, null, null, null,
                        "", null, null, null, 0, null, true, 0);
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
        JSONObject data = new JSONObject();
        data.put("edited", true);
        data.put("chat", r.title);
        data.put("message_id", messageId);
        return ok(data);
    }
}
