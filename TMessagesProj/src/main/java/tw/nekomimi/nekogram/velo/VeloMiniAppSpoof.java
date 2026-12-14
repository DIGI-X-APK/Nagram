package tw.nekomimi.nekogram.velo;

import android.content.Context;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewDatabase;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * VELO: per-open fingerprint for Telegram mini apps.
 * Every mini app open gets a fresh, coherent device profile, a timezone that matches the
 * egress IP (so geo checks agree with the network), and no persisted storage between opens.
 */
public class VeloMiniAppSpoof {

    public interface Callback {
        void run(String timezone);
    }

    public static final class Profile {
        public String userAgent;
        public String timezone;
        public String language;
        public String[] languages;
        public int screenW;
        public int screenH;
        public float dpr;
        public int cores;
        public int memory;
        public int chromeMajor;
        public String androidVersion;
        public String gpuVendor;
        public String gpuRenderer;
        public int seed;
        public String script;
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private static volatile String cachedTimezone;
    private static volatile long cachedTimezoneAt;
    private static final long TIMEZONE_TTL = 60_000L;

    private static final class Device {
        final String manufacturer;
        final String model;
        final String androidVersion;
        final int sdk;
        final int chrome;
        final int screenW;
        final int screenH;
        final float dpr;
        final int cores;
        final int memory;
        final String gpuVendor;
        final String gpuRenderer;

        Device(String manufacturer, String model, String androidVersion, int sdk, int chrome,
               int screenW, int screenH, float dpr, int cores, int memory,
               String gpuVendor, String gpuRenderer) {
            this.manufacturer = manufacturer;
            this.model = model;
            this.androidVersion = androidVersion;
            this.sdk = sdk;
            this.chrome = chrome;
            this.screenW = screenW;
            this.screenH = screenH;
            this.dpr = dpr;
            this.cores = cores;
            this.memory = memory;
            this.gpuVendor = gpuVendor;
            this.gpuRenderer = gpuRenderer;
        }
    }

    private static final Device[] DEVICES = new Device[]{
            new Device("Samsung", "SM-S928B", "14", 34, 143, 412, 915, 3.5f, 8, 8, "Qualcomm", "Adreno (TM) 750"),
            new Device("Google", "GC3VE", "15", 35, 144, 412, 892, 2.625f, 8, 8, "ARM", "Mali-G715"),
            new Device("Xiaomi", "23127PN0CG", "14", 34, 142, 393, 873, 2.75f, 8, 8, "Qualcomm", "Adreno (TM) 750"),
            new Device("OnePlus", "PJD110", "14", 34, 143, 412, 919, 3.0f, 8, 8, "Qualcomm", "Adreno (TM) 750"),
            new Device("samsung", "SM-A546B", "14", 34, 141, 384, 854, 2.75f, 8, 8, "ARM", "Mali-G68"),
            new Device("Google", "GWKK3", "15", 35, 144, 412, 892, 2.625f, 8, 8, "ARM", "Mali-G710"),
            new Device("Xiaomi", "2312DRA50G", "14", 34, 142, 393, 873, 2.75f, 8, 8, "Qualcomm", "Adreno (TM) 710"),
            new Device("motorola", "XT2405-1", "15", 35, 143, 412, 919, 3.0f, 8, 8, "Qualcomm", "Adreno (TM) 710"),
            new Device("OPPO", "CPH2599", "14", 34, 141, 360, 800, 2.75f, 8, 8, "ARM", "Mali-G57"),
            new Device("vivo", "V2318", "14", 34, 142, 393, 873, 2.75f, 8, 8, "Qualcomm", "Adreno (TM) 710"),
            new Device("realme", "RMX3840", "14", 34, 141, 360, 800, 2.5f, 8, 8, "Qualcomm", "Adreno (TM) 710"),
            new Device("Samsung", "SM-S911B", "15", 35, 144, 360, 780, 3.0f, 8, 8, "Qualcomm", "Adreno (TM) 740"),
            new Device("Google", "G2YBB", "16", 36, 145, 412, 915, 2.625f, 8, 8, "ARM", "Mali-G715"),
            new Device("Xiaomi", "24129PN74G", "16", 36, 145, 393, 873, 2.75f, 8, 8, "Qualcomm", "Adreno (TM) 830"),
            new Device("Samsung", "SM-S931B", "16", 36, 144, 384, 854, 3.0f, 8, 8, "Samsung", "Xclipse 940"),
    };

    private static final class IpProvider {
        final String url;
        final String key;

        IpProvider(String url, String key) {
            this.url = url;
            this.key = key;
        }
    }

    private static final IpProvider[] IP_PROVIDERS = new IpProvider[]{
            new IpProvider("https://ipapi.co/json/", "timezone"),
            new IpProvider("https://ipinfo.io/json", "timezone"),
            new IpProvider("https://worldtimeapi.org/api/ip", "timezone"),
    };

    // ---------------------------------------------------------------- timezone

    public static void resolveTimezone(Callback callback) {
        final long now = System.currentTimeMillis();
        final String cached = cachedTimezone;
        if (cached != null && now - cachedTimezoneAt < TIMEZONE_TTL) {
            callback.run(cached);
            return;
        }
        final AtomicBoolean delivered = new AtomicBoolean(false);
        final Callback once = timezone -> {
            if (delivered.compareAndSet(false, true)) {
                callback.run(timezone);
            }
        };
        // Never keep the mini app waiting on a slow or blocked geo lookup.
        AndroidUtilities.runOnUIThread(() -> once.run(
                cachedTimezone != null ? cachedTimezone : TimeZone.getDefault().getID()), 3000);
        Utilities.globalQueue.postRunnable(() -> {
            String tz = null;
            for (IpProvider provider : IP_PROVIDERS) {
                tz = fetchTimezone(provider);
                if (tz != null) {
                    break;
                }
            }
            if (tz == null) {
                tz = TimeZone.getDefault().getID();
            }
            cachedTimezone = tz;
            cachedTimezoneAt = System.currentTimeMillis();
            final String result = tz;
            AndroidUtilities.runOnUIThread(() -> once.run(result));
        });
    }

    private static String fetchTimezone(IpProvider provider) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(provider.url).openConnection();
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(2500);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/143.0.0.0 Mobile Safari/537.36");
            final int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                return null;
            }
            final StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                    if (sb.length() > 64 * 1024) {
                        break;
                    }
                }
            }
            final JSONObject json = new JSONObject(sb.toString());
            final String tz = json.optString(provider.key, null);
            if (tz != null && tz.contains("/") && !"GMT".equals(TimeZone.getTimeZone(tz).getID())) {
                return tz;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- profile

    public static Profile newProfile(Context context, String timezone) {
        final Device device = DEVICES[RANDOM.nextInt(DEVICES.length)];
        final Profile profile = new Profile();
        profile.timezone = timezone;
        profile.language = languageForTimezone(timezone);
        profile.languages = new String[]{profile.language, "en-US", "en"};
        profile.screenW = device.screenW;
        profile.screenH = device.screenH;
        profile.dpr = device.dpr;
        profile.cores = device.cores;
        profile.memory = device.memory;
        profile.chromeMajor = device.chrome;
        profile.androidVersion = device.androidVersion;
        profile.gpuVendor = device.gpuVendor;
        profile.gpuRenderer = device.gpuRenderer;
        profile.seed = RANDOM.nextInt(Integer.MAX_VALUE - 1) + 1;

        final String buildId = randomBuildId();
        profile.userAgent = "Mozilla/5.0 (Linux; Android " + device.androidVersion + "; " + device.model
                + " Build/" + buildId + ") AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + device.chrome
                + ".0.0.0 Mobile Safari/537.36 Telegram-Android/13.3.1 (" + device.manufacturer + " "
                + device.model + "; Android " + device.androidVersion + "; SDK " + device.sdk + "; HIGH)";
        profile.script = buildScript(context, profile);
        return profile;
    }

    private static String randomBuildId() {
        final String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        final StringBuilder sb = new StringBuilder("UP1A.");
        for (int i = 0; i < 9; i++) {
            sb.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
        }
        return sb.toString();
    }

    private static String languageForTimezone(String tz) {
        if (tz == null) {
            return "en-US";
        }
        if (tz.startsWith("Asia/Tehran")) return "fa-IR";
        if (tz.startsWith("Europe/Berlin") || tz.startsWith("Europe/Vienna")) return "de-DE";
        if (tz.startsWith("Europe/Paris")) return "fr-FR";
        if (tz.startsWith("Europe/Madrid")) return "es-ES";
        if (tz.startsWith("Europe/Rome")) return "it-IT";
        if (tz.startsWith("Europe/Amsterdam")) return "nl-NL";
        if (tz.startsWith("Europe/Moscow")) return "ru-RU";
        if (tz.startsWith("Europe/London")) return "en-GB";
        if (tz.startsWith("Europe/Istanbul")) return "tr-TR";
        if (tz.startsWith("Asia/Dubai")) return "ar-AE";
        if (tz.startsWith("Asia/Tokyo")) return "ja-JP";
        if (tz.startsWith("Asia/Shanghai") || tz.startsWith("Asia/Hong_Kong")) return "zh-CN";
        if (tz.startsWith("Asia/Kolkata")) return "en-IN";
        if (tz.startsWith("Asia/Singapore")) return "en-SG";
        if (tz.startsWith("Australia/")) return "en-AU";
        if (tz.startsWith("Africa/Cairo")) return "ar-EG";
        return "en-US";
    }

    private static String buildScript(Context context, Profile profile) {
        String js = readRaw(context, R.raw.velo_webapp_spoof);
        final JSONArray languages = new JSONArray();
        for (String language : profile.languages) {
            languages.put(language);
        }
        js = js.replace("__VELO_TZ__", escape(profile.timezone))
                .replace("__VELO_LANG__", escape(profile.language))
                .replace("__VELO_LANGS__", languages.toString())
                .replace("__VELO_UA__", escape(profile.userAgent))
                .replace("__VELO_SCR_W__", String.valueOf(profile.screenW))
                .replace("__VELO_SCR_H__", String.valueOf(profile.screenH))
                .replace("__VELO_DPR__", String.format(Locale.US, "%.3f", profile.dpr))
                .replace("__VELO_CORES__", String.valueOf(profile.cores))
                .replace("__VELO_MEM__", String.valueOf(profile.memory))
                .replace("__VELO_GPU_VENDOR__", escape(profile.gpuVendor))
                .replace("__VELO_GPU_RENDERER__", escape(profile.gpuRenderer))
                .replace("__VELO_CHROME__", String.valueOf(profile.chromeMajor))
                .replace("__VELO_ANDROID__", String.valueOf(profile.androidVersion))
                .replace("__VELO_SEED__", String.valueOf(profile.seed));
        return js;
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }

    private static String readRaw(Context context, int resId) {
        final StringBuilder sb = new StringBuilder();
        try (InputStream input = context.getResources().openRawResource(resId);
             BufferedReader reader = new BufferedReader(new InputStreamReader(input))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- storage

    /**
     * Clears every piece of state a mini app could leave behind (cookies, DOM storage,
     * cache, form data, history). {@code done} always runs on the UI thread.
     */
    public static void clearStorage(Context context, WebView webView, Runnable done) {
        final AtomicBoolean finished = new AtomicBoolean(false);
        final Runnable finish = () -> {
            if (finished.compareAndSet(false, true) && done != null) {
                AndroidUtilities.runOnUIThread(done);
            }
        };
        try {
            final CookieManager cookieManager = CookieManager.getInstance();
            cookieManager.setAcceptCookie(true);
            cookieManager.removeSessionCookies(null);
            cookieManager.removeAllCookies(value -> {
                try {
                    cookieManager.flush();
                } catch (Throwable e) {
                    FileLog.e(e);
                }
                finish.run();
            });
        } catch (Throwable e) {
            FileLog.e(e);
            finish.run();
        }
        try {
            WebStorage.getInstance().deleteAllData();
        } catch (Throwable e) {
            FileLog.e(e);
        }
        try {
            webView.clearCache(true);
            webView.clearFormData();
            webView.clearHistory();
        } catch (Throwable e) {
            FileLog.e(e);
        }
        try {
            WebViewDatabase.getInstance(context).clearFormData();
            WebViewDatabase.getInstance(context).clearHttpAuthUsernamePassword();
        } catch (Throwable e) {
            FileLog.e(e);
        }
        // The cookie callback is asynchronous; never let a stalled WebView block the page.
        AndroidUtilities.runOnUIThread(finish, 2000);
    }
}
