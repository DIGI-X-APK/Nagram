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
 * retried instead of killing the turn, and if the endpoint/model rejects
 * image input the turn is retried text-only and the final reply says so
 * plainly in Persian.
 *
 * velo24: real stop (the in-flight HTTP call is disconnected and waits are
 * interrupted), a total turn deadline, stronger network retry (5 attempts,
 * 1/2/4/8/15s backoff + jitter), and OpenCode-style context economy:
 * capped tool results, consumed images replaced by a placeholder so base64
 * is never resent, a token-budget recent window, and chunked compact.
 * Transient failures return a plain Persian message and set
 * {@link #isTurnFailed()} so the controller shows but does not persist them.
 */
public class VeloAiAgent {

    /** Max tool rounds per user message, so a confused model cannot loop forever. */
    private static final int MAX_ROUNDS = 12;

    /** Network attempts per model call for IO/DNS failures (velo24: 5). */
    private static final int MAX_ATTEMPTS = 5;

    /** Attempts for retryable HTTP errors (429/5xx); fewer than IO retries. */
    private static final int MAX_HTTP_ATTEMPTS = 3;

    /** Backoff before retry 2..5, plus up to 500ms jitter. */
    private static final long[] BACKOFF_MS = {1000, 2000, 4000, 8000, 15000};

    /** Total deadline for one turn (or one compact), checked at boundaries. */
    private static final long TURN_DEADLINE_MS = 10 * 60 * 1000L;

    /** HTTP timeouts: generous for slow models, but a dead socket ends. */
    private static final int CONNECT_TIMEOUT_MS = 30000;
    private static final int READ_TIMEOUT_MS = 120000;

    /** Tool results are capped before entering the context (head + tail). */
    private static final int TOOL_RESULT_CAP = 6000;

    /** Recent-history window budget in estimated tokens (chars/3). */
    private static final long RECENT_TOKEN_BUDGET = 8000;
    private static final int RECENT_MIN_MESSAGES = 6;

    /** Max vision images attached to one message. */
    private static final int MAX_IMAGES_PER_MESSAGE = 8;

    public interface ProgressListener {
        /** Called on the agent thread when a tool starts. */
        void onToolCall(String toolName);
    }

    private int account;
    private volatile boolean stopRequested = false;
    /** Set when image input had to be stripped because the model rejected it. */
    private boolean visionDropped = false;
    /** True when the turn ended in a transient failure (not persisted). */
    private volatile boolean turnFailed = false;
    /** In-flight HTTP call, disconnected by requestStop(). */
    private volatile HttpURLConnection currentConn;
    /** Worker thread running the turn, interrupted by requestStop(). */
    private volatile Thread workerThread;
    private volatile long deadlineMillis = 0;

    public VeloAiAgent(int account) {
        this.account = account;
    }

    /**
     * Real stop (velo24): sets the flag, disconnects the in-flight HTTP
     * call so a blocked read ends immediately, and interrupts the worker so
     * backoff sleeps and tool latches wake up. Safe from any thread.
     */
    public void requestStop() {
        stopRequested = true;
        HttpURLConnection conn = currentConn;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
        Thread thread = workerThread;
        if (thread != null) {
            thread.interrupt();
        }
    }

    public boolean isStopRequested() {
        return stopRequested;
    }

    /** True when the last turn failed transiently (error shown, not stored). */
    public boolean isTurnFailed() {
        return turnFailed;
    }

    private static class StoppedException extends Exception {
    }

    private static class DeadlineException extends Exception {
    }

    /** Throws when the user stopped the turn or the deadline passed. */
    private void checkAlive() throws StoppedException, DeadlineException {
        if (stopRequested) {
            throw new StoppedException();
        }
        if (deadlineMillis > 0 && System.currentTimeMillis() > deadlineMillis) {
            throw new DeadlineException();
        }
    }

    private String stoppedReply() {
        turnFailed = true;
        return "⏹ متوقف شد. اگه خواستی ادامه بدم، دوباره بگو.";
    }

    private String deadlineReply() {
        turnFailed = true;
        return "⏱ این کار خیلی طول کشید (بیش از ۱۰ دقیقه) و متوقفش کردم. "
                + "اگه بخشی از کار انجام شده باشه، توی پیام‌های قبلی مشخصه؛ "
                + "دوباره بگو تا ادامه بدم.";
    }

    /**
     * Runs one user turn: history + the new user message -> final reply text.
     * imageFiles are photos/screenshots attached to this turn (vision input).
     * On failure returns a plain Persian message and sets
     * {@link #isTurnFailed()} (shown in chat, not persisted to history).
     */
    public String runTurn(List<VeloAiController.Msg> history, String userText,
                          List<File> imageFiles, ProgressListener progress) {
        workerThread = Thread.currentThread();
        deadlineMillis = System.currentTimeMillis() + TURN_DEADLINE_MS;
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
            // Token-budget window (velo24) instead of a fixed uncapped 20:
            // walk from the newest message until ~8k estimated tokens,
            // always keeping at least the last few messages. Individual
            // history messages are capped so one huge message is not resent
            // in full every round.
            int start = recent.size();
            long budget = RECENT_TOKEN_BUDGET;
            while (start > 0) {
                VeloAiController.Msg m = recent.get(start - 1);
                long cost = (m.text == null ? 0 : m.text.length()) / 3 + 4;
                if (recent.size() - (start - 1) > RECENT_MIN_MESSAGES
                        && cost > budget) {
                    break;
                }
                budget -= cost;
                start--;
            }
            for (int i = start; i < recent.size(); i++) {
                VeloAiController.Msg m = recent.get(i);
                messages.put(new JSONObject()
                        .put("role", m.role)
                        .put("content", capText(m.text, 4000)));
            }
            messages.put(userMessageWithImages(userText, imageFiles, 1024));

            // One extra final round without tools (velo24): images queued
            // by tools in the last tool round still reach the model, and a
            // turn that hits the round cap ends with a summary, not an error.
            for (int round = 0; round <= MAX_ROUNDS; round++) {
                checkAlive();
                JSONObject reply = callModel(messages, round < MAX_ROUNDS);
                if (reply == null) {
                    turnFailed = true;
                    return "❌ مدل جواب خالی داد. دوباره امتحان کن.";
                }
                JSONObject message = reply.optJSONObject("message");
                if (message == null) {
                    turnFailed = true;
                    return "❌ جواب مدل خراب بود. دوباره امتحان کن.";
                }
                String content = message.isNull("content")
                        ? "" : message.optString("content", "");
                JSONArray toolCalls = message.optJSONArray("tool_calls");
                if (round == MAX_ROUNDS && toolCalls != null
                        && toolCalls.length() > 0) {
                    // Final round is sent WITHOUT tools; an endpoint that
                    // still returns tool_calls here must not get them
                    // executed past the round cap. End with whatever
                    // summary text came with them, else a failure note.
                    if (content != null && !content.trim().isEmpty()) {
                        return withVisionNote(content.trim()
                                + "\n\n(به سقف مراحل رسیدم و درخواست ابزار "
                                + "بیشتری اجرا نشد؛ اگه خواستی ادامه بدم، "
                                + "دوباره بگو.)");
                    }
                    turnFailed = true;
                    return "❌ کار خیلی طولانی شد (مراحل زیادی لازم داشت) و "
                            + "متوقفش کردم. دوباره بگو تا از همین‌جا ادامه بدم.";
                }
                if (toolCalls == null || toolCalls.length() == 0) {
                    if (content == null || content.trim().isEmpty()) {
                        turnFailed = true;
                        return "❌ مدل هیچ جوابی نداد. دوباره امتحان کن.";
                    }
                    return withVisionNote(content.trim());
                }
                // The model has now seen any images in the context; replace
                // them with a placeholder so base64 is not resent each round.
                replaceImagesWithPlaceholder(messages);
                // Keep the model's message (with its tool calls) in the history.
                messages.put(message);
                for (int i = 0; i < toolCalls.length(); i++) {
                    checkAlive();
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
                    toolMsg.put("content", capToolResult(result));
                    messages.put(toolMsg);
                }
                // Tools may have produced images for the model to look at
                // (sticker/GIF previews, a screenshot). Tool-role messages
                // cannot carry images on most OpenAI-compatible endpoints,
                // so they go in as one follow-up user message.
                List<VeloAiController.PendingImage> previews =
                        VeloAiController.getInstance().drainPendingImagesLabeled();
                if (!previews.isEmpty()) {
                    // Tool previews are downscaled harder (512px): enough to
                    // recognise a sticker/GIF/screen, far cheaper to send.
                    // Each image is interleaved with its label (media_id).
                    messages.put(toolImagesMessage(previews, 512));
                }
            }
            turnFailed = true;
            return "❌ کار خیلی طولانی شد (مراحل زیادی لازم داشت) و متوقفش کردم. "
                    + "دوباره بگو تا از همین‌جا ادامه بدم.";
        } catch (StoppedException e) {
            return stoppedReply();
        } catch (DeadlineException e) {
            return deadlineReply();
        } catch (HttpError e) {
            FileLog.e(e);
            turnFailed = true;
            return "❌ سرور هوش مصنوعی خطا داد (HTTP " + e.code + "). "
                    + "کلید، مدل یا آدرس سرور را در تنظیمات Velo-AI چک کن.";
        } catch (java.io.IOException e) {
            // Final network failure after all retries: plain Persian, no
            // raw exception text, and not persisted to history.
            FileLog.e(e);
            turnFailed = true;
            return "❌ شبکه قطع شد و به سرور هوش مصنوعی نرسیدم. "
                    + "اینترنت را چک کن و دوباره بگو.";
        } catch (Exception e) {
            FileLog.e(e);
            if (stopRequested) {
                return stoppedReply();
            }
            turnFailed = true;
            return "❌ یه خطای داخلی پیش اومد. دوباره امتحان کن.";
        } finally {
            workerThread = null;
            currentConn = null;
            // Clear a stop-interrupt so the pooled/next job is unaffected.
            Thread.interrupted();
        }
    }

    /** Caps a tool result for the context: head + tail + truncation note. */
    static String capToolResult(String result) {
        return capText(result, TOOL_RESULT_CAP);
    }

    static String capText(String text, int cap) {
        if (text == null) {
            return "";
        }
        if (text.length() <= cap) {
            return text;
        }
        int head = cap * 2 / 3;
        int tail = cap - head;
        return text.substring(0, head)
                + "\n…[truncated " + (text.length() - cap) + " chars]…\n"
                + text.substring(text.length() - tail);
    }

    /**
     * Replaces image parts in the in-turn messages with a text placeholder
     * after the model has seen them, so base64 payloads are sent once.
     */
    private static void replaceImagesWithPlaceholder(JSONArray messages) {
        try {
            for (int i = 0; i < messages.length(); i++) {
                JSONObject m = messages.optJSONObject(i);
                if (m == null) {
                    continue;
                }
                JSONArray parts = m.optJSONArray("content");
                if (parts == null) {
                    continue;
                }
                boolean hasImage = false;
                StringBuilder text = new StringBuilder();
                for (int j = 0; j < parts.length(); j++) {
                    JSONObject part = parts.optJSONObject(j);
                    if (part == null) {
                        continue;
                    }
                    if ("image_url".equals(part.optString("type"))) {
                        hasImage = true;
                    } else if ("text".equals(part.optString("type"))) {
                        if (text.length() > 0) {
                            text.append("\n");
                        }
                        text.append(part.optString("text", ""));
                    }
                }
                if (hasImage) {
                    if (text.length() > 0) {
                        text.append("\n");
                    }
                    text.append("[image seen]");
                    m.put("content", text.toString());
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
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

    /**
     * Summary used by Compact. Returns null on failure/stop. velo24:
     * chunked — a long history is summarised in ~12k-char chunks and the
     * chunk summaries are merged in one final call, instead of one huge
     * request. Output is capped. Nothing is deleted anywhere; this only
     * produces the memory note text.
     */
    public String summarise(List<VeloAiController.Msg> history) {
        workerThread = Thread.currentThread();
        deadlineMillis = System.currentTimeMillis() + TURN_DEADLINE_MS;
        try {
            ArrayList<String> chunks = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            for (VeloAiController.Msg m : history) {
                String line = "memory".equals(m.role)
                        ? "[previous summary]\n" + capText(m.text, 4000) + "\n"
                        : m.role + ": " + capText(m.text, 3000) + "\n";
                if (current.length() > 0 && current.length() + line.length() > 12000) {
                    chunks.add(current.toString());
                    current = new StringBuilder();
                }
                current.append(line);
            }
            if (current.length() > 0) {
                chunks.add(current.toString());
            }
            if (chunks.isEmpty()) {
                return null;
            }
            ArrayList<String> summaries = new ArrayList<>();
            for (String chunk : chunks) {
                checkAlive();
                String summary = summariseOnce(chunk);
                if (summary == null || summary.isEmpty()) {
                    return null;
                }
                summaries.add(summary);
            }
            String result;
            if (summaries.size() == 1) {
                result = summaries.get(0);
            } else {
                StringBuilder merged = new StringBuilder();
                for (int i = 0; i < summaries.size(); i++) {
                    merged.append("[part ").append(i + 1).append(" summary]\n")
                            .append(summaries.get(i)).append("\n");
                }
                checkAlive();
                result = summariseOnce("Merge these partial summaries of one "
                        + "conversation into ONE summary with the same structure:\n"
                        + merged);
                if (result == null || result.isEmpty()) {
                    // Merging failed: keep the parts, still bounded.
                    result = merged.toString();
                }
            }
            return capText(result.trim(), 4000);
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        } finally {
            workerThread = null;
            currentConn = null;
            Thread.interrupted();
        }
    }

    private String summariseOnce(String text) throws Exception {
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject()
                .put("role", "system")
                .put("content", VeloAiSystemPrompt.COMPACT_PROMPT));
        messages.put(new JSONObject().put("role", "user").put("content", text));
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
    private static JSONObject userMessageWithImages(String text, List<File> imageFiles,
                                                    int maxDim)
            throws Exception {
        JSONObject msg = new JSONObject();
        msg.put("role", "user");
        JSONArray parts = new JSONArray();
        JSONObject textPart = new JSONObject();
        textPart.put("type", "text");
        textPart.put("text", text == null ? "" : text);
        parts.put(textPart);
        int images = 0;
        if (imageFiles != null) {
            for (File file : imageFiles) {
                if (images >= MAX_IMAGES_PER_MESSAGE) {
                    JSONObject note = new JSONObject();
                    note.put("type", "text");
                    note.put("text", "[more images were attached but not shown]");
                    parts.put(note);
                    break;
                }
                String uri = imageDataUri(file, maxDim);
                if (uri == null) {
                    // Never silently drop an image (velo24).
                    JSONObject note = new JSONObject();
                    note.put("type", "text");
                    note.put("text", "[an attached image could not be read]");
                    parts.put(note);
                    continue;
                }
                images++;
                JSONObject imagePart = new JSONObject();
                imagePart.put("type", "image_url");
                JSONObject imageUrl = new JSONObject();
                imageUrl.put("url", uri);
                imagePart.put("image_url", imageUrl);
                parts.put(imagePart);
            }
        }
        if (images == 0 && parts.length() == 1) {
            msg.put("content", text == null ? "" : text);
            return msg;
        }
        msg.put("content", parts);
        return msg;
    }

    /**
     * Builds the follow-up user message carrying tool images, interleaving
     * a text label (media_id) before each image so the model cannot mix up
     * which preview is which. Unreadable images become an explicit text
     * placeholder instead of being silently dropped. Up to 24 previews
     * (the sticker/GIF list cap) are shown.
     */
    private static JSONObject toolImagesMessage(
            List<VeloAiController.PendingImage> previews, int maxDim)
            throws Exception {
        JSONObject msg = new JSONObject();
        msg.put("role", "user");
        JSONArray parts = new JSONArray();
        JSONObject intro = new JSONObject();
        intro.put("type", "text");
        intro.put("text", "[Images from the tool result above. "
                + "Each image is labelled. Look at them.]");
        parts.put(intro);
        int shown = 0;
        for (VeloAiController.PendingImage preview : previews) {
            String label = preview.label == null ? "image" : preview.label;
            if (shown >= 24) {
                JSONObject note = new JSONObject();
                note.put("type", "text");
                note.put("text", "[" + label + ": preview not shown, too many images]");
                parts.put(note);
                continue;
            }
            String uri = imageDataUri(preview.file, maxDim);
            JSONObject labelPart = new JSONObject();
            labelPart.put("type", "text");
            labelPart.put("text", uri == null
                    ? "[" + label + ": preview unavailable]"
                    : "[" + label + "]");
            parts.put(labelPart);
            if (uri != null) {
                shown++;
                JSONObject imagePart = new JSONObject();
                imagePart.put("type", "image_url");
                JSONObject imageUrl = new JSONObject();
                imageUrl.put("url", uri);
                imagePart.put("image_url", imageUrl);
                parts.put(imagePart);
            }
        }
        msg.put("content", parts);
        return msg;
    }

    /** Downscales to at most 1024px; see {@link #imageDataUri(File, int)}. */
    public static String imageDataUri(File file) {
        return imageDataUri(file, 1024);
    }

    /**
     * Downscales an image file to at most {@code maxDim}px on the long side
     * and returns a base64 JPEG data URI, or null when the file is not a
     * readable image.
     */
    public static String imageDataUri(File file, int maxDim) {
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
            while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) {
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
            if (max > maxDim) {
                float scale = (float) maxDim / max;
                bitmap = Bitmap.createScaledBitmap(bitmap,
                        Math.max(1, Math.round(w * scale)),
                        Math.max(1, Math.round(h * scale)), true);
            }
            // JPEG has no transparency: composite onto mid-gray so
            // transparent stickers do not render black/blank (velo24).
            Bitmap flat = Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(),
                    Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(flat);
            canvas.drawColor(0xFF808080);
            canvas.drawBitmap(bitmap, 0, 0, null);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            flat.compress(Bitmap.CompressFormat.JPEG, 82, out);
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
     * Transient network failures (DNS, connect, timeout) are retried up to
     * MAX_ATTEMPTS times with 1/2/4/8/15s backoff + jitter (HTTP 429/5xx
     * fewer times); stop and the turn deadline abort retries immediately.
     * If the endpoint
     * rejects image input, images are stripped and the call is retried
     * text-only (visionDropped is set so the reply can say so in Persian).
     */
    private JSONObject callModel(JSONArray messages, boolean withTools) throws Exception {
        Exception lastError = null;
        JSONArray effective = messages;
        int ioAttempts = 0;
        int httpAttempts = 0;
        boolean visionRetried = false;
        while (true) {
            checkAlive();
            try {
                return callModelOnce(effective, withTools);
            } catch (HttpError e) {
                lastError = e;
                if (stopRequested) {
                    throw new StoppedException();
                }
                if (!visionRetried && e.code == 400 && hasImages(effective)
                        && looksLikeVisionRejection(e.body)) {
                    // Model/endpoint does not accept images: retry text-only
                    // instead of failing the whole turn. Does not consume a
                    // network attempt.
                    visionRetried = true;
                    visionDropped = true;
                    effective = stripImages(effective);
                    // Replace the caller's array contents so later rounds
                    // also go text-only.
                    replaceContents(messages, effective);
                    continue;
                }
                if ((e.code == 429 || e.code >= 500)
                        && ++httpAttempts < MAX_HTTP_ATTEMPTS) {
                    backoff(httpAttempts);
                    continue;
                }
                throw e;
            } catch (java.io.IOException e) {
                // DNS ("Unable to resolve host"), connect, timeout, reset:
                // transient on mobile networks, retry with backoff. A stop
                // disconnect also lands here and must not be retried.
                if (stopRequested) {
                    throw new StoppedException();
                }
                lastError = e;
                if (++ioAttempts >= MAX_ATTEMPTS) {
                    throw e;
                }
                backoff(ioAttempts);
            }
        }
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

    /**
     * Backoff between retries: 1/2/4/8/15s + jitter, honouring stop and the
     * turn deadline (never sleeps past the deadline).
     */
    private void backoff(int attempt) throws StoppedException, DeadlineException {
        checkAlive();
        long base = BACKOFF_MS[Math.min(attempt - 1, BACKOFF_MS.length - 1)];
        long jitter = (long) (Math.random() * 500);
        long sleep = base + jitter;
        if (deadlineMillis > 0) {
            sleep = Math.min(sleep, Math.max(0, deadlineMillis - System.currentTimeMillis()));
        }
        if (sleep <= 0) {
            checkAlive();
            return;
        }
        try {
            Thread.sleep(sleep);
        } catch (InterruptedException e) {
            if (stopRequested) {
                throw new StoppedException();
            }
        }
        checkAlive();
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
        currentConn = conn;
        try {
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + VeloAiConfig.getApiKey());
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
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
        } finally {
            if (currentConn == conn) {
                currentConn = null;
            }
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }
}
