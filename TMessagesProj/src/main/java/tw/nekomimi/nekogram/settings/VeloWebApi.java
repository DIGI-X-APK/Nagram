package tw.nekomimi.nekogram.settings;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import fi.iki.elonen.NanoHTTPD;

import tw.nekomimi.nekogram.utils.CountryUtil;

/**
 * Telegram web UI data API (velo28) on the same 0.0.0.0:9010 server.
 * Sessions stay on the phone; the browser is only a remote control.
 * Every Telegram action runs through {@link VeloMcpTools#callDataTool}
 * on the single MCP tool thread with all velo26 safety locks on
 * (explicit targets only, confirm=true for destructive calls, no
 * screenshot-to-chat path at all). The phone screen is never touched:
 * UI-control tools and switch_account are not in the allowlist — the
 * web account is chosen per request via the account parameter.
 *
 * Routes:
 *   GET  /app /app.css /app.js        the Telegram web UI page
 *   GET  /api/tg/accounts             all accounts + unread totals
 *   GET  /api/tg/avatar?account=&id=  profile photo bytes (or 404)
 *   GET  /api/tg/media?account=&chat=&message_id=&download=1
 *   GET  /api/tg/changes?account=&since=&wait=&dialog=  (long-poll)
 *   POST /api/tg/tool {name, args}    allowlisted data tools only
 */
public class VeloWebApi {

    private static final int MAX_TOOL_BODY_BYTES = 64 * 1024 * 1024;
    private static final long TOOL_TIMEOUT_SECONDS = 120;

    /** Data-level tools the web UI may call. UI tools/screenshots and
     *  switch_account are deliberately absent. */
    private static final HashSet<String> ALLOWED_TOOLS = new HashSet<>();
    static {
        ALLOWED_TOOLS.add("list_accounts");
        ALLOWED_TOOLS.add("list_chats");
        ALLOWED_TOOLS.add("read_messages");
        ALLOWED_TOOLS.add("send_message");
        ALLOWED_TOOLS.add("edit_message");
        ALLOWED_TOOLS.add("delete_messages");
        ALLOWED_TOOLS.add("delete_chat_history");
        ALLOWED_TOOLS.add("leave_chat");
        ALLOWED_TOOLS.add("mark_read");
        ALLOWED_TOOLS.add("react");
        ALLOWED_TOOLS.add("press_button");
        ALLOWED_TOOLS.add("forward_messages");
        ALLOWED_TOOLS.add("send_photo");
        ALLOWED_TOOLS.add("send_file");
        ALLOWED_TOOLS.add("send_sticker");
        ALLOWED_TOOLS.add("send_gif");
        ALLOWED_TOOLS.add("list_recent_stickers");
        ALLOWED_TOOLS.add("list_saved_gifs");
        ALLOWED_TOOLS.add("search_gifs");
        ALLOWED_TOOLS.add("start_bot");
        ALLOWED_TOOLS.add("join_chat");
        ALLOWED_TOOLS.add("search_messages");
        ALLOWED_TOOLS.add("search_chats");
        ALLOWED_TOOLS.add("global_search");
        ALLOWED_TOOLS.add("chat_info");
        ALLOWED_TOOLS.add("get_members");
        ALLOWED_TOOLS.add("manage_folders");
        ALLOWED_TOOLS.add("set_profile");
        ALLOWED_TOOLS.add("set_dialog_pin");
        ALLOWED_TOOLS.add("set_dialog_mute");
        ALLOWED_TOOLS.add("set_dialog_archive");
        ALLOWED_TOOLS.add("block_user");
        ALLOWED_TOOLS.add("unblock_user");
    }

    public static NanoHTTPD.Response handle(NanoHTTPD.IHTTPSession session,
                                             ExecutorService toolExecutor) {
        try {
            String uri = session.getUri();
            boolean get = NanoHTTPD.Method.GET.equals(session.getMethod());
            boolean post = NanoHTTPD.Method.POST.equals(session.getMethod());
            switch (uri) {
                case "/app":
                    return get ? VeloWebPanel.asset("app.html", "text/html")
                            : null;
                case "/app.css":
                    return get ? VeloWebPanel.asset("app.css", "text/css")
                            : null;
                case "/app.js":
                    return get ? VeloWebPanel.asset("app.js", "text/javascript")
                            : null;
                case "/api/tg/accounts":
                    return get ? accountsResponse() : null;
                case "/api/tg/avatar":
                    return get ? avatarResponse(session) : null;
                case "/api/tg/media":
                    return get ? mediaResponse(session) : null;
                case "/api/tg/changes":
                    return get ? changesResponse(session) : null;
                case "/api/tg/tool":
                    return post ? toolResponse(session, toolExecutor) : null;
                default:
                    return null;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            try {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", e.getMessage() == null ? "failed"
                        : e.getMessage());
                return VeloWebPanel.jsonResponse(err);
            } catch (Throwable ignored) {
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.INTERNAL_ERROR,
                        "text/plain", "error");
            }
        }
    }

    // ------------------------------------------------------------------
    // Accounts (direct read: unread totals, flags, used-star)
    // ------------------------------------------------------------------

    private static NanoHTTPD.Response accountsResponse() throws Exception {
        JSONArray list = new JSONArray();
        java.util.Set<String> used =
                CountryAccountsActivity.usedPhones();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (!config.isClientActivated()) {
                continue;
            }
            String phone = config.getClientPhone();
            if (phone == null) {
                phone = "";
            }
            TLRPC.User self = config.getCurrentUser();
            JSONObject o = new JSONObject();
            o.put("account", a);
            o.put("phone", phone);
            o.put("name", self == null ? ""
                    : ((self.first_name == null ? "" : self.first_name) + " "
                            + (self.last_name == null ? ""
                                    : self.last_name)).trim());
            o.put("username", self == null || self.username == null ? ""
                    : self.username);
            o.put("id", self == null ? 0 : self.id);
            o.put("current", a == UserConfig.selectedAccount);
            o.put("used", used.contains(phone));
            CountryUtil.Country country = CountryUtil.byPhone(phone);
            o.put("flag", country == null ? "" : country.flag());
            o.put("country", country == null ? "" : country.name);
            o.put("iso", country == null ? "" : country.iso);
            int unread = 0;
            int mentions = 0;
            try {
                ArrayList<TLRPC.Dialog> dialogs = new ArrayList<>(
                        MessagesController.getInstance(a).getDialogs(0));
                for (TLRPC.Dialog d : dialogs) {
                    unread += d.unread_count;
                    mentions += d.unread_mentions_count;
                }
                o.put("chats", dialogs.size());
            } catch (Throwable ignored) {
                o.put("chats", 0);
            }
            o.put("unread", unread);
            o.put("mentions", mentions);
            list.put(o);
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("accounts", list);
        out.put("selected", UserConfig.selectedAccount);
        return VeloWebPanel.jsonResponse(out);
    }

    // ------------------------------------------------------------------
    // Generic allowlisted tool execution (same thread + locks as MCP)
    // ------------------------------------------------------------------

    private static NanoHTTPD.Response toolResponse(
            NanoHTTPD.IHTTPSession session, ExecutorService toolExecutor)
            throws Exception {
        JSONObject body = readJsonBody(session, MAX_TOOL_BODY_BYTES);
        String name = body.optString("name", "");
        JSONObject args = body.optJSONObject("args");
        if (args == null) {
            args = new JSONObject();
        }
        if (!ALLOWED_TOOLS.contains(name)) {
            JSONObject err = new JSONObject();
            err.put("ok", false);
            err.put("error", "tool not allowed in web UI: " + name);
            return VeloWebPanel.jsonResponse(err);
        }
        final String toolName = name;
        final JSONObject toolArgs = args;
        Callable<JSONObject> task = () ->
                VeloMcpTools.callDataTool(toolName, toolArgs);
        Future<JSONObject> future = toolExecutor.submit(task);
        JSONObject result;
        try {
            result = future.get(TOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            future.cancel(true);
            result = new JSONObject();
            result.put("ok", false);
            result.put("error", "tool \"" + toolName + "\" failed: "
                    + e.getMessage());
        }
        return VeloWebPanel.jsonResponse(result);
    }

    // ------------------------------------------------------------------
    // Live changes (long-poll)
    // ------------------------------------------------------------------

    private static NanoHTTPD.Response changesResponse(
            NanoHTTPD.IHTTPSession session) throws Exception {
        Map<String, String> parms = session.getParms();
        int account = parseInt(parms.get("account"),
                UserConfig.selectedAccount);
        long since = parseLong(parms.get("since"), -1);
        long wait = parseLong(parms.get("wait"), 12000);
        if (wait < 0) {
            wait = 0;
        }
        if (wait > 20000) {
            wait = 20000;
        }
        long dialogId = parseLong(parms.get("dialog"), 0);
        long version = since < 0
                ? VeloWebEvents.version(account)
                : VeloWebEvents.awaitChange(account, since, wait);
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("version", version);
        out.put("changed", since >= 0 && version != since);
        JSONArray typing = new JSONArray();
        for (String name : VeloWebEvents.typingNames(account, dialogId)) {
            typing.put(name);
        }
        out.put("typing", typing);
        return VeloWebPanel.jsonResponse(out);
    }

    // ------------------------------------------------------------------
    // Avatar + media files
    // ------------------------------------------------------------------

    private static NanoHTTPD.Response avatarResponse(
            NanoHTTPD.IHTTPSession session) throws Exception {
        Map<String, String> parms = session.getParms();
        int account = parseInt(parms.get("account"),
                UserConfig.selectedAccount);
        long id = parseLong(parms.get("id"), 0);
        if (id == 0 || !validAccount(account)) {
            return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND,
                    "no avatar");
        }
        TLObject object = MessagesController.getInstance(account)
                .getUserOrChat(id);
        TLRPC.FileLocation location = null;
        if (object instanceof TLRPC.User) {
            TLRPC.User user = (TLRPC.User) object;
            if (user.photo != null) {
                location = user.photo.photo_small;
            }
        } else if (object instanceof TLRPC.Chat) {
            TLRPC.Chat chat = (TLRPC.Chat) object;
            if (chat.photo != null) {
                location = chat.photo.photo_small;
            }
        }
        if (location == null) {
            return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND,
                    "no avatar");
        }
        FileLoader loader = FileLoader.getInstance(account);
        File file = loader.getPathToAttach(location, true);
        if (file == null || !file.isFile() || file.length() == 0) {
            try {
                ImageLocation imageLocation =
                        ImageLocation.getForUserOrChat(account, object,
                                ImageLocation.TYPE_SMALL);
                loader.loadFile(imageLocation, object, null, 0, 1);
            } catch (Throwable ignored) {
            }
            file = waitForFile(file, 0, 3000);
        }
        if (file == null || !file.isFile() || file.length() == 0) {
            return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND,
                    "avatar not downloaded yet");
        }
        return fileResponse(file, sniffMime(file, "image/jpeg"), null);
    }

    private static NanoHTTPD.Response mediaResponse(
            NanoHTTPD.IHTTPSession session) throws Exception {
        Map<String, String> parms = session.getParms();
        int account = parseInt(parms.get("account"),
                UserConfig.selectedAccount);
        long chatId = parseLong(parms.get("chat"), 0);
        int messageId = (int) parseLong(parms.get("message_id"), 0);
        boolean download = "1".equals(parms.get("download"));
        if (chatId == 0 || messageId == 0 || !validAccount(account)) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST,
                    "account, chat and message_id are required");
        }
        TLRPC.Message message = MessagesStorage.getInstance(account)
                .getMessage(chatId, messageId);
        if (message == null || message.media == null) {
            return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND,
                    "message not found locally");
        }
        FileLoader loader = FileLoader.getInstance(account);
        File file = null;
        long expected = 0;
        String fileName = "file_" + messageId;
        String mime = null;
        TLRPC.MessageMedia media = message.media;
        if (media instanceof TLRPC.TL_messageMediaPhoto
                && media.photo != null) {
            TLRPC.PhotoSize best = FileLoader
                    .getClosestPhotoSizeWithSize(media.photo.sizes, 1280);
            if (best == null) {
                return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND,
                        "no photo size");
            }
            file = loader.getPathToAttach(best, true);
            expected = best.size;
            fileName = "photo_" + messageId + ".jpg";
            mime = "image/jpeg";
            if (file == null || !file.isFile() || file.length() == 0) {
                try {
                    ImageLocation imageLocation =
                            ImageLocation.getForPhoto(best, media.photo);
                    loader.loadFile(imageLocation, media.photo, null, 0, 1);
                } catch (Throwable ignored) {
                }
                file = waitForFile(file, expected, 30000);
            }
        } else if (media.document != null) {
            TLRPC.Document document = media.document;
            file = loader.getPathToAttach(document, true);
            expected = document.size;
            mime = document.mime_type;
            for (TLRPC.DocumentAttribute attr : document.attributes) {
                if (attr instanceof TLRPC.TL_documentAttributeFilename) {
                    String name = ((TLRPC.TL_documentAttributeFilename) attr)
                            .file_name;
                    if (name != null && !name.isEmpty()) {
                        fileName = name;
                    }
                }
            }
            if (file == null || !file.isFile() || file.length() == 0) {
                try {
                    loader.loadFile(document, null, 0, 1);
                } catch (Throwable ignored) {
                }
                file = waitForFile(file, expected, 60000);
            }
        } else {
            return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND,
                    "unsupported media kind");
        }
        if (file == null || !file.isFile() || file.length() == 0) {
            return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND,
                    "file is still downloading; retry in a moment");
        }
        if (mime == null || mime.isEmpty()) {
            mime = sniffMime(file, "application/octet-stream");
        }
        String disposition = download
                ? "attachment; filename=\""
                        + fileName.replace("\\", "_").replace("\"", "_")
                        + "\""
                : null;
        return fileResponse(file, mime, disposition);
    }

    /** Polls until the file exists (and reaches the expected size when
     *  known, or stops growing), up to the timeout. */
    private static File waitForFile(File file, long expected, long timeoutMs) {
        if (file == null) {
            return null;
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        long lastLength = -1;
        int stableRounds = 0;
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile() && file.length() > 0) {
                long length = file.length();
                if (expected > 0) {
                    if (length >= expected) {
                        return file;
                    }
                } else if (length == lastLength) {
                    if (++stableRounds >= 2) {
                        return file;
                    }
                } else {
                    stableRounds = 0;
                }
                lastLength = length;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return file.isFile() && file.length() > 0 ? file : null;
    }

    private static NanoHTTPD.Response fileResponse(File file, String mime,
                                                    String disposition)
            throws IOException {
        NanoHTTPD.Response response = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, mime,
                new FileInputStream(file), file.length());
        response.addHeader("Cache-Control", "private, max-age=300");
        if (disposition != null) {
            response.addHeader("Content-Disposition", disposition);
        }
        return response;
    }

    private static NanoHTTPD.Response errorResponse(
            NanoHTTPD.Response.Status status, String message) throws Exception {
        JSONObject err = new JSONObject();
        err.put("ok", false);
        err.put("error", message);
        byte[] bytes = err.toString().getBytes(StandardCharsets.UTF_8);
        NanoHTTPD.Response response = NanoHTTPD.newFixedLengthResponse(
                status, "application/json",
                new java.io.ByteArrayInputStream(bytes), bytes.length);
        return response;
    }

    private static String sniffMime(File file, String fallback) {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] head = new byte[16];
            int n = in.read(head);
            if (n >= 4 && (head[0] & 0xFF) == 0x89 && head[1] == 'P'
                    && head[2] == 'N' && head[3] == 'G') {
                return "image/png";
            }
            if (n >= 3 && (head[0] & 0xFF) == 0xFF
                    && (head[1] & 0xFF) == 0xD8) {
                return "image/jpeg";
            }
            if (n >= 12 && head[0] == 'R' && head[1] == 'I'
                    && head[2] == 'F' && head[3] == 'F'
                    && head[8] == 'W' && head[9] == 'E'
                    && head[10] == 'B' && head[11] == 'P') {
                return "image/webp";
            }
            if (n >= 6 && head[0] == 'G' && head[1] == 'I'
                    && head[2] == 'F') {
                return "image/gif";
            }
            if (n >= 8 && head[4] == 'f' && head[5] == 't'
                    && head[6] == 'y' && head[7] == 'p') {
                return "video/mp4";
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private static boolean validAccount(int account) {
        return account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT
                && UserConfig.getInstance(account).isClientActivated();
    }

    private static int parseInt(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static long parseLong(String value, long fallback) {
        try {
            return value == null ? fallback : Long.parseLong(value.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static JSONObject readJsonBody(NanoHTTPD.IHTTPSession session,
                                            int maxBytes) throws Exception {
        long expected = -1;
        String length = session.getHeaders().get("content-length");
        if (length != null) {
            try {
                expected = Long.parseLong(length.trim());
                if (expected > maxBytes) {
                    throw new IOException("request body too large");
                }
            } catch (NumberFormatException ignored) {
            }
        }
        InputStream in = session.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        while (expected < 0 || total < expected) {
            int want = buffer.length;
            if (expected >= 0) {
                want = (int) Math.min(buffer.length, expected - total);
            }
            int n = in.read(buffer, 0, want);
            if (n < 0) {
                break;
            }
            total += n;
            if (total > maxBytes) {
                throw new IOException("request body too large");
            }
            out.write(buffer, 0, n);
        }
        String text = out.toString(StandardCharsets.UTF_8.name());
        if (text.trim().isEmpty()) {
            return new JSONObject();
        }
        return new JSONObject(text);
    }
}
