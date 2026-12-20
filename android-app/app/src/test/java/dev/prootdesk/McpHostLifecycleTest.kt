package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real loopback listener + real persisted settings, fake Engine process launcher/FGS boundary. */
class McpHostLifecycleTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var context: Context
    private lateinit var engine: Engine
    private lateinit var accessFile: File
    private val hosts = mutableListOf<McpHost>()
    private var failForeground = false

    private class TestContext(private val home: File, private val cache: File, native: File) : ContextWrapper(null) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = home
        override fun getCacheDir(): File = cache
        override fun getApplicationInfo(): ApplicationInfo = info
    }
    @Before fun setup() {
        val home = temp.newFolder("home")
        val native = temp.newFolder("native")
        File(native, "libtalloc.so").writeText("fixture")
        context = TestContext(home, temp.newFolder("cache"), native)
        engine = Engine(context, { throw AssertionError("Listener lifecycle must not launch a container/core process") }, {})
        accessFile = File(home, "mcp/settings.json")
        val port = ServerSocket(0).use { it.localPort }
        McpAccessStore(accessFile).configureListener(port, false)
    }
    private fun host(): McpHost = McpHost(context, engine) {
        if (failForeground) throw IOException("fixture foreground-service failure")
    }.also { hosts.add(it) }
    @After fun teardown() = runBlocking {
        hosts.forEach { it.shutdown() }
        engine.shutdown()
    }
    @Test(timeout = 15000) fun idleListenerSurvivesAcceptTimeoutAndPortCanBeReused() = runBlocking {
        val port = McpAccessStore(accessFile).currentSettings().port
        repeat(3) {
            val current = host()
            current.start()
            if (it == 0) kotlinx.coroutines.delay(1200) // Span one idle accept timeout.
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 2000)
                socket.soTimeout = 2000
                socket.getOutputStream().write("GET /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n".toByteArray())
                // Read through EOF before stopping the listener. Otherwise the test can
                // tear down NanoHTTPD between writing the status line and the body.
                val response = socket.getInputStream().bufferedReader().readText()
                assertTrue(response.startsWith("HTTP/"))
                assertTrue(response.contains("\r\n\r\n"))
            }
            current.shutdown()
            current.shutdown()
            assertFalse(current.running.value)
        }
    }
    @Test fun settingsHomeHandlesUnreadableMcpConfigurationWithoutReplacingIt() {
        accessFile.writeText("{")
        assertNull(settingsMcpHost { host() })
        assertEquals("{", accessFile.readText())
    }
    @Test(timeout = 15000) fun idlePermissionChangesPersistWithoutForegroundRequests() = runBlocking {
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val current = McpHost(context, engine) { requests.incrementAndGet() }.also { hosts.add(it) }
        val rows = permissionRows(current.tools)
        for (mode in listOf(McpPermission.READ_WRITE, McpPermission.READ_ONLY, McpPermission.OFF, McpPermission.OFF)) {
            val plan = McpPermissionPlan(current.access.currentSettings(), "all", rows, mode)
            assertEquals(plan.changes.isNotEmpty(), current.access.applyPermissions(plan.expected, plan.changes))
            kotlinx.coroutines.withTimeout(3000) { current.cleaningUp.first { !it } }
            val saved = McpAccessStore(accessFile).currentSettings()
            assertEquals(plan.after, current.tools.count { saved.permits(it.feature, it.operation) })
            assertFalse(current.needsForeground())
        }
        current.access.setPermission(McpFeature.IMAGES_LIST, McpPermission.READ_ONLY)
        current.shutdown()
        assertEquals(0, requests.get())
    }
    @Test(timeout = 15000) fun activePermissionCleanupKeepsForegroundUntilManualStop() = runBlocking {
        val requests = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        lateinit var current: McpHost
        current = McpHost(context, engine) { requests.add(current.needsForeground()) }.also { hosts.add(it) }
        current.start()
        val plan = McpPermissionPlan(current.access.currentSettings(), "all", permissionRows(current.tools), McpPermission.READ_ONLY)
        assertTrue(current.access.applyPermissions(plan.expected, plan.changes))
        kotlinx.coroutines.withTimeout(3000) { current.cleaningUp.first { !it } }
        assertTrue(current.running.value)
        assertTrue(requests.isNotEmpty() && requests.all { it })
        current.stop()
        kotlinx.coroutines.withTimeout(3000) {
            while (requests.last()) kotlinx.coroutines.delay(10)
        }
        assertFalse(current.running.value)
        assertFalse(current.needsForeground())
    }
    @Test(timeout = 15000) fun nextCleanupCanStartDuringPriorForegroundCallback() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blockOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var current: McpHost
        current = McpHost(context, engine) {
            if (!current.cleaningUp.value && blockOnce.compareAndSet(true, false)) {
                entered.countDown()
                release.await(8, java.util.concurrent.TimeUnit.SECONDS)
            }
        }.also { hosts.add(it) }
        try {
            current.start()
            blockOnce.set(true)
            current.access.setPermission(McpFeature.IMAGES_LIST, McpPermission.READ_ONLY)
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            current.access.setPermission(McpFeature.IMAGES_LIST, McpPermission.OFF)
            kotlinx.coroutines.withTimeout(4000) { while (current.cleaningUp.value) kotlinx.coroutines.delay(10) }
        } finally { release.countDown() }
    }
    @Test(timeout = 15000) fun notificationStopRunsOffCallerAndAlwaysRequestsContainerStopOnce() = runBlocking {
        val coordinator = NotificationStop(this)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val caller = Thread.currentThread()
        val reports = java.util.concurrent.CopyOnWriteArrayList<String>()
        val stops = java.util.concurrent.atomic.AtomicInteger()
        fun request() = coordinator.request(stopMcp = {
            assertNotSame(caller, Thread.currentThread())
            entered.countDown()
            release.await(8, java.util.concurrent.TimeUnit.SECONDS)
            throw IOException("fixture persistence failure")
        }, stopContainers = { stops.incrementAndGet() }, report = { reports.add(it) })
        try {
            request()
            assertTrue(entered.await(4, java.util.concurrent.TimeUnit.SECONDS))
            request()
        } finally { release.countDown() }
        kotlinx.coroutines.withTimeout(4000) { while (stops.get() == 0) kotlinx.coroutines.delay(10) }
        assertEquals(1, reports.size)
        assertEquals(1, stops.get())
    }
    @Test fun manualStartDoesNotEnableAutoStartOnNextOpen() = runBlocking {
        val first = host()
        first.start()
        assertTrue(first.running.value)
        assertFalse(first.access.currentSettings().autoStartOnOpen)
        first.shutdown()
        val second = host()
        second.restoreIfEnabled()
        assertFalse(second.running.value)
    }
    @Test fun freshInstallRemainsOffAndDoesNotChangeToken() {
        val token = McpAccessStore(accessFile).tokenForLocalCopy()
        val host = host()
        host.restoreIfEnabled()
        assertFalse(host.running.value)
        assertFalse(host.access.currentSettings().enabled)
        assertEquals(token, host.access.tokenForLocalCopy())
    }
    @Test fun successfulStartIsRestoredAcrossHostRecreationWithTheSameToken() = runBlocking {
        McpAccessStore(accessFile).setToken("persisted-fixture-token")
        val first = host()
        first.access.setAutoStartOnOpen(true)
        first.start()
        val token = first.access.tokenForLocalCopy()
        assertTrue(McpAccessStore(accessFile).currentSettings().enabled)
        first.shutdown()
        val second = host()
        assertFalse(second.running.value) // construction alone never binds
        second.restoreIfEnabled()
        assertTrue(second.running.value)
        assertEquals(token, second.access.tokenForLocalCopy())
        assertTrue(second.access.authenticates("Bearer $token"))
        val epoch = second.access.generation()
        second.restoreIfEnabled() // activity recreation is idempotent
        assertEquals(epoch, second.access.generation())
        assertTrue(second.running.value)
    }
    @Test fun listenerReconfigurationStopsCurrentServiceButPreservesAutoStartPreference() = runBlocking {
        val first = host()
        first.access.setAutoStartOnOpen(true)
        first.start()
        val nextPort = ServerSocket(0).use { it.localPort }
        first.access.configureListener(nextPort, false)
        assertFalse(first.running.value)
        assertTrue(first.access.currentSettings().autoStartOnOpen)
        first.shutdown()
        val second = host()
        second.restoreIfEnabled()
        assertTrue(second.running.value)
    }
    @Test fun manualStopStillClosesListenerWhenPreferencesCannotBeSaved() {
        val current = host()
        current.access.setAutoStartOnOpen(true)
        current.start()
        val previous = current.access.currentSettings()
        assertTrue(File(accessFile.parentFile, accessFile.name + ".tmp").mkdir())
        assertTrue(runCatching { current.stop() }.isFailure)
        assertFalse(current.running.value)
        assertEquals(previous, current.access.currentSettings())
        assertEquals(previous, McpAccessStore(accessFile).currentSettings())
    }
    @Test(timeout = 15000) fun failedStopCannotReopenOnRotationAndLaterRetryPersists() = runBlocking {
        val current = host()
        current.setAutoStartOnOpen(true)
        current.start()
        val blocker = File(accessFile.parentFile, "settings.json.tmp")
        assertTrue(blocker.mkdir())
        assertThrows(IOException::class.java) { current.stop() }
        kotlinx.coroutines.withTimeout(4000) { current.cleaningUp.first { !it } }
        assertFalse(current.running.value)
        assertTrue(current.stopPending.value)
        assertTrue(current.access.currentSettings().autoStartOnOpen)
        assertTrue(blocker.delete())
        current.restoreIfEnabled()
        assertFalse(current.running.value)
        current.stop()
        assertFalse(current.stopPending.value)
        assertFalse(McpAccessStore(accessFile).currentSettings().autoStartOnOpen)
        current.shutdown()
        val reopened = host()
        reopened.restoreIfEnabled()
        assertFalse(reopened.running.value)
    }

    @Test(timeout = 15000) fun promotionTimeoutKeepsAdmissionPausedClosesThePortAndAllowsRetry() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blockOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        val current = McpHost(context, engine) {
            if (blockOnce.compareAndSet(true, false)) {
                entered.countDown()
                release.await(7, java.util.concurrent.TimeUnit.SECONDS)
                throw java.util.concurrent.TimeoutException("private")
            }
        }.also { hosts.add(it) }
        val port = current.access.currentSettings().port
        val start = java.util.concurrent.FutureTask { runCatching { current.start() }.exceptionOrNull() }
        Thread(start).start()
        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(current.running.value)
            assertFalse(McpAccessStore(accessFile).currentSettings().enabled)
            assertEquals(503, post(port, """{"jsonrpc":"2.0","id":1,"method":"ping"}""").first)
        } finally { release.countDown() }
        assertTrue(start.get(4, java.util.concurrent.TimeUnit.SECONDS) is McpForegroundRejected)
        kotlinx.coroutines.withTimeout(4000) { current.cleaningUp.first { !it } }
        assertFalse(current.running.value)
        assertFalse(current.needsForeground())
        assertFalse(McpAccessStore(accessFile).currentSettings().enabled)
        current.start()
        assertEquals(200, post(port, """{"jsonrpc":"2.0","id":2,"method":"ping"}""").first)
    }

    private fun post(port: Int, body: String): Pair<Int, String> {
        val connection = java.net.URL("http://127.0.0.1:$port/mcp").openConnection() as java.net.HttpURLConnection
        return try {
            connection.connectTimeout = 2000
            connection.readTimeout = 2000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val bytes = body.toByteArray()
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            val stream = if (status == 200) connection.inputStream else connection.errorStream
            status to stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        } finally { connection.disconnect() }
    }

    @Test(timeout = 15000) fun permissionChangeWithUndeletableStagingFileStillResumesListenerAndStops() = runBlocking {
        val current = host()
        current.access.setPermission(McpFeature.TRANSFER_UPLOAD_BEGIN, McpPermission.READ_WRITE)
        current.access.setPermission(McpFeature.IMAGES_LIST, McpPermission.READ_ONLY)
        kotlinx.coroutines.withTimeout(3000) { current.cleaningUp.first { !it } }
        current.start()
        val port = current.access.currentSettings().port
        fun call(name: String, args: String = "{}"): org.json.JSONObject {
            val rpc = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":$args}}"""
            val (status, body) = post(port, rpc)
            assertEquals(200, status)
            return org.json.JSONObject(body)
        }
        val args = """{"size":1,"sha256":"${"0".repeat(64)}","acknowledged":true}"""
        val content = call("transfer_upload_begin", args).getJSONObject("result").getJSONArray("content")
        val transferId = org.json.JSONObject(content.getJSONObject(0).getString("text")).getString("transferId")
        val file = File(accessFile.parentFile, "transfers/$transferId.part")
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        File(file, "unrelated").writeText("do not delete")
        current.access.setPermission(McpFeature.TRANSFER_UPLOAD_BEGIN, McpPermission.OFF)
        kotlinx.coroutines.withTimeout(3000) { current.cleaningUp.first { !it } }
        assertTrue(current.running.value)
        assertTrue(call("transfer_upload_begin", args).has("error"))
        assertFalse(call("images_list").getJSONObject("result").getBoolean("isError"))
        assertTrue(engine.logEntries.value.any { it.message == "MCP transfer cleanup incomplete" })
        current.stop()
        kotlinx.coroutines.withTimeout(3000) { current.cleaningUp.first { !it } }
        assertFalse(current.needsForeground())
        assertTrue(File(file, "unrelated").isFile)
    }

    @Test fun manualStopDisablesAutoStartForTheNextAppOpen() = runBlocking {
        val first = host()
        first.access.setAutoStartOnOpen(true)
        first.start()
        first.stop()
        assertFalse(first.running.value)
        assertFalse(first.access.currentSettings().autoStartOnOpen)
        first.shutdown()
        val second = host()
        second.restoreIfEnabled()
        assertFalse(second.running.value)
        assertFalse(second.access.currentSettings().autoStartOnOpen)
    }
    @Test fun revokeRemainsRevokedAndStoppedOnTheNextAppOpen() = runBlocking {
        val first = host()
        first.access.setAutoStartOnOpen(true)
        first.start()
        first.access.revokeToken()
        first.shutdown()
        val second = host()
        second.restoreIfEnabled()
        assertFalse(second.running.value)
        assertFalse(second.access.hasToken())
        assertFalse(second.access.currentSettings().enabled)
    }
    @Test fun foregroundFailureDoesNotPersistASuccessfulStartOrLeaveAListener() {
        val host = host()
        val token = host.access.tokenForLocalCopy()
        failForeground = true
        assertTrue(runCatching { host.start() }.isFailure)
        assertFalse(host.running.value)
        assertFalse(McpAccessStore(accessFile).currentSettings().enabled)
        assertEquals(token, McpAccessStore(accessFile).tokenForLocalCopy())
    }
    @Test fun failedRestoreKeepsThePriorChoiceAndCredentialForANextForegroundRetry() {
        val store = McpAccessStore(accessFile)
        store.setAutoStartOnOpen(true)
        val token = store.tokenForLocalCopy()
        failForeground = true
        val host = host()
        assertTrue(runCatching { host.restoreIfEnabled() }.isFailure)
        assertFalse(host.running.value)
        assertTrue(McpAccessStore(accessFile).currentSettings().autoStartOnOpen)
        assertEquals(token, McpAccessStore(accessFile).tokenForLocalCopy())
    }
    @Test fun passwordlessListenerStartsAndRestoresWithoutGeneratingACredential() = runBlocking {
        val first = host()
        first.access.setAutoStartOnOpen(true)
        first.start()
        assertTrue(first.running.value)
        assertTrue(first.access.authenticates(null))
        assertNull(first.access.tokenForLocalCopy())
        first.shutdown()
        val second = host()
        second.restoreIfEnabled()
        assertTrue(second.running.value)
        assertEquals(McpAuthMode.NONE, second.access.currentSettings().authMode)
        assertNull(second.access.tokenForLocalCopy())
        assertTrue(second.access.authenticates(null))
    }
    @Test fun revokedPasswordlessListenerRequiresExplicitLocalReenable() = runBlocking {
        val first = host()
        first.access.setAutoStartOnOpen(true)
        first.start(); first.access.revokeToken(); first.shutdown()
        val second = host()
        second.restoreIfEnabled()
        assertFalse(second.running.value)
        assertFalse(second.access.authenticates(null))
        assertTrue(runCatching { second.start() }.isFailure)
        second.access.setToken("")
        while (second.cleaningUp.value) kotlinx.coroutines.delay(10)
        second.start()
        assertTrue(second.running.value)
        assertTrue(second.access.authenticates(null))
    }
    @Test fun initializeUsesTheArtifactVersionOnTheActualLoopbackHost() {
        val host = host()
        host.start()
        val bytes = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{}}}""".toByteArray()
        val connection = java.net.URL("http://127.0.0.1:${host.access.currentSettings().port}/mcp").openConnection() as java.net.HttpURLConnection
        try {
            connection.connectTimeout = 2000; connection.readTimeout = 2000
            connection.requestMethod = "POST"; connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            assertEquals(200, connection.responseCode)
            val result = connection.inputStream.bufferedReader().use { org.json.JSONObject(it.readText()) }.getJSONObject("result")
            assertEquals(BuildConfig.VERSION_NAME, result.getJSONObject("serverInfo").getString("version"))
            assertTrue(BuildConfig.VERSION_NAME.isNotBlank())
        } finally { connection.disconnect() }
    }
    @Test fun customTokenAlsoSurvivesAStartedServiceRecreation() = runBlocking {
        val custom = "host-fixture-custom-token_0123456789"
        McpAccessStore(accessFile).setToken(custom)
        val first = host()
        first.access.setAutoStartOnOpen(true)
        first.start()
        first.shutdown()
        val second = host()
        second.restoreIfEnabled()
        assertTrue(second.running.value)
        assertEquals(custom, second.access.tokenForLocalCopy())
        assertTrue(second.access.authenticates("Bearer $custom"))
    }
}
