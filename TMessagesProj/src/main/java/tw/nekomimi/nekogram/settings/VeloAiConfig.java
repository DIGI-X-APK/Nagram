package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;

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
        return url;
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

    /** In-app floating bubble on/off (default ON, no permission needed). */
    public static boolean isBubbleEnabled() {
        return prefs().getBoolean("bubble_enabled", true);
    }

    public static void setBubbleEnabled(boolean enabled) {
        prefs().edit().putBoolean("bubble_enabled", enabled).apply();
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
}
