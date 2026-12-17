package tw.nekomimi.nekogram.settings;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Registry of media items Velo-AI knows about: photos/GIFs/stickers/files
 * the user sent into the Velo-AI chat, media forwarded into it, and
 * stickers/GIFs from the list/search tools. Every item gets a short
 * media_id ("m1", "m2", ...) the model can pass to forward_media /
 * send_sticker / send_gif. Items persist in a JSON file so "forward this"
 * still works after a restart; server documents/photos are stored as
 * serialized TL bytes (base64), local files as paths.
 */
public class VeloAiMedia {

    public static class Item {
        public String id;
        /** photo, gif, sticker, video, voice, audio, file */
        public String kind = "file";
        /** Short human description for the model (emoji, file name, ...). */
        public String description = "";
        /** Local file path, when the media is a file on this phone. */
        public String path;
        /** Server document (sticker/gif/file already on Telegram), if any. */
        public TLRPC.Document document;
        /** Server photo (forwarded into Velo-AI), if any. */
        public TLRPC.Photo photo;
        public String caption = "";
        public long time;
        // velo36: sticker-pack metadata (0/"" when unknown).
        public long packId;
        public String packTitle = "";
        public String packShortName = "";
        public int packIndex = -1;
    }

    private static final String FILE_NAME = "velo_ai_media.json";
    private static final int MAX_ITEMS = 200;

    private static final ArrayList<Item> items = new ArrayList<>();
    private static int nextNumber = 1;
    private static boolean loaded = false;

    private static synchronized void ensureLoaded() {
        if (loaded) {
            return;
        }
        loaded = true;
        try {
            File file = new File(ApplicationLoader.applicationContext.getFilesDir(), FILE_NAME);
            if (!file.isFile()) {
                return;
            }
            byte[] bytes = new byte[(int) file.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                int read = 0;
                while (read < bytes.length) {
                    int n = in.read(bytes, read, bytes.length - read);
                    if (n < 0) {
                        break;
                    }
                    read += n;
                }
            }
            JSONObject root = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            nextNumber = Math.max(1, root.optInt("next", 1));
            JSONArray array = root.optJSONArray("items");
            if (array == null) {
                return;
            }
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                Item item = new Item();
                item.id = o.optString("id", "");
                item.kind = o.optString("kind", "file");
                item.description = o.optString("description", "");
                item.path = o.has("path") ? o.optString("path", null) : null;
                item.caption = o.optString("caption", "");
                item.time = o.optLong("time", 0);
                item.packId = o.optLong("pack_id", 0);
                item.packTitle = o.optString("pack_title", "");
                item.packShortName = o.optString("pack_short_name", "");
                item.packIndex = o.optInt("pack_index", -1);
                if (o.has("document")) {
                    item.document = deserializeDocument(o.optString("document", ""));
                }
                if (o.has("photo")) {
                    item.photo = deserializePhoto(o.optString("photo", ""));
                }
                if (!item.id.isEmpty()) {
                    items.add(item);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static synchronized void save() {
        try {
            JSONObject root = new JSONObject();
            root.put("next", nextNumber);
            JSONArray array = new JSONArray();
            for (Item item : items) {
                JSONObject o = new JSONObject();
                o.put("id", item.id);
                o.put("kind", item.kind);
                o.put("description", item.description);
                if (item.path != null) {
                    o.put("path", item.path);
                }
                o.put("caption", item.caption);
                o.put("time", item.time);
                if (item.packId != 0) {
                    o.put("pack_id", item.packId);
                    o.put("pack_title", item.packTitle);
                    o.put("pack_short_name", item.packShortName);
                    o.put("pack_index", item.packIndex);
                }
                String doc = serialize(item.document);
                if (doc != null) {
                    o.put("document", doc);
                }
                String photo = serialize(item.photo);
                if (photo != null) {
                    o.put("photo", photo);
                }
                array.put(o);
            }
            root.put("items", array);
            File file = new File(ApplicationLoader.applicationContext.getFilesDir(), FILE_NAME);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static String serialize(TLObject object) {
        if (object == null) {
            return null;
        }
        try {
            SerializedData data = new SerializedData(object.getObjectSize());
            object.serializeToStream(data);
            return Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    private static TLRPC.Document deserializeDocument(String base64) {
        try {
            if (base64 == null || base64.isEmpty()) {
                return null;
            }
            SerializedData data = new SerializedData(Base64.decode(base64, Base64.NO_WRAP));
            return TLRPC.Document.TLdeserialize(data, data.readInt32(false), false);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    private static TLRPC.Photo deserializePhoto(String base64) {
        try {
            if (base64 == null || base64.isEmpty()) {
                return null;
            }
            SerializedData data = new SerializedData(Base64.decode(base64, Base64.NO_WRAP));
            return TLRPC.Photo.TLdeserialize(data, data.readInt32(false), false);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /**
     * Registers an item and returns it with its media_id. velo36: a
     * Telegram document always gets the SAME media_id ("doc<document_id>")
     * on every call — search_stickers used to mint a fresh mNNN handle
     * per search, so the same sticker changed id between calls and
     * "first sticker of pack X" was not deterministic. Re-registering a
     * known document refreshes the stored document and returns the
     * existing item (pack metadata already known is kept).
     */
    public static synchronized Item register(String kind, String description, String path,
                                             TLRPC.Document document, TLRPC.Photo photo,
                                             String caption) {
        ensureLoaded();
        if (document != null && document.id != 0) {
            for (Item existing : items) {
                if (existing.document != null
                        && existing.document.id == document.id) {
                    existing.document = document;
                    if (kind != null && !kind.isEmpty()) {
                        existing.kind = kind;
                    }
                    if (description != null && !description.isEmpty()) {
                        existing.description = description;
                    }
                    existing.time = System.currentTimeMillis();
                    save();
                    return existing;
                }
            }
        }
        Item item = new Item();
        item.id = document != null && document.id != 0
                ? "doc" + document.id : "m" + (nextNumber++);
        item.kind = kind == null ? "file" : kind;
        item.description = description == null ? "" : description;
        item.path = path;
        item.document = document;
        item.photo = photo;
        item.caption = caption == null ? "" : caption;
        item.time = System.currentTimeMillis();
        items.add(item);
        while (items.size() > MAX_ITEMS) {
            items.remove(0);
        }
        save();
        return item;
    }

    /** Records sticker-pack metadata on a registered item (velo36). */
    public static synchronized void setPackInfo(Item item, long packId,
            String packTitle, String packShortName, int packIndex) {
        if (item == null) {
            return;
        }
        ensureLoaded();
        item.packId = packId;
        item.packTitle = packTitle == null ? "" : packTitle;
        item.packShortName = packShortName == null ? "" : packShortName;
        item.packIndex = packIndex;
        save();
    }

    public static synchronized Item get(String id) {
        ensureLoaded();
        if (id == null) {
            return null;
        }
        String wanted = id.trim();
        for (Item item : items) {
            if (item.id.equals(wanted)) {
                return item;
            }
        }
        // velo36: accept the stable document form even for items that
        // were registered under an old mNNN handle.
        if (wanted.startsWith("doc")) {
            try {
                long documentId = Long.parseLong(wanted.substring(3));
                for (Item item : items) {
                    if (item.document != null
                            && item.document.id == documentId) {
                        return item;
                    }
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    public static synchronized Item latest() {
        ensureLoaded();
        return items.isEmpty() ? null : items.get(items.size() - 1);
    }

    public static synchronized List<Item> recent(int limit) {
        ensureLoaded();
        int from = Math.max(0, items.size() - limit);
        return new ArrayList<>(items.subList(from, items.size()));
    }

    /** One-line-per-item note for the model, or null when empty. */
    public static String mediaNote() {
        List<Item> recent = recent(12);
        if (recent.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Registered media you can forward/send by media_id "
                + "(forward_media / send_sticker / send_gif), newest last:\n");
        for (Item item : recent) {
            sb.append("- ").append(item.id).append(": ").append(item.kind);
            if (!item.description.isEmpty()) {
                sb.append(" ").append(item.description);
            }
            if (!item.caption.isEmpty()) {
                sb.append(" caption=\"").append(item.caption).append("\"");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    // ------------------------------------------------------------------
    // Classification / description helpers
    // ------------------------------------------------------------------

    public static String kindOfDocument(TLRPC.Document document) {
        if (document == null) {
            return "file";
        }
        if (MessageObject.isStickerDocument(document)) {
            return "sticker";
        }
        if (MessageObject.isGifDocument(document)) {
            return "gif";
        }
        if (MessageObject.isVoiceDocument(document)) {
            return "voice";
        }
        if (MessageObject.isRoundVideoDocument(document)) {
            return "video";
        }
        if (MessageObject.isVideoDocument(document)) {
            return "video";
        }
        String mime = document.mime_type == null ? "" : document.mime_type;
        if (mime.startsWith("audio/")) {
            return "audio";
        }
        if (mime.startsWith("image/")) {
            return "photo";
        }
        return "file";
    }

    public static TLRPC.DocumentAttribute attributeOf(TLRPC.Document document,
                                                      Class<? extends TLRPC.DocumentAttribute> type) {
        if (document == null || document.attributes == null) {
            return null;
        }
        for (TLRPC.DocumentAttribute attr : document.attributes) {
            if (type.isInstance(attr)) {
                return attr;
            }
        }
        return null;
    }

    /** Sticker emoji (alt) or file name or mime — whatever identifies it. */
    public static String describeDocument(TLRPC.Document document) {
        if (document == null) {
            return "";
        }
        TLRPC.DocumentAttribute sticker = attributeOf(document,
                TLRPC.TL_documentAttributeSticker.class);
        if (sticker != null && sticker.alt != null && !sticker.alt.isEmpty()) {
            return sticker.alt;
        }
        String name = MessageObject.getFileName(document);
        if (name != null && !name.isEmpty()) {
            return name;
        }
        return document.mime_type == null ? "" : document.mime_type;
    }

    public static int durationOf(TLRPC.Document document) {
        TLRPC.DocumentAttribute video = attributeOf(document,
                TLRPC.TL_documentAttributeVideo.class);
        if (video != null && video.duration > 0) {
            return (int) video.duration;
        }
        TLRPC.DocumentAttribute audio = attributeOf(document,
                TLRPC.TL_documentAttributeAudio.class);
        if (audio != null && audio.duration > 0) {
            return (int) audio.duration;
        }
        return 0;
    }
}
