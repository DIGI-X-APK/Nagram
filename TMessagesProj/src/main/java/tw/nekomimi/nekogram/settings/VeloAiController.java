package tw.nekomimi.nekogram.settings;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Handler;
import android.os.Looper;
import androidx.collection.LongSparseArray;
import android.view.View;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Process-wide state for Velo-AI: the conversation history, the running
 * flag and the worker. The chat page and the floating popup are both thin
 * views over this controller, so leaving a page never loses the run.
 */
public class VeloAiController {

    public interface Listener {
        void onVeloAiChanged();
    }

    public static class Msg {
        /** "user", "assistant" or "memory" (a compacted summary note). */
        public final String role;
        public final String text;
        public final long time;

        public Msg(String role, String text, long time) {
            this.role = role;
            this.text = text;
            this.time = time;
        }
    }

    private static final VeloAiController INSTANCE = new VeloAiController();

    public static VeloAiController getInstance() {
        return INSTANCE;
    }

    private static final String HISTORY_FILE = "velo_ai_history.json";

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ArrayList<Msg> history = new ArrayList<>();

    private volatile boolean working = false;
    private volatile boolean compacting = false;
    private volatile String status = "";
    private VeloAiAgent currentAgent;

    // [VELO-AI] The chat the user was in when Velo-AI was opened: "this chat"
    // for the agent. Persisted (VeloAiConfig) and only overwritten when a
    // real chat is actually seen, so opening Velo-AI from the chat list no
    // longer wipes the context and fails with "no chat is currently open".
    private volatile long currentChatDialogId = 0;
    private volatile String currentChatTitle = "";
    private volatile String currentChatType = "";
    private volatile boolean currentChatIsOpen = false;

    // [VELO-AI] Images tools produced for the model to look at (sticker/GIF
    // previews, screenshots). The agent drains them after each tool round.
    private final ArrayList<File> pendingImages = new ArrayList<>();
    // velo24: label per pending image (e.g. its media_id), parallel to
    // pendingImages, so previews reach the model interleaved with text.
    private final ArrayList<String> pendingImageLabels = new ArrayList<>();

    /** One queued tool image plus its model-facing label (may be null). */
    public static class PendingImage {
        public final File file;
        public final String label;

        PendingImage(File file, String label) {
            this.file = file;
            this.label = label;
        }
    }

    // [VELO-AI] Compact cutoff: history entries below this index are already
    // covered by a compact summary. Compact NEVER deletes messages — it only
    // moves this cutoff forward. The full history stays stored and visible.
    private volatile int compactCutoff = 0;

    // [VELO-AI] Bumped on every Clear, so a compact that finishes after the
    // user cleared the history cannot resurrect a stale summary (or a stale
    // persisted cutoff) into the freshly cleared history.
    private volatile int historyGeneration = 0;

    private VeloAiController() {
        loadHistory();
        compactCutoff = VeloAiConfig.getCompactCutoff();
        synchronized (history) {
            // A stale cutoff past the end of the history would silently hide
            // every message from the model; clamp it.
            if (compactCutoff > history.size()) {
                compactCutoff = history.size();
            }
        }
        currentChatDialogId = VeloAiConfig.getLastChatId();
        currentChatTitle = VeloAiConfig.getLastChatTitle();
        currentChatType = VeloAiConfig.getLastChatType();
        if (VeloAiDialog.isVeloAiDialog(currentChatDialogId)) {
            currentChatDialogId = 0;
            currentChatTitle = "";
            currentChatType = "";
        }
    }

    public void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    private void notifyChanged() {
        for (Listener listener : listeners) {
            try {
                listener.onVeloAiChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    public List<Msg> getHistory() {
        synchronized (history) {
            return new ArrayList<>(history);
        }
    }

    public boolean isWorking() {
        return working;
    }

    public boolean isCompacting() {
        return compacting;
    }

    public String getStatus() {
        return status;
    }

    // ------------------------------------------------------------------
    // Current chat ("this chat" for the agent)
    // ------------------------------------------------------------------

    /**
     * Remembers the chat the user is in right now (the top ChatActivity, or
     * the topmost ChatActivity on the fragment stack). Call this BEFORE
     * opening the Velo-AI chat, while the user's chat is still on screen.
     * When no real chat is on screen the previously remembered chat is kept
     * (never wiped). Never throws.
     */
    public void captureCurrentChat() {
        try {
            ChatActivity chat = null;
            BaseFragment top = LaunchActivity.getLastFragmentIncludeMainTabs();
            if (top instanceof ChatActivity) {
                chat = (ChatActivity) top;
            } else if (LaunchActivity.instance != null
                    && LaunchActivity.instance.actionBarLayout != null) {
                List<BaseFragment> stack =
                        LaunchActivity.instance.actionBarLayout.getFragmentStack();
                for (int i = stack.size() - 1; i >= 0; i--) {
                    if (stack.get(i) instanceof ChatActivity) {
                        chat = (ChatActivity) stack.get(i);
                        break;
                    }
                }
            }
            if (chat != null && !VeloAiDialog.isVeloAiDialog(chat.getDialogId())
                    && chat.getDialogId() != 0) {
                setCurrentChat(UserConfig.selectedAccount, chat.getDialogId());
                currentChatIsOpen = true;
            } else {
                // Not in a real chat right now (chat list, settings, ...):
                // keep the last remembered chat as the context.
                currentChatIsOpen = false;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            currentChatIsOpen = false;
        }
    }

    /**
     * Records {@code dialogId} as the agent's "this chat" (title/type
     * resolved from the account, persisted). Used by captureCurrentChat and
     * by visible navigation after the agent opens a chat on screen.
     * Never throws; the Velo-AI dialog itself is ignored.
     */
    public void setCurrentChat(int account, long dialogId) {
        try {
            if (dialogId == 0 || VeloAiDialog.isVeloAiDialog(dialogId)) {
                return;
            }
            TLObject obj = MessagesController.getInstance(account).getUserOrChat(dialogId);
            String title = "";
            String type = "unknown";
            if (obj instanceof TLRPC.User) {
                TLRPC.User user = (TLRPC.User) obj;
                title = ((user.first_name == null ? "" : user.first_name) + " "
                        + (user.last_name == null ? "" : user.last_name)).trim();
                type = user.bot ? "bot" : "user";
            } else if (obj instanceof TLRPC.Chat) {
                TLRPC.Chat c = (TLRPC.Chat) obj;
                title = c.title == null ? "" : c.title;
                type = ChatObject.isChannel(c)
                        ? (c.megagroup ? "supergroup" : "channel") : "group";
            }
            currentChatDialogId = dialogId;
            currentChatTitle = title;
            currentChatType = type;
            VeloAiConfig.setLastChat(dialogId, title, type, account);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    public long getCurrentChatDialogId() {
        return currentChatDialogId;
    }

    public String getCurrentChatTitle() {
        return currentChatTitle;
    }

    public String getCurrentChatType() {
        return currentChatType;
    }

    public boolean isCurrentChatOpen() {
        return currentChatIsOpen;
    }

    /** One-line context for the model, or null when no chat is known. */
    public String getCurrentChatNote() {
        if (currentChatDialogId == 0) {
            return null;
        }
        String where = currentChatIsOpen
                ? "The user is currently in the chat"
                : "The last chat the user was in is";
        return where + " \"" + currentChatTitle + "\" ("
                + currentChatType + ", id " + currentChatDialogId + "). When the user "
                + "says \"this chat\", \"here\" or \"in this chat\", they mean this chat. "
                + "Tools with no chat argument act on this chat.";
    }

    public int getCompactCutoff() {
        return compactCutoff;
    }

    // ------------------------------------------------------------------
    // Screenshot + tool preview images
    // ------------------------------------------------------------------

    /**
     * Captures a FRESH screenshot of the current screen, blocking: the
     * result is always what is on screen right now (there is no cached
     * bubble-tap shot). Agent thread only (on the UI thread it captures
     * directly). Returns null for a protected FLAG_SECURE screen or when
     * no window is open.
     */
    // velo36: outcome of the last capture, for honest screen_state.
    private static volatile boolean lastScreenshotBlack;
    private static volatile int lastScreenshotAttempts;

    public static boolean lastScreenshotBlack() {
        return lastScreenshotBlack;
    }

    public static int lastScreenshotAttempts() {
        return lastScreenshotAttempts;
    }

    public File captureFreshScreenshot() {
        // velo36: a fully black frame (window not yet drawn, app just
        // foregrounded, display waking) is retried with a short wait
        // instead of being delivered as a successful screenshot. If
        // every attempt is black the last frame is still returned,
        // flagged via lastScreenshotBlack() so callers report the real
        // screen_state instead of pretending.
        File shot = null;
        lastScreenshotBlack = false;
        lastScreenshotAttempts = 0;
        for (int attempt = 0; attempt < 4; attempt++) {
            lastScreenshotAttempts++;
            shot = captureFreshScreenshotOnce();
            if (shot == null) {
                return null;
            }
            if (!isBlackImageFile(shot)) {
                lastScreenshotBlack = false;
                return shot;
            }
            lastScreenshotBlack = true;
            if (Looper.myLooper() == Looper.getMainLooper()) {
                break;
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return shot;
    }

    private File captureFreshScreenshotOnce() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return captureCurrentScreen();
        }
        AtomicReference<File> captured = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                captured.set(captureCurrentScreen());
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return captured.get();
    }

    /** True when every sampled pixel is (near) black. */
    private static boolean isBlackImageFile(File file) {
        try {
            android.graphics.BitmapFactory.Options options =
                    new android.graphics.BitmapFactory.Options();
            options.inSampleSize = 8;
            Bitmap bitmap = android.graphics.BitmapFactory
                    .decodeFile(file.getAbsolutePath(), options);
            if (bitmap == null) {
                return false;
            }
            try {
                int stepX = Math.max(1, bitmap.getWidth() / 24);
                int stepY = Math.max(1, bitmap.getHeight() / 24);
                for (int y = 0; y < bitmap.getHeight(); y += stepY) {
                    for (int x = 0; x < bitmap.getWidth(); x += stepX) {
                        int pixel = bitmap.getPixel(x, y);
                        int r = (pixel >> 16) & 0xFF;
                        int g = (pixel >> 8) & 0xFF;
                        int b = pixel & 0xFF;
                        if (r > 12 || g > 12 || b > 12) {
                            return false;
                        }
                    }
                }
                return true;
            } finally {
                bitmap.recycle();
            }
        } catch (Throwable e) {
            return false;
        }
    }

    /** Queues an image for the model to look at after the current tool round. */
    public void queuePendingImage(File file) {
        queuePendingImage(file, null);
    }

    // [VELO-AI MCP] Per-thread capture: the MCP server runs tools on its own
    // thread and must receive exactly the preview images that thread queued,
    // without stealing the in-app agent's pending images. beginThread...
    // arms capture on the calling thread; queuePendingImage also records
    // into it while armed.
    private static final ThreadLocal<ArrayList<PendingImage>> threadImages =
            new ThreadLocal<>();

    public void beginThreadImageCapture() {
        threadImages.set(new ArrayList<PendingImage>());
    }

    public List<PendingImage> drainThreadImages() {
        ArrayList<PendingImage> captured = threadImages.get();
        threadImages.remove();
        return captured == null ? new ArrayList<PendingImage>() : captured;
    }

    /** Queues a labelled image (label shown to the model before the image). */
    public void queuePendingImage(File file, String label) {
        if (file == null) {
            return;
        }
        synchronized (pendingImages) {
            pendingImages.add(file);
            pendingImageLabels.add(label);
        }
        ArrayList<PendingImage> captured = threadImages.get();
        if (captured != null) {
            captured.add(new PendingImage(file, label));
        }
    }

    /** Returns and clears queued preview images. */
    public List<File> drainPendingImages() {
        synchronized (pendingImages) {
            ArrayList<File> drained = new ArrayList<>(pendingImages);
            pendingImages.clear();
            pendingImageLabels.clear();
            return drained;
        }
    }

    /** Returns and clears queued preview images with their labels. */
    public List<PendingImage> drainPendingImagesLabeled() {
        synchronized (pendingImages) {
            ArrayList<PendingImage> drained = new ArrayList<>();
            for (int i = 0; i < pendingImages.size(); i++) {
                drained.add(new PendingImage(pendingImages.get(i),
                        i < pendingImageLabels.size()
                                ? pendingImageLabels.get(i) : null));
            }
            pendingImages.clear();
            pendingImageLabels.clear();
            return drained;
        }
    }

    /**
     * Captures the current app screen to a PNG file in the cache dir.
     * Must be called on the UI thread. Returns null when the screen cannot
     * be captured (no window open, or a protected FLAG_SECURE window).
     */
    public static File captureCurrentScreen() {
        try {
            LaunchActivity activity = LaunchActivity.instance;
            if (activity == null || activity.getWindow() == null) {
                return null;
            }
            if ((activity.getWindow().getAttributes().flags
                    & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                return null; // secret chat / protected screen
            }
            View view = activity.getWindow().getDecorView();
            if (view == null || view.getWidth() <= 0 || view.getHeight() <= 0) {
                return null;
            }
            Bitmap bitmap = Bitmap.createBitmap(
                    view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            // velo25: draw dialog/popup windows too, not only the main
            // window, so menus and sheets are visible in screenshots.
            if (!VeloAiUi.drawAllRoots(canvas)) {
                view.draw(canvas);
            }
            File file = new File(ApplicationLoader.applicationContext.getCacheDir(),
                    "velo_ai_shot_" + System.currentTimeMillis() + ".png");
            try (FileOutputStream out = new FileOutputStream(file)) {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            return file;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Sending / queue / stop / compact / clear (velo24)
    // ------------------------------------------------------------------

    /**
     * One queued unit of work. User turns and compacts share one FIFO queue
     * so ordering is exactly what the user asked for: a message sent while
     * the agent works is queued (text + images + reply context already
     * baked into the text) and runs after the current turn — it is never
     * rejected and never lost from the model history. Compact while
     * working is queued the same way instead of failing.
     */
    private static class PendingJob {
        final boolean compact;
        final boolean autoCompact;
        final String text;
        final List<File> images;
        final int account;

        PendingJob(String text, List<File> images, int account) {
            this.compact = false;
            this.autoCompact = false;
            this.text = text;
            this.images = images;
            this.account = account;
        }

        PendingJob(boolean autoCompact, int account) {
            this.compact = true;
            this.autoCompact = autoCompact;
            this.text = null;
            this.images = null;
            this.account = account;
        }
    }

    private final ArrayDeque<PendingJob> jobQueue = new ArrayDeque<>();
    /** Estimate at the last auto-compact attempt, to avoid compact loops. */
    private volatile long lastAutoCompactEstimate = -1;

    /** Auto-compact when the uncompacted context passes ~12k tokens. */
    private static final long AUTO_COMPACT_TOKENS = 12000;

    /** Sends a user message to the agent. Returns an error, or null if accepted. */
    public String sendUserMessage(String text) {
        return sendUserMessage(text, null);
    }

    /**
     * Sends a user message (with optional vision images) to the agent.
     * Returns an error, or null if the turn started or was queued behind
     * the current work (velo24 queue: busy no longer rejects the message).
     */
    public synchronized String sendUserMessage(String text, List<File> imageFiles) {
        if (text == null || text.trim().isEmpty()) {
            return "Message is empty";
        }
        if (!VeloAiConfig.hasKey()) {
            return "Set the AI API key first (Velo-Ai settings)";
        }
        int account = UserConfig.selectedAccount;
        maybeQueueAutoCompactLocked(account);
        jobQueue.addLast(new PendingJob(text.trim(),
                imageFiles == null ? null : new ArrayList<>(imageFiles), account));
        updateQueueStatusLocked();
        startNextJobLocked();
        return null;
    }

    /** Number of queued (not yet running) turns/compacts. */
    public synchronized int getQueuedCount() {
        return jobQueue.size();
    }

    private void updateQueueStatusLocked() {
        if (working && !jobQueue.isEmpty()) {
            status = "working... (" + jobQueue.size() + " queued)";
            notifyChanged();
        }
    }

    /**
     * Queues an auto-compact ahead of new work when the uncompacted context
     * estimate passes the threshold. Never queues twice, and after a failed
     * attempt waits until the context grows by another ~2k tokens so a
     * broken endpoint cannot cause a compact loop. Caller holds the lock.
     */
    private void maybeQueueAutoCompactLocked(int account) {
        try {
            for (PendingJob job : jobQueue) {
                if (job.compact) {
                    return;
                }
            }
            long estimate = estimateContextTokens();
            if (estimate < AUTO_COMPACT_TOKENS) {
                return;
            }
            if (lastAutoCompactEstimate >= 0
                    && estimate < lastAutoCompactEstimate + 2000) {
                return;
            }
            int realMessages = 0;
            synchronized (history) {
                for (int i = compactCutoff; i < history.size(); i++) {
                    if (!"memory".equals(history.get(i).role)) {
                        realMessages++;
                    }
                }
            }
            if (realMessages < 4) {
                return;
            }
            lastAutoCompactEstimate = estimate;
            // Front of the queue: queued turns then run on the summarised
            // context. Their texts are not in history yet, so the summary
            // correctly does not cover them.
            jobQueue.addFirst(new PendingJob(true, account));
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Rough context size in tokens (chars/3 heuristic) after the cutoff. */
    public long estimateContextTokens() {
        long chars = 0;
        synchronized (history) {
            for (int i = 0; i < history.size(); i++) {
                Msg m = history.get(i);
                if ("memory".equals(m.role)) {
                    chars = m.text == null ? 0 : m.text.length();
                } else if (i >= compactCutoff) {
                    chars += m.text == null ? 0 : m.text.length();
                }
            }
        }
        return chars / 3;
    }

    /** Starts the next queued job when idle. Caller holds the lock. */
    private void startNextJobLocked() {
        if (working || jobQueue.isEmpty()) {
            return;
        }
        PendingJob job = jobQueue.pollFirst();
        working = true;
        compacting = job.compact;
        status = job.compact ? "compacting memory..." : "thinking...";
        VeloAiAgent agent = new VeloAiAgent(job.account);
        currentAgent = agent;
        notifyChanged();
        startTypingIndicator();
        new Thread(() -> {
            try {
                if (job.compact) {
                    runCompactJob(job, agent);
                } else {
                    runUserJob(job, agent);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                synchronized (VeloAiController.this) {
                    working = false;
                    compacting = false;
                    currentAgent = null;
                    status = "";
                    stopTypingIndicator();
                    // A finished turn may have pushed the context over the
                    // auto-compact threshold; compact before queued turns
                    // so they run on the summarised context.
                    if (VeloAiConfig.hasKey()) {
                        maybeQueueAutoCompactLocked(UserConfig.selectedAccount);
                    }
                    startNextJobLocked();
                }
                AndroidUtilities.runOnUIThread(this::notifyChanged);
            }
        }, "velo-ai-worker").start();
    }

    private void runUserJob(PendingJob job, VeloAiAgent agent) {
        // Snapshot BEFORE adding the new user message: runTurn appends the
        // user message itself, so snapshotting after would send it twice.
        // The user message enters the stored history when its turn starts,
        // so queued messages never leak into an earlier turn's context.
        final ArrayList<Msg> snapshot;
        final int generation = historyGeneration;
        synchronized (history) {
            snapshot = new ArrayList<>(history);
            history.add(new Msg("user", job.text, System.currentTimeMillis()));
        }
        saveHistory();
        String reply = agent.runTurn(snapshot, job.text, job.images, toolName -> {
            status = "using " + toolName + "...";
            AndroidUtilities.runOnUIThread(this::notifyChanged);
        });
        if (generation != historyGeneration) {
            // User cleared history mid-turn: do not resurrect the reply
            // into the freshly cleared chat/history.
            return;
        }
        if (reply == null || reply.isEmpty()) {
            reply = "❌ جوابی از مدل نیومد. دوباره امتحان کن.";
        }
        // Transient failures (network/server/timeout/stopped) are shown in
        // the chat but NOT persisted into the model history, so the model
        // does not treat an error string as its own previous answer.
        if (!agent.isTurnFailed()) {
            synchronized (history) {
                history.add(new Msg("assistant", reply, System.currentTimeMillis()));
            }
            saveHistory();
        }
        try {
            VeloAiDialog.appendLocalMessage(job.account, reply, false);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /**
     * Really stops the current run (velo24): the in-flight HTTP call is
     * disconnected, backoff/tool waits are interrupted, and queued jobs are
     * dropped (their messages stay visible in the chat; resend to retry).
     * The stopped turn ends with an honest Persian status message in the
     * chat. Returns true when something was actually running/queued.
     */
    public synchronized boolean stop() {
        boolean hadWork = working || !jobQueue.isEmpty();
        int dropped = jobQueue.size();
        jobQueue.clear();
        if (currentAgent != null) {
            currentAgent.requestStop();
            status = "stopping...";
        }
        if (dropped > 0 && !working) {
            status = "";
        }
        if (hadWork) {
            notifyChanged();
        }
        return hadWork;
    }

    /** Wipes the whole conversation memory, stops the agent, drops queue. */
    public synchronized void clearHistory() {
        jobQueue.clear();
        // Queued tool preview images belong to the cleared conversation;
        // dropping them stops stale images leaking into the next turn.
        synchronized (pendingImages) {
            pendingImages.clear();
            pendingImageLabels.clear();
        }
        if (currentAgent != null) {
            currentAgent.requestStop();
        }
        synchronized (history) {
            history.clear();
            historyGeneration++;
            compactCutoff = 0;
        }
        lastAutoCompactEstimate = -1;
        saveHistory();
        VeloAiConfig.setCompactCutoff(0);
        notifyChanged();
    }

    /**
     * Compacts the conversation: the model summarises everything not yet
     * summarised and the summary is stored as one memory note. NOTHING is
     * deleted: every message stays in the history and in the visible chat.
     * Only the compact cutoff moves forward, so the model stops re-reading
     * the summarised messages. velo24: while the agent is working the
     * compact is QUEUED behind the current work instead of failing. The
     * result (success or failure) is posted into the Velo-AI chat so it is
     * never silent. Returns an error, or null if started/queued.
     */
    public synchronized String compactHistory() {
        if (!VeloAiConfig.hasKey()) {
            return "Set the AI API key first (Velo-Ai settings)";
        }
        for (PendingJob job : jobQueue) {
            if (job.compact) {
                return "Compact از قبل در صف است؛ صبر کن تموم بشه.";
            }
        }
        if (compacting) {
            return "Compact در حال انجام است؛ صبر کن تموم بشه.";
        }
        int realMessages = 0;
        synchronized (history) {
            for (int i = compactCutoff; i < history.size(); i++) {
                if (!"memory".equals(history.get(i).role)) {
                    realMessages++;
                }
            }
        }
        if (realMessages < 2 && !working) {
            return "Nothing to compact yet";
        }
        jobQueue.addLast(new PendingJob(false, UserConfig.selectedAccount));
        updateQueueStatusLocked();
        startNextJobLocked();
        return null;
    }

    private void runCompactJob(PendingJob job, VeloAiAgent agent) {
        final ArrayList<Msg> toSummarise = new ArrayList<>();
        final int generation;
        final int snapshotSize;
        synchronized (history) {
            for (int i = 0; i < history.size(); i++) {
                Msg m = history.get(i);
                if ("memory".equals(m.role)) {
                    // Previous summary goes in as context, clearly marked.
                    toSummarise.add(new Msg("memory", m.text, m.time));
                } else if (i >= compactCutoff) {
                    toSummarise.add(m);
                }
            }
            generation = historyGeneration;
            snapshotSize = history.size();
        }
        int realMessages = 0;
        for (Msg m : toSummarise) {
            if (!"memory".equals(m.role)) {
                realMessages++;
            }
        }
        if (realMessages < 2) {
            if (!job.autoCompact) {
                VeloAiDialog.appendLocalMessage(job.account,
                        "چیزی برای Compact نیست هنوز.", false);
            }
            return;
        }
        String summary = agent.summarise(toSummarise);
        boolean applied = false;
        synchronized (history) {
            // Apply only if the user did not Clear while we summarised.
            if (generation == historyGeneration && summary != null && !summary.isEmpty()) {
                // The summary covers everything up to now; the messages
                // stay exactly where they are.
                history.add(new Msg("memory", summary, System.currentTimeMillis()));
                compactCutoff = snapshotSize;
                applied = true;
            }
        }
        // Save the history (with the summary) BEFORE persisting the cutoff,
        // so a process death in between cannot leave a cutoff pointing past
        // messages that have no summary.
        saveHistory();
        if (applied) {
            VeloAiConfig.setCompactCutoff(compactCutoff);
            lastAutoCompactEstimate = -1;
        }
        status = applied ? "memory compacted" : "compact failed";
        // Visible feedback in the chat itself: compact must never look like
        // it did nothing. Auto-compact posts a short note instead of the
        // whole summary; a failed auto-compact stays silent (the next turn
        // still works on the full context).
        try {
            if (agent.isStopRequested()) {
                VeloAiDialog.appendLocalMessage(job.account,
                        "⏹ Compact متوقف شد. هیچ پیامی حذف نشده.", false);
            } else if (applied && job.autoCompact) {
                VeloAiDialog.appendLocalMessage(job.account,
                        "✅ حافظه خودکار فشرده شد (Compact) تا سریع‌تر جواب بدم. "
                                + "هیچ پیامی حذف نشده.", false);
            } else if (applied) {
                VeloAiDialog.appendLocalMessage(job.account,
                        "✅ حافظه فشرده شد (Compact). هیچ پیامی حذف نشده؛ فقط خلاصه‌اش ذخیره شد:\n\n"
                                + summary, false);
            } else if (!job.autoCompact && generation == historyGeneration) {
                VeloAiDialog.appendLocalMessage(job.account,
                        "❌ Compact نشد. مدل جواب نداد یا شبکه قطع بود؛ دوباره امتحان کن. "
                                + "هیچ پیامی حذف نشده.", false);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ------------------------------------------------------------------
    // Typing indicator in the Velo-AI chat header (velo24)
    // ------------------------------------------------------------------

    private final Handler typingHandler = new Handler(Looper.getMainLooper());
    private Runnable typingRefresh;

    /**
     * Shows the fake "typing…" in the Velo-AI dialog header (and chat list)
     * for every activated account while a job runs, refreshed every 4s
     * (MessagesController expires printing users after ~5.9s and removes
     * them when a message arrives). Uses the real printing mechanism:
     * printingUsers + printingStrings/Types + updateInterfaces mask.
     */
    private void startTypingIndicator() {
        AndroidUtilities.runOnUIThread(() -> {
            if (typingRefresh != null) {
                return;
            }
            typingRefresh = new Runnable() {
                @Override
                public void run() {
                    if (!working) {
                        typingRefresh = null;
                        return;
                    }
                    setTypingVisible(true);
                    typingHandler.postDelayed(this, 4000);
                }
            };
            typingHandler.post(typingRefresh);
        });
    }

    private void stopTypingIndicator() {
        AndroidUtilities.runOnUIThread(() -> {
            if (typingRefresh != null) {
                typingHandler.removeCallbacks(typingRefresh);
                typingRefresh = null;
            }
            setTypingVisible(false);
        });
    }

    /**
     * Mutates the printing structures on Utilities.stageQueue — the same
     * queue upstream MessagesController processes typing updates and
     * rebuilds printingStrings on (printingStrings/Types are plain
     * LongSparseArrays, not thread-safe, so mutating them from the UI
     * thread raced that rebuild). The updateInterfaces notification is
     * posted on the UI thread only after the mutation. Refresh/clear
     * behaviour is unchanged: start/stop still drive this from the UI
     * handler, and stageQueue preserves their order.
     */
    private void setTypingVisible(boolean visible) {
        Utilities.stageQueue.postRunnable(() -> {
            try {
                for (int account : VeloAiDialog.activatedAccounts(UserConfig.selectedAccount)) {
                    MessagesController mc = MessagesController.getInstance(account);
                    VeloAiDialog.ensureVeloAiUser(account);
                    if (visible) {
                        ConcurrentHashMap<Integer, ArrayList<MessagesController.PrintingUser>>
                                threads = mc.printingUsers.get(VeloAiDialog.VELO_AI_USER_ID);
                        if (threads == null) {
                            threads = new ConcurrentHashMap<>();
                            mc.printingUsers.put(VeloAiDialog.VELO_AI_USER_ID, threads);
                        }
                        ArrayList<MessagesController.PrintingUser> arr = threads.get(0);
                        if (arr == null) {
                            arr = new ArrayList<>();
                            threads.put(0, arr);
                        }
                        MessagesController.PrintingUser pu = null;
                        for (MessagesController.PrintingUser existing : arr) {
                            if (existing.userId == VeloAiDialog.VELO_AI_USER_ID) {
                                pu = existing;
                                break;
                            }
                        }
                        if (pu == null) {
                            pu = new MessagesController.PrintingUser();
                            pu.userId = VeloAiDialog.VELO_AI_USER_ID;
                            arr.add(pu);
                        }
                        pu.lastTime = System.currentTimeMillis();
                        pu.action = new TLRPC.TL_sendMessageTypingAction();
                        LongSparseArray<CharSequence> strings =
                                mc.printingStrings.get(VeloAiDialog.VELO_AI_USER_ID);
                        if (strings == null) {
                            strings = new LongSparseArray<>();
                            mc.printingStrings.put(VeloAiDialog.VELO_AI_USER_ID, strings);
                        }
                        strings.put(0, LocaleController.getString(R.string.Typing));
                        LongSparseArray<Integer> types =
                                mc.printingStringsTypes.get(VeloAiDialog.VELO_AI_USER_ID);
                        if (types == null) {
                            types = new LongSparseArray<>();
                            mc.printingStringsTypes.put(VeloAiDialog.VELO_AI_USER_ID, types);
                        }
                        types.put(0, 0);
                    } else {
                        mc.printingUsers.remove(VeloAiDialog.VELO_AI_USER_ID);
                        mc.printingStrings.remove(VeloAiDialog.VELO_AI_USER_ID);
                        mc.printingStringsTypes.remove(VeloAiDialog.VELO_AI_USER_ID);
                    }
                    final int acc = account;
                    AndroidUtilities.runOnUIThread(() ->
                            NotificationCenter.getInstance(acc).postNotificationName(
                                    NotificationCenter.updateInterfaces,
                                    MessagesController.UPDATE_MASK_USER_PRINT));
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    private File historyFile() {
        return new File(ApplicationLoader.applicationContext.getFilesDir(), HISTORY_FILE);
    }

    private final Object saveLock = new Object();

    private void saveHistory() {
        synchronized (saveLock) {
        try {
            JSONArray array = new JSONArray();
            synchronized (history) {
                for (Msg m : history) {
                    JSONObject o = new JSONObject();
                    o.put("role", m.role);
                    o.put("text", m.text);
                    o.put("time", m.time);
                    array.put(o);
                }
            }
            try (FileOutputStream out = new FileOutputStream(historyFile())) {
                out.write(array.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        }
    }

    private void loadHistory() {
        try {
            File file = historyFile();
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
            JSONArray array = new JSONArray(new String(bytes, StandardCharsets.UTF_8));
            synchronized (history) {
                for (int i = 0; i < array.length(); i++) {
                    JSONObject o = array.getJSONObject(i);
                    history.add(new Msg(o.optString("role", "user"),
                            o.optString("text", ""), o.optLong("time", 0)));
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
