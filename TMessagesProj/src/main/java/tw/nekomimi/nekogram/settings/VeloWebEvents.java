package tw.nekomimi.nekogram.settings;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Live-change feed for the web Telegram UI (velo28): one
 * NotificationCenter observer per account (registered lazily on first
 * use) bumps a per-account version counter on message/dialog events.
 * The web endpoint long-polls {@link #awaitChange} and wakes up as soon
 * as something changed; the browser then re-reads only what it shows.
 * Everything is data-level: no phone UI is touched.
 */
public class VeloWebEvents {

    private static final ConcurrentHashMap<Integer, AtomicLong> VERSIONS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Boolean> OBSERVING =
            new ConcurrentHashMap<>();
    private static final Object LOCK = new Object();

    private static final int[] EVENTS = {
            NotificationCenter.didReceiveNewMessages,
            NotificationCenter.updateInterfaces,
            NotificationCenter.dialogsNeedReload,
            NotificationCenter.messagesDeleted,
            NotificationCenter.messagesRead,
            NotificationCenter.messageReceivedByServer,
            NotificationCenter.messageReceivedByServer2,
            NotificationCenter.mediaDidLoad,
            NotificationCenter.dialogPhotosLoaded,
            NotificationCenter.userInfoDidLoad,
            NotificationCenter.chatInfoDidLoad,
            NotificationCenter.contactsDidLoad,
            NotificationCenter.stickersDidLoad,
            NotificationCenter.historyCleared,
            NotificationCenter.messagesDidLoad,
    };

    /** Registers the account observer once (idempotent). */
    public static void ensureObserving(int account) {
        if (OBSERVING.putIfAbsent(account, Boolean.TRUE) != null) {
            return;
        }
        VERSIONS.putIfAbsent(account, new AtomicLong(0));
        try {
            NotificationCenter.NotificationCenterDelegate delegate =
                    (id, acc, args) -> bump(acc);
            NotificationCenter center =
                    NotificationCenter.getInstance(account);
            for (int event : EVENTS) {
                center.addObserver(delegate, event);
            }
        } catch (Throwable e) {
            OBSERVING.remove(account);
            FileLog.e(e);
        }
    }

    private static void bump(int account) {
        AtomicLong version = VERSIONS.get(account);
        if (version == null) {
            VERSIONS.putIfAbsent(account, new AtomicLong(0));
            version = VERSIONS.get(account);
        }
        version.incrementAndGet();
        synchronized (LOCK) {
            LOCK.notifyAll();
        }
    }

    public static long version(int account) {
        AtomicLong version = VERSIONS.get(account);
        return version == null ? 0 : version.get();
    }

    /**
     * Blocks until the account version differs from {@code since} or the
     * timeout passes. Returns the current version.
     */
    public static long awaitChange(int account, long since, long timeoutMs) {
        ensureObserving(account);
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        synchronized (LOCK) {
            while (version(account) == since) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    break;
                }
                try {
                    LOCK.wait(Math.min(remaining, 1000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return version(account);
    }

    /**
     * Names of users currently typing in the dialog (from
     * MessagesController.printingUsers, a concurrent map — safe to read
     * from the HTTP thread). Empty when nobody is typing.
     */
    public static ArrayList<String> typingNames(int account, long dialogId) {
        ArrayList<String> names = new ArrayList<>();
        if (dialogId == 0) {
            return names;
        }
        try {
            ConcurrentHashMap<Integer, ArrayList<MessagesController.PrintingUser>>
                    threads = MessagesController.getInstance(account)
                            .printingUsers.get(dialogId);
            if (threads == null) {
                return names;
            }
            long now = System.currentTimeMillis();
            for (ArrayList<MessagesController.PrintingUser> users :
                    threads.values()) {
                if (users == null) {
                    continue;
                }
                for (MessagesController.PrintingUser user : users) {
                    if (user == null || now - user.lastTime > 15000) {
                        continue;
                    }
                    TLRPC.User telegramUser = MessagesController
                            .getInstance(account).getUser(user.userId);
                    String name = telegramUser == null ? ""
                            : ((telegramUser.first_name == null ? ""
                                    : telegramUser.first_name) + " "
                                    + (telegramUser.last_name == null ? ""
                                            : telegramUser.last_name)).trim();
                    if (!name.isEmpty() && !names.contains(name)) {
                        names.add(name);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return names;
    }
}
