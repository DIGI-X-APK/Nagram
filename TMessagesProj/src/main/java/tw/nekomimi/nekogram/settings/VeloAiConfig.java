package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;

import java.security.SecureRandom;

/**
 * Velo-AI settings: the AI provider the assistant talks to.
 * The API key is entered by the user in the app and stored in app-private
 * preferences only; it is never hardcoded and never leaves the device
 * except as the Authorization header of the user's own API calls.
 */
public class VeloAiConfig {

    public static final String PREFS_NAME = "velo_ai";
    public static final String DEFAULT_BASE_URL = "https://api.sabz.loc.cc:9090/v1";
    public static final String DEFAULT_MODEL = "velo/river/deepseek-ai/DeepSeek-V4.1-Flash-1017";

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static String getBaseUrl() {
        String url = prefs().getString("base_url", DEFAULT_BASE_URL);
        if (url == null || url.trim().isEmpty()) {
            return DEFAULT_BASE_URL;
        }
        url = url.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url.isEmpty() ? DEFAULT_BASE_URL : url;
    }

    public static void setBaseUrl(String url) {
        prefs().edit().putString("base_url", url == null ? "" : url.trim()).apply();
    }

    public static String getApiKey() {
        String key = prefs().getString("api_key", "");
        return key == null ? "" : key.trim();
    }

    public static void setApiKey(String key) {
        prefs().edit().putString("api_key", key == null ? "" : key.trim()).apply();
    }

    public static boolean hasKey() {
        return !getApiKey().isEmpty();
    }

    public static String getModel() {
        String model = prefs().getString("model", DEFAULT_MODEL);
        if (model == null || model.trim().isEmpty()) {
            return DEFAULT_MODEL;
        }
        return model.trim();
    }

    public static void setModel(String model) {
        prefs().edit().putString("model", model == null ? "" : model.trim()).apply();
    }

    /**
     * Master Velo-AI switch (velo27, web panel): when OFF the agent is
     * completely gone from the app UI — no bubble, no settings entry, and
     * sending into the local Velo-AI chat just answers that it is off.
     * Turned back on from the web settings panel. Default ON.
     */
    public static boolean isVeloAiEnabled() {
        return prefs().getBoolean("velo_ai_enabled", true);
    }

    public static void setVeloAiEnabled(boolean enabled) {
        prefs().edit().putBoolean("velo_ai_enabled", enabled).apply();
    }

    /** In-app floating bubble on/off (default ON, no permission needed). */
    public static boolean isBubbleEnabled() {
        return prefs().getBoolean("bubble_enabled", true);
    }

    public static void setBubbleEnabled(boolean enabled) {
        prefs().edit().putBoolean("bubble_enabled", enabled).apply();
    }

    /**
     * Show the agent's work on screen (velo24): when ON, tools that open a
     * chat navigate visibly (popup dismissed, chat presented) so the user
     * sees what the agent is doing and screenshots show the right screen.
     * When OFF, navigation helpers are no-ops and the agent works in the
     * background. Default ON.
     */
    public static boolean isShowAgentWork() {
        return prefs().getBoolean("show_agent_work", true);
    }

    public static void setShowAgentWork(boolean show) {
        prefs().edit().putBoolean("show_agent_work", show).apply();
    }

    /** Which screen edge the in-app bubble snapped to. */
    public static boolean isBubbleOnRightEdge() {
        return prefs().getBoolean("bubble_right_edge", true);
    }

    public static void setBubbleOnRightEdge(boolean rightEdge) {
        prefs().edit().putBoolean("bubble_right_edge", rightEdge).apply();
    }

    /** Bubble height as a fraction (0..1) of the available frame height,
     *  so it survives rotation and different screen sizes. */
    public static float getBubbleYFraction() {
        float fraction = prefs().getFloat("bubble_y_fraction", 0.55f);
        return Math.max(0f, Math.min(1f, fraction));
    }

    public static void setBubbleYFraction(float fraction) {
        prefs().edit().putFloat("bubble_y_fraction",
                Math.max(0f, Math.min(1f, fraction))).apply();
    }

    /**
     * Compact cutoff: how many of the oldest history entries are already
     * covered by a compact summary. Compact never deletes messages — it only
     * moves this cutoff forward, so the model stops re-reading old messages
     * while the full history stays stored.
     */
    public static int getCompactCutoff() {
        return Math.max(0, prefs().getInt("compact_cutoff", 0));
    }

    public static void setCompactCutoff(int cutoff) {
        prefs().edit().putInt("compact_cutoff", Math.max(0, cutoff)).apply();
    }

    /**
     * Last real chat the user was in (dialog id + title + type + account).
     * Persisted so "this chat" still resolves when Velo-AI is opened from
     * the chat list or after a restart, instead of failing with
     * "no chat is currently open".
     */
    public static void setLastChat(long dialogId, String title, String type, int account) {
        prefs().edit()
                .putLong("last_chat_id", dialogId)
                .putString("last_chat_title", title == null ? "" : title)
                .putString("last_chat_type", type == null ? "" : type)
                .putInt("last_chat_account", account)
                .apply();
    }

    public static long getLastChatId() {
        return prefs().getLong("last_chat_id", 0);
    }

    public static String getLastChatTitle() {
        String title = prefs().getString("last_chat_title", "");
        return title == null ? "" : title;
    }

    public static String getLastChatType() {
        String type = prefs().getString("last_chat_type", "");
        return type == null ? "" : type;
    }

    public static int getLastChatAccount() {
        return prefs().getInt("last_chat_account", -1);
    }

    // ------------------------------------------------------------------
    // MCP server (velo26): LAN JSON-RPC server on 0.0.0.0:9010, OFF by
    // default. The token is generated on the phone and stored only in
    // app-private preferences; it is never hardcoded or committed.
    // ------------------------------------------------------------------

    public static final int MCP_PORT = BuildConfig.VELO_MCP_PORT; // main 9010, clones 9012..9016

    /** MCP server on/off (default OFF; the user turns it on in settings). */
    public static boolean isMcpEnabled() {
        return prefs().getBoolean("mcp_enabled", false);
    }

    public static void setMcpEnabled(boolean enabled) {
        prefs().edit().putBoolean("mcp_enabled", enabled).apply();
    }

    /** The MCP bearer token, generated on first use. Empty never happens. */
    public static String getMcpToken() {
        String token = prefs().getString("mcp_token", "");
        if (token == null || token.trim().isEmpty()) {
            token = generateMcpToken();
            prefs().edit().putString("mcp_token", token).apply();
        }
        return token.trim();
    }

    /** Generates and stores a fresh MCP token; the old one stops working. */
    public static String regenerateMcpToken() {
        String token = generateMcpToken();
        prefs().edit().putString("mcp_token", token).apply();
        return token;
    }

    private static String generateMcpToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
