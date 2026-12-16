package tw.nekomimi.nekogram.settings

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.contentLength
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.telegram.messenger.FileLog
import java.util.Locale
import java.util.concurrent.ExecutorService

/**
 * Phone-side HTTP engine for VeloGram (velo32): Ktor CIO, replacing
 * NanoHTTPD 2.3.1.
 *
 * Why Ktor CIO: it is a maintained, coroutine-based, non-blocking
 * embedded server (no thread-per-connection), pure Kotlin/JVM with no
 * native libraries, and the app already ships Ktor client 3.3.0 +
 * kotlinx-coroutines, so the server artifacts align with versions
 * already in the APK. Netty/Undertow/Jetty would add a much larger
 * Java-EE-flavoured dependency tree (and Netty native transports);
 * OkHttp has no server outside MockWebServer (a test library).
 *
 * Threading model: CIO accepts and parses connections on its own
 * event loops and never runs Telegram work. Every request is handed
 * to one of four bounded lane executors owned by [VeloMcpServer]:
 * commands, media/avatar streaming, changes long-poll, and MCP waits.
 * A slow media download or a 25 s long-poll therefore cannot starve
 * API commands, which was the main velo30 slowness. The health route
 * runs inline on the CIO dispatcher and answers immediately.
 */
object VeloHttpServer {

    private const val MAX_BODY_SEND_MEDIA = 256L * 1024 * 1024
    private const val MAX_BODY_MCP = 128L * 1024 * 1024
    private const val MAX_BODY_TOOL = 64L * 1024 * 1024
    private const val MAX_BODY_DEFAULT = 16L * 1024 * 1024

    class Running internal constructor(
        private val stopAction: () -> Unit
    ) {
        fun stop() {
            try {
                stopAction()
            } catch (e: Throwable) {
                FileLog.e(e)
            }
        }
    }

    @JvmStatic
    fun start(
        port: Int,
        handler: VeloHttp.Handler,
        commandLane: ExecutorService,
        mediaLane: ExecutorService,
        longPollLane: ExecutorService,
        mcpLane: ExecutorService
    ): Running {
        val commandDispatcher = commandLane.asCoroutineDispatcher()
        val mediaDispatcher = mediaLane.asCoroutineDispatcher()
        val longPollDispatcher = longPollLane.asCoroutineDispatcher()
        val mcpDispatcher = mcpLane.asCoroutineDispatcher()

        val server = embeddedServer(CIO, port = port, host = "0.0.0.0") {
            intercept(ApplicationCallPipeline.Call) {
                try {
                    handleCall(
                        call, handler,
                        commandDispatcher, mediaDispatcher,
                        longPollDispatcher, mcpDispatcher
                    )
                } catch (e: Throwable) {
                    FileLog.e(e)
                    try {
                        if (!call.response.isCommitted) {
                            call.respondBytes(
                                "{\"ok\":false,\"error\":\"internal error\"}"
                                    .toByteArray(Charsets.UTF_8),
                                ContentType.Application.Json,
                                HttpStatusCode.InternalServerError
                            )
                        }
                    } catch (ignored: Throwable) {
                        // Connection already gone; nothing honest to send.
                    }
                }
                finish()
            }
        }
        server.start(wait = false)
        return Running {
            // Short grace period: in-flight media streams are cut so a
            // settings toggle-off never hangs waiting for a download.
            server.stop(300, 1500)
        }
    }

    private suspend fun handleCall(
        call: io.ktor.server.application.ApplicationCall,
        handler: VeloHttp.Handler,
        commandDispatcher: kotlinx.coroutines.CoroutineDispatcher,
        mediaDispatcher: kotlinx.coroutines.CoroutineDispatcher,
        longPollDispatcher: kotlinx.coroutines.CoroutineDispatcher,
        mcpDispatcher: kotlinx.coroutines.CoroutineDispatcher
    ) {
        val method = VeloHttp.Method.of(call.request.httpMethod.value)
        val uri = call.request.path()

        val maxBody = when {
            uri == "/api/tg/send_media" -> MAX_BODY_SEND_MEDIA
            uri == "/mcp" || uri == "/" && method == VeloHttp.Method.POST ->
                MAX_BODY_MCP
            uri == "/api/tg/tool" -> MAX_BODY_TOOL
            else -> MAX_BODY_DEFAULT
        }
        val declaredLength = call.request.contentLength() ?: -1L
        if (declaredLength > maxBody) {
            call.respondBytes(
                ("{\"ok\":false,\"error\":\"request body too large\"}")
                    .toByteArray(Charsets.UTF_8),
                ContentType.Application.Json,
                HttpStatusCode.PayloadTooLarge
            )
            return
        }
        val body: ByteArray = if (
            method == VeloHttp.Method.POST || method == VeloHttp.Method.PUT ||
            method == VeloHttp.Method.PATCH
        ) {
            val received = call.receive<ByteArray>()
            if (received.size.toLong() > maxBody) {
                call.respondBytes(
                    ("{\"ok\":false,\"error\":\"request body too large\"}")
                        .toByteArray(Charsets.UTF_8),
                    ContentType.Application.Json,
                    HttpStatusCode.PayloadTooLarge
                )
                return
            }
            received
        } else {
            ByteArray(0)
        }

        val parms = LinkedHashMap<String, String>()
        for ((name, values) in call.request.queryParameters.entries()) {
            if (values.isNotEmpty()) {
                parms[name] = values[0]
            }
        }
        val headers = LinkedHashMap<String, String>()
        for ((name, values) in call.request.headers.entries()) {
            if (values.isNotEmpty()) {
                headers[name.lowercase(Locale.US)] = values[0]
            }
        }
        // NanoHTTPD exposed the peer as a synthetic header; handlers and
        // the MCP stats still read it from there.
        val remote = try {
            call.request.local.remoteHost
        } catch (e: Throwable) {
            ""
        }
        if (remote.isNotEmpty()) {
            headers["remote-address"] = remote
        }

        val request = VeloHttp.Request(method, uri, parms, headers, body, remote)
        val lane = handler.laneFor(method, uri)
        val dispatcher = when (lane) {
            VeloRouter.LANE_MEDIA -> mediaDispatcher
            VeloRouter.LANE_LONGPOLL -> longPollDispatcher
            VeloRouter.LANE_MCP -> mcpDispatcher
            VeloRouter.LANE_FAST -> null
            else -> commandDispatcher
        }
        val response: VeloHttp.Response = if (dispatcher == null) {
            handler.handle(request)
        } else {
            withContext(dispatcher) { handler.handle(request) }
        }
        writeResponse(call, method, response, dispatcher ?: mediaDispatcher)
    }

    private suspend fun writeResponse(
        call: io.ktor.server.application.ApplicationCall,
        method: VeloHttp.Method,
        response: VeloHttp.Response,
        streamDispatcher: kotlinx.coroutines.CoroutineDispatcher
    ) {
        for ((name, value) in response.headers) {
            // The engine owns connection framing; a handler-supplied
            // Connection/Content-Length would corrupt keep-alive.
            if (name.equals("Connection", ignoreCase = true) ||
                name.equals("Content-Length", ignoreCase = true)
            ) {
                continue
            }
            call.response.headers.append(name, value, false)
        }
        val status = HttpStatusCode.fromValue(response.status)
        val contentType = try {
            ContentType.parse(response.mime)
        } catch (e: Throwable) {
            ContentType.Application.OctetStream
        }
        val stream = response.stream
        if (method == VeloHttp.Method.HEAD) {
            try {
                stream?.close()
            } catch (ignored: Throwable) {
            }
            val length = if (stream != null) {
                response.streamLength
            } else {
                (response.body?.size ?: 0).toLong()
            }
            if (length >= 0) {
                call.response.headers.append(
                    "Content-Length", length.toString(), false
                )
            }
            call.respondBytes(ByteArray(0), contentType, status)
            return
        }
        if (stream == null) {
            call.respondBytes(response.body ?: ByteArray(0), contentType, status)
            return
        }
        // Blocking stream reads (file / growing download) run on the
        // request's lane, never on a CIO event-loop thread.
        withContext(streamDispatcher) {
            call.respondOutputStream(
                contentType,
                status,
                if (response.streamLength >= 0) response.streamLength else null
            ) {
                stream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) {
                            break
                        }
                        if (n > 0) {
                            write(buffer, 0, n)
                            flush()
                        }
                    }
                }
            }
        }
    }
}
