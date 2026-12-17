package tw.nekomimi.nekogram.settings;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Transport-neutral HTTP request/response types for the VeloGram phone
 * server (velo32). The actual socket engine is Ktor CIO
 * ({@link VeloHttpServer}); every handler (settings panel, /api/tg/*,
 * /mcp) speaks only these types, so the engine can be swapped without
 * touching Telegram logic. This replaces the old NanoHTTPD session /
 * response types one-for-one, including the fixed-length response
 * factory the handlers already used.
 */
public final class VeloHttp {

    private VeloHttp() {
    }

    public enum Method {
        GET, POST, PUT, PATCH, DELETE, HEAD, OPTIONS, OTHER;

        public static Method of(String name) {
            if (name == null) {
                return OTHER;
            }
            try {
                return Method.valueOf(name.toUpperCase(Locale.US));
            } catch (IllegalArgumentException e) {
                return OTHER;
            }
        }
    }

    public enum Status {
        OK(200), CREATED(201), ACCEPTED(202), NO_CONTENT(204),
        PARTIAL_CONTENT(206), NOT_MODIFIED(304), BAD_REQUEST(400),
        UNAUTHORIZED(401), NOT_FOUND(404), METHOD_NOT_ALLOWED(405),
        CONFLICT(409), PAYLOAD_TOO_LARGE(413),
        RANGE_NOT_SATISFIABLE(416), INTERNAL_ERROR(500),
        SERVICE_UNAVAILABLE(503);

        public final int code;

        Status(int code) {
            this.code = code;
        }
    }

    /** One inbound request. Header names are lower-cased. */
    public static final class Request {
        public final Method method;
        /** Path only, no query string (e.g. "/api/tg/dialogs"). */
        public final String uri;
        public final Map<String, String> parms;
        public final Map<String, String> headers;
        public final byte[] body;
        public final String remoteAddress;

        public Request(Method method, String uri,
                       Map<String, String> parms,
                       Map<String, String> headers,
                       byte[] body, String remoteAddress) {
            this.method = method == null ? Method.OTHER : method;
            this.uri = uri == null ? "/" : uri;
            this.parms = parms == null ? new LinkedHashMap<>() : parms;
            this.headers = headers == null ? new LinkedHashMap<>() : headers;
            this.body = body == null ? new byte[0] : body;
            this.remoteAddress = remoteAddress == null ? "" : remoteAddress;
        }

        public Method getMethod() {
            return method;
        }

        public String getUri() {
            return uri;
        }

        public Map<String, String> getParms() {
            return parms;
        }

        public Map<String, String> getHeaders() {
            return headers;
        }

        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.US));
        }

        public String param(String name) {
            return parms.get(name);
        }

        public InputStream getInputStream() {
            return new ByteArrayInputStream(body);
        }

        public JSONObject jsonBody() throws Exception {
            String text = new String(body, StandardCharsets.UTF_8);
            if (text.trim().isEmpty()) {
                return new JSONObject();
            }
            return new JSONObject(text);
        }
    }

    /** One outbound response: either in-memory bytes or a stream. */
    public static final class Response {
        public int status;
        public String mime;
        public byte[] body;
        public InputStream stream;
        /** Exact stream length, or -1 when unknown. */
        public long streamLength = -1;
        public final LinkedHashMap<String, String> headers =
                new LinkedHashMap<>();

        public Response(int status, String mime, byte[] body) {
            this.status = status;
            this.mime = mime == null ? "application/octet-stream" : mime;
            this.body = body == null ? new byte[0] : body;
        }

        public Response addHeader(String name, String value) {
            if (name != null && value != null) {
                headers.put(name, value);
            }
            return this;
        }

        public static Response newFixedLengthResponse(Status status,
                                                      String mime,
                                                      String text) {
            return new Response(status.code, mime,
                    text == null ? new byte[0]
                            : text.getBytes(StandardCharsets.UTF_8));
        }

        public static Response newFixedLengthResponse(Status status,
                                                      String mime,
                                                      InputStream stream,
                                                      long length) {
            Response response = new Response(status.code, mime, null);
            response.stream = stream;
            response.streamLength = length;
            return response;
        }

        public static Response json(JSONObject body) {
            return json(Status.OK, body);
        }

        public static Response json(Status status, JSONObject body) {
            byte[] bytes = body == null ? new byte[0]
                    : body.toString().getBytes(StandardCharsets.UTF_8);
            Response response = new Response(status.code,
                    "application/json; charset=utf-8", bytes);
            response.addHeader("Cache-Control", "no-store");
            return response;
        }

        public static Response error(Status status, String message) {
            return error(status, null, message);
        }

        /** velo36: every error body is {ok:false, error, code}. */
        public static Response error(Status status, String code,
                                     String message) {
            try {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", message == null ? "failed" : message);
                err.put("code", code == null || code.isEmpty()
                        ? (status == Status.NOT_FOUND ? "not_found"
                                : status == Status.UNAUTHORIZED
                                        ? "unauthorized"
                                        : status == Status.SERVICE_UNAVAILABLE
                                                ? "unavailable"
                                                : status == Status.BAD_REQUEST
                                                        ? "invalid_arguments"
                                                        : "internal_error")
                        : code);
                return json(status, err);
            } catch (Exception e) {
                return newFixedLengthResponse(status, "text/plain", "error");
            }
        }
    }

    /** Implemented by the router; runs on a lane thread, never on CIO. */
    public interface Handler {
        Response handle(Request request) throws Exception;

        /** Lane for a route: see VeloRouter.LANE_* constants. */
        int laneFor(Method method, String uri);
    }
}
