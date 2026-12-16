package tw.nekomimi.nekogram.settings;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import fi.iki.elonen.NanoHTTPD;

/**
 * MCP Streamable HTTP server for VeloGram (velo26).
 *
 * Transport: JSON-RPC 2.0 over HTTP POST on 0.0.0.0:9010/mcp, implemented
 * on the NanoHTTPD copy the app already depends on (2.3.1 — no new
 * dependency, no APK size change). Legacy MCP revision only (initialize
 * handshake, up to 2025-11-25): unknown methods such as server/discover
 * get an immediate JSON-RPC method-not-found, notifications get HTTP 202
 * with no body, GET on /mcp gets 405. Methods: initialize,
 * notifications/initialized, ping, tools/list, tools/call. Tool calls run
 * on a single dedicated worker thread (Telegram/UI tools must be
 * serialized) with a hard timeout; the HTTP threads never touch Telegram
 * directly and the UI thread is never blocked by the server itself.
 *
 * Every request requires "Authorization: Bearer <token>" where the token
 * is generated on the phone (VeloAiConfig) and stored only in app-private
 * preferences. The server is OFF unless the user enables it in settings;
 * while enabled a foreground service (VeloMcpService) keeps it alive.
 */
public class VeloMcpServer extends NanoHTTPD {

    private static final int MAX_BODY_BYTES = 128 * 1024 * 1024;
    private static final long TOOL_TIMEOUT_SECONDS = 150;

    private static volatile VeloMcpServer instance;
    private static volatile boolean running;
    private static volatile String lastError = "";
    private static volatile String sessionId = "";
    // velo27 web panel: lightweight MCP client stats for the panel page.
    private static volatile int mcpRequestCount;
    private static volatile String lastClientIp = "";
    private static volatile long lastClientTime;

    private final ExecutorService toolExecutor;
    // velo29: the web UI is a data-only client. Its tool calls run on
    // this pool so a slow chat read never blocks another browser
    // request (the old single tool thread serialized everything).
    private final ExecutorService webExecutor;

    private VeloMcpServer() {
        super("0.0.0.0", VeloAiConfig.MCP_PORT);
        toolExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "VeloMcpTool");
                t.setDaemon(true);
                return t;
            }
        });
        webExecutor = Executors.newFixedThreadPool(6, new ThreadFactory() {
            private int n;

            @Override
            public synchronized Thread newThread(Runnable r) {
                Thread t = new Thread(r, "VeloWeb" + (++n));
                t.setDaemon(true);
                return t;
            }
        });
    }

    // ------------------------------------------------------------------
    // Lifecycle (called from settings / foreground service)
    // ------------------------------------------------------------------

    public static synchronized void startServer() throws IOException {
        if (running) {
            return;
        }
        lastError = "";
        VeloMcpServer server = new VeloMcpServer();
        try {
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
        } catch (IOException e) {
            lastError = e.getMessage() == null ? "could not bind port "
                    + VeloAiConfig.MCP_PORT : e.getMessage();
            try {
                server.stop();
            } catch (Throwable ignored) {
            }
            throw e;
        }
        instance = server;
        sessionId = "velogram-" + Long.toHexString(System.nanoTime());
        running = true;
    }

    public static synchronized void stopServer() {
        VeloMcpServer server = instance;
        instance = null;
        running = false;
        sessionId = "";
        if (server != null) {
            try {
                server.stop();
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    public static boolean isRunning() {
        return running;
    }

    /** Last bind/start error, shown in settings (e.g. port already in use). */
    public static String getLastError() {
        return lastError == null ? "" : lastError;
    }

    public static int getMcpRequestCount() {
        return mcpRequestCount;
    }

    public static String getLastClientIp() {
        return lastClientIp == null ? "" : lastClientIp;
    }

    public static long getLastClientTime() {
        return lastClientTime;
    }

    private static void noteMcpClient(String remoteAddress) {
        mcpRequestCount++;
        lastClientIp = remoteAddress == null ? "" : remoteAddress;
        lastClientTime = System.currentTimeMillis();
    }

    @Override
    public void stop() {
        super.stop();
        toolExecutor.shutdownNow();
        webExecutor.shutdownNow();
    }

    /** LAN IPv4 addresses of this phone, for the settings screen / docs. */
    public static ArrayList<String> getLocalIpAddresses() {
        ArrayList<String> addresses = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces =
                    NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        addresses.add(addr.getHostAddress());
                    }
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return addresses;
    }

    // ------------------------------------------------------------------
    // HTTP handling
    // ------------------------------------------------------------------

    @Override
    public Response serve(IHTTPSession session) {
        try {
            String uri0 = session.getUri();
            // velo27: the web settings panel (and its /api/settings
            // routes) live on this same server/port. The panel has no
            // login by the owner's explicit order (trusted LAN only);
            // /mcp below keeps its Bearer-token auth unchanged.
            Response web = VeloWebPanel.handle(session, toolExecutor, webExecutor);
            if (web != null) {
                return web;
            }
            // GET on the MCP endpoint: immediate 405 (this server offers
            // no GET SSE stream), before auth — it reveals nothing and
            // legacy clients probe it during connection setup.
            if (Method.GET.equals(session.getMethod())) {
                return jsonResponse(Response.Status.METHOD_NOT_ALLOWED,
                        rpcError(null, -32600,
                                "GET is not supported on this MCP endpoint; "
                                        + "use POST with JSON-RPC 2.0"),
                        null);
            }
            // NOTE: the MCP-Protocol-Version header (sent by legacy
            // clients after initialize) is accepted and ignored — never a
            // reason to reject a request.
            Map<String, String> headers = session.getHeaders();
            String auth = headers.get("authorization");
            String expected = "Bearer " + VeloAiConfig.getMcpToken();
            if (auth == null || !constantTimeEquals(auth, expected)) {
                return jsonResponse(Response.Status.UNAUTHORIZED,
                        rpcError(null, -32001,
                                "unauthorized: missing or wrong MCP token "
                                        + "(Authorization: Bearer <token> required)"),
                        null);
            }
            if (!Method.POST.equals(session.getMethod())) {
                return jsonResponse(Response.Status.METHOD_NOT_ALLOWED,
                        rpcError(null, -32600,
                                "only POST with JSON-RPC 2.0 bodies is supported"),
                        null);
            }
            String uri = session.getUri();
            if (!"/".equals(uri) && !"/mcp".equals(uri)) {
                return jsonResponse(Response.Status.NOT_FOUND,
                        rpcError(null, -32600, "unknown endpoint: " + uri),
                        null);
            }
            if (!VeloAiConfig.isMcpEnabled()) {
                return jsonResponse(Response.Status.SERVICE_UNAVAILABLE,
                        rpcError(null, -32002,
                                "MCP server is off. Enable it in the web "
                                        + "panel (" + VeloWebPanel.panelUrl()
                                        + ") or the in-app Web panel row."),
                        null);
            }
            noteMcpClient(headers.get("remote-address"));

            String text = new String(readBody(session), StandardCharsets.UTF_8);
            JSONObject req;
            try {
                req = new JSONObject(text);
            } catch (Exception e) {
                return jsonResponse(Response.Status.BAD_REQUEST,
                        rpcError(null, -32700, "parse error: " + e.getMessage()),
                        null);
            }
            boolean hasId = req.has("id") && !req.isNull("id");
            Object id = hasId ? req.get("id") : null;
            String method = req.optString("method", "");
            JSONObject params = req.optJSONObject("params");
            if (params == null) {
                params = new JSONObject();
            }

            if (method.startsWith("notifications/")) {
                // Notifications have no response (initialize handshake steps).
                return newFixedLengthResponse(Response.Status.ACCEPTED,
                        "application/json", "");
            }

            switch (method) {
                case "initialize": {
                    JSONObject result = new JSONObject();
                    result.put("protocolVersion",
                            negotiateProtocol(params.optString("protocolVersion", "")));
                    JSONObject capabilities = new JSONObject();
                    capabilities.put("tools", new JSONObject());
                    result.put("capabilities", capabilities);
                    JSONObject serverInfo = new JSONObject();
                    serverInfo.put("name", "velogram");
                    serverInfo.put("version", appVersion());
                    result.put("serverInfo", serverInfo);
                    return jsonResponse(Response.Status.OK,
                            rpcResult(id, result), sessionId);
                }
                case "ping":
                    return jsonResponse(Response.Status.OK,
                            rpcResult(id, new JSONObject()), sessionId);
                case "tools/list": {
                    JSONObject result = new JSONObject();
                    result.put("tools", VeloMcpTools.definitions());
                    return jsonResponse(Response.Status.OK,
                            rpcResult(id, result), sessionId);
                }
                case "tools/call": {
                    final String toolName = params.optString("name", "");
                    final JSONObject toolArgs = params.optJSONObject("arguments");
                    final JSONObject callArgs = toolArgs == null
                            ? new JSONObject() : toolArgs;
                    Callable<JSONObject> task = new Callable<JSONObject>() {
                        @Override
                        public JSONObject call() {
                            return VeloMcpTools.callTool(toolName, callArgs);
                        }
                    };
                    Future<JSONObject> future = toolExecutor.submit(task);
                    JSONObject toolResult;
                    try {
                        toolResult = future.get(TOOL_TIMEOUT_SECONDS,
                                TimeUnit.SECONDS);
                    } catch (TimeoutException e) {
                        future.cancel(true);
                        toolResult = toolErrorResult("tool \"" + toolName
                                + "\" timed out after "
                                + TOOL_TIMEOUT_SECONDS + " seconds");
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause() == null ? e : e.getCause();
                        toolResult = toolErrorResult("tool \"" + toolName
                                + "\" failed: " + cause.getMessage());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        toolResult = toolErrorResult("tool \"" + toolName
                                + "\" interrupted");
                    }
                    return jsonResponse(Response.Status.OK,
                            rpcResult(id, toolResult), sessionId);
                }
                default:
                    return jsonResponse(Response.Status.OK,
                            rpcError(id, -32601, "method not found: " + method),
                            sessionId);
            }
        } catch (Throwable e) {
            FileLog.e(e);
            try {
                return jsonResponse(Response.Status.INTERNAL_ERROR,
                        rpcError(null, -32603, "internal error: "
                                + e.getMessage()), null);
            } catch (Throwable ignored) {
                return newFixedLengthResponse(
                        Response.Status.INTERNAL_ERROR, "text/plain", "error");
            }
        }
    }

    private static byte[] readBody(IHTTPSession session) throws IOException {
        long expected = -1;
        String length = session.getHeaders().get("content-length");
        if (length != null) {
            try {
                expected = Long.parseLong(length.trim());
                if (expected > MAX_BODY_BYTES) {
                    throw new IOException("request body too large ("
                            + expected + " bytes)");
                }
            } catch (NumberFormatException ignored) {
                expected = -1;
            }
        }
        InputStream in = session.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        // With Content-Length (the normal case) read exactly that many
        // bytes; reading to EOF would block on a keep-alive connection.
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
            if (total > MAX_BODY_BYTES) {
                throw new IOException("request body too large");
            }
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private static String negotiateProtocol(String clientVersion) {
        // Legacy MCP revisions only, up to 2025-11-25. An unknown newer
        // revision (e.g. a 2026-07-28 probe) is answered with the newest
        // legacy revision instead of being echoed or rejected.
        if ("2025-11-25".equals(clientVersion)
                || "2025-06-18".equals(clientVersion)
                || "2025-03-26".equals(clientVersion)
                || "2024-11-05".equals(clientVersion)) {
            return clientVersion;
        }
        return "2025-11-25";
    }

    private static String appVersion() {
        try {
            return ApplicationLoader.applicationContext.getPackageManager()
                    .getPackageInfo(
                            ApplicationLoader.applicationContext.getPackageName(),
                            0).versionName;
        } catch (Throwable e) {
            return "13.3.1-velo27";
        }
    }

    private static Response jsonResponse(Response.Status status,
                                         JSONObject body, String mcpSessionId) {
        Response response = newFixedLengthResponse(status, "application/json",
                body == null ? "" : body.toString());
        if (mcpSessionId != null && !mcpSessionId.isEmpty()) {
            response.addHeader("Mcp-Session-Id", mcpSessionId);
        }
        return response;
    }

    private static JSONObject rpcResult(Object id, JSONObject result)
            throws Exception {
        JSONObject root = new JSONObject();
        root.put("jsonrpc", "2.0");
        root.put("id", id == null ? JSONObject.NULL : id);
        root.put("result", result);
        return root;
    }

    private static JSONObject rpcError(Object id, int code, String message)
            throws Exception {
        JSONObject root = new JSONObject();
        root.put("jsonrpc", "2.0");
        root.put("id", id == null ? JSONObject.NULL : id);
        JSONObject error = new JSONObject();
        error.put("code", code);
        error.put("message", message == null ? "error" : message);
        root.put("error", error);
        return root;
    }

    private static JSONObject toolErrorResult(String message) throws Exception {
        JSONObject text = new JSONObject();
        text.put("ok", false);
        text.put("error", message);
        JSONObject block = new JSONObject();
        block.put("type", "text");
        block.put("text", text.toString());
        org.json.JSONArray content = new org.json.JSONArray();
        content.put(block);
        JSONObject result = new JSONObject();
        result.put("content", content);
        result.put("isError", true);
        return result;
    }
}
