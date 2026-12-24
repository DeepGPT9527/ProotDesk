package dev.prootdesk

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpProtocolTest {
    private fun fixture() = McpFakeFixture().also { it.store.setPermission(it.feature, McpPermission.READ_ONLY) }
    @Test fun toolsListAcceptsRequestMetadataButRejectsPaginationAndUnknownKeys() {
        val f = fixture()
        fun list(params: String) = JSONObject(f.send("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":$params}""").body)
        assertEquals(1, list("""{"_meta":{"progressToken":"fixture"}}""").getJSONObject("result").getJSONArray("tools").length())
        for (invalid in listOf("""{"cursor":"next"}""", """{"_meta":true}""", """{"unknown":0}"""))
            assertEquals(-32602, list(invalid).getJSONObject("error").getInt("code"))
        assertEquals(0, f.effects.get())
    }
    @Test fun openingShellReportsKnownReasonsWithoutIncludingExceptionDetails() {
        val f = McpFakeFixture(McpFeature.TERMINAL_OPEN, McpOperation.WRITE)
        f.store.setPermission(f.feature, McpPermission.READ_WRITE)
        fun invoke(failure: Exception, name: String = "terminal_open"): String {
            val tool = McpTool(name, "Fixture", f.feature, McpOperation.WRITE, f.schema) { throw failure }
            val dispatcher = McpDispatcher(f.store, listOf(tool))
            val text = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name"}}"""
            val response = dispatcher.handle(f.request(text), f.guard) { text.toByteArray() }
            val result = JSONObject(response.body).getJSONObject("result")
            assertTrue(result.getBoolean("isError"))
            assertFalse(response.body.contains("private-path"))
            return result.getJSONArray("content").getJSONObject(0).getString("text")
        }
        for (problem in ShellProblem.entries) {
            assertEquals(problem.description, invoke(ShellUnavailable(problem, Exception("private-path"))))
        }
        for (name in listOf("terminal_open", "terminal_exec", "files_list", "container_config_write", "container_start")) {
            assertTrue(invoke(MappingSourceUnavailable("private-path"), name).contains("Restore the original"))
            assertTrue(invoke(IllegalStateException("private-path", MappingSourceUnavailable("private-path")), name).contains("Edit configuration"))
        }
        assertTrue(invoke(IllegalArgumentException("private-path")).startsWith("Engine operation failed"))
        assertTrue(invoke(IllegalArgumentException("private-path expected SHA256 mismatch"), "file_write")
            .startsWith("Engine operation failed"))
        assertTrue(invoke(OperationRejected(OperationProblem.RESTART_REQUIRED, "private-path"), "container_config_write")
            .contains("restart=true"))
        assertTrue(invoke(BrowserFileFailure(R.string.files_unknown), "file_write").startsWith("Engine operation failed"))
    }
    @Test fun passwordlessAllowsRequestsWithoutAuthorization() {
        val f = fixture(); f.store.setToken("")
        assertFalse(f.request("{}").headers.containsKey("authorization"))
        assertEquals(200, f.send().status); assertEquals(1, f.effects.get())
    }
    @Test fun passwordlessStillRejectsBadHostAndOriginBeforeBody() {
        val f = fixture(); f.store.setToken("")
        assertEquals(403, f.send(extra = mapOf("host" to "attacker.invalid:9108")).status)
        assertEquals(403, f.send(extra = mapOf("origin" to "https://stranger.invalid")).status)
        assertEquals(403, f.send(extra = mapOf("origin" to "null")).status)
        assertEquals(0, f.bodies.get()); assertEquals(0, f.effects.get())
        f.store.setBrowserOrigins(setOf("https://agent.example"))
        assertEquals(200, f.send(extra = mapOf("origin" to "https://agent.example")).status)
    }
    @Test fun settingPasswordDuringBodyReadCancelsPasswordlessAdmission() {
        val f = fixture(); f.store.setToken("")
        val text = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"fixture"}}"""
        val response = f.dispatcher.handle(f.request(text), f.guard) {
            f.store.setToken("new-fixture-token"); text.toByteArray()
        }
        assertEquals(0, f.effects.get())
        assertEquals(-32002, JSONObject(response.body).getJSONObject("error").getInt("code"))
        assertEquals(401, f.send(extra = mapOf("authorization" to "")).status)
        assertEquals(200, f.send().status)
    }
    @Test fun noAuthDoesNotReadBodyOrCauseEffects() { val f = fixture(); assertEquals(401, f.send(extra = mapOf("authorization" to "")).status); assertEquals(0, f.bodies.get()); assertEquals(0, f.effects.get()) }
    @Test fun badTokenDoesNotReadBody() { val f = fixture(); assertEquals(401, f.send(extra = mapOf("authorization" to "Bearer invalid-fixture-token")).status); assertEquals(0, f.bodies.get()) }
    @Test fun queryTokenDoesNotAuthenticate() { val f = fixture(); assertEquals(401, f.send(extra = mapOf("authorization" to ""), path = "/mcp?token=fixture-only").status); assertEquals(0, f.bodies.get()) }
    @Test fun evenAuthenticatedQueryIsRejected() { val f = fixture(); assertEquals(404, f.send(path = "/mcp?token=fixture-only").status); assertEquals(0, f.effects.get()) }
    @Test fun strangerOriginDeniedBeforeBody() { val f = fixture(); assertEquals(403, f.send(extra = mapOf("origin" to "https://stranger.invalid")).status); assertEquals(0, f.bodies.get()) }
    @Test fun nullOriginDenied() { val f = fixture(); assertEquals(403, f.send(extra = mapOf("origin" to "null")).status) }
    @Test fun exactLocalOriginCanBeExplicitlyAllowed() { val f = fixture(); f.store.setBrowserOrigins(setOf("https://agent.example")); assertEquals(200, f.send(extra = mapOf("origin" to "https://agent.example")).status); assertEquals(1, f.effects.get()); assertEquals(403, f.send(extra = mapOf("origin" to "https://agent.example.attacker.invalid")).status) }
    @Test fun preflightOnlyForAllowedOriginAndHeaders() {
        val f = fixture(); val headers = mapOf("origin" to "https://agent.example", "authorization" to "", "access-control-request-method" to "POST", "access-control-request-headers" to "authorization,content-type")
        assertEquals(403, f.send(extra = headers, method = "OPTIONS").status)
        f.store.setBrowserOrigins(setOf("https://agent.example")); assertEquals(204, f.send(extra = headers, method = "OPTIONS").status)
        assertEquals(0, f.bodies.get()); assertEquals(0, f.effects.get())
        assertEquals(403, f.send(extra = headers + ("access-control-request-headers" to "unknown-header"), method = "OPTIONS").status)
    }
    @Test fun dnsRebindingHostDenied() { val f = fixture(); for (host in listOf("attacker.invalid:9108", "127.0.0.1.attacker.invalid:9108", "localhost.attacker:9108", "localhost:9108@attacker.invalid:9108", "127.0.0.1:9109")) assertEquals(403, f.send(extra = mapOf("host" to host)).status); assertEquals(0, f.bodies.get()) }
    @Test fun lanRequiresExplicitBindAndLocalNumericAddress() {
        val f = fixture(); assertEquals(403, f.send(extra = mapOf("host" to "192.168.5.10:9108")).status)
        // Pure fake address fixture only; never starts a LAN socket.
        f.store.configureListener(9108, true)
        assertEquals(200, f.send(extra = mapOf("host" to "192.168.5.10:9108")).status)
        assertEquals(403, f.send(extra = mapOf("host" to "192.168.5.11:9108")).status)
    }
    @Test fun networkLossRejectsLanBeforeReadingBodyAndLoopbackSurvives() {
        val f = fixture()
        f.store.configureListener(9108, true)
        var offline = true
        val guard = McpHttpGuard(f.store) {
            if (offline) throw java.net.SocketException("private network detail")
            setOf("192.168.5.10")
        }
        val rpc = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"fixture"}}"""
        fun send(host: String) = f.dispatcher.handle(f.request(rpc, mapOf("host" to host)), guard) {
            f.bodies.incrementAndGet(); rpc.toByteArray()
        }
        val failed = send("192.168.5.10:9108")
        assertEquals(503, failed.status)
        assertFalse(failed.body.contains("private"))
        assertEquals(0, f.bodies.get())
        assertEquals(0, f.dispatcher.activeCalls)
        assertEquals(200, send("127.0.0.1:9108").status)
        offline = false
        assertEquals(200, send("192.168.5.10:9108").status)
        assertEquals(2, f.effects.get())
    }
    @Test fun journalFailureDoesNotTurnCommittedActionIntoARetryOrLeakDetails() {
        val f = fixture()
        val rpc = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"fixture"}}"""
        val dispatcher = McpDispatcher(f.store, listOf(f.tool), audit = { throw java.io.IOException("private") })
        val response = dispatcher.handle(f.request(rpc), f.guard) { rpc.toByteArray() }
        assertEquals(200, response.status)
        assertFalse(response.body.contains("private"))
        assertFalse(JSONObject(response.body).getJSONObject("result").getBoolean("isError"))
        assertEquals(1, f.effects.get())
        assertEquals(0, dispatcher.activeCalls)
    }
    @Test fun oversizedRejectedBeforeBody() { val f = fixture(); assertEquals(413, f.send(extra = mapOf("content-length" to (MCP_MAX_BODY + 1).toString())).status); assertEquals(0, f.bodies.get()) }
    @Test fun contentLengthAndTypeRequired() { val f = fixture(); assertEquals(411, f.send(extra = mapOf("content-length" to "")).status); assertEquals(415, f.send(extra = mapOf("content-type" to "text/plain")).status); assertEquals(0, f.bodies.get()) }
    @Test fun chunkedRequestsRejected() { val f = fixture(); assertEquals(400, f.send(extra = mapOf("transfer-encoding" to "chunked")).status); assertEquals(0, f.bodies.get()) }
    @Test fun sseGetAndDeleteAre405() { val f = fixture(); assertEquals(405, f.send(method = "GET").status); assertEquals(405, f.send(method = "DELETE").status); assertEquals(0, f.bodies.get()) }
    @Test fun initializeNegotiatesStableVersions() {
        val f = fixture()
        for (version in McpDispatcher.versions + "future") {
            val request = JSONObject().put("jsonrpc", "2.0").put("id", "init").put("method", "initialize").put("params", JSONObject().put("protocolVersion", version).put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "fixture").put("version", "1")))
            val result = JSONObject(f.send(request.toString()).body).getJSONObject("result")
            assertEquals(if (version in McpDispatcher.versions) version else McpDispatcher.versions.first(), result.getString("protocolVersion"))
        }
        assertEquals(0, f.effects.get())
    }
    @Test fun initializeReportsInjectedArtifactVersionWithoutAndroidDependency() {
        val f = fixture()
        val dispatcher = McpDispatcher(f.store, listOf(f.tool), serverVersion = "fixture-9.8.7")
        val text = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"fixture","version":"1"}}}"""
        val result = JSONObject(dispatcher.handle(f.request(text), f.guard) { text.toByteArray() }.body).getJSONObject("result")
        assertEquals("fixture-9.8.7", result.getJSONObject("serverInfo").getString("version"))
        assertEquals("ProotDesk", result.getJSONObject("serverInfo").getString("name"))
        assertEquals(0, f.effects.get())
    }
    @Test fun dispatcherWithoutHostVersionNeverClaimsAnInstalledRelease() {
        val f = fixture()
        val result = JSONObject(f.send("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{}}}""").body).getJSONObject("result")
        assertEquals("unknown", result.getJSONObject("serverInfo").getString("version"))
    }
    @Test fun initializeExplainsImplementedProotCapabilitiesAndAlternatives() {
        val f = fixture()
        val result = JSONObject(f.send("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{}}}""").body).getJSONObject("result")
        val instructions = result.getString("instructions")
        for (text in listOf("PRoot", "not a Docker daemon or VM", "no independent network namespace", "Docker -p port forwarding", "unused phone port", "CMD overrides preserve ENTRYPOINT", "Env and Workdir are supported", "bind mappings and persistent volumes are supported", "next starts", "stop/restart acknowledgement", "not Android root or privilege elevation", "seccomp and cgroup", "real Docker host", "Local UI alone", "not a shell sandbox", "cannot undo committed writes")) {
            assertTrue("Missing capability/boundary: $text", instructions.contains(text))
        }
        assertEquals(0, f.effects.get())
    }
    @Test fun unsupportedHeaderVersionRejectedBeforeBody() { val f = fixture(); assertEquals(400, f.send(extra = mapOf("mcp-protocol-version" to "unsupported")).status); assertEquals(0, f.bodies.get()) }
    @Test fun initializedNotificationIs202WithoutBody() { val f = fixture(); val result = f.send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"); assertEquals(202, result.status); assertEquals("", result.body); assertEquals(0, f.effects.get()) }
    @Test fun noToolCallWithoutRequestId() { val f = fixture(); assertEquals(400, f.send("{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{\"name\":\"fixture\"}}").status); assertEquals(0, f.effects.get()) }
    @Test fun invalidAndUnknownMethodsAreStructuredErrors() { val f = fixture(); assertEquals(-32601, JSONObject(f.send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"security_settings_write\"}").body).getJSONObject("error").getInt("code")); assertEquals(0, f.effects.get()) }
    @Test fun securitySettingsCannotBeRemoteChanged() {
        val f = fixture(); val before = f.store.settings.value; val generation = f.store.generation()
        for (name in listOf("settings_write", "mcp_start", "token_rotate", "permissions_write", "agent_url_write")) {
            f.send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"$name\",\"arguments\":{\"lan\":true}}}")
        }
        assertEquals(before, f.store.settings.value); assertEquals(generation, f.store.generation()); assertEquals(0, f.effects.get())
    }
    @Test fun invalidArgumentsDoNotExecute() { val f = fixture(); for (arguments in listOf("[]", "null", "{\"unknown\":true}")) f.send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"fixture\",\"arguments\":$arguments}}"); assertEquals(0, f.effects.get()) }
    @Test fun batchEntirelyRejected() { val f = fixture(); assertEquals(400, f.send("[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"fixture\"}}]").status); assertEquals(0, f.effects.get()) }
    @Test fun strictJsonRejectsLenientSyntaxAndTrailingData() { val f = fixture(); for (text in listOf("{jsonrpc:'2.0'}", "{} trailing", "{\"a\":1,}", "{\"a\":01}", "{\"a\":NaN}", "{\"a\":1,\"a\":2}", "{\"a\":1,\"\\u0061\":2}")) assertEquals(400, f.send(text).status); assertEquals(0, f.effects.get()) }
    @Test fun malformedUtf8Rejected() { val f = fixture(); val bytes = byteArrayOf(0xc3.toByte(), 0x28); val result = f.dispatcher.handle(f.request("{}"), f.guard) { bytes }; assertEquals(400, result.status) }
    @Test fun tokenRotateAndRevokeInvalidateOldAuthorization() {
        val f = fixture(); val request = f.request("{}"); f.store.rotateToken()
        assertEquals(401, f.dispatcher.handle(request, f.guard) { fail("body must not be read"); byteArrayOf() }.status)
        f.store.revokeToken(); assertFalse(f.store.hasToken()); assertEquals(401, f.send().status)
    }
    @Test fun persistedPrivateStoreContainsOnlyOwnSettingsAndRevocationPersists() {
        val root = FilesForMcpTests.temp(); val file = File(root, "mcp.json")
        val s = McpAccessStore(file); assertEquals(9108, s.settings.value.port); assertFalse(s.settings.value.lan)
        s.revokeToken(); val reload = McpAccessStore(file); assertFalse(reload.hasToken()); assertTrue(reload.settings.value.permissions.values.all { it == McpPermission.OFF })
        FilesForMcpTests.clean(root)
    }
    @Test fun auditDoesNotIncludeBodyOrCredentials() { val f = fixture(); f.send(); assertEquals(listOf("MCP fixture started", "MCP fixture completed"), f.audit); assertFalse(f.audit.any { it.contains("Bearer") || it.contains("arguments") }) }
    @Test fun localRevocationCancelsInFlightAndFinallyCleansResources() {
        val store = McpAccessStore().also { it.setToken("direct-dispatch-fixture-token") }; store.setPermission(McpFeature.FILE_READ, McpPermission.READ_ONLY)
        val entered = CountDownLatch(1); val closed = AtomicBoolean(false)
        val schema = McpFakeFixture().schema
        val tool = McpTool("wait", "fixture", McpFeature.FILE_READ, McpOperation.READ, schema) { try { entered.countDown(); awaitCancellation() } finally { closed.set(true) } }
        val dispatcher = McpDispatcher(store, listOf(tool), 5000); val f = McpFakeFixture()
        val text = "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"wait\"}}"
        val request = f.request(text).copy(headers = f.request(text).headers + ("authorization" to "Bearer ${store.tokenForLocalCopy()}"))
        val pool = Executors.newSingleThreadExecutor()
        try { val result = pool.submit<McpHttpResult> { dispatcher.handle(request, McpHttpGuard(store)) { text.toByteArray() } }; assertTrue(entered.await(2, TimeUnit.SECONDS)); store.revokeToken(); assertEquals(-32002, JSONObject(result.get(3, TimeUnit.SECONDS).body).getJSONObject("error").getInt("code")); assertTrue(closed.get()); assertEquals(0, dispatcher.activeCalls) }
        finally { pool.shutdownNow() }
    }
    @Test fun boundedConcurrencyAdmitsOnlyFourCalls() {
        val store = McpAccessStore().also { it.setToken("direct-dispatch-fixture-token") }; store.setPermission(McpFeature.FILE_READ, McpPermission.READ_ONLY)
        val entered = CountDownLatch(4)
        val tool = McpTool("wait", "fixture", McpFeature.FILE_READ, McpOperation.READ, McpFakeFixture().schema) { entered.countDown(); awaitCancellation() }
        val dispatcher = McpDispatcher(store, listOf(tool), 5000); val f = McpFakeFixture()
        val text = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"wait\"}}"
        val request = f.request(text).copy(headers = f.request(text).headers + ("authorization" to "Bearer ${store.tokenForLocalCopy()}"))
        val pool = Executors.newFixedThreadPool(4)
        try { val running = (1..4).map { pool.submit<McpHttpResult> { dispatcher.handle(request, McpHttpGuard(store)) { text.toByteArray() } } }; assertTrue(entered.await(2, TimeUnit.SECONDS)); assertEquals(429, dispatcher.handle(request, McpHttpGuard(store)) { fail("busy body"); byteArrayOf() }.status); dispatcher.cancelInFlight(); running.forEach { it.get(3, TimeUnit.SECONDS) }; assertEquals(0, dispatcher.activeCalls) }
        finally { dispatcher.cancelInFlight(); pool.shutdownNow() }
    }
    @Test fun timeoutKeepsRequestIdAndClosesAction() {
        val store = McpAccessStore().also { it.setToken("direct-dispatch-fixture-token") }; store.setPermission(McpFeature.FILE_READ, McpPermission.READ_ONLY)
        val closed = AtomicBoolean(false); val tool = McpTool("wait", "fixture", McpFeature.FILE_READ, McpOperation.READ, McpFakeFixture().schema) { try { awaitCancellation() } finally { closed.set(true) } }
        val dispatcher = McpDispatcher(store, listOf(tool), 50); val f = McpFakeFixture()
        val text = "{\"jsonrpc\":\"2.0\",\"id\":42,\"method\":\"tools/call\",\"params\":{\"name\":\"wait\"}}"
        val request = f.request(text).copy(headers = f.request(text).headers + ("authorization" to "Bearer ${store.tokenForLocalCopy()}"))
        val result = JSONObject(dispatcher.handle(request, McpHttpGuard(store)) { text.toByteArray() }.body)
        assertEquals(42, result.getInt("id")); assertEquals(-32001, result.getJSONObject("error").getInt("code")); assertTrue(closed.get())
    }
}
internal object FilesForMcpTests {
    fun temp(): File = java.nio.file.Files.createTempDirectory("mcp-only-fixture-").toFile()
    fun clean(root: File) { require(root.name.startsWith("mcp-only-fixture-")); root.deleteRecursively() }
}
