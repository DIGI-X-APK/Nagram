package tw.nekomimi.nekogram.settings;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Live-change feed for the web Telegram UI (velo28, upgraded velo32):
 * one NotificationCenter observer per account (registered lazily on
 * first use) records sequenced events into a bounded ring buffer.
 * The /api/tg/changes endpoint long-polls on its own lane and returns
 * the events after the client's seq (per account, or account=-1 for
 * all accounts, which the account sidebar uses for unread badges),
 * plus the legacy per-account version counter for old clients.
 * Everything is data-level: no phone UI is touched.
 */
public class VeloWebEvents {

    private static final ConcurrentHashMap<Integer, AtomicLong> VERSIONS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Boolean> OBSERVING =
            new ConcurrentHashMap<>();
    private static final Object LOCK = new Object();

    // velo32 event ring: global monotonic seq across accounts.
    private static final int MAX_EVENTS = 2000;
    private static final AtomicLong SEQ = new AtomicLong(0);
    private static final ArrayList<JSONObject> EVENTS_RING = new ArrayList<>();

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
            NotificationCenter.newDraftReceived,
            NotificationCenter.didUpdateReactions,
            NotificationCenter.didUpdatePollResults,
            NotificationCenter.pinnedInfoDidLoad,
            NotificationCenter.dialogFiltersUpdated,
            NotificationCenter.replaceMessagesObjects,
            NotificationCenter.updateMessageMedia,
    };

    /** Registers the account observer once (idempotent). */
    public static void ensureObserving(int account) {
        if (account < 0) {
            return;
        }
        if (OBSERVING.putIfAbsent(account, Boolean.TRUE) != null) {
            return;
        }
        VERSIONS.putIfAbsent(account, new AtomicLong(0));
        try {
            NotificationCenter.NotificationCenterDelegate delegate =
                    (id, acc, args) -> onEvent(id, acc, args);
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

    private static void onEvent(int id, int account, Object[] args) {
        AtomicLong version = VERSIONS.get(account);
        if (version == null) {
            VERSIONS.putIfAbsent(account, new AtomicLong(0));
            version = VERSIONS.get(account);
        }
        version.incrementAndGet();
        try {
            record(id, account, args);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        synchronized (LOCK) {
            LOCK.notifyAll();
        }
    }

    private static void record(int id, int account, Object[] args)
            throws Exception {
        if (id == NotificationCenter.didReceiveNewMessages) {
            long dialogId = args != null && args.length > 0
                    && args[0] instanceof Number
                    ? ((Number) args[0]).longValue() : 0;
            boolean any = false;
            if (args != null && args.length > 1
                    && args[1] instanceof ArrayList) {
                for (Object item : (ArrayList<?>) args[1]) {
                    TLRPC.Message message = null;
                    if (item instanceof MessageObject) {
                        message = ((MessageObject) item).messageOwner;
                    } else if (item instanceof TLRPC.Message) {
                        message = (TLRPC.Message) item;
                    }
                    if (message == null || message.id <= 0) {
                        continue;
                    }
                    JSONObject event = baseEvent(account, "new_message");
                    event.put("chat_id", dialogId);
                    event.put("message",
                            VeloPhoneApi.messageJson(account, message));
                    push(event);
                    any = true;
                }
            }
            if (!any) {
                JSONObject event = baseEvent(account, "dialog");
                event.put("chat_id", dialogId);
                push(event);
            }
            return;
        }
        if (id == NotificationCenter.messagesDeleted) {
            JSONObject event = baseEvent(account, "delete");
            JSONArray ids = new JSONArray();
            if (args != null && args.length > 0
                    && args[0] instanceof ArrayList) {
                for (Object item : (ArrayList<?>) args[0]) {
                    if (item instanceof Number) {
                        ids.put(((Number) item).intValue());
                    } else if (item instanceof MessageObject) {
                        ids.put(((MessageObject) item).getId());
                    }
                }
            }
            event.put("message_ids", ids);
            // messagesDeleted carries channelId (>0) or -dialogId.
            if (args != null && args.length > 1
                    && args[1] instanceof Number) {
                long channelId = ((Number) args[1]).longValue();
                event.put("chat_id", channelId == 0 ? 0 : -Math.abs(channelId));
            }
            push(event);
            return;
        }
        if (id == NotificationCenter.messagesRead
                || id == NotificationCenter.messageReceivedByServer
                || id == NotificationCenter.messageReceivedByServer2) {
            push(baseEvent(account, "read"));
            return;
        }
        if (id == NotificationCenter.updateInterfaces) {
            int mask = args != null && args.length > 0
                    && args[0] instanceof Number
                    ? ((Number) args[0]).intValue() : 0;
            if ((mask & MessagesController.UPDATE_MASK_STATUS) != 0) {
                push(baseEvent(account, "presence"));
            } else if ((mask & MessagesController.UPDATE_MASK_USER_PRINT) != 0) {
                push(baseEvent(account, "typing"));
            }
            // Other updateInterfaces masks are routine UI refreshes;
            // forwarding them caused the velo32 resync loop. Dropped.
            return;
        }
        if (id == NotificationCenter.replaceMessagesObjects
                || id == NotificationCenter.updateMessageMedia
                || id == NotificationCenter.didUpdateReactions
                || id == NotificationCenter.didUpdatePollResults) {
            JSONObject event = baseEvent(account, "edit");
            if (args != null && args.length > 0
                    && args[0] instanceof Number) {
                event.put("chat_id", ((Number) args[0]).longValue());
            }
            push(event);
            return;
        }
        // velo33: routine load notifications (mediaDidLoad,
        // messagesDidLoad, dialogPhotosLoaded, user/chat info, stickers,
        // contacts, historyCleared...) must NOT become client resyncs.
        // In velo32 each became requestSync -> dialogs refetch -> more
        // load notifications -> constant "updating", unusable UI.
        // Only structural changes are forwarded, and the laptop side
        // coalesces even those. Real content changes arrive via
        // new_message/read/delete/edit above.
        if (id == NotificationCenter.dialogsNeedReload
                || id == NotificationCenter.dialogFiltersUpdated
                || id == NotificationCenter.newDraftReceived
                || id == NotificationCenter.pinnedInfoDidLoad) {
            push(baseEvent(account, "dialog"));
        }
    }

    private static JSONObject baseEvent(int account, String type)
            throws Exception {
        JSONObject event = new JSONObject();
        event.put("seq", SEQ.incrementAndGet());
        event.put("account", account);
        event.put("type", type);
        event.put("date", System.currentTimeMillis() / 1000);
        return event;
    }

    private static void push(JSONObject event) {
        synchronized (EVENTS_RING) {
            EVENTS_RING.add(event);
            while (EVENTS_RING.size() > MAX_EVENTS) {
                EVENTS_RING.remove(0);
            }
        }
    }

    public static long currentSeq() {
        return SEQ.get();
    }

    public static long version(int account) {
        AtomicLong version = VERSIONS.get(account);
        return version == null ? 0 : version.get();
    }

    /**
     * Blocks until events after {@code sinceSeq} exist for the account
     * (or any account when account &lt; 0), or the timeout passes.
     * Returns the matching events (possibly empty) and the caller reads
     * {@link #currentSeq()} for the next cursor. When sinceSeq is older
     * than the ring, the first event carries "gap":true so the client
     * knows to resync instead of trusting a partial stream.
     */
    public static JSONArray awaitEvents(int account, long sinceSeq,
                                        long timeoutMs) {
        if (account >= 0) {
            ensureObserving(account);
        }
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        synchronized (LOCK) {
            while (true) {
                JSONArray found = collect(account, sinceSeq);
                if (found.length() > 0) {
                    return found;
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return found;
                }
                try {
                    LOCK.wait(Math.min(remaining, 1000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return collect(account, sinceSeq);
                }
            }
        }
    }

    private static JSONArray collect(int account, long sinceSeq) {
        JSONArray out = new JSONArray();
        synchronized (EVENTS_RING) {
            if (!EVENTS_RING.isEmpty()) {
                long oldest = EVENTS_RING.get(0).optLong("seq", 0);
                if (sinceSeq > 0 && sinceSeq < oldest - 1) {
                    try {
                        JSONObject gap = new JSONObject();
                        gap.put("seq", oldest - 1);
                        gap.put("account", account);
                        gap.put("type", "dialog");
                        gap.put("gap", true);
                        out.put(gap);
                    } catch (Exception ignored) {
                    }
                }
            }
            for (JSONObject event : EVENTS_RING) {
                if (event.optLong("seq", 0) <= sinceSeq) {
                    continue;
                }
                if (account >= 0 && event.optInt("account", -1) != account) {
                    continue;
                }
                out.put(event);
                if (out.length() >= 500) {
                    break;
                }
            }
        }
        return out;
    }

    /**
     * Legacy long-poll: blocks until the account version differs from
     * {@code since} or the timeout passes. Returns the current version.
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
