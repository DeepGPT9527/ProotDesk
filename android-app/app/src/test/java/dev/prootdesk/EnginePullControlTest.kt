package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual Engine controls/files/locks; process signals and descriptor IO are controlled. */
class EnginePullControlTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var home: File
    private lateinit var context: TestContext
    private lateinit var engine: Engine
    private val all = CopyOnWriteArrayList<TestProcess>()
    private val pulls = CopyOnWriteArrayList<TestProcess>()
    private val mains = CopyOnWriteArrayList<TestProcess>()
    private val execs = CopyOnWriteArrayList<TestProcess>()
    private val builders = CopyOnWriteArrayList<ProcessBuilder>()
    private val pin = "sha256:" + "a".repeat(64)
    @Volatile private var blockLaunch: CountDownLatch? = null
    private val launchEntered = CountDownLatch(1)
    @Volatile private var refusePullKill = false
    @Volatile private var mainIgnoreSoft = false
    @Volatile private var mainRefuseKill = false
    @Volatile private var mainHoldStdout = false
    @Volatile private var mainRefuseClose = false
    @Volatile private var execRefuseClose = false

    private class TestContext(private val home: File, private val cache: File, native: File) : ContextWrapper(null) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
        override fun getFilesDir() = home
        override fun getCacheDir() = cache
        override fun getApplicationInfo() = info
        override fun getApplicationContext(): Context = this
    }
    private class DescriptorInput : InputStream() {
        private val monitor = Object()
        private val bytes = ArrayDeque<Int>()
        @Volatile var closed = false
        @Volatile var refuseClose = false
        val reading = CountDownLatch(1)
        fun emit(text: String) = synchronized(monitor) {
            if (!closed) { text.toByteArray().forEach { bytes.add(it.toInt() and 255) }; monitor.notifyAll() }
        }
        override fun read(): Int = synchronized(monitor) {
            reading.countDown()
            while (bytes.isEmpty() && !closed) {
                // Simulate a descriptor read that an interrupt alone cannot unblock.
                try { monitor.wait() } catch (_: InterruptedException) {}
            }
            if (bytes.isEmpty()) -1 else bytes.removeFirst()
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val first = read(); if (first < 0) return -1
            b[off] = first.toByte(); var count = 1
            synchronized(monitor) { while (count < len && bytes.isNotEmpty()) b[off + count++] = bytes.removeFirst().toByte() }
            return count
        }
        override fun close() { if (!refuseClose) forceClose() }
        fun forceClose() = synchronized(monitor) { closed = true; monitor.notifyAll() }
    }
    private class TestProcess : Process() {
        val stdout = DescriptorInput()
        private val stdin = ByteArrayOutputStream()
        private val done = CountDownLatch(1)
        private var code = 0
        @Volatile var ignoreSoft = false
        @Volatile var refuseKill = false
        @Volatile var holdStdout = false
        val soft = AtomicInteger(); val forced = AtomicInteger(); val waits = AtomicInteger()
        var commit: (() -> Unit)? = null
        fun commitImage() { commit?.invoke() }
        @Synchronized fun finish(exit: Int) {
            if (!isAlive) return
            if (exit == 0) commitImage()
            code = exit; done.countDown(); if (!holdStdout) stdout.forceClose()
        }
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = stdin
        override fun waitFor(): Int { waits.incrementAndGet(); done.await(); return code }
        override fun exitValue(): Int { if (isAlive) throw IllegalThreadStateException(); return code }
        override fun isAlive() = done.count != 0L
        override fun destroy() { soft.incrementAndGet(); if (!ignoreSoft) finish(143) }
        override fun destroyForcibly(): Process { forced.incrementAndGet(); if (!refuseKill) finish(137); return this }
        fun forceRelease() { refuseKill = false; stdout.refuseClose = false; holdStdout = false; finish(137); stdout.forceClose() }
    }
    private fun makeImage(dest: File, ref: String) {
        File(dest, "rootfs").mkdirs(); File(dest, "rootfs/app").writeText("image rootfs")
        File(dest, "config.json").writeText(JSONObject().put("image", ref).put("digest", pin).put("platform", "linux/arm64")
            .put("env", org.json.JSONArray(listOf("PATH=/bin"))).put("cmd", org.json.JSONArray(listOf("sleep", "3600"))).put("entrypoint", org.json.JSONArray()).put("workingDir", "/").toString())
    }
    private fun launch(pb: ProcessBuilder): Process {
        builders.add(pb); val a = pb.command()
        return when (a.getOrNull(1)) {
            "pull" -> {
                launchEntered.countDown(); blockLaunch?.let { check(it.await(5, TimeUnit.SECONDS)) }
                File(home, "download-cache/blobs/complete").apply { parentFile!!.mkdirs(); if (!exists()) writeText("verified blob") }
                File(home, "download-cache/parts/layer.part").apply { parentFile!!.mkdirs(); if (!exists()) writeText("partial bytes") }
                TestProcess().also { p ->
                    p.commit = { makeImage(File(a[3]), a[2]) }
                    if (refusePullKill) { p.ignoreSoft = true; p.refuseKill = true }
                    p.stdout.emit(JSONObject().put("stage", "download").put("imageDigest", pin).put("message", "real progress")
                        .put("layers", org.json.JSONArray().put(JSONObject().put("digest", pin).put("size", 100).put("downloaded", 37))).toString() + "\n")
                    pulls.add(p); all.add(p)
                }
            }
            "clone" -> {
                val source = File(a[2]); val dest = File(a[3]); dest.mkdirs()
                File(source, "config.json").copyTo(File(dest, "config.json")); File(dest, "rootfs").mkdirs()
                File(source, "rootfs/app").copyTo(File(dest, "rootfs/app"))
                TestProcess().also { it.finish(0); all.add(it) }
            }
            else -> TestProcess().also { p ->
                if (a.contains("hold-exec")) { p.holdStdout = true; p.stdout.refuseClose = execRefuseClose; execs.add(p) }
                else { p.ignoreSoft = mainIgnoreSoft; p.refuseKill = mainRefuseKill; p.holdStdout = mainHoldStdout; p.stdout.refuseClose = mainRefuseClose; mains.add(p) }
                all.add(p)
            }
        }
    }
    @Before fun setup() {
        home = temp.newFolder("home"); val native = temp.newFolder("native"); File(native, "libtalloc.so").writeText("fixture")
        context = TestContext(home, temp.newFolder("cache"), native)
        engine = Engine(context, ::launch) {}
    }
    @After fun cleanup() = runBlocking {
        blockLaunch?.countDown(); all.forEach { it.forceRelease() }; engine.shutdown()
    }
    private suspend fun pullStarted(count: Int = 1): TestProcess = withTimeout(5000) { while (pulls.size < count) delay(5); pulls[count - 1] }
    private suspend fun taskState(id: String, state: PullState): PullTask = withTimeout(5000) {
        engine.pullTasks.first { rows -> rows.any { it.id == id && it.state == state } }.first { it.id == id }
    }
    private suspend fun progress(id: String) = withTimeout(5000) { engine.pullTasks.first { rows -> rows.any { it.id == id && it.downloadedBytes == 37L } } }
    private fun row(id: String) = engine.containers.value.first { it.id == id }
    private suspend fun container(): String {
        val task = engine.enqueuePull("fixture:latest"); pullStarted().finish(0); taskState(task, PullState.DONE)
        return engine.create(task, "main")
    }
    private fun assertCache() {
        assertEquals("verified blob", File(home, "download-cache/blobs/complete").readText())
        assertEquals("partial bytes", File(home, "download-cache/parts/layer.part").readText())
    }

    @Test(timeout = 15000) fun cleanupRefusesConcurrentPullsAndRechecksPausedLayers() = runBlocking {
        val cache = File(home, "download-cache/sha256").apply { mkdirs() }
        val layer = File(cache, pin.substringAfter(':')).apply { writeText("keep") }
        val unused = File(cache, "b".repeat(64)).apply { writeText("unused") }
        val initial = engine.storageReport(0).cleanup
        val one = engine.enqueuePull("first:latest")
        val two = engine.enqueuePull("second:latest")
        pullStarted(2)
        progress(one)
        progress(two)
        assertTrue(runCatching { engine.clearDownloadCache(initial) }.exceptionOrNull() is CacheBusy)
        engine.pausePull(one)
        engine.pausePull(two)
        assertTrue(runCatching { engine.clearDownloadCache(initial) }.exceptionOrNull() is CacheChanged)
        assertEquals(6L, engine.clearDownloadCache(engine.storageReport(0).cleanup))
        assertEquals("keep", layer.readText())
        assertFalse(unused.exists())
    }

    @Test(timeout = 10000) fun enqueueReturnsBeforeBlockedLaunchAndPauseStopsLateRegisteredProcess() = runBlocking {
        blockLaunch = CountDownLatch(1)
        val start = System.nanoTime(); val id = engine.enqueuePull("fixture:latest")
        assertTrue((System.nanoTime() - start) / 1_000_000 < 500)
        assertTrue(launchEntered.await(5, TimeUnit.SECONDS))
        val pausing = async(Dispatchers.IO) { engine.pausePull(id) }
        try { assertNull(withTimeoutOrNull(100) { pausing.await() }) } finally { blockLaunch!!.countDown() }
        withTimeout(4000) { pausing.await() }; val p = pullStarted()
        assertFalse(p.isAlive); assertTrue(p.stdout.closed); assertEquals(0, p.waits.get())
        assertEquals(PullState.PAUSED, engine.pullTasks.value.single().state); assertEquals(id, engine.pullTasks.value.single().id)
        assertEquals(0, engine.activityCount()); assertCache()
    }
    @Test(timeout = 10000) fun pauseClosesInterruptIgnoringReadAndResumeKeepsPinCacheAndTaskId() = runBlocking {
        val id = engine.enqueuePull("fixture:latest"); val first = pullStarted(); progress(id)
        assertTrue(first.stdout.reading.await(5, TimeUnit.SECONDS))
        val start = System.nanoTime(); engine.pausePull(id)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2000)
        assertFalse(first.isAlive); assertTrue(first.stdout.closed); assertEquals(37L, taskState(id, PullState.PAUSED).downloadedBytes)
        assertEquals(pin, PullTaskStore(home).get(id).imageDigest); assertEquals(PullState.PAUSED, PullTaskStore(home).get(id).state)
        assertCache(); engine.resumePull(id); val second = pullStarted(2)
        val pb = builders.last { it.command().getOrNull(1) == "pull" }
        assertEquals(pin, pb.environment()["PROOTDESK_PIN_DIGEST"]); assertEquals(File(home, "images/$id").path, pb.command()[3])
        assertFalse(first.isAlive); assertTrue(second.isAlive); second.finish(0)
        taskState(id, PullState.DONE); assertEquals(id, engine.images.value.single().id); assertCache()
        assertEquals(0, first.waits.get()); assertEquals(0, second.waits.get())
    }
    @Test(timeout = 10000) fun deletingRunningTaskStopsProcessWithoutDeletingCacheOrRevivingLateCallbacks() = runBlocking {
        val id = engine.enqueuePull("fixture:latest"); val p = pullStarted(); progress(id)
        engine.removePull(id)
        assertFalse(p.isAlive); assertTrue(p.stdout.closed); assertEquals(0, engine.activityCount()); assertCache()
        p.stdout.emit("{\"stage\":\"complete\",\"message\":\"late\"}\n"); p.finish(0)
        assertTrue(engine.pullTasks.value.isEmpty()); assertTrue(PullTaskStore(home).tasks.value.isEmpty())
        assertFalse(File(home, "pull-tasks/$id.json").exists()); assertTrue(engine.images.value.isEmpty())
    }
    @Test(timeout = 10000) fun deletingTaskAfterImageCommitRetainsImageAndContainerUsability() = runBlocking {
        val id = engine.enqueuePull("fixture:latest"); val p = pullStarted(); progress(id); p.commitImage()
        engine.removePull(id)
        assertTrue(engine.pullTasks.value.isEmpty()); assertEquals(id, engine.images.value.single().id)
        assertEquals("image rootfs", File(home, "images/$id/rootfs/app").readText()); assertCache()
        val container = engine.create(id, "from committed image"); assertEquals(id, row(container).imageId)
    }
    @Test(timeout = 10000) fun pauseAfterCommitRecognizesReadyImageInsteadOfCreatingAnotherPull() = runBlocking {
        val id = engine.enqueuePull("fixture:latest"); val p = pullStarted(); progress(id); p.commitImage()
        engine.pausePull(id)
        assertEquals(PullState.DONE, taskState(id, PullState.DONE).state); assertEquals(id, engine.images.value.single().id)
        assertTrue(runCatching { engine.resumePull(id) }.isFailure); assertEquals(1, pulls.size)
    }
    @Test(timeout = 10000) fun failedPullCanRetryWithCompatibilityApiAndFailedTaskCanBeRemoved() = runBlocking {
        val id = engine.enqueuePull("fixture:latest"); pullStarted().finish(1); taskState(id, PullState.FAILED)
        val retry = async(Dispatchers.IO) { engine.retryPull(id) }; val second = pullStarted(2); second.finish(0)
        withTimeout(5000) { retry.await() }; assertEquals(PullState.DONE, taskState(id, PullState.DONE).state)
        assertEquals(id, engine.images.value.single().id); engine.removePull(id)
        assertTrue(engine.pullTasks.value.isEmpty()); assertTrue(File(home, "images/$id").exists()); assertCache()
        val failed = engine.enqueuePull("fixture:failed"); pullStarted(3).finish(1); taskState(failed, PullState.FAILED)
        engine.removePull(failed); assertTrue(engine.pullTasks.value.isEmpty()); assertCache()
    }
    @Test(timeout = 10000) fun compatibilityPullWaitsUntilCompletionAndReturnsImageId() = runBlocking {
        val pulling = async(Dispatchers.IO) { engine.pull("fixture:latest") }; val p = pullStarted()
        val id = engine.pullTasks.value.single().id
        assertEquals(1, engine.activityCount())
        assertNull(withTimeoutOrNull(100) { pulling.await() }); p.finish(0)
        assertEquals(id, withTimeout(5000) { pulling.await() }); assertEquals(id, engine.images.value.single().id)
        assertEquals(0, engine.activityCount())
    }
    @Test(timeout = 10000) fun cancellingCompatibilityCallerCleansItsBackgroundProcess() = runBlocking {
        val pulling = async(Dispatchers.IO) { engine.pull("fixture:latest") }; val p = pullStarted(); val id = engine.pullTasks.value.single().id
        pulling.cancel(); withTimeout(5000) { pulling.join() }
        assertFalse(p.isAlive); assertTrue(p.stdout.closed); assertEquals(PullState.INTERRUPTED, taskState(id, PullState.INTERRUPTED).state)
        assertEquals(0, engine.activityCount()); assertCache()
    }
    @Test(timeout = 10000) fun concurrentPauseResumeAndRemovalNeverRunTwoGenerations() = runBlocking {
        val id = engine.enqueuePull("fixture:latest"); pullStarted(); progress(id)
        List(6) { async(Dispatchers.IO) { engine.pausePull(id) } }.awaitAll()
        assertEquals(PullState.PAUSED, engine.pullTasks.value.single().state)
        val outcomes = List(8) { async(Dispatchers.IO) { runCatching { engine.resumePull(id) } } }.awaitAll()
        assertEquals(1, outcomes.count { it.isSuccess }); val second = pullStarted(2)
        assertEquals(1, pulls.count { it.isAlive }); assertTrue(second.isAlive)
        val controls = List(6) { n -> async(Dispatchers.IO) { runCatching { if (n % 2 == 0) engine.pausePull(id) else engine.removePull(id) } } }.awaitAll()
        assertTrue(controls.all { it.isSuccess }); assertTrue(engine.pullTasks.value.isEmpty())
        assertEquals(0, pulls.count { it.isAlive }); assertEquals(0, engine.activityCount())
    }
    @Test(timeout = 15000) fun pullRefreshAndRecheckPreserveRunningContainerAndExecOwnership() = runBlocking {
        val id = container()
        engine.start(id)
        val executing = async(Dispatchers.IO) { engine.exec(id, listOf("hold-exec")) }
        withTimeout(5000) { while (engine.execProcessCount() != 1) delay(5) }
        val other = engine.enqueuePull("fixture:other")
        progress(other)
        assertEquals(3, engine.activityCount())

        pullStarted(2).finish(0)
        taskState(other, PullState.DONE)
        engine.recheckCreates()
        assertEquals(Status.RUNNING, row(id).state)
        assertEquals(2, engine.images.value.size)
        assertEquals(2, engine.activityCount())

        engine.stop(id)
        assertTrue(withTimeout(5000) { executing.await() }.contains("exec exit 143"))
        engine.awaitExitCleanup()
        assertEquals(Status.STOPPED, row(id).state)
        assertEquals(0, engine.execProcessCount())
        assertEquals(0, engine.activityCount())
    }

    @Test(timeout = 15000) fun shutdownRejectsNewWorkWhileAnExistingTransferIsClosing() = runBlocking {
        val id = container()
        val paused = engine.enqueuePull("fixture:paused")
        progress(paused)
        engine.pausePull(paused)
        val started = CompletableDeferred<Unit>()
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        assertTrue(engine.documentTransfers.start(restoring = false) {
            try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                closing.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
        })
        withTimeout(3000) { started.await() }
        val shutdown = async(Dispatchers.IO) { engine.shutdown() }
        try {
            withTimeout(3000) { closing.await() }
            assertTrue(runCatching { engine.enqueuePull("fixture:late") }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { engine.resumePull(paused) }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { engine.enqueueUpgrade(id, true) }.exceptionOrNull() is IllegalStateException)
        } finally {
            release.complete(Unit)
        }
        shutdown.await()
        assertTrue(engine.upgradeTasks.value.isEmpty())
        assertEquals(2, engine.pullTasks.value.size)
        assertEquals(PullState.PAUSED, engine.pullTasks.value.single { it.id == paused }.state)
        assertEquals(2, pulls.size)
        assertEquals(0, engine.activityCount())
    }

    @Test(timeout = 15000) fun shutdownInterruptsActivePullButPreservesUserPauseAcrossRestart() = runBlocking {
        val paused = engine.enqueuePull("fixture:paused")
        progress(paused)
        engine.pausePull(paused)
        val active = engine.enqueuePull("fixture:active")
        progress(active)
        engine.shutdown()

        assertEquals(0, engine.activityCount())
        assertTrue(pulls.none { it.isAlive })
        // Loading the store also maps stale RUNNING rows to INTERRUPTED. Check the actual shutdown write.
        fun savedState(id: String) = JSONObject(File(home, "pull-tasks/$id.json").readText()).getString("state")
        assertEquals("INTERRUPTED", savedState(active))
        assertEquals("PAUSED", savedState(paused))

        engine = Engine(context, ::launch) {}
        val restored = engine.pullTasks.value.associateBy { it.id }
        assertEquals(PullState.INTERRUPTED, restored.getValue(active).state)
        assertEquals(37L, restored.getValue(active).downloadedBytes)
        engine.resumePull(active)
        val resumed = pullStarted(3)
        assertEquals(pin, builders.last().environment()["PROOTDESK_PIN_DIGEST"])
        resumed.finish(0)
        taskState(active, PullState.DONE)
        assertEquals(active, engine.images.value.single().id)
        assertEquals(PullState.PAUSED, engine.pullTasks.value.single { it.id == paused }.state)
        assertCache()
    }
    @Test fun pullControlsRejectMalformedIdsBeforeLookingUpTasks() = runBlocking {
        for (id in listOf("", "../task", "a".repeat(65))) {
            assertTrue(runCatching { engine.pausePull(id) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { engine.removePull(id) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { engine.resumePull(id) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { engine.retryPull(id) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(engine.pullTasks.value.isEmpty())
        assertTrue(pulls.isEmpty())
    }
    @Test(timeout = 10000) fun interruptedAndPausedTasksCanBeRemovedWithoutLaunchingAnything() = runBlocking {
        engine.shutdown(); val store = PullTaskStore(home)
        store.create("interrupted", "fixture:old"); store.create("paused", "fixture:old"); store.paused("paused")
        engine = Engine(context, ::launch) {}
        assertEquals(PullState.INTERRUPTED, engine.pullTasks.value.first { it.id == "interrupted" }.state)
        engine.removePull("interrupted"); engine.removePull("paused")
        assertTrue(engine.pullTasks.value.isEmpty()); assertTrue(pulls.isEmpty()); assertTrue(PullTaskStore(home).tasks.value.isEmpty())
    }
    @Test(timeout = 10000) fun refusedPullTerminationIsReportedAndTaskRetainedUntilActuallyReaped() = runBlocking {
        refusePullKill = true; val id = engine.enqueuePull("fixture:latest"); val p = pullStarted(); progress(id)
        val start = System.nanoTime(); assertTrue(runCatching { engine.removePull(id) }.isFailure)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 4500); assertTrue(p.isAlive)
        assertEquals(PullState.FAILED, engine.pullTasks.value.single().state); assertTrue(engine.activityCount() > 0)
        assertTrue(runCatching { engine.resumePull(id) }.isFailure); assertTrue(File(home, "pull-tasks/$id.json").exists()); assertCache()
        p.forceRelease(); engine.removePull(id); assertTrue(engine.pullTasks.value.isEmpty()); assertEquals(0, engine.activityCount())
    }
    @Test(timeout = 10000) fun shortStopEscalatesAndClosesStdoutHeldOpenAfterMainExit() = runBlocking {
        val id = container(); mainIgnoreSoft = true; mainHoldStdout = true; engine.start(id); val p = mains.single()
        assertTrue(p.stdout.reading.await(5, TimeUnit.SECONDS)); val start = System.nanoTime(); engine.stop(id); engine.awaitExitCleanup()
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2000); assertEquals(1, p.forced.get())
        assertFalse(p.isAlive); assertTrue(p.stdout.closed); assertEquals(0, p.waits.get())
        assertEquals(Status.STOPPED, row(id).state); assertEquals(137, row(id).exitCode); assertEquals(0, engine.activityCount())
    }
    @Test(timeout = 10000) fun refusingMainKillCannotPretendStoppedOrDeleteItsDirectory() = runBlocking {
        val id = container(); mainIgnoreSoft = true; mainRefuseKill = true; engine.start(id); val p = mains.single()
        assertTrue(runCatching { engine.removeContainer(id) }.isFailure)
        assertTrue(p.isAlive); assertEquals(Status.ERROR, row(id).state); assertTrue(File(home, "containers/$id/rootfs/app").exists())
        assertTrue(engine.activityCount() > 0); assertTrue(runCatching { engine.start(id) }.isFailure)
        p.forceRelease(); engine.removeContainer(id); assertFalse(File(home, "containers/$id").exists())
    }
    @Test(timeout = 10000) fun refusingReaderCloseIsReportedAndRetainedForCleanupRetry() = runBlocking {
        val id = container(); mainHoldStdout = true; mainRefuseClose = true; engine.start(id); val p = mains.single()
        assertTrue(p.stdout.reading.await(5, TimeUnit.SECONDS)); assertTrue(runCatching { engine.removeContainer(id) }.isFailure)
        assertFalse(p.isAlive); assertEquals(Status.ERROR, row(id).state); assertTrue(File(home, "containers/$id").exists())
        p.stdout.forceClose(); engine.removeContainer(id); assertFalse(File(home, "containers/$id").exists())
    }
    @Test(timeout = 10000) fun stopReapsBlockedExecReaderBeforeDeletingContainer() = runBlocking {
        val id = container(); engine.start(id)
        val executing = async(Dispatchers.IO) { engine.exec(id, listOf("hold-exec")) }
        withTimeout(5000) { while (execs.isEmpty()) delay(5) }; val exec = execs.single()
        assertTrue(exec.stdout.reading.await(5, TimeUnit.SECONDS))
        exec.stdout.emit("pending output")
        engine.removeContainer(id)
        val result = withTimeout(5000) { executing.await() }
        assertTrue(result.contains("pending output"))
        assertTrue(result.contains("exec exit 143"))
        assertFalse(exec.isAlive); assertTrue(exec.stdout.closed); assertEquals(0, engine.execProcessCount())
        assertFalse(File(home, "containers/$id").exists()); assertEquals(0, engine.activityCount())
    }
    @Test(timeout = 10000) fun defaultOpenPortPersistsTcpOnlyManualPortsAndNullClearsIt() = runBlocking {
        val id = container(); assertNull(row(id).defaultOpenPort)
        engine.setDefaultOpenPort(id, "65535"); assertEquals("65535/tcp", row(id).defaultOpenPort)
        assertEquals("65535/tcp", engine.editable(id).getString("defaultOpenPort"))
        for (bad in listOf("0", "65536", "53/udp", "8080 8081", "-1", "http://host")) {
            assertTrue(bad, runCatching { engine.setDefaultOpenPort(id, bad) }.isFailure)
            assertEquals("65535/tcp", row(id).defaultOpenPort)
        }
        engine.setDefaultOpenPort(id, "0080/TCP"); assertEquals("80/tcp", row(id).defaultOpenPort)
        engine.shutdown(); engine = Engine(context, ::launch) {}; assertEquals("80/tcp", row(id).defaultOpenPort)
        engine.setDefaultOpenPort(id, null); assertNull(row(id).defaultOpenPort); assertFalse(engine.editable(id).has("defaultOpenPort"))
    }
    @Test(timeout = 10000) fun addressFamilyPolicyIsPersistedAndInjectedIntoActualCoreBuilder() = runBlocking {
        assertTrue(engine.ipFamilies.value.ipv4); assertFalse(engine.ipFamilies.value.ipv6)
        engine.setIpFamilies(false, true); val policy = engine.ipFamilies.value
        assertTrue(runCatching { engine.setIpFamilies(false, false) }.isFailure); assertEquals(policy, engine.ipFamilies.value)
        val id = engine.enqueuePull("fixture:ipv6"); pullStarted()
        val pb = builders.first { it.command().getOrNull(1) == "pull" }
        assertEquals("0", pb.environment()["PROOTDESK_IPV4"]); assertEquals("1", pb.environment()["PROOTDESK_IPV6"])
        engine.removePull(id); engine.shutdown(); engine = Engine(context, ::launch) {}; assertEquals(policy, engine.ipFamilies.value)
    }
}
