package tw.nekomimi.nekogram.settings;

import android.os.Bundle;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;

import java.util.ArrayList;

/**
 * The Velo-AI conversation lives in a REAL Telegram chat (ChatActivity)
 * against a fake local-only bot user. Nothing about this dialog ever
 * touches the server: the user is injected into MessagesController only,
 * messages are written to the on-device DB with negative local ids, and
 * sends are intercepted in ChatActivityEnterView before any network code.
 */
public class VeloAiDialog {

    /** Fake user id. Positive, and far from every real/service id in use. */
    public static final long VELO_AI_USER_ID = 4242424242L;

    /** Returns the fake Velo-AI user, injecting it into MessagesController first if needed. Idempotent. */
    public static TLRPC.User ensureVeloAiUser(int account) {
        MessagesController messagesController = MessagesController.getInstance(account);
        TLRPC.User user = messagesController.getUser(VELO_AI_USER_ID);
        if (user != null) {
            return user;
        }
        // Same precedent as MessagesController.addSupportUser(): a
        // TL_userForeign_old2 injected with putUser(). The "ai" username
        // suffix makes the chat subtitle read "AI" (UserObject.getBotStatus).
        TLRPC.TL_userForeign_old2 fake = new TLRPC.TL_userForeign_old2();
        fake.id = VELO_AI_USER_ID;
        fake.first_name = "Velo-AI";
        fake.username = "velo_ai";
        fake.bot = true;
        fake.photo = new TLRPC.TL_userProfilePhotoEmpty();
        messagesController.putUser(fake, false);
        return fake;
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
     * (negative local id, so no loadUnknownDialog server request is made)
     * and shown in the open chat via updateInterfaceWithMessages.
     * Never throws.
     */
    public static void appendLocalMessage(int account, String text, boolean outgoing) {
        if (text == null || text.isEmpty()) {
            return;
        }
        try {
            MessagesController messagesController = MessagesController.getInstance(account);
            UserConfig userConfig = UserConfig.getInstance(account);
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
            // Mirrors the local echo in SendMessagesHelper (TL_message with a
            // negative local id, empty media, HAS_FROM_ID flag).
            TLRPC.TL_message msg = new TLRPC.TL_message();
            msg.local_id = msg.id = userConfig.getNewMessageId();
            userConfig.saveConfig(false);
            msg.date = ConnectionsManager.getInstance(account).getCurrentTime();
            msg.dialog_id = VELO_AI_USER_ID;
            msg.peer_id = messagesController.getPeer(VELO_AI_USER_ID);
            msg.from_id = new TLRPC.TL_peerUser();
            msg.from_id.user_id = outgoing ? userConfig.getClientUserId() : VELO_AI_USER_ID;
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
            msg.message = displayText;
            if (entities != null && !entities.isEmpty()) {
                msg.entities = entities;
            }
            msg.media = new TLRPC.TL_messageMediaEmpty();
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            msg.out = outgoing;
            msg.unread = !outgoing;
            msg.send_state = outgoing ? MessageObject.MESSAGE_SEND_STATE_SENT : 0;
            final ArrayList<TLRPC.Message> arr = new ArrayList<>();
            arr.add(msg);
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
