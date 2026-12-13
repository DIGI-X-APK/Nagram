package tw.nekomimi.nekogram.settings;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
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
 *
 * velo23: full vision (photos the user sends, screenshots, sticker/GIF
 * previews go to the model as image parts), transient network failures are
 * retried up to 3 times with backoff instead of killing the turn, and if
 * the endpoint/model rejects image input the turn is retried text-only and
 * the final reply says so plainly in Persian.
 */
public class VeloAiAgent {

    /** Max tool rounds per user message, so a confused model cannot loop forever. */
    private static final int MAX_ROUNDS = 12;

    /** Network attempts per model call (1 initial + retries with backoff). */
    private static final int MAX_ATTEMPTS = 3;

    public interface ProgressListener {
        /** Called on the agent thread when a tool starts. */
        void onToolCall(String toolName);
    }

    private int account;
    private volatile boolean stopRequested = false;
    /** Set when image input had to be stripped because the model rejected it. */
    private boolean visionDropped = false;

    public VeloAiAgent(int account) {
        this.account = account;
    }

    public void requestStop() {
        stopRequested = true;
    }

    /**
     * Runs one user turn: history + the new user message -> final reply text.
     * imageFiles are photos/screenshots attached to this turn (vision input).
     * Returns an error string (starting with "AI error:") when the model or
     * the network fails, so the chat page can show it like any other reply.
     */
    public String runTurn(List<VeloAiController.Msg> history, String userText,
                          List<File> imageFiles, ProgressListener progress) {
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
            String mediaNote = VeloAiMedia.mediaNote();
            if (mediaNote != null) {
                messages.put(new JSONObject()
                        .put("role", "system")
                        .put("content", mediaNote));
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
            messages.put(userMessageWithImages(userText, imageFiles));

            for (int round = 0; round < MAX_ROUNDS && !stopRequested; round++) {
                JSONObject reply = callModel(messages, true);
                if (reply == null) {
                    return "AI error: empty reply from the model.";
                }
                JSONObject message = reply.optJSONObject("message");
                if (message == null) {
                    return "AI error: bad reply from the model.";
                }
                String content = message.isNull("content")
                        ? "" : message.optString("content", "");
                JSONArray toolCalls = message.optJSONArray("tool_calls");
                if (toolCalls == null || toolCalls.length() == 0) {
                    if (content == null || content.trim().isEmpty()) {
                        return "AI error: the model answered with nothing.";
                    }
                    return withVisionNote(content.trim());
                }
                // Keep the model's message (with its tool calls) in the history.
                messages.put(message);
                for (int i = 0; i < toolCalls.length() && !stopRequested; i++) {
                    JSONObject call = toolCalls.getJSONObject(i);
                    JSONObject fn = call.optJSONObject("function");
                    if (fn == null) {
                        JSONObject errorMsg = new JSONObject();
                        errorMsg.put("role", "tool");
                        errorMsg.put("tool_call_id",
                                call.optString("id", "call_" + round + "_" + i));
                        errorMsg.put("content",
                                "{\"ok\":false,\"error\":\"bad tool call\"}");
                        messages.put(errorMsg);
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
                    if ("switch_account".equals(toolName)) {
                        // Later tools must run on the newly selected account.
                        account = org.telegram.messenger.UserConfig.selectedAccount;
                    }
                    JSONObject toolMsg = new JSONObject();
                    toolMsg.put("role", "tool");
                    toolMsg.put("tool_call_id", call.optString("id", "call_" + round + "_" + i));
                    toolMsg.put("content", result);
                    messages.put(toolMsg);
                }
                // Tools may have produced images for the model to look at
                // (sticker/GIF previews, a screenshot). Tool-role messages
                // cannot carry images on most OpenAI-compatible endpoints,
                // so they go in as one follow-up user message.
                List<File> previews = VeloAiController.getInstance().drainPendingImages();
                if (!previews.isEmpty()) {
                    messages.put(userMessageWithImages(
                            "[Images from the tool result above, in order. Look at them.]",
                            previews));
                }
            }
            return stopRequested ? "Stopped." : "AI error: too many tool steps, stopped.";
        } catch (Exception e) {
            FileLog.e(e);
            return "AI error: " + (e.getMessage() == null ? "failed" : e.getMessage());
        }
    }

    /** Backwards-compatible overload without images. */
    public String runTurn(List<VeloAiController.Msg> history, String userText,
                          ProgressListener progress) {
        return runTurn(history, userText, null, progress);
    }

    private String withVisionNote(String reply) {
        if (!visionDropped) {
            return reply;
        }
        return reply + "\n\n(توجه: مدل فعلی عکس رو قبول نکرد، برای همین بدون دیدن عکس جواب دادم. "
                + "اگه مدل بینایی‌دار انتخاب کنی، عکس‌ها رو هم می‌بینم.)";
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
                    all.append("[previous summary]\n").append(m.text).append("\n");
                } else {
                    all.append(m.role).append(": ").append(m.text).append("\n");
                }
            }
            if (all.length() == 0) {
                return null;
            }
            messages.put(new JSONObject().put("role", "user").put("content", all.toString()));
            // NO tools here: with tools attached the model may answer with a
            // tool call and empty content, which made Compact silently fail.
            JSONObject reply = callModel(messages, false);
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
        String latest = null;
        for (VeloAiController.Msg m : history) {
            if ("memory".equals(m.role)) {
                latest = m.text;
            }
        }
        return latest;
    }

    // ------------------------------------------------------------------
    // Vision helpers
    // ------------------------------------------------------------------

    /** Builds a user message; with images it becomes multimodal content parts. */
    private static JSONObject userMessageWithImages(String text, List<File> imageFiles)
            throws Exception {
        JSONObject msg = new JSONObject();
        msg.put("role", "user");
        ArrayList<String> dataUris = new ArrayList<>();
        if (imageFiles != null) {
            for (File file : imageFiles) {
                String uri = imageDataUri(file);
                if (uri != null) {
                    dataUris.add(uri);
                }
            }
        }
        if (dataUris.isEmpty()) {
            msg.put("content", text == null ? "" : text);
            return msg;
        }
        JSONArray parts = new JSONArray();
        JSONObject textPart = new JSONObject();
        textPart.put("type", "text");
        textPart.put("text", text == null ? "" : text);
        parts.put(textPart);
        for (String uri : dataUris) {
            JSONObject imagePart = new JSONObject();
            imagePart.put("type", "image_url");
            JSONObject imageUrl = new JSONObject();
            imageUrl.put("url", uri);
            imagePart.put("image_url", imageUrl);
            parts.put(imagePart);
        }
        msg.put("content", parts);
        return msg;
    }

    /**
     * Downscales an image file to at most 1024px on the long side and returns
     * a base64 JPEG data URI, or null when the file is not a readable image.
     */
    public static String imageDataUri(File file) {
        if (file == null || !file.isFile()) {
            return null;
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1024) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
            if (bitmap == null) {
                return null;
            }
            int w = bitmap.getWidth();
            int h = bitmap.getHeight();
            int max = Math.max(w, h);
            if (max > 1024) {
                float scale = 1024f / max;
                bitmap = Bitmap.createScaledBitmap(bitmap,
                        Math.max(1, Math.round(w * scale)),
                        Math.max(1, Math.round(h * scale)), true);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out);
            return "data:image/jpeg;base64,"
                    + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /** True when any message in the array carries image parts. */
    private static boolean hasImages(JSONArray messages) {
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && m.optJSONArray("content") != null) {
                return true;
            }
        }
        return false;
    }

    /** Returns a copy of the messages with image parts stripped to plain text. */
    private static JSONArray stripImages(JSONArray messages) throws Exception {
        JSONArray copy = new JSONArray();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.getJSONObject(i);
            JSONArray parts = m.optJSONArray("content");
            if (parts == null) {
                copy.put(m);
                continue;
            }
            StringBuilder text = new StringBuilder();
            for (int j = 0; j < parts.length(); j++) {
                JSONObject part = parts.optJSONObject(j);
                if (part != null && "text".equals(part.optString("type"))) {
                    if (text.length() > 0) {
                        text.append("\n");
                    }
                    text.append(part.optString("text", ""));
                }
            }
            JSONObject stripped = new JSONObject(m.toString());
            stripped.put("content", text.toString());
            copy.put(stripped);
        }
        return copy;
    }

    // ------------------------------------------------------------------
    // HTTP call with retry
    // ------------------------------------------------------------------

    /**
     * One chat-completions call. Returns the first choice object, or null.
     * Transient network failures (DNS, connect, timeout, HTTP 5xx/429) are
     * retried up to MAX_ATTEMPTS times with short backoff. If the endpoint
     * rejects image input, images are stripped and the call is retried
     * text-only (visionDropped is set so the reply can say so in Persian).
     */
    private JSONObject callModel(JSONArray messages, boolean withTools) throws Exception {
        Exception lastError = null;
        JSONArray effective = messages;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return callModelOnce(effective, withTools);
            } catch (HttpError e) {
                lastError = e;
                if (e.code == 400 && hasImages(effective) && looksLikeVisionRejection(e.body)) {
                    // Model/endpoint does not accept images: retry text-only
                    // instead of failing the whole turn.
                    visionDropped = true;
                    effective = stripImages(effective);
                    // Replace the caller's array contents so later rounds
                    // also go text-only.
                    replaceContents(messages, effective);
                    continue;
                }
                if (e.code == 429 || e.code >= 500) {
                    backoff(attempt);
                    continue;
                }
                throw e;
            } catch (java.io.IOException e) {
                // DNS ("Unable to resolve host"), connect, timeout, reset:
                // transient on mobile networks, retry with backoff.
                lastError = e;
                backoff(attempt);
            }
        }
        throw lastError != null ? lastError : new Exception("AI call failed");
    }

    private static void replaceContents(JSONArray target, JSONArray source) throws Exception {
        while (target.length() > 0) {
            target.remove(0);
        }
        for (int i = 0; i < source.length(); i++) {
            target.put(source.get(i));
        }
    }

    private static boolean looksLikeVisionRejection(String body) {
        if (body == null) {
            return true; // a 400 on a request with images: assume images
        }
        String b = body.toLowerCase(java.util.Locale.US);
        return b.contains("image") || b.contains("vision") || b.contains("multimodal")
                || b.contains("content") || b.contains("unsupported") || b.contains("invalid");
    }

    private void backoff(int attempt) {
        if (attempt >= MAX_ATTEMPTS || stopRequested) {
            return;
        }
        try {
            Thread.sleep(1000L * attempt * attempt); // 1s, then 4s
        } catch (InterruptedException ignored) {
        }
    }

    private static class HttpError extends Exception {
        final int code;
        final String body;

        HttpError(int code, String body) {
            super("AI server HTTP " + code);
            this.code = code;
            this.body = body;
        }
    }

    private JSONObject callModelOnce(JSONArray messages, boolean withTools) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", VeloAiConfig.getModel());
        body.put("messages", messages);
        if (withTools) {
            body.put("tools", VeloAiTools.toolsArray());
        }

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
            throw new HttpError(code, response.toString());
        }
        return new JSONObject(response.toString())
                .getJSONArray("choices").getJSONObject(0);
    }
}
