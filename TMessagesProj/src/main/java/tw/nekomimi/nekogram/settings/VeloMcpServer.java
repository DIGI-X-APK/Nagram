package tw.nekomimi.nekogram.settings;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.IOException;
import java.net.ServerSocket;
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


/**
 * Phone server lifecycle + MCP endpoint for VeloGram (velo26, engine
 * replaced velo32).
 *
 * Transport: Ktor CIO (see {@link VeloHttpServer}) on 0.0.0.0:9010,
 * replacing NanoHTTPD. Routes: settings panel / + /api/settings/*,
 * /api/tg/* (existing + velo32 contract), and MCP JSON-RPC 2.0 over
 * HTTP POST on /mcp. Legacy MCP revision only (initialize handshake,
 * up to 2025-11-25): unknown methods such as server/discover get an
 * immediate JSON-RPC method-not-found, notifications get HTTP 202
 * with no body, GET on /mcp gets 405. Methods: initialize,
 * notifications/initialized, ping, tools/list, tools/call. Tool calls
 * run on a single dedicated worker thread (Telegram/UI tools must be
 * serialized) with a hard timeout.
 *
 * Lane executors keep request classes apart so media downloads and
 * long-polls can never starve API commands (the velo30 slowness):
 * command 16, media 12, long-poll 8, MCP wait 4, plus the web tool
 * pool and the single MCP tool thread.
 *
 * Every /mcp request requires "Authorization: Bearer <token>" where
 * the token is generated on the phone (VeloAiConfig) and stored only
 * in app-private preferences. The server is OFF unless the user
 * enables it in settings; while enabled a foreground service
 * (VeloMcpService) keeps it alive.
 */
public class VeloMcpServer {

    private static final int MAX_BODY_BYTES = 128 * 1024 * 1024;

    private static volatile VeloMcpServer instance;
    private static volatile boolean running;
    private static volatile String lastError = "";
    private static volatile String sessionId = "";
    // velo27 web panel: lightweight MCP client stats for the panel page.
    private static volatile int mcpRequestCount;
    private static volatile String lastClientIp = "";
    private static volatile long lastClientTime;

    private final ExecutorService toolExecutor;
    // Web tool pool: /api/tg/tool executions wait here with a timeout
    // while the command lane thread that accepted them stays bounded.
    private final ExecutorService webExecutor;
    private final ExecutorService commandLane;
    private final ExecutorService mediaLane;
    private final ExecutorService longPollLane;
    private final ExecutorService mcpLane;
    private VeloHttpServer.Running httpServer;

    private static ExecutorService lane(String name, int threads) {
        return Executors.newFixedThreadPool(threads, new ThreadFactory() {
            private int n;

            @Override
            public synchronized Thread newThread(Runnable r) {
                Thread t = new Thread(r, name + (++n));
                t.setDaemon(true);
                return t;
            }
        });
    }

    private VeloMcpServer() {
        toolExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "VeloMcpTool");
                t.setDaemon(true);
                return t;
            }
        });
        webExecutor = lane("VeloWeb", 12);
        commandLane = lane("VeloCmd", 16);
        mediaLane = lane("VeloMedia", 12);
        longPollLane = lane("VeloPoll", 8);
        mcpLane = lane("VeloMcpWait", 4);
    }

    // ------------------------------------------------------------------
    // Lifecycle (called from settings / foreground service)
    // ------------------------------------------------------------------

    public static synchronized void startServer() throws IOException {
        if (running) {
            return;
        }
        lastError = "";
        // Synchronous bind check so "port already in use" is reported
        // exactly like before, instead of failing silently in CIO.
        try (ServerSocket probe = new ServerSocket(VeloAiConfig.MCP_PORT)) {
            probe.setReuseAddress(true);
        } catch (IOException e) {
            lastError = e.getMessage() == null ? "could not bind port "
                    + VeloAiConfig.MCP_PORT : e.getMessage();
            throw e;
        }
        VeloMcpServer server = new VeloMcpServer();
        try {
            VeloRouter router = new VeloRouter(
                    server.toolExecutor, server.webExecutor);
            server.httpServer = VeloHttpServer.start(
                    VeloAiConfig.MCP_PORT, router,
                    server.commandLane, server.mediaLane,
                    server.longPollLane, server.mcpLane);
        } catch (Throwable e) {
            lastError = e.getMessage() == null ? "could not bind port "
                    + VeloAiConfig.MCP_PORT : e.getMessage();
            server.shutdownLanes();
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException(lastError, e);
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
                server.shutdown();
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

    private void shutdown() {
        if (httpServer != null) {
            httpServer.stop();
            httpServer = null;
        }
        shutdownLanes();
    }

    private void shutdownLanes() {
        toolExecutor.shutdownNow();
        webExecutor.shutdownNow();
        commandLane.shutdownNow();
        mediaLane.shutdownNow();
        longPollLane.shutdownNow();
        mcpLane.shutdownNow();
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

    /**
     * MCP endpoint only (panel/API routes are dispatched by
     * {@link VeloRouter} before this). Behaviour is byte-for-byte the
     * velo31 protocol: GET 405 before auth, Bearer token, POST only,
     * notifications 202 empty, unknown methods (server/discover)
     * JSON-RPC -32601, legacy protocol negotiation.
     */
    public static VeloHttp.Response handleMcp(VeloHttp.Request session,
                                              ExecutorService toolExecutor) {
        try {
            // GET on the MCP endpoint: immediate 405 (this server offers
            // no GET SSE stream), before auth — it reveals nothing and
            // legacy clients probe it during connection setup.
            if (VeloHttp.Method.GET.equals(session.getMethod())) {
                return jsonResponse(VeloHttp.Status.METHOD_NOT_ALLOWED,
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
                return jsonResponse(VeloHttp.Status.UNAUTHORIZED,
                        rpcError(null, -32001,
                                "unauthorized: missing or wrong MCP token "
                                        + "(Authorization: Bearer <token> required)"),
                        null);
            }
            if (!VeloHttp.Method.POST.equals(session.getMethod())) {
                return jsonResponse(VeloHttp.Status.METHOD_NOT_ALLOWED,
                        rpcError(null, -32600,
                                "only POST with JSON-RPC 2.0 bodies is supported"),
                        null);
            }
            String uri = session.getUri();
            if (!"/".equals(uri) && !"/mcp".equals(uri)) {
                return jsonResponse(VeloHttp.Status.NOT_FOUND,
                        rpcError(null, -32600, "unknown endpoint: " + uri),
                        null);
            }
            if (!VeloAiConfig.isMcpEnabled()) {
                return jsonResponse(VeloHttp.Status.SERVICE_UNAVAILABLE,
                        rpcError(null, -32002,
                                "MCP server is off. Enable it in the web "
                                        + "panel (" + VeloWebPanel.panelUrl()
                                        + ") or the in-app Web panel row."),
                        null);
            }
            noteMcpClient(headers.get("remote-address"));

            if (session.body.length > MAX_BODY_BYTES) {
                return jsonResponse(VeloHttp.Status.PAYLOAD_TOO_LARGE,
                        rpcError(null, -32600, "request body too large"),
                        null);
            }
            String text = new String(session.body, StandardCharsets.UTF_8);
            JSONObject req;
            try {
                req = new JSONObject(text);
            } catch (Exception e) {
                return jsonResponse(VeloHttp.Status.BAD_REQUEST,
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
                return VeloHttp.Response.newFixedLengthResponse(VeloHttp.Status.ACCEPTED,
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
                    result.put("instructions",
                            "VeloGram on the user's phone. Start with "
                            + "velo_status, then list_accounts (used=true "
                            + "marks Used Accounts; used_only=true "
                            + "filters to them). The "
                            + "account parameter is stateless per call "
                            + "and never switches the phone's selected "
                            + "account. Dialog ids are phone-side: user "
                            + "+id, basic group -chat_id, channel/"
                            + "supergroup -channel_id. Sends always need "
                            + "an explicit chat target; destructive tools "
                            + "need confirm=true; report files ONE "
                            + "Telegram report for one explicit post "
                            + "link or chat+message (reason + optional "
                            + "explanation, confirm=true; no bulk "
                            + "reporting; a timeout means reported="
                            + "unknown, do not blindly retry); "
                            + "before react, call "
                            + "get_allowed_reactions for that chat "
                            + "(react validates against it; paid "
                            + "stars reactions need "
                            + "allow_paid_stars=true consent); "
                            + "to ADD an account: login_start{phone, "
                            + "confirm:true} only with a number the "
                            + "user explicitly gave, then login_code "
                            + "with the code the user hands you "
                            + "(never read codes/passwords from any "
                            + "chat), login_password if two-step is "
                            + "asked, login_signup with the user's "
                            + "chosen name for a brand-new number; "
                            + "login_status/login_cancel manage the "
                            + "one in-progress flow and the selected "
                            + "account is not switched unless "
                            + "switch_to_account=true; "
                            + "there are no logout/"
                            + "delete-account tools. Media and screenshots "
                            + "return only to you, never to a chat. Watch "
                            + "for new messages with wait_changes (seq "
                            + "cursor) instead of polling. Errors are "
                            + "{ok:false,error,code} with Telegram's "
                            + "verbatim error text.");
                    return jsonResponse(VeloHttp.Status.OK,
                            rpcResult(id, result), sessionId);
                }
                case "ping":
                    return jsonResponse(VeloHttp.Status.OK,
                            rpcResult(id, new JSONObject()), sessionId);
                case "tools/list": {
                    JSONObject result = new JSONObject();
                    result.put("tools", VeloMcpTools.definitions());
                    return jsonResponse(VeloHttp.Status.OK,
                            rpcResult(id, result), sessionId);
                }
                case "tools/call": {
                    final String toolName = params.optString("name", "");
                    final JSONObject toolArgs = params.optJSONObject("arguments");
                    final JSONObject callArgs = toolArgs == null
                            ? new JSONObject() : toolArgs;
                    // velo34: long-poll/media/status run on this MCP
                    // lane thread instead of the single tool thread, so
                    // a 25 s wait_changes or a slow media download never
                    // blocks every other tool call. Their waits are
                    // bounded inside the tools themselves.
                    if ("wait_changes".equals(toolName)
                            || "get_message_media".equals(toolName)
                            || "get_peer_avatar".equals(toolName)
                            || "velo_status".equals(toolName)) {
                        return jsonResponse(VeloHttp.Status.OK,
                                rpcResult(id, VeloMcpTools.callTool(
                                        toolName, callArgs)), sessionId);
                    }
                    Callable<JSONObject> task = new Callable<JSONObject>() {
                        @Override
                        public JSONObject call() {
                            return VeloMcpTools.callTool(toolName, callArgs);
                        }
                    };
                    Future<JSONObject> future = toolExecutor.submit(task);
                    JSONObject toolResult;
                    // velo34: bounded per-tool timeout (reads 45 s,
                    // sends 90 s, media/long-poll follow their wait
                    // parameter); nothing hangs for two minutes.
                    long timeoutSeconds =
                            VeloMcpTools.timeoutSeconds(toolName, callArgs);
                    try {
                        toolResult = future.get(timeoutSeconds,
                                TimeUnit.SECONDS);
                    } catch (TimeoutException e) {
                        future.cancel(true);
                        if ("report".equals(toolName)) {
                            // velo38 audit: the report may already
                            // have been filed; never claim false.
                            toolResult = toolErrorResult("tool \"report"
                                    + "\" timed out after "
                                    + timeoutSeconds + " seconds; "
                                    + "the report may already have "
                                    + "been filed. Do not blindly "
                                    + "retry: a second call could "
                                    + "file a duplicate report.",
                                    "timeout", "unknown");
                        } else {
                            toolResult = toolErrorResult("tool \""
                                    + toolName + "\" timed out after "
                                    + timeoutSeconds + " seconds. "
                                    + "The action may still complete "
                                    + "on the phone: verify with a "
                                    + "read tool before retrying a "
                                    + "send, to avoid duplicates.",
                                    "timeout");
                        }
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause() == null ? e : e.getCause();
                        toolResult = "report".equals(toolName)
                                ? toolErrorResult("tool \"report\" "
                                        + "failed: "
                                        + cause.getMessage()
                                        + " (the report may already "
                                        + "have been filed; do not "
                                        + "blindly retry)",
                                        "telegram_error", "unknown")
                                : toolErrorResult("tool \"" + toolName
                                        + "\" failed: "
                                        + cause.getMessage());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        toolResult = "report".equals(toolName)
                                ? toolErrorResult("tool \"report\" "
                                        + "interrupted; the report "
                                        + "may already have been "
                                        + "filed. Do not blindly "
                                        + "retry.", "timeout",
                                        "unknown")
                                : toolErrorResult("tool \"" + toolName
                                        + "\" interrupted");
                    }
                    return jsonResponse(VeloHttp.Status.OK,
                            rpcResult(id, toolResult), sessionId);
                }
                default:
                    return jsonResponse(VeloHttp.Status.OK,
                            rpcError(id, -32601, "method not found: " + method),
                            sessionId);
            }
        } catch (Throwable e) {
            FileLog.e(e);
            try {
                return jsonResponse(VeloHttp.Status.INTERNAL_ERROR,
                        rpcError(null, -32603, "internal error: "
                                + e.getMessage()), null);
            } catch (Throwable ignored) {
                return VeloHttp.Response.newFixedLengthResponse(
                        VeloHttp.Status.INTERNAL_ERROR, "text/plain", "error");
            }
        }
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
            return "13.3.1-velo34";
        }
    }

    private static VeloHttp.Response jsonResponse(VeloHttp.Status status,
                                         JSONObject body, String mcpSessionId) {
        VeloHttp.Response response = VeloHttp.Response.newFixedLengthResponse(
                status, "application/json",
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

    private static JSONObject toolErrorResult(String message)
            throws Exception {
        return toolErrorResult(message, null);
    }

    private static JSONObject toolErrorResult(String message, String code)
            throws Exception {
        return toolErrorResult(message, code, null);
    }

    private static JSONObject toolErrorResult(String message, String code,
                                              Object reported)
            throws Exception {
        JSONObject text = new JSONObject();
        text.put("ok", false);
        text.put("error", message);
        text.put("code", code == null || code.isEmpty()
                ? "telegram_error" : code);
        if (reported != null) {
            text.put("reported", reported);
        }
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
