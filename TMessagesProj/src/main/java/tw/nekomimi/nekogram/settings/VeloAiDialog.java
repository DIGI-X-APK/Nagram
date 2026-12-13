package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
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
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashSet;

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
        prefs.edit().putInt(KEY_NEXT_MESSAGE_ID, id + 1).apply();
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
        ensureVeloAiUser(account);
        Bundle args = new Bundle();
        args.putLong("user_id", VELO_AI_USER_ID);
        fragment.presentFragment(new ChatActivity(args));
    }

    /**
     * Appends a message to the local-only dialog: stored in the on-device DB
     * with a positive increasing local id (see class doc) and shown in the
     * open chat via updateInterfaceWithMessages. Never throws.
     */
    public static void appendLocalMessage(int account, String text, boolean outgoing) {
        if (text == null || text.isEmpty()) {
            return;
        }
        try {
            MessagesController messagesController = MessagesController.getInstance(account);
            UserConfig userConfig = UserConfig.getInstance(account);
            TLRPC.User veloUser = ensureVeloAiUser(account);
            // [VELO-AI] Parse markdown into Telegram entities with the same
            // helper the app uses for sending (MediaDataController.getEntities):
            // it strips the ** / * / ` markers from the text and returns the
            // entity list, so the reply renders bold/italic/code/links exactly
            // like a real message instead of showing raw markdown.
            String displayText = text;
            ArrayList<TLRPC.MessageEntity> entities = null;
            try {
                CharSequence[] holder = new CharSequence[]{text};
                entities = MediaDataController.getInstance(account).getEntities(holder, true);
                if (holder[0] != null) {
                    displayText = holder[0].toString();
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            TLRPC.TL_message msg = new TLRPC.TL_message();
            msg.id = nextLocalMessageId();
            msg.local_id = 0;
            msg.random_id = Utilities.random.nextLong();
            msg.date = ConnectionsManager.getInstance(account).getCurrentTime();
            msg.dialog_id = VELO_AI_USER_ID;
            msg.peer_id = messagesController.getPeer(VELO_AI_USER_ID);
            msg.from_id = new TLRPC.TL_peerUser();
            msg.from_id.user_id = outgoing ? userConfig.getClientUserId() : VELO_AI_USER_ID;
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
            msg.message = displayText;
            if (entities != null && !entities.isEmpty()) {
                msg.entities = entities;
                // Without this flag the entities are dropped when the
                // message is serialized to / reloaded from the DB.
                msg.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            }
            msg.media = new TLRPC.TL_messageMediaEmpty();
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            msg.out = outgoing;
            msg.unread = !outgoing;
            msg.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
            final ArrayList<TLRPC.Message> arr = new ArrayList<>();
            arr.add(msg);
            ensureDialogRow(account, veloUser);
            MessagesStorage.getInstance(account).putMessages(arr, false, true, false, 0, 0, 0);
            final MessageObject obj = new MessageObject(account, msg, false, false);
            final ArrayList<MessageObject> objArr = new ArrayList<>();
            objArr.add(obj);
            // updateInterfaceWithMessages touches the UI; run it there.
            AndroidUtilities.runOnUIThread(() -> {
                messagesController.updateInterfaceWithMessages(VELO_AI_USER_ID, objArr, 0);
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
            });
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Called on the UI thread from the ChatActivityEnterView intercept. */
    public static void handleSend(int account, String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        String trimmed = text.trim();
        appendLocalMessage(account, trimmed, true);
        String error = VeloAiController.getInstance().sendUserMessage(trimmed);
        if (error != null) {
            AndroidUtilities.runOnUIThread(() -> Toast.makeText(
                    ApplicationLoader.applicationContext, error, Toast.LENGTH_LONG).show());
        }
    }

    /**
     * Deletes this dialog's messages from the on-device DB only
     * (MessagesStorage.deleteDialog with messagesOnly=1 keeps the dialog row
     * and makes no server request). The open chat list and the JSON agent
     * history are cleared separately by the caller.
     */
    public static void clearHistory(int account) {
        try {
            MessagesStorage.getInstance(account).deleteDialog(VELO_AI_USER_ID, 1);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        try {
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }
}
