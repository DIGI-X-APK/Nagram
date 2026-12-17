package tw.nekomimi.nekogram.settings;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;


import tw.nekomimi.nekogram.utils.CountryUtil;

/**
 * Telegram web UI data API (velo28) on the same 0.0.0.0:9010 server.
 * Sessions stay on the phone; the browser is only a remote control.
 * Tool actions run through {@link VeloMcpTools#callDataTool}
 * with all velo26 safety locks on
 * (explicit targets only, confirm=true for destructive calls, no
 * screenshot-to-chat path at all). The phone screen is never touched:
 * UI-control tools and switch_account are not in the allowlist — the
 * web account is chosen per request via the account parameter.
 *
 * Routes handled here:
 *   GET  /api/tg/accounts             all accounts + unread totals
 *   GET  /api/tg/avatar?account=&id=  profile photo bytes (media lane)
 *   GET  /api/tg/media?account=&chat=&message_id=&download=1 (Range,
 *        progressive growing-file streaming, media lane)
 *   POST /api/tg/tool {account?, name, arguments|args}
 *        allowlisted data tools only, 45 s timeout
 * All other /api/tg/* contract routes delegate to {@link VeloPhoneApi}.
 */
public class VeloWebApi {

    private static final int MAX_TOOL_BODY_BYTES = 64 * 1024 * 1024;
    private static final long TOOL_TIMEOUT_SECONDS = 45;
    /** velo29: read-only results are reused for this long. The cache key
     *  contains the account's live-change version, so any Telegram event
     *  (new/edit/delete/read/typing) produces a fresh key immediately;
     *  the TTL only bounds entries whose event never arrived. */
    private static final long TOOL_CACHE_TTL_MS = 15000;
    private static final int TOOL_CACHE_MAX = 200;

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
        ALLOWED_TOOLS.add("list_sticker_packs");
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

    public static VeloHttp.Response handle(VeloHttp.Request session,
                                             ExecutorService toolExecutor,
                                             ExecutorService webExecutor) {
        try {
            String uri = session.getUri();
            boolean get = VeloHttp.Method.GET.equals(session.getMethod());
            boolean post = VeloHttp.Method.POST.equals(session.getMethod());
            switch (uri) {
                case "/api/tg/accounts":
                    return get ? accountsResponse(session) : null;
                case "/api/tg/avatar":
                    return get ? avatarResponse(session) : null;
                case "/api/tg/media":
                    return get ? mediaResponse(session) : null;
                case "/api/tg/tool":
                    return post ? toolResponse(session, webExecutor) : null;
                default:
                    // velo32 contract endpoints (dialogs/history/send/
                    // changes/...); null keeps the old 404 behaviour.
                    return VeloPhoneApi.handle(session);
            }
        } catch (Throwable e) {
            FileLog.e(e);
            try {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("code", "internal_error");
                err.put("error", e.getMessage() == null ? "failed"
                        : e.getMessage());
                // Real error status: the laptop adapter treats HTTP
                // 200 as success even when ok=false.
                return VeloHttp.Response.json(
                        VeloHttp.Status.INTERNAL_ERROR, err);
            } catch (Throwable ignored) {
                return VeloHttp.Response.newFixedLengthResponse(
                        VeloHttp.Status.INTERNAL_ERROR,
                        "text/plain", "error");
            }
        }
    }

    // ------------------------------------------------------------------
    // Accounts (direct read: unread totals, flags, used-star)
    // ------------------------------------------------------------------

    private static volatile JSONObject accountsCache;
    private static volatile long accountsCacheAt;

    private static VeloHttp.Response accountsResponse(
            VeloHttp.Request session) throws Exception {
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
            // velo32 contract names (legacy fields above stay).
            o.put("user_id", self == null ? 0 : self.id);
            o.put("unread_total", unread);
            o.put("has_photo", self != null && self.photo != null
                    && !(self.photo
                            instanceof TLRPC.TL_userProfilePhotoEmpty));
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

    private static VeloHttp.Response toolResponse(
            VeloHttp.Request session, ExecutorService webExecutor)
            throws Exception {
        JSONObject body = readJsonBody(session, MAX_TOOL_BODY_BYTES);
        String name = body.optString("name", "");
        JSONObject args = body.optJSONObject("args");
        if (args == null) {
            args = body.optJSONObject("arguments");
        }
        if (args == null) {
            args = new JSONObject();
        }
        if (body.has("account") && !args.has("account")) {
            args.put("account", body.optInt("account",
                    UserConfig.selectedAccount));
        }
        if (!ALLOWED_TOOLS.contains(name)) {
            JSONObject err = new JSONObject();
            err.put("ok", false);
            err.put("code", "safety_refused");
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
            result.put("code", e instanceof java.util.concurrent.TimeoutException
                    ? "timeout" : "telegram_error");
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
    // Avatar + media files
    // ------------------------------------------------------------------

    private static VeloHttp.Response avatarResponse(
            VeloHttp.Request session) throws Exception {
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
                loader.loadFile(imageLocation, object, null,
                                FileLoader.PRIORITY_HIGH, 1);
            } catch (Throwable ignored) {
            }
            file = waitForFile(file, 0, 4000);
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

    private static VeloHttp.Response transparentPng(
            VeloHttp.Request session) {
        VeloHttp.Response response = VeloHttp.Response.newFixedLengthResponse(
                VeloHttp.Status.OK, "image/png",
                new ByteArrayInputStream(TRANSPARENT_PNG),
                TRANSPARENT_PNG.length);
        response.addHeader("Cache-Control", "no-store");
        return response;
    }

    /**
     * velo34 MCP entry: media/avatar bytes for the MCP caller only.
     * Same serving code as the web routes (already-downloaded copy
     * first, progressive download otherwise); there is no send path.
     */
    public static VeloHttp.Response handleMediaForMcp(
            VeloHttp.Request session) {
        try {
            if ("/api/tg/avatar".equals(session.getUri())) {
                return avatarResponse(session);
            }
            return mediaResponse(session);
        } catch (Throwable e) {
            FileLog.e(e);
            try {
                return errorResponse(VeloHttp.Status.INTERNAL_ERROR,
                        e.getMessage() == null ? "media failed"
                                : e.getMessage());
            } catch (Throwable ignored) {
                return VeloHttp.Response.newFixedLengthResponse(
                        VeloHttp.Status.INTERNAL_ERROR, "text/plain",
                        "error");
            }
        }
    }

    private static final int MEDIA_SLOT_COUNT = 4;
    private static final java.util.concurrent.Semaphore MEDIA_SLOTS =
            new java.util.concurrent.Semaphore(MEDIA_SLOT_COUNT);
    private static final java.util.concurrent.atomic.AtomicInteger
            MEDIA_WAITING = new java.util.concurrent.atomic.AtomicInteger(0);

    /** Queue state the UI can show instead of a dead spinner. */
    private static JSONObject mediaQueueJson() throws Exception {
        JSONObject queue = new JSONObject();
        queue.put("active", MEDIA_SLOT_COUNT - MEDIA_SLOTS.availablePermits());
        queue.put("waiting", MEDIA_WAITING.get());
        queue.put("slots", MEDIA_SLOT_COUNT);
        return queue;
    }

    private static VeloHttp.Response mediaResponse(
            VeloHttp.Request session) throws Exception {
        Map<String, String> parms = session.getParms();
        int account = parseInt(parms.get("account"),
                UserConfig.selectedAccount);
        long chatId = parseLong(parms.get("chat"), 0);
        int messageId = (int) parseLong(parms.get("message_id"), 0);
        boolean download = "1".equals(parms.get("download"));
        boolean thumb = "1".equals(parms.get("thumb"));
        if (chatId == 0 || messageId == 0 || !validAccount(account)) {
            return errorResponse(VeloHttp.Status.BAD_REQUEST,
                    "account, chat and message_id are required");
        }
        TLRPC.Message message = VeloAiTools.loadMessageForWeb(
                account, chatId, messageId);
        if (message == null) {
            return errorResponse(VeloHttp.Status.NOT_FOUND, "not_found",
                    "message " + messageId + " is not visible to this "
                            + "account in chat " + chatId);
        }
        if (message.media == null
                || message.media instanceof TLRPC.TL_messageMediaEmpty) {
            return errorResponse(VeloHttp.Status.NOT_FOUND, "no_media",
                    "message " + messageId + " has no media");
        }
        TLRPC.MessageMedia media = message.media;
        // A webpage preview carries its own photo/document; bots send most
        // of their media that way. A media Telegram displays must never
        // end in "unsupported media kind".
        if (media instanceof TLRPC.TL_messageMediaWebPage
                && media.webpage != null) {
            if (media.webpage.photo != null) {
                TLRPC.TL_messageMediaPhoto photoHolder =
                        new TLRPC.TL_messageMediaPhoto();
                photoHolder.photo = media.webpage.photo;
                photoHolder.flags |= 1;
                media = photoHolder;
            } else if (media.webpage.document != null) {
                TLRPC.TL_messageMediaDocument docHolder =
                        new TLRPC.TL_messageMediaDocument();
                docHolder.document = media.webpage.document;
                docHolder.flags |= 1;
                media = docHolder;
            }
        }
        if (media.game != null) {
            if (media.game.photo != null) {
                TLRPC.TL_messageMediaPhoto photoHolder =
                        new TLRPC.TL_messageMediaPhoto();
                photoHolder.photo = media.game.photo;
                photoHolder.flags |= 1;
                media = photoHolder;
            } else if (media.game.document != null) {
                TLRPC.TL_messageMediaDocument docHolder =
                        new TLRPC.TL_messageMediaDocument();
                docHolder.document = media.game.document;
                docHolder.flags |= 1;
                media = docHolder;
            }
        }
        FileLoader loader = FileLoader.getInstance(account);
        File file = null;
        long expected = 0;
        String fileName = "file_" + messageId;
        String mime = null;
        ImageLocation imageLocation = null;
        TLObject imageParent = null;
        TLRPC.Document document = null;
        if (media instanceof TLRPC.TL_messageMediaPhoto
                && media.photo != null) {
            TLRPC.PhotoSize best = FileLoader
                    .getClosestPhotoSizeWithSize(media.photo.sizes, 1280);
            if (best == null) {
                return errorResponse(VeloHttp.Status.NOT_FOUND,
                        "unsupported", "no photo size");
            }
            file = loader.getPathToAttach(best, true);
            expected = best.size;
            fileName = "photo_" + messageId + ".jpg";
            mime = "image/jpeg";
            imageLocation = ImageLocation.getForPhoto(best, media.photo);
            imageParent = media.photo;
        } else if (media.document != null) {
            document = media.document;
            if (thumb) {
                TLRPC.PhotoSize size = document.thumbs.isEmpty() ? null
                        : FileLoader.getClosestPhotoSizeWithSize(
                                document.thumbs, 320);
                if (size == null) {
                    return errorResponse(VeloHttp.Status.NOT_FOUND,
                            "unsupported",
                            "no thumbnail for this file");
                }
                file = loader.getPathToAttach(size, true);
                expected = size.size;
                mime = "image/jpeg";
                fileName = "thumb_" + messageId + ".jpg";
                imageLocation = ImageLocation.getForDocument(size, document);
                imageParent = document;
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
            }
        } else {
            return errorResponse(VeloHttp.Status.NOT_FOUND,
                    "unsupported", "unsupported media kind");
        }
        if (file == null) {
            return errorResponse(VeloHttp.Status.NOT_FOUND,
                    "unsupported", "no file path for this media");
        }
        if (mime == null || mime.isEmpty()) {
            mime = sniffMime(file, "application/octet-stream");
        }
        String disposition = download
                ? "attachment; filename=\""
                        + fileName.replace("\\", "_").replace("\"", "_")
                        + "\""
                : null;
        boolean complete = file.isFile() && file.length() > 0
                && (expected <= 0 || file.length() >= expected);
        if (complete) {
            // Already on the phone: served from that exact copy, with
            // ETag + Range. No Telegram re-download, ever.
            return fileResponse(session, file, mime, disposition);
        }
        if ("1".equals(parms.get("peek"))) {
            // velo34 MCP only_if_downloaded: report state, start nothing.
            JSONObject info = new JSONObject();
            info.put("ok", true);
            info.put("downloaded", false);
            info.put("expected_size", expected);
            info.put("on_disk_bytes", file.isFile() ? file.length() : 0);
            info.put("file_name", fileName);
            info.put("mime", mime);
            return VeloHttp.Response.json(VeloHttp.Status.ACCEPTED, info);
        }
        // Not complete yet: ask the loader once (high priority: the user
        // is looking at it) and stream the file while it grows, so the
        // first byte is served immediately instead of after the whole
        // download. Slow files never hold an API command thread: this
        // runs on the media lane and is capped by MEDIA_SLOTS.
        MEDIA_WAITING.incrementAndGet();
        boolean slotAcquired;
        try {
            slotAcquired = MEDIA_SLOTS.tryAcquire(3, TimeUnit.SECONDS);
        } finally {
            MEDIA_WAITING.decrementAndGet();
        }
        if (!slotAcquired) {
            JSONObject busyBody = new JSONObject();
            busyBody.put("ok", false);
            busyBody.put("error", "media queue is busy; retry");
            // velo36: precise code (was reported as telegram_error).
            busyBody.put("code", "media_busy");
            busyBody.put("retry_after", 3);
            busyBody.put("queue", mediaQueueJson());
            VeloHttp.Response busy = VeloHttp.Response.json(
                    VeloHttp.Status.SERVICE_UNAVAILABLE, busyBody);
            busy.addHeader("Retry-After", "3");
            return busy;
        }
        boolean acquired = true;
        try {
            try {
                if (document != null) {
                    loader.loadFile(document, null,
                            FileLoader.PRIORITY_HIGH, 0);
                } else if (imageLocation != null) {
                    loader.loadFile(imageLocation, imageParent, null,
                            FileLoader.PRIORITY_HIGH, 0);
                }
            } catch (Throwable ignored) {
            }
            // velo32: if bytes already exist, stream them now while
            // the file grows; only wait briefly for the first byte.
            File ready = file.isFile() && file.length() > 0 ? file
                    : waitForFile(file, 0, 1500);
            long total = expected > 0 ? expected
                    : (ready != null ? ready.length() : file.length());
            if (total <= 0) {
                return errorResponse(VeloHttp.Status.ACCEPTED,
                        "downloading",
                        "file is still downloading on the phone; retry");
            }
            VeloHttp.Response streamed = growingResponse(
                    session, file, total, mime, disposition);
            // velo36 LEAK FIX: growingResponse can return a plain error
            // response (file not on disk yet) with NO stream attached.
            // The old code marked the slot transferred unconditionally,
            // so that path leaked the slot forever; after a few such
            // failures every media request hit "media queue is busy".
            // Ownership transfers only when a growing stream exists;
            // otherwise the finally below releases the slot.
            acquired = !(streamed.stream instanceof GrowingFileInputStream);
            return streamed;
        } finally {
            if (acquired) {
                MEDIA_SLOTS.release();
            }
        }
    }

    /**
     * Serves a file that may still be growing: Content-Length is the final
     * size, the body reads whatever is on disk and waits for more (up to a
     * stall timeout) instead of returning the first byte only after the
     * complete download. Range is honoured, so a video can seek and resume.
     */
    private static VeloHttp.Response growingResponse(
            VeloHttp.Request session, File file, long total,
            String mime, String disposition) throws Exception {
        long start = 0;
        long end = total - 1;
        String range = session.getHeaders().get("range");
        if (range != null && range.startsWith("bytes=")) {
            String spec = range.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                try {
                    String from = spec.substring(0, dash).trim();
                    String to = spec.substring(dash + 1).trim();
                    if (from.isEmpty()) {
                        long suffix = Long.parseLong(to);
                        start = Math.max(0, total - suffix);
                    } else {
                        start = Long.parseLong(from);
                        if (!to.isEmpty()) {
                            end = Math.min(total - 1, Long.parseLong(to));
                        }
                    }
                } catch (NumberFormatException ignored) {
                    start = 0;
                    end = total - 1;
                }
            }
        }
        if (start < 0 || start >= total || end < start) {
            start = 0;
            end = total - 1;
        }
        final RandomAccessFile raf;
        try {
            raf = new RandomAccessFile(file, "r");
            raf.seek(start);
        } catch (IOException e) {
            return errorResponse(VeloHttp.Status.ACCEPTED,
                    "downloading", "file is not on disk yet; retry");
        }
        GrowingFileInputStream body = new GrowingFileInputStream(
                raf, end + 1, 30000);
        VeloHttp.Response response;
        if (start > 0 || end < total - 1) {
            response = VeloHttp.Response.newFixedLengthResponse(
                    VeloHttp.Status.PARTIAL_CONTENT, mime, body,
                    end - start + 1);
            response.addHeader("Content-Range",
                    "bytes " + start + "-" + end + "/" + total);
        } else {
            response = VeloHttp.Response.newFixedLengthResponse(
                    VeloHttp.Status.OK, mime, body, total);
        }
        response.addHeader("Accept-Ranges", "bytes");
        response.addHeader("Cache-Control", "no-store");
        // A growing body may end early on a stall; closing the connection
        // makes that an honest truncation the client retries with Range.
        response.addHeader("Connection", "close");
        if (disposition != null) {
            response.addHeader("Content-Disposition", disposition);
        }
        return response;
    }

    /** Reads a file that the loader is still writing; EOF only when the
     *  expected size is reached or the file stopped growing for a while. */
    private static class GrowingFileInputStream extends InputStream {
        private final RandomAccessFile raf;
        private final long total;
        private final long stallTimeoutMs;
        private long lastLen = -1;
        private long lastGrowthAt = System.currentTimeMillis();
        private boolean closed;
        // velo36: the media slot is released exactly once, whichever
        // path ends the stream first (EOF, stall, interrupt, close,
        // client abort). The old code released only in close(), so a
        // stream that ended by EOF/stall without close() leaked its
        // slot, and a double close() inflated the semaphore.
        private final java.util.concurrent.atomic.AtomicBoolean
                slotReleased = new java.util.concurrent.atomic.AtomicBoolean(false);

        private void releaseSlotOnce() {
            if (slotReleased.compareAndSet(false, true)) {
                MEDIA_SLOTS.release();
            }
        }

        GrowingFileInputStream(RandomAccessFile raf, long total,
                               long stallTimeoutMs) {
            this.raf = raf;
            this.total = total;
            this.stallTimeoutMs = stallTimeoutMs;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] buffer, int offset, int count)
                throws IOException {
            while (!closed) {
                long pos = raf.getFilePointer();
                long len = raf.length();
                if (pos < len) {
                    int want = (int) Math.min(count, len - pos);
                    int n = raf.read(buffer, offset, want);
                    if (n > 0) {
                        lastLen = len;
                        lastGrowthAt = System.currentTimeMillis();
                        return n;
                    }
                }
                if (pos >= total) {
                    releaseSlotOnce();
                    return -1;
                }
                if (len != lastLen) {
                    lastLen = len;
                    lastGrowthAt = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - lastGrowthAt
                        > stallTimeoutMs) {
                    releaseSlotOnce();
                    return -1;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    releaseSlotOnce();
                    return -1;
                }
            }
            releaseSlotOnce();
            return -1;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            try {
                raf.close();
            } finally {
                releaseSlotOnce();
            }
        }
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

    private static VeloHttp.Response fileResponse(
            VeloHttp.Request session, File file, String mime,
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
            VeloHttp.Response notModified = VeloHttp.Response.newFixedLengthResponse(
                    VeloHttp.Status.NOT_MODIFIED, mime, "");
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
            return VeloHttp.Response.newFixedLengthResponse(
                    VeloHttp.Status.BAD_REQUEST,
                    "text/plain", "range not satisfiable");
        }
        VeloHttp.Response response;
        if (partial) {
            response = VeloHttp.Response.newFixedLengthResponse(
                    VeloHttp.Status.PARTIAL_CONTENT, mime, in,
                    end - start + 1);
            response.addHeader("Content-Range",
                    "bytes " + start + "-" + end + "/" + length);
        } else {
            response = VeloHttp.Response.newFixedLengthResponse(
                    VeloHttp.Status.OK, mime, in, length);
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

    private static VeloHttp.Response jsonResponseFor(
            VeloHttp.Request session, JSONObject body)
            throws Exception {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        String etag = "\"" + bytes.length + "-"
                + Integer.toHexString(java.util.Arrays.hashCode(bytes)) + "\"";
        // velo32: gzip is applied once, centrally, by VeloRouter for
        // text/JSON bodies when the client accepts it. Compressing here
        // as well would double-gzip the body.
        return bytesResponse(session, bytes,
                "application/json; charset=utf-8", etag, "no-cache");
    }

    private static VeloHttp.Response bytesResponse(
            VeloHttp.Request session, byte[] data, String mime,
            String etag, String cacheControl) throws IOException {
        String ifNoneMatch = session.getHeaders().get("if-none-match");
        if (etag != null && ifNoneMatch != null && ifNoneMatch.equals(etag)) {
            // A 304 must not be auto-gzipped either: an empty body with a
            // text/json mime would still get a chunked gzip stream.
            VeloHttp.Response notModified = VeloHttp.Response.newFixedLengthResponse(
                    VeloHttp.Status.NOT_MODIFIED,
                    "application/octet-stream", "");
            notModified.addHeader("ETag", etag);
            notModified.addHeader("Cache-Control", cacheControl);
            return notModified;
        }
        VeloHttp.Response response = VeloHttp.Response.newFixedLengthResponse(
                VeloHttp.Status.OK, mime,
                new ByteArrayInputStream(data), data.length);
        if (etag != null) {
            response.addHeader("ETag", etag);
        }
        response.addHeader("Cache-Control", cacheControl);
        response.addHeader("Vary", "Accept-Encoding");
        return response;
    }

    private static VeloHttp.Response errorResponse(
            VeloHttp.Status status, String message) throws Exception {
        return errorResponse(status, null, message);
    }

    private static VeloHttp.Response errorResponse(
            VeloHttp.Status status, String code, String message)
            throws Exception {
        JSONObject err = new JSONObject();
        err.put("ok", false);
        // velo36: code is always present (structured errors everywhere).
        err.put("code", code == null || code.isEmpty()
                ? "internal_error" : code);
        err.put("error", message);
        // velo35: JSON must live in body, not stream. The MCP in-process
        // caller reads response.body; stream-only JSON parsed as empty
        // ("End of input at character 0") and hid every real error.
        return VeloHttp.Response.json(status, err);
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

    private static JSONObject readJsonBody(VeloHttp.Request session,
                                            int maxBytes) throws Exception {
        if (session.body.length > maxBytes) {
            throw new IOException("request body too large");
        }
        return session.jsonBody();
    }
}
