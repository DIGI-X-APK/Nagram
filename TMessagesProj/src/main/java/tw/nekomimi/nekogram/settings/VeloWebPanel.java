package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import fi.iki.elonen.NanoHTTPD;

/**
 * Web settings panel for VeloGram (velo27), served by the same NanoHTTPD
 * server as MCP on 0.0.0.0:9010: GET / is the panel, /mcp stays the MCP
 * JSON-RPC endpoint. Static assets live in assets/velo_web/ and work
 * fully offline on the LAN; all settings read/write the exact same
 * SharedPreferences the in-app code already uses (VeloAiConfig,
 * VeloAiController) — there is no second storage.
 *
 * Per the owner's explicit order the panel has NO login/password: it is
 * for his own trusted LAN only. The MCP endpoint itself keeps its
 * Bearer-token auth unchanged; the panel API is LAN-trusted by design.
 *
 * Routes handled here (anything else returns null so the MCP handler in
 * VeloMcpServer keeps its old behaviour):
 *   GET  /  /index.html          settings panel page
 *   GET  /settings.css /settings.js
 *   GET  /api/health
 *   GET  /api/settings           full current settings state
 *   POST /api/settings/mcp       {enabled}
 *   POST /api/settings/mcp/regenerate
 *   POST /api/settings/veloai    {enabled?, base_url?, api_key?, model?,
 *                                 bubble?, show_agent_work?}
 *   POST /api/settings/veloai/memory {action: clear|compact}
 */
public class VeloWebPanel {

    private static final String ASSET_DIR = "velo_web/";

    // ------------------------------------------------------------------
    // Panel URL helpers (used by the in-app "Web panel" row, the Velo-AI
    // chat header menu and the off-answer message)
    // ------------------------------------------------------------------

    /** First LAN panel URL, or a placeholder when no address is known. */
    public static String panelUrl() {
        ArrayList<String> ips = VeloMcpServer.getLocalIpAddresses();
        if (!ips.isEmpty()) {
            return "http://" + ips.get(0) + ":" + VeloAiConfig.MCP_PORT + "/";
        }
        return "http://<phone-ip>:" + VeloAiConfig.MCP_PORT + "/";
    }

    /** All LAN panel URLs (for the settings page). */
    public static ArrayList<String> panelUrls() {
        ArrayList<String> out = new ArrayList<>();
        for (String ip : VeloMcpServer.getLocalIpAddresses()) {
            out.add("http://" + ip + ":" + VeloAiConfig.MCP_PORT + "/");
        }
        return out;
    }

    /**
     * Makes sure the server is enabled and running (used by the single
     * in-app "Web panel" settings row), then returns the panel URL.
     */
    public static String ensureStarted(Context context) {
        VeloAiConfig.setMcpEnabled(true);
        VeloAiConfig.getMcpToken();
        Context ctx = context != null ? context
                : ApplicationLoader.applicationContext;
        try {
            VeloMcpService.start(ctx);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return panelUrl();
    }

    /** Opens the panel URL in a browser (Velo-AI chat header entry). */
    public static void openInBrowser(Context context) {
        if (context == null) {
            return;
        }
        String url = ensureStarted(context);
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable e) {
            Toast.makeText(context, url, Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------
    // Routing
    // ------------------------------------------------------------------

    /** Returns a response for panel/settings routes, or null. */
    public static NanoHTTPD.Response handle(NanoHTTPD.IHTTPSession session,
                                             ExecutorService toolExecutor,
                                             ExecutorService webExecutor) {
        try {
            String uri = session.getUri();
            if (uri == null) {
                return null;
            }
            boolean get = NanoHTTPD.Method.GET.equals(session.getMethod());
            boolean post = NanoHTTPD.Method.POST.equals(session.getMethod());
            // velo28: Telegram web UI + its data API live here too.
            if (uri.startsWith("/api/tg/") || uri.equals("/app")
                    || uri.equals("/app.css") || uri.equals("/app.js")) {
                return VeloWebApi.handle(session, toolExecutor, webExecutor);
            }
            switch (uri) {
                case "/":
                case "/index.html":
                    return get ? asset("index.html", "text/html") : null;
                case "/settings.css":
                    return get ? asset("settings.css", "text/css") : null;
                case "/settings.js":
                    return get ? asset("settings.js", "text/javascript") : null;
                case "/api/health":
                    return get ? jsonResponse(healthJson()) : null;
                case "/api/settings":
                    return get ? jsonResponse(settingsJson()) : null;
                case "/api/settings/mcp":
                    return post ? handleMcpToggle(session) : null;
                case "/api/settings/mcp/regenerate":
                    return post ? handleMcpRegenerate() : null;
                case "/api/settings/veloai":
                    return post ? handleVeloAiSave(session) : null;
                case "/api/settings/veloai/memory":
                    return post ? handleMemory(session) : null;
                default:
                    return null;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            try {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", e.getMessage() == null ? "failed"
                        : e.getMessage());
                return jsonResponse(err);
            } catch (Throwable ignored) {
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.INTERNAL_ERROR,
                        "text/plain", "error");
            }
        }
    }

    // ------------------------------------------------------------------
    // Settings state + writes
    // ------------------------------------------------------------------

    private static JSONObject healthJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("server", "velogram");
        o.put("version", appVersion());
        o.put("running", VeloMcpServer.isRunning());
        return o;
    }

    private static JSONObject settingsJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("version", appVersion());
        o.put("port", VeloAiConfig.MCP_PORT);
        o.put("server_running", VeloMcpServer.isRunning());
        o.put("last_error", VeloMcpServer.getLastError());
        org.json.JSONArray addrs = new org.json.JSONArray();
        for (String ip : VeloMcpServer.getLocalIpAddresses()) {
            addrs.put("http://" + ip + ":" + VeloAiConfig.MCP_PORT + "/mcp");
        }
        o.put("mcp_addresses", addrs);
        org.json.JSONArray panels = new org.json.JSONArray();
        for (String u : panelUrls()) {
            panels.put(u);
        }
        o.put("panel_addresses", panels);
        o.put("mcp_enabled", VeloAiConfig.isMcpEnabled());
        o.put("token", VeloAiConfig.getMcpToken());
        JSONObject clients = new JSONObject();
        clients.put("mcp_requests", VeloMcpServer.getMcpRequestCount());
        clients.put("last_client_ip", VeloMcpServer.getLastClientIp());
        clients.put("last_client_time", VeloMcpServer.getLastClientTime());
        o.put("clients", clients);
        o.put("velo_ai_enabled", VeloAiConfig.isVeloAiEnabled());
        o.put("base_url", VeloAiConfig.getBaseUrl());
        o.put("api_key", VeloAiConfig.getApiKey());
        o.put("model", VeloAiConfig.getModel());
        o.put("bubble_enabled", VeloAiConfig.isBubbleEnabled());
        o.put("show_agent_work", VeloAiConfig.isShowAgentWork());
        o.put("history_messages",
                VeloAiController.getInstance().getHistory().size());
        return o;
    }

    private static NanoHTTPD.Response handleMcpToggle(
            NanoHTTPD.IHTTPSession session) throws Exception {
        JSONObject body = readJsonBody(session);
        boolean enabled = body.optBoolean("enabled", false);
        Context ctx = ApplicationLoader.applicationContext;
        if (enabled) {
            VeloAiConfig.setMcpEnabled(true);
            VeloAiConfig.getMcpToken();
            try {
                VeloMcpService.start(ctx);
            } catch (Throwable e) {
                VeloAiConfig.setMcpEnabled(false);
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", "could not start server: "
                        + e.getMessage());
                return jsonResponse(err);
            }
        } else {
            VeloAiConfig.setMcpEnabled(false);
            // Answer first, then stop on a side thread so this response
            // is not truncated by the server going away mid-send.
            Thread stopper = new Thread(() -> {
                try {
                    Thread.sleep(600);
                } catch (InterruptedException ignored) {
                }
                VeloMcpService.stop(
                        ApplicationLoader.applicationContext);
            }, "VeloWebStop");
            stopper.setDaemon(true);
            stopper.start();
        }
        return jsonResponse(settingsJson());
    }

    private static NanoHTTPD.Response handleMcpRegenerate() throws Exception {
        String token = VeloAiConfig.regenerateMcpToken();
        JSONObject o = settingsJson();
        o.put("token", token);
        o.put("regenerated", true);
        return jsonResponse(o);
    }

    private static NanoHTTPD.Response handleVeloAiSave(
            NanoHTTPD.IHTTPSession session) throws Exception {
        JSONObject body = readJsonBody(session);
        boolean bubbleTouched = false;
        if (body.has("enabled")) {
            VeloAiConfig.setVeloAiEnabled(body.optBoolean("enabled", true));
            bubbleTouched = true;
        }
        if (body.has("base_url")) {
            VeloAiConfig.setBaseUrl(body.optString("base_url", ""));
        }
        if (body.has("api_key")) {
            VeloAiConfig.setApiKey(body.optString("api_key", ""));
        }
        if (body.has("model")) {
            VeloAiConfig.setModel(body.optString("model", ""));
        }
        if (body.has("bubble_enabled")) {
            VeloAiConfig.setBubbleEnabled(
                    body.optBoolean("bubble_enabled", true));
            bubbleTouched = true;
        }
        if (body.has("show_agent_work")) {
            VeloAiConfig.setShowAgentWork(
                    body.optBoolean("show_agent_work", true));
        }
        if (bubbleTouched) {
            VeloAiBubble.refreshVisibility();
        }
        return jsonResponse(settingsJson());
    }

    private static NanoHTTPD.Response handleMemory(
            NanoHTTPD.IHTTPSession session) throws Exception {
        JSONObject body = readJsonBody(session);
        String action = body.optString("action", "");
        final String[] error = new String[1];
        CountDownLatch latch = new CountDownLatch(1);
        // Controller/dialog memory writes belong on the UI thread, like
        // the old in-app buttons did them.
        AndroidUtilities.runOnUIThread(() -> {
            try {
                if ("clear".equals(action)) {
                    VeloAiController.getInstance().clearHistory();
                    VeloAiDialog.clearHistory(UserConfig.selectedAccount);
                } else if ("compact".equals(action)) {
                    error[0] = VeloAiController.getInstance()
                            .compactHistory();
                } else {
                    error[0] = "unknown action: " + action;
                }
            } catch (Throwable e) {
                error[0] = e.getMessage();
            } finally {
                latch.countDown();
            }
        });
        latch.await(15, TimeUnit.SECONDS);
        JSONObject o = new JSONObject();
        o.put("ok", error[0] == null);
        if (error[0] != null) {
            o.put("error", error[0]);
        }
        o.put("history_messages",
                VeloAiController.getInstance().getHistory().size());
        return jsonResponse(o);
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private static String appVersion() {
        try {
            return ApplicationLoader.applicationContext.getPackageManager()
                    .getPackageInfo(ApplicationLoader.applicationContext
                            .getPackageName(), 0).versionName;
        } catch (Throwable e) {
            return "13.3.1-velo27";
        }
    }

    private static JSONObject readJsonBody(NanoHTTPD.IHTTPSession session)
            throws Exception {
        long expected = -1;
        String length = session.getHeaders().get("content-length");
        if (length != null) {
            try {
                expected = Long.parseLong(length.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        InputStream in = session.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        long total = 0;
        while (expected < 0 || total < expected) {
            int want = buffer.length;
            if (expected >= 0) {
                want = (int) Math.min(buffer.length, expected - total);
            }
            int n = in.read(buffer, 0, want);
            if (n < 0) {
                break;
            }
            total += n;
            if (total > 1024 * 1024) {
                throw new IOException("request body too large");
            }
            out.write(buffer, 0, n);
        }
        String text = out.toString(StandardCharsets.UTF_8.name());
        if (text.trim().isEmpty()) {
            return new JSONObject();
        }
        return new JSONObject(text);
    }

    static NanoHTTPD.Response assetBytes(byte[] bytes, String mime) {
        return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, mime,
                new ByteArrayInputStream(bytes), bytes.length);
    }

    static NanoHTTPD.Response jsonResponse(JSONObject body) {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        return assetBytes(bytes, "application/json");
    }

    static NanoHTTPD.Response asset(String name, String mime)
            throws IOException {
        byte[] bytes;
        try (InputStream in = ApplicationLoader.applicationContext
                .getAssets().open(ASSET_DIR + name);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16 * 1024];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                out.write(buffer, 0, n);
            }
            bytes = out.toByteArray();
        }
        NanoHTTPD.Response response = assetBytes(bytes, mime);
        response.addHeader("Cache-Control", "no-cache");
        return response;
    }
}
