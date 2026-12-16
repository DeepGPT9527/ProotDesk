package dev.prootdesk

import java.io.EOFException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException
import fi.iki.elonen.NanoHTTPD

/** Eight socket workers, zero backlog of handlers; each socket has a five-second read timeout. */
internal class McpBoundedRunner : NanoHTTPD.AsyncRunner {
    private val clients = ConcurrentHashMap.newKeySet<NanoHTTPD.ClientHandler>()
    private val pool = ThreadPoolExecutor(0, 8, 15, TimeUnit.SECONDS, SynchronousQueue(), { runnable ->
        Thread(runnable, "ProotDesk MCP HTTP").apply { isDaemon = true }
    }, ThreadPoolExecutor.AbortPolicy())
    override fun exec(code: NanoHTTPD.ClientHandler) {
        clients.add(code)
        try { pool.execute(code) } catch (_: RejectedExecutionException) { clients.remove(code); code.close() }
    }
    override fun closed(clientHandler: NanoHTTPD.ClientHandler) { clients.remove(clientHandler) }
    override fun closeAll() { clients.toList().forEach { it.close() }; pool.shutdownNow() }
    val activeConnections: Int get() = clients.size
}

/** No form parsing, uploads, cookies, URL credentials or public tunnels. Authentication precedes body consumption. */
class McpHttpServer(
    bindAddress: String, port: Int, private val guard: McpHttpGuard, private val dispatcher: McpDispatcher,
) : NanoHTTPD(bindAddress, port) {
    private val runner = McpBoundedRunner()
    init {
        require(bindAddress in setOf("127.0.0.1", "0.0.0.0"))
        setAsyncRunner(runner)
        // start(5000, ...) sets only the client read timeout. Some hosts leave accept()
        // blocked across close(). NanoHTTPD rechecks isClosed after each accept timeout.
        setServerSocketFactory { java.net.ServerSocket().apply { soTimeout = 1000 } }
    }
    fun startLocal() = start(5000, true)
    val activeConnections: Int get() = runner.activeConnections
    override fun serve(session: IHTTPSession): Response {
        val query = session.queryParameterString.orEmpty()
        val request = McpHttpRequest(session.method.name, session.uri + if (query.isNotEmpty()) "?$query" else "", session.headers)
        val result = dispatcher.handle(request, guard) {
            val size = session.headers["content-length"]!!.toInt()
            val bytes = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val count = session.inputStream.read(bytes, offset, size - offset)
                if (count < 0) throw EOFException("Incomplete MCP request")
                offset += count
            }
            bytes
        }
        val status = object : Response.IStatus {
            override fun getRequestStatus() = result.status
            override fun getDescription() = "${result.status} ${when (result.status) {
                200 -> "OK"; 202 -> "Accepted"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
                404 -> "Not Found"; 405 -> "Method Not Allowed"; 406 -> "Not Acceptable"; 411 -> "Length Required"
                413 -> "Payload Too Large"; 415 -> "Unsupported Media Type"; 429 -> "Too Many Requests"; 503 -> "Service Unavailable"; else -> "Error"
            }}"
        }
        return newFixedLengthResponse(status, "application/json", result.body).apply {
            // Close after every request: no unread unauthorized body can become a pipelined request.
            closeConnection(true)
            addHeader("Cache-Control", "no-store")
            addHeader("X-Content-Type-Options", "nosniff")
            result.headers.forEach { (k, v) -> addHeader(k, v) }
            val origin = session.headers["origin"]
            // Only reflect an Origin that passed the guard; error responses never grant CORS.
            if (origin != null && result.status in setOf(200, 202)) {
                addHeader("Access-Control-Allow-Origin", origin); addHeader("Vary", "Origin")
            }
        }
    }
    override fun stop() { dispatcher.pauseAdmission(); super.stop() }
}
