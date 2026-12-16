package tw.nekomimi.nekogram.settings;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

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
    /** velo29: read-only results are reused for this long. The cache key
     *  contains the account's live-change version, so any Telegram event
     *  (new/edit/delete/read/typing) produces a fresh key immediately;
     *  the TTL only bounds entries whose event never arrived. */
    private static final long TOOL_CACHE_TTL_MS = 15000;
    private static final int TOOL_CACHE_MAX = 200;

    private static final String[] APP_FILES = {
            "app.html", "app.css", "app.js"};
    private static final String[] APP_MIMES = {
            "text/html; charset=utf-8",
            "text/css; charset=utf-8",
            "text/javascript; charset=utf-8"};
    private static final byte[][] APP_BYTES = new byte[3][];
    private static final String[] APP_ETAGS = new String[3];
    private static final Object APP_LOCK = new Object();

    /** Data-level tools the web UI may call. UI tools/screenshots and
     *  switch_account are deliberately absent. */
    private static final HashSet<String> ALLOWED_TOOLS = new HashSet<>();
    /** Read-only subset that may be answered from the short-lived cache. */
    private static final HashSet<String> CACHEABLE_TOOLS = new HashSet<>();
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

        CACHEABLE_TOOLS.add("list_chats");
        CACHEABLE_TOOLS.add("read_messages");
        CACHEABLE_TOOLS.add("chat_info");
        CACHEABLE_TOOLS.add("get_members");
        CACHEABLE_TOOLS.add("search_chats");
        CACHEABLE_TOOLS.add("search_messages");
        CACHEABLE_TOOLS.add("global_search");
        CACHEABLE_TOOLS.add("manage_folders");
        CACHEABLE_TOOLS.add("list_recent_stickers");
        CACHEABLE_TOOLS.add("list_saved_gifs");
        CACHEABLE_TOOLS.add("search_gifs");
    }

    private static final LinkedHashMap<String, ToolCacheEntry> TOOL_CACHE =
            new LinkedHashMap<>(64, 0.75f, true);
    private static final Object TOOL_CACHE_LOCK = new Object();

    private static final class ToolCacheEntry {
        final long at;
        final JSONObject value;

        ToolCacheEntry(long at, JSONObject value) {
            this.at = at;
            this.value = value;
        }
    }

    public static NanoHTTPD.Response handle(NanoHTTPD.IHTTPSession session,
                                             ExecutorService toolExecutor,
                                             ExecutorService webExecutor) {
        try {
            String uri = session.getUri();
            boolean get = NanoHTTPD.Method.GET.equals(session.getMethod());
            boolean post = NanoHTTPD.Method.POST.equals(session.getMethod());
            switch (uri) {
                case "/app":
                    return get ? appAsset(0, session) : null;
                case "/app.css":
                    return get ? appAsset(1, session) : null;
                case "/app.js":
                    return get ? appAsset(2, session) : null;
                case "/api/tg/accounts":
                    return get ? accountsResponse(session) : null;
                case "/api/tg/avatar":
                    return get ? avatarResponse(session) : null;
                case "/api/tg/media":
                    return get ? mediaResponse(session) : null;
                case "/api/tg/changes":
                    return get ? changesResponse(session) : null;
                case "/api/tg/tool":
                    return post ? toolResponse(session, webExecutor) : null;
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
    // Bundled app assets: read once, revalidate with ETag, gzip on the wire
    // ------------------------------------------------------------------

    private static NanoHTTPD.Response appAsset(int index,
                                                NanoHTTPD.IHTTPSession session)
            throws Exception {
        byte[] bytes;
        String etag;
        synchronized (APP_LOCK) {
            if (APP_BYTES[index] == null) {
                APP_BYTES[index] = readAsset(APP_FILES[index]);
                APP_ETAGS[index] = "\"" + APP_BYTES[index].length + "-"
                        + Integer.toHexString(java.util.Arrays.hashCode(
                                APP_BYTES[index])) + "\"";
            }
            bytes = APP_BYTES[index];
            etag = APP_ETAGS[index];
        }
        // no-cache: revalidate every load (ETag makes it a 304), so an
        // app update can never be hidden behind a year-long max-age.
        return bytesResponse(session, bytes, APP_MIMES[index], etag,
                "no-cache");
    }

    // ------------------------------------------------------------------
    // Accounts (direct read: unread totals, flags, used-star)
    // ------------------------------------------------------------------

    private static volatile JSONObject accountsCache;
    private static volatile long accountsCacheAt;

    private static NanoHTTPD.Response accountsResponse(
            NanoHTTPD.IHTTPSession session) throws Exception {
        long now = System.currentTimeMillis();
        JSONObject cached = accountsCache;
        if (cached == null || now - accountsCacheAt > 2500) {
            cached = buildAccounts();
            accountsCache = cached;
            accountsCacheAt = now;
        }
        return jsonResponseFor(session, cached);
    }

    private static JSONObject buildAccounts() throws Exception {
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
        return out;
    }

    // ------------------------------------------------------------------
    // Generic allowlisted tool execution (parallel web pool, cached reads)
    // ------------------------------------------------------------------

    private static NanoHTTPD.Response toolResponse(
            NanoHTTPD.IHTTPSession session, ExecutorService webExecutor)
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
            return jsonResponseFor(session, err);
        }
        int account = parseInt(String.valueOf(args.opt("account")),
                UserConfig.selectedAccount);
        String cacheKey = null;
        if (CACHEABLE_TOOLS.contains(name)) {
            // The live-change version is part of the key: a Telegram
            // event invalidates the entry by making a new key.
            cacheKey = name + "|" + VeloWebEvents.version(account) + "|"
                    + account + "|" + args;
            JSONObject cached = cacheGet(cacheKey);
            if (cached != null) {
                return jsonResponseFor(session, cached);
            }
        }
        final String toolName = name;
        final JSONObject toolArgs = args;
        Callable<JSONObject> task = () ->
                VeloMcpTools.callDataTool(toolName, toolArgs);
        Future<JSONObject> future = webExecutor.submit(task);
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
        if (cacheKey != null) {
            if (result.optBoolean("ok", false)) {
                cachePut(cacheKey, result);
            }
        } else {
            // A mutating call can change anything: drop cached reads.
            cacheClear();
        }
        return jsonResponseFor(session, result);
    }

    private static JSONObject cacheGet(String key) {
        synchronized (TOOL_CACHE_LOCK) {
            ToolCacheEntry entry = TOOL_CACHE.get(key);
            if (entry == null) {
                return null;
            }
            if (System.currentTimeMillis() - entry.at > TOOL_CACHE_TTL_MS) {
                TOOL_CACHE.remove(key);
                return null;
            }
            return entry.value;
        }
    }

    private static void cachePut(String key, JSONObject value) {
        synchronized (TOOL_CACHE_LOCK) {
            TOOL_CACHE.put(key, new ToolCacheEntry(
                    System.currentTimeMillis(), value));
            while (TOOL_CACHE.size() > TOOL_CACHE_MAX) {
                java.util.Iterator<String> it = TOOL_CACHE.keySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                it.next();
                it.remove();
            }
        }
    }

    private static void cacheClear() {
        synchronized (TOOL_CACHE_LOCK) {
            TOOL_CACHE.clear();
        }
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
            return transparentPng(session);
        }
        // velo30: load the peer from this account's own storage/network
        // first; the old code only looked at the phone's current screen
        // memory, which made every other account's avatars 404.
        TLObject object = VeloAiTools.ensurePeer(account, id);
        String username = null;
        TLRPC.FileLocation location = null;
        if (object instanceof TLRPC.User) {
            TLRPC.User user = (TLRPC.User) object;
            username = user.username;
            if (user.photo != null) {
                location = user.photo.photo_small;
            }
        } else if (object instanceof TLRPC.Chat) {
            TLRPC.Chat chat = (TLRPC.Chat) object;
            username = chat.username;
            if (chat.photo != null) {
                location = chat.photo.photo_small;
            }
        }
        if (location == null) {
            return transparentPng(session);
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
            file = waitForFile(file, 0, 8000);
        }
        if (file == null || !file.isFile() || file.length() == 0) {
            // Photo exists on Telegram but is not on disk yet (or this
            // account's session cannot fetch it). A transparent pixel
            // keeps the initials underneath and avoids a hard 404.
            return transparentPng(session);
        }
        return fileResponse(session, file, sniffMime(file, "image/jpeg"), null);
    }

    private static final byte[] TRANSPARENT_PNG = android.util.Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=",
            android.util.Base64.DEFAULT);

    private static NanoHTTPD.Response transparentPng(
            NanoHTTPD.IHTTPSession session) {
        NanoHTTPD.Response response = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "image/png",
                new ByteArrayInputStream(TRANSPARENT_PNG),
                TRANSPARENT_PNG.length);
        response.addHeader("Cache-Control", "no-store");
        return response;
    }

    private static NanoHTTPD.Response mediaResponse(
            NanoHTTPD.IHTTPSession session) throws Exception {
        Map<String, String> parms = session.getParms();
        int account = parseInt(parms.get("account"),
                UserConfig.selectedAccount);
        long chatId = parseLong(parms.get("chat"), 0);
        int messageId = (int) parseLong(parms.get("message_id"), 0);
        boolean download = "1".equals(parms.get("download"));
        boolean thumb = "1".equals(parms.get("thumb"));
        if (chatId == 0 || messageId == 0 || !validAccount(account)) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST,
                    "account, chat and message_id are required");
        }
        // velo30: local DB first, then the network. Messages opened through
        // the web bridge are not always in the phone UI's write path, and
        // that used to turn every such media request into a 404.
        TLRPC.Message message = VeloAiTools.loadMessageForWeb(
                account, chatId, messageId);
        if (message == null || message.media == null) {
            return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND,
                    "message is not visible to this account");
        }
        FileLoader loader = FileLoader.getInstance(account);
        File file = null;
        long expected = 0;
        String fileName = "file_" + messageId;
        String mime = null;
        long timeout = download || !thumb ? 60000 : 15000;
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
                file = waitForFile(file, expected, thumb ? 15000 : 30000);
            }
        } else if (media.document != null) {
            TLRPC.Document document = media.document;
            if (thumb) {
                TLRPC.PhotoSize size = document.thumb;
                if (size == null) {
                    for (TLRPC.DocumentAttribute attr : document.attributes) {
                        if (attr instanceof TLRPC.TL_documentAttributeVideo
                                && attr.thumb != null) {
                            size = attr.thumb;
                            break;
                        }
                    }
                }
                if (size == null) {
                    return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND,
                            "no thumbnail for this file");
                }
                file = loader.getPathToAttach(size, true);
                expected = size.size;
                mime = "image/jpeg";
                fileName = "thumb_" + messageId + ".jpg";
                if (file == null || !file.isFile() || file.length() == 0) {
                    try {
                        ImageLocation imageLocation =
                                ImageLocation.getForDocument(size, document);
                        loader.loadFile(imageLocation, document, null, 0, 1);
                    } catch (Throwable ignored) {
                    }
                    file = waitForFile(file, expected, 15000);
                }
            } else {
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
                    file = waitForFile(file, expected, timeout);
                }
            }
        } else {
            return errorResponse(NanoHTTPD.Response.Status.NOT_FOUND,
                    "unsupported media kind");
        }
        if (file == null || !file.isFile() || file.length() == 0) {
            return errorResponse(NanoHTTPD.Response.Status.ACCEPTED,
                    "file is still downloading on the phone; retry in a moment");
        }
        if (mime == null || mime.isEmpty()) {
            mime = sniffMime(file, "application/octet-stream");
        }
        String disposition = download
                ? "attachment; filename=\""
                        + fileName.replace("\\", "_").replace("\"", "_")
                        + "\""
                : null;
        return fileResponse(session, file, mime, disposition);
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
        return file.isFile() && file.length() > 0
                && (expected <= 0 || file.length() >= expected)
                ? file : null;
    }

    private static NanoHTTPD.Response fileResponse(
            NanoHTTPD.IHTTPSession session, File file, String mime,
            String disposition) throws IOException {
        long length = file.length();
        // velo29: stable validator + long cache, so the browser stops
        // re-downloading avatars and already-downloaded media. The file
        // is served straight from the phone's own copy (no Telegram
        // re-download), and Range requests let video seek without
        // fetching the whole file again.
        String etag = "\"" + Long.toHexString(length) + "-"
                + Long.toHexString(file.lastModified()) + "\"";
        String cacheControl = disposition != null
                ? "private, max-age=31536000, immutable"
                : "private, max-age=86400";
        String ifNoneMatch = session.getHeaders().get("if-none-match");
        if (ifNoneMatch != null && ifNoneMatch.equals(etag)) {
            NanoHTTPD.Response notModified = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.NOT_MODIFIED, mime, "");
            notModified.addHeader("ETag", etag);
            notModified.addHeader("Cache-Control", cacheControl);
            return notModified;
        }
        long start = 0;
        long end = length - 1;
        boolean partial = false;
        String range = session.getHeaders().get("range");
        if (range != null && range.startsWith("bytes=") && length > 0) {
            String spec = range.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                try {
                    String from = spec.substring(0, dash).trim();
                    String to = spec.substring(dash + 1).trim();
                    if (from.isEmpty()) {
                        // suffix range: last N bytes
                        long suffix = Long.parseLong(to);
                        start = Math.max(0, length - suffix);
                    } else {
                        start = Long.parseLong(from);
                        if (!to.isEmpty()) {
                            end = Math.min(length - 1, Long.parseLong(to));
                        }
                    }
                    if (start <= end && start < length) {
                        partial = true;
                    }
                } catch (NumberFormatException ignored) {
                    start = 0;
                    end = length - 1;
                    partial = false;
                }
            }
        }
        FileInputStream in = new FileInputStream(file);
        if (start > 0 && in.skip(start) != start) {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "text/plain", "range not satisfiable");
        }
        NanoHTTPD.Response response;
        if (partial) {
            response = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.PARTIAL_CONTENT, mime, in,
                    end - start + 1);
            response.addHeader("Content-Range",
                    "bytes " + start + "-" + end + "/" + length);
        } else {
            response = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, mime, in, length);
        }
        response.addHeader("ETag", etag);
        response.addHeader("Cache-Control", cacheControl);
        response.addHeader("Accept-Ranges", "bytes");
        if (disposition != null) {
            response.addHeader("Content-Disposition", disposition);
        }
        return response;
    }

    // ------------------------------------------------------------------
    // Wire helpers: bundled assets, gzip, ETag, 304
    // ------------------------------------------------------------------

    private static byte[] readAsset(String name) throws IOException {
        try (InputStream in = ApplicationLoader.applicationContext
                .getAssets().open("velo_web/" + name);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16 * 1024];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static NanoHTTPD.Response jsonResponseFor(
            NanoHTTPD.IHTTPSession session, JSONObject body)
            throws Exception {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        String etag = "\"" + bytes.length + "-"
                + Integer.toHexString(java.util.Arrays.hashCode(bytes)) + "\"";
        // velo30: NanoHTTPD already gzips text/json bodies when the client
        // accepts gzip (and sets Content-Encoding + chunked itself).
        // Compressing here as well produced a double-gzipped body with a
        // duplicate Content-Encoding header, which Chrome reports as
        // net::ERR_INVALID_HTTP_RESPONSE.
        return bytesResponse(session, bytes,
                "application/json; charset=utf-8", etag, "no-cache");
    }

    private static NanoHTTPD.Response bytesResponse(
            NanoHTTPD.IHTTPSession session, byte[] data, String mime,
            String etag, String cacheControl) throws IOException {
        String ifNoneMatch = session.getHeaders().get("if-none-match");
        if (etag != null && ifNoneMatch != null && ifNoneMatch.equals(etag)) {
            // A 304 must not be auto-gzipped either: an empty body with a
            // text/json mime would still get a chunked gzip stream.
            NanoHTTPD.Response notModified = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.NOT_MODIFIED,
                    "application/octet-stream", "");
            notModified.addHeader("ETag", etag);
            notModified.addHeader("Cache-Control", cacheControl);
            return notModified;
        }
        NanoHTTPD.Response response = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, mime,
                new ByteArrayInputStream(data), data.length);
        if (etag != null) {
            response.addHeader("ETag", etag);
        }
        response.addHeader("Cache-Control", cacheControl);
        response.addHeader("Vary", "Accept-Encoding");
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
