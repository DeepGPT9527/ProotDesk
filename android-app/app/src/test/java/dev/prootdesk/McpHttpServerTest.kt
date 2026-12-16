package dev.prootdesk

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpHttpServerTest {
    private class Fixture(action: (suspend (JSONObject) -> Any?)? = null) : java.io.Closeable {
        val store = McpAccessStore()
        val effects = AtomicInteger()
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val tool = McpTool("fixture", "Synthetic only", McpFeature.FILE_READ, McpOperation.READ, McpFakeFixture().schema,
            action = action ?: { effects.incrementAndGet(); JSONObject().put("ok", true) })
        val dispatcher = McpDispatcher(store, listOf(tool), 3000)
        val server: McpHttpServer
        init { store.configureListener(port, false); store.setPermission(tool.feature, McpPermission.READ_ONLY); server = McpHttpServer("127.0.0.1", port, McpHttpGuard(store), dispatcher); server.startLocal() }
        fun request(body: String = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"fixture\"}}", auth: Boolean = true,
            method: String = "POST", origin: String? = null, length: Int = body.toByteArray().size, sendBody: Boolean = true, host: String = "127.0.0.1:$port", bearer: String? = store.tokenForLocalCopy()): String {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2000
                val headers = "$method /mcp HTTP/1.1\r\nHost: $host\r\nContent-Type: application/json\r\nContent-Length: $length\r\n" +
                    if (auth && bearer != null) "Authorization: Bearer $bearer\r\n" else ""
                val message = headers + (origin?.let { "Origin: $it\r\n" } ?: "") + "Connection: close\r\n\r\n" + if (sendBody) body else ""
                socket.getOutputStream().write(message.toByteArray()); socket.getOutputStream().flush()
                return socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
        }
        override fun close() = server.stop()
    }
    @Test fun passwordlessFixtureUsesJsonHttpResponseWithoutAuthorization() { Fixture().use { f -> val response = f.request(auth = false); assertTrue(response.startsWith("HTTP/1.1 200")); assertTrue(response.contains("application/json")); assertEquals(1, f.effects.get()) } }
    @Test fun unauthenticatedDoesNotWaitForDeclaredBody() { Fixture().use { f -> f.store.setToken("fixture-required-token"); val response = f.request(auth = false, length = 900000, sendBody = false); assertTrue(response.startsWith("HTTP/1.1 401")); assertEquals(0, f.effects.get()) } }
    @Test fun singleCharacterAndLongTokensWorkOverRealHttp() {
        Fixture().use { f ->
            for (token in listOf("a", "L".repeat(512))) {
                f.store.setToken(token)
                assertTrue(f.request(auth = false).startsWith("HTTP/1.1 401"))
                assertTrue(f.request().startsWith("HTTP/1.1 200"))
            }
            assertEquals(2, f.effects.get())
            f.store.setToken("")
            assertTrue(f.request(auth = false).startsWith("HTTP/1.1 200"))
            assertEquals(3, f.effects.get())
            f.store.setToken("first-fixture-token")
            assertTrue(f.request().startsWith("HTTP/1.1 200"))
            f.store.setToken("second-fixture-token")
            assertTrue(f.request(bearer = "first-fixture-token").startsWith("HTTP/1.1 401"))
            assertTrue(f.request().startsWith("HTTP/1.1 200"))
            assertEquals(5, f.effects.get())
        }
    }
    @Test fun passwordlessHttpStillRejectsHostAndOrigin() {
        Fixture().use { f ->
            assertTrue(f.request(auth = false, host = "attacker.invalid:${f.port}").startsWith("HTTP/1.1 403"))
            assertTrue(f.request(auth = false, origin = "https://stranger.invalid").startsWith("HTTP/1.1 403"))
            assertEquals(0, f.effects.get())
        }
    }
    @Test fun oversizedDoesNotWaitForBody() { Fixture().use { f -> val response = f.request(length = MCP_MAX_BODY + 1, sendBody = false); assertTrue(response.startsWith("HTTP/1.1 413")); assertEquals(0, f.effects.get()) } }
    @Test fun originIsDeniedAndNotReflected() { Fixture().use { f -> val response = f.request(origin = "https://stranger.invalid"); assertTrue(response.startsWith("HTTP/1.1 403")); assertFalse(response.contains("Access-Control-Allow-Origin")); assertEquals(0, f.effects.get()) } }
    @Test fun getSseReturns405AndAllowPost() { Fixture().use { f -> val response = f.request(method = "GET"); assertTrue(response.startsWith("HTTP/1.1 405")); assertTrue(response.contains("Allow: POST")); assertEquals(0, f.effects.get()) } }
    @Test fun stoppedServerCancelsActionAndClosesSocket() {
        val entered = CountDownLatch(1); val closed = CountDownLatch(1)
        val f = Fixture { try { entered.countDown(); awaitCancellation() } finally { closed.countDown() } }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val request = executor.submit { runCatching { f.request() } }
            assertTrue(entered.await(2, TimeUnit.SECONDS)); f.close()
            assertTrue(closed.await(2, TimeUnit.SECONDS)); request.get(2, TimeUnit.SECONDS)
            kotlinx.coroutines.runBlocking { assertTrue(f.dispatcher.awaitQuiescence(2000)) }
            assertEquals(0, f.dispatcher.activeCalls)
        } finally { f.close(); executor.shutdownNow() }
    }
}
