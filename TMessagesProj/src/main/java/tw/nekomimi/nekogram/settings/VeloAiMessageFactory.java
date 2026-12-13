package tw.nekomimi.nekogram.settings;

import org.telegram.messenger.MessageObject;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

import java.util.HashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Turns a stored {@link VeloAiController.Msg} into a real
 * {@link MessageObject} so it can be rendered by Telegram's own
 * ChatMessageCell, exactly like a message in a bot chat: user messages on
 * the right, assistant messages on the left.
 */
public class VeloAiMessageFactory {

    private static final AtomicInteger LOCAL_ID = new AtomicInteger(1000000);

    public static MessageObject build(int account, VeloAiController.Msg msg) {
        TLRPC.User self = UserConfig.getInstance(account).getCurrentUser();
        long selfId = self != null ? self.id : UserConfig.getInstance(account).clientUserId;

        String text = msg.text;
        boolean out = "user".equals(msg.role);
        if ("memory".equals(msg.role)) {
            text = "Memory saved:\n" + text;
        }

        TLRPC.TL_message message = new TLRPC.TL_message();
        message.id = LOCAL_ID.incrementAndGet();
        message.date = (int) (msg.time / 1000);
        message.message = text;
        message.out = out;
        message.flags = 256; // has from_id
        if (out) {
            message.flags |= 2; // out
        }
        TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
        from.user_id = selfId;
        message.from_id = from;
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = selfId;
        message.peer_id = peer;
        message.dialog_id = selfId;

        HashMap<Long, TLRPC.User> users = new HashMap<>();
        if (self != null) {
            users.put(self.id, self);
        }
        return new MessageObject(account, message, users, true, false);
    }
}
