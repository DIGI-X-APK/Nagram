package tw.nekomimi.nekogram.settings;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Velo-AI engine: one OpenAI-compatible /chat/completions call, with a
 * function-calling loop. The model may call Telegram tools (see
 * {@link VeloAiTools}); each tool result is fed back to the model until it
 * answers with plain text. Runs on a background thread; never touches the
 * UI directly.
 */
public class VeloAiAgent {

    /** Max tool rounds per user message, so a confused model cannot loop forever. */
    private static final int MAX_ROUNDS = 10;

    public interface ProgressListener {
        /** Called on the agent thread when a tool starts. */
        void onToolCall(String toolName);
    }

    private final int account;
    private volatile boolean stopRequested = false;

    public VeloAiAgent(int account) {
        this.account = account;
    }

    public void requestStop() {
        stopRequested = true;
    }

    /**
     * Runs one user turn: history + the new user message -> final reply text.
     * Returns an error string (starting with "AI error:") when the model or
     * the network fails, so the chat page can show it like any other reply.
     */
    public String runTurn(List<VeloAiController.Msg> history, String userText,
                          ProgressListener progress) {
        try {
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject()
                    .put("role", "system")
                    .put("content", VeloAiSystemPrompt.SYSTEM_PROMPT));
            String currentChatNote = VeloAiController.getInstance().getCurrentChatNote();
            if (currentChatNote != null) {
                messages.put(new JSONObject()
                        .put("role", "system")
                        .put("content", "Current chat:\n" + currentChatNote));
            }
            String memory = memoryNote(history);
            if (memory != null) {
                messages.put(new JSONObject()
                        .put("role", "system")
                        .put("content", "Conversation memory (older chat, already summarised):\n" + memory));
            }
            // Only messages after the compact cutoff are sent raw: older ones
            // are covered by the memory note above, but they are NOT deleted
            // from the stored history.
            int cutoff = VeloAiController.getInstance().getCompactCutoff();
            ArrayList<VeloAiController.Msg> recent = new ArrayList<>();
            for (int i = 0; i < history.size(); i++) {
                VeloAiController.Msg m = history.get(i);
                if ("memory".equals(m.role) || i < cutoff) {
                    continue;
                }
                recent.add(m);
            }
            int start = Math.max(0, recent.size() - 20);
            for (int i = start; i < recent.size(); i++) {
                VeloAiController.Msg m = recent.get(i);
                messages.put(new JSONObject()
                        .put("role", m.role)
                        .put("content", m.text));
            }
            messages.put(new JSONObject().put("role", "user").put("content", userText));

            for (int round = 0; round < MAX_ROUNDS && !stopRequested; round++) {
                JSONObject reply = callModel(messages);
                if (reply == null) {
                    return "AI error: empty reply from the model.";
                }
                JSONObject message = reply.optJSONObject("message");
                if (message == null) {
                    return "AI error: bad reply from the model.";
                }
                String content = message.optString("content", "");
                JSONArray toolCalls = message.optJSONArray("tool_calls");
                if (toolCalls == null || toolCalls.length() == 0) {
                    if (content == null || content.trim().isEmpty()) {
                        return "AI error: the model answered with nothing.";
                    }
                    return content.trim();
                }
                // Keep the model's message (with its tool calls) in the history.
                messages.put(message);
                for (int i = 0; i < toolCalls.length() && !stopRequested; i++) {
                    JSONObject call = toolCalls.getJSONObject(i);
                    JSONObject fn = call.optJSONObject("function");
                    if (fn == null) {
                        continue;
                    }
                    String toolName = fn.optString("name", "");
                    String rawArgs = fn.optString("arguments", "{}");
                    if (progress != null) {
                        progress.onToolCall(toolName);
                    }
                    JSONObject toolArgs;
                    try {
                        toolArgs = new JSONObject(rawArgs);
                    } catch (Exception e) {
                        toolArgs = new JSONObject();
                    }
                    String result = VeloAiTools.execute(toolName, toolArgs, account);
                    JSONObject toolMsg = new JSONObject();
                    toolMsg.put("role", "tool");
                    toolMsg.put("tool_call_id", call.optString("id", "call_" + round + "_" + i));
                    toolMsg.put("content", result);
                    messages.put(toolMsg);
                }
            }
            return stopRequested ? "Stopped." : "AI error: too many tool steps, stopped.";
        } catch (Exception e) {
            FileLog.e(e);
            return "AI error: " + (e.getMessage() == null ? "failed" : e.getMessage());
        }
    }

    /** One-shot summary used by Compact. Returns null on failure. */
    public String summarise(List<VeloAiController.Msg> history) {
        try {
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject()
                    .put("role", "system")
                    .put("content", VeloAiSystemPrompt.COMPACT_PROMPT));
            StringBuilder all = new StringBuilder();
            for (VeloAiController.Msg m : history) {
                if ("memory".equals(m.role)) {
                    continue;
                }
                all.append(m.role).append(": ").append(m.text).append("\n");
            }
            messages.put(new JSONObject().put("role", "user").put("content", all.toString()));
            JSONObject reply = callModel(messages);
            if (reply == null) {
                return null;
            }
            JSONObject message = reply.optJSONObject("message");
            if (message == null) {
                return null;
            }
            String content = message.optString("content", "").trim();
            return content.isEmpty() ? null : content;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    private static String memoryNote(List<VeloAiController.Msg> history) {
        StringBuilder sb = new StringBuilder();
        for (VeloAiController.Msg m : history) {
            if ("memory".equals(m.role)) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append(m.text);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** One raw chat-completions call. Returns the first choice object, or null. */
    private JSONObject callModel(JSONArray messages) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", VeloAiConfig.getModel());
        body.put("messages", messages);
        body.put("tools", VeloAiTools.toolsArray());

        HttpURLConnection conn = (HttpURLConnection)
                new URL(VeloAiConfig.getBaseUrl() + "/chat/completions").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(180000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + VeloAiConfig.getApiKey());
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder response = new StringBuilder();
        if (stream != null) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    response.append(line);
                }
            }
        }
        if (code < 200 || code >= 300) {
            throw new Exception("AI server HTTP " + code);
        }
        return new JSONObject(response.toString())
                .getJSONArray("choices").getJSONObject(0);
    }
}
