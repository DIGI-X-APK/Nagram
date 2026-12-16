package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The Velo-AI conversation lives in a REAL Telegram chat (ChatActivity)
 * against a fake local-only bot user. Nothing about this dialog ever
 * touches the server: sends are intercepted in ChatActivityEnterView
 * before any network code, and ChatActivity is patched (guarded to this
 * dialog only) to load history from the on-device DB only.
 *
 * Two invariants keep the chat working across process death:
 *
 * 1. The fake user is a modern TL_user (int64 id) persisted into the
 *    on-device users table, and ensureVeloAiUser() repairs the in-memory
 *    copy whenever it is missing or has been replaced by a deleted/empty
 *    placeholder. The old code injected a TL_userForeign_old2 into memory
 *    only (putUser, never persisted; that class also serializes the id
 *    as int32, truncating 4242424242), so after a restart the dialog's
 *    user could not be resolved locally and the header fell back to
 *    "Deleted Account" with the "Delete this chat" bar
 *    (UserObject.isDeleted() is true for null/deleted/empty users).
 *
 * 2. Messages get positive, strictly increasing local ids from a
 *    persisted counter. The old code used UserConfig.getNewMessageId()
 *    (negative, decreasing), which is designed for transient pending
 *    outgoing messages that the server later replaces with a positive
 *    id. For permanent local history it breaks dialog bookkeeping:
 *    MessagesStorage only advances dialogs.last_mid for
 *    message.id >= last_mid, unread/first-unread tracking assumes
 *    positive ids, and ChatActivity's LOAD_FROM_UNREAD first load can
 *    return zero rows (or fall through to a server history request for
 *    a peer that does not exist), leaving an empty chat body.
 */
public class VeloAiDialog {

    /** Fake user id. Positive, and far from every real/service id in use. */
    public static final long VELO_AI_USER_ID = 4242424242L;

    private static final String KEY_NEXT_MESSAGE_ID = "velo_ai_next_message_id";

    /** Accounts whose fake user has been queued for DB persistence in this process. */
    private static final HashSet<Integer> persistedAccounts = new HashSet<>();

    private static boolean avatarFilesChecked;

    /**
     * Recent local messages by local id (velo24), so an agent reply can
     * quote a message by id without a DB round-trip. Bounded; the DB is the
     * fallback (see {@link #findLocalMessage(int, int)}).
     */
    private static final LinkedHashMap<Integer, TLRPC.Message> recentLocalMessages =
            new LinkedHashMap<Integer, TLRPC.Message>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, TLRPC.Message> eldest) {
                    return size() > 300;
                }
            };

    /**
     * velo24 shared-history migration state. Migrated flags are PER ACCOUNT
     * (KEY_SHARED_HISTORY_MIGRATED + "_" + account; the bare key is the old
     * global flag, kept only as a legacy marker): an account that was
     * inactive during the first merge has no flag, so its first Velo-AI
     * open/append merges it then. sharedHistoryMigrationRunLock serialises
     * migrations against each other (held for the whole merge, background
     * thread only); sharedHistoryMigrationLock is held only while queueing
     * migration writes / clear deletes, so clearHistory never blocks on a
     * long merge read. sharedHistoryClearGeneration (guarded by the second
     * lock) is bumped by clearHistory so a migration that read history
     * before a clear aborts instead of resurrecting it.
     */
    private static final Object sharedHistoryMigrationRunLock = new Object();
    private static final Object sharedHistoryMigrationLock = new Object();
    /** Accounts with a migration thread queued/running in this process. */
    private static final HashSet<Integer> sharedHistoryMigrationQueued = new HashSet<>();
    private static int sharedHistoryClearGeneration;
    private static final String KEY_SHARED_HISTORY_MIGRATED = "velo_ai_shared_history_v24";

    /**
     * Returns the fake Velo-AI user, injecting/repairing it first if needed.
     * Idempotent and cheap when the in-memory user is already correct, so it
     * is safe to call on every chat open, send and interface update. The user
     * is also persisted to the on-device DB (once per account per process,
     * and again after every repair) so it survives process death.
     */
    public static TLRPC.User ensureVeloAiUser(int account) {
        MessagesController messagesController = MessagesController.getInstance(account);
        try {
            TLRPC.User user = messagesController.getUser(VELO_AI_USER_ID);
            if (isValidVeloUser(user)) {
                // Once per process; repairs avatar cache files after a
                // cache clear even when the user itself came from the DB.
                writeAvatarFiles();
                synchronized (persistedAccounts) {
                    if (!persistedAccounts.contains(account)) {
                        persistUser(account, user);
                    }
                }
                return user;
            }
            TLRPC.TL_user fake = buildFakeUser();
            messagesController.putUser(fake, false);
            writeAvatarFiles();
            synchronized (persistedAccounts) {
                persistUser(account, fake);
            }
            return fake;
        } catch (Throwable e) {
            FileLog.e(e);
            TLRPC.User user = messagesController.getUser(VELO_AI_USER_ID);
            return user != null ? user : buildFakeUser();
        }
    }

    private static boolean isValidVeloUser(TLRPC.User user) {
        return user != null
                && !user.deleted
                && !(user instanceof TLRPC.TL_userDeleted_old2)
                && !(user instanceof TLRPC.TL_userEmpty)
                && "Velo-AI".equals(user.first_name)
                && "velo_ai".equals(user.username)
                && user.bot
                && user.access_hash != 0
                && user.photo instanceof TLRPC.TL_userProfilePhoto
                && user.photo.photo_id == VELO_AI_USER_ID
                && user.photo.photo_small != null
                && user.photo.photo_big != null;
    }

    private static TLRPC.TL_user buildFakeUser() {
        // Modern TL_user: int64 id, so 4242424242 survives DB serialization
        // (TL_userForeign_old2 writes (int) id and would truncate it).
        // The "ai" username suffix makes the chat subtitle read "AI"
        // (UserObject.getBotStatus).
        TLRPC.TL_user fake = new TLRPC.TL_user();
        fake.id = VELO_AI_USER_ID;
        // ImageLocation.getForUser() returns null when access_hash == 0,
        // which is why the avatar used to fall back to a letter. This is a
        // local-only placeholder value, never sent anywhere meaningful:
        // every server request for this peer is guarded off in ChatActivity.
        fake.access_hash = VELO_AI_USER_ID;
        fake.first_name = "Velo-AI";
        fake.username = "velo_ai";
        fake.bot = true;
        // TL_userProfilePhoto only serializes photo_id + dc_id; on read it
        // reconstructs photo_small as volume_id=-photo_id, local_id='a' and
        // photo_big as volume_id=-photo_id, local_id='c'. Build the in-memory
        // locations exactly that way so they match after a DB round-trip,
        // and writeAvatarFiles() puts the VELO icon JPEG where ImageLoader
        // looks for those locations in its disk cache.
        TLRPC.TL_userProfilePhoto photo = new TLRPC.TL_userProfilePhoto();
        photo.photo_id = VELO_AI_USER_ID;
        photo.dc_id = 1;
        photo.photo_small = avatarLocation('a');
        photo.photo_big = avatarLocation('c');
        fake.photo = photo;
        // FLAG_0 access_hash, FLAG_1 first_name, FLAG_3 username,
        // FLAG_5 photo, FLAG_14 bot (also set from the bot field on write).
        fake.flags = (1 << 0) | (1 << 1) | (1 << 3) | (1 << 5) | (1 << 14);
        return fake;
    }

    private static TLRPC.TL_fileLocationToBeDeprecated avatarLocation(int localId) {
        TLRPC.TL_fileLocationToBeDeprecated location = new TLRPC.TL_fileLocationToBeDeprecated();
        location.volume_id = -VELO_AI_USER_ID;
        location.local_id = localId;
        location.dc_id = 1;
        location.file_reference = new byte[0];
        return location;
    }

    /** Queues the fake user into the on-device users table. Caller holds persistedAccounts lock. */
    private static void persistUser(int account, TLRPC.User user) {
        ArrayList<TLRPC.User> users = new ArrayList<>();
        users.add(user);
        MessagesStorage.getInstance(account).putUsersAndChats(users, null, false, true);
        persistedAccounts.add(account);
    }

    /**
     * Writes the bundled VELO icon (R.drawable.ic_velo_ai) as the avatar JPEG
     * ImageLoader expects for the fake user's photo locations. Cache file
     * name is volume_id + "_" + local_id + ".jpg"; write both sizes into
     * both the cache and image dirs so the lookup hits regardless of which
     * branch ImageLoader takes. Only writes when a file is missing, so a
     * cleared cache is repaired on the next ensure after restart.
     */
    private static void writeAvatarFiles() {
        synchronized (VeloAiDialog.class) {
            if (avatarFilesChecked) {
                return;
            }
            avatarFilesChecked = true;
        }
        try {
            File[] dirs = new File[]{
                    FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE),
                    FileLoader.getDirectory(FileLoader.MEDIA_DIR_IMAGE)
            };
            String[] names = new String[]{
                    (-VELO_AI_USER_ID) + "_" + ((int) 'a') + ".jpg",
                    (-VELO_AI_USER_ID) + "_" + ((int) 'c') + ".jpg"
            };
            boolean anyMissing = false;
            for (File dir : dirs) {
                if (dir == null) {
                    continue;
                }
                for (String name : names) {
                    File file = new File(dir, name);
                    if (!file.exists() || file.length() == 0) {
                        anyMissing = true;
                    }
                }
            }
            if (!anyMissing) {
                return;
            }
            Bitmap bitmap = BitmapFactory.decodeResource(
                    ApplicationLoader.applicationContext.getResources(), R.drawable.ic_velo_ai);
            if (bitmap == null) {
                return;
            }
            for (File dir : dirs) {
                if (dir == null) {
                    continue;
                }
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                for (String name : names) {
                    File file = new File(dir, name);
                    if (file.exists() && file.length() > 0) {
                        continue;
                    }
                    FileOutputStream out = null;
                    try {
                        out = new FileOutputStream(file);
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
                        out.flush();
                    } catch (Throwable e) {
                        FileLog.e(e);
                    } finally {
                        if (out != null) {
                            try {
                                out.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            }
            bitmap.recycle();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /**
     * Ensures the dialog row exists in the DB before a message is stored.
     * putDialogs(check=1) inserts the row only if missing (existing
     * last_mid/unread are kept), removes the id from unknownDialogsIds and
     * persists the fake user. Without this, storing a positive-id message
     * for a dialog the storage layer does not know would make
     * updateInterfaceWithMessages() call loadUnknownDialog(), a server
     * request for a peer that does not exist. Both calls go through the
     * same storage queue, so the row is in place before putMessages runs.
     */
    private static void ensureDialogRow(int account, TLRPC.User user) {
        TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
        dialog.peer = new TLRPC.TL_peerUser();
        dialog.peer.user_id = VELO_AI_USER_ID;
        dialog.id = VELO_AI_USER_ID;
        dialog.top_message = 0;
        dialog.read_inbox_max_id = 0;
        dialog.read_outbox_max_id = 0;
        dialog.unread_count = 0;
        dialog.folder_id = 0;
        TLRPC.TL_messages_dialogs dialogs = new TLRPC.TL_messages_dialogs();
        dialogs.dialogs.add(dialog);
        dialogs.users.add(user);
        MessagesStorage.getInstance(account).putDialogs(dialogs, 1);
    }

    /**
     * Positive, strictly increasing local message id, persisted across
     * process death. Uniqueness only has to hold inside this dialog
     * (messages_v2 is keyed by mid+uid), and no server ids ever enter it.
     */
    private static synchronized int nextLocalMessageId() {
        SharedPreferences prefs = ApplicationLoader.applicationContext
                .getSharedPreferences(VeloAiConfig.PREFS_NAME, Context.MODE_PRIVATE);
        int id = prefs.getInt(KEY_NEXT_MESSAGE_ID, 1);
        if (id < 1) {
            id = 1;
        }
        prefs.edit().putInt(KEY_NEXT_MESSAGE_ID, id + 1).commit();
        return id;
    }

    public static boolean isVeloAiDialog(long dialogId) {
        return dialogId == VELO_AI_USER_ID;
    }

    /** Opens the Velo-AI conversation as a real Telegram chat. */
    public static void openChat(BaseFragment fragment) {
        if (fragment == null) {
            return;
        }
        // Remember which chat the user was in before opening Velo-AI, so the
        // agent knows what "this chat" means.
        VeloAiController.getInstance().captureCurrentChat();
        int account = fragment.getCurrentAccount();
        maybeMigrateSharedHistory(account);
        ensureVeloAiUser(account);
        Bundle args = new Bundle();
        args.putLong("user_id", VELO_AI_USER_ID);
        fragment.presentFragment(new ChatActivity(args));
    }

    /**
     * Appends a message to the local-only dialog: stored in the on-device DB
     * with a positive increasing local id (see class doc) and shown in the
     * open chat via updateInterfaceWithMessages. velo24: the message is
     * fanned out to EVERY activated account under the same local id, so the
     * Velo-AI chat is one shared conversation whichever account is selected.
     * Returns the local message id, or 0 on failure. Never throws.
     */
    public static int appendLocalMessage(int account, String text, boolean outgoing) {
        return appendLocalMessage(account, text, outgoing, 0);
    }

    /**
     * Same as {@link #appendLocalMessage(int, String, boolean)} but the new
     * message quotes the local message {@code replyToLocalId} (0 = no quote).
     * This is the plumbing for agent replies that quote a message in this
     * chat; the quoted message is resolved from the recent-message cache or
     * the on-device DB. Returns the new local id, or 0 on failure.
     */
    public static int appendLocalMessage(int account, String text, boolean outgoing,
                                         int replyToLocalId) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        ParsedText parsed = parseMarkdown(account, text);
        AppendSpec spec = new AppendSpec();
        spec.text = parsed.text;
        spec.entities = parsed.entities;
        spec.media = new TLRPC.TL_messageMediaEmpty();
        spec.outgoing = outgoing;
        if (replyToLocalId > 0) {
            spec.replyToMessage = findLocalMessage(account, replyToLocalId);
        }
        return appendLocal(account, spec);
    }

    /**
     * Appends a media message (photo/document/location/contact/poll/...) to
     * the local-only dialog. The media object is stored as-is; server
     * documents/photos keep their identity so they render (and can be
     * re-downloaded) exactly like in a real chat. Returns the local id.
     * Never throws.
     */
    public static int appendLocalMediaMessage(int account, TLRPC.MessageMedia media,
                                              String caption,
                                              ArrayList<TLRPC.MessageEntity> entities,
                                              boolean outgoing, long groupedId,
                                              String attachPath) {
        return appendLocalMediaMessage(account, media, caption, entities, outgoing,
                groupedId, attachPath, 0);
    }

    /** Media append quoting local message {@code replyToLocalId} (0 = none). */
    public static int appendLocalMediaMessage(int account, TLRPC.MessageMedia media,
                                              String caption,
                                              ArrayList<TLRPC.MessageEntity> entities,
                                              boolean outgoing, long groupedId,
                                              String attachPath, int replyToLocalId) {
        if (media == null) {
            return appendLocalMessage(account, caption, outgoing, replyToLocalId);
        }
        AppendSpec spec = new AppendSpec();
        spec.text = caption == null ? "" : caption;
        spec.entities = entities;
        spec.media = media;
        spec.outgoing = outgoing;
        spec.groupedId = groupedId;
        spec.attachPath = attachPath;
        if (replyToLocalId > 0) {
            spec.replyToMessage = findLocalMessage(account, replyToLocalId);
        }
        return appendLocal(account, spec);
    }

    private static class ParsedText {
        String text;
        ArrayList<TLRPC.MessageEntity> entities;
    }

    /**
     * Parses markdown into Telegram entities with the same helper the app
     * uses for sending (MediaDataController.getEntities): it strips the
     * ** / * / ` markers from the text and returns the entity list, so the
     * message renders bold/italic/code/links exactly like a real message
     * instead of showing raw markdown.
     */
    private static ParsedText parseMarkdown(int account, String text) {
        ParsedText parsed = new ParsedText();
        parsed.text = text;
        try {
            CharSequence[] holder = new CharSequence[]{text};
            parsed.entities = MediaDataController.getInstance(account)
                    .getEntities(holder, true);
            if (holder[0] != null) {
                parsed.text = holder[0].toString();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return parsed;
    }

    /** Everything one local append needs; reply/forward/markup are optional. */
    private static class AppendSpec {
        String text = "";
        ArrayList<TLRPC.MessageEntity> entities;
        TLRPC.MessageMedia media;
        boolean outgoing;
        long groupedId;
        String attachPath;
        /** Quoted message (user reply in this chat, or agent quote by id). */
        TLRPC.Message replyToMessage;
        /** Partial-text quote selection, when the user quoted part of a message. */
        ChatActivity.ReplyQuote replyQuote;
        /** Forward header; when set the message renders as a real forward. */
        TLRPC.TL_messageFwdHeader fwdFrom;
        TLRPC.ReplyMarkup replyMarkup;
        long viaBotId;
        boolean invertMedia;
    }

    /**
     * Accounts the shared Velo-AI history lives in: the origin account first,
     * then every other activated account. Never empty.
     */
    public static ArrayList<Integer> activatedAccounts(int originAccount) {
        LinkedHashSet<Integer> accounts = new LinkedHashSet<>();
        accounts.add(originAccount);
        try {
            for (Integer a : SharedConfig.activeAccounts) {
                if (a != null && UserConfig.getInstance(a).isClientActivated()) {
                    accounts.add(a);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return new ArrayList<>(accounts);
    }

    /**
     * Deep copy of a TL message via serialize/deserialize (the same method
     * TLObject.deepCopy uses elsewhere), restoring the custom fields that
     * TL serialization does not carry. Returns null on failure.
     */
    private static TLRPC.Message cloneMessage(TLRPC.Message msg) {
        if (msg == null) {
            return null;
        }
        try {
            TLRPC.Message copy = TLObject.deepCopy(msg, TLRPC.Message::TLdeserialize);
            if (copy == null) {
                return null;
            }
            copy.dialog_id = msg.dialog_id;
            copy.attachPath = msg.attachPath;
            copy.out = msg.out;
            copy.unread = msg.unread;
            copy.send_state = msg.send_state;
            copy.random_id = msg.random_id;
            copy.local_id = msg.local_id;
            copy.fwd_msg_id = msg.fwd_msg_id;
            copy.replyMessage = msg.replyMessage == null ? null : cloneMessage(msg.replyMessage);
            return copy;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /**
     * Finds a message of this dialog by local id: recent cache first, then
     * the on-device DB. The DB read blocks on the storage queue, so on the
     * UI thread only the cache is consulted. Returns null when not found.
     */
    public static TLRPC.Message findLocalMessage(int account, int localId) {
        if (localId <= 0) {
            return null;
        }
        synchronized (recentLocalMessages) {
            TLRPC.Message cached = recentLocalMessages.get(localId);
            if (cached != null) {
                return cached;
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return null;
        }
        try {
            TLRPC.Message msg = MessagesStorage.getInstance(account)
                    .getMessage(VELO_AI_USER_ID, localId);
            if (msg != null) {
                msg.dialog_id = VELO_AI_USER_ID;
                synchronized (recentLocalMessages) {
                    recentLocalMessages.put(localId, msg);
                }
            }
            return msg;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    private static void rememberLocalMessage(TLRPC.Message msg) {
        if (msg == null || msg.id <= 0) {
            return;
        }
        synchronized (recentLocalMessages) {
            recentLocalMessages.put(msg.id, msg);
        }
    }

    /**
     * Core append (velo24): builds the message once under one global local
     * id, then writes a clone into every activated account (outgoing
     * from_id adjusted per account) and refreshes each account's open chat.
     * Returns the local id, or 0 on failure. Never throws.
     */
    private static int appendLocal(int account, AppendSpec spec) {
        try {
            maybeMigrateSharedHistory(account);
            TLRPC.TL_message msg = new TLRPC.TL_message();
            msg.id = nextLocalMessageId();
            msg.local_id = 0;
            msg.random_id = Utilities.random.nextLong();
            msg.date = ConnectionsManager.getInstance(account).getCurrentTime();
            msg.dialog_id = VELO_AI_USER_ID;
            msg.peer_id = MessagesController.getInstance(account).getPeer(VELO_AI_USER_ID);
            msg.from_id = new TLRPC.TL_peerUser();
            msg.from_id.user_id = spec.outgoing
                    ? UserConfig.getInstance(account).getClientUserId() : VELO_AI_USER_ID;
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
            msg.message = spec.text == null ? "" : spec.text;
            if (spec.entities != null && !spec.entities.isEmpty()) {
                msg.entities = spec.entities;
                // Without this flag the entities are dropped when the
                // message is serialized to / reloaded from the DB.
                msg.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            }
            msg.media = spec.media == null ? new TLRPC.TL_messageMediaEmpty() : spec.media;
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            msg.invert_media = spec.invertMedia;
            if (spec.groupedId != 0) {
                msg.grouped_id = spec.groupedId;
                msg.flags |= 131072; // grouped (album), same as SendMessagesHelper
            }
            if (spec.attachPath != null) {
                msg.attachPath = spec.attachPath;
            }
            if (spec.fwdFrom != null) {
                msg.fwd_from = spec.fwdFrom;
                msg.flags |= TLRPC.MESSAGE_FLAG_FWD;
            }
            if (spec.replyMarkup != null) {
                msg.reply_markup = spec.replyMarkup;
                msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MARKUP;
            }
            if (spec.viaBotId != 0) {
                msg.via_bot_id = spec.viaBotId;
                msg.flags |= TLRPC.MESSAGE_FLAG_HAS_BOT_ID;
            }
            applyReplyHeader(msg, spec);
            msg.out = spec.outgoing;
            msg.unread = !spec.outgoing;
            msg.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
            rememberLocalMessage(msg);

            for (int targetAccount : activatedAccounts(account)) {
                try {
                    TLRPC.Message copy = targetAccount == account ? msg : cloneMessage(msg);
                    if (copy == null) {
                        continue;
                    }
                    if (spec.outgoing) {
                        // "Me" is a different user id in every account.
                        copy.from_id = new TLRPC.TL_peerUser();
                        copy.from_id.user_id =
                                UserConfig.getInstance(targetAccount).getClientUserId();
                    } else if (targetAccount != account) {
                        // Shared history: only the origin account gets the
                        // unread badge, other accounts just get the message.
                        copy.unread = false;
                    }
                    TLRPC.User veloUser = ensureVeloAiUser(targetAccount);
                    ensureDialogRow(targetAccount, veloUser);
                    final ArrayList<TLRPC.Message> arr = new ArrayList<>();
                    arr.add(copy);
                    MessagesStorage.getInstance(targetAccount)
                            .putMessages(arr, false, true, false, 0, 0, 0);
                    final MessageObject obj =
                            new MessageObject(targetAccount, copy, false, false);
                    final ArrayList<MessageObject> objArr = new ArrayList<>();
                    objArr.add(obj);
                    final int acc = targetAccount;
                    // updateInterfaceWithMessages touches the UI; run it there.
                    AndroidUtilities.runOnUIThread(() -> {
                        MessagesController.getInstance(acc)
                                .updateInterfaceWithMessages(VELO_AI_USER_ID, objArr, 0);
                        NotificationCenter.getInstance(acc)
                                .postNotificationName(NotificationCenter.dialogsNeedReload);
                    });
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
            return msg.id;
        } catch (Throwable e) {
            FileLog.e(e);
            return 0;
        }
    }

    /**
     * Sets the reply header exactly like SendMessagesHelper builds it for a
     * real send (flags 16 = reply_to_msg_id present; partial quote adds
     * quote=true + 64 quote_text + 1024 quote_offset + 128 quote_entities).
     * reply_to_peer_id stays null: the quoted message is in this dialog.
     * msg.replyMessage is set so the quote renders immediately; on reload
     * MessagesStorage resolves it from reply_to_msg_id / replydata.
     */
    private static void applyReplyHeader(TLRPC.TL_message msg, AppendSpec spec) {
        TLRPC.Message quoted = spec.replyToMessage;
        if (quoted == null || quoted.id == 0) {
            return;
        }
        TLRPC.TL_messageReplyHeader header = new TLRPC.TL_messageReplyHeader();
        header.flags |= 16;
        header.reply_to_msg_id = quoted.id;
        ChatActivity.ReplyQuote quote = spec.replyQuote;
        if (quote != null && quote.getText() != null && !quote.getText().isEmpty()
                && !quote.poll && !quote.todo) {
            header.quote = true;
            header.flags |= 64 | 1024;
            header.quote_text = quote.getText();
            header.quote_offset = quote.getQuoteOffset();
            ArrayList<TLRPC.MessageEntity> quoteEntities = quote.getEntities();
            if (quoteEntities != null && !quoteEntities.isEmpty()) {
                header.quote_entities = new ArrayList<>(quoteEntities);
                header.flags |= 128;
            }
        }
        msg.reply_to = header;
        msg.flags |= TLRPC.MESSAGE_FLAG_REPLY;
        msg.replyMessage = cloneMessage(quoted);
    }

    /**
     * One-line description of a quoted message for the model, e.g.
     * [Replying to Velo-AI: "..."] / [Replying to my message: "..."] /
     * [Replying to a forwarded message from X: "..."]. Media without a
     * caption is described by type. Returns null when there is no quote.
     */
    public static String replyContextForModel(TLRPC.Message quoted,
                                              ChatActivity.ReplyQuote quote) {
        if (quoted == null) {
            return null;
        }
        String who;
        if (quoted.fwd_from != null
                && (quoted.flags & TLRPC.MESSAGE_FLAG_FWD) != 0) {
            String name = quoted.fwd_from.from_name;
            who = "a forwarded message" + (name == null || name.isEmpty()
                    ? "" : " from " + name);
        } else if (quoted.out) {
            who = "my message";
        } else {
            who = "Velo-AI";
        }
        String snippet = quote != null && quote.getText() != null
                && !quote.getText().trim().isEmpty()
                ? quote.getText().trim()
                : (quoted.message == null ? "" : quoted.message.trim());
        if (snippet.isEmpty()) {
            snippet = describeMedia(quoted.media);
        }
        if (snippet.length() > 300) {
            snippet = snippet.substring(0, 300) + "…";
        }
        return "[Replying to " + who + ": \"" + snippet + "\"]";
    }

    /** Short media type description for model context ("photo", "sticker", ...). */
    public static String describeMedia(TLRPC.MessageMedia media) {
        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty) {
            return "message";
        }
        if (media.photo != null) {
            return "photo";
        }
        if (media.document != null) {
            return VeloAiMedia.kindOfDocument(media.document);
        }
        if (media instanceof TLRPC.TL_messageMediaGeo
                || media instanceof TLRPC.TL_messageMediaGeoLive) {
            return "location";
        }
        if (media instanceof TLRPC.TL_messageMediaContact) {
            return "contact";
        }
        if (media instanceof TLRPC.TL_messageMediaPoll) {
            return "poll";
        }
        if (media instanceof TLRPC.TL_messageMediaWebPage) {
            return "link";
        }
        return "media";
    }

    /** Called on the UI thread from the ChatActivityEnterView intercept. */
    public static void handleSend(int account, String text) {
        handleSend(account, text, null, null);
    }

    /**
     * Text send into the Velo-AI chat, optionally quoting a message of this
     * chat (velo24 reply support). The visible message carries a real reply
     * header; the model text is prefixed with the quoted context so the
     * agent knows what the user is replying to. Sends while the agent is
     * working are queued by the controller, never lost.
     */
    public static void handleSend(int account, String text,
                                  MessageObject replyToMsg,
                                  ChatActivity.ReplyQuote replyQuote) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        String trimmed = text.trim();
        TLRPC.Message quoted = replyToMsg != null ? replyToMsg.messageOwner
                : (replyQuote != null && replyQuote.message != null
                        ? replyQuote.message.messageOwner : null);
        ParsedText parsed = parseMarkdown(account, trimmed);
        AppendSpec spec = new AppendSpec();
        spec.text = parsed.text;
        spec.entities = parsed.entities;
        spec.media = new TLRPC.TL_messageMediaEmpty();
        spec.outgoing = true;
        spec.replyToMessage = quoted;
        spec.replyQuote = replyQuote;
        appendLocal(account, spec);
        if (!VeloAiConfig.isVeloAiEnabled()) {
            // velo27 master switch: the agent is off; say so locally and
            // do not run anything.
            appendLocalMessage(account,
                    "Velo-AI is off. Turn it on in the web panel: "
                            + VeloWebPanel.panelUrl(), false);
            return;
        }
        String context = replyContextForModel(quoted, replyQuote);
        String modelText = context == null ? trimmed : context + "\n" + trimmed;
        String error = VeloAiController.getInstance().sendUserMessage(modelText);
        if (error != null) {
            AndroidUtilities.runOnUIThread(() -> Toast.makeText(
                    ApplicationLoader.applicationContext, error, Toast.LENGTH_LONG).show());
        }
    }

    // ------------------------------------------------------------------
    // Media the user sends into the Velo-AI chat
    // ------------------------------------------------------------------

    // Media sends / forwards are debounced into one agent turn (albums and
    // multi-forwards arrive as several calls in a row).
    private static final Handler mediaHandler = new Handler(Looper.getMainLooper());
    private static final ArrayList<String> pendingMediaNotes = new ArrayList<>();
    private static final ArrayList<File> pendingMediaImages = new ArrayList<>();
    private static final ArrayList<String> pendingMediaCaptions = new ArrayList<>();
    private static final ArrayList<String> pendingReplyContexts = new ArrayList<>();
    private static Runnable pendingMediaTurn;

    /**
     * Diverts an outgoing send aimed at the Velo-AI dialog (called from the
     * SendMessagesHelper guard, which every media path funnels through):
     * the media is shown in the local chat, registered with a media_id, and
     * handed to the agent (photos as vision input). A reply the user set on
     * the media (params.replyToMsg / params.replyQuote) is preserved on the
     * visible message and described to the model. Nothing reaches the
     * server. Never throws.
     */
    public static void handleOutgoingParams(int account,
                                            SendMessagesHelper.SendMessageParams params) {
        try {
            if (params == null) {
                return;
            }
            String caption = params.caption != null ? params.caption
                    : (params.message == null ? "" : params.message);
            long groupedId = 0;
            if (params.params != null && params.params.containsKey("groupId")) {
                try {
                    groupedId = Long.parseLong(params.params.get("groupId"));
                } catch (Throwable ignored) {
                }
            }
            TLRPC.Message quoted = params.replyToMsg != null
                    ? params.replyToMsg.messageOwner
                    : (params.replyQuote != null && params.replyQuote.message != null
                            ? params.replyQuote.message.messageOwner : null);
            String replyContext = replyContextForModel(quoted, params.replyQuote);
            VeloAiMedia.Item item = null;
            File visionImage = null;
            if (params.photo != null) {
                TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
                media.flags |= 3; // photo present (else dropped on DB reload)
                media.photo = params.photo;
                appendMediaSpec(account, media, caption, params.entities, true,
                        groupedId, params.path, quoted, params.replyQuote);
                item = VeloAiMedia.register("photo", "photo from the user",
                        params.path, null,
                        params.photo.id != 0 ? params.photo : null, caption);
                if (params.path != null) {
                    visionImage = new File(params.path);
                }
            } else if (params.document != null) {
                TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
                media.flags |= 3; // document present
                media.document = params.document;
                appendMediaSpec(account, media, caption, params.entities, true,
                        groupedId, params.path, quoted, params.replyQuote);
                String kind = VeloAiMedia.kindOfDocument(params.document);
                item = VeloAiMedia.register(kind,
                        VeloAiMedia.describeDocument(params.document), params.path,
                        params.document.id != 0 ? params.document : null, null, caption);
                visionImage = previewFile(account, params.document, params.path);
            } else if (params.location != null) {
                appendMediaSpec(account, params.location, caption, params.entities, true,
                        0, null, quoted, params.replyQuote);
                String desc = "location";
                try {
                    if (params.location.geo != null) {
                        desc = "location " + params.location.geo.lat + ","
                                + params.location.geo._long;
                    }
                } catch (Throwable ignored) {
                }
                item = VeloAiMedia.register("file", desc, null, null, null, caption);
            } else if (params.user != null) {
                TLRPC.TL_messageMediaContact media = new TLRPC.TL_messageMediaContact();
                media.phone_number = params.user.phone == null ? "" : params.user.phone;
                media.first_name = params.user.first_name == null ? "" : params.user.first_name;
                media.last_name = params.user.last_name == null ? "" : params.user.last_name;
                media.user_id = params.user.id;
                appendMediaSpec(account, media, caption, params.entities, true,
                        0, null, quoted, params.replyQuote);
                item = VeloAiMedia.register("file",
                        "contact " + media.first_name + " " + media.last_name
                                + " " + media.phone_number, null, null, null, caption);
            } else if (params.poll != null) {
                appendMediaSpec(account, params.poll, caption, params.entities, true,
                        0, null, quoted, params.replyQuote);
                item = VeloAiMedia.register("file", "poll", null, null, null, caption);
            } else if (params.message != null && !params.message.trim().isEmpty()) {
                // Text via an inline-bot result etc.: same as a typed message.
                handleSend(account, params.message.trim(),
                        params.replyToMsg, params.replyQuote);
                return;
            } else {
                AppendSpec spec = new AppendSpec();
                spec.text = caption.isEmpty() ? "[media]" : caption;
                spec.media = new TLRPC.TL_messageMediaEmpty();
                spec.outgoing = true;
                spec.replyToMessage = quoted;
                spec.replyQuote = params.replyQuote;
                appendLocal(account, spec);
                item = VeloAiMedia.register("file", "media", params.path,
                        null, null, caption);
            }
            if (item != null) {
                queueMediaTurn(account, item, caption, visionImage, replyContext);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static int appendMediaSpec(int account, TLRPC.MessageMedia media, String caption,
                                       ArrayList<TLRPC.MessageEntity> entities,
                                       boolean outgoing, long groupedId, String attachPath,
                                       TLRPC.Message quoted,
                                       ChatActivity.ReplyQuote replyQuote) {
        AppendSpec spec = new AppendSpec();
        spec.text = caption == null ? "" : caption;
        spec.entities = entities;
        spec.media = media;
        spec.outgoing = outgoing;
        spec.groupedId = groupedId;
        spec.attachPath = attachPath;
        spec.replyToMessage = quoted;
        spec.replyQuote = replyQuote;
        return appendLocal(account, spec);
    }

    /** Best local preview image for a document (thumb, or the file itself). */
    public static File previewFile(int account, TLRPC.Document document, String path) {
        try {
            if (document != null && document.thumbs != null && !document.thumbs.isEmpty()) {
                TLRPC.PhotoSize thumb = FileLoader.getClosestPhotoSizeWithSize(
                        document.thumbs, 320);
                if (thumb != null) {
                    File file = FileLoader.getInstance(account).getPathToAttach(thumb, true);
                    if (file != null && file.isFile() && file.length() > 0) {
                        return file;
                    }
                }
            }
            if (path != null) {
                File file = new File(path);
                String name = file.getName().toLowerCase(java.util.Locale.US);
                if (file.isFile() && (name.endsWith(".jpg") || name.endsWith(".jpeg")
                        || name.endsWith(".png") || name.endsWith(".webp"))) {
                    return file;
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return null;
    }

    private static void queueMediaTurn(int account, VeloAiMedia.Item item,
                                       String caption, File visionImage,
                                       String replyContext) {
        queueTurnNote(account, item.id + " (" + item.kind
                        + (item.description.isEmpty() ? "" : " " + item.description) + ")",
                caption, visionImage, replyContext);
    }

    /**
     * Debounces media/forward arrivals into one agent turn. The controller
     * queues the turn if the agent is busy, so nothing is lost and no
     * retry loop is needed here anymore (velo24).
     */
    private static void queueTurnNote(int account, String note, String caption,
                                      File visionImage, String replyContext) {
        synchronized (pendingMediaNotes) {
            if (note != null && !note.isEmpty()) {
                pendingMediaNotes.add(note);
            }
            if (caption != null && !caption.trim().isEmpty()) {
                pendingMediaCaptions.add(caption.trim());
            }
            if (replyContext != null && !replyContext.isEmpty()
                    && !pendingReplyContexts.contains(replyContext)) {
                pendingReplyContexts.add(replyContext);
            }
            if (visionImage != null && visionImage.isFile()) {
                pendingMediaImages.add(visionImage);
            }
        }
        if (pendingMediaTurn != null) {
            mediaHandler.removeCallbacks(pendingMediaTurn);
        }
        pendingMediaTurn = VeloAiDialog::fireMediaTurn;
        mediaHandler.postDelayed(pendingMediaTurn, 700);
    }

    private static void fireMediaTurn() {
        final ArrayList<String> notes;
        final ArrayList<File> images;
        final ArrayList<String> captions;
        final ArrayList<String> replyContexts;
        synchronized (pendingMediaNotes) {
            if (pendingMediaNotes.isEmpty() && pendingMediaCaptions.isEmpty()) {
                // Nothing to send: drop any queued images/reply contexts
                // too, or they would leak into the next media turn.
                pendingMediaImages.clear();
                pendingReplyContexts.clear();
                return;
            }
            notes = new ArrayList<>(pendingMediaNotes);
            images = new ArrayList<>(pendingMediaImages);
            captions = new ArrayList<>(pendingMediaCaptions);
            replyContexts = new ArrayList<>(pendingReplyContexts);
            pendingMediaNotes.clear();
            pendingMediaImages.clear();
            pendingMediaCaptions.clear();
            pendingReplyContexts.clear();
        }
        StringBuilder text = new StringBuilder();
        for (String context : replyContexts) {
            text.append(context).append("\n");
        }
        for (String caption : captions) {
            if (text.length() > 0 && text.charAt(text.length() - 1) != '\n') {
                text.append("\n");
            }
            text.append(caption);
        }
        if (captions.isEmpty()) {
            text.append("اینو برات فرستادم، ببینش.");
        }
        StringBuilder joined = new StringBuilder();
        for (String note : notes) {
            if (joined.length() > 0) {
                joined.append(", ");
            }
            joined.append(note);
        }
        text.append("\n[The user sent/forwarded into this chat: ")
                .append(joined)
                .append(". Look at the attached image(s) if any. "
                        + "Forward with forward_media + media_id when asked.]");
        String error = VeloAiController.getInstance().sendUserMessage(text.toString(), images);
        if (error != null) {
            Toast.makeText(ApplicationLoader.applicationContext, error,
                    Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Forwarding real messages INTO the Velo-AI chat: copies their content
     * (text/photo/document/...) into the local dialog and registers the
     * media, instead of a server forward to a peer that does not exist.
     * Returns how many messages were copied. Never throws.
     */
    public static int handleForwardInto(int account, ArrayList<MessageObject> messages) {
        return handleForwardInto(account, messages, true, false, false);
    }

    public static int handleForwardInto(int account, ArrayList<MessageObject> messages,
                                        boolean notifyAgent) {
        return handleForwardInto(account, messages, notifyAgent, false, false);
    }

    /**
     * velo24 real forward: the copy is an INCOMING message in this dialog
     * (from Velo-AI) carrying a real TL_messageFwdHeader, so it renders
     * "Forwarded from X" exactly like a normal forward instead of looking
     * like the user's own message. {@code dropAuthor} (the forward sheet's
     * "hide sender name" / forwardFromMyName) drops the header entirely;
     * {@code hideCaption} drops media captions (text-only messages keep
     * their text, same as SendMessagesHelper). Inline reply markup and
     * via-bot attribution are preserved. When {@code notifyAgent} is set,
     * one debounced agent turn describes everything forwarded (text
     * included) with vision images for photos/previews.
     */
    public static int handleForwardInto(int account, ArrayList<MessageObject> messages,
                                        boolean notifyAgent, boolean dropAuthor,
                                        boolean hideCaption) {
        int copied = 0;
        try {
            if (messages == null) {
                return 0;
            }
            for (MessageObject object : messages) {
                if (object == null || object.messageOwner == null) {
                    continue;
                }
                TLRPC.Message msg = object.messageOwner;
                String caption = msg.message == null ? "" : msg.message;
                TLRPC.MessageMedia media = msg.media;
                boolean textOnly = media == null
                        || media instanceof TLRPC.TL_messageMediaEmpty
                        || media instanceof TLRPC.TL_messageMediaWebPage;
                if (textOnly && caption.isEmpty()) {
                    continue;
                }
                TLRPC.TL_messageFwdHeader fwdFrom = dropAuthor
                        ? null : buildForwardHeader(account, object);
                if (fwdFrom != null) {
                    persistForwardSources(account, object, fwdFrom);
                }
                AppendSpec spec = new AppendSpec();
                spec.outgoing = false;
                spec.fwdFrom = fwdFrom;
                spec.replyMarkup = msg.reply_markup;
                spec.viaBotId = msg.via_bot_id;
                spec.invertMedia = msg.invert_media;
                if (textOnly) {
                    spec.media = new TLRPC.TL_messageMediaEmpty();
                    spec.text = caption;
                    spec.entities = msg.entities;
                } else {
                    spec.media = media;
                    spec.text = hideCaption ? "" : caption;
                    spec.entities = hideCaption ? null : msg.entities;
                    spec.groupedId = msg.grouped_id;
                    spec.attachPath = msg.attachPath;
                }
                if (appendLocal(account, spec) == 0) {
                    continue;
                }
                copied++;

                if (!notifyAgent) {
                    continue;
                }
                String fromName = fwdFrom != null && fwdFrom.from_name != null
                        ? fwdFrom.from_name : "someone";
                VeloAiMedia.Item item = null;
                File vision = null;
                String attachPath = msg.attachPath;
                boolean attachExists = attachPath != null && new File(attachPath).isFile();
                if (!textOnly && media.photo != null) {
                    item = VeloAiMedia.register("photo", "forwarded photo",
                            attachExists ? attachPath : null,
                            null, media.photo.id != 0 ? media.photo : null, caption);
                    if (attachExists) {
                        vision = new File(attachPath);
                    }
                } else if (!textOnly && media.document != null) {
                    item = VeloAiMedia.register(VeloAiMedia.kindOfDocument(media.document),
                            VeloAiMedia.describeDocument(media.document),
                            attachExists ? attachPath : null,
                            media.document.id != 0 ? media.document : null,
                            null, caption);
                    vision = previewFile(account, media.document, attachPath);
                }
                if (item != null) {
                    queueMediaTurn(account, item, hideCaption ? "" : caption, vision,
                            "[Forwarded from " + fromName + "]");
                } else {
                    // Text (or unregistered media): describe it in the turn
                    // so the agent actually sees forwarded text.
                    String snippet = caption.length() > 500
                            ? caption.substring(0, 500) + "…" : caption;
                    queueTurnNote(account,
                            "forwarded " + describeMedia(media) + " from " + fromName
                                    + (snippet.isEmpty() ? "" : ": \"" + snippet + "\""),
                            "", vision, null);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return copied;
    }

    /**
     * Builds the forward header the way SendMessagesHelper does for a real
     * forward (without saved_from_peer/imported, which only apply to Saved
     * Messages / imports): an already-forwarded source keeps its original
     * header; otherwise the author is the source sender (user) or the
     * channel itself, with channel_post for channel posts. from_name is
     * always filled as a fallback so the name renders even in an account
     * whose DB does not know the source user/chat yet (shared history).
     */
    private static TLRPC.TL_messageFwdHeader buildForwardHeader(int account,
                                                                MessageObject object) {
        TLRPC.Message msg = object.messageOwner;
        TLRPC.TL_messageFwdHeader header = new TLRPC.TL_messageFwdHeader();
        if (object.isForwarded() && msg.fwd_from != null) {
            TLRPC.MessageFwdHeader src = msg.fwd_from;
            if ((src.flags & 1) != 0 && src.from_id != null) {
                header.flags |= 1;
                header.from_id = clonePeer(src.from_id);
            }
            if ((src.flags & 32) != 0 && src.from_name != null) {
                header.flags |= 32;
                header.from_name = src.from_name;
            }
            if ((src.flags & 4) != 0) {
                header.flags |= 4;
                header.channel_post = src.channel_post;
            }
            if ((src.flags & 8) != 0 && src.post_author != null) {
                header.flags |= 8;
                header.post_author = src.post_author;
            }
            header.date = src.date;
        } else {
            header.date = msg.date;
            if (object.isFromUser() && msg.from_id != null) {
                header.from_id = clonePeer(msg.from_id);
                header.flags |= 1;
            } else if (msg.peer_id != null && msg.peer_id.channel_id != 0) {
                TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
                peer.channel_id = msg.peer_id.channel_id;
                header.from_id = peer;
                header.flags |= 1;
                header.channel_post = msg.id;
                header.flags |= 4;
                if (msg.post_author != null && !msg.post_author.isEmpty()) {
                    header.post_author = msg.post_author;
                    header.flags |= 8;
                }
            } else if (msg.from_id != null) {
                header.from_id = clonePeer(msg.from_id);
                header.flags |= 1;
            } else if (msg.peer_id != null) {
                header.from_id = clonePeer(msg.peer_id);
                header.flags |= 1;
            }
        }
        if (header.from_name == null || header.from_name.isEmpty()) {
            String name = forwardSourceName(account, header.from_id, object);
            if (name != null && !name.isEmpty()) {
                header.from_name = name;
                header.flags |= 32;
            }
        }
        return header;
    }

    private static TLRPC.Peer clonePeer(TLRPC.Peer peer) {
        if (peer == null) {
            return null;
        }
        try {
            TLRPC.Peer copy = TLObject.deepCopy(peer, TLRPC.Peer::TLdeserialize);
            return copy != null ? copy : peer;
        } catch (Throwable e) {
            return peer;
        }
    }

    /** Display name for a forward source peer, or null when unknown. */
    private static String forwardSourceName(int account, TLRPC.Peer fromId,
                                            MessageObject object) {
        try {
            MessagesController mc = MessagesController.getInstance(account);
            if (fromId instanceof TLRPC.TL_peerUser) {
                TLRPC.User user = mc.getUser(fromId.user_id);
                if (user != null) {
                    return UserObject.getUserName(user);
                }
            } else if (fromId != null && (fromId.channel_id != 0 || fromId.chat_id != 0)) {
                long chatId = fromId.channel_id != 0 ? fromId.channel_id : fromId.chat_id;
                TLRPC.Chat chat = mc.getChat(chatId);
                if (chat != null && chat.title != null) {
                    return chat.title;
                }
            }
            // Fall back to the source dialog's own title.
            long dialogId = object.getDialogId();
            if (dialogId > 0) {
                TLRPC.User user = mc.getUser(dialogId);
                return user == null ? null : UserObject.getUserName(user);
            } else if (dialogId < 0) {
                TLRPC.Chat chat = mc.getChat(-dialogId);
                return chat == null ? null : chat.title;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return null;
    }

    /**
     * Persists the forward source user/chat into every account's DB so the
     * "Forwarded from" name/avatar resolves after restart and in the other
     * accounts sharing this history. Best-effort.
     */
    private static void persistForwardSources(int account, MessageObject object,
                                              TLRPC.TL_messageFwdHeader header) {
        try {
            MessagesController mc = MessagesController.getInstance(account);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            collectPeer(mc, header.from_id, users, chats);
            collectPeer(mc, object.messageOwner.from_id, users, chats);
            collectPeer(mc, object.messageOwner.peer_id, users, chats);
            if (users.isEmpty() && chats.isEmpty()) {
                return;
            }
            for (int targetAccount : activatedAccounts(account)) {
                MessagesStorage.getInstance(targetAccount).putUsersAndChats(
                        users.isEmpty() ? null : users,
                        chats.isEmpty() ? null : chats, false, true);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void collectPeer(MessagesController mc, TLRPC.Peer peer,
                                    ArrayList<TLRPC.User> users,
                                    ArrayList<TLRPC.Chat> chats) {
        if (peer == null) {
            return;
        }
        if (peer instanceof TLRPC.TL_peerUser && peer.user_id != 0
                && peer.user_id != VELO_AI_USER_ID) {
            TLRPC.User user = mc.getUser(peer.user_id);
            if (user != null && !users.contains(user)) {
                users.add(user);
            }
        } else if (peer.channel_id != 0 || peer.chat_id != 0) {
            long chatId = peer.channel_id != 0 ? peer.channel_id : peer.chat_id;
            TLRPC.Chat chat = mc.getChat(chatId);
            if (chat != null && !chats.contains(chat)) {
                chats.add(chat);
            }
        }
    }

    /**
     * Appends a photo from a local file into the Velo-AI chat (agent-sent
     * screenshot/photo). Returns false when the image cannot be read.
     */
    public static boolean appendLocalPhotoFile(int account, File file, String caption,
                                               boolean outgoing) {
        return appendLocalPhotoFile(account, file, caption, outgoing, 0);
    }

    /** Photo append quoting local message {@code replyToLocalId} (0 = none). */
    public static boolean appendLocalPhotoFile(int account, File file, String caption,
                                               boolean outgoing, int replyToLocalId) {
        try {
            if (file == null || !file.isFile()) {
                return false;
            }
            TLRPC.TL_photo photo = SendMessagesHelper.getInstance(account)
                    .generatePhotoSizes(file.getAbsolutePath(), null);
            if (photo == null) {
                return false;
            }
            TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
            media.flags |= 3;
            media.photo = photo;
            return appendLocalMediaMessage(account, media, caption, null, outgoing, 0,
                    file.getAbsolutePath(), replyToLocalId) != 0;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /** Appends an existing server document (sticker/GIF/file) into the chat. */
    public static int appendLocalDocument(int account, TLRPC.Document document,
                                          String caption, boolean outgoing) {
        return appendLocalDocument(account, document, caption, outgoing, 0);
    }

    /** Document append quoting local message {@code replyToLocalId} (0 = none). */
    public static int appendLocalDocument(int account, TLRPC.Document document,
                                          String caption, boolean outgoing,
                                          int replyToLocalId) {
        if (document == null) {
            return 0;
        }
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.flags |= 3;
        media.document = document;
        return appendLocalMediaMessage(account, media, caption, null, outgoing, 0, null,
                replyToLocalId);
    }

    /**
     * Deletes this dialog's messages from the on-device DB only
     * (MessagesStorage.deleteDialog with messagesOnly=1 keeps the dialog row
     * and makes no server request). velo24: clears EVERY activated account,
     * since the history is shared. The open chat list and the JSON agent
     * history are cleared separately by the caller.
     */
    public static void clearHistory(int account) {
        // Drop debounced media/forward state so stale images, captions or
        // reply contexts cannot fire a turn (or resurrect content) after
        // the clear.
        Runnable pendingTurn;
        synchronized (pendingMediaNotes) {
            pendingMediaNotes.clear();
            pendingMediaImages.clear();
            pendingMediaCaptions.clear();
            pendingReplyContexts.clear();
            pendingTurn = pendingMediaTurn;
            pendingMediaTurn = null;
        }
        if (pendingTurn != null) {
            mediaHandler.removeCallbacks(pendingTurn);
        }
        ArrayList<Integer> accounts = activatedAccounts(account);
        // Bump the clear generation and queue the deletes under the
        // migration lock: a migration either queued its writes before
        // this (the deletes land after them in each storage queue) or
        // sees the generation change and aborts before writing.
        synchronized (sharedHistoryMigrationLock) {
            sharedHistoryClearGeneration++;
            synchronized (recentLocalMessages) {
                recentLocalMessages.clear();
            }
            for (int targetAccount : accounts) {
                try {
                    MessagesStorage.getInstance(targetAccount)
                            .deleteDialog(VELO_AI_USER_ID, 1);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        }
        for (int targetAccount : accounts) {
            try {
                NotificationCenter.getInstance(targetAccount)
                        .postNotificationName(NotificationCenter.dialogsNeedReload);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    // ------------------------------------------------------------------
    // Visible work navigation (velo24, for agent tools)
    // ------------------------------------------------------------------

    /**
     * Opens a chat visibly on screen so the user sees the agent's work and
     * screenshots show the right chat. Blocking; call from the agent thread
     * (safe, but pointless, on the UI thread).
     *
     * Behaviour: when the "show agent work" setting is OFF this is a no-op
     * and returns null (success) without navigating or touching tracking.
     * When ON it dismisses the Velo-AI popup, presents the chat with no
     * animation, and updates the "this chat" tracking to the opened
     * dialog. The chat must belong to the currently selected account —
     * switch accounts first when needed.
     *
     * @return null on success (or toggle-off no-op), else an error string
     *         suitable for returning to the model as a tool error.
     */
    public static String openChatVisibly(int account, long dialogId) {
        if (dialogId == 0) {
            return "dialog id is 0";
        }
        if (!VeloAiConfig.isShowAgentWork()) {
            return null;
        }
        if (account != UserConfig.selectedAccount) {
            return "chat is on account " + account + " but account "
                    + UserConfig.selectedAccount + " is selected; switch_account first";
        }
        final AtomicReference<String> error = new AtomicReference<>(null);
        Runnable open = () -> {
            try {
                LaunchActivity activity = LaunchActivity.instance;
                if (activity == null || activity.isFinishing()) {
                    error.set("app window is not open");
                    return;
                }
                // Navigation behind the popup would be invisible.
                VeloAiBubble.dismissPopup();
                if (isVeloAiDialog(dialogId)) {
                    ensureVeloAiUser(account);
                }
                Bundle args = new Bundle();
                if (dialogId >= 0) {
                    args.putLong("user_id", dialogId);
                } else {
                    args.putLong("chat_id", -dialogId);
                }
                ChatActivity fragment = ChatActivity.of(dialogId);
                fragment.setCurrentAccount(account);
                if (!MessagesController.getInstance(account)
                        .checkCanOpenChat(args, fragment)) {
                    error.set("this chat cannot be opened (restricted)");
                    return;
                }
                boolean presented = activity.getActionBarLayout().presentFragment(
                        new INavigationLayout.NavigationParams(fragment)
                                .setNoAnimation(true));
                if (!presented) {
                    error.set("could not open the chat on screen");
                    return;
                }
                if (!isVeloAiDialog(dialogId)) {
                    VeloAiController.getInstance().setCurrentChat(account, dialogId);
                }
            } catch (Throwable e) {
                FileLog.e(e);
                error.set("could not open the chat: " + e.getMessage());
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            open.run();
        } else {
            CountDownLatch latch = new CountDownLatch(1);
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    open.run();
                } finally {
                    latch.countDown();
                }
            });
            try {
                if (!latch.await(10, TimeUnit.SECONDS)) {
                    return "opening the chat timed out";
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted while opening the chat";
            }
        }
        return error.get();
    }

    /** True when the top fragment is the ChatActivity for {@code dialogId}. */
    public static boolean isChatVisiblyOpen(long dialogId) {
        try {
            BaseFragment top = LaunchActivity.getLastFragmentIncludeMainTabs();
            return top instanceof ChatActivity
                    && ((ChatActivity) top).getDialogId() == dialogId;
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * Opens {@code dialogId} visibly (see {@link #openChatVisibly}), waits
     * for the screen to settle, verifies the chat is on top, then captures
     * a FRESH screenshot of it. Blocking; agent thread only.
     * When the show-agent-work toggle is OFF, no navigation happens and the
     * current screen is captured as-is. Returns null when the screen cannot
     * be captured (protected FLAG_SECURE window, no window) or navigation
     * failed; use {@link #openChatVisibly} first if the error matters.
     * FLAG_SECURE behaviour is unchanged (captureCurrentScreen enforces it).
     */
    public static File captureAfterNavigation(int account, long dialogId) {
        String error = openChatVisibly(account, dialogId);
        if (error != null) {
            FileLog.e(new Exception("captureAfterNavigation: " + error));
            return null;
        }
        if (VeloAiConfig.isShowAgentWork()) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                // Cannot sleep/poll here; capture only if the target chat
                // is already confirmed on top.
                if (!isChatVisiblyOpen(dialogId)) {
                    return null;
                }
            } else {
                // Let the chat lay out / load its first messages, and
                // confirm it really reached the top before capturing.
                long deadline = System.currentTimeMillis() + 2500;
                try {
                    Thread.sleep(800);
                    while (!isChatVisiblyOpen(dialogId)
                            && System.currentTimeMillis() < deadline) {
                        Thread.sleep(100);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                if (!isChatVisiblyOpen(dialogId)) {
                    // Navigation never landed: capturing whatever is on
                    // screen would mislabel it as this chat.
                    return null;
                }
            }
        }
        return VeloAiController.getInstance().captureFreshScreenshot();
    }

    // ------------------------------------------------------------------
    // Shared history across accounts: one-time merge (velo24)
    // ------------------------------------------------------------------

    private static String sharedHistoryMigratedKey(int account) {
        return KEY_SHARED_HISTORY_MIGRATED + "_" + account;
    }

    private static SharedPreferences veloPrefs() {
        return ApplicationLoader.applicationContext
                .getSharedPreferences(VeloAiConfig.PREFS_NAME, Context.MODE_PRIVATE);
    }

    /**
     * Lazily merges the pre-velo24 per-account Velo-AI histories into one
     * shared history. Called on Velo-AI open/append for that account (never
     * at app start), runs on a background thread, best-effort and
     * idempotent. The migrated flag is per account: an account that was
     * inactive during an earlier merge still merges on its first open or
     * append, and a read failure/timeout leaves every flag unset so a
     * later open retries. Messages are deduped by local id (ids come from
     * one global counter; a same-id/different-content collision keeps both,
     * the later copy under a fresh id above the global max id), the merged
     * set is written to every activated account, and each account's flag is
     * set only after its writes are queued. A crash before the flags simply
     * re-runs the merge next time.
     */
    public static void maybeMigrateSharedHistory(int account) {
        try {
            if (veloPrefs().getBoolean(sharedHistoryMigratedKey(account), false)) {
                return;
            }
            synchronized (sharedHistoryMigrationQueued) {
                if (!sharedHistoryMigrationQueued.add(account)) {
                    return;
                }
            }
            new Thread(() -> migrateSharedHistory(account),
                    "velo-ai-history-merge").start();
        } catch (Throwable e) {
            synchronized (sharedHistoryMigrationQueued) {
                sharedHistoryMigrationQueued.remove(account);
            }
            FileLog.e(e);
        }
    }

    private static void migrateSharedHistory(int originAccount) {
        try {
            // Serialise migrations: a second account opening mid-merge
            // queues here, then re-checks its flag and usually exits.
            synchronized (sharedHistoryMigrationRunLock) {
                migrateSharedHistoryLocked(originAccount);
            }
        } catch (Throwable e) {
            // Best-effort: flags stay unset, a later open retries.
            FileLog.e(e);
        } finally {
            synchronized (sharedHistoryMigrationQueued) {
                sharedHistoryMigrationQueued.remove(originAccount);
            }
        }
    }

    /** Caller holds sharedHistoryMigrationRunLock for the whole merge. */
    private static void migrateSharedHistoryLocked(int originAccount) {
        SharedPreferences prefs = veloPrefs();
        if (prefs.getBoolean(sharedHistoryMigratedKey(originAccount), false)) {
            return;
        }
        final int clearGeneration;
        synchronized (sharedHistoryMigrationLock) {
            clearGeneration = sharedHistoryClearGeneration;
        }
        ArrayList<Integer> accounts = activatedAccounts(originAccount);
        // Read every account first and collect the global max id BEFORE
        // assigning any fresh id: allocating from the persisted counter
        // before bumping it past the merged ids could hand out an id that
        // a not-yet-seen merged message already owns, and the later write
        // would overwrite it.
        LinkedHashMap<Integer, ArrayList<TLRPC.Message>> perAccount =
                new LinkedHashMap<>();
        int maxId = 0;
        for (int account : accounts) {
            ArrayList<TLRPC.Message> messages = readLocalDialogMessages(account);
            if (messages == null) {
                // Read timed out / failed: abort the whole merge and leave
                // every migrated flag unset so a later open retries.
                return;
            }
            perAccount.put(account, messages);
            for (TLRPC.Message msg : messages) {
                if (msg != null) {
                    maxId = Math.max(maxId, msg.id);
                }
            }
        }
        // Keep the global counter ahead of every merged id first; fresh
        // collision ids then come from nextLocalMessageId(), which is
        // therefore above the global max and cannot collide with a
        // concurrent append either. The counter stays bumped past every
        // fresh id because each allocation persists the next value.
        synchronized (VeloAiDialog.class) {
            int next = prefs.getInt(KEY_NEXT_MESSAGE_ID, 1);
            if (next <= maxId) {
                prefs.edit().putInt(KEY_NEXT_MESSAGE_ID, maxId + 1).commit();
            }
        }
        LinkedHashMap<Integer, TLRPC.Message> merged = new LinkedHashMap<>();
        for (ArrayList<TLRPC.Message> messages : perAccount.values()) {
            for (TLRPC.Message msg : messages) {
                if (msg == null || msg.id <= 0) {
                    continue;
                }
                TLRPC.Message existing = merged.get(msg.id);
                if (existing == null) {
                    merged.put(msg.id, msg);
                } else if (!sameLocalMessage(existing, msg)) {
                    // Id collision with different content (counter reset
                    // in some old version): keep both under a fresh id
                    // above the global max (see counter bump above).
                    TLRPC.Message copy = cloneMessage(msg);
                    if (copy != null) {
                        copy.id = nextLocalMessageId();
                        merged.put(copy.id, copy);
                    }
                }
            }
        }
        ArrayList<TLRPC.Message> all = new ArrayList<>(merged.values());
        all.sort((a, b) -> Integer.compare(a.id, b.id));
        // Prebuild each account's write batches before taking the lock, so
        // the lock is held only while queueing writes (clearHistory queues
        // its deletes under the same lock and must not wait on cloning).
        LinkedHashMap<Integer, ArrayList<ArrayList<TLRPC.Message>>> writes =
                new LinkedHashMap<>();
        for (int account : accounts) {
            try {
                TLRPC.User veloUser = ensureVeloAiUser(account);
                ensureDialogRow(account, veloUser);
                ArrayList<ArrayList<TLRPC.Message>> batches = new ArrayList<>();
                ArrayList<TLRPC.Message> batch = new ArrayList<>();
                for (TLRPC.Message msg : all) {
                    TLRPC.Message copy = cloneMessage(msg);
                    if (copy == null) {
                        continue;
                    }
                    copy.dialog_id = VELO_AI_USER_ID;
                    if (copy.out) {
                        copy.from_id = new TLRPC.TL_peerUser();
                        copy.from_id.user_id =
                                UserConfig.getInstance(account).getClientUserId();
                        copy.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
                    }
                    copy.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
                    // Historical merge: never resurrect unread badges.
                    copy.unread = false;
                    batch.add(copy);
                    if (batch.size() >= 200) {
                        batches.add(batch);
                        batch = new ArrayList<>();
                    }
                }
                if (!batch.isEmpty()) {
                    batches.add(batch);
                }
                writes.put(account, batches);
            } catch (Throwable e) {
                // This account's flag stays unset; it retries on its next
                // open/append. Other accounts keep their flags.
                FileLog.e(e);
            }
        }
        synchronized (sharedHistoryMigrationLock) {
            if (clearGeneration != sharedHistoryClearGeneration) {
                // clearHistory ran while we read/merged: writing now would
                // resurrect the cleared history. Abort and leave the flags
                // unset; the next open re-merges whatever survived.
                return;
            }
            // Writes are queued under the same lock clearHistory queues
            // its deletes under, so the two can never interleave into a
            // resurrection: either the writes land first and the deletes
            // follow them in each storage queue, or the generation check
            // above already aborted us.
            SharedPreferences.Editor flagEditor = prefs.edit();
            boolean anyFlag = false;
            for (Map.Entry<Integer, ArrayList<ArrayList<TLRPC.Message>>> entry
                    : writes.entrySet()) {
                int account = entry.getKey();
                try {
                    for (ArrayList<TLRPC.Message> batch : entry.getValue()) {
                        MessagesStorage.getInstance(account)
                                .putMessages(batch, false, true, false, 0, 0, 0);
                    }
                    flagEditor.putBoolean(sharedHistoryMigratedKey(account), true);
                    anyFlag = true;
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
            for (TLRPC.Message msg : all) {
                rememberLocalMessage(msg);
            }
            if (anyFlag) {
                // Legacy global marker, kept for downgrade compatibility;
                // the per-account flags above gate future merges.
                flagEditor.putBoolean(KEY_SHARED_HISTORY_MIGRATED, true);
                flagEditor.apply();
            }
        }
        for (int account : writes.keySet()) {
            try {
                NotificationCenter.getInstance(account)
                        .postNotificationName(NotificationCenter.dialogsNeedReload);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    private static boolean sameLocalMessage(TLRPC.Message a, TLRPC.Message b) {
        return a.date == b.date && a.out == b.out
                && java.util.Objects.equals(a.message, b.message)
                && mediaKindKey(a.media).equals(mediaKindKey(b.media))
                && documentIdOf(a.media) == documentIdOf(b.media)
                && photoIdOf(a.media) == photoIdOf(b.media)
                && java.util.Objects.equals(a.attachPath, b.attachPath);
    }

    /** Media kind for sameLocalMessage: null and empty media are one kind. */
    private static String mediaKindKey(TLRPC.MessageMedia media) {
        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty) {
            return "";
        }
        return describeMedia(media) + ":" + media.getClass().getSimpleName();
    }

    private static long documentIdOf(TLRPC.MessageMedia media) {
        return media != null && media.document != null ? media.document.id : 0;
    }

    private static long photoIdOf(TLRPC.MessageMedia media) {
        return media != null && media.photo != null ? media.photo.id : 0;
    }

    /**
     * Reads every message of this dialog from one account's DB (data +
     * replydata), on that account's storage queue. Blocking; background
     * thread only. Returns null on timeout/interrupt/failure (the caller
     * aborts the merge and leaves the migrated flags unset); an empty list
     * means the dialog really is empty.
     */
    private static ArrayList<TLRPC.Message> readLocalDialogMessages(int account) {
        ArrayList<TLRPC.Message> result = new ArrayList<>();
        AtomicBoolean failed = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);
        try {
            MessagesStorage storage = MessagesStorage.getInstance(account);
            storage.getStorageQueue().postRunnable(() -> {
                org.telegram.SQLite.SQLiteCursor cursor = null;
                try {
                    cursor = storage.getDatabase().queryFinalized(
                            "SELECT data, replydata FROM messages_v2 WHERE uid = "
                                    + VELO_AI_USER_ID + " ORDER BY mid ASC");
                    while (cursor.next()) {
                        org.telegram.tgnet.NativeByteBuffer data = cursor.byteBufferValue(0);
                        if (data == null) {
                            continue;
                        }
                        TLRPC.Message msg = TLRPC.Message.TLdeserialize(
                                data, data.readInt32(false), false);
                        if (msg != null) {
                            msg.readAttachPath(data,
                                    UserConfig.getInstance(account).getClientUserId());
                        }
                        data.reuse();
                        if (msg == null) {
                            continue;
                        }
                        msg.dialog_id = VELO_AI_USER_ID;
                        org.telegram.tgnet.NativeByteBuffer replyData =
                                cursor.byteBufferValue(1);
                        if (replyData != null) {
                            try {
                                TLRPC.Message reply = TLRPC.Message.TLdeserialize(
                                        replyData, replyData.readInt32(false), false);
                                if (reply != null) {
                                    reply.readAttachPath(replyData,
                                            UserConfig.getInstance(account)
                                                    .getClientUserId());
                                    reply.dialog_id = VELO_AI_USER_ID;
                                    msg.replyMessage = reply;
                                }
                            } catch (Throwable ignored) {
                            }
                            replyData.reuse();
                        }
                        synchronized (result) {
                            result.add(msg);
                        }
                    }
                } catch (Throwable e) {
                    failed.set(true);
                    FileLog.e(e);
                } finally {
                    if (cursor != null) {
                        cursor.dispose();
                    }
                    latch.countDown();
                }
            });
            if (!latch.await(30, TimeUnit.SECONDS)) {
                // Timed out: the storage thread may still be mutating
                // result. Never iterate it; abort the merge (flags stay
                // unset) and abandon the list to the storage thread.
                FileLog.e(new Exception(
                        "readLocalDialogMessages timed out, account " + account));
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
        if (failed.get()) {
            return null;
        }
        synchronized (result) {
            return new ArrayList<>(result);
        }
    }
}
