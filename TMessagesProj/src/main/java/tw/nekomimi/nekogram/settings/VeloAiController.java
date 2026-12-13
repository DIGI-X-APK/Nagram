package tw.nekomimi.nekogram.settings;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;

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
    private static final int MAX_STORED_MESSAGES = 200;

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ArrayList<Msg> history = new ArrayList<>();

    private volatile boolean working = false;
    private volatile boolean compacting = false;
    private volatile String status = "";
    private VeloAiAgent currentAgent;

    private VeloAiController() {
        loadHistory();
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

    /** Sends a user message to the agent. Returns an error, or null if started. */
    public synchronized String sendUserMessage(String text) {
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
            trimHistory();
        }
        saveHistory();
        working = true;
        status = "thinking...";
        notifyChanged();
        final int account = UserConfig.selectedAccount;
        final VeloAiAgent agent = new VeloAiAgent(account);
        currentAgent = agent;
        new Thread(() -> {
            String reply = agent.runTurn(snapshot, userText, toolName -> {
                status = "using " + toolName + "...";
                AndroidUtilities.runOnUIThread(this::notifyChanged);
            });
            synchronized (history) {
                history.add(new Msg("assistant", reply, System.currentTimeMillis()));
                trimHistory();
            }
            saveHistory();
            // [VELO-AI] Mirror the reply into the real Telegram chat (local-only dialog).
            try {
                VeloAiDialog.appendLocalMessage(account, reply, false);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            working = false;
            currentAgent = null;
            status = "";
            AndroidUtilities.runOnUIThread(this::notifyChanged);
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
        }
        saveHistory();
        notifyChanged();
    }

    /**
     * Compacts the conversation: the model summarises everything so far, the
     * history is replaced by that summary (one memory note) plus the last
     * few messages. Returns an error, or null if started.
     */
    public synchronized String compactHistory() {
        if (working) {
            return "Velo-AI is already working";
        }
        synchronized (history) {
            if (history.size() < 6) {
                return "Nothing to compact yet";
            }
        }
        if (!VeloAiConfig.hasKey()) {
            return "Set the AI API key first (Velo-Ai settings)";
        }
        working = true;
        compacting = true;
        status = "compacting memory...";
        notifyChanged();
        final ArrayList<Msg> snapshot;
        synchronized (history) {
            snapshot = new ArrayList<>(history);
        }
        new Thread(() -> {
            String summary = new VeloAiAgent(UserConfig.selectedAccount).summarise(snapshot);
            synchronized (history) {
                if (summary != null && !summary.isEmpty()) {
                    ArrayList<Msg> keep = new ArrayList<>();
                    int keepFrom = Math.max(0, snapshot.size() - 4);
                    for (int i = keepFrom; i < snapshot.size(); i++) {
                        keep.add(snapshot.get(i));
                    }
                    history.clear();
                    history.add(new Msg("memory", summary, System.currentTimeMillis()));
                    history.addAll(keep);
                }
            }
            saveHistory();
            working = false;
            compacting = false;
            status = summary == null ? "compact failed" : "memory compacted";
            AndroidUtilities.runOnUIThread(this::notifyChanged);
        }).start();
        return null;
    }

    private void trimHistory() {
        while (history.size() > MAX_STORED_MESSAGES) {
            history.remove(0);
        }
    }

    private File historyFile() {
        return new File(ApplicationLoader.applicationContext.getFilesDir(), HISTORY_FILE);
    }

    private void saveHistory() {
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
