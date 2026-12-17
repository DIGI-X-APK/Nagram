package tw.nekomimi.nekogram.settings;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.media.MediaMetadataRetriever;
import android.os.Looper;
import android.webkit.MimeTypeMap;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.utils.PhotoUtilities;
import org.telegram.messenger.utils.tlutils.TLKeyboardHelper;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.time.LocalDate;
import java.time.Period;
import java.util.HashMap;
import java.util.HashSet;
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
 *
 * velo24 (part 2): global search (search_global), open_chat + visible-work
 * navigation before actions, read_messages pagination (before_id) down to
 * the first message, channel direct messages (monoforum), complete
 * profiles (birthday, personal channel, monoforum, ...), fresh-only
 * screenshots, honest previews, and server-verified sends/forwards/join/
 * delete/leave/mark_read (verified:false where only dispatch is possible).
 * Paid-stars sends never spend stars without allow_paid_stars consent.
 */
public class VeloAiTools {

    // ------------------------------------------------------------------
    // velo26 MCP strict mode: set by the MCP server on its worker thread
    // for the duration of one tool call. In this mode there is NO
    // "current chat" fallback in resolveChatOrCurrent, and destructive
    // tools require confirm=true in the arguments. The in-app agent does
    // not set this flag and keeps its previous behaviour.
    // ------------------------------------------------------------------

    private static final ThreadLocal<Boolean> MCP_MODE = new ThreadLocal<>();

    public static void setMcpMode(boolean on) {
        if (on) {
            MCP_MODE.set(Boolean.TRUE);
        } else {
            MCP_MODE.remove();
        }
    }

    public static boolean isMcpMode() {
        return Boolean.TRUE.equals(MCP_MODE.get());
    }

    /** Error text used when a destructive MCP call lacks confirm=true. */
    private static String confirmRequiredError(String tool) {
        return tool + " refused: confirm=true is required for this "
                + "destructive action. Retry with confirm=true only when "
                + "the user explicitly ordered this exact action.";
    }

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
            tools.put(function("list_accounts", "All logged-in accounts: index, phone, name, which one is current, used (true for Used Accounts; used_only=true filters to them).",
                    obj(prop("used_only", "boolean", "true for only Used Accounts")), arr()));
            tools.put(function("switch_account", "Switch to another logged-in account.",
                    obj(prop("account", "integer", "account index number from list_accounts"),
                        prop("phone", "string", "phone number with country code, no + and no spaces")),
                    arr()));
            tools.put(function("list_dialogs", "Recent chats of the current account, newest first. folder_id filters by chat folder (0 = all chats; folder ids come from manage_folders list). unread_only=true returns only chats with unread messages. offset paginates.",
                    obj(prop("limit", "integer", "how many chats, default 30, max 100"),
                        prop("folder_id", "integer", "chat folder id, default 0 (all chats)"),
                        prop("unread_only", "boolean", "true to return only chats with unread messages/mentions"),
                        prop("offset", "integer", "pagination offset into the dialog list, default 0")),
                    arr()));
            tools.put(function("read_messages", "Read messages of a chat (newest first), including media kind, reply-to, inline buttons, links and reactions. Pagination: pass before_id = oldest_id from the previous page to read older messages; repeat until has_more is false to reach the first message of the chat. Works for public channels you have not joined. With direct=true on a channel, reads its direct-messages (monoforum) thread instead; sender (username or id) selects one sender's thread when you manage the channel.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("limit", "integer", "how many messages, default 20, max 100"),
                        prop("before_id", "integer", "optional: only messages older than this message id (use oldest_id of the previous page)"),
                        prop("direct", "boolean", "true to read a channel's direct messages (monoforum) instead of its posts"),
                        prop("sender", "string", "optional, with direct=true: username or id of one sender (channel managers only)")),
                    arr()));
            tools.put(function("send_message", "Send a text message to a chat, user or bot. Server-verified: returns message_id. With direct=true on a channel, sends a direct message (monoforum) to the channel; sender (username or id) replies to one sender when you manage the channel. If the chat charges paid stars, sending fails unless allow_paid_stars=true (only with the user's explicit consent).",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("text", "string", "the exact message text (required)"),
                        prop("reply_to", "integer", "optional message id to reply to"),
                        prop("direct", "boolean", "true to send a direct message to a channel (monoforum) instead of posting"),
                        prop("sender", "string", "optional, with direct=true: username or id of the sender to reply to (channel managers only)"),
                        prop("allow_paid_stars", "boolean", "true only if the user explicitly agreed to pay the paid-stars price")),
                    arr("text")));
            tools.put(function("open_chat", "Open a chat on screen so the user sees it (and screenshots show it). Accepts a username, numeric dialog id (including a monoforum direct-messages id), or a t.me link (t.me/<channel>?direct opens direct messages). With direct=true on a channel, opens its direct-messages (monoforum) screen. When the show-agent-work setting is off nothing is opened and the result says so (opened=false).",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("direct", "boolean", "true to open a channel's direct messages (monoforum) screen"),
                        prop("sender", "string", "optional, with direct=true: sender thread (channel managers only)")),
                    arr()));
            tools.put(function("start_bot", "Start (activate) a bot.",
                    obj(prop("username", "string", "bot username without @ (required)"),
                        prop("start_param", "string", "optional deep-link parameter")),
                    arr("username")));
            tools.put(function("search_messages", "Search messages by text, in all chats or in one chat.",
                    obj(prop("query", "string", "text to find (required)"),
                        prop("chat", "string", "optional username or numeric chat id; omit for global search, or use \"this chat\" for the chat the user is currently in")),
                    arr("query")));
            tools.put(function("search_chats", "Find chats by name or username among the user's own dialogs (local only). For finding new/public channels, groups and bots use search_global.",
                    obj(prop("query", "string", "name or username to find (required)")),
                    arr("query")));
            tools.put(function("search_global", "Search ALL of Telegram (public channels, groups, bots, users) by name/username, not only joined chats. Results include dialog_id (usable directly in read_messages/get_chat_info/open_chat), type, username, members, joined flag. Research workflow: search_global -> get_chat_info/read_messages on a result -> paginate with before_id.",
                    obj(prop("query", "string", "name or username to find (required)"),
                        prop("limit", "integer", "how many results, default 20, max 50"),
                        prop("broadcasts", "boolean", "true to return only channels"),
                        prop("bots", "boolean", "true to return only bots")),
                    arr("query")));
            tools.put(function("get_me", "The current account's own profile: name, username, phone, id.",
                    obj(), arr()));
            tools.put(function("get_current_chat", "The chat the user is currently in (or was last in). Use it to resolve \"this chat\" / \"here\".",
                    obj(), arr()));
            tools.put(function("get_chat_info", "Complete info about a user, bot, group or channel: names, usernames, bio, birthday, personal channel, phone if visible, premium/verified/scam/fake, bot or not, mutual contact, last seen, common groups, description, member count, linked discussion group, and for channels direct_messages (monoforum) availability and price.",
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
                        prop("drop_author", "boolean", "true to hide the original sender, false to keep it (default false)"),
                        prop("hide_caption", "boolean", "true to hide media captions (default false)"),
                        prop("direct", "boolean", "true to forward into a channel's direct messages (monoforum)"),
                        prop("sender", "string", "optional, with direct=true: sender thread (channel managers only)"),
                        prop("allow_paid_stars", "boolean", "true only with the user's explicit consent to pay stars")),
                    arr("message_ids")));
            tools.put(function("forward_media", "Forward a registered media item (photo/GIF/sticker/file the user sent here, or from sticker/GIF lists) to a chat, via Saved Messages.",
                    obj(prop("media_id", "string", "media_id like \"m3\" (required); omit to use the latest media"),
                        prop("to_chat", "string", "destination chat: " + CHAT_ARG),
                        prop("drop_author", "boolean", "true to hide the sender name, false to keep it (default false)"),
                        prop("caption", "string", "optional caption"),
                        prop("hide_caption", "boolean", "true to send without caption"),
                        prop("direct", "boolean", "true to forward into a channel's direct messages (monoforum)"),
                        prop("sender", "string", "optional, with direct=true: sender thread (channel managers only)"),
                        prop("allow_paid_stars", "boolean", "true only with the user's explicit consent to pay stars")),
                    arr()));
            tools.put(function("send_photo", "Send a photo from a local file path. Server-verified: returns message_id. direct/sender/allow_paid_stars work as in send_message.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("path", "string", "local file path of the image (required)"),
                        prop("caption", "string", "optional caption text"),
                        prop("direct", "boolean", "true to send to a channel's direct messages (monoforum)"),
                        prop("sender", "string", "optional, with direct=true: sender to reply to (channel managers only)"),
                        prop("allow_paid_stars", "boolean", "true only with the user's explicit consent to pay stars")),
                    arr("path")));
            tools.put(function("send_file", "Send a file from a local file path (sent as a document). Server-verified: returns message_id. direct/sender/allow_paid_stars work as in send_message.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("path", "string", "local file path (required)"),
                        prop("caption", "string", "optional caption text"),
                        prop("direct", "boolean", "true to send to a channel's direct messages (monoforum)"),
                        prop("sender", "string", "optional, with direct=true: sender to reply to (channel managers only)"),
                        prop("allow_paid_stars", "boolean", "true only with the user's explicit consent to pay stars")),
                    arr("path")));
            tools.put(function("list_recent_stickers", "List recent stickers; previews are shown to you as images in order.",
                    obj(prop("limit", "integer", "how many, default 12, max 24")),
                    arr()));
            tools.put(function("list_sticker_packs", "List the account's installed sticker packs in pack order. Each pack: title, short_name, count, and its stickers in pack order with stable media_id (doc<document_id>), alt emoji and pack_index — so 'the first sticker of pack X' is stickers[0] of that pack, deterministically. Optionally pass pack (title or short_name) to get only that pack, or limit_packs.",
                    obj(prop("pack", "string", "optional pack title or short_name to return only that pack"),
                        prop("limit_packs", "integer", "max packs to return, default 20, max 100"),
                        prop("limit_stickers", "integer", "max stickers per pack, default 50, max 200")),
                    arr()));
            tools.put(function("list_saved_gifs", "List saved GIFs; previews are shown to you as images in order.",
                    obj(prop("limit", "integer", "how many, default 12, max 24")),
                    arr()));
            tools.put(function("search_gifs", "Search GIFs by query; previews are shown to you as images in order.",
                    obj(prop("query", "string", "search text (required)"),
                        prop("limit", "integer", "how many, default 12, max 24")),
                    arr("query")));
            tools.put(function("send_sticker", "Send a sticker by media_id (from list_recent_stickers or media the user sent). Server-verified when the sticker is a Telegram document. direct/sender/allow_paid_stars work as in send_message.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("media_id", "string", "media_id like \"m3\" (required)"),
                        prop("direct", "boolean", "true to send to a channel's direct messages (monoforum)"),
                        prop("sender", "string", "optional, with direct=true: sender to reply to (channel managers only)"),
                        prop("allow_paid_stars", "boolean", "true only with the user's explicit consent to pay stars")),
                    arr("media_id")));
            tools.put(function("send_gif", "Send a GIF by media_id (from list_saved_gifs/search_gifs or media the user sent). Server-verified when the GIF is a Telegram document. direct/sender/allow_paid_stars work as in send_message.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("media_id", "string", "media_id like \"m3\" (required)"),
                        prop("caption", "string", "optional caption text"),
                        prop("direct", "boolean", "true to send to a channel's direct messages (monoforum)"),
                        prop("sender", "string", "optional, with direct=true: sender to reply to (channel managers only)"),
                        prop("allow_paid_stars", "boolean", "true only with the user's explicit consent to pay stars")),
                    arr("media_id")));
            tools.put(function("get_allowed_reactions", "Read-only: which reactions are actually allowed in a chat (mode all|some|none, allowed_reactions with premium/inactive flags, custom_emoji_allowed, paid_reactions_available). Call BEFORE react_to_message. With message_id also returns current_reactions (paid included), chosen_by_me and can_react. direct=true for a channel's direct messages.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("message_id", "integer", "optional: also report this message's current reactions and can_react"),
                        prop("direct", "boolean", "true for a channel's direct messages (monoforum)")),
                    arr("chat")));
            tools.put(function("react_to_message", "React to a message (channel posts too), validated against get_allowed_reactions before sending (not-allowed fails with reaction_not_allowed, nothing sent). Exactly one of emoji / custom_emoji_id / paid_stars_count. action add (default; merges with your existing reactions), remove (only that one), clear (default when emoji=\"\"). Paid stars need allow_paid_stars=true consent. Verified by re-fetching the message.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("message_id", "integer", "message id (required)"),
                        prop("emoji", "string", "reaction emoji like \"❤️\"; empty string clears your reactions"),
                        prop("custom_emoji_id", "string", "custom emoji document id as a string"),
                        prop("action", "string", "add|remove|clear"),
                        prop("direct", "boolean", "true for a channel's direct messages (monoforum)"),
                        prop("big", "boolean", "true for the big reaction animation (add only)"),
                        prop("paid_stars_count", "integer", "stars to spend on a paid reaction (requires allow_paid_stars=true)"),
                        prop("allow_paid_stars", "boolean", "true only with the user's explicit consent to spend stars")),
                    arr("message_id")));
            tools.put(function("press_button", "Press an inline button of a bot message. Returns the bot's answer/alert and what changed (edited message / new messages). URL and web-app buttons are NOT opened: result has pressed=false and the url.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("message_id", "integer", "message id with the buttons (required)"),
                        prop("button", "string", "button text to press"),
                        prop("button_index", "integer", "button index (0-based, in reading order) if text is not given")),
                    arr("message_id")));
            tools.put(function("join_chat", "Join a public channel/group by username, or join by invite link.",
                    obj(prop("chat", "string", "username without @, or invite link like https://t.me/+AbCdEf (required)")),
                    arr("chat")));
            tools.put(function("view_screenshot", "Capture a FRESH screenshot of the screen right now and look at it yourself (the image is shown to you). With chat, opens that chat first, then captures it. Screenshots are NEVER sent to any Telegram chat (velo26 safety lock).",
                    obj(prop("chat", "string", "optional chat to open before capturing: " + CHAT_ARG)),
                    arr()));
            tools.put(function("take_screenshot", "Capture a FRESH screenshot of the screen and look at it yourself; it is also shown in this Velo-AI chat. It is NEVER sent to any Telegram chat (velo26 safety lock). With open_chat, opens that chat first, then captures it.",
                    obj(prop("caption", "string", "optional caption text for the Velo-AI chat copy"),
                        prop("open_chat", "string", "optional chat to open before capturing: " + CHAT_ARG)),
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
            tools.put(function("get_members", "List members/admins of a group, supergroup or channel directly from Telegram (works without joining when Telegram allows it). filter: admins (default), recent, bots, search (with query). Returns names, usernames and roles exactly as the server returned them; if Telegram hides the list, the error says so honestly.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("filter", "string", "\"admins\" (default), \"recent\", \"bots\" or \"search\""),
                        prop("query", "string", "search text for filter=search"),
                        prop("limit", "integer", "how many, default 100, max 200"),
                        prop("offset", "integer", "pagination offset, default 0")),
                    arr()));
            tools.put(function("dump_screen", "FULL UI CONTROL: dump the visible elements of the current screen (text, description, class, bounds, clickable/editable/scrollable) with indexes. Use before tap/long_press to see exactly what is on screen, including menus, dialogs and profile pages. Combine with view_screenshot to also SEE the screen.",
                    obj(prop("max_elements", "integer", "max elements to return, default 140, max 250")),
                    arr()));
            tools.put(function("tap", "FULL UI CONTROL: tap a UI element by its visible text/content description (e.g. \"Members\", a chat title, a menu item), by index from dump_screen, or by screen x,y. Works on ANY screen: chat header/profile, menus, tabs, buttons, list rows. Returns the verified new screen. Destructive buttons (delete/logout/pay/leave/block) refuse unless allow_destructive=true, which you may set ONLY when the user explicitly ordered that exact action.",
                    obj(prop("text", "string", "visible text or content description to tap"),
                        prop("index", "integer", "element index i from dump_screen"),
                        prop("x", "integer", "screen x coordinate"),
                        prop("y", "integer", "screen y coordinate"),
                        prop("allow_destructive", "boolean", "true ONLY if the user explicitly ordered this destructive tap")),
                    arr()));
            tools.put(function("long_press", "FULL UI CONTROL: long-press a UI element by text, dump_screen index, or x,y (opens context menus, message menus, etc.). Returns the verified new screen. Same destructive guard as tap.",
                    obj(prop("text", "string", "visible text or content description"),
                        prop("index", "integer", "element index i from dump_screen"),
                        prop("x", "integer", "screen x coordinate"),
                        prop("y", "integer", "screen y coordinate"),
                        prop("allow_destructive", "boolean", "true ONLY if the user explicitly ordered this destructive action")),
                    arr()));
            tools.put(function("swipe", "FULL UI CONTROL: swipe/scroll the current screen. Give direction up/down/left/right (up = scroll content down, like a finger swipe up) or x1,y1,x2,y2. Returns the verified new screen.",
                    obj(prop("direction", "string", "\"up\", \"down\", \"left\" or \"right\""),
                        prop("x1", "integer", "start x"), prop("y1", "integer", "start y"),
                        prop("x2", "integer", "end x"), prop("y2", "integer", "end y"),
                        prop("duration_ms", "integer", "swipe duration, default 350")),
                    arr()));
            tools.put(function("press_back", "FULL UI CONTROL: press Back (dismisses menu/dialog, else goes to the previous screen). Returns the verified new screen.",
                    obj(), arr()));
            tools.put(function("type_text", "FULL UI CONTROL: type text into the focused input field (search box, message field, any form). Tap the field first if needed. clear_first=true replaces existing text.",
                    obj(prop("text", "string", "text to type (required)"),
                        prop("clear_first", "boolean", "true to replace the field content")),
                    arr("text")));
            tools.put(function("wait_screen", "FULL UI CONTROL: wait until text appears on screen (or the screen changes, when no text), up to timeout_ms. Returns found + the screen.",
                    obj(prop("text", "string", "text to wait for"),
                        prop("timeout_ms", "integer", "default 5000, max 20000")),
                    arr()));
            tools.put(function("leave_chat", "Leave a group, supergroup or channel. Only on the user's explicit order.",
                    obj(prop("chat", "string", CHAT_ARG)),
                    arr()));
            tools.put(function("set_dialog_pin", "Pin or unpin a chat (dialog) in the chat list. Server state is verified before success is reported.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("pinned", "boolean", "true to pin, false to unpin (required)")),
                    arr("pinned")));
            tools.put(function("set_dialog_mute", "Mute or unmute notifications for a chat forever. Server state is verified before success is reported.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("muted", "boolean", "true to mute forever, false to unmute (required)")),
                    arr("muted")));
            tools.put(function("set_dialog_archive", "Archive a chat (move to Archived) or unarchive it back to the main list. Verified before success is reported.",
                    obj(prop("chat", "string", CHAT_ARG),
                        prop("archived", "boolean", "true to archive, false to unarchive (required)")),
                    arr("archived")));
            tools.put(function("block_user", "Block a user (private chats only). Only on the user's explicit order.",
                    obj(prop("chat", "string", CHAT_ARG)),
                    arr()));
            tools.put(function("unblock_user", "Unblock a user (private chats only).",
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
                    return listAccounts(args);
                case "switch_account":
                    return switchAccount(args);
                case "list_dialogs":
                    return listDialogs(args, currentAccount);
                case "read_messages":
                    return readMessages(args, currentAccount);
                case "send_message":
                    return sendMessage(args, currentAccount);
                case "open_chat":
                    return openChat(args, currentAccount);
                case "start_bot":
                    return startBot(args, currentAccount);
                case "search_messages":
                    return searchMessages(args, currentAccount);
                case "search_chats":
                    return searchChats(args, currentAccount);
                case "search_global":
                    return searchGlobal(args, currentAccount);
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
                case "list_sticker_packs":
                    return listStickerPacks(args, currentAccount);
                case "list_saved_gifs":
                    return listSavedGifs(args, currentAccount);
                case "search_gifs":
                    return searchGifs(args, currentAccount);
                case "send_sticker":
                    return sendStickerOrGif(args, currentAccount, true);
                case "send_gif":
                    return sendStickerOrGif(args, currentAccount, false);
                case "get_allowed_reactions":
                    return getAllowedReactions(args, currentAccount);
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
                case "get_members":
                    return getMembers(args, currentAccount);
                case "dump_screen":
                    return dumpScreenTool(args);
                case "tap":
                    return tapTool(args, false);
                case "long_press":
                    return tapTool(args, true);
                case "swipe":
                    return swipeTool(args);
                case "press_back":
                    return ok(VeloAiUi.pressBack());
                case "type_text":
                    return ok(VeloAiUi.typeText(args.getString("text"),
                            args.optBoolean("clear_first", false)));
                case "wait_screen":
                    return ok(VeloAiUi.waitFor(args.optString("text", ""),
                            args.optInt("timeout_ms", 5000)));
                case "leave_chat":
                    return leaveChat(args, currentAccount);
                case "set_dialog_pin":
                    return setDialogPin(args, currentAccount);
                case "set_dialog_mute":
                    return setDialogMute(args, currentAccount);
                case "set_dialog_archive":
                    return setDialogArchive(args, currentAccount);
                case "block_user":
                    return blockUser(args, currentAccount, true);
                case "unblock_user":
                    return blockUser(args, currentAccount, false);
                default:
                    return error("unknown tool: " + name);
            }
        } catch (DialogsNotReadyException e) {
            return error(e.getMessage(), "dialogs_loading");
        } catch (InterruptedException e) {
            // Stop/deadline interrupt: restore the flag so the agent's
            // next wait/check aborts promptly instead of running on.
            Thread.currentThread().interrupt();
            return error(INTERRUPTED_ERROR, "interrupted");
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
        return error(message, null);
    }

    /**
     * velo36: structured errors everywhere — {ok:false, error, code}.
     * When no explicit code is given one is derived from the message so
     * no path returns a bare error string shape again (the MCP layer
     * used to surface some of these without a code at all).
     */
    private static String error(String message, String code) {
        try {
            JSONObject data = new JSONObject();
            data.put("ok", false);
            data.put("error", message == null ? "failed" : message);
            data.put("code", code == null || code.isEmpty()
                    ? deriveErrorCode(message) : code);
            return data.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"failed\",\"code\":\"internal_error\"}";
        }
    }

    private static String deriveErrorCode(String message) {
        String m = message == null ? "" : message.toLowerCase(Locale.US);
        if (m.contains("confirm=true") || m.contains("refused")
                || m.contains("explicit")) {
            return "safety_refused";
        }
        if (m.contains("not visible") || m.contains("not found")
                || m.contains("no such") || m.contains("does not exist")) {
            return "not_found";
        }
        if (m.contains("is empty") || m.contains("is missing")
                || m.contains("is required") || m.contains("unknown tool")
                || m.contains("not logged in") || m.contains("invalid")) {
            return "invalid_arguments";
        }
        if (m.contains("timed out") || m.contains("timeout")) {
            return "timeout";
        }
        if (m.contains("media queue is busy")) {
            return "media_busy";
        }
        if (m.contains("no recent") || m.contains("no saved")
                || m.contains("no gifs found") || m.contains("no stickers")) {
            return "empty";
        }
        if (m.contains("not enabled") || m.contains("not open")
                || m.contains("show-agent-work")) {
            return "unavailable";
        }
        return "telegram_error";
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
            if (chat != null && chat.monoforum) {
                return "monoforum";
            }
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
        // velo24 direct messages (monoforum): dialogId/inputPeer already
        // point at the monoforum chat when direct is true; monoForumPeerId
        // is the sender dialog a channel manager is replying to (0 = none).
        boolean direct;
        // velo36: set when the chat argument itself asked for direct
        // messages (t.me/<channel>?direct deep link).
        boolean directRequested;
        long monoForumPeerId;
        TLRPC.InputPeer monoForumPeerInput;
        long sourceChannelId;
        String sourceTitle = "";
        long paidStars;
        boolean monoCanManage;

        boolean isVeloAi() {
            return VeloAiDialog.isVeloAiDialog(dialogId);
        }

        boolean isChannel() {
            return chat != null && ChatObject.isChannel(chat);
        }
    }

    // ------------------------------------------------------------------
    // velo36: dialog-id normalization (monoforum-safe).
    //
    // A channel's monoforum (direct messages) dialog id is
    // -(10^12 + channel_id) — exactly the same shape as the telegram-tt
    // encoding of the channel itself. The old normalization added 10^12
    // to every id below -10^12, mangling the monoforum id handed out by
    // chat_info (-1073768912121) into a nonexistent chat
    // (-73768912121). Normalization must therefore check what the id
    // actually is on this account: a known monoforum chat (or a channel
    // whose linked_monoforum_id matches) is preserved verbatim; only an
    // id that is NOT a monoforum is treated as the tt/Bot-API form.
    // Decisions are cached per account+id.
    // ------------------------------------------------------------------
    private static final java.util.concurrent.ConcurrentHashMap<String, Long>
            NORMALIZED_ID_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    public static boolean isMonoforumDialogIdShape(long dialogId) {
        return dialogId < -1000000000000L;
    }

    public static long normalizeDialogId(int account, long dialogId) {
        if (!isMonoforumDialogIdShape(dialogId)) {
            return dialogId;
        }
        String key = account + ":" + dialogId;
        Long cached = NORMALIZED_ID_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        long result = dialogId + 1000000000000L;
        try {
            MessagesController controller =
                    MessagesController.getInstance(account);
            TLRPC.Chat mono = controller.getChat(-dialogId);
            if (mono != null && mono.monoforum) {
                result = dialogId;
            } else {
                long channelId = -(dialogId + 1000000000000L);
                TLRPC.Chat channel = controller.getChat(channelId);
                if (channel != null
                        && channel.linked_monoforum_id == -dialogId) {
                    result = dialogId;
                } else if (channel == null && mono == null) {
                    // Cold cache: ask storage, then the server, whether
                    // a monoforum chat with this exact id exists.
                    try {
                        TLRPC.Chat stored = MessagesStorage
                                .getInstance(account).getChat(-dialogId);
                        if (stored != null && stored.monoforum) {
                            result = dialogId;
                        }
                    } catch (Throwable ignored) {
                    }
                    if (result != dialogId) {
                        TLObject peer = ensurePeer(account, dialogId);
                        if (peer instanceof TLRPC.Chat
                                && ((TLRPC.Chat) peer).monoforum) {
                            result = dialogId;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        NORMALIZED_ID_CACHE.put(key, result);
        return result;
    }

    /** True when this dialog id is a channel monoforum on the account. */
    public static boolean isMonoforumDialog(int account, long dialogId) {
        if (!isMonoforumDialogIdShape(dialogId)) {
            return false;
        }
        try {
            TLRPC.Chat chat = MessagesController.getInstance(account)
                    .getChat(-dialogId);
            if (chat != null) {
                return chat.monoforum;
            }
        } catch (Throwable ignored) {
        }
        return normalizeDialogId(account, dialogId) == dialogId;
    }

    /**
     * velo36: t.me deep links as chat arguments. Recognises
     * https://t.me/<username>, t.me/<username>?direct (channel direct
     * messages), tg://resolve?domain=<username>&direct, and returns
     * {username, direct?1:0}; null when the argument is not a link.
     * Invite links (t.me/+...) are NOT usernames and return null so
     * join_chat keeps handling them.
     */
    private static String[] parseDeepLink(String chat) {
        if (chat == null) {
            return null;
        }
        String value = chat.trim();
        String lower = value.toLowerCase(Locale.US);
        boolean direct = lower.contains("?direct")
                || lower.contains("&direct")
                || lower.contains("direct=1")
                || lower.contains("direct=true");
        String username = null;
        if (lower.startsWith("tg://resolve")) {
            int at = lower.indexOf("domain=");
            if (at >= 0) {
                String rest = value.substring(at + 7);
                int end = rest.length();
                for (int i = 0; i < rest.length(); i++) {
                    char c = rest.charAt(i);
                    if (c == '&' || c == '?' || c == '/' || c == '#') {
                        end = i;
                        break;
                    }
                }
                username = rest.substring(0, end);
            }
        } else {
            String rest = null;
            if (lower.startsWith("https://t.me/")) {
                rest = value.substring(13);
            } else if (lower.startsWith("http://t.me/")) {
                rest = value.substring(12);
            } else if (lower.startsWith("t.me/")) {
                rest = value.substring(5);
            } else if (lower.startsWith("https://telegram.me/")) {
                rest = value.substring(20);
            }
            if (rest != null) {
                int end = rest.length();
                for (int i = 0; i < rest.length(); i++) {
                    char c = rest.charAt(i);
                    if (c == '/' || c == '?' || c == '#' || c == '&') {
                        end = i;
                        break;
                    }
                }
                username = rest.substring(0, end);
            }
        }
        if (username == null || username.isEmpty()
                || username.startsWith("+")
                || username.equalsIgnoreCase("joinchat")
                || username.equalsIgnoreCase("addstickers")
                || !username.matches("[A-Za-z0-9_]{3,}")) {
            return null;
        }
        return new String[]{username, direct ? "1" : "0"};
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
        // velo36: t.me/<username>[?direct] deep links.
        boolean directRequested = false;
        String[] deepLink = parseDeepLink(chat);
        if (deepLink != null) {
            chat = deepLink[0];
            directRequested = "1".equals(deepLink[1]);
        }
        MessagesController controller = MessagesController.getInstance(account);
        Resolved r = new Resolved();
        r.directRequested = directRequested;
        if (chat.matches("-?\\d+")) {
            // velo36: monoforum ids (-(10^12+channel_id)) are preserved;
            // only non-monoforum tt/Bot-API forms are normalized.
            r.dialogId = normalizeDialogId(account, Long.parseLong(chat));
            if (VeloAiDialog.isVeloAiDialog(r.dialogId)) {
                r.title = "Velo-AI";
                r.type = "bot";
                r.user = VeloAiDialog.ensureVeloAiUser(account);
                return r;
            }
            if (controller.getUserOrChat(r.dialogId) == null) {
                // velo30: not every account keeps all peers in memory.
                // Load this one from the account's own database or the
                // server instead of refusing the chat.
                ensurePeer(account, r.dialogId);
            }
            if (controller.getUserOrChat(r.dialogId) == null
                    && isMonoforumDialogIdShape(r.dialogId)) {
                // Monoforum chat not cached: derive it from its channel
                // (monoforum id = 10^12 + channel_id) via getFullChannel.
                long channelId = -(r.dialogId + 1000000000000L);
                ensurePeer(account, -channelId);
                TLRPC.Chat channel = controller.getChat(channelId);
                if (channel != null) {
                    MonoInfo info = monoInfo(account, channel, true);
                    if (info.monoChat != null
                            && info.monoId == -r.dialogId) {
                        NORMALIZED_ID_CACHE.put(
                                account + ":" + r.dialogId, r.dialogId);
                    }
                }
            }
            if (controller.getUserOrChat(r.dialogId) == null) {
                throw new Exception("chat " + chat + " is not visible to this account");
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
            r.directRequested = directRequested;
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
            r.directRequested = directRequested;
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
        // users/chats may carry extra objects (linked chats, participants):
        // match the resolved peer id, never assume index 0 is the target.
        if (resolved.peer instanceof TLRPC.TL_peerUser) {
            long userId = ((TLRPC.TL_peerUser) resolved.peer).user_id;
            for (TLRPC.User u : resolved.users) {
                if (u.id == userId) {
                    r.user = u;
                    break;
                }
            }
            TLRPC.TL_inputPeerUser peer = new TLRPC.TL_inputPeerUser();
            peer.user_id = userId;
            peer.access_hash = r.user == null ? 0 : r.user.access_hash;
            r.inputPeer = peer;
            if (r.user != null) {
                r.type = r.user.bot ? "bot" : "user";
                r.title = userName(r.user);
            }
        } else if (resolved.peer instanceof TLRPC.TL_peerChannel) {
            long channelId = ((TLRPC.TL_peerChannel) resolved.peer).channel_id;
            for (TLRPC.Chat c : resolved.chats) {
                if (c.id == channelId) {
                    r.chat = c;
                    break;
                }
            }
            TLRPC.TL_inputPeerChannel peer = new TLRPC.TL_inputPeerChannel();
            peer.channel_id = channelId;
            peer.access_hash = r.chat == null ? 0 : r.chat.access_hash;
            r.inputPeer = peer;
            if (r.chat != null) {
                r.type = r.chat.megagroup ? "supergroup" : "channel";
                r.title = r.chat.title;
            }
        } else if (resolved.peer instanceof TLRPC.TL_peerChat) {
            long chatId = ((TLRPC.TL_peerChat) resolved.peer).chat_id;
            for (TLRPC.Chat c : resolved.chats) {
                if (c.id == chatId) {
                    r.chat = c;
                    break;
                }
            }
            TLRPC.TL_inputPeerChat peer = new TLRPC.TL_inputPeerChat();
            peer.chat_id = chatId;
            r.inputPeer = peer;
            if (r.chat != null) {
                r.type = "group";
                r.title = r.chat.title;
            }
        } else {
            throw new Exception("username @" + chat + " is not a user or chat");
        }
        r.directRequested = directRequested;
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
            r.type = r.chat.monoforum ? "monoforum"
                    : ChatObject.isChannel(r.chat)
                            ? (r.chat.megagroup ? "supergroup" : "channel") : "group";
            r.title = r.chat.title;
        }
    }

    // ------------------------------------------------------------------
    // velo30: per-account on-demand loading for the web bridge.
    //
    // The old read path only saw MessagesController's in-memory dialogs,
    // which are filled for the account the phone UI has selected. That is
    // why every other account looked empty in the browser while sends
    // still worked. These helpers load one account's dialogs from its own
    // local database the first time the web asks, and resolve peers /
    // messages from storage or the network instead of "current screen
    // memory". Nothing here touches the phone UI, and no account is
    // switched.
    // ------------------------------------------------------------------

    // velo32: one in-flight dialog load per account, shared by every
    // parallel caller. The load itself runs on a background thread, so
    // a slow first load for one account never blocks commands for other
    // accounts; callers wait only a bounded time for the shared load.
    private static final java.util.concurrent.ConcurrentHashMap<String,
            java.util.concurrent.CompletableFuture<Void>>
            WEB_DIALOGS_LOADING = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Integer, Long>
            WEB_DIALOGS_NETWORK_TRIED = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ExecutorService DIALOG_LOAD_POOL =
            java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "VeloDialogLoad");
                t.setDaemon(true);
                return t;
            });

    /**
     * Loads this account's dialog list into memory if it is not there
     * yet. Returns true when dialogs are present afterwards.
     *
     * velo36 root-cause fix: the old version waited at most 4000 ms for
     * a load that itself waits up to 6 s (storage) + 9 s (network), so
     * the FIRST list_chats/search_chats on a cold non-selected account
     * always timed out at ~4 s and reported an empty list with ok:true
     * (while get_dialogs_page, a direct server call, saw the chats,
     * including the 777000 service chat). Now the caller waits for the
     * shared load to actually finish (bounded, polling so a fast load
     * returns fast), the load is keyed per account+folder, and
     * {@link #dialogsForTool} falls back to the server page when local
     * state is still empty \u2014 never a false empty.
     */
    public static boolean ensureDialogsLoaded(int account, int folderId) {
        try {
            MessagesController controller = MessagesController.getInstance(account);
            if (!controller.getDialogs(folderId).isEmpty()) {
                return true;
            }
            String loadKey = account + ":" + folderId;
            java.util.concurrent.CompletableFuture<Void> mine =
                    new java.util.concurrent.CompletableFuture<>();
            java.util.concurrent.CompletableFuture<Void> existing =
                    WEB_DIALOGS_LOADING.putIfAbsent(loadKey, mine);
            java.util.concurrent.CompletableFuture<Void> load =
                    existing != null ? existing : mine;
            if (existing == null) {
                DIALOG_LOAD_POOL.execute(() -> {
                    try {
                        ApplicationLoader.ensureAccountLoaded(account);
                        MessagesStorage.getInstance(account).getDialogs(
                                folderId, 0, 100, folderId == 0);
                        waitForDialogs(controller, folderId, 6000);
                        if (controller.getDialogs(folderId).isEmpty()) {
                            Long tried = WEB_DIALOGS_NETWORK_TRIED.get(account);
                            if (tried == null
                                    || System.currentTimeMillis() - tried > 60000) {
                                WEB_DIALOGS_NETWORK_TRIED.put(account,
                                        System.currentTimeMillis());
                                controller.loadDialogs(folderId, 0, 100, false);
                                waitForDialogs(controller, folderId, 9000);
                            }
                        }
                    } catch (Throwable e) {
                        FileLog.e(e);
                    } finally {
                        WEB_DIALOGS_LOADING.remove(loadKey, mine);
                        mine.complete(null);
                    }
                });
            }
            long deadline = System.currentTimeMillis() + 16000;
            while (System.currentTimeMillis() < deadline) {
                if (!controller.getDialogs(folderId).isEmpty()) {
                    return true;
                }
                if (load.isDone()) {
                    break;
                }
                try {
                    load.get(200, TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException ignored) {
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Throwable ignored) {
                    break;
                }
            }
            return !controller.getDialogs(folderId).isEmpty();
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /** True while a dialog load for this account+folder is in flight. */
    public static boolean dialogsLoading(int account, int folderId) {
        java.util.concurrent.CompletableFuture<Void> load =
                WEB_DIALOGS_LOADING.get(account + ":" + folderId);
        return load != null && !load.isDone();
    }

    /**
     * The one dialog source list_chats and search_chats share (velo36):
     * local dialogs after a proper load wait; if local state is still
     * empty, the same server page get_dialogs_page uses
     * (messages.getDialogs), so both tools agree \u2014 including the
     * Telegram service chat 777000 \u2014 and a cold account never
     * reports a false empty. Throws DialogsNotReadyException only when
     * neither source can answer yet.
     */
    private static ArrayList<TLRPC.Dialog> dialogsForTool(
            int account, int folderId) throws Exception {
        boolean ready = ensureDialogsLoaded(account, folderId);
        ArrayList<TLRPC.Dialog> local = new ArrayList<>(
                MessagesController.getInstance(account).getDialogs(folderId));
        // velo37: the virtual Velo-AI dialog (4242424242) lives in the
        // local dialog list but is not a Telegram chat; list_chats /
        // search_chats must not report it (get_dialogs_page, a server
        // page, never contains it). Filter once here, the shared
        // source, so both tools agree.
        for (int i = local.size() - 1; i >= 0; i--) {
            TLRPC.Dialog d = local.get(i);
            if (d == null || VeloAiDialog.isVeloAiDialog(d.id)) {
                local.remove(i);
            }
        }
        if (ready && !local.isEmpty()) {
            return local;
        }
        TLRPC.TL_messages_getDialogs req = new TLRPC.TL_messages_getDialogs();
        req.folder_id = folderId;
        req.offset_date = 0;
        req.offset_id = 0;
        req.offset_peer = new TLRPC.TL_inputPeerEmpty();
        req.limit = 100;
        req.hash = 0;
        if (folderId != 0) {
            req.flags |= 2; // folder_id present (FLAG_1)
        }
        SyncResult result = sendSync(account, req, 25);
        if (result.error == null
                && result.response instanceof TLRPC.messages_Dialogs) {
            TLRPC.messages_Dialogs page =
                    (TLRPC.messages_Dialogs) result.response;
            MessagesController controller =
                    MessagesController.getInstance(account);
            controller.putUsers(page.users, false);
            controller.putChats(page.chats, false);
            ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>();
            for (TLRPC.Dialog dialog : page.dialogs) {
                DialogObject.initDialog(dialog);
                if (dialog.id == 0 && dialog.peer != null) {
                    dialog.id = DialogObject.getPeerDialogId(dialog.peer);
                }
                if (dialog.id != 0
                        && !VeloAiDialog.isVeloAiDialog(dialog.id)) {
                    dialogs.add(dialog);
                }
            }
            return dialogs;
        }
        if (!local.isEmpty()) {
            return local;
        }
        throw new DialogsNotReadyException(
                "dialogs for account " + account + " are still loading"
                        + (result.error != null
                                ? " (server: " + result.error.text + ")"
                                : "")
                        + "; retry in a few seconds");
    }

    /** Marker so execute() can return code=dialogs_loading. */
    private static class DialogsNotReadyException extends Exception {
        DialogsNotReadyException(String message) {
            super(message);
        }
    }

    private static void waitForDialogs(MessagesController controller,
                                        int folderId, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (!controller.getDialogs(folderId).isEmpty()) {
                    return;
                }
                Thread.sleep(60);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Makes one peer (user/chat/channel) available in this account's
     * controller: memory, then the local database, then the network.
     * Returns null only when the account really cannot see that peer.
     */
    // velo32: parallel avatar/media requests for the same peer share
    // one storage/network resolution instead of stampeding Telegram.
    private static final java.util.concurrent.ConcurrentHashMap<String,
            java.util.concurrent.CompletableFuture<TLObject>>
            PEER_LOADING = new java.util.concurrent.ConcurrentHashMap<>();

    public static TLObject ensurePeer(int account, long dialogId) {
        if (dialogId == 0) {
            return null;
        }
        try {
            TLObject cached = MessagesController.getInstance(account)
                    .getUserOrChat(dialogId);
            if (cached != null) {
                return cached;
            }
        } catch (Throwable ignored) {
        }
        String key = account + ":" + dialogId;
        java.util.concurrent.CompletableFuture<TLObject> mine =
                new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<TLObject> existing =
                PEER_LOADING.putIfAbsent(key, mine);
        if (existing != null) {
            try {
                return existing.get(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Throwable e) {
                return null;
            }
        }
        try {
            TLObject result = ensurePeerInternal(account, dialogId);
            mine.complete(result);
            return result;
        } finally {
            PEER_LOADING.remove(key, mine);
            if (!mine.isDone()) {
                mine.complete(null);
            }
        }
    }

    private static TLObject ensurePeerInternal(int account, long dialogId) {
        if (dialogId == 0) {
            return null;
        }
        try {
            MessagesController controller = MessagesController.getInstance(account);
            TLObject object = controller.getUserOrChat(dialogId);
            if (object != null) {
                return object;
            }
            MessagesStorage storage = MessagesStorage.getInstance(account);
            try {
                if (dialogId > 0) {
                    TLRPC.User user = storage.getUserSync(dialogId);
                    if (user != null) {
                        ArrayList<TLRPC.User> users = new ArrayList<>();
                        users.add(user);
                        controller.putUsers(users, true);
                    }
                } else {
                    TLRPC.Chat chat = storage.getChat(-dialogId);
                    if (chat != null) {
                        ArrayList<TLRPC.Chat> chats = new ArrayList<>();
                        chats.add(chat);
                        controller.putChats(chats, true);
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            object = controller.getUserOrChat(dialogId);
            if (object != null) {
                return object;
            }
            if (dialogId < 0) {
                TLRPC.TL_messages_getChats request =
                        new TLRPC.TL_messages_getChats();
                request.id.add(-dialogId);
                SyncResult result = sendSync(account, request, 20);
                if (result.error == null
                        && result.response instanceof TLRPC.messages_Chats) {
                    TLRPC.messages_Chats chats =
                            (TLRPC.messages_Chats) result.response;
                    if (chats.chats != null && !chats.chats.isEmpty()) {
                        controller.putChats(chats.chats, false);
                        storage.putUsersAndChats(
                                new ArrayList<TLRPC.User>(),
                                new ArrayList<TLRPC.Chat>(chats.chats),
                                true, true);
                    }
                }
            } else {
                // velo31: bots and users were never fetched from the
                // network here, so bot chats whose peer was not on the
                // phone's screen memory could not resolve their media.
                TLRPC.TL_users_getUsers request =
                        new TLRPC.TL_users_getUsers();
                TLRPC.TL_inputUser input = new TLRPC.TL_inputUser();
                input.user_id = dialogId;
                input.access_hash = 0;
                request.id.add(input);
                SyncResult result = sendSync(account, request, 20);
                if (result.error == null && result.response != null) {
                    ArrayList<TLRPC.User> users = null;
                    if (result.response instanceof org.telegram.tgnet.Vector) {
                        users = new ArrayList<>();
                        for (Object item
                                : ((org.telegram.tgnet.Vector<?>) result.response).objects) {
                            if (item instanceof TLRPC.User) {
                                users.add((TLRPC.User) item);
                            }
                        }
                    }
                    if (users != null && !users.isEmpty()) {
                        controller.putUsers(users, false);
                        storage.putUsersAndChats(users,
                                new ArrayList<TLRPC.Chat>(), true, true);
                    }
                }
            }
            return controller.getUserOrChat(dialogId);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /**
     * Returns a message for media serving: local DB first, then the
     * network (messages.getMessages / channels.getMessages). Media files
     * fetched by the web page are often in channels whose message rows
     * were never written by the phone UI, which used to produce 404s.
     */
    public static TLRPC.Message loadMessageForWeb(int account, long dialogId,
                                                   int messageId) {
        try {
            TLRPC.Message local = MessagesStorage.getInstance(account)
                    .getMessage(dialogId, messageId);
            if (local != null) {
                return local;
            }
            ensurePeer(account, dialogId);
            MessagesController controller = MessagesController.getInstance(account);
            if (dialogId < 0) {
                TLRPC.Chat chat = controller.getChat(-dialogId);
                if (chat != null && ChatObject.isChannel(chat)) {
                    TLRPC.TL_channels_getMessages request =
                            new TLRPC.TL_channels_getMessages();
                    TLRPC.TL_inputChannel channel = new TLRPC.TL_inputChannel();
                    channel.channel_id = chat.id;
                    channel.access_hash = chat.access_hash;
                    request.channel = channel;
                    request.id.add(messageId);
                    TLRPC.Message message = messageFromResult(account,
                            sendSync(account, request, 20), messageId);
                    if (message != null) {
                        return message;
                    }
                }
            }
            TLRPC.TL_messages_getMessages request =
                    new TLRPC.TL_messages_getMessages();
            request.id.add(messageId);
            TLRPC.Message message = messageFromResult(account,
                    sendSync(account, request, 20), messageId);
            if (message != null) {
                return message;
            }
            // velo31: bots and private chats sometimes refuse getMessages
            // without a peer context; reading the history at this exact id
            // resolves the peer and returns the message with its media.
            TLRPC.InputPeer peer = controller.getInputPeer(dialogId);
            if (peer != null) {
                TLRPC.TL_messages_getHistory history =
                        new TLRPC.TL_messages_getHistory();
                history.peer = peer;
                history.offset_id = messageId + 1;
                history.limit = 1;
                return messageFromResult(account,
                        sendSync(account, history, 20), messageId);
            }
            return null;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    private static TLRPC.Message messageFromResult(int account,
                                                   SyncResult result,
                                                   int messageId) {
        if (result.error != null
                || !(result.response instanceof TLRPC.messages_Messages)) {
            return null;
        }
        TLRPC.messages_Messages messages =
                (TLRPC.messages_Messages) result.response;
        MessagesController controller = MessagesController.getInstance(account);
        try {
            if (messages.users != null && !messages.users.isEmpty()) {
                controller.putUsers(messages.users, false);
            }
            if (messages.chats != null && !messages.chats.isEmpty()) {
                controller.putChats(messages.chats, false);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        for (TLRPC.Message message : messages.messages) {
            if (message.id == messageId) {
                return message;
            }
        }
        return null;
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
            if (isMcpMode()) {
                // velo26 MCP safety lock: never guess a target chat. List
                // the candidates and let the caller name one explicitly.
                long did0 = VeloAiController.getInstance().getCurrentChatDialogId();
                String current = did0 == 0 ? "none open"
                        : "\"" + chatTitle(account, did0) + "\" (id " + did0 + ")";
                throw new Exception("explicit chat is required for this MCP "
                        + "tool call; refusing to guess a target. Candidates: "
                        + "current chat " + current + ", Saved Messages "
                        + "(chat=\"saved\"). Pass chat as an exact username "
                        + "or numeric dialog id.");
            }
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


    // ------------------------------------------------------------------
    // velo24 helpers: visible work, paid stars, monoforum, verified sends
    // ------------------------------------------------------------------

    /**
     * Best-effort visible navigation before an action on a chat (velo24):
     * opens the chat on screen when show-agent-work is on (openChatVisibly
     * itself no-ops when off). Never fails the action: returns a note for
     * the tool result when navigation failed, else null.
     */
    private static String maybeOpenVisibly(int account, Resolved r) {
        // velo28: MCP/web data calls never touch the phone screen. The
        // in-app agent (non-MCP mode) keeps the visible-work behaviour.
        if (isMcpMode()) {
            return null;
        }
        if (r == null || r.isVeloAi() || r.dialogId == 0) {
            return null;
        }
        try {
            if (VeloAiDialog.isChatVisiblyOpen(r.dialogId)) {
                return null;
            }
            String error = VeloAiDialog.openChatVisibly(account, r.dialogId);
            return error == null ? null : "could not open the chat on screen: " + error;
        } catch (Throwable e) {
            return "could not open the chat on screen: " + e.getMessage();
        }
    }

    private static void putNavNote(JSONObject data, String note) throws Exception {
        if (note != null && !note.isEmpty()) {
            data.put("navigation_note", note);
        }
    }

    /** Paid-stars price for sending to this dialog (0 = free / not charged). */
    private static long paidStarsPrice(int account, long dialogId) {
        try {
            return Math.max(0, MessagesController.getInstance(account)
                    .getSendPaidMessagesStars(dialogId));
        } catch (Throwable e) {
            return 0;
        }
    }

    /**
     * Returns an error string when sending would spend paid stars without
     * explicit consent (allow_paid_stars=true), else null. Stars are never
     * spent silently.
     */
    private static String paidStarsConsentError(Resolved r, JSONObject args) {
        if (r.paidStars > 0 && !args.optBoolean("allow_paid_stars", false)) {
            return "sending to " + r.title + " costs " + r.paidStars
                    + " paid stars per message; not sent. Ask the user, and only "
                    + "retry with allow_paid_stars=true if they explicitly agree";
        }
        return null;
    }

    /**
     * Managers must name the sender thread when sending into direct
     * messages (the UI does the same via getSendMonoForumPeerId); reading
     * without a sender is fine. Returns an error string or null.
     */
    private static String monoSenderRequiredError(Resolved r) {
        if (r.direct && r.monoCanManage && r.monoForumPeerId == 0) {
            return "you manage " + r.title + ": specify sender=<saved_peer_id> "
                    + "(from read_messages direct=true) to reply to one sender";
        }
        return null;
    }

    /** Channel direct-messages (monoforum) state for one channel. */
    private static class MonoInfo {
        boolean enabled;
        long monoId;
        TLRPC.Chat monoChat;
        TLRPC.Chat channel;
        long price;
        boolean canManage;
    }

    /**
     * Resolves a channel's monoforum. The monoforum Chat may be uncached:
     * when fetch is true and it is missing (or direct state is unknown),
     * TL_channels_getFullChannel is fetched — its chats include the
     * monoforum object — and cached with putUsers/putChats.
     */
    private static MonoInfo monoInfo(int account, TLRPC.Chat channel, boolean fetch) {
        MonoInfo info = new MonoInfo();
        info.channel = channel;
        if (channel == null) {
            return info;
        }
        MessagesController controller = MessagesController.getInstance(account);
        info.monoId = channel.linked_monoforum_id;
        info.monoChat = info.monoId != 0 ? controller.getChat(info.monoId) : null;
        if (fetch && ChatObject.isChannel(channel)
                && (info.monoId == 0 || info.monoChat == null
                        // Cached broadcast_messages_allowed may be stale
                        // (direct messages enabled after caching): verify
                        // once against getFullChannel before reporting
                        // direct messages as disabled.
                        || !channel.broadcast_messages_allowed)) {
            try {
                TLRPC.TL_channels_getFullChannel req =
                        new TLRPC.TL_channels_getFullChannel();
                req.channel = MessagesController.getInputChannel(channel);
                SyncResult result = sendSync(account, req, 25);
                if (result.response instanceof TLRPC.TL_messages_chatFull) {
                    TLRPC.TL_messages_chatFull full =
                            (TLRPC.TL_messages_chatFull) result.response;
                    controller.putUsers(full.users, false);
                    controller.putChats(full.chats, false);
                    for (TLRPC.Chat c : full.chats) {
                        if (c.id == channel.id) {
                            info.channel = c;
                        }
                    }
                    info.monoId = info.channel.linked_monoforum_id;
                    info.monoChat = info.monoId != 0
                            ? controller.getChat(info.monoId) : null;
                    if (info.monoChat == null) {
                        for (TLRPC.Chat c : full.chats) {
                            if (c.id == info.monoId) {
                                info.monoChat = c;
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        info.enabled = info.channel.broadcast_messages_allowed && info.monoId != 0;
        if (info.monoId != 0) {
            controller.putMonoForumLinkedChat(info.channel.id, info.monoId);
        }
        if (info.monoChat != null) {
            info.price = info.monoChat.send_paid_messages_stars;
        }
        if (info.price <= 0 && info.monoId != 0) {
            TLRPC.ChatFull monoFull = controller.getChatFull(info.monoId);
            if (monoFull != null) {
                info.price = monoFull.send_paid_messages_stars;
            }
        }
        if (info.price <= 0) {
            info.price = info.channel.send_paid_messages_stars;
        }
        info.canManage = ChatObject.canManageMonoForum(account, info.channel);
        return info;
    }

    /**
     * Applies direct=true / sender arguments: turns a channel Resolved into
     * its monoforum Resolved (subscriber send/read = plain monoforum peer;
     * manager reply to one sender = monoForumPeer set). Without direct,
     * returns the chat unchanged except for its paid-stars price. A chat
     * that already IS a monoforum is accepted as the direct target.
     */
    private static Resolved resolveDirectTarget(int account, Resolved r,
                                                JSONObject args) throws Exception {
        // velo36: a t.me/<channel>?direct deep link counts as direct=true.
        boolean direct = args.optBoolean("direct", false)
                || r.directRequested;
        String sender = args.optString("sender", "").trim();
        if (r.isVeloAi()) {
            if (direct) {
                throw new Exception("the Velo-AI chat has no direct messages");
            }
            return r;
        }
        if (r.chat != null && r.chat.monoforum) {
            // Already the monoforum dialog itself.
            r.direct = true;
            r.sourceChannelId = r.chat.linked_monoforum_id;
            r.monoCanManage = ChatObject.canManageMonoForum(account, r.chat);
            if (!sender.isEmpty() && !r.monoCanManage) {
                throw new Exception("sender=... is only for channel managers; "
                        + "as a subscriber just use direct=true without sender");
            }
            applyMonoSender(account, r, sender);
            r.paidStars = r.monoCanManage
                    ? 0 : Math.max(r.chat.send_paid_messages_stars,
                            paidStarsPrice(account, r.dialogId));
            return r;
        }
        if (!direct) {
            if (!sender.isEmpty()) {
                throw new Exception("sender is only valid together with direct=true");
            }
            r.paidStars = paidStarsPrice(account, r.dialogId);
            return r;
        }
        if (r.chat == null || !ChatObject.isChannel(r.chat) || r.chat.megagroup) {
            throw new Exception("direct messages are only for channels; "
                    + r.title + " is not a channel");
        }
        MonoInfo info = monoInfo(account, r.chat, true);
        if (!info.enabled) {
            throw new Exception("direct messages are not enabled for this channel ("
                    + r.title + ")");
        }
        if (info.monoChat == null) {
            throw new Exception("could not load the direct-messages chat of "
                    + r.title + "; try get_chat_info first");
        }
        Resolved target = new Resolved();
        target.dialogId = -info.monoId;
        target.chat = info.monoChat;
        target.type = "monoforum";
        target.direct = true;
        target.sourceChannelId = info.channel.id;
        target.sourceTitle = r.title;
        target.title = r.title + " (direct messages)";
        target.inputPeer = MessagesController.getInstance(account)
                .getInputPeer(target.dialogId);
        if (target.inputPeer == null) {
            TLRPC.TL_inputPeerChannel peer = new TLRPC.TL_inputPeerChannel();
            peer.channel_id = info.monoId;
            peer.access_hash = info.monoChat.access_hash;
            target.inputPeer = peer;
        }
        target.monoCanManage = info.canManage;
        if (!sender.isEmpty() && !info.canManage) {
            throw new Exception("sender=... is only for channel managers; "
                    + "as a subscriber just use direct=true without sender");
        }
        applyMonoSender(account, target, sender);
        target.paidStars = info.canManage ? 0
                : Math.max(info.price, paidStarsPrice(account, target.dialogId));
        return target;
    }

    /** Sets the manager-reply sender (monoForumPeer) from a sender argument. */
    private static void applyMonoSender(int account, Resolved target,
                                        String sender) throws Exception {
        if (sender == null || sender.isEmpty()) {
            return;
        }
        Resolved senderResolved = resolveChat(account, sender);
        target.monoForumPeerId = senderResolved.dialogId;
        target.monoForumPeerInput = senderResolved.inputPeer != null
                ? senderResolved.inputPeer
                : MessagesController.getInstance(account)
                        .getInputPeer(senderResolved.dialogId);
        if (target.monoForumPeerInput == null) {
            throw new Exception("could not resolve sender " + sender);
        }
    }

    /** reply_to for a raw send: message reply and/or monoforum sender. */
    private static TLRPC.InputReplyTo replyInputFor(int account, Resolved r,
                                                    int replyToId) {
        if (replyToId != 0) {
            TLRPC.TL_inputReplyToMessage reply = new TLRPC.TL_inputReplyToMessage();
            reply.reply_to_msg_id = replyToId;
            if (r.monoForumPeerId != 0) {
                reply.monoforum_peer_id = r.monoForumPeerInput != null
                        ? r.monoForumPeerInput
                        : MessagesController.getInstance(account)
                                .getInputPeer(r.monoForumPeerId);
                reply.flags |= 32; // monoforum_peer_id present (FLAG_5)
            }
            return reply;
        }
        if (r.monoForumPeerId != 0) {
            TLRPC.TL_inputReplyToMonoForum reply =
                    new TLRPC.TL_inputReplyToMonoForum();
            reply.monoforum_peer_id = r.monoForumPeerInput != null
                    ? r.monoForumPeerInput
                    : MessagesController.getInstance(account)
                            .getInputPeer(r.monoForumPeerId);
            return reply;
        }
        return null;
    }

    /** Outcome of a raw, server-verified send. */
    private static class SendOutcome {
        int messageId;
        String error;
    }

    /** Raw TL_messages_sendMessage + sendSync; messageId 0 = accepted, id unknown. */
    private static SendOutcome sendTextVerified(int account, Resolved r, String text,
                                                int replyToId) {
        SendOutcome outcome = new SendOutcome();
        if (r.inputPeer == null) {
            outcome.error = "could not resolve peer for " + r.title;
            return outcome;
        }
        ParsedText parsed = parseEntities(account, text);
        TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
        req.peer = r.inputPeer;
        req.message = parsed.text;
        req.random_id = Utilities.random.nextLong();
        req.clear_draft = false;
        TLRPC.InputReplyTo reply = replyInputFor(account, r, replyToId);
        if (reply != null) {
            req.reply_to = reply;
            req.flags |= 1; // reply_to present
        }
        if (parsed.entities != null && !parsed.entities.isEmpty()) {
            req.entities = parsed.entities;
            req.flags |= 8; // entities present
        }
        if (r.paidStars > 0) {
            req.flags |= 2097152; // allow_paid_stars present (FLAG_21)
            req.allow_paid_stars = r.paidStars;
        }
        SyncResult result = sendSync(account, req, 30);
        if (result.error != null) {
            outcome.error = result.error.text;
            return outcome;
        }
        if (result.response instanceof TLRPC.Updates) {
            TLRPC.Updates updates = (TLRPC.Updates) result.response;
            processUpdatesAsync(account, updates);
            outcome.messageId = messageIdFromUpdates(updates, req.random_id);
        }
        return outcome;
    }

    /** Raw TL_messages_sendMedia + sendSync; messageId 0 = accepted, id unknown. */
    private static SendOutcome sendMediaVerified(int account, Resolved r,
                                                 TLRPC.InputMedia media,
                                                 String caption, int replyToId,
                                                 boolean updateStickersOrder) {
        SendOutcome outcome = new SendOutcome();
        if (r.inputPeer == null) {
            outcome.error = "could not resolve peer for " + r.title;
            return outcome;
        }
        ParsedText parsed = parseEntities(account, caption == null ? "" : caption);
        TLRPC.TL_messages_sendMedia req = new TLRPC.TL_messages_sendMedia();
        req.peer = r.inputPeer;
        req.media = media;
        req.message = parsed.text;
        req.random_id = Utilities.random.nextLong();
        req.clear_draft = false;
        req.update_stickersets_order = updateStickersOrder;
        TLRPC.InputReplyTo reply = replyInputFor(account, r, replyToId);
        if (reply != null) {
            req.reply_to = reply;
            req.flags |= 1; // reply_to present
        }
        if (parsed.entities != null && !parsed.entities.isEmpty()) {
            req.entities = parsed.entities;
            req.flags |= 8; // entities present
        }
        if (r.paidStars > 0) {
            req.flags |= 2097152; // allow_paid_stars present (FLAG_21)
            req.allow_paid_stars = r.paidStars;
        }
        SyncResult result = sendSync(account, req, 60);
        if (result.error != null) {
            outcome.error = result.error.text;
            return outcome;
        }
        if (result.response instanceof TLRPC.Updates) {
            TLRPC.Updates updates = (TLRPC.Updates) result.response;
            processUpdatesAsync(account, updates);
            outcome.messageId = messageIdFromUpdates(updates, req.random_id);
        }
        return outcome;
    }

    /** New message ids carried by an Updates response (forwards, sends). */
    private static ArrayList<Integer> newMessageIdsFromUpdates(TLRPC.Updates updates) {
        ArrayList<Integer> ids = new ArrayList<>();
        if (updates == null) {
            return ids;
        }
        if (updates instanceof TLRPC.TL_updateShortSentMessage) {
            int id = ((TLRPC.TL_updateShortSentMessage) updates).id;
            if (id > 0) {
                ids.add(id);
            }
            return ids;
        }
        if (updates instanceof TLRPC.TL_updateShortMessage
                || updates instanceof TLRPC.TL_updateShortChatMessage) {
            if (updates.id > 0) {
                ids.add(updates.id);
            }
            return ids;
        }
        if (updates.updates != null) {
            for (TLRPC.Update update : updates.updates) {
                TLRPC.Message m = null;
                if (update instanceof TL_update.TL_updateNewMessage) {
                    m = ((TL_update.TL_updateNewMessage) update).message;
                } else if (update instanceof TL_update.TL_updateNewChannelMessage) {
                    m = ((TL_update.TL_updateNewChannelMessage) update).message;
                }
                if (m != null && m.id > 0 && !ids.contains(m.id)) {
                    ids.add(m.id);
                }
            }
            if (ids.isEmpty()) {
                for (TLRPC.Update update : updates.updates) {
                    if (update instanceof TL_update.TL_updateMessageID) {
                        int id = ((TL_update.TL_updateMessageID) update).id;
                        if (id > 0 && !ids.contains(id)) {
                            ids.add(id);
                        }
                    }
                }
            }
        }
        return ids;
    }

    /** Adds honest verification fields for a verified-send outcome. */
    private static void putSendVerification(JSONObject data, SendOutcome outcome)
            throws Exception {
        if (outcome.messageId > 0) {
            data.put("message_id", outcome.messageId);
            data.put("verified", true);
        } else {
            data.put("verified", false);
            data.put("note", "server accepted the send but returned no message id");
        }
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

    /**
     * Distinct from "timeout": the wait was interrupted (user stop /
     * deadline), so whether the request reached the server is unknown.
     * The interrupt flag is always restored, so subsequent waits abort
     * promptly instead of sending further requests.
     */
    private static final String INTERRUPTED_ERROR =
            "interrupted: outcome unknown, the request may still have been sent";

    private static SyncResult interruptedResult() {
        SyncResult result = new SyncResult();
        result.error = new TLRPC.TL_error();
        result.error.text = INTERRUPTED_ERROR;
        return result;
    }

    /** Sends a raw MTProto request and waits for the answer (agent thread only). */
    private static SyncResult sendSync(int account, TLObject req, int timeoutSeconds) {
        if (Thread.currentThread().isInterrupted()) {
            // Stopped before sending: do not send at all.
            return interruptedResult();
        }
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
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (result.response == null && result.error == null) {
                return interruptedResult();
            }
            return result;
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
    public static boolean runOnUiAndWait(Runnable r, int timeoutSeconds) {
        if (Thread.currentThread().isInterrupted()) {
            return false;
        }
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
        } catch (InterruptedException e) {
            // Restore the flag: callers report failure (not success) and
            // subsequent waits abort promptly. The posted runnable may
            // still run on the UI thread; outcome is unknown to us.
            Thread.currentThread().interrupt();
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
        if (m.saved_peer_id != null) {
            // Monoforum (channel direct messages): which sender's thread
            // this message belongs to. Reply to that sender with
            // send_message direct=true + sender=saved_peer_id.
            long savedPeerId = DialogObject.getPeerDialogId(m.saved_peer_id);
            if (savedPeerId != 0) {
                o.put("saved_peer_id", savedPeerId);
                if (users != null && savedPeerId > 0) {
                    TLRPC.User savedUser = users.get(savedPeerId);
                    if (savedUser != null) {
                        o.put("saved_peer_name", userName(savedUser));
                    }
                } else if (chats != null && savedPeerId < 0) {
                    TLRPC.Chat savedChat = chats.get(-savedPeerId);
                    if (savedChat != null && savedChat.title != null) {
                        o.put("saved_peer_name", savedChat.title);
                    }
                }
            }
        }
        if (m.paid_message_stars > 0) {
            o.put("paid_message_stars", m.paid_message_stars);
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
                    ro.put("type", "emoji");
                    ro.put("emoji", ((TLRPC.TL_reactionEmoji) rc.reaction).emoticon);
                } else if (rc.reaction instanceof TLRPC.TL_reactionCustomEmoji) {
                    ro.put("type", "custom_emoji");
                    // String: document ids exceed JSON precision.
                    ro.put("custom_emoji_id", String.valueOf(
                            ((TLRPC.TL_reactionCustomEmoji) rc.reaction).document_id));
                } else if (rc.reaction instanceof TLRPC.TL_reactionPaid) {
                    // velo38: paid (stars) reactions were dropped.
                    ro.put("type", "paid");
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

    /**
     * velo37: "Used Accounts" exactly as the app marks them \u2014 the
     * ia_profile_setup/used_phones set (CountryAccountsActivity),
     * matched by phone. The app stores the exact getClientPhone()
     * string; matching here is digits-only on both sides so a stored
     * "+98..." / spaced variant still matches a bare-digit phone and
     * vice versa.
     */
    public static java.util.Set<String> usedPhoneDigits() {
        java.util.Set<String> digits = new java.util.HashSet<>();
        try {
            for (String phone : CountryAccountsActivity.usedPhones()) {
                String normalized = phoneDigits(phone);
                if (!normalized.isEmpty()) {
                    digits.add(normalized);
                }
            }
        } catch (Throwable ignored) {
        }
        return digits;
    }

    public static String phoneDigits(String phone) {
        if (phone == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(phone.length());
        for (int i = 0; i < phone.length(); i++) {
            char c = phone.charAt(i);
            if (c >= '0' && c <= '9') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** How many logged-in accounts are marked Used. */
    public static int usedAccountCount() {
        java.util.Set<String> used = usedPhoneDigits();
        int count = 0;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (config.isClientActivated()
                    && used.contains(phoneDigits(config.getClientPhone()))) {
                count++;
            }
        }
        return count;
    }

    private static String listAccounts(JSONObject args) throws Exception {
        boolean usedOnly = args != null
                && args.optBoolean("used_only", false);
        java.util.Set<String> usedPhones = usedPhoneDigits();
        JSONArray list = new JSONArray();
        int loggedIn = 0;
        int usedCount = 0;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (!config.isClientActivated()) {
                continue;
            }
            loggedIn++;
            boolean used = usedPhones.contains(
                    phoneDigits(config.getClientPhone()));
            if (used) {
                usedCount++;
            }
            if (usedOnly && !used) {
                continue;
            }
            JSONObject o = new JSONObject();
            o.put("account", a);
            // velo36: "account" is a SLOT index in the app's account
            // table, not a position in this list. Slots of removed
            // accounts stay empty, so indexes are non-contiguous while
            // the logged-in count is smaller. Pass the slot value
            // itself as the account parameter of other tools.
            o.put("slot", a);
            o.put("phone", config.getClientPhone());
            TLRPC.User self = config.getCurrentUser();
            o.put("name", self == null ? "" : userName(self));
            o.put("username", self == null || self.username == null ? "" : self.username);
            o.put("current", a == UserConfig.selectedAccount);
            // velo37: Used Accounts marking (see usedPhoneDigits).
            o.put("used", used);
            list.put(o);
        }
        JSONObject data = new JSONObject();
        data.put("accounts", list);
        data.put("logged_in_accounts", loggedIn);
        data.put("used_accounts", usedCount);
        if (usedOnly) {
            data.put("used_only", true);
        }
        data.put("account_slots_total", UserConfig.MAX_ACCOUNT_COUNT);
        data.put("note", "account/slot values are slot indexes in the "
                + "app's account table (0.." + (UserConfig.MAX_ACCOUNT_COUNT - 1)
                + "), NOT positions in this list: slots of removed "
                + "accounts are empty, so indexes are non-contiguous "
                + "and logged_in_accounts (" + loggedIn + ") is "
                + "smaller than the highest slot. Always pass the exact "
                + "account value from this list to other tools. "
                + "used=true marks the app's Used Accounts "
                + "(used_accounts is their count; used_only=true "
                + "filters the list to them).");
        return ok(data);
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
        // velo26: folder filter (0 = all chats) + unread-only + offset paging.
        int folderId = args.optInt("folder_id", 0);
        int offset = Math.max(0, args.optInt("offset", 0));
        boolean unreadOnly = args.optBoolean("unread_only", false);
        // velo30: the browser asks for any account, not only the one the
        // phone UI selected. Load that account's dialogs on demand.
        ArrayList<TLRPC.Dialog> dialogs =
                dialogsForTool(account, Math.max(0, folderId));
        JSONArray list = new JSONArray();
        int n = 0;
        int skipped = 0;
        int matched = 0;
        for (TLRPC.Dialog d : dialogs) {
            if (unreadOnly && d.unread_count <= 0 && d.unread_mentions_count <= 0) {
                continue;
            }
            matched++;
            if (skipped < offset) {
                skipped++;
                continue;
            }
            if (n >= limit) {
                break;
            }
            JSONObject o = new JSONObject();
            o.put("id", d.id);
            o.put("title", chatTitle(account, d.id));
            o.put("type", dialogType(account, d));
            o.put("unread", d.unread_count);
            o.put("unread_mentions", d.unread_mentions_count);
            o.put("pinned", d.pinned);
            o.put("folder_id", d.folder_id);
            o.put("last_message_date", d.last_message_date);
            // velo28 (web UI): muted state, read marker for the unread
            // divider, online expiry for user dialogs, and a last-message
            // preview so the chat list never needs one read per chat.
            o.put("muted", MessagesController.getInstance(account)
                    .isDialogMuted(d.id));
            o.put("read_max_id", d.read_inbox_max_id);
            try {
                TLRPC.User dialogUser = MessagesController
                        .getInstance(account).getUser(d.id);
                if (dialogUser != null && dialogUser.status != null) {
                    o.put("online_expires", dialogUser.status.expires);
                }
            } catch (Throwable ignored) {
            }
            if (d.top_message > 0) {
                try {
                    TLRPC.Message top = MessagesStorage.getInstance(account)
                            .getMessage(d.id, d.top_message);
                    if (top != null) {
                        String text = top.message == null ? ""
                                : top.message.replace('\n', ' ').trim();
                        if (text.length() > 140) {
                            text = text.substring(0, 140);
                        }
                        o.put("preview_text", text);
                        JSONObject previewMedia = mediaJson(top);
                        o.put("preview_kind", previewMedia == null ? ""
                                : previewMedia.optString("kind", ""));
                        o.put("preview_outgoing", top.out);
                        long fromId = 0;
                        if (top.from_id instanceof TLRPC.TL_peerUser) {
                            fromId = ((TLRPC.TL_peerUser) top.from_id).user_id;
                        } else if (top.from_id instanceof TLRPC.TL_peerChannel) {
                            fromId = -((TLRPC.TL_peerChannel) top.from_id).channel_id;
                        } else if (top.from_id instanceof TLRPC.TL_peerChat) {
                            fromId = -((TLRPC.TL_peerChat) top.from_id).chat_id;
                        }
                        if (fromId != 0 && fromId != d.id) {
                            TLRPC.User fromUser = MessagesController
                                    .getInstance(account).getUser(fromId);
                            if (fromUser != null) {
                                o.put("preview_sender", userName(fromUser));
                            } else {
                                o.put("preview_sender",
                                        chatTitle(account, fromId));
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            list.put(o);
            n++;
        }
        JSONObject data = new JSONObject();
        data.put("dialogs", list);
        data.put("folder_id", folderId);
        data.put("matched", matched);
        data.put("has_more", matched > offset + n);
        return ok(data);
    }

    private static String readMessages(JSONObject args, int account) throws Exception {
        Resolved base = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (base.isVeloAi()) {
            return error("this is the Velo-AI chat itself; its messages are already in your context");
        }
        Resolved r = resolveDirectTarget(account, base, args);
        String navNote = maybeOpenVisibly(account, r);
        int limit = Math.max(1, Math.min(100, args.optInt("limit", 20)));
        int beforeId = args.optInt("before_id", 0);
        TLObject req;
        if (r.direct && r.monoForumPeerId != 0) {
            // Manager reading one sender's direct-message thread.
            TLRPC.TL_messages_getSavedHistory saved =
                    new TLRPC.TL_messages_getSavedHistory();
            saved.parent_peer = r.inputPeer;
            saved.peer = r.monoForumPeerInput;
            saved.offset_id = beforeId;
            saved.limit = limit;
            req = saved;
        } else {
            TLRPC.TL_messages_getHistory history = new TLRPC.TL_messages_getHistory();
            history.peer = r.inputPeer;
            history.offset_id = beforeId;
            history.limit = limit;
            req = history;
        }
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null || !(result.response instanceof TLRPC.messages_Messages)) {
            return error("could not read messages"
                    + (result.error != null ? ": " + result.error.text : ""));
        }
        TLRPC.messages_Messages messages = (TLRPC.messages_Messages) result.response;
        MessagesController controller = MessagesController.getInstance(account);
        controller.putUsers(messages.users, false);
        controller.putChats(messages.chats, false);
        MessagesStorage.getInstance(account).putUsersAndChats(
                messages.users, messages.chats, true, true);
        HashMap<Long, TLRPC.User> users = new HashMap<>();
        for (TLRPC.User u : messages.users) {
            users.put(u.id, u);
        }
        HashMap<Long, TLRPC.Chat> chats = new HashMap<>();
        for (TLRPC.Chat c : messages.chats) {
            chats.put(c.id, c);
        }
        // Dedupe the pagination anchor and any repeated ids in the page.
        ArrayList<TLRPC.Message> page = new ArrayList<>();
        HashSet<Integer> seenIds = new HashSet<>();
        for (TLRPC.Message m : messages.messages) {
            if (m.id == beforeId || !seenIds.add(m.id)) {
                continue;
            }
            page.add(m);
        }
        // Reply snippets: fetch replied-to messages that are not in this page.
        HashMap<Integer, TLRPC.Message> byId = new HashMap<>();
        for (TLRPC.Message m : page) {
            byId.put(m.id, m);
        }
        ArrayList<Integer> missingReplyIds = new ArrayList<>();
        for (TLRPC.Message m : page) {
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
        int oldestId = 0;
        int newestId = 0;
        for (TLRPC.Message m : page) {
            if (oldestId == 0 || m.id < oldestId) {
                oldestId = m.id;
            }
            if (m.id > newestId) {
                newestId = m.id;
            }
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
        // Progress guard: with before_id set, has_more requires the page
        // to actually move older than the anchor, or pagination loops.
        boolean hasMore = !page.isEmpty() && oldestId > 1
                && (beforeId == 0 || oldestId < beforeId)
                && messages.messages.size() >= limit;
        JSONObject data = new JSONObject();
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        if (r.direct) {
            data.put("direct", true);
            if (r.sourceChannelId != 0) {
                data.put("channel_id", -r.sourceChannelId);
            }
            if (r.monoForumPeerId != 0) {
                data.put("sender_id", r.monoForumPeerId);
            }
        }
        data.put("messages", list);
        data.put("oldest_id", oldestId);
        data.put("newest_id", newestId);
        data.put("total_count", messages.count);
        data.put("has_more", hasMore);
        if (beforeId != 0) {
            data.put("before_id", beforeId);
        }
        if (hasMore) {
            data.put("pagination_note", "older messages exist: call read_messages "
                    + "again with before_id=" + oldestId + " (repeat until has_more=false "
                    + "to reach the first message)");
        }
        // History floor (hidden prehistory) when known from cached full info.
        if (r.chat != null && ChatObject.isChannel(r.chat)) {
            TLRPC.ChatFull full = controller.getChatFull(r.chat.id);
            if (full != null) {
                if (full.available_min_id > 0) {
                    data.put("available_min_id", full.available_min_id);
                    if (oldestId > 0 && oldestId <= full.available_min_id) {
                        data.put("history_floor_note", "reached available_min_id: "
                                + "older history is not available to this account");
                    }
                }
                if (full.hidden_prehistory) {
                    data.put("hidden_prehistory", true);
                }
            }
        }
        putNavNote(data, navNote);
        return ok(data);
    }

    private static String openChat(JSONObject args, int account) throws Exception {
        Resolved base = resolveChatOrCurrent(account, args.optString("chat", ""));
        // velo36: open_chat honours direct=true, a monoforum dialog id,
        // and t.me/<channel>?direct deep links (all resolve to the
        // monoforum dialog before navigating).
        Resolved r = resolveDirectTarget(account, base, args);
        JSONObject data = new JSONObject();
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        if (r.direct) {
            data.put("direct", true);
            if (r.sourceChannelId != 0) {
                data.put("channel_id", -r.sourceChannelId);
            }
        }
        if (VeloAiDialog.isChatVisiblyOpen(r.dialogId)) {
            data.put("opened", true);
            data.put("already_open", true);
            data.put("screen_state", "chat_open");
            return ok(data);
        }
        if (!VeloAiConfig.isShowAgentWork()) {
            // Honest structured no-op: never claim navigation happened.
            data.put("opened", false);
            data.put("screen_state", "show_agent_work_off");
            data.put("note", "show-agent-work setting is off, so the "
                    + "chat was not opened on screen; the chat itself "
                    + "resolved fine (chat_id above) and read/send tools "
                    + "work without opening it");
            return ok(data);
        }
        String error = VeloAiDialog.openChatVisibly(account, r.dialogId);
        if (error != null) {
            return error(error);
        }
        boolean opened = VeloAiDialog.isChatVisiblyOpen(r.dialogId);
        data.put("opened", opened);
        data.put("screen_state", opened ? "chat_open" : "not_confirmed");
        if (!opened) {
            data.put("note",
                    "chat was presented but is not confirmed on top yet");
        }
        return ok(data);
    }

    private static String sendMessage(JSONObject args, int account) throws Exception {
        Resolved base = resolveChatOrCurrent(account, args.optString("chat", ""));
        String text = args.getString("text");
        if (text == null || text.trim().isEmpty()) {
            return error("text is empty");
        }
        int replyToId = args.optInt("reply_to", 0);
        if (base.isVeloAi()) {
            boolean replyFound = replyToId != 0
                    && VeloAiDialog.findLocalMessage(account, replyToId) != null;
            int localId = VeloAiDialog.appendLocalMessage(
                    account, text, false, replyFound ? replyToId : 0);
            if (localId == 0) {
                return error("could not write into the Velo-AI chat");
            }
            JSONObject data = new JSONObject();
            data.put("sent", true);
            data.put("chat", "Velo-AI");
            data.put("message_id", localId);
            data.put("verified", true);
            if (replyFound) {
                data.put("reply_to", replyToId);
            } else if (replyToId != 0) {
                data.put("reply_to_note", "message " + replyToId
                        + " was not found in the Velo-AI chat; sent without a quote");
            }
            return ok(data);
        }
        Resolved r = resolveDirectTarget(account, base, args);
        String paidError = paidStarsConsentError(r, args);
        if (paidError != null) {
            return error(paidError);
        }
        String monoError = monoSenderRequiredError(r);
        if (monoError != null) {
            return error(monoError);
        }
        String navNote = maybeOpenVisibly(account, r);
        SendOutcome outcome = sendTextVerified(account, r, text, replyToId);
        if (outcome.error != null) {
            return error("could not send to " + r.title + ": " + outcome.error);
        }
        JSONObject data = new JSONObject();
        data.put("sent", true);
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        if (r.direct) {
            data.put("direct", true);
            if (r.sourceChannelId != 0) {
                data.put("channel_id", -r.sourceChannelId);
            }
            if (r.monoForumPeerId != 0) {
                data.put("sender_id", r.monoForumPeerId);
            }
        }
        if (replyToId != 0) {
            data.put("reply_to", replyToId);
        }
        if (r.paidStars > 0) {
            data.put("paid_stars", r.paidStars);
        }
        putSendVerification(data, outcome);
        putNavNote(data, navNote);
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
        String navNote = maybeOpenVisibly(account, r);
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null) {
            return error("could not start bot: " + result.error.text);
        }
        if (result.response instanceof TLRPC.Updates) {
            processUpdatesAsync(account, (TLRPC.Updates) result.response);
        }
        JSONObject data = new JSONObject();
        data.put("started", true);
        data.put("bot", r.title);
        data.put("username", r.user.username);
        data.put("verified", true);
        putNavNote(data, navNote);
        return ok(data);
    }

    private static String searchMessages(JSONObject args, int account) throws Exception {
        String query = args.getString("query");
        int limit = Math.max(1, Math.min(100, args.optInt("limit", 20)));
        boolean inChat = args.has("chat")
                && !args.optString("chat", "").isEmpty();
        Resolved r = null;
        TLRPC.messages_Messages messages;
        if (inChat) {
            r = resolveChatOrCurrent(account, args.optString("chat", ""));
            if (r.isVeloAi()) {
                return error("cannot search the Velo-AI chat on the server; it is local only");
            }
            r = resolveDirectTarget(account, r, args);
            TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
            req.q = query;
            req.filter = new TLRPC.TL_inputMessagesFilterEmpty();
            req.limit = limit;
            req.peer = r.inputPeer;
            // velo36: saved_reaction is initialised to an empty vector,
            // and the serializer sets FLAG_3 whenever it is non-null.
            // An empty saved-reaction filter must not be sent.
            req.saved_reaction = null;
            SyncResult result = sendSync(account, req, 25);
            if (result.error != null
                    || !(result.response instanceof TLRPC.messages_Messages)) {
                return error("search failed"
                        + (result.error != null ? ": " + result.error.text : ""));
            }
            messages = (TLRPC.messages_Messages) result.response;
            if (messages.messages.isEmpty()) {
                // velo36: server search does not index everything (bot
                // commands like /start, very recent messages). Fall
                // back to a bounded history scan so a match that
                // read_messages can see is never reported as absent.
                ArrayList<TLRPC.Message> scanned =
                        scanHistoryForText(account, r, query, limit);
                if (!scanned.isEmpty()) {
                    messages.messages.addAll(scanned);
                }
            }
        } else {
            // velo36: messages.search with an empty peer is NOT a
            // global search; the global API is messages.searchGlobal.
            TLRPC.TL_messages_searchGlobal req =
                    new TLRPC.TL_messages_searchGlobal();
            req.q = query;
            req.filter = new TLRPC.TL_inputMessagesFilterEmpty();
            req.limit = limit;
            req.offset_peer = new TLRPC.TL_inputPeerEmpty();
            SyncResult result = sendSync(account, req, 25);
            if (result.error != null
                    || !(result.response instanceof TLRPC.messages_Messages)) {
                return error("search failed"
                        + (result.error != null ? ": " + result.error.text : ""));
            }
            messages = (TLRPC.messages_Messages) result.response;
        }
        MessagesController.getInstance(account).putUsers(messages.users, false);
        MessagesController.getInstance(account).putChats(messages.chats, false);
        HashMap<Long, TLRPC.User> users = new HashMap<>();
        for (TLRPC.User u : messages.users) {
            users.put(u.id, u);
        }
        HashMap<Long, TLRPC.Chat> chats = new HashMap<>();
        for (TLRPC.Chat c : messages.chats) {
            chats.put(c.id, c);
        }
        JSONArray list = new JSONArray();
        HashSet<String> seen = new HashSet<>();
        for (TLRPC.Message m : messages.messages) {
            long did = m.peer_id == null
                    ? (r == null ? 0 : r.dialogId)
                    : DialogObject.getPeerDialogId(m.peer_id);
            if (!seen.add(did + ":" + m.id)) {
                continue;
            }
            JSONObject o = messageJson(m, users, chats);
            o.put("chat", chatTitle(account, did));
            o.put("chat_id", did);
            list.put(o);
            if (list.length() >= limit) {
                break;
            }
        }
        JSONObject data = new JSONObject();
        data.put("results", list);
        data.put("query", query);
        data.put("scope", inChat ? "chat" : "global");
        if (r != null) {
            data.put("chat_id", r.dialogId);
        }
        return ok(data);
    }

    /**
     * Bounded in-chat history scan (newest first, up to ~1000 messages)
     * for a case-insensitive substring. Used only when server search
     * returned nothing, so its cost is paid only on a would-be false
     * empty.
     */
    private static ArrayList<TLRPC.Message> scanHistoryForText(
            int account, Resolved r, String query, int limit) {
        ArrayList<TLRPC.Message> found = new ArrayList<>();
        String needle = query.toLowerCase(Locale.US).trim();
        if (needle.isEmpty() || r.inputPeer == null) {
            return found;
        }
        int offsetId = 0;
        for (int page = 0; page < 10 && found.size() < limit; page++) {
            TLRPC.TL_messages_getHistory req =
                    new TLRPC.TL_messages_getHistory();
            req.peer = r.inputPeer;
            req.offset_id = offsetId;
            req.limit = 100;
            SyncResult result = sendSync(account, req, 25);
            if (result.error != null
                    || !(result.response instanceof TLRPC.messages_Messages)) {
                break;
            }
            TLRPC.messages_Messages messages =
                    (TLRPC.messages_Messages) result.response;
            if (messages.messages.isEmpty()) {
                break;
            }
            int oldest = 0;
            for (TLRPC.Message m : messages.messages) {
                if (oldest == 0 || m.id < oldest) {
                    oldest = m.id;
                }
                String text = m.message == null ? "" : m.message;
                if (text.toLowerCase(Locale.US).contains(needle)
                        && found.size() < limit) {
                    found.add(m);
                }
            }
            if (oldest <= 1 || oldest == offsetId
                    || messages.messages.size() < 100) {
                break;
            }
            offsetId = oldest;
        }
        return found;
    }

    private static String searchChats(JSONObject args, int account) throws Exception {
        String query = args.getString("query").toLowerCase(Locale.US).trim();
        if (query.startsWith("@")) {
            query = query.substring(1);
        }
        ArrayList<TLRPC.Dialog> dialogs = dialogsForTool(account, 0);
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
        int dialogTotal = dialogs.size();
        if (list.length() == 0 && !query.isEmpty()) {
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
        JSONObject data = new JSONObject();
        data.put("chats", list);
        data.put("dialogs_searched", dialogTotal);
        return ok(data);
    }

    /**
     * Global search over all of Telegram (TL_contacts_search): public
     * channels/groups/bots/users, joined or not. Results are cached
     * (putUsers/putChats + storage) so a returned dialog_id is directly
     * usable in read_messages/get_chat_info/open_chat, including reading
     * a non-joined public channel by its access_hash.
     */
    private static TLRPC.TL_contacts_found contactsSearch(int account,
            String query, int limit, boolean broadcasts, boolean bots) {
        TLRPC.TL_contacts_search req = new TLRPC.TL_contacts_search();
        req.q = query;
        req.limit = limit;
        req.broadcasts = broadcasts;
        req.bots = bots;
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null
                || !(result.response instanceof TLRPC.TL_contacts_found)) {
            return null;
        }
        return (TLRPC.TL_contacts_found) result.response;
    }

    private static String searchGlobal(JSONObject args, int account) throws Exception {
        String query = args.getString("query").trim();
        if (query.startsWith("@")) {
            query = query.substring(1);
        }
        if (query.isEmpty()) {
            return error("query is empty");
        }
        int limit = Math.max(1, Math.min(50, args.optInt("limit", 20)));
        boolean wantBroadcasts = args.optBoolean("broadcasts", false);
        boolean wantBots = args.optBoolean("bots", false);
        TLRPC.TL_contacts_found found = contactsSearch(
                account, query, limit, wantBroadcasts, wantBots);
        if (found == null) {
            return error("global search failed");
        }
        boolean retriedUnfiltered = false;
        if ((wantBroadcasts || wantBots)
                && found.my_results.isEmpty() && found.results.isEmpty()) {
            // velo36: Telegram's filtered contacts.search returns an
            // empty set for some generic queries (e.g. q="bot",
            // bots=true) even though matches exist. Retry unfiltered
            // and filter client-side below instead of reporting a
            // false empty.
            TLRPC.TL_contacts_found retry = contactsSearch(
                    account, query, Math.max(limit, 50), false, false);
            if (retry != null
                    && (!retry.my_results.isEmpty()
                            || !retry.results.isEmpty())) {
                found = retry;
                retriedUnfiltered = true;
            }
        }
        MessagesController controller = MessagesController.getInstance(account);
        controller.putUsers(found.users, false);
        controller.putChats(found.chats, false);
        MessagesStorage.getInstance(account).putUsersAndChats(
                found.users, found.chats, true, true);
        HashMap<Long, TLRPC.User> users = new HashMap<>();
        for (TLRPC.User u : found.users) {
            users.put(u.id, u);
        }
        HashMap<Long, TLRPC.Chat> chats = new HashMap<>();
        for (TLRPC.Chat c : found.chats) {
            chats.put(c.id, c);
        }
        JSONArray list = new JSONArray();
        HashSet<Long> seen = new HashSet<>();
        // my_results first (joined/known), then global results, deduped.
        ArrayList<TLRPC.Peer> ordered = new ArrayList<>();
        ordered.addAll(found.my_results);
        int myCount = ordered.size();
        ordered.addAll(found.results);
        for (int i = 0; i < ordered.size() && list.length() < limit; i++) {
            long dialogId = DialogObject.getPeerDialogId(ordered.get(i));
            if (dialogId == 0 || !seen.add(dialogId)) {
                continue;
            }
            boolean mine = i < myCount;
            JSONObject o = new JSONObject();
            o.put("dialog_id", dialogId);
            if (dialogId > 0) {
                TLRPC.User user = users.get(dialogId);
                if (user == null) {
                    user = controller.getUser(dialogId);
                }
                if (user == null) {
                    continue;
                }
                if (retriedUnfiltered && wantBots && !user.bot) {
                    continue;
                }
                if (retriedUnfiltered && wantBroadcasts) {
                    continue;
                }
                o.put("type", user.bot ? "bot" : "user");
                o.put("title", userName(user));
                String username = UserObject.getPublicUsername(user);
                o.put("username", username == null ? "" : username);
                o.put("usernames", usernamesJson(user.usernames, user.username));
                if (user.bot && user.bot_active_users > 0) {
                    o.put("members", user.bot_active_users);
                }
                o.put("verified", user.verified);
                o.put("scam", user.scam);
                o.put("fake", user.fake);
                o.put("restricted", user.restricted);
                // For users, my_results means known/started, not "joined";
                // being a contact is reported separately, never as joined.
                o.put("joined", mine);
                o.put("contact", user.contact);
            } else {
                TLRPC.Chat chat = chats.get(-dialogId);
                if (chat == null) {
                    chat = controller.getChat(-dialogId);
                }
                if (chat == null) {
                    continue;
                }
                if (retriedUnfiltered && wantBots) {
                    continue;
                }
                if (retriedUnfiltered && wantBroadcasts
                        && !(ChatObject.isChannel(chat) && !chat.megagroup)) {
                    continue;
                }
                o.put("type", ChatObject.isChannel(chat)
                        ? (chat.megagroup ? "supergroup" : "channel") : "group");
                o.put("title", chat.title == null ? "" : chat.title);
                String username = ChatObject.getPublicUsername(chat);
                o.put("username", username == null ? "" : username);
                o.put("usernames", usernamesJson(chat.usernames, chat.username));
                if (chat.participants_count > 0) {
                    o.put("members", chat.participants_count);
                }
                o.put("verified", chat.verified);
                o.put("scam", chat.scam);
                o.put("fake", chat.fake);
                o.put("restricted", chat.restricted);
                o.put("joined", mine || !ChatObject.isNotInChat(chat));
            }
            list.put(o);
        }
        JSONObject data = new JSONObject();
        data.put("query", query);
        data.put("results", list);
        if (retriedUnfiltered) {
            data.put("filtered_retry", true);
        }
        if (list.length() == 0) {
            data.put("empty_note", "Telegram returned no public matches "
                    + "for this query/filter; very generic queries are "
                    + "sometimes suppressed by the server \u2014 try a "
                    + "more specific name or username");
        }
        data.put("note", "dialog_id works directly in read_messages/get_chat_info/"
                + "open_chat/join_chat; description and direct-messages info via get_chat_info. "
                + "Usernames/titles/member counts above are verbatim server data: "
                + "quote them exactly, never invent or alter a username");
        return ok(data);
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
            if (user.send_paid_messages_stars > 0) {
                data.put("send_paid_messages_stars", user.send_paid_messages_stars);
            }
            TLRPC.TL_users_getFullUser req = new TLRPC.TL_users_getFullUser();
            req.id = controller.getInputUser(user);
            // getInputUser can return null (no access_hash known): skip the
            // full-user fetch cleanly instead of sending a broken request.
            SyncResult result = req.id == null ? null : sendSync(account, req, 25);
            if (result != null && result.response instanceof TLRPC.TL_users_userFull) {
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
                        // personal_channel_id is a positive chat id;
                        // dialog_id is its signed form for tools.
                        data.put("personal_channel_id", -uf.personal_channel_id);
                        JSONObject personal = new JSONObject();
                        personal.put("dialog_id", -uf.personal_channel_id);
                        TLRPC.Chat personalChat = null;
                        for (TLRPC.Chat c : full.chats) {
                            if (c.id == uf.personal_channel_id) {
                                personalChat = c;
                                break;
                            }
                        }
                        if (personalChat == null) {
                            personalChat = controller.getChat(uf.personal_channel_id);
                        }
                        if (personalChat != null) {
                            personal.put("title", personalChat.title == null
                                    ? "" : personalChat.title);
                            String personalUsername =
                                    ChatObject.getPublicUsername(personalChat);
                            personal.put("username", personalUsername == null
                                    ? "" : personalUsername);
                            if (personalChat.participants_count > 0) {
                                personal.put("members",
                                        personalChat.participants_count);
                            }
                        }
                        if (uf.personal_channel_message != 0) {
                            personal.put("message_id", uf.personal_channel_message);
                        }
                        data.put("personal_channel", personal);
                    }
                    if (uf.birthday != null) {
                        JSONObject birthday = new JSONObject();
                        birthday.put("day", uf.birthday.day);
                        birthday.put("month", uf.birthday.month);
                        LocalDate today = LocalDate.now();
                        birthday.put("is_today", uf.birthday.day == today.getDayOfMonth()
                                && uf.birthday.month == today.getMonthValue());
                        if ((uf.birthday.flags & 1) != 0 && uf.birthday.year > 0) {
                            birthday.put("year", uf.birthday.year);
                            try {
                                birthday.put("age", Period.between(
                                        LocalDate.of(uf.birthday.year,
                                                uf.birthday.month, uf.birthday.day),
                                        today).getYears());
                            } catch (Throwable ignored) {
                            }
                        }
                        data.put("birthday", birthday);
                    }
                    if (uf.pinned_msg_id != 0) {
                        data.put("pinned_msg_id", uf.pinned_msg_id);
                    }
                    if (uf.ttl_period > 0) {
                        data.put("ttl_period", uf.ttl_period);
                    }
                    if (uf.send_paid_messages_stars > 0) {
                        data.put("send_paid_messages_stars",
                                uf.send_paid_messages_stars);
                    }
                    if (uf.noforwards_my_enabled || uf.noforwards_peer_enabled) {
                        JSONObject noforwards = new JSONObject();
                        noforwards.put("my_enabled", uf.noforwards_my_enabled);
                        noforwards.put("peer_enabled", uf.noforwards_peer_enabled);
                        data.put("noforwards", noforwards);
                    }
                    data.put("phone_calls_available", uf.phone_calls_available);
                    data.put("phone_calls_private", uf.phone_calls_private);
                    data.put("video_calls_available", uf.video_calls_available);
                    data.put("has_scheduled", uf.has_scheduled);
                    if (uf.stargifts_count > 0) {
                        data.put("stargifts_count", uf.stargifts_count);
                    }
                    if (uf.private_forward_name != null
                            && !uf.private_forward_name.isEmpty()) {
                        data.put("private_forward_name", uf.private_forward_name);
                    }
                    if (uf.unofficial_security_risk) {
                        data.put("unofficial_security_risk", true);
                    }
                    if (uf.note != null && uf.note.text != null
                            && !uf.note.text.isEmpty()) {
                        data.put("note", uf.note.text);
                    }
                    if (uf.business_intro != null || uf.business_location != null
                            || uf.business_work_hours != null
                            || uf.business_greeting_message != null
                            || uf.business_away_message != null) {
                        JSONObject business = new JSONObject();
                        if (uf.business_intro != null) {
                            if (uf.business_intro.title != null) {
                                business.put("intro_title", uf.business_intro.title);
                            }
                            if (uf.business_intro.description != null) {
                                business.put("intro_description",
                                        uf.business_intro.description);
                            }
                        }
                        if (uf.business_location != null) {
                            if (uf.business_location.address != null) {
                                business.put("location_address",
                                        uf.business_location.address);
                            }
                            if (uf.business_location.geo_point != null) {
                                business.put("location_lat",
                                        uf.business_location.geo_point.lat);
                                business.put("location_lon",
                                        uf.business_location.geo_point._long);
                            }
                        }
                        if (uf.business_work_hours != null) {
                            business.put("open_now", uf.business_work_hours.open_now);
                            if (uf.business_work_hours.timezone_id != null) {
                                business.put("timezone",
                                        uf.business_work_hours.timezone_id);
                            }
                        }
                        business.put("has_greeting_message",
                                uf.business_greeting_message != null);
                        business.put("has_away_message",
                                uf.business_away_message != null);
                        data.put("business", business);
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
            } else if (result == null) {
                data.put("full_info_error",
                        "could not build an input user; full info skipped");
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
            data.put("gigagroup", chat.gigagroup);
            data.put("signatures", chat.signatures);
            data.put("monoforum", chat.monoforum);
            if (chat.date > 0) {
                data.put("creation_date", chat.date);
            }
            if (chat.pinned_msg_id != 0) {
                data.put("pinned_msg_id", chat.pinned_msg_id);
            }
            if (chat.send_paid_messages_stars > 0) {
                data.put("send_paid_messages_stars", chat.send_paid_messages_stars);
            }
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
                    if (cf.pinned_msg_id != 0) {
                        data.put("pinned_msg_id", cf.pinned_msg_id);
                    }
                    if (cf.available_min_id > 0) {
                        data.put("available_min_id", cf.available_min_id);
                    }
                    data.put("hidden_prehistory", cf.hidden_prehistory);
                    if (cf.ttl_period > 0) {
                        data.put("ttl_period", cf.ttl_period);
                    }
                    if (cf.requests_pending > 0) {
                        data.put("requests_pending", cf.requests_pending);
                    }
                    if (cf.boosts_applied > 0) {
                        data.put("boosts_applied", cf.boosts_applied);
                    }
                    if (cf.boosts_unrestrict > 0) {
                        data.put("boosts_unrestrict", cf.boosts_unrestrict);
                    }
                    if (cf.send_paid_messages_stars > 0) {
                        data.put("send_paid_messages_stars",
                                cf.send_paid_messages_stars);
                    }
                    data.put("antispam", cf.antispam);
                    data.put("can_set_username", cf.can_set_username);
                    data.put("has_scheduled", cf.has_scheduled);
                    if (cf.stargifts_count > 0) {
                        data.put("stargifts_count", cf.stargifts_count);
                    }
                    if (cf.theme_emoticon != null && !cf.theme_emoticon.isEmpty()) {
                        data.put("theme_emoticon", cf.theme_emoticon);
                    }
                    if (cf.location instanceof TLRPC.TL_channelLocation) {
                        TLRPC.TL_channelLocation location =
                                (TLRPC.TL_channelLocation) cf.location;
                        JSONObject locationJson = new JSONObject();
                        if (location.address != null) {
                            locationJson.put("address", location.address);
                        }
                        if (location.geo_point != null) {
                            locationJson.put("lat", location.geo_point.lat);
                            locationJson.put("lon", location.geo_point._long);
                        }
                        if (locationJson.length() > 0) {
                            data.put("location", locationJson);
                        }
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
            if (ChatObject.isChannel(chat) && !chat.megagroup && !chat.monoforum) {
                // Channel direct messages (monoforum). The full-channel
                // fetch above already cached the monoforum chat when present.
                TLRPC.Chat fresh = controller.getChat(chat.id);
                MonoInfo info = monoInfo(account, fresh != null ? fresh : chat, false);
                JSONObject direct = new JSONObject();
                direct.put("enabled", info.enabled);
                if (info.monoId != 0) {
                    direct.put("monoforum_dialog_id", -info.monoId);
                }
                direct.put("send_paid_messages_stars", info.price);
                direct.put("can_manage", info.canManage);
                if (info.enabled) {
                    direct.put("note", "message this channel directly with "
                            + "send_message/read_messages chat=<this channel> direct=true"
                            + (info.canManage
                                    ? "; as manager add sender=<saved_peer_id> to reply to one sender"
                                    : ""));
                } else {
                    direct.put("note",
                            "direct messages are not enabled for this channel");
                }
                data.put("direct_messages", direct);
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
            return error(uploadFailedError("photo upload failed"));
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

    /**
     * Uploads a local file and waits for the InputFile (agent thread only).
     * Returns null on timeout/failure/interrupt; on interrupt the flag is
     * restored (callers check it to report INTERRUPTED_ERROR) and the
     * upload itself may still complete in the background.
     */
    private static TLRPC.InputFile uploadFileSync(int account, String path) {
        if (Thread.currentThread().isInterrupted()) {
            return null;
        }
        final AtomicReference<TLRPC.InputFile> uploaded = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        FileLoader.getInstance(account).uploadFile(path, inputFile -> {
            uploaded.set(inputFile);
            latch.countDown();
        });
        try {
            latch.await(180, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return uploaded.get();
    }

    /** Upload-failure error text, distinct when the wait was interrupted. */
    private static String uploadFailedError(String fallback) {
        return Thread.currentThread().isInterrupted() ? INTERRUPTED_ERROR : fallback;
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
            boolean localDone = runOnUiAndWait(() -> {
                controller.addFilter(created, false);
                MessagesStorage.getInstance(account).saveDialogFilter(created, false, true);
            }, 20);
            if (!localDone) {
                return error(Thread.currentThread().isInterrupted()
                        ? INTERRUPTED_ERROR
                        : "folder was not created locally (UI update did not "
                                + "complete); not pushed to the server");
            }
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
            boolean localDone = runOnUiAndWait(() -> {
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
            if (!localDone) {
                return error(Thread.currentThread().isInterrupted()
                        ? INTERRUPTED_ERROR
                        : "folder was not changed locally (UI update did not "
                                + "complete); not pushed to the server");
            }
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

    /** velo32: push one dialog filter to the server; error text or null. */
    public static String pushDialogFilter(int account,
                                          MessagesController.DialogFilter filter) {
        SyncResult result = pushFilterToServer(account, filter);
        return result.error == null ? null
                : (result.error.text == null ? "server rejected the folder"
                        : result.error.text);
    }

    public static TLRPC.InputPeer inputPeerForDialog(int account, long did) {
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
            JSONObject data = new JSONObject();
            data.put("read", true);
            data.put("verified", true);
            return ok(data);
        }
        TLRPC.Dialog dialog = MessagesController.getInstance(account).getDialog(r.dialogId);
        int top = dialog == null ? 0 : dialog.top_message;
        // Raw read-history request so the result is server-verified, then
        // the local badge is cleared the same way the UI does it.
        TLObject req;
        if (r.isChannel()) {
            TLRPC.TL_channels_readHistory read = new TLRPC.TL_channels_readHistory();
            read.channel = MessagesController.getInputChannel(r.chat);
            read.max_id = top;
            req = read;
        } else {
            TLRPC.TL_messages_readHistory read = new TLRPC.TL_messages_readHistory();
            read.peer = r.inputPeer;
            read.max_id = top;
            req = read;
        }
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null) {
            return error("could not mark read: " + result.error.text);
        }
        final long did = r.dialogId;
        final int finalTop = top;
        runOnUiAndWait(() -> MessagesController.getInstance(account)
                .markDialogAsRead(did, finalTop, 0, 0, false, 0, 0, true, 0), 20);
        JSONObject data = new JSONObject();
        data.put("read", true);
        data.put("chat", r.title);
        data.put("verified", !(result.response instanceof TLRPC.TL_boolFalse));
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
        Resolved toBase = resolveChatOrCurrent(account, args.optString("to_chat", ""));
        ArrayList<Integer> ids = idsFromArgs(args);
        if (ids.isEmpty()) {
            return error("message_ids is empty");
        }
        if (from.isVeloAi()) {
            return error("messages in the Velo-AI chat only exist on this phone; "
                    + "use forward_media with the media_id instead");
        }
        boolean dropAuthor = args.optBoolean("drop_author", false);
        boolean hideCaption = args.optBoolean("hide_caption", false);
        if (toBase.isVeloAi()) {
            String navNote = maybeOpenVisibly(account, from);
            // Copy the content into the local Velo-AI chat so the user sees it,
            // keeping or hiding attribution exactly as asked.
            ArrayList<TLRPC.Message> fetched = fetchMessages(account, from, ids);
            if (fetched.isEmpty()) {
                return error("could not fetch those messages from " + from.title);
            }
            ArrayList<MessageObject> objects = new ArrayList<>();
            for (TLRPC.Message m : fetched) {
                objects.add(new MessageObject(account, m, false, false));
            }
            int copied = VeloAiDialog.handleForwardInto(
                    account, objects, false, dropAuthor, hideCaption);
            if (copied == 0) {
                return error("nothing was copied into the Velo-AI chat");
            }
            JSONObject data = new JSONObject();
            data.put("forwarded", copied);
            data.put("requested", ids.size());
            data.put("from", from.title);
            data.put("to", "Velo-AI");
            data.put("attribution", dropAuthor ? "hidden" : "kept");
            data.put("hide_caption", hideCaption);
            data.put("verified", true);
            putNavNote(data, navNote);
            return ok(data);
        }
        Resolved to = resolveDirectTarget(account, toBase, args);
        String paidError = paidStarsConsentError(to, args);
        if (paidError != null) {
            return error(paidError);
        }
        String monoError = monoSenderRequiredError(to);
        if (monoError != null) {
            return error(monoError);
        }
        String navNote = maybeOpenVisibly(account, to);
        TLRPC.TL_messages_forwardMessages req = new TLRPC.TL_messages_forwardMessages();
        // from_peer is a real peer only for channels; otherwise empty
        // (same as SendMessagesHelper builds it).
        req.from_peer = from.isChannel() ? from.inputPeer : new TLRPC.TL_inputPeerEmpty();
        req.to_peer = to.inputPeer;
        for (int id : ids) {
            req.id.add(id);
            req.random_id.add(Utilities.random.nextLong());
        }
        req.drop_author = dropAuthor;
        req.drop_media_captions = hideCaption;
        TLRPC.InputReplyTo reply = replyInputFor(account, to, 0);
        if (reply != null) {
            req.reply_to = reply;
        }
        if (to.paidStars > 0) {
            req.flags |= 2097152; // allow_paid_stars present (FLAG_21)
            req.allow_paid_stars = to.paidStars * ids.size();
        }
        SyncResult result = sendSync(account, req, 30);
        if (result.error != null) {
            return error("could not forward: " + result.error.text);
        }
        ArrayList<Integer> landed = new ArrayList<>();
        if (result.response instanceof TLRPC.Updates) {
            TLRPC.Updates updates = (TLRPC.Updates) result.response;
            landed = newMessageIdsFromUpdates(updates);
            processUpdatesAsync(account, updates);
        }
        if (landed.isEmpty()) {
            return error("forward was accepted but no new messages landed in "
                    + to.title + " (0 of " + ids.size() + ")");
        }
        JSONObject data = new JSONObject();
        data.put("forwarded", landed.size());
        data.put("requested", ids.size());
        JSONArray landedIds = new JSONArray();
        for (int id : landed) {
            landedIds.put(id);
        }
        data.put("message_ids", landedIds);
        data.put("from", from.title);
        data.put("to", to.title);
        data.put("drop_author", dropAuthor);
        data.put("hide_caption", hideCaption);
        data.put("verified", true);
        putNavNote(data, navNote);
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
        Resolved toBase = resolveChatOrCurrent(account, args.optString("to_chat", ""));
        boolean dropAuthor = args.optBoolean("drop_author", false);
        String caption = args.optBoolean("hide_caption", false) ? ""
                : args.has("caption") ? args.optString("caption", "") : item.caption;
        if (toBase.isVeloAi()) {
            Resolved to = toBase;
            boolean done = appendItemToVeloChat(account, item, caption);
            if (!done) {
                return error("could not put media " + item.id + " into the Velo-AI chat");
            }
            JSONObject data = new JSONObject();
            data.put("forwarded", 1);
            data.put("requested", 1);
            data.put("media_id", item.id);
            data.put("to", "Velo-AI");
            data.put("attribution", dropAuthor ? "hidden" : "kept");
            data.put("verified", true);
            return ok(data);
        }
        Resolved to = resolveDirectTarget(account, toBase, args);
        String paidError = paidStarsConsentError(to, args);
        if (paidError != null) {
            return error(paidError);
        }
        String monoError = monoSenderRequiredError(to);
        if (monoError != null) {
            return error(monoError);
        }
        String navNote = maybeOpenVisibly(account, to);
        int savedMessageId = sendItemToSaved(account, item, caption);
        if (savedMessageId == 0) {
            return error("could not upload media " + item.id + " to Saved Messages");
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (to.dialogId == selfId && !to.direct) {
            JSONObject data = new JSONObject();
            data.put("forwarded", 1);
            data.put("requested", 1);
            data.put("media_id", item.id);
            data.put("to", "Saved Messages");
            data.put("message_id", savedMessageId);
            data.put("verified", true);
            putNavNote(data, navNote);
            return ok(data);
        }
        TLRPC.TL_messages_forwardMessages req = new TLRPC.TL_messages_forwardMessages();
        req.from_peer = new TLRPC.TL_inputPeerEmpty();
        req.to_peer = to.inputPeer;
        req.id.add(savedMessageId);
        req.random_id.add(Utilities.random.nextLong());
        req.drop_author = dropAuthor;
        TLRPC.InputReplyTo reply = replyInputFor(account, to, 0);
        if (reply != null) {
            req.reply_to = reply;
        }
        if (to.paidStars > 0) {
            req.flags |= 2097152; // allow_paid_stars present (FLAG_21)
            req.allow_paid_stars = to.paidStars;
        }
        SyncResult result = sendSync(account, req, 30);
        if (result.error != null) {
            return error("media reached Saved Messages but forwarding failed: "
                    + result.error.text);
        }
        ArrayList<Integer> landed = new ArrayList<>();
        if (result.response instanceof TLRPC.Updates) {
            TLRPC.Updates updates = (TLRPC.Updates) result.response;
            landed = newMessageIdsFromUpdates(updates);
            processUpdatesAsync(account, updates);
        }
        if (landed.isEmpty()) {
            return error("media reached Saved Messages but no forwarded message "
                    + "landed in " + to.title);
        }
        JSONObject data = new JSONObject();
        data.put("forwarded", landed.size());
        data.put("requested", 1);
        data.put("message_id", landed.get(0));
        data.put("media_id", item.id);
        data.put("kind", item.kind);
        data.put("to", to.title);
        data.put("drop_author", dropAuthor);
        data.put("saved_message_id", savedMessageId);
        data.put("verified", true);
        putNavNote(data, navNote);
        return ok(data);
    }

    private static boolean appendItemToVeloChat(int account, VeloAiMedia.Item item,
                                                String caption) {
        if (item.document != null) {
            return VeloAiDialog.appendLocalDocument(
                    account, item.document, caption, false) != 0;
        }
        if (item.photo != null) {
            TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
            media.flags |= 3;
            media.photo = item.photo;
            return VeloAiDialog.appendLocalMediaMessage(account, media, caption, null,
                    false, 0, item.path) != 0;
        }
        if (item.path != null && new File(item.path).isFile()) {
            if ("photo".equals(item.kind)) {
                return VeloAiDialog.appendLocalPhotoFile(account,
                        new File(item.path), caption, false);
            }
            return VeloAiDialog.appendLocalMessage(account,
                    "[" + item.kind + " " + item.description + "] "
                            + (caption == null ? "" : caption), false) != 0;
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
        Resolved base = resolveChatOrCurrent(account, args.optString("chat", ""));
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
        if (base.isVeloAi()) {
            boolean done = VeloAiDialog.appendLocalPhotoFile(
                    account, file, caption, false, args.optInt("reply_to", 0));
            if (!done) {
                return error("could not put the photo into the Velo-AI chat");
            }
            JSONObject data = new JSONObject();
            data.put("sent", true);
            data.put("chat", "Velo-AI");
            data.put("verified", true);
            return ok(data);
        }
        Resolved r = resolveDirectTarget(account, base, args);
        String paidError = paidStarsConsentError(r, args);
        if (paidError != null) {
            return error(paidError);
        }
        String monoError = monoSenderRequiredError(r);
        if (monoError != null) {
            return error(monoError);
        }
        String navNote = maybeOpenVisibly(account, r);
        // Upload + raw sendMedia so acceptance is server-verified.
        TLRPC.InputFile uploaded = uploadFileSync(account, file.getAbsolutePath());
        if (uploaded == null) {
            return error(uploadFailedError("photo upload failed"));
        }
        TLRPC.TL_inputMediaUploadedPhoto media =
                new TLRPC.TL_inputMediaUploadedPhoto();
        media.file = uploaded;
        SendOutcome outcome = sendMediaVerified(
                account, r, media, caption, args.optInt("reply_to", 0), false);
        if (outcome.error != null) {
            return error("could not send photo to " + r.title + ": " + outcome.error);
        }
        JSONObject data = new JSONObject();
        data.put("sent", true);
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        data.put("file", file.getName());
        putSendVerification(data, outcome);
        putNavNote(data, navNote);
        return ok(data);
    }

    private static String sendFile(JSONObject args, int account) throws Exception {
        Resolved base = resolveChatOrCurrent(account, args.optString("chat", ""));
        File file = new File(args.getString("path"));
        if (!file.isFile()) {
            return error("file not found: " + args.optString("path"));
        }
        String mime = mimeForFile(file);
        String caption = args.optString("caption", "");
        if (base.isVeloAi()) {
            VeloAiMedia.Item item = VeloAiMedia.register("file", file.getName(),
                    file.getAbsolutePath(), null, null, caption);
            int localId = VeloAiDialog.appendLocalMessage(account,
                    "[file " + file.getName() + " (" + item.id + ")] " + caption,
                    false, args.optInt("reply_to", 0));
            if (localId == 0) {
                return error("could not put the file into the Velo-AI chat");
            }
            JSONObject data = new JSONObject();
            data.put("sent", true);
            data.put("chat", "Velo-AI");
            data.put("message_id", localId);
            data.put("verified", true);
            return ok(data);
        }
        Resolved r = resolveDirectTarget(account, base, args);
        String paidError = paidStarsConsentError(r, args);
        if (paidError != null) {
            return error(paidError);
        }
        String monoError = monoSenderRequiredError(r);
        if (monoError != null) {
            return error(monoError);
        }
        String navNote = maybeOpenVisibly(account, r);
        TLRPC.InputFile uploaded = uploadFileSync(account, file.getAbsolutePath());
        if (uploaded == null) {
            return error(uploadFailedError("file upload failed"));
        }
        TLRPC.TL_inputMediaUploadedDocument media =
                new TLRPC.TL_inputMediaUploadedDocument();
        media.file = uploaded;
        media.mime_type = mime;
        TLRPC.TL_documentAttributeFilename name =
                new TLRPC.TL_documentAttributeFilename();
        name.file_name = file.getName();
        media.attributes.add(name);
        SendOutcome outcome = sendMediaVerified(
                account, r, media, caption, args.optInt("reply_to", 0), false);
        if (outcome.error != null) {
            return error("could not send file to " + r.title + ": " + outcome.error);
        }
        JSONObject data = new JSONObject();
        data.put("sent", true);
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        data.put("file", file.getName());
        putSendVerification(data, outcome);
        putNavNote(data, navNote);
        return ok(data);
    }

    // ------------------------------------------------------------------
    // Tools: stickers / GIFs
    // ------------------------------------------------------------------

    /**
     * Registers documents, queues their previews for the model's vision and
     * returns the JSON list. velo24 preview honesty: downloads are kicked
     * off for all items in parallel, each item gets its own slice of an
     * overall ~20s budget (one slow item cannot starve the rest),
     * stripped thumbnails are decoded directly, GIF/video documents fall
     * back to a downloaded first frame, and every queued file is validated
     * decodable. Items without a real preview get a gray placeholder and
     * preview:false + preview_source:"placeholder" — never a silent drop,
     * and image order always matches list order (each image is also
     * labelled with its media_id for the model).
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
            o.put("document_id", document.id);
            o.put("kind", kind);
            JSONObject pack = stickerPackJson(account, document, item);
            if (pack != null) {
                o.put("pack", pack);
            }
            if (!item.description.isEmpty()) {
                o.put("description", item.description);
            }
            list.put(o);
        }
        // Kick off all downloads first so they run in parallel.
        for (VeloAiMedia.Item item : registered) {
            if (thumbFile(account, item.document) == null) {
                requestThumbDownload(account, item.document);
                // No usable thumb at all: for GIF/video, download the
                // document itself (bounded size) for a first-frame preview.
                if (("gif".equals(item.kind) || "video".equals(item.kind))
                        && item.document.size > 0
                        && item.document.size <= 8 * 1024 * 1024
                        && usableThumb(item.document) == null) {
                    try {
                        FileLoader.getInstance(account).loadFile(
                                item.document, null, 0, 1);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        // velo36: the old ~20 s preview budget WAS the search_gifs
        // 20.8 s latency. Stripped (inline) thumbnails decode instantly
        // and are tried before waiting; the total wait budget is now
        // 6 s, and items without a preview still report preview:false
        // honestly instead of holding the whole call hostage.
        long overallDeadline = System.currentTimeMillis() + 6000;
        for (int i = 0; i < registered.size(); i++) {
            VeloAiMedia.Item item = registered.get(i);
            File preview = thumbFile(account, item.document);
            String source = preview != null ? "thumb" : null;
            if (preview == null) {
                preview = strippedPreviewFile(item.document);
                if (preview != null && isDecodableImage(preview)) {
                    source = "stripped_thumb";
                } else {
                    preview = null;
                }
            }
            if (preview == null) {
                long remaining = overallDeadline - System.currentTimeMillis();
                int itemsLeft = registered.size() - i;
                long slice = Math.max(400, remaining / Math.max(1, itemsLeft));
                long itemDeadline = Math.min(overallDeadline,
                        System.currentTimeMillis() + slice);
                while (preview == null && System.currentTimeMillis() < itemDeadline) {
                    try {
                        Thread.sleep(120);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    preview = thumbFile(account, item.document);
                }
                if (preview != null) {
                    source = "thumb";
                }
            }
            if (preview == null) {
                preview = strippedPreviewFile(item.document);
                if (preview != null) {
                    source = "stripped_thumb";
                }
            }
            if (preview == null) {
                preview = documentPreviewFile(account, item);
                if (preview != null) {
                    source = "first_frame";
                }
            }
            if (preview != null && !isDecodableImage(preview)) {
                preview = null;
                source = null;
            }
            boolean hasPreview = preview != null;
            VeloAiController.getInstance().queuePendingImage(
                    hasPreview ? preview : placeholderPreviewFile(),
                    item.id + " (" + item.kind
                            + (hasPreview ? "" : ", NO preview - gray placeholder")
                            + ")");
            list.getJSONObject(i).put("preview", hasPreview);
            list.getJSONObject(i).put("preview_source",
                    hasPreview ? source : "placeholder");
        }
        return list;
    }

    /** Best non-stripped thumbnail size of a document, or null. */
    private static TLRPC.PhotoSize usableThumb(TLRPC.Document document) {
        if (document == null || document.thumbs == null || document.thumbs.isEmpty()) {
            return null;
        }
        return FileLoader.getClosestPhotoSizeWithSize(
                document.thumbs, 320, false, null, true);
    }

    /** Downloaded non-stripped thumbnail file of a document, or null. */
    private static File thumbFile(int account, TLRPC.Document document) {
        try {
            if (document == null || document.thumbs == null) {
                return null;
            }
            TLRPC.PhotoSize best = usableThumb(document);
            if (best != null) {
                File file = FileLoader.getInstance(account).getPathToAttach(best, true);
                if (file != null && file.isFile() && file.length() > 0) {
                    return file;
                }
            }
            // Any other downloaded non-stripped thumb beats waiting.
            for (TLRPC.PhotoSize thumb : document.thumbs) {
                if (thumb == null || thumb instanceof TLRPC.TL_photoStrippedSize
                        || thumb instanceof TLRPC.TL_photoSizeEmpty
                        || thumb instanceof TLRPC.TL_photoPathSize) {
                    continue;
                }
                File file = FileLoader.getInstance(account).getPathToAttach(thumb, true);
                if (file != null && file.isFile() && file.length() > 0) {
                    return file;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Decodes a stripped (inline) thumbnail directly to a JPEG file. */
    private static File strippedPreviewFile(TLRPC.Document document) {
        try {
            if (document == null || document.thumbs == null) {
                return null;
            }
            TLRPC.TL_photoStrippedSize stripped =
                    FileLoader.getStrippedPhotoSize(document.thumbs);
            if (stripped == null || stripped.bytes == null) {
                return null;
            }
            Bitmap bitmap = ImageLoader.getStrippedPhotoBitmap(stripped.bytes, "b");
            if (bitmap == null) {
                return null;
            }
            return writePreviewJpeg(bitmap, "velo_ai_stripped_" + document.id + ".jpg");
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * First-frame preview from the downloaded document itself: image/GIF
     * documents decode directly, video documents via MediaMetadataRetriever.
     * Returns null when the document is not downloaded or not decodable
     * (e.g. animated .tgs stickers) — caller reports preview:false.
     */
    private static File documentPreviewFile(int account, VeloAiMedia.Item item) {
        try {
            TLRPC.Document document = item.document;
            if (document == null) {
                return null;
            }
            File file = FileLoader.getInstance(account).getPathToAttach(document, true);
            if (file == null || !file.isFile() || file.length() == 0) {
                return null;
            }
            String mime = document.mime_type == null ? "" : document.mime_type;
            if (mime.startsWith("image/") || "sticker".equals(item.kind)
                    || "gif".equals(item.kind)) {
                Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath());
                if (bitmap == null) {
                    return null;
                }
                return writePreviewJpeg(bitmap,
                        "velo_ai_frame_" + document.id + ".jpg");
            }
            if (mime.startsWith("video/") || "video".equals(item.kind)) {
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                try {
                    retriever.setDataSource(file.getAbsolutePath());
                    Bitmap bitmap = retriever.getFrameAtTime(0,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    if (bitmap == null) {
                        return null;
                    }
                    return writePreviewJpeg(bitmap,
                            "velo_ai_frame_" + document.id + ".jpg");
                } finally {
                    try {
                        retriever.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable e) {
            return null;
        }
        return null;
    }

    /** Writes a bitmap as JPEG, transparency composited onto mid-gray. */
    private static File writePreviewJpeg(Bitmap bitmap, String name) {
        try {
            Bitmap flat = Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(),
                    Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(flat);
            canvas.drawColor(0xFF808080);
            canvas.drawBitmap(bitmap, 0, 0, null);
            File file = new File(ApplicationLoader.applicationContext.getCacheDir(),
                    name);
            try (FileOutputStream out = new FileOutputStream(file)) {
                flat.compress(Bitmap.CompressFormat.JPEG, 85, out);
            }
            return file.isFile() && file.length() > 0 ? file : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /** True when the file's image bounds decode (never queue broken files). */
    private static boolean isDecodableImage(File file) {
        try {
            if (file == null || !file.isFile() || file.length() == 0) {
                return false;
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            return bounds.outWidth > 0 && bounds.outHeight > 0;
        } catch (Throwable e) {
            return false;
        }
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
            TLRPC.PhotoSize thumb = usableThumb(document);
            if (thumb == null) {
                return;
            }
            FileLoader.getInstance(account).loadFile(
                    ImageLocation.getForDocument(thumb, document), document, null, 0, 1);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // velo36: sticker packs. A sticker document's attribute carries its
    // stickerset (id/access_hash or short_name); resolving that set
    // gives pack title/short_name and the sticker's index inside the
    // pack, so "first sticker of pack X" is deterministic. Sets are
    // cached per account+set-id after the first fetch.
    // ------------------------------------------------------------------
    private static final java.util.concurrent.ConcurrentHashMap<String,
            TLRPC.TL_messages_stickerSet> STICKER_SET_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static TLRPC.TL_messages_stickerSet fetchStickerSet(
            int account, TLRPC.InputStickerSet input) {
        if (input == null) {
            return null;
        }
        String key = account + ":" + (input.id != 0
                ? "id" + input.id : "name" + input.short_name);
        TLRPC.TL_messages_stickerSet cached = STICKER_SET_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            MediaDataController controller =
                    MediaDataController.getInstance(account);
            TLRPC.TL_messages_stickerSet local = input.id != 0
                    ? controller.getStickerSetById(input.id)
                    : controller.getStickerSetByName(input.short_name);
            if (local != null && local.set != null
                    && local.documents != null
                    && !local.documents.isEmpty()) {
                STICKER_SET_CACHE.put(key, local);
                return local;
            }
        } catch (Throwable ignored) {
        }
        TLRPC.TL_messages_getStickerSet req =
                new TLRPC.TL_messages_getStickerSet();
        req.stickerset = input;
        req.hash = 0;
        SyncResult result = sendSync(account, req, 20);
        if (result.error == null
                && result.response instanceof TLRPC.TL_messages_stickerSet) {
            TLRPC.TL_messages_stickerSet set =
                    (TLRPC.TL_messages_stickerSet) result.response;
            STICKER_SET_CACHE.put(key, set);
            if (set.set != null) {
                STICKER_SET_CACHE.put(
                        account + ":id" + set.set.id, set);
                if (set.set.short_name != null) {
                    STICKER_SET_CACHE.put(
                            account + ":name" + set.set.short_name, set);
                }
            }
            return set;
        }
        return null;
    }

    /**
     * Pack metadata JSON for one sticker document, or null when the
     * document has no stickerset. Also records it on the media item.
     */
    public static JSONObject stickerPackJson(int account,
            TLRPC.Document document, VeloAiMedia.Item item) {
        try {
            if (document == null || document.attributes == null) {
                return null;
            }
            TLRPC.DocumentAttribute stickerAttr = null;
            for (TLRPC.DocumentAttribute attr : document.attributes) {
                if (attr instanceof TLRPC.TL_documentAttributeSticker) {
                    stickerAttr = attr;
                    break;
                }
            }
            if (stickerAttr == null || stickerAttr.stickerset == null
                    || stickerAttr.stickerset instanceof
                            TLRPC.TL_inputStickerSetEmpty) {
                return null;
            }
            TLRPC.TL_messages_stickerSet set = fetchStickerSet(
                    account, stickerAttr.stickerset);
            JSONObject pack = new JSONObject();
            long packId = stickerAttr.stickerset.id;
            String title = "";
            String shortName = stickerAttr.stickerset.short_name == null
                    ? "" : stickerAttr.stickerset.short_name;
            int index = -1;
            int count = 0;
            if (set != null && set.set != null) {
                packId = set.set.id;
                title = set.set.title == null ? "" : set.set.title;
                shortName = set.set.short_name == null
                        ? shortName : set.set.short_name;
                count = set.set.count;
                if (set.documents != null) {
                    count = Math.max(count, set.documents.size());
                    for (int i = 0; i < set.documents.size(); i++) {
                        if (set.documents.get(i).id == document.id) {
                            index = i;
                            break;
                        }
                    }
                }
            }
            pack.put("id", packId);
            pack.put("title", title);
            pack.put("short_name", shortName);
            pack.put("count", count);
            pack.put("index", index);
            if (item != null) {
                VeloAiMedia.setPackInfo(item, packId, title, shortName, index);
            }
            return pack;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * velo36 NEW tool: installed sticker packs in pack order, each with
     * its stickers in pack order and stable doc<document_id> media_ids.
     */
    private static String listStickerPacks(JSONObject args, int account)
            throws Exception {
        String wanted = args.optString("pack", "").trim()
                .toLowerCase(Locale.US);
        int limitPacks = Math.max(1, Math.min(100,
                args.optInt("limit_packs", 20)));
        int limitStickers = Math.max(1, Math.min(200,
                args.optInt("limit_stickers", 50)));
        // Installed sets straight from the server (hash=0: never a
        // not-modified empty answer on a cold account).
        TLRPC.TL_messages_getAllStickers req =
                new TLRPC.TL_messages_getAllStickers();
        req.hash = 0;
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null
                || !(result.response instanceof TLRPC.TL_messages_allStickers)) {
            return error("could not list sticker packs"
                    + (result.error != null ? ": " + result.error.text : ""));
        }
        TLRPC.TL_messages_allStickers all =
                (TLRPC.TL_messages_allStickers) result.response;
        JSONArray packs = new JSONArray();
        int totalPacks = 0;
        for (TLRPC.StickerSet setInfo : all.sets) {
            if (setInfo == null || setInfo.masks || setInfo.emojis) {
                continue;
            }
            totalPacks++;
            if (!wanted.isEmpty()) {
                String title = setInfo.title == null ? ""
                        : setInfo.title.toLowerCase(Locale.US);
                String shortName = setInfo.short_name == null ? ""
                        : setInfo.short_name.toLowerCase(Locale.US);
                if (!title.equals(wanted) && !shortName.equals(wanted)
                        && !title.contains(wanted)) {
                    continue;
                }
            }
            if (packs.length() >= limitPacks) {
                continue;
            }
            TLRPC.TL_inputStickerSetID input =
                    new TLRPC.TL_inputStickerSetID();
            input.id = setInfo.id;
            input.access_hash = setInfo.access_hash;
            TLRPC.TL_messages_stickerSet set =
                    fetchStickerSet(account, input);
            JSONObject pack = new JSONObject();
            pack.put("id", setInfo.id);
            pack.put("title", setInfo.title == null ? "" : setInfo.title);
            pack.put("short_name",
                    setInfo.short_name == null ? "" : setInfo.short_name);
            pack.put("count", setInfo.count);
            pack.put("installed", setInfo.installed);
            pack.put("archived", setInfo.archived);
            pack.put("official", setInfo.official);
            JSONArray stickers = new JSONArray();
            if (set != null && set.documents != null) {
                int index = 0;
                for (TLRPC.Document document : set.documents) {
                    if (stickers.length() >= limitStickers) {
                        break;
                    }
                    VeloAiMedia.Item item = VeloAiMedia.register("sticker",
                            VeloAiMedia.describeDocument(document), null,
                            document, null, "");
                    VeloAiMedia.setPackInfo(item, setInfo.id,
                            setInfo.title, setInfo.short_name, index);
                    JSONObject o = new JSONObject();
                    o.put("media_id", item.id);
                    o.put("document_id", document.id);
                    o.put("pack_index", index);
                    o.put("alt", VeloAiMedia.describeDocument(document));
                    stickers.put(o);
                    index++;
                }
                pack.put("count", Math.max(setInfo.count,
                        set.documents.size()));
            }
            pack.put("stickers", stickers);
            packs.put(pack);
        }
        JSONObject data = new JSONObject();
        data.put("packs", packs);
        data.put("total_packs", totalPacks);
        data.put("note", "stickers are in pack order; the first sticker "
                + "of a pack is stickers[0] (pack_index 0). media_id is "
                + "stable (doc<document_id>) across calls; send with "
                + "send_sticker{chat, media_id}");
        return ok(data);
    }

    /**
     * Direct server fetch of recent stickers (velo36 cold fix):
     * MediaDataController.loadRecents is cache-first, throttled to one
     * network load per hour, and asynchronous \u2014 on a cold account
     * the first list_recent_stickers reported "no recent stickers"
     * while recents existed. messages.getRecentStickers with hash=0
     * always answers with the real list.
     */
    public static ArrayList<TLRPC.Document> fetchRecentStickersDirect(
            int account) {
        TLRPC.TL_messages_getRecentStickers req =
                new TLRPC.TL_messages_getRecentStickers();
        req.hash = 0;
        req.attached = false;
        SyncResult result = sendSync(account, req, 20);
        if (result.error == null
                && result.response instanceof TLRPC.TL_messages_recentStickers) {
            return new ArrayList<>(
                    ((TLRPC.TL_messages_recentStickers) result.response)
                            .stickers);
        }
        return new ArrayList<>();
    }

    /** Direct server fetch of saved GIFs (same cold fix as stickers). */
    public static ArrayList<TLRPC.Document> fetchSavedGifsDirect(
            int account) {
        TLRPC.TL_messages_getSavedGifs req =
                new TLRPC.TL_messages_getSavedGifs();
        req.hash = 0;
        SyncResult result = sendSync(account, req, 20);
        if (result.error == null
                && result.response instanceof TLRPC.TL_messages_savedGifs) {
            return new ArrayList<>(
                    ((TLRPC.TL_messages_savedGifs) result.response).gifs);
        }
        return new ArrayList<>();
    }

    private static String listRecentStickers(JSONObject args, int account) throws Exception {
        int limit = Math.max(1, Math.min(24, args.optInt("limit", 12)));
        MediaDataController controller = MediaDataController.getInstance(account);
        ArrayList<TLRPC.Document> stickers = controller.getRecentStickers(
                MediaDataController.TYPE_IMAGE);
        if (stickers == null || stickers.isEmpty()) {
            // velo36: direct server fetch instead of the throttled
            // async cache load that false-emptied on cold accounts.
            stickers = fetchRecentStickersDirect(account);
        }
        if (stickers == null || stickers.isEmpty()) {
            return error("no recent stickers on this account", "empty");
        }
        JSONArray list = registerDocumentsWithPreviews(account, stickers, limit);
        JSONObject data = new JSONObject();
        data.put("stickers", list);
        data.put("note", "each preview image is labelled with its media_id; "
                + "preview:false means a gray placeholder (do not judge that item by its image); "
                + "send one with send_sticker + media_id");
        return ok(data);
    }

    private static String listSavedGifs(JSONObject args, int account) throws Exception {
        int limit = Math.max(1, Math.min(24, args.optInt("limit", 12)));
        MediaDataController controller = MediaDataController.getInstance(account);
        ArrayList<TLRPC.Document> gifs = controller.getRecentGifs();
        if (gifs == null || gifs.isEmpty()) {
            gifs = fetchSavedGifsDirect(account);
        }
        if (gifs == null || gifs.isEmpty()) {
            return error("no saved GIFs on this account; use search_gifs",
                    "empty");
        }
        JSONArray list = registerDocumentsWithPreviews(account, gifs, limit);
        JSONObject data = new JSONObject();
        data.put("gifs", list);
        data.put("note", "each preview image is labelled with its media_id; "
                + "preview:false means a gray placeholder (do not judge that item by its image); "
                + "send one with send_gif + media_id");
        return ok(data);
    }

    // velo36: GIF bot resolution and results are cached (bot per
    // account, results per account+query for 5 minutes) so repeat
    // searches do not re-resolve/re-query; first call is bounded by
    // the inline-bot request timeout and reports it honestly.
    private static final java.util.concurrent.ConcurrentHashMap<Integer,
            TLRPC.User> GIF_BOT_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String,
            Object[]> GIF_RESULT_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String searchGifs(JSONObject args, int account) throws Exception {
        String query = args.getString("query");
        int limit = Math.max(1, Math.min(24, args.optInt("limit", 12)));
        String cacheKey = account + ":" + query.toLowerCase(Locale.US).trim();
        Object[] cached = GIF_RESULT_CACHE.get(cacheKey);
        ArrayList<TLRPC.Document> documents = null;
        boolean fromCache = false;
        if (cached != null
                && System.currentTimeMillis() - (Long) cached[0] < 300000) {
            @SuppressWarnings("unchecked")
            ArrayList<TLRPC.Document> hit =
                    (ArrayList<TLRPC.Document>) cached[1];
            documents = new ArrayList<>(hit);
            fromCache = true;
        }
        if (documents == null) {
            TLRPC.User botUser = GIF_BOT_CACHE.get(account);
            if (botUser == null) {
                String botUsername = MessagesController
                        .getInstance(account).gifSearchBot;
                if (botUsername == null || botUsername.isEmpty()) {
                    botUsername = "gif";
                }
                Resolved bot = resolveChat(account, botUsername);
                if (bot.user == null) {
                    return error("GIF search bot @" + botUsername
                            + " not found", "not_found");
                }
                botUser = bot.user;
                GIF_BOT_CACHE.put(account, botUser);
            }
            TLRPC.TL_messages_getInlineBotResults req =
                    new TLRPC.TL_messages_getInlineBotResults();
            req.query = query;
            req.bot = MessagesController.getInstance(account)
                    .getInputUser(botUser);
            req.offset = "";
            req.peer = new TLRPC.TL_inputPeerEmpty();
            SyncResult result = sendSync(account, req, 20);
            if (result.error != null
                    || !(result.response instanceof TLRPC.messages_BotResults)) {
                String text = result.error != null
                        ? result.error.text : "no response";
                boolean timeout = text != null
                        && text.toLowerCase(Locale.US).contains("timeout");
                return error("GIF search failed: " + text,
                        timeout ? "timeout" : "telegram_error");
            }
            TLRPC.messages_BotResults results =
                    (TLRPC.messages_BotResults) result.response;
            documents = new ArrayList<>();
            for (TLRPC.BotInlineResult inline : results.results) {
                if (inline.document != null) {
                    documents.add(inline.document);
                }
            }
            if (!documents.isEmpty()) {
                GIF_RESULT_CACHE.put(cacheKey, new Object[]{
                        System.currentTimeMillis(),
                        new ArrayList<>(documents)});
            }
        }
        if (documents.isEmpty()) {
            return error("no GIFs found for \"" + query + "\"", "empty");
        }
        JSONArray list = registerDocumentsWithPreviews(account, documents, limit);
        JSONObject data = new JSONObject();
        data.put("gifs", list);
        data.put("cached", fromCache);
        data.put("note", "each preview image is labelled with its media_id; "
                + "preview:false means a gray placeholder (do not judge that item by its image); "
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
        Resolved base = resolveChatOrCurrent(account, args.optString("chat", ""));
        String caption = args.optString("caption", "");
        if (base.isVeloAi()) {
            boolean done = appendItemToVeloChat(account, item, caption);
            if (!done) {
                return error("could not put media " + item.id + " into the Velo-AI chat");
            }
            JSONObject data = new JSONObject();
            data.put("sent", true);
            data.put("media_id", item.id);
            data.put("chat", "Velo-AI");
            data.put("verified", true);
            return ok(data);
        }
        Resolved r = resolveDirectTarget(account, base, args);
        String paidError = paidStarsConsentError(r, args);
        if (paidError != null) {
            return error(paidError);
        }
        String monoError = monoSenderRequiredError(r);
        if (monoError != null) {
            return error(monoError);
        }
        String navNote = maybeOpenVisibly(account, r);
        JSONObject data = new JSONObject();
        data.put("sent", true);
        data.put("media_id", item.id);
        data.put("kind", sticker ? "sticker" : "gif");
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        if (item.document instanceof TLRPC.TL_document) {
            // Raw sendMedia with the existing document: server-verified.
            TLRPC.InputMedia media = inputMediaForItem(account, item);
            if (media == null) {
                return error("could not build media for " + item.id);
            }
            SendOutcome outcome = sendMediaVerified(account, r, media,
                    sticker ? "" : caption, args.optInt("reply_to", 0), sticker);
            if (outcome.error != null) {
                return error("could not send to " + r.title + ": " + outcome.error);
            }
            putSendVerification(data, outcome);
        } else {
            // Local file only: go through Saved Messages + forward, and
            // count what actually landed.
            int savedId = sendItemToSaved(account, item, caption);
            if (savedId == 0) {
                return error("could not upload media " + item.id);
            }
            TLRPC.TL_messages_forwardMessages req =
                    new TLRPC.TL_messages_forwardMessages();
            req.from_peer = new TLRPC.TL_inputPeerEmpty();
            req.to_peer = r.inputPeer;
            req.id.add(savedId);
            req.random_id.add(Utilities.random.nextLong());
            req.drop_author = true;
            TLRPC.InputReplyTo reply = replyInputFor(account, r, 0);
            if (reply != null) {
                req.reply_to = reply;
            }
            if (r.paidStars > 0) {
                req.flags |= 2097152; // allow_paid_stars present (FLAG_21)
                req.allow_paid_stars = r.paidStars;
            }
            SyncResult result = sendSync(account, req, 30);
            if (result.error != null) {
                return error("could not send: " + result.error.text);
            }
            ArrayList<Integer> landed = new ArrayList<>();
            if (result.response instanceof TLRPC.Updates) {
                TLRPC.Updates updates = (TLRPC.Updates) result.response;
                landed = newMessageIdsFromUpdates(updates);
                processUpdatesAsync(account, updates);
            }
            if (landed.isEmpty()) {
                return error("media reached Saved Messages but nothing landed in "
                        + r.title);
            }
            data.put("message_id", landed.get(0));
            data.put("verified", true);
        }
        putNavNote(data, navNote);
        return ok(data);
    }

    // ------------------------------------------------------------------
    // Tools: reactions / buttons / join
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // velo38 reactions: allowed set first, then a validated react.
    //
    // The old react was blind emoji-only: it sent whatever emoji it
    // was given (channel restrictions, custom emoji and paid stars
    // were invisible) and claimed verified=true on any Updates
    // response. Now get_allowed_reactions computes the chat's real
    // restriction (global available reactions x ChatFull
    // available_reactions), react validates against that set BEFORE
    // sending, merges with the user's existing chosen reactions,
    // and verifies by re-fetching the message.
    // ------------------------------------------------------------------

    /** Computed allowed-reaction set for one resolved chat. */
    private static class AllowedReactions {
        Resolved r;
        /** all | some | none */
        String mode = "all";
        /** server | cache | default_private */
        String source = "server";
        JSONArray allowed = new JSONArray();
        /** Arbitrary custom emoji allowed (not just listed ids). */
        boolean customAllowed;
        boolean paidAvailable;
        int reactionsLimit;
        String globalError;
        final ArrayList<TLRPC.TL_availableReaction> global =
                new ArrayList<>();
        final HashMap<String, TLRPC.TL_availableReaction> globalByEmoji =
                new HashMap<>();
        /** Canonical allowed emoji (mode all: enabled global only). */
        final HashSet<String> allowedEmoji = new HashSet<>();
        /** Custom ids explicitly listed (mode some). */
        final HashSet<Long> allowedCustomIds = new HashSet<>();

        JSONObject summaryJson(int account) throws Exception {
            JSONObject data = new JSONObject();
            data.put("account", account);
            data.put("chat_id", r.dialogId);
            data.put("chat", r.title);
            data.put("chat_type", r.type);
            data.put("direct", r.direct);
            data.put("mode", mode);
            data.put("source", source);
            data.put("allowed_reactions", allowed);
            data.put("custom_emoji_allowed", customAllowed);
            if (customAllowed) {
                data.put("custom_requires_premium", true);
                data.put("custom_note", "arbitrary custom emoji "
                        + "reactions require Telegram Premium; "
                        + "custom ids listed in allowed_reactions "
                        + "(mode=some) do not");
            } else if (!allowedCustomIds.isEmpty()) {
                data.put("custom_note", "only the custom_emoji_id "
                        + "values listed in allowed_reactions are "
                        + "allowed in this chat");
            }
            data.put("paid_reactions_available", paidAvailable);
            data.put("max_user_reactions", MessagesController
                    .getInstance(account).getMaxUserReactionsCount());
            data.put("reactions_limit", reactionsLimit);
            if (globalError != null) {
                data.put("global_reactions_error", globalError);
            }
            return data;
        }
    }

    private static String errorWithExtras(String message, String code,
                                          JSONObject extras) {
        try {
            JSONObject data = extras == null ? new JSONObject() : extras;
            data.put("ok", false);
            data.put("error", message == null ? "failed" : message);
            data.put("code", code);
            return data.toString();
        } catch (Exception e) {
            return error(message, code);
        }
    }

    /** Resolves chat + direct target; Velo-AI is never a target. */
    private static Resolved resolveReactionChat(int account,
                                                JSONObject args)
            throws Exception {
        Resolved base = resolveChatOrCurrent(account,
                args.optString("chat", ""));
        Resolved r = resolveDirectTarget(account, base, args);
        if (r.isVeloAi()) {
            throw new Exception("reactions in the Velo-AI chat "
                    + "itself are not possible (it is local only)");
        }
        if (r.inputPeer == null) {
            r.inputPeer = MessagesController.getInstance(account)
                    .getInputPeer(r.dialogId);
        }
        if (r.inputPeer == null) {
            throw new Exception("could not resolve peer for "
                    + r.title);
        }
        return r;
    }

    /**
     * Global available reactions (messages.getAvailableReactions,
     * hash=0 = full list). Enabled means !inactive; premium/title
     * are kept for the output. Failure is recorded, not guessed:
     * modes that need the global list (all / private) then error,
     * while some/none can still answer from the chat restriction.
     */
    private static void fetchGlobalReactions(int account,
                                             AllowedReactions out) {
        TLRPC.TL_messages_getAvailableReactions req =
                new TLRPC.TL_messages_getAvailableReactions();
        req.hash = 0;
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null) {
            out.globalError = result.error.text;
            return;
        }
        if (!(result.response
                instanceof TLRPC.TL_messages_availableReactions)) {
            out.globalError = "unexpected available-reactions "
                    + "response: " + (result.response == null
                    ? "null" : result.response.getClass()
                    .getSimpleName());
            return;
        }
        TLRPC.TL_messages_availableReactions available =
                (TLRPC.TL_messages_availableReactions) result.response;
        if (available.reactions != null) {
            for (TLRPC.TL_availableReaction reaction
                    : available.reactions) {
                if (reaction == null || reaction.reaction == null) {
                    continue;
                }
                out.global.add(reaction);
                out.globalByEmoji.put(reaction.reaction, reaction);
            }
        }
        if (out.global.isEmpty()) {
            out.globalError = "Telegram returned an empty "
                    + "available-reactions list";
        }
    }

    private static JSONObject emojiReactionEntry(String emoji,
            TLRPC.TL_availableReaction globalEntry) throws Exception {
        JSONObject entry = new JSONObject();
        entry.put("type", "emoji");
        entry.put("emoji", emoji);
        entry.put("title", globalEntry == null
                || globalEntry.title == null ? "" : globalEntry.title);
        entry.put("premium",
                globalEntry != null && globalEntry.premium);
        // Not in the global list at all = inactive/removed.
        entry.put("inactive",
                globalEntry == null || globalEntry.inactive);
        entry.put("enabled",
                globalEntry != null && !globalEntry.inactive);
        return entry;
    }

    private static JSONObject customReactionEntry(long documentId)
            throws Exception {
        JSONObject entry = new JSONObject();
        entry.put("type", "custom_emoji");
        // String: document ids exceed JSON number precision.
        entry.put("custom_emoji_id", String.valueOf(documentId));
        return entry;
    }

    /** Enabled global emoji as the allowed list (mode all/private). */
    private static void fillAllowedFromGlobal(AllowedReactions out)
            throws Exception {
        for (TLRPC.TL_availableReaction reaction : out.global) {
            if (reaction.inactive) {
                continue;
            }
            out.allowed.put(emojiReactionEntry(reaction.reaction,
                    reaction));
            out.allowedEmoji.add(reaction.reaction);
        }
    }

    /**
     * The chat's real allowed set. Group/channel/monoforum: fresh
     * ChatFull from the server (putChatFull); on error the cached
     * ChatFull (source=cache); neither = error, never a guessed
     * "all" for a channel. User/bot/saved: mode all,
     * source default_private. Matrix: none -> [] (+paid when
     * paid_reactions_available); some -> the listed reactions
     * verbatim (inactive flagged); all in a broadcast channel ->
     * enabled global only, custom only when allow_custom; all
     * elsewhere -> enabled global + arbitrary custom emoji.
     */
    private static AllowedReactions computeAllowedReactions(
            int account, Resolved r) throws Exception {
        AllowedReactions out = new AllowedReactions();
        out.r = r;
        fetchGlobalReactions(account, out);
        if (r.chat == null) {
            // Private / bot / Saved Messages: no chat restriction.
            out.mode = "all";
            out.source = "default_private";
            out.customAllowed = true;
            out.paidAvailable = false;
            if (out.global.isEmpty()) {
                throw new Exception("could not load the global "
                        + "available reactions: " + out.globalError);
            }
            fillAllowedFromGlobal(out);
            return out;
        }
        TLRPC.Chat chat = r.chat;
        MessagesController controller =
                MessagesController.getInstance(account);
        TLRPC.ChatFull full = null;
        String freshError = null;
        TLObject req;
        if (ChatObject.isChannel(chat)) {
            TLRPC.TL_channels_getFullChannel get =
                    new TLRPC.TL_channels_getFullChannel();
            get.channel = MessagesController.getInputChannel(chat);
            req = get;
        } else {
            TLRPC.TL_messages_getFullChat get =
                    new TLRPC.TL_messages_getFullChat();
            get.chat_id = chat.id;
            req = get;
        }
        SyncResult result = sendSync(account, req, 25);
        if (result.response instanceof TLRPC.TL_messages_chatFull) {
            TLRPC.TL_messages_chatFull chatFull =
                    (TLRPC.TL_messages_chatFull) result.response;
            controller.putUsers(chatFull.users, false);
            controller.putChats(chatFull.chats, false);
            if (chatFull.full_chat != null
                    && chatFull.full_chat.available_reactions
                            != null) {
                full = chatFull.full_chat;
                controller.putChatFull(full);
                out.source = "server";
                TLRPC.Chat fresh = controller.getChat(chat.id);
                if (fresh != null) {
                    r.chat = fresh;
                    chat = fresh;
                }
            } else {
                freshError = "server returned no reaction "
                        + "restriction for this chat";
            }
        } else {
            freshError = result.error != null ? result.error.text
                    : "unexpected full-chat response";
        }
        if (full == null) {
            TLRPC.ChatFull cached = controller.getChatFull(chat.id);
            if (cached != null
                    && cached.available_reactions != null) {
                full = cached;
                out.source = "cache";
            } else {
                throw new Exception("could not load the reaction "
                        + "restriction of " + r.title + " ("
                        + freshError + ") and no cached restriction "
                        + "exists; refusing to guess which "
                        + "reactions are allowed");
            }
        }
        out.paidAvailable = full.paid_reactions_available;
        out.reactionsLimit = full.reactions_limit;
        boolean broadcastChannel = chat.broadcast && !chat.megagroup
                && !chat.monoforum;
        if (full.available_reactions
                instanceof TLRPC.TL_chatReactionsNone) {
            out.mode = "none";
            out.customAllowed = false;
        } else if (full.available_reactions
                instanceof TLRPC.TL_chatReactionsSome) {
            out.mode = "some";
            out.customAllowed = false;
            TLRPC.TL_chatReactionsSome some =
                    (TLRPC.TL_chatReactionsSome)
                            full.available_reactions;
            if (some.reactions != null) {
                for (TLRPC.Reaction reaction : some.reactions) {
                    if (reaction instanceof TLRPC.TL_reactionEmoji) {
                        String emoji = ((TLRPC.TL_reactionEmoji)
                                reaction).emoticon;
                        if (emoji == null) {
                            continue;
                        }
                        out.allowed.put(emojiReactionEntry(emoji,
                                out.globalByEmoji.get(emoji)));
                        out.allowedEmoji.add(emoji);
                    } else if (reaction
                            instanceof TLRPC.TL_reactionCustomEmoji) {
                        long id = ((TLRPC.TL_reactionCustomEmoji)
                                reaction).document_id;
                        out.allowed.put(customReactionEntry(id));
                        out.allowedCustomIds.add(id);
                    } else if (reaction
                            instanceof TLRPC.TL_reactionPaid) {
                        JSONObject entry = new JSONObject();
                        entry.put("type", "paid");
                        out.allowed.put(entry);
                        out.paidAvailable = true;
                    }
                }
            }
        } else if (full.available_reactions
                instanceof TLRPC.TL_chatReactionsAll) {
            out.mode = "all";
            TLRPC.TL_chatReactionsAll all =
                    (TLRPC.TL_chatReactionsAll)
                            full.available_reactions;
            out.customAllowed = !broadcastChannel || all.allow_custom;
            if (out.global.isEmpty()) {
                throw new Exception("could not load the global "
                        + "available reactions: " + out.globalError);
            }
            fillAllowedFromGlobal(out);
        } else {
            throw new Exception("unknown reaction restriction type "
                    + "for " + r.title + ": "
                    + full.available_reactions.getClass()
                            .getSimpleName());
        }
        return out;
    }

    /** One fetched message, or the server error that stopped it. */
    private static class FetchedMessage {
        TLRPC.Message message;
        String error;
    }

    /**
     * Fetches one message of this chat from the server and checks
     * it really belongs to the chat (non-channel message ids are
     * account-global, so an id from another chat must not match).
     */
    private static FetchedMessage fetchOneMessage(int account,
                                                  Resolved r,
                                                  int messageId) {
        FetchedMessage out = new FetchedMessage();
        TLObject req;
        if (r.isChannel()) {
            TLRPC.TL_channels_getMessages get =
                    new TLRPC.TL_channels_getMessages();
            get.channel = MessagesController.getInputChannel(r.chat);
            get.id.add(messageId);
            req = get;
        } else {
            TLRPC.TL_messages_getMessages get =
                    new TLRPC.TL_messages_getMessages();
            get.id.add(messageId);
            req = get;
        }
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null) {
            out.error = result.error.text;
            return out;
        }
        if (!(result.response instanceof TLRPC.messages_Messages)) {
            out.error = "unexpected get-messages response";
            return out;
        }
        TLRPC.messages_Messages messages =
                (TLRPC.messages_Messages) result.response;
        MessagesController controller =
                MessagesController.getInstance(account);
        controller.putUsers(messages.users, false);
        controller.putChats(messages.chats, false);
        if (messages.messages != null) {
            for (TLRPC.Message message : messages.messages) {
                if (message == null || message.id != messageId
                        || message instanceof TLRPC.TL_messageEmpty) {
                    continue;
                }
                if (message.peer_id != null
                        && DialogObject.getPeerDialogId(
                                message.peer_id) != r.dialogId) {
                    continue;
                }
                out.message = message;
                return out;
            }
        }
        return out;
    }

    /** Identity JSON for one reaction (emoji/custom/paid). */
    private static JSONObject reactionIdentityJson(
            TLRPC.Reaction reaction) throws Exception {
        JSONObject entry = new JSONObject();
        if (reaction instanceof TLRPC.TL_reactionEmoji) {
            entry.put("type", "emoji");
            entry.put("emoji",
                    ((TLRPC.TL_reactionEmoji) reaction).emoticon);
        } else if (reaction instanceof TLRPC.TL_reactionCustomEmoji) {
            entry.put("type", "custom_emoji");
            entry.put("custom_emoji_id", String.valueOf(
                    ((TLRPC.TL_reactionCustomEmoji) reaction)
                            .document_id));
        } else if (reaction instanceof TLRPC.TL_reactionPaid) {
            entry.put("type", "paid");
        } else {
            entry.put("type", "unknown");
        }
        return entry;
    }

    /** Current reactions of a message, paid included. */
    private static JSONArray currentReactionsJson(
            TLRPC.Message message) throws Exception {
        JSONArray out = new JSONArray();
        if (message == null || message.reactions == null
                || message.reactions.results == null) {
            return out;
        }
        for (TLRPC.ReactionCount rc : message.reactions.results) {
            if (rc == null || rc.reaction == null) {
                continue;
            }
            JSONObject entry = reactionIdentityJson(rc.reaction);
            entry.put("count", rc.count);
            entry.put("chosen_by_me", rc.chosen);
            if (rc.chosen) {
                entry.put("chosen_order", rc.chosen_order);
            }
            out.put(entry);
        }
        return out;
    }

    /** My chosen reactions, earliest chosen_order first. */
    private static ArrayList<TLRPC.ReactionCount> chosenReactions(
            TLRPC.Message message) {
        ArrayList<TLRPC.ReactionCount> chosen = new ArrayList<>();
        if (message != null && message.reactions != null
                && message.reactions.results != null) {
            for (TLRPC.ReactionCount rc
                    : message.reactions.results) {
                if (rc != null && rc.chosen && rc.reaction != null) {
                    chosen.add(rc);
                }
            }
        }
        java.util.Collections.sort(chosen, (a, b) ->
                Integer.compare(a.chosen_order, b.chosen_order));
        return chosen;
    }

    private static JSONArray chosenByMeJson(TLRPC.Message message)
            throws Exception {
        JSONArray out = new JSONArray();
        for (TLRPC.ReactionCount rc : chosenReactions(message)) {
            out.put(reactionIdentityJson(rc.reaction));
        }
        return out;
    }

    private static boolean sameReaction(TLRPC.Reaction a,
                                        TLRPC.Reaction b) {
        if (a instanceof TLRPC.TL_reactionEmoji
                && b instanceof TLRPC.TL_reactionEmoji) {
            String ea = ((TLRPC.TL_reactionEmoji) a).emoticon;
            String eb = ((TLRPC.TL_reactionEmoji) b).emoticon;
            return ea != null && ea.equals(eb);
        }
        if (a instanceof TLRPC.TL_reactionCustomEmoji
                && b instanceof TLRPC.TL_reactionCustomEmoji) {
            return ((TLRPC.TL_reactionCustomEmoji) a).document_id
                    == ((TLRPC.TL_reactionCustomEmoji) b).document_id;
        }
        return a instanceof TLRPC.TL_reactionPaid
                && b instanceof TLRPC.TL_reactionPaid;
    }

    private static String stripVariationSelector(String emoji) {
        return emoji == null ? "" : emoji.replace("\uFE0F", "");
    }

    /**
     * Canonical form of an emoji within a candidate set: exact
     * match first, then U+FE0F-insensitive (heart with/without
     * variation selector). Null when nothing matches.
     */
    private static String canonicalEmoji(String emoji,
                                         java.util.Collection<String>
                                                 candidates) {
        if (emoji == null) {
            return null;
        }
        if (candidates.contains(emoji)) {
            return emoji;
        }
        String stripped = stripVariationSelector(emoji);
        for (String candidate : candidates) {
            if (stripVariationSelector(candidate).equals(stripped)) {
                return candidate;
            }
        }
        return null;
    }


    /** Write permission for reactions, with a precise reason. */
    private static class ReactionPermission {
        boolean allowed = true;
        /** not_member | kicked | banned_reactions | banned_messages
         *  | reactions_disabled | service_message | null */
        String reason;
        String detail;
    }

    /**
     * velo39: can_react must reflect WRITE permission, not only the
     * chat's allowed-reaction set. Premium Tools reported
     * can_react=true, then react failed CHAT_WRITE_FORBIDDEN: the
     * account was not a member / was banned from reactions, which
     * the allowed set alone cannot see. Checks, in order: private
     * chats pass; creator/admin pass; left/kicked/forbidden chat;
     * personal banned_rights (send_reactions / send_messages /
     * view_messages); default_banned_rights send_reactions (groups;
     * broadcast channels bypass it exactly like ChatActivity does
     * via isChannelAndNotMegaGroup); and for channels/supergroups
     * a live channels.getParticipant(self) membership check, which
     * catches not-joined public channels and participant-level
     * bans the cached Chat object does not carry. A participant
     * fetch that fails for other reasons does not block: the send
     * itself then decides, and its error is mapped precisely.
     */
    private static ReactionPermission reactionPermission(
            int account, Resolved r) {
        ReactionPermission out = new ReactionPermission();
        TLRPC.Chat chat = r.chat;
        if (chat == null) {
            return out; // private / bot / Saved Messages
        }
        if (chat.creator || chat.admin_rights != null) {
            return out;
        }
        if (ChatObject.isKickedFromChat(chat)) {
            out.allowed = false;
            out.reason = "kicked";
            out.detail = "this account was kicked/banned from "
                    + r.title;
            return out;
        }
        if (ChatObject.isNotInChat(chat)) {
            out.allowed = false;
            out.reason = "not_member";
            out.detail = "this account is not a member of "
                    + r.title + " (left or never joined); "
                    + "Telegram refuses reactions with "
                    + "CHAT_WRITE_FORBIDDEN";
            return out;
        }
        TLRPC.TL_chatBannedRights banned = chat.banned_rights;
        if (banned != null && (banned.send_reactions
                || banned.send_messages || banned.view_messages)) {
            out.allowed = false;
            out.reason = banned.send_reactions
                    ? "banned_reactions" : "banned_messages";
            out.detail = "this account is restricted in " + r.title
                    + " (send_reactions=" + banned.send_reactions
                    + ", send_messages=" + banned.send_messages
                    + (banned.until_date > 0
                            ? ", until_date=" + banned.until_date
                            : "") + ")";
            return out;
        }
        boolean broadcast = ChatObject.isChannelAndNotMegaGroup(chat);
        // Explicit default-rights check (not canUserDoAction, which
        // also returns false when default_banned_rights is absent).
        if (!broadcast && chat.default_banned_rights != null
                && chat.default_banned_rights.send_reactions) {
            out.allowed = false;
            out.reason = "banned_reactions";
            out.detail = "reactions are disabled for members of "
                    + r.title + " (default_banned_rights "
                    + "send_reactions)";
            return out;
        }
        if (ChatObject.isChannel(chat)) {
            try {
                MessagesController controller =
                        MessagesController.getInstance(account);
                TLRPC.TL_channels_getParticipant req =
                        new TLRPC.TL_channels_getParticipant();
                req.channel = MessagesController.getInputChannel(chat);
                long selfId = UserConfig.getInstance(account)
                        .getClientUserId();
                TLRPC.User self = controller.getUser(selfId);
                req.participant = self != null
                        ? MessagesController.getInputPeer(self)
                        : new TLRPC.TL_inputPeerSelf();
                SyncResult result = sendSync(account, req, 20);
                if (result.error != null
                        && result.error.text != null
                        && result.error.text.contains(
                                "USER_NOT_PARTICIPANT")) {
                    out.allowed = false;
                    out.reason = "not_member";
                    out.detail = "this account is not a member of "
                            + r.title + " (USER_NOT_PARTICIPANT); "
                            + "Telegram refuses reactions with "
                            + "CHAT_WRITE_FORBIDDEN";
                    return out;
                }
                if (result.response
                        instanceof TLRPC.TL_channels_channelParticipant) {
                    TLRPC.ChannelParticipant participant =
                            ((TLRPC.TL_channels_channelParticipant)
                                    result.response).participant;
                    if (participant != null) {
                        if (participant.left
                                || participant instanceof
                                        TLRPC.TL_channelParticipantLeft) {
                            out.allowed = false;
                            out.reason = "not_member";
                            out.detail = "this account has left "
                                    + r.title;
                            return out;
                        }
                        TLRPC.TL_chatBannedRights pb =
                                participant.banned_rights;
                        if (pb != null && (pb.send_reactions
                                || pb.send_messages
                                || pb.view_messages)) {
                            out.allowed = false;
                            out.reason = pb.send_reactions
                                    ? "banned_reactions"
                                    : "banned_messages";
                            out.detail = "this account is "
                                    + "restricted in " + r.title
                                    + " (participant banned_rights "
                                    + "send_reactions="
                                    + pb.send_reactions
                                    + ", send_messages="
                                    + pb.send_messages + ")";
                            return out;
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Inconclusive: do not block on a failed probe.
            }
        }
        return out;
    }

    private static String getAllowedReactions(JSONObject args,
                                              int currentAccount)
            throws Exception {
        int account = accountFromArgs(args, currentAccount);
        Resolved r = resolveReactionChat(account, args);
        AllowedReactions allowed =
                computeAllowedReactions(account, r);
        JSONObject data = allowed.summaryJson(account);
        ReactionPermission permission =
                reactionPermission(account, r);
        data.put("can_react_in_chat", permission.allowed);
        if (!permission.allowed) {
            data.put("can_react_reason", permission.reason);
            data.put("can_react_detail", permission.detail);
        }
        if (args.has("message_id") && !args.isNull("message_id")) {
            int messageId = args.optInt("message_id", 0);
            if (messageId <= 0) {
                return error("message_id must be a positive integer",
                        "invalid_arguments");
            }
            FetchedMessage fetched =
                    fetchOneMessage(account, r, messageId);
            if (fetched.message == null) {
                JSONObject extras = allowed.summaryJson(account);
                extras.put("message_id", messageId);
                return errorWithExtras("message " + messageId
                        + " not found in " + r.title
                        + (fetched.error != null
                                ? " (" + fetched.error + ")" : ""),
                        "message_not_found", extras);
            }
            data.put("message_id", messageId);
            data.put("current_reactions",
                    currentReactionsJson(fetched.message));
            data.put("chosen_by_me",
                    chosenByMeJson(fetched.message));
            boolean setAllows = allowed.allowed.length() > 0
                    || allowed.customAllowed
                    || allowed.paidAvailable;
            boolean canReact = fetched.message.action == null
                    && setAllows && permission.allowed;
            data.put("can_react", canReact);
            if (!canReact) {
                data.put("can_react_reason", !permission.allowed
                        ? permission.reason
                        : fetched.message.action != null
                                ? "service_message"
                                : "reactions_disabled");
                if (!permission.allowed) {
                    data.put("can_react_detail", permission.detail);
                }
            }
        }
        // Read-only: no visible navigation side effect.
        return ok(data);
    }

    private static String reactToMessage(JSONObject args,
                                         int currentAccount)
            throws Exception {
        int account = accountFromArgs(args, currentAccount);
        int messageId = args.optInt("message_id", 0);
        if (messageId <= 0) {
            return error("message_id is required (positive integer)",
                    "invalid_arguments");
        }
        boolean emojiGiven = args.has("emoji")
                && !args.isNull("emoji");
        String emoji = emojiGiven
                ? args.optString("emoji", "").trim() : "";
        long customId = 0;
        if (args.has("custom_emoji_id")
                && !args.isNull("custom_emoji_id")) {
            Object raw = args.opt("custom_emoji_id");
            try {
                customId = raw instanceof Number
                        ? ((Number) raw).longValue()
                        : Long.parseLong(String.valueOf(raw).trim());
            } catch (Exception e) {
                return error("custom_emoji_id must be a numeric "
                        + "document id string, got \"" + raw + "\"",
                        "invalid_arguments");
            }
            if (customId <= 0) {
                return error("custom_emoji_id must be positive",
                        "invalid_arguments");
            }
        }
        long paidCount = args.has("paid_stars_count")
                && !args.isNull("paid_stars_count")
                ? args.optLong("paid_stars_count", 0) : 0;
        if (args.has("paid_stars_count")
                && !args.isNull("paid_stars_count")
                && paidCount <= 0) {
            return error("paid_stars_count must be at least 1",
                    "invalid_arguments");
        }
        if (paidCount > Integer.MAX_VALUE) {
            return error("paid_stars_count is too large",
                    "invalid_arguments");
        }
        String action = args.optString("action", "").trim()
                .toLowerCase(Locale.US);
        int targets = (!emoji.isEmpty() ? 1 : 0)
                + (customId > 0 ? 1 : 0) + (paidCount > 0 ? 1 : 0);
        if (action.isEmpty()) {
            // Backward compatible default: emoji="" clears, a
            // named reaction adds.
            action = targets > 0 ? "add" : "clear";
            if (targets == 0 && !emojiGiven) {
                return error("react needs one of emoji / "
                        + "custom_emoji_id / paid_stars_count, or "
                        + "action=clear (emoji=\"\" also clears)",
                        "invalid_arguments");
            }
        }
        if (!action.equals("add") && !action.equals("remove")
                && !action.equals("clear")) {
            return error("action must be add|remove|clear, got \""
                    + action + "\"", "invalid_arguments");
        }
        if (action.equals("add") && targets != 1) {
            return error("react add needs exactly one of emoji / "
                    + "custom_emoji_id / paid_stars_count",
                    "invalid_arguments");
        }
        if (action.equals("remove")
                && (paidCount > 0 || targets != 1)) {
            return error("react remove needs exactly one of emoji "
                    + "/ custom_emoji_id (paid reactions cannot be "
                    + "removed this way)", "invalid_arguments");
        }
        if (action.equals("clear") && targets != 0) {
            return error("react clear takes no emoji / "
                    + "custom_emoji_id / paid_stars_count",
                    "invalid_arguments");
        }
        boolean big = args.optBoolean("big", false);

        Resolved r = resolveReactionChat(account, args);
        String navNote = maybeOpenVisibly(account, r);

        // Fetch first: never react to a message that is not there.
        FetchedMessage fetched =
                fetchOneMessage(account, r, messageId);
        if (fetched.message == null) {
            return error("message " + messageId + " not found in "
                    + r.title + (fetched.error != null
                            ? " (" + fetched.error + ")" : ""),
                    "message_not_found");
        }
        TLRPC.Message message = fetched.message;

        // Allowed set: required before an add (validation), best
        // effort for remove/clear (removing your own reaction must
        // not be blocked by a restriction fetch failure).
        AllowedReactions allowed = null;
        String allowedError = null;
        try {
            allowed = computeAllowedReactions(account, r);
        } catch (Exception e) {
            allowedError = e.getMessage();
            if (action.equals("add")) {
                return error("could not verify which reactions "
                        + "are allowed in " + r.title + ": "
                        + allowedError + " (nothing was sent)",
                        "telegram_error");
            }
        }

        if (action.equals("add")) {
            ReactionPermission permission =
                    reactionPermission(account, r);
            if (!permission.allowed) {
                JSONObject extras = allowed != null
                        ? allowed.summaryJson(account)
                        : new JSONObject();
                extras.put("reacted", false);
                extras.put("can_react", false);
                extras.put("can_react_reason", permission.reason);
                if (paidCount > 0) {
                    extras.put("stars_spent", 0);
                }
                return errorWithExtras("cannot react in " + r.title
                        + ": " + permission.detail
                        + "; nothing was sent",
                        "chat_write_forbidden", extras);
            }
        }
        boolean premium = UserConfig.getInstance(account)
                .isPremium();
        TLRPC.Reaction target = null;
        String canonicalEmoji = null;
        if (!emoji.isEmpty()) {
            if (action.equals("add")) {
                canonicalEmoji = canonicalEmoji(emoji,
                        allowed.allowedEmoji);
                if (canonicalEmoji == null) {
                    JSONObject extras =
                            allowed.summaryJson(account);
                    extras.put("reacted", false);
                    return errorWithExtras("reaction \"" + emoji
                            + "\" is not allowed in " + r.title
                            + " (mode=" + allowed.mode + "); "
                            + "nothing was sent. See "
                            + "allowed_reactions.",
                            "reaction_not_allowed", extras);
                }
                TLRPC.TL_availableReaction globalEntry =
                        allowed.globalByEmoji.get(canonicalEmoji);
                if (globalEntry != null && globalEntry.premium
                        && !premium
                        && !allowed.mode.equals("some")) {
                    JSONObject extras =
                            allowed.summaryJson(account);
                    extras.put("reacted", false);
                    return errorWithExtras("reaction \""
                            + canonicalEmoji + "\" is Premium-only "
                            + "and this account is not Premium; "
                            + "nothing was sent.",
                            "premium_required", extras);
                }
            } else {
                // Remove: canonicalize against my chosen set, then
                // the allowed/global sets, else use as given.
                ArrayList<String> chosenEmoji = new ArrayList<>();
                for (TLRPC.ReactionCount rc
                        : chosenReactions(message)) {
                    if (rc.reaction
                            instanceof TLRPC.TL_reactionEmoji) {
                        chosenEmoji.add(((TLRPC.TL_reactionEmoji)
                                rc.reaction).emoticon);
                    }
                }
                canonicalEmoji = canonicalEmoji(emoji, chosenEmoji);
                if (canonicalEmoji == null && allowed != null) {
                    canonicalEmoji = canonicalEmoji(emoji,
                            allowed.allowedEmoji);
                    if (canonicalEmoji == null) {
                        canonicalEmoji = canonicalEmoji(emoji,
                                allowed.globalByEmoji.keySet());
                    }
                }
                if (canonicalEmoji == null) {
                    canonicalEmoji = emoji;
                }
            }
            TLRPC.TL_reactionEmoji reaction =
                    new TLRPC.TL_reactionEmoji();
            reaction.emoticon = canonicalEmoji;
            target = reaction;
        } else if (customId > 0) {
            if (action.equals("add")) {
                boolean listed =
                        allowed.allowedCustomIds.contains(customId);
                if (!listed && !allowed.customAllowed) {
                    JSONObject extras =
                            allowed.summaryJson(account);
                    extras.put("reacted", false);
                    return errorWithExtras("custom emoji "
                            + customId + " is not allowed in "
                            + r.title + " (mode=" + allowed.mode
                            + ", custom_emoji_allowed=false); "
                            + "nothing was sent. See "
                            + "allowed_reactions.",
                            "reaction_not_allowed", extras);
                }
                if (!listed && !premium) {
                    JSONObject extras =
                            allowed.summaryJson(account);
                    extras.put("reacted", false);
                    return errorWithExtras("arbitrary custom emoji "
                            + "reactions require Telegram Premium "
                            + "and this account is not Premium; "
                            + "nothing was sent.",
                            "premium_required", extras);
                }
            }
            TLRPC.TL_reactionCustomEmoji reaction =
                    new TLRPC.TL_reactionCustomEmoji();
            reaction.document_id = customId;
            target = reaction;
        }

        // Paid stars: availability + explicit consent, or nothing
        // is spent. Checked before any send.
        if (paidCount > 0) {
            if (!allowed.paidAvailable) {
                JSONObject extras = allowed.summaryJson(account);
                extras.put("reacted", false);
                extras.put("stars_spent", 0);
                return errorWithExtras("paid (stars) reactions are "
                        + "not available in " + r.title
                        + "; no stars were spent.",
                        "paid_reactions_unavailable", extras);
            }
            if (!args.optBoolean("allow_paid_stars", false)) {
                JSONObject extras = allowed.summaryJson(account);
                extras.put("reacted", false);
                extras.put("stars_spent", 0);
                return errorWithExtras("paid reaction would spend "
                        + paidCount + " stars; not sent. Retry "
                        + "with allow_paid_stars=true only with "
                        + "explicit consent to spend them.",
                        "paid_stars_consent_required", extras);
            }
        }

        int paidBefore = 0;
        for (TLRPC.ReactionCount rc : chosenReactions(message)) {
            if (rc.reaction instanceof TLRPC.TL_reactionPaid) {
                paidBefore = rc.count;
            }
        }
        if (message.reactions != null
                && message.reactions.results != null) {
            for (TLRPC.ReactionCount rc
                    : message.reactions.results) {
                if (rc != null && rc.reaction
                        instanceof TLRPC.TL_reactionPaid) {
                    paidBefore = rc.count;
                }
            }
        }

        SyncResult result;
        if (paidCount > 0) {
            TLRPC.TL_messages_sendPaidReaction req =
                    new TLRPC.TL_messages_sendPaidReaction();
            req.peer = r.inputPeer;
            req.msg_id = messageId;
            req.count = (int) paidCount;
            req.flags |= 1; // privacy present
            req.privacy = new TL_stars.paidReactionPrivacyDefault();
            req.random_id = Utilities.random.nextLong()
                    & 0xFFFFFFFFL
                    | ((long) ConnectionsManager
                            .getInstance(account).getCurrentTime()
                            << 32L);
            result = sendSync(account, req, 25);
        } else {
            // Merge with my existing chosen (non-paid) reactions:
            // add keeps them (cap: replace earliest chosen_order),
            // remove drops only the target, clear drops all.
            ArrayList<TLRPC.Reaction> merged = new ArrayList<>();
            for (TLRPC.ReactionCount rc : chosenReactions(message)) {
                if (!(rc.reaction instanceof TLRPC.TL_reactionPaid)) {
                    merged.add(rc.reaction);
                }
            }
            if (action.equals("clear")) {
                merged.clear();
            } else if (action.equals("remove")) {
                for (int i = merged.size() - 1; i >= 0; i--) {
                    if (sameReaction(merged.get(i), target)) {
                        merged.remove(i);
                    }
                }
            } else {
                boolean already = false;
                for (TLRPC.Reaction existing : merged) {
                    if (sameReaction(existing, target)) {
                        already = true;
                        break;
                    }
                }
                if (!already) {
                    int cap = Math.max(1, MessagesController
                            .getInstance(account)
                            .getMaxUserReactionsCount());
                    while (merged.size() >= cap) {
                        merged.remove(0);
                    }
                    merged.add(target);
                }
            }
            TLRPC.TL_messages_sendReaction req =
                    new TLRPC.TL_messages_sendReaction();
            req.peer = r.inputPeer;
            req.msg_id = messageId;
            req.big = big && action.equals("add");
            req.add_to_recent = action.equals("add");
            if (!merged.isEmpty()) {
                req.reaction.addAll(merged);
                req.flags |= 1; // reaction vector present
            }
            result = sendSync(account, req, 25);
        }
        if (result.error != null) {
            String errText = result.error.text == null
                    ? "server error" : result.error.text;
            boolean unknown = errText.equals("timeout")
                    || errText.startsWith("interrupted");
            JSONObject extras = new JSONObject();
            extras.put("reacted", unknown ? "unknown" : false);
            if (paidCount > 0) {
                extras.put("stars_spent",
                        unknown ? "unknown" : 0);
            }
            return errorWithExtras("could not react: " + errText
                    + (unknown ? " (the reaction may still have "
                            + "been applied; verify with "
                            + "get_allowed_reactions message_id="
                            + messageId + " before retrying"
                            + (paidCount > 0 ? ", a retry could "
                                    + "spend stars twice" : "")
                            + ")" : ""),
                    unknown ? "timeout"
                            : errText.contains("CHAT_WRITE_FORBIDDEN")
                                    || errText.contains(
                                            "USER_NOT_PARTICIPANT")
                                    ? "chat_write_forbidden"
                                    : "telegram_error", extras);
        }
        if (result.response instanceof TLRPC.Updates) {
            processUpdatesAsync(account,
                    (TLRPC.Updates) result.response);
        }

        // Verify by re-fetching: verified only when the intended
        // state is actually shown.
        FetchedMessage after =
                fetchOneMessage(account, r, messageId);
        JSONObject data = new JSONObject();
        data.put("reacted", true);
        data.put("action", action);
        data.put("account", account);
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        data.put("direct", r.direct);
        data.put("message_id", messageId);
        if (canonicalEmoji != null) {
            data.put("emoji", canonicalEmoji);
        } else if (customId > 0) {
            data.put("custom_emoji_id", String.valueOf(customId));
        } else if (paidCount > 0) {
            data.put("paid_stars_count", paidCount);
            data.put("stars_spent", paidCount);
        } else {
            data.put("emoji", "");
        }
        if (allowed != null) {
            data.put("mode", allowed.mode);
            data.put("source", allowed.source);
        } else if (allowedError != null) {
            data.put("allowed_check_error", allowedError);
        }
        boolean verified = false;
        if (after.message != null) {
            data.put("reactions_after",
                    currentReactionsJson(after.message));
            data.put("chosen_by_me",
                    chosenByMeJson(after.message));
            ArrayList<TLRPC.ReactionCount> chosenAfter =
                    chosenReactions(after.message);
            if (paidCount > 0) {
                for (TLRPC.ReactionCount rc : chosenAfter) {
                    if (rc.reaction
                            instanceof TLRPC.TL_reactionPaid
                            && rc.count >= paidBefore + paidCount) {
                        verified = true;
                    }
                }
            } else if (action.equals("add")) {
                for (TLRPC.ReactionCount rc : chosenAfter) {
                    if (sameReaction(rc.reaction, target)) {
                        verified = true;
                    }
                }
            } else if (action.equals("remove")) {
                verified = true;
                for (TLRPC.ReactionCount rc : chosenAfter) {
                    if (sameReaction(rc.reaction, target)) {
                        verified = false;
                    }
                }
            } else {
                verified = true;
                for (TLRPC.ReactionCount rc : chosenAfter) {
                    if (!(rc.reaction
                            instanceof TLRPC.TL_reactionPaid)) {
                        verified = false;
                    }
                }
            }
        } else {
            data.put("verify_error", "could not re-fetch the "
                    + "message to verify"
                    + (after.error != null
                            ? " (" + after.error + ")" : ""));
        }
        data.put("verified", verified);
        if (!verified && after.message != null) {
            data.put("note", "Telegram accepted the reaction but "
                    + "the re-fetched message does not show the "
                    + "intended state yet; check reactions_after");
        }
        putNavNote(data, navNote);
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
        String navNote = maybeOpenVisibly(account, r);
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
                    return pressInlineButton(account, r, messageId, button, navNote);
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
                    if (data.optBoolean("ok", false)) {
                        data.put("pressed", true);
                        data.put("button", button.text);
                        data.put("type", "reply_keyboard");
                    }
                    return data.toString();
                }
            }
            return error("button not found; read the message to see its buttons");
        }
        return error("that message has no pressable buttons");
    }

    private static String pressInlineButton(int account, Resolved r, int messageId,
                                            TL_keyboard.KeyboardInlineButton button,
                                            String navNote)
            throws Exception {
        String text = button.text == null ? "" : button.text;
        TL_keyboard.TL_inlineButtonTypeUrl url = TLKeyboardHelper.getType(
                button, TL_keyboard.TL_inlineButtonTypeUrl.class);
        if (url != null) {
            JSONObject data = new JSONObject();
            data.put("pressed", false);
            data.put("button", text);
            data.put("type", "url");
            data.put("url", url.url == null ? "" : url.url);
            data.put("note", "URL button: link returned, not opened");
            putNavNote(data, navNote);
            return ok(data);
        }
        TL_keyboard.TL_inlineButtonTypeWebView webView = TLKeyboardHelper.getType(
                button, TL_keyboard.TL_inlineButtonTypeWebView.class);
        if (webView != null) {
            JSONObject data = new JSONObject();
            data.put("pressed", false);
            data.put("button", text);
            data.put("type", "webview");
            data.put("url", webView.url == null ? "" : webView.url);
            data.put("note", "web-app button: link returned, not opened");
            putNavNote(data, navNote);
            return ok(data);
        }
        TL_keyboard.TL_inlineButtonTypeSwitchInline switchInline = TLKeyboardHelper.getType(
                button, TL_keyboard.TL_inlineButtonTypeSwitchInline.class);
        if (switchInline != null) {
            JSONObject data = new JSONObject();
            data.put("pressed", false);
            data.put("button", text);
            data.put("type", "switch_inline");
            data.put("query", switchInline.query == null ? "" : switchInline.query);
            data.put("note", "switch-inline button: not pressed; query returned");
            putNavNote(data, navNote);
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
        // Snapshot before pressing so the result can say what changed.
        ArrayList<Integer> ids = new ArrayList<>();
        ids.add(messageId);
        ArrayList<TLRPC.Message> beforeList = fetchMessages(account, r, ids);
        String beforeText = beforeList.isEmpty() ? "" : messageText(beforeList.get(0));
        String beforeButtons = beforeList.isEmpty() || buttonsJson(beforeList.get(0)) == null
                ? "" : buttonsJson(beforeList.get(0)).toString();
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
        data.put("pressed", true);
        data.put("button", text);
        data.put("chat", r.title);
        data.put("verified", true);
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
        // Read back: bots usually edit the message or send a new one.
        try {
            Thread.sleep(1200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        ArrayList<TLRPC.Message> afterList = fetchMessages(account, r, ids);
        if (!afterList.isEmpty()) {
            TLRPC.Message after = afterList.get(0);
            String afterButtons = buttonsJson(after) == null
                    ? "" : buttonsJson(after).toString();
            boolean changed = !beforeText.equals(messageText(after))
                    || !beforeButtons.equals(afterButtons);
            data.put("message_changed", changed);
            if (changed) {
                data.put("edited_message", messageJson(after, null, null));
            }
        }
        TLRPC.TL_messages_getHistory history = new TLRPC.TL_messages_getHistory();
        history.peer = r.inputPeer;
        history.limit = 5;
        SyncResult historyResult = sendSync(account, history, 25);
        if (historyResult.response instanceof TLRPC.messages_Messages) {
            TLRPC.messages_Messages messages =
                    (TLRPC.messages_Messages) historyResult.response;
            MessagesController.getInstance(account).putUsers(messages.users, false);
            MessagesController.getInstance(account).putChats(messages.chats, false);
            JSONArray newMessages = new JSONArray();
            for (TLRPC.Message m : messages.messages) {
                if (m.id > messageId) {
                    JSONObject o = new JSONObject();
                    o.put("id", m.id);
                    String snippet = messageText(m);
                    o.put("text", snippet.length() > 300
                            ? snippet.substring(0, 300) : snippet);
                    JSONObject media = mediaJson(m);
                    if (media != null) {
                        o.put("media", media);
                    }
                    JSONArray buttons = buttonsJson(m);
                    if (buttons != null) {
                        o.put("buttons", buttons);
                    }
                    newMessages.put(o);
                }
            }
            if (newMessages.length() > 0) {
                data.put("new_messages", newMessages);
            }
        }
        if (!data.has("edited_message") && !data.has("new_messages")) {
            data.put("note", "no visible change yet; read_messages to check again");
        }
        putNavNote(data, navNote);
        return ok(data);
    }

    private static String joinChat(JSONObject args, int account) throws Exception {
        String chat = args.getString("chat").trim();
        String hash = inviteHash(chat);
        SyncResult result;
        String joinedTitle = "";
        long joinedDialogId = 0;
        Resolved target = null;
        if (hash != null) {
            TLRPC.TL_messages_importChatInvite req = new TLRPC.TL_messages_importChatInvite();
            req.hash = hash;
            result = sendSync(account, req, 30);
        } else {
            target = resolveChat(account, chat);
            if (target.chat == null) {
                return error("@" + chat.replace("@", "") + " is not a channel or group");
            }
            joinedTitle = target.title;
            joinedDialogId = target.dialogId;
            if (!ChatObject.isChannel(target.chat)) {
                return error("basic groups cannot be joined by username; an invite link is needed");
            }
            if (!ChatObject.isNotInChat(target.chat)) {
                JSONObject data = new JSONObject();
                data.put("joined", true);
                data.put("already_member", true);
                data.put("chat", joinedTitle);
                data.put("chat_id", joinedDialogId);
                data.put("verified", true);
                return ok(data);
            }
            TLRPC.TL_channels_joinChannel req = new TLRPC.TL_channels_joinChannel();
            req.channel = MessagesController.getInputChannel(target.chat);
            result = sendSync(account, req, 30);
        }
        if (result.error != null) {
            String text = result.error.text == null ? "" : result.error.text;
            if (text.contains("USER_ALREADY_PARTICIPANT")) {
                JSONObject data = new JSONObject();
                data.put("joined", true);
                data.put("already_member", true);
                data.put("chat", joinedTitle);
                if (joinedDialogId != 0) {
                    data.put("chat_id", joinedDialogId);
                }
                data.put("verified", true);
                data.put("note", "server says the user is already a participant");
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
        TLRPC.Updates updates = null;
        if (result.response instanceof TLRPC.TL_chatInviteJoinResultOk) {
            updates = ((TLRPC.TL_chatInviteJoinResultOk) result.response).updates;
        } else if (result.response instanceof TLRPC.Updates) {
            updates = (TLRPC.Updates) result.response;
        } else if (result.response instanceof TLRPC.TL_chatInviteJoinResultWebView) {
            data.put("joined", false);
            data.put("chat", joinedTitle);
            data.put("note", "this chat has a guard bot check; the user must open it and pass the check");
            return ok(data);
        }
        boolean verified = false;
        if (updates != null) {
            // Process public-channel joins too, and verify membership from
            // the chat object the server returned (left=false).
            if (updates.users != null) {
                MessagesController.getInstance(account).putUsers(updates.users, false);
            }
            if (updates.chats != null) {
                MessagesController.getInstance(account).putChats(updates.chats, false);
                for (TLRPC.Chat c : updates.chats) {
                    if (joinedDialogId == 0 || c.id == -joinedDialogId) {
                        joinedDialogId = -c.id;
                        if (joinedTitle.isEmpty() && c.title != null) {
                            joinedTitle = c.title;
                        }
                        if (!c.left && !c.kicked) {
                            verified = true;
                        }
                    }
                }
            }
            processUpdatesAsync(account, updates);
        }
        if (!verified && joinedDialogId != 0) {
            TLRPC.Chat cached = MessagesController.getInstance(account)
                    .getChat(-joinedDialogId);
            verified = cached != null && !ChatObject.isNotInChat(cached);
        }
        if (!verified && joinedDialogId != 0) {
            // velo25: never report a join the server has not confirmed.
            verified = verifyMembership(account, joinedDialogId);
        }
        data.put("joined", verified);
        data.put("chat", joinedTitle);
        if (joinedDialogId != 0) {
            data.put("chat_id", joinedDialogId);
            Resolved joined = new Resolved();
            joined.dialogId = joinedDialogId;
            joined.title = joinedTitle;
            putNavNote(data, maybeOpenVisibly(account, joined));
        }
        data.put("verified", verified);
        if (!verified) {
            data.put("note", "join NOT confirmed: the server response did "
                    + "not prove membership and a follow-up participant "
                    + "check failed. Report this as not joined; do not "
                    + "claim success. Check get_chat_info / get_members "
                    + "before retrying");
        }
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

    /**
     * Fresh screenshot only (velo24): a stale shot is never returned
     * after navigation. With a chat argument the chat is
     * opened first (captureAfterNavigation); otherwise the current screen
     * is captured fresh (captureFreshScreenshot).
     */
    private static File captureFreshForChat(int account, String chatArg)
            throws Exception {
        if (chatArg != null && !chatArg.trim().isEmpty()) {
            Resolved r = resolveChatOrCurrent(account, chatArg);
            return VeloAiDialog.captureAfterNavigation(account, r.dialogId);
        }
        return VeloAiController.getInstance().captureFreshScreenshot();
    }

    private static String viewScreenshot(JSONObject args, int account) throws Exception {
        File shot = captureFreshForChat(account, args.optString("chat", ""));
        if (shot == null || !shot.isFile()) {
            return error("could not capture the screen (protected screen, "
                    + "navigation failed, or app window not open)");
        }
        VeloAiController.getInstance().queuePendingImage(shot, "screenshot");
        JSONObject data = new JSONObject();
        data.put("screenshot", true);
        data.put("note", "the fresh screenshot image is attached below; look at it");
        // velo26 safety lock: screenshots are NEVER sent to a Telegram chat.
        // (This tool previously accepted send_to and could deliver a screen
        // capture to a wrong chat; that capability is removed entirely.)
        if (args.has("send_to") && !args.optString("send_to", "").isEmpty()) {
            data.put("send_to_ignored", true);
            data.put("send_to_note", "screenshots are never sent to Telegram "
                    + "chats; the image went only to the caller/Velo-AI");
        }
        return ok(data);
    }

    /**
     * velo26: take_screenshot no longer sends the capture to any real chat.
     * The fresh screenshot goes only to the Velo-AI chat (as a local photo)
     * and to the model's vision queue. The MCP server uses
     * {@link #captureScreenshotOnly} and returns the image to its caller.
     */
    private static String takeScreenshot(JSONObject args, int account) throws Exception {
        File shot = captureFreshForChat(account, args.optString("open_chat", ""));
        if (shot == null || !shot.isFile()) {
            return error("could not capture the screen (protected screen, "
                    + "navigation failed, or app window not open)");
        }
        VeloAiController.getInstance().queuePendingImage(shot, "screenshot");
        boolean shown = VeloAiDialog.appendLocalPhotoFile(account, shot,
                args.optString("caption", ""), false);
        JSONObject data = new JSONObject();
        data.put("screenshot", true);
        data.put("delivered_to", "Velo-AI chat only");
        data.put("shown_in_velo_ai_chat", shown);
        data.put("note", "the fresh screenshot image is attached below; look "
                + "at it. Nothing was sent to any Telegram chat.");
        return ok(data);
    }

    /**
     * MCP entry point (velo26): captures a fresh screenshot and returns the
     * file to the MCP server, which returns it ONLY to the MCP caller as an
     * image content block. This method has no code path that sends anything
     * to any Telegram chat. With a non-empty chat argument that chat is
     * opened first (explicitly named by the caller); empty/ambiguous means
     * "the screen as it is now".
     */
    public static File captureScreenshotOnly(int account, String chat)
            throws Exception {
        String c = chat == null ? "" : chat.trim();
        if (c.isEmpty() || c.equalsIgnoreCase("this chat")
                || c.equalsIgnoreCase("here") || c.equalsIgnoreCase("current")
                || c.equalsIgnoreCase("current chat")
                || c.equalsIgnoreCase("this") || c.equalsIgnoreCase("same chat")) {
            c = "";
        }
        return captureFreshForChat(account, c);
    }

    /** Sends a local photo file, server-verified for real chats. */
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
            data.put("verified", true);
            return ok(data);
        }
        String navNote = maybeOpenVisibly(account, r);
        TLRPC.InputFile uploaded = uploadFileSync(account, file.getAbsolutePath());
        if (uploaded == null) {
            return error(uploadFailedError("screenshot upload failed"));
        }
        TLRPC.TL_inputMediaUploadedPhoto media =
                new TLRPC.TL_inputMediaUploadedPhoto();
        media.file = uploaded;
        SendOutcome outcome = sendMediaVerified(account, r, media, caption, 0, false);
        if (outcome.error != null) {
            return error("could not send screenshot to " + r.title + ": "
                    + outcome.error);
        }
        JSONObject data = new JSONObject();
        data.put("sent", true);
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        putSendVerification(data, outcome);
        putNavNote(data, navNote);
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
        String navNote = maybeOpenVisibly(account, r);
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
        data.put("verified", true);
        putNavNote(data, navNote);
        return ok(data);
    }

    private static String deleteMessages(JSONObject args, int account) throws Exception {
        if (isMcpMode() && !args.optBoolean("confirm", false)) {
            return error(confirmRequiredError("delete_messages"));
        }
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("cannot delete messages in the Velo-AI chat itself");
        }
        ArrayList<Integer> list = idsFromArgs(args);
        if (list.isEmpty()) {
            return error("message_ids is empty");
        }
        boolean revoke = args.optBoolean("revoke", true);
        String navNote = maybeOpenVisibly(account, r);
        // Raw delete request so acceptance is server-verified, then the
        // local cache is cleaned the same way the UI does it.
        TLObject req;
        if (r.isChannel()) {
            TLRPC.TL_channels_deleteMessages delete =
                    new TLRPC.TL_channels_deleteMessages();
            delete.channel = MessagesController.getInputChannel(r.chat);
            delete.id.addAll(list);
            req = delete;
        } else {
            TLRPC.TL_messages_deleteMessages delete =
                    new TLRPC.TL_messages_deleteMessages();
            delete.revoke = revoke;
            delete.id.addAll(list);
            req = delete;
        }
        SyncResult result = sendSync(account, req, 25);
        if (result.error != null) {
            return error("could not delete: " + result.error.text);
        }
        final long did = r.dialogId;
        final ArrayList<Integer> finalList = list;
        boolean localDone = runOnUiAndWait(() ->
                MessagesController.getInstance(account).deleteMessages(
                        finalList, null, null, did, 0, revoke,
                        ChatActivity.MODE_DEFAULT, true), 20);
        JSONObject data = new JSONObject();
        data.put("deleted", list.size());
        data.put("chat", r.title);
        data.put("for_everyone", revoke || r.isChannel());
        data.put("verified", localDone);
        if (!localDone) {
            data.put("note", "server accepted the deletion but local cleanup "
                    + "did not complete; the messages may still show until "
                    + "the chat refreshes");
        }
        putNavNote(data, navNote);
        return ok(data);
    }

    private static String deleteChatHistory(JSONObject args, int account) throws Exception {
        if (isMcpMode() && !args.optBoolean("confirm", false)) {
            return error(confirmRequiredError("delete_chat_history"));
        }
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("cannot delete the Velo-AI chat itself");
        }
        boolean revoke = args.optBoolean("revoke", false);
        String navNote = maybeOpenVisibly(account, r);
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
        // deleteDialog dispatches locally and syncs async: honest flag.
        data.put("verified", false);
        data.put("note", "history deletion dispatched; server sync is asynchronous");
        putNavNote(data, navNote);
        return ok(data);
    }

    private static String leaveChat(JSONObject args, int account) throws Exception {
        if (isMcpMode() && !args.optBoolean("confirm", false)) {
            return error(confirmRequiredError("leave_chat"));
        }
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
        // Raw leave request so acceptance is server-verified.
        TLObject req;
        if (ChatObject.isChannel(r.chat)) {
            TLRPC.TL_channels_leaveChannel leave =
                    new TLRPC.TL_channels_leaveChannel();
            leave.channel = MessagesController.getInputChannel(r.chat);
            req = leave;
        } else {
            TLRPC.TL_messages_deleteChatUser leave =
                    new TLRPC.TL_messages_deleteChatUser();
            leave.chat_id = r.chat.id;
            leave.user_id = MessagesController.getInstance(account).getInputUser(self);
            req = leave;
        }
        SyncResult result = sendSync(account, req, 30);
        if (result.error != null) {
            return error("could not leave: " + result.error.text);
        }
        boolean verified = false;
        if (result.response instanceof TLRPC.Updates) {
            TLRPC.Updates updates = (TLRPC.Updates) result.response;
            if (updates.chats != null) {
                MessagesController.getInstance(account).putChats(updates.chats, false);
                for (TLRPC.Chat c : updates.chats) {
                    if (c.id == r.chat.id && (c.left || c.kicked)) {
                        verified = true;
                    }
                }
            }
            if (updates.users != null) {
                MessagesController.getInstance(account).putUsers(updates.users, false);
            }
            processUpdatesAsync(account, updates);
        }
        if (!verified) {
            TLRPC.Chat cached = MessagesController.getInstance(account)
                    .getChat(r.chat.id);
            verified = cached != null && ChatObject.isNotInChat(cached);
        }
        JSONObject data = new JSONObject();
        data.put("left", true);
        data.put("chat", r.title);
        data.put("verified", verified);
        if (!verified) {
            data.put("note", "server accepted leaving but membership change was "
                    + "not confirmed in the response");
        }
        return ok(data);
    }

    // ------------------------------------------------------------------
    // velo28: dialog pin / mute / archive / block (also used by the web UI)
    // ------------------------------------------------------------------

    private static String setDialogPin(JSONObject args, int account)
            throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("cannot pin the Velo-AI chat itself");
        }
        boolean pinned = args.optBoolean("pinned", true);
        boolean requested = MessagesController.getInstance(account)
                .pinDialog(r.dialogId, pinned, null, -1);
        TLRPC.Dialog dialog = MessagesController.getInstance(account)
                .getDialog(r.dialogId);
        boolean verified = dialog != null && dialog.pinned == pinned;
        JSONObject data = new JSONObject();
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        data.put("pinned", pinned);
        data.put("verified", verified);
        if (!verified) {
            data.put("note", "pin change dispatched (controller accepted="
                    + requested + ") but the local dialog state did not "
                    + "confirm it yet");
            return ok(data);
        }
        return ok(data);
    }

    private static String setDialogMute(JSONObject args, int account)
            throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("cannot mute the Velo-AI chat itself");
        }
        boolean muted = args.optBoolean("muted", true);
        NotificationsController.getInstance(account)
                .setDialogNotificationsSettings(r.dialogId, 0,
                        muted ? NotificationsController.SETTING_MUTE_FOREVER
                                : NotificationsController.SETTING_MUTE_UNMUTE);
        boolean verified = MessagesController.getInstance(account)
                .isDialogMuted(r.dialogId) == muted;
        JSONObject data = new JSONObject();
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        data.put("muted", muted);
        data.put("verified", verified);
        return ok(data);
    }

    private static String setDialogArchive(JSONObject args, int account)
            throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("cannot archive the Velo-AI chat itself");
        }
        boolean archived = args.optBoolean("archived", true);
        int folder = archived ? 1 : 0;
        MessagesController.getInstance(account)
                .addDialogToFolder(r.dialogId, folder, -1, 0);
        boolean verified = false;
        for (TLRPC.Dialog d : MessagesController.getInstance(account)
                .getDialogs(folder)) {
            if (d.id == r.dialogId) {
                verified = true;
                break;
            }
        }
        JSONObject data = new JSONObject();
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        data.put("archived", archived);
        data.put("verified", verified);
        if (!verified) {
            data.put("note", "archive change dispatched but the dialog was "
                    + "not found in folder " + folder + " afterwards");
        }
        return ok(data);
    }

    private static String blockUser(JSONObject args, int account, boolean block)
            throws Exception {
        if (isMcpMode() && !args.optBoolean("confirm", false)) {
            return error(confirmRequiredError(block ? "block_user"
                    : "unblock_user"));
        }
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi()) {
            return error("cannot block the Velo-AI chat itself");
        }
        if (r.user == null) {
            return error("block/unblock only works on a user (private chat)");
        }
        if (block) {
            MessagesController.getInstance(account).blockPeer(r.user.id);
        } else {
            MessagesController.getInstance(account).unblockPeer(r.user.id);
        }
        // Verify with the server-side full-user state (UserFull.blocked),
        // the same field get_chat_info reports as blocked_by_me.
        boolean nowBlocked = false;
        boolean verifiedState = false;
        try {
            TLRPC.TL_users_getFullUser req =
                    new TLRPC.TL_users_getFullUser();
            req.id = MessagesController.getInstance(account)
                    .getInputUser(r.user);
            SyncResult result = sendSync(account, req, 20);
            if (result.response instanceof TLRPC.TL_users_userFull) {
                TLRPC.UserFull full = ((TLRPC.TL_users_userFull)
                        result.response).full_user;
                if (full != null) {
                    nowBlocked = full.blocked;
                    verifiedState = true;
                }
            }
        } catch (Throwable ignored) {
        }
        JSONObject data = new JSONObject();
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        data.put("blocked", block);
        data.put("user_blocked", nowBlocked);
        data.put("verified", verifiedState && nowBlocked == block);
        if (!data.optBoolean("verified", false)) {
            data.put("note", "block change dispatched; server full-user "
                    + "state did not confirm it yet");
        }
        return ok(data);
    }

    // ------------------------------------------------------------------
    // velo25: full UI control tools
    // ------------------------------------------------------------------

    private static String dumpScreenTool(JSONObject args) throws Exception {
        JSONObject data = new JSONObject();
        data.put("screen", VeloAiUi.dumpScreen(args.optInt("max_elements", 0)));
        data.put("note", "tap/long_press by text or by element index i; "
                + "bounds are screen pixels [left,top,right,bottom]");
        return ok(data);
    }

    /** Destructive UI labels that need the user's explicit order. */
    private static boolean isDestructiveLabel(String text) {
        if (text == null) {
            return false;
        }
        String t = text.trim().toLowerCase(Locale.US);
        String[] words = {"delete", "remove", "log out", "logout", "pay",
                "buy", "leave", "block", "clear history", "deactivate",
                "حذف", "خروج از حساب", "پرداخت", "خرید", "ترک", "مسدود",
                "پاک کردن", "لغو عضویت"};
        for (String w : words) {
            if (t.equals(w) || t.startsWith(w + " ") || t.endsWith(" " + w)) {
                return true;
            }
        }
        return false;
    }

    private static String tapTool(JSONObject args, boolean longPress)
            throws Exception {
        String text = args.optString("text", "");
        int index = args.has("index") ? args.optInt("index", -1) : -1;
        int x = args.has("x") ? args.optInt("x", -1) : -1;
        int y = args.has("y") ? args.optInt("y", -1) : -1;
        boolean allowDestructive = args.optBoolean("allow_destructive", false)
                || args.optBoolean("confirm", false);
        if (isDestructiveLabel(text) && !allowDestructive) {
            return error("refused: \"" + text + "\" is a destructive "
                    + "button. Only tap it when the user explicitly ordered "
                    + "that exact action, then retry with "
                    + "allow_destructive=true");
        }
        // velo26: VeloAiUi.tap now also blocks destructive elements tapped
        // by index or by coordinates BEFORE dispatch (it throws, which
        // execute() turns into an error result). No tap happens first.
        JSONObject result = VeloAiUi.tap(text, index, x, y, longPress,
                allowDestructive);
        return ok(result);
    }

    private static String swipeTool(JSONObject args) throws Exception {
        JSONObject result = VeloAiUi.swipe(
                args.has("x1") ? args.optInt("x1", -1) : -1,
                args.has("y1") ? args.optInt("y1", -1) : -1,
                args.has("x2") ? args.optInt("x2", -1) : -1,
                args.has("y2") ? args.optInt("y2", -1) : -1,
                args.optString("direction", ""),
                args.optInt("duration_ms", 0));
        return ok(result);
    }

    // ------------------------------------------------------------------
    // velo25: members / admins list (direct TL)
    // ------------------------------------------------------------------

    private static String participantRole(TLRPC.ChannelParticipant p) {
        if (p instanceof TLRPC.TL_channelParticipantCreator) {
            return "owner";
        }
        if (p instanceof TLRPC.TL_channelParticipantAdmin) {
            return "admin";
        }
        if (p instanceof TLRPC.TL_channelParticipantBanned) {
            return p.left ? "left" : "restricted";
        }
        if (p instanceof TLRPC.TL_channelParticipantSelf) {
            return "member (you)";
        }
        return "member";
    }

    private static JSONObject memberJson(TLRPC.User user, long userId,
                                         String role, String rank)
            throws Exception {
        JSONObject o = new JSONObject();
        o.put("user_id", userId);
        if (user != null) {
            o.put("name", userName(user));
            String username = UserObject.getPublicUsername(user);
            o.put("username", username == null ? "" : username);
            o.put("bot", user.bot);
            o.put("premium", user.premium);
            o.put("verified", user.verified);
            o.put("scam", user.scam);
            o.put("fake", user.fake);
        }
        o.put("role", role);
        if (rank != null && !rank.isEmpty()) {
            o.put("rank", rank);
        }
        return o;
    }

    private static String getMembers(JSONObject args, int account)
            throws Exception {
        Resolved r = resolveChatOrCurrent(account, args.optString("chat", ""));
        if (r.isVeloAi() || r.chat == null) {
            return error("get_members needs a group, supergroup or channel");
        }
        String filter = args.optString("filter", "admins").trim()
                .toLowerCase(Locale.US);
        if (filter.isEmpty()) {
            filter = "admins";
        }
        int limit = Math.max(1, Math.min(200, args.optInt("limit", 100)));
        int offset = Math.max(0, args.optInt("offset", 0));
        MessagesController controller = MessagesController.getInstance(account);
        JSONObject data = new JSONObject();
        data.put("chat", r.title);
        data.put("chat_id", r.dialogId);
        data.put("filter", filter);
        data.put("you_are_member", !ChatObject.isNotInChat(r.chat));

        if (ChatObject.isChannel(r.chat)) {
            TLRPC.TL_channels_getParticipants req =
                    new TLRPC.TL_channels_getParticipants();
            req.channel = MessagesController.getInputChannel(r.chat);
            req.offset = offset;
            req.limit = limit;
            req.hash = 0;
            switch (filter) {
                case "admins":
                    req.filter = new TLRPC.TL_channelParticipantsAdmins();
                    break;
                case "recent":
                    req.filter = new TLRPC.TL_channelParticipantsRecent();
                    break;
                case "bots":
                    req.filter = new TLRPC.TL_channelParticipantsBots();
                    break;
                case "search": {
                    TLRPC.TL_channelParticipantsSearch search =
                            new TLRPC.TL_channelParticipantsSearch();
                    search.q = args.optString("query", "");
                    req.filter = search;
                    break;
                }
                default:
                    return error("filter must be admins, recent, bots or search");
            }
            SyncResult result = sendSync(account, req, 30);
            if (result.error != null) {
                return error("Telegram refused the " + filter + " list for "
                        + r.title + ": " + result.error.text
                        + " (the list may be hidden for non-members/admins; "
                        + "do not invent names — try UI navigation + "
                        + "screenshot, or join first if the user agrees)");
            }
            if (!(result.response instanceof TLRPC.channels_ChannelParticipants)) {
                return error("unexpected response for participants list");
            }
            TLRPC.channels_ChannelParticipants participants =
                    (TLRPC.channels_ChannelParticipants) result.response;
            controller.putUsers(participants.users, false);
            controller.putChats(participants.chats, false);
            HashMap<Long, TLRPC.User> users = new HashMap<>();
            for (TLRPC.User u : participants.users) {
                users.put(u.id, u);
            }
            JSONArray list = new JSONArray();
            for (TLRPC.ChannelParticipant p : participants.participants) {
                long userId = p.peer != null
                        ? DialogObject.getPeerDialogId(p.peer) : p.user_id;
                list.put(memberJson(users.get(userId), userId,
                        participantRole(p), p.rank));
            }
            data.put("total", participants.count);
            data.put("returned", list.length());
            data.put("members", list);
            data.put("note", "names/usernames/roles are exactly what the "
                    + "server returned; quote them verbatim");
            return ok(data);
        }

        // Basic group: full chat carries the participant list.
        TLRPC.TL_messages_getFullChat req = new TLRPC.TL_messages_getFullChat();
        req.chat_id = r.chat.id;
        SyncResult result = sendSync(account, req, 30);
        if (result.error != null
                || !(result.response instanceof TLRPC.TL_messages_chatFull)) {
            return error("could not load group members"
                    + (result.error != null ? ": " + result.error.text : ""));
        }
        TLRPC.TL_messages_chatFull full =
                (TLRPC.TL_messages_chatFull) result.response;
        controller.putUsers(full.users, false);
        controller.putChats(full.chats, false);
        HashMap<Long, TLRPC.User> users = new HashMap<>();
        for (TLRPC.User u : full.users) {
            users.put(u.id, u);
        }
        JSONArray list = new JSONArray();
        if (full.full_chat != null && full.full_chat.participants != null) {
            data.put("can_view_participants",
                    full.full_chat.can_view_participants);
            data.put("participants_hidden",
                    full.full_chat.participants_hidden);
            for (TLRPC.ChatParticipant p
                    : full.full_chat.participants.participants) {
                String role = p instanceof TLRPC.TL_chatParticipantCreator
                        ? "owner"
                        : p instanceof TLRPC.TL_chatParticipantAdmin
                                ? "admin" : "member";
                if ("admins".equals(filter) && "member".equals(role)) {
                    continue;
                }
                if ("bots".equals(filter)) {
                    TLRPC.User u = users.get(p.user_id);
                    if (u == null || !u.bot) {
                        continue;
                    }
                }
                list.put(memberJson(users.get(p.user_id), p.user_id,
                        role, p.rank));
                if (list.length() >= limit) {
                    break;
                }
            }
        }
        data.put("returned", list.length());
        data.put("members", list);
        data.put("note", "names/usernames/roles are exactly what the "
                + "server returned; quote them verbatim");
        return ok(data);
    }

    /**
     * Server-side membership check after a join (velo25 anti-hallucination):
     * channels/supergroups via channels.getParticipant(self), basic groups
     * via messages.getFullChat participant list. True only when the server
     * confirms the user is a participant.
     */
    private static boolean verifyMembership(int account, long dialogId) {
        try {
            if (dialogId >= 0) {
                return false;
            }
            MessagesController controller =
                    MessagesController.getInstance(account);
            TLRPC.Chat chat = controller.getChat(-dialogId);
            if (chat == null) {
                return false;
            }
            long selfId = UserConfig.getInstance(account).getClientUserId();
            if (ChatObject.isChannel(chat)) {
                TLRPC.TL_channels_getParticipant req =
                        new TLRPC.TL_channels_getParticipant();
                req.channel = MessagesController.getInputChannel(chat);
                TLRPC.User self = controller.getUser(selfId);
                req.participant = self != null
                        ? MessagesController.getInputPeer(self)
                        : new TLRPC.TL_inputPeerSelf();
                SyncResult result = sendSync(account, req, 25);
                if (result.error != null
                        || !(result.response
                                instanceof TLRPC.TL_channels_channelParticipant)) {
                    return false;
                }
                TLRPC.ChannelParticipant p =
                        ((TLRPC.TL_channels_channelParticipant) result.response)
                                .participant;
                return p != null && !p.left;
            }
            TLRPC.TL_messages_getFullChat req =
                    new TLRPC.TL_messages_getFullChat();
            req.chat_id = chat.id;
            SyncResult result = sendSync(account, req, 25);
            if (result.error != null
                    || !(result.response instanceof TLRPC.TL_messages_chatFull)) {
                return false;
            }
            TLRPC.TL_messages_chatFull full =
                    (TLRPC.TL_messages_chatFull) result.response;
            if (full.full_chat == null
                    || full.full_chat.participants == null) {
                return false;
            }
            for (TLRPC.ChatParticipant p
                    : full.full_chat.participants.participants) {
                if (p.user_id == selfId) {
                    return true;
                }
            }
            return false;
        } catch (Throwable e) {
            return false;
        }
    }
}
