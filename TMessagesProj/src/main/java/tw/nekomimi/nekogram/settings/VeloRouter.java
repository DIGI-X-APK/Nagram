package tw.nekomimi.nekogram.settings;

import org.telegram.messenger.FileLog;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.zip.GZIPOutputStream;

/**
 * Route dispatch + lane classification for the phone server (velo32).
 *
 * Lanes (bounded executors owned by {@link VeloMcpServer}):
 *   FAST     health only, inline on the CIO dispatcher, answers in
 *            well under a second and never queues behind anything.
 *   COMMAND  settings + /api/tg/* commands and reads (text first).
 *   MEDIA    avatar/media bytes and growing-file streaming; a slow
 *            download can never starve commands.
 *   LONGPOLL /api/tg/changes waits (up to 25 s).
 *   MCP      /mcp waits on the single serialized MCP tool thread.
 *
 * Every response gets CORS headers (the laptop UI may also talk to the
 * phone directly from a browser), OPTIONS preflights are answered
 * here including Private-Network-Access, text/JSON bodies are gzipped
 * once when the client accepts it, and each request is timed
 * (X-Velo-Ms header + FileLog line) so slowness is measurable.
 */
public class VeloRouter implements VeloHttp.Handler {

    public static final int LANE_FAST = 0;
    public static final int LANE_COMMAND = 1;
    public static final int LANE_MEDIA = 2;
    public static final int LANE_LONGPOLL = 3;
    public static final int LANE_MCP = 4;

    private final ExecutorService toolExecutor;
    private final ExecutorService webExecutor;

    public VeloRouter(ExecutorService toolExecutor,
                      ExecutorService webExecutor) {
        this.toolExecutor = toolExecutor;
        this.webExecutor = webExecutor;
    }

    @Override
    public int laneFor(VeloHttp.Method method, String uri) {
        if (uri == null) {
            return LANE_COMMAND;
        }
        if ("/api/health".equals(uri)) {
            return LANE_FAST;
        }
        if ("/api/tg/media".equals(uri) || "/api/tg/avatar".equals(uri)) {
            return LANE_MEDIA;
        }
        if ("/api/tg/changes".equals(uri)) {
            return LANE_LONGPOLL;
        }
        if ("/mcp".equals(uri)
                || ("/".equals(uri) && method == VeloHttp.Method.POST)) {
            return LANE_MCP;
        }
        return LANE_COMMAND;
    }

    @Override
    public VeloHttp.Response handle(VeloHttp.Request request) {
        long startedAt = System.currentTimeMillis();
        VeloHttp.Response response;
        try {
            if (request.method == VeloHttp.Method.OPTIONS) {
                response = new VeloHttp.Response(
                        VeloHttp.Status.NO_CONTENT.code, "text/plain",
                        new byte[0]);
            } else {
                response = dispatch(request);
                if (response == null) {
                    response = VeloHttp.Response.error(
                            VeloHttp.Status.NOT_FOUND,
                            "unknown endpoint: " + request.uri);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
            response = VeloHttp.Response.error(
                    VeloHttp.Status.INTERNAL_ERROR,
                    "internal error: " + e.getMessage());
        }
        long elapsed = System.currentTimeMillis() - startedAt;
        addCors(request, response);
        maybeGzip(request, response);
        response.addHeader("X-Velo-Ms", String.valueOf(elapsed));
        // Per-request timing evidence (velo32 speed work). Media and
        // long-poll waits are expected to be long; command timings are
        // the number that must stay small.
        FileLog.d("VeloHttp " + request.method + " " + request.uri
                + " lane=" + laneFor(request.method, request.uri)
                + " status=" + response.status + " ms=" + elapsed);
        return response;
    }

    private VeloHttp.Response dispatch(VeloHttp.Request request)
            throws Exception {
        // Settings panel + /api/settings/* + /api/tg/* (panel routes
        // /api/tg/ into VeloWebApi, which delegates contract routes to
        // VeloPhoneApi). Anything else is the MCP endpoint.
        VeloHttp.Response web = VeloWebPanel.handle(
                request, toolExecutor, webExecutor);
        if (web != null) {
            return web;
        }
        return VeloMcpServer.handleMcp(request, toolExecutor);
    }

    private static void addCors(VeloHttp.Request request,
                                VeloHttp.Response response) {
        String origin = request.header("origin");
        response.addHeader("Access-Control-Allow-Origin",
                origin == null || origin.isEmpty() ? "*" : origin);
        response.addHeader("Access-Control-Allow-Methods",
                "GET, POST, OPTIONS");
        response.addHeader("Access-Control-Allow-Headers",
                "Authorization, Content-Type, Range, If-None-Match, "
                        + "Mcp-Session-Id, MCP-Protocol-Version");
        response.addHeader("Access-Control-Expose-Headers",
                "Content-Range, Accept-Ranges, ETag, Retry-After, "
                        + "Mcp-Session-Id, X-Velo-Ms");
        // Chrome Private Network Access preflight (public/laptop page
        // reaching a LAN address) asks for this explicitly.
        if ("true".equalsIgnoreCase(
                request.header("access-control-request-private-network"))) {
            response.addHeader("Access-Control-Allow-Private-Network",
                    "true");
        }
        response.addHeader("Vary", "Origin, Accept-Encoding");
    }

    private static void maybeGzip(VeloHttp.Request request,
                                  VeloHttp.Response response) {
        if (response.stream != null || response.body == null
                || response.body.length < 1024) {
            return;
        }
        String accept = request.header("accept-encoding");
        if (accept == null || !accept.contains("gzip")) {
            return;
        }
        String mime = response.mime == null ? "" : response.mime;
        boolean compressible = mime.startsWith("application/json")
                || mime.startsWith("text/");
        if (!compressible
                || response.headers.containsKey("Content-Encoding")) {
            return;
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
                gzip.write(response.body);
            }
            response.body = out.toByteArray();
            response.addHeader("Content-Encoding", "gzip");
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }
}
