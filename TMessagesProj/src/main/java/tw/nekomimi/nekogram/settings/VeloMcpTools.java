package tw.nekomimi.nekogram.settings;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.List;
import java.util.Locale;

/**
 * MCP tool surface (velo26): every tool the laptop agent can call over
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
 */
public class VeloMcpTools {

    private static final String CHAT =
            "target chat, REQUIRED and explicit: exact username without @ "
                    + "(e.g. \"somechannel\") or numeric dialog id "
                    + "(e.g. -1001234567890 or 123456789), or \"saved\" for "
                    + "Saved Messages. Empty values and \"this chat\"/\"here\"/"
                    + "\"current\" are refused: the server never guesses a target.";
    private static final String ACCOUNT =
            "optional logged-in account index (from list_accounts); "
                    + "default is the currently selected account";

    // ------------------------------------------------------------------
    // Tool definitions for tools/list (MCP format)
    // ------------------------------------------------------------------

    public static JSONArray definitions() {
        JSONArray tools = new JSONArray();
        try {
            tools.put(def("list_accounts",
                    "List all logged-in accounts: index, phone, name, and which one is current. Read-only.",
                    props(), req()));
            tools.put(def("current_account",
                    "The currently selected account (index, phone, name, id). Read-only.",
                    props(), req()));
            tools.put(def("switch_account",
                    "Switch the app to another logged-in account by index (from list_accounts) or exact phone (digits, no + or spaces). Verified by the app before success is reported.",
                    props(prop("account", "integer", ACCOUNT),
                            prop("phone", "string", "phone number with country code, no + and no spaces")),
                    req()));
            tools.put(def("list_chats",
                    "List dialogs (chats) of an account, newest first: id, title, type (user/bot/group/supergroup/channel/monoforum), unread counts, pinned, folder_id, last_message_date. folder_id filters by chat folder (0=all chats; get folder ids from manage_folders). unread_only=true keeps only chats with unread messages/mentions. Paginate with offset. Read-only.",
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
                    props(prop("chat", "string", CHAT)),
                    req("chat")));
            tools.put(def("get_members",
                    "List members of a group/supergroup/channel straight from Telegram: user_id, name, username, role (owner/admin/member/member (you)/restricted), bot/premium/verified flags. filter: admins (default), recent, bots, search (needs query). Paginate with offset+limit (max 200). If Telegram hides the list for non-members, the verbatim server error is returned; names are never invented. Read-only.",
                    props(prop("chat", "string", CHAT),
                            prop("filter", "string", "\"admins\" (default), \"recent\", \"bots\" or \"search\""),
                            prop("query", "string", "search text, required for filter=search"),
                            prop("limit", "integer", "how many, default 100, max 200"),
                            prop("offset", "integer", "pagination offset, default 0")),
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
                            prop("text", "string", "the new message text (required)")),
                    req("chat", "message_id", "text")));
            tools.put(def("delete_messages",
                    "DESTRUCTIVE: delete messages in an explicitly named chat. Requires confirm=true in the call, otherwise refused. revoke=true (default) deletes for everyone where Telegram allows; false deletes only locally/for the user. Server response is verified and reported honestly (verified flag).",
                    props(prop("chat", "string", CHAT),
                            propArray("message_ids", "message ids to delete (required)"),
                            prop("revoke", "boolean", "true to delete for everyone where allowed (default true)"),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this destructive call")),
                    req("chat", "message_ids", "confirm")));
            tools.put(def("delete_chat_history",
                    "DESTRUCTIVE: delete the whole history of an explicitly named chat (the chat itself stays). Requires confirm=true. revoke=true also deletes for everyone where allowed.",
                    props(prop("chat", "string", CHAT),
                            prop("revoke", "boolean", "true to delete for everyone where allowed (default false)"),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this destructive call")),
                    req("chat", "confirm")));
            tools.put(def("leave_chat",
                    "DESTRUCTIVE: leave an explicitly named group/supergroup/channel. Requires confirm=true. Membership loss is verified with the server before success is reported.",
                    props(prop("chat", "string", CHAT),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this destructive call")),
                    req("chat", "confirm")));
            tools.put(def("set_dialog_pin",
                    "Pin or unpin an explicitly named chat in the chat list (pinned=true/false). Resulting dialog state is verified and reported back (verified flag).",
                    props(prop("chat", "string", CHAT),
                            prop("pinned", "boolean", "true to pin, false to unpin")),
                    req("chat", "pinned")));
            tools.put(def("set_dialog_mute",
                    "Mute (forever) or unmute notifications for an explicitly named chat (muted=true/false). Verified via the local mute state before success is reported.",
                    props(prop("chat", "string", CHAT),
                            prop("muted", "boolean", "true to mute forever, false to unmute")),
                    req("chat", "muted")));
            tools.put(def("set_dialog_archive",
                    "Archive an explicitly named chat (move to the Archived folder) or unarchive it (archived=true/false). Verified by folder membership before success is reported.",
                    props(prop("chat", "string", CHAT),
                            prop("archived", "boolean", "true to archive, false to unarchive")),
                    req("chat", "archived")));
            tools.put(def("block_user",
                    "DESTRUCTIVE: block a user in a private chat (explicit username/dialog id). Requires confirm=true. Post-call block state is reported honestly (verified flag).",
                    props(prop("chat", "string", CHAT),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this destructive call")),
                    req("chat", "confirm")));
            tools.put(def("unblock_user",
                    "Unblock a user in a private chat (explicit username/dialog id). Requires confirm=true. Post-call block state is reported honestly (verified flag).",
                    props(prop("chat", "string", CHAT),
                            prop("confirm", "boolean", "MUST be true: explicit confirmation for this destructive call")),
                    req("chat", "confirm")));
            tools.put(def("mark_read",
                    "Mark one explicitly named chat as read. The chat must be named (exact username or dialog id); there is no current-chat fallback over MCP.",
                    props(prop("chat", "string", CHAT)),
                    req("chat")));
            tools.put(def("react",
                    "Add or remove an emoji reaction on a message in an explicitly named chat (channel posts included). Empty emoji string removes your reaction.",
                    props(prop("chat", "string", CHAT),
                            prop("message_id", "integer", "message id (required)"),
                            prop("emoji", "string", "reaction emoji, e.g. a heart; empty string removes (required)")),
                    req("chat", "message_id", "emoji")));
            tools.put(def("press_button",
                    "Press an inline button of a bot message in an explicitly named chat. Returns the bot's answer/alert and what changed (edited message / new messages). URL and web-app buttons are NOT opened: result has pressed=false and the url.",
                    props(prop("chat", "string", CHAT),
                            prop("message_id", "integer", "message id carrying the buttons (required)"),
                            prop("button", "string", "button text to press"),
                            prop("button_index", "integer", "button index (0-based, reading order) when text is not given")),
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
                    "Send a file to an EXPLICITLY named chat as a document. Provide either path (on the phone) or data_base64 with file_name. Server-verified: returns message_id. Optional caption. No default target exists.",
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
                    props(prop("limit", "integer", "how many, default 12, max 24")),
                    req()));
            tools.put(def("list_saved_gifs",
                    "List saved GIFs of the account. Each item has a media_id; preview images are returned to the caller as image content blocks in the same order. Send one with send_gif{media_id}. Read-only.",
                    props(prop("limit", "integer", "how many, default 12, max 24")),
                    req()));
            tools.put(def("search_gifs",
                    "Search GIFs by query. Each result has a media_id; preview images are returned to the caller as image content blocks in the same order. Send one with send_gif{media_id}. Read-only.",
                    props(prop("query", "string", "search text (required)"),
                            prop("limit", "integer", "how many, default 12, max 24")),
                    req("query")));
            tools.put(def("send_sticker",
                    "Send a sticker by media_id (from list_recent_stickers or search results) to an EXPLICITLY named chat. Server-verified for Telegram documents. No default target exists.",
                    props(prop("chat", "string", CHAT),
                            prop("media_id", "string", "media_id like \"m3\" (required)"),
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
                            prop("direct", "boolean", "true for a channel direct message (monoforum)"),
                            prop("sender", "string", "with direct=true: sender to reply to (managers only)"),
                            prop("allow_paid_stars", "boolean", "true only with explicit consent to pay stars"),
                            prop("account", "integer", ACCOUNT)),
                    req("chat", "media_id")));
            tools.put(def("take_screenshot",
                    "Capture a FRESH screenshot of the phone screen and return the image ONLY to this MCP caller as an image content block. It is NEVER sent to any Telegram chat and has no send target parameter at all. With chat (exact username or dialog id) that chat is opened on screen first, then captured; without chat the current screen is captured as-is. Fails with a clear error on protected/secret screens.",
                    props(prop("chat", "string", "optional chat to open on screen before capturing: exact username or dialog id")),
                    req()));
            tools.put(def("start_bot",
                    "Start (activate) a bot by its exact username, with an optional deep-link start_param. Server-verified.",
                    props(prop("username", "string", "bot username without @ (required)"),
                            prop("start_param", "string", "optional deep-link parameter")),
                    req("username")));
            tools.put(def("join_chat",
                    "Join a public channel/group by exact username, or by invite link (https://t.me/+...). Membership is verified with the server before joined=true is reported; a false claim is never returned.",
                    props(prop("chat", "string", "username without @, or invite link (required)")),
                    req("chat")));
            tools.put(def("search_messages",
                    "Search message text across all chats (omit chat) or inside one explicitly named chat. Returns matching messages with chat ids.",
                    props(prop("query", "string", "text to find (required)"),
                            prop("chat", "string", "optional exact username or dialog id; omit for a global search")),
                    req("query")));
            tools.put(def("search_chats",
                    "Search only the user's own dialogs by name/username (local). For new public channels/groups/bots use global_search. Read-only.",
                    props(prop("query", "string", "name or username to find (required)")),
                    req("query")));
            tools.put(def("global_search",
                    "Search ALL of Telegram (public channels, groups, bots, users) by name/username. Results include dialog_id (usable directly in read_messages/chat_info/open_chat), type, username, subscriber/member count and joined flag. Workflow: global_search -> chat_info/read_messages on a result -> paginate with before_id. Read-only.",
                    props(prop("query", "string", "name or username to find (required)"),
                            prop("limit", "integer", "how many results, default 20, max 50"),
                            prop("broadcasts", "boolean", "true to return only channels"),
                            prop("bots", "boolean", "true to return only bots")),
                    req("query")));
            tools.put(def("open_chat",
                    "Open one explicitly named chat on the phone screen (make it visible for screenshots and UI control). Read-only apart from navigation. The chat must be named exactly.",
                    props(prop("chat", "string", CHAT)),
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
                            prop("chat", "string", "exact username or dialog id, needed for add/remove")),
                    req("action")));
            tools.put(def("dump_screen",
                    "FULL UI CONTROL: dump every visible element of the current screen — text, content description, class, bounds [left,top,right,bottom] in screen pixels, clickable/long_clickable/scrollable/editable/enabled/selected/checked flags, and window index — including dialogs, popup menus and bottom sheets when separate-window reading works. If separate windows cannot be read on this device the result says so explicitly (all_windows_readable=false) instead of silently returning only the main window. Elements carry index i for tap/long_press. Read-only.",
                    props(prop("max_elements", "integer", "max elements to return, default 140, max 250")),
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
                return errorResult("tool name is missing");
            }
            int account = resolveAccount(args);

            // Screenshot: image goes ONLY to this caller. This path has no
            // Telegram-send code at all (captureScreenshotOnly only captures).
            if ("take_screenshot".equals(name)) {
                return screenshotResult(account, args);
            }

            String internal = internalName(name);
            if (internal == null) {
                return errorResult("unknown tool: " + name
                        + " (call tools/list for the full list)");
            }

            String safetyError = checkSafety(name, args, account);
            if (safetyError != null) {
                return errorResult(safetyError);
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
                    return errorResult(decodeError);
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

            String resultJson = runInternal(internal, args, account);
            return resultToMcp(resultJson);
        } catch (Exception e) {
            return errorResult(e.getMessage() == null ? "tool call failed"
                    : e.getMessage());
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
            } catch (Exception ignored) {
            }
            return out;
        }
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
                return explicitTargetError(name, args, "chat", account);
            default:
                return null;
        }
    }

    // ------------------------------------------------------------------
    // Special paths: screenshot, set_profile, base64 uploads
    // ------------------------------------------------------------------

    private static JSONObject screenshotResult(int account, JSONObject args)
            throws Exception {
        String chat = args.optString("chat", "");
        File shot = VeloAiTools.captureScreenshotOnly(account, chat);
        if (shot == null || !shot.isFile()) {
            return errorResult("could not capture the screen (protected "
                    + "screen, navigation failed, or app window not open). "
                    + "Nothing was sent anywhere.");
        }
        byte[] bytes = readAll(shot);
        JSONObject text = new JSONObject();
        text.put("ok", true);
        text.put("screenshot", true);
        text.put("bytes", bytes.length);
        text.put("delivered_to", "MCP caller only");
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
                return errorResult("set_profile photo: " + decodeError);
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
            if (args.optString("path", "").trim().isEmpty()) {
                return "no file given: provide path (on the phone) or "
                        + "data_base64 with file_name";
            }
            return null;
        }
        String raw = args.optString("data_base64", "")
                .replaceAll("\\s", "");
        byte[] bytes;
        try {
            bytes = Base64.decode(raw, Base64.NO_WRAP);
        } catch (IllegalArgumentException e) {
            return "data_base64 is not valid base64: " + e.getMessage();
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
            ok = new JSONObject(resultJson).optBoolean("ok", false);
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
        try {
            JSONObject text = new JSONObject();
            text.put("ok", false);
            text.put("error", message == null ? "failed" : message);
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
