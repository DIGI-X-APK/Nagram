package tw.nekomimi.nekogram.settings;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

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

    // [VELO-AI] Screenshot taken when the bubble was tapped (the screen the
    // user was looking at). take_screenshot/view_screenshot use it.
    private volatile File pendingScreenshot;

    // [VELO-AI] Images tools produced for the model to look at (sticker/GIF
    // previews, screenshots). The agent drains them after each tool round.
    private final ArrayList<File> pendingImages = new ArrayList<>();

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
                int account = UserConfig.selectedAccount;
                long did = chat.getDialogId();
                TLObject obj = MessagesController.getInstance(account).getUserOrChat(did);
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
                currentChatDialogId = did;
                currentChatTitle = title;
                currentChatType = type;
                currentChatIsOpen = true;
                VeloAiConfig.setLastChat(did, title, type, account);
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

    public void setPendingScreenshot(File file) {
        pendingScreenshot = file;
    }

    /** Returns the pending screenshot and clears the slot (one use only). */
    public File takePendingScreenshot() {
        File file = pendingScreenshot;
        pendingScreenshot = null;
        return file;
    }

    public File peekPendingScreenshot() {
        return pendingScreenshot;
    }

    /** Queues an image for the model to look at after the current tool round. */
    public void queuePendingImage(File file) {
        if (file == null) {
            return;
        }
        synchronized (pendingImages) {
            pendingImages.add(file);
        }
    }

    /** Returns and clears queued preview images. */
    public List<File> drainPendingImages() {
        synchronized (pendingImages) {
            ArrayList<File> drained = new ArrayList<>(pendingImages);
            pendingImages.clear();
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
            view.draw(new Canvas(bitmap));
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
    // Sending / compact / clear
    // ------------------------------------------------------------------

    /** Sends a user message to the agent. Returns an error, or null if started. */
    public String sendUserMessage(String text) {
        return sendUserMessage(text, null);
    }

    /**
     * Sends a user message (with optional vision images) to the agent.
     * Returns an error, or null if started.
     */
    public synchronized String sendUserMessage(String text, List<File> imageFiles) {
        if (text == null || text.trim().isEmpty()) {
            return "Message is empty";
        }
        if (working) {
            return "Velo-AI is already working";
        }
        if (!VeloAiConfig.hasKey()) {
            return "Set the AI API key first (Velo-Ai settings)";
        }
        final String userText = text.trim();
        // Snapshot the history BEFORE adding the new user message: runTurn
        // appends the user message itself, so snapshotting after would send
        // it to the model twice.
        final ArrayList<Msg> snapshot;
        synchronized (history) {
            snapshot = new ArrayList<>(history);
            history.add(new Msg("user", userText, System.currentTimeMillis()));
        }
        saveHistory();
        working = true;
        status = "thinking...";
        notifyChanged();
        final int account = UserConfig.selectedAccount;
        final VeloAiAgent agent = new VeloAiAgent(account);
        currentAgent = agent;
        final List<File> images = imageFiles == null ? null : new ArrayList<>(imageFiles);
        new Thread(() -> {
            try {
                String reply = agent.runTurn(snapshot, userText, images, toolName -> {
                    status = "using " + toolName + "...";
                    AndroidUtilities.runOnUIThread(this::notifyChanged);
                });
                synchronized (history) {
                    history.add(new Msg("assistant", reply, System.currentTimeMillis()));
                }
                saveHistory();
                // [VELO-AI] Mirror the reply into the real Telegram chat (local-only dialog).
                try {
                    VeloAiDialog.appendLocalMessage(account, reply, false);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                working = false;
                currentAgent = null;
                status = "";
                AndroidUtilities.runOnUIThread(this::notifyChanged);
            }
        }).start();
        return null;
    }

    /** Stops the current run after the running tool finishes. */
    public void stop() {
        if (currentAgent != null) {
            currentAgent.requestStop();
            status = "stopping...";
            notifyChanged();
        }
    }

    /** Wipes the whole conversation memory. */
    public void clearHistory() {
        synchronized (history) {
            history.clear();
            historyGeneration++;
            compactCutoff = 0;
        }
        saveHistory();
        VeloAiConfig.setCompactCutoff(0);
        notifyChanged();
    }

    /**
     * Compacts the conversation: the model summarises everything not yet
     * summarised and the summary is stored as one memory note. NOTHING is
     * deleted: every message stays in the history and in the visible chat.
     * Only the compact cutoff moves forward, so the model stops re-reading
     * the summarised messages. The result (success or failure) is posted
     * into the Velo-AI chat so it is never silent. Returns an error, or
     * null if started.
     */
    public synchronized String compactHistory() {
        if (working) {
            return "Velo-AI is already working";
        }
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
            return "Nothing to compact yet";
        }
        if (!VeloAiConfig.hasKey()) {
            return "Set the AI API key first (Velo-Ai settings)";
        }
        working = true;
        compacting = true;
        status = "compacting memory...";
        notifyChanged();
        final int account = UserConfig.selectedAccount;
        final VeloAiAgent agent = new VeloAiAgent(account);
        currentAgent = agent;
        new Thread(() -> {
          try {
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
            // Save the history (with the summary) BEFORE persisting the
            // cutoff, so a process death in between cannot leave a cutoff
            // pointing past messages that have no summary.
            saveHistory();
            if (applied) {
                VeloAiConfig.setCompactCutoff(compactCutoff);
            }
            working = false;
            compacting = false;
            currentAgent = null;
            status = applied ? "memory compacted" : "compact failed";
            // Visible feedback in the chat itself: compact must never look
            // like it did nothing.
            try {
                if (applied) {
                    VeloAiDialog.appendLocalMessage(account,
                            "✅ حافظه فشرده شد (Compact). هیچ پیامی حذف نشده؛ فقط خلاصه‌اش ذخیره شد:\n\n"
                                    + summary, false);
                } else if (generation == historyGeneration) {
                    VeloAiDialog.appendLocalMessage(account,
                            "❌ Compact نشد. مدل جواب نداد یا شبکه قطع بود؛ دوباره امتحان کن. "
                                    + "هیچ پیامی حذف نشده.", false);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
          } catch (Throwable e) {
            FileLog.e(e);
            working = false;
            compacting = false;
            currentAgent = null;
          }
            AndroidUtilities.runOnUIThread(this::notifyChanged);
        }).start();
        return null;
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
