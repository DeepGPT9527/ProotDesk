package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Actual Engine runner boundaries, controlled processes only; no network or device. */
class EnginePullFailureInjectionTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var home: File
    private lateinit var engine: Engine
    private val launched = CopyOnWriteArrayList<PullProcess>()

    private class TestContext(private val home: File, private val cache: File, native: File) : ContextWrapper(null) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
        override fun getFilesDir() = home
        override fun getCacheDir() = cache
        override fun getApplicationInfo() = info
        override fun getApplicationContext(): Context = this
    }

    private class GateInput : InputStream() {
        private val release = CountDownLatch(1)
        @Volatile private var data = ByteArrayInputStream(byteArrayOf())
        @Volatile private var failure: IOException? = null
        @Volatile var closed = false
            private set
        fun complete(text: String) { data = ByteArrayInputStream(text.toByteArray()); release.countDown() }
        fun fail(error: IOException) { failure = error; release.countDown() }
        private fun ready() {
            check(release.await(5, TimeUnit.SECONDS)) { "test stdout was never released" }
            if (!closed) failure?.let { throw it }
        }
        override fun read(): Int { ready(); return if (closed) -1 else data.read() }
        override fun read(bytes: ByteArray, off: Int, len: Int): Int {
            ready(); return if (closed) -1 else data.read(bytes, off, len)
        }
        override fun close() { closed = true; release.countDown() }
    }

    private class PullProcess : Process() {
        val stdout = GateInput()
        private val alive = AtomicBoolean(true)
        private val done = CountDownLatch(1)
        private val stdin = ByteArrayOutputStream()
        @Volatile private var code = 0
        fun finish(exit: Int, output: String = "") {
            code = exit; alive.set(false); done.countDown(); stdout.complete(output)
        }
        override fun isAlive() = alive.get()
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = stdin
        override fun exitValue(): Int { check(!isAlive) { "process still alive" }; return code }
        override fun waitFor(): Int { done.await(); return code }
        override fun destroy() { finish(143) }
        override fun destroyForcibly(): Process { finish(137); return this }
        fun release() { finish(137); stdout.close() }
    }

    @Before fun setup() {
        home = temp.newFolder("home")
        val native = temp.newFolder("native")
        File(native, "libtalloc.so").writeText("fixture")
        val context = TestContext(home, temp.newFolder("cache"), native)
        engine = Engine(context, { builder ->
            check(builder.command().getOrNull(1) == "pull")
            PullProcess().also { launched.add(it) }
        }) {}
    }

    @After fun cleanup() = runBlocking {
        launched.forEach { it.release() }
        withTimeout(5000) { engine.shutdown() }
    }

    private suspend fun process(count: Int = 1): PullProcess = withTimeout(5000) {
        while (launched.size < count) delay(5)
        launched[count - 1]
    }

    // Observe the real root launch completion without installing a global uncaught handler.
    // No production seam is added and no Engine field is changed.
    private fun runner(id: String): Job {
        val pulls = Engine::class.java.getDeclaredField("pulls").apply { isAccessible = true }.get(engine)
        val runs = PullCoordinator::class.java.getDeclaredField("runs").apply { isAccessible = true }.get(pulls) as Map<*, *>
        return (runs[id] as PullRun).job
    }

    private suspend fun completion(job: Job): Throwable? {
        val result = CompletableDeferred<Throwable?>()
        job.invokeOnCompletion { result.complete(it) }
        return withTimeout(5000) { result.await() }
    }

    private fun row(id: String) = engine.pullTasks.value.single { it.id == id }

    @Test(timeout = 10000) fun ordinaryNonzeroExitIsPersistedFailedWithoutEscapingRootLaunch() = runBlocking {
        val id = engine.enqueuePull("fixture:network-failure")
        val p = process(); val job = runner(id)
        p.finish(1, "{\"stage\":\"error\",\"message\":\"injected ordinary network failure\"}\n")

        assertNull(completion(job))
        assertEquals(PullState.FAILED, row(id).state)
        assertTrue(row(id).message.contains("injected ordinary network failure"))
        assertEquals(PullState.FAILED, PullTaskStore(home).get(id).state)
        assertEquals(0, engine.activityCount())
        assertTrue(p.stdout.closed)
    }

    @Test(timeout = 10000) fun pullJournalDistinguishesProgressRetriesAndTerminalErrors() = runBlocking {
        val id = engine.enqueuePull("fixture:levels")
        val p = process(); val job = runner(id)
        p.finish(1, """
            {"stage":"resolve","message":"[failed] is ordinary text"}
            {"stage":"mirror-error","message":"one source unavailable"}
            {"stage":"retry","message":"trying again"}
            {"stage":"error","message":"all sources unavailable"}
        """.trimIndent())
        assertNull(completion(job))
        val logs = engine.logEntries.value.filter { it.source == LogSource.PULL && it.scope == id }
        fun level(stage: String) = logs.single { it.message.startsWith("$stage:") }.level
        assertEquals("INFO", level("resolve"))
        assertEquals("WARN", level("mirror-error"))
        assertEquals("WARN", level("retry"))
        assertEquals("ERROR", level("error"))
        assertEquals("ERROR", logs.single { it.message.startsWith("[pull ") }.level)
    }

    @Test(timeout = 10000) fun pullFailureRetainsSanitizedCoreErrorWithoutCredentials() = runBlocking {
        val id = engine.enqueuePull("fixture:credential-failure")
        val p = process(); val job = runner(id)
        p.finish(1, "{\"stage\":\"error\",\"message\":\"registry denied password=do-not-publish token=secret-value\"}\n")

        assertNull(completion(job))
        assertEquals(PullState.FAILED, row(id).state)
        assertTrue(row(id).message.contains("registry denied"))
        assertFalse(row(id).message.contains("do-not-publish"))
        assertFalse(row(id).message.contains("secret-value"))
        assertFalse(engine.taskLog.value.contains("do-not-publish"))
        assertFalse(engine.taskLog.value.contains("secret-value"))
        assertFalse(engine.logEntries.value.any { it.message.contains("do-not-publish") || it.message.contains("secret-value") })
        assertEquals(0, engine.activityCount())
    }
    @Test(timeout = 10000) fun invalidReferenceFailureIsClearWithoutReplacingItsCoreCause() = runBlocking {
        val id = engine.enqueuePull("invalid ref ! fixture")
        val p = process(); val job = runner(id)
        val cause = "could not parse reference: invalid ref ! fixture"
        p.finish(1, JSONObject().put("stage", "error").put("message", cause).toString() + "\n")

        assertNull(completion(job))
        val failed = row(id)
        assertEquals(PullState.FAILED, failed.state)
        assertEquals("error", failed.stage)
        assertTrue(failed.message.contains("镜像引用格式无效"))
        assertTrue(failed.message.contains(cause))
        assertFalse(failed.message.contains("Image operation failed"))
        assertEquals(failed, PullTaskStore(home).get(id))
        assertEquals(0, engine.activityCount())
    }

    @Test(timeout = 10000) fun pullMessagesUseTheSameRedactionInTaskSnapshotsAndLogs() = runBlocking {
        val id = engine.enqueuePull("fixture:quoted-credential-failure")
        val p = process(); val job = runner(id)
        val cause = "denied --token 'cli token secret' password='quoted password secret' " +
            "https://fixture-user:fixture-pass@example.invalid/v2 Authorization: Bearer bearer-fixture"
        p.finish(1, JSONObject().put("stage", "error").put("message", cause).toString() + "\n")

        assertNull(completion(job))
        assertEquals(PullState.FAILED, row(id).state)
        val outputs = listOf(row(id).message, row(id).json().toString(),
            File(home, "pull-tasks/$id.json").readText(), engine.taskLog.value) +
            engine.logEntries.value.map { it.message }
        for (secret in listOf("cli token secret", "quoted password secret", "fixture-user", "fixture-pass", "bearer-fixture"))
            outputs.forEach { assertFalse("$secret must be redacted", it.contains(secret)) }
        assertTrue(row(id).message.contains("denied"))
        assertEquals(row(id).message, PullTaskStore(home).get(id).message)
        assertEquals(0, engine.activityCount())
    }

    @Test(timeout = 10000) fun readerIOExceptionIsAwaitedAndHandledByPullRunner() = runBlocking {
        val id = engine.enqueuePull("fixture:reader-failure")
        val p = process(); val job = runner(id)
        p.stdout.fail(IOException("injected reader IO failure"))

        assertNull(completion(job))
        assertEquals(PullState.FAILED, row(id).state)
        assertTrue(row(id).message.contains("injected reader IO failure"))
        assertFalse(p.isAlive)
        assertTrue(p.stdout.closed)
        assertEquals(0, engine.activityCount())
    }

    @Test(timeout = 10000) fun malformedProgressCallbackIsHandledByAwaitedReaderAndRootRunner() = runBlocking {
        val id = engine.enqueuePull("fixture:bad-progress")
        val p = process(); val job = runner(id)
        p.finish(1, JSONObject().put("stage", "download").put("layers", JSONArray().put("not a layer")).toString() + "\n")

        assertNull(completion(job))
        assertEquals(PullState.FAILED, row(id).state)
        assertEquals(0, engine.activityCount())
    }

    @Test(timeout = 10000) fun failedFinalSnapshotBecomesExplicitlyVolatileFailedAndCanRetryAfterStorageRecovers() = runBlocking {
        val id = engine.enqueuePull("fixture:snapshot-failure")
        val p = process(); val job = runner(id)
        val blocker = File(home, "pull-tasks/$id.json.tmp")
        assertTrue(blocker.mkdir())
        p.finish(1)

        assertNull(completion(job))
        assertEquals(PullState.FAILED, row(id).state)
        assertTrue(row(id).message.contains("仅本次会话"))
        assertTrue(row(id).message.contains("未保存"))
        assertEquals(0, engine.activityCount())
        assertEquals("RUNNING", JSONObject(File(home, "pull-tasks/$id.json").readText()).getString("state"))
        assertEquals(PullState.INTERRUPTED, PullTaskStore(home).get(id).state)

        Files.delete(blocker.toPath())
        engine.resumePull(id)
        val retry = process(2); val retryJob = runner(id)
        retry.finish(1)
        assertNull(completion(retryJob))
        assertEquals(PullState.FAILED, PullTaskStore(home).get(id).state)
        assertEquals(1, engine.pullTasks.value.size)
    }

    @Test(timeout = 10000) fun journalDiskFailureDuringFailureReportingDoesNotEscapeRootLaunch() = runBlocking {
        val log = File(home, "logs/engine-client.jsonl")
        assertTrue(log.mkdir())
        val id = engine.enqueuePull("fixture:log-failure")
        val p = process(); val job = runner(id)
        p.finish(1)

        assertNull(completion(job))
        assertEquals(PullState.FAILED, row(id).state)
        assertTrue(engine.logEntries.value.isNotEmpty())
        assertEquals(0, engine.activityCount())
    }

    @Test(timeout = 10000) fun pauseSnapshotFailureDoesNotLeaveAReapedTaskRunning() = runBlocking {
        val id = engine.enqueuePull("fixture:pause-snapshot-failure")
        val p = process(); val job = runner(id)
        val blocker = File(home, "pull-tasks/$id.json.tmp")
        assertTrue(blocker.mkdir())
        val failure = try {
            engine.pausePull(id)
            null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            e
        }

        assertTrue(failure is IOException)
        // Coroutine stacktrace recovery can copy the IOException and retain the original as its cause.
        val causes = generateSequence<Throwable>(failure) { it.cause }.toList()
        assertTrue("The original pause snapshot IOException must be retained", causes.any { error ->
            error is IOException && error.stackTrace.any {
                it.className == PullTaskStore::class.java.name && it.methodName == "paused"
            }
        })
        assertTrue("The failedCleanup IOException must remain diagnosable", causes.any { error ->
            error.suppressed.any { suppressed ->
                suppressed is IOException && suppressed.stackTrace.any {
                    it.className == PullTaskStore::class.java.name && it.methodName == "failedCleanup"
                }
            }
        })
        assertTrue(completion(job) is CancellationException)
        assertFalse(p.isAlive)
        assertTrue(p.stdout.closed)
        assertEquals(0, engine.activityCount())
        assertEquals(PullState.FAILED, row(id).state)
        assertTrue(row(id).message.contains("仅本次会话"))
        assertEquals(PullState.INTERRUPTED, PullTaskStore(home).get(id).state)

        Files.delete(blocker.toPath())
        engine.resumePull(id)
        val retry = process(2); val retryJob = runner(id)
        retry.finish(1)
        assertNull(completion(retryJob))
        assertEquals(PullState.FAILED, PullTaskStore(home).get(id).state)
    }

    @Test(timeout = 10000) fun cancelledCompatibilityCallerRemainsCancelledAndReapsReader() = runBlocking {
        val caller = launch(Dispatchers.IO) { engine.pull("fixture:cancelled") }
        val p = process()
        val id = engine.pullTasks.value.single().id
        withTimeout(5000) { caller.cancelAndJoin() }

        assertTrue(caller.isCancelled)
        assertFalse(p.isAlive)
        assertTrue(p.stdout.closed)
        assertEquals(PullState.INTERRUPTED, row(id).state)
        assertEquals(0, engine.activityCount())
    }
}
