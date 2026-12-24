package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real-process ownership/signal tests live in core-go/process_run_test.go. These
 * fixtures specifically expose Engine lock retention, fan-out and failed-stop
 * recovery; they never signal host PIDs or use a shared process group. */
class EngineStopRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var home: File
    private lateinit var engine: Engine
    private val launched = CopyOnWriteArrayList<ProbeProcess>()
    private var onLaunch: ((ProcessBuilder, ProbeProcess) -> Unit)? = null
    private var onSignal: (() -> Unit)? = null

    private class TestContext(private val home: File, private val cache: File, native: File) : ContextWrapper(null) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
        private val lifecyclePrefs = ContainerLifecycleTest.Prefs()
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences = lifecyclePrefs
        override fun getFilesDir(): File = home
        override fun getCacheDir(): File = cache
        override fun getApplicationInfo(): ApplicationInfo = info
        override fun getApplicationContext(): Context = this
    }
    private class ProbeProcess(private val signal: () -> Unit) : Process() {
        val done = CountDownLatch(1)
        val signalled = CountDownLatch(1)
        val destroys = AtomicInteger()
        @Volatile var ignoreSignals = true
        @Volatile var blockDestroy = false
        @Volatile private var code = 0
        private val closed = CountDownLatch(1)
        private val stdout = object : InputStream() {
            override fun read(): Int { closed.await(); return -1 }
            override fun read(b: ByteArray, off: Int, len: Int): Int = read()
            override fun close() { closed.countDown() }
        }
        fun finish(exit: Int = 137) { code = exit; done.countDown(); closed.countDown() }
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun waitFor(): Int { done.await(); return code }
        override fun exitValue(): Int { if (isAlive) throw IllegalThreadStateException(); return code }
        override fun isAlive(): Boolean = done.count != 0L
        override fun destroy() {
            destroys.incrementAndGet(); signalled.countDown(); signal()
            if (blockDestroy) done.await()
            if (!ignoreSignals) finish(143)
        }
        override fun destroyForcibly(): Process { if (!ignoreSignals) finish(); return this }
    }
    private fun seed(id: String) {
        val d = File(home, "containers/$id").apply { mkdirs() }; File(d, "rootfs").mkdirs()
        File(d, "config.json").writeText("""{"image":"fixture:arm64","digest":"sha256:test","env":["PATH=/bin"],"entrypoint":[],"cmd":["sleep","3600"],"workingDir":"/"}""")
        File(d, "meta.json").writeText("""{"schemaVersion":3,"name":"$id","imageId":"fixture","env":{},"workdir":"/","mounts":[]}""")
    }
    @Before fun setup() {
        home = temp.newFolder("home"); seed("one"); seed("two")
        val native = temp.newFolder("native"); File(native, "libtalloc.so").writeText("fixture")
        engine = Engine(TestContext(home, temp.newFolder("cache"), native), { pb ->
            ProbeProcess { onSignal?.invoke() }.also { p -> launched.add(p); onLaunch?.invoke(pb, p) }
        }) { }
    }
    @After fun teardown() = runBlocking {
        launched.forEach { it.ignoreSignals = false; it.finish() }
        withTimeout(8000) { engine.shutdown() }
    }
    private fun row(id: String) = engine.containers.value.first { it.id == id }
    private suspend fun editOther() = engine.editAndRestart("two", listOf("echo", "changed"), emptyMap(), "/", null, emptyList(), false)
    private fun inventory(): Mutex = Engine::class.java.getDeclaredField("catalog").let {
        it.isAccessible = true
        (it.get(engine) as EngineInventory).inventoryMutex
    }
    private fun mainProcess(id: String): Process? = Engine::class.java.getDeclaredField("registry").let {
        it.isAccessible = true
        (it.get(engine) as ContainerProcesses).main(id)
    }

    @Test fun failedStopPreservesGenerationReleasesOtherConfigAndCanRecover() = runBlocking {
        engine.setLifecyclePolicy("one", ContainerLifecyclePolicy(restartAfterFailure = true))
        engine.start("one"); val p = launched.single()
        val stop = async(Dispatchers.IO) { runCatching { engine.stop("one") } }
        assertTrue(p.signalled.await(2, TimeUnit.SECONDS))
        withTimeout(500) { editOther() }
        assertTrue(withTimeout(2000) { stop.await() }.isFailure)
        assertEquals(Status.ERROR, row("one").state); assertTrue(p.isAlive)
        assertEquals(listOf("echo", "changed"), (0 until engine.editable("two").getJSONArray("cmd").length()).map { engine.editable("two").getJSONArray("cmd").getString(it) })
        assertTrue(runCatching { engine.start("one") }.isFailure)
        assertEquals(1, launched.size) // Timeout never authorizes a new generation.
        p.finish(23)
        withTimeout(2000) { engine.awaitExitCleanup() }
        assertEquals(Status.STOPPED, row("one").state); assertEquals(23, row("one").exitCode)
        assertEquals("A delayed manual stop must not queue an automatic retry", 0, engine.activityCount())
        engine.start("one"); assertEquals(2, launched.size)
        launched.last().ignoreSignals = false; engine.stop("one")
        assertEquals(0, engine.activityCount())
    }

    @Test fun allExecsAndMainReceiveStopBeforeAnyPerProcessTimeout() = runBlocking {
        engine.start("one")
        val commands = List(10) { async(Dispatchers.IO) { runCatching { engine.exec("one", listOf("hold-exec")) } } }
        withTimeout(2000) { while (engine.execProcessCount() != commands.size) delay(10) }
        val signalled = CountDownLatch(commands.size + 1); onSignal = { signalled.countDown() }
        val started = System.nanoTime()
        val stopping = async(Dispatchers.IO) { runCatching { engine.stop("one") } }
        assertTrue("stop was serialized behind an exec", signalled.await(600, TimeUnit.MILLISECONDS))
        assertTrue(withTimeout(2000) { stopping.await() }.isFailure)
        assertTrue("stop budget grew with session count", (System.nanoTime() - started) / 1_000_000 < 2000)
        assertEquals(Status.ERROR, row("one").state)
        launched.forEach { it.finish() }
        withTimeout(3000) { commands.awaitAll(); engine.awaitExitCleanup() }
        assertEquals(Status.STOPPED, row("one").state); assertEquals(0, engine.activityCount())
    }

    @Test fun cancelledStartupCleansUpOutsideSharedRuntimeLock() = runBlocking {
        val entered = CountDownLatch(1); val returning = CountDownLatch(1)
        onLaunch = { _, p -> if (launched.size == 1) { p.blockDestroy = true; entered.countDown(); returning.await(3, TimeUnit.SECONDS) } }
        val startup = launch(Dispatchers.IO) { runCatching { engine.start("one") } }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val inventory = inventory(); inventory.lock()
        returning.countDown()
        // Keep inventory locked until cleanup starts: process registration alone
        // does not prove the startup coroutine has reached the suspending lock.
        try {
            withTimeout(1000) { while (mainProcess("one") == null || row("one").state != Status.STARTING) delay(5) }
            startup.cancel()
            assertTrue(launched.first().signalled.await(2, TimeUnit.SECONDS))
        } finally { inventory.unlock() }
        withTimeout(500) { engine.start("two") }
        launched.forEach { it.ignoreSignals = false; it.finish() }
        withTimeout(3000) { startup.join() }
        assertFalse(launched.first().isAlive)
    }

    @Test fun cancelledConfigStartupDoesNotRetainGlobalVolumeLock() = runBlocking {
        engine.start("one"); launched.single().ignoreSignals = false
        val entered = CountDownLatch(1); val returning = CountDownLatch(1)
        onLaunch = { pb, p -> if (pb.command().contains("new-command")) { p.blockDestroy = true; entered.countDown(); returning.await(3, TimeUnit.SECONDS) } }
        val editing = launch(Dispatchers.IO) { runCatching { engine.editAndRestart("one", listOf("new-command"), emptyMap(), "/", null, emptyList(), true) } }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val inventory = inventory(); inventory.lock(); returning.countDown()
        withTimeout(1000) { while (launched.size < 2 || engine.activityCount() == 0) delay(5) }
        editing.cancel(); inventory.unlock()
        assertTrue(launched.last().signalled.await(2, TimeUnit.SECONDS))
        withTimeout(500) { editOther() }
        launched.forEach { it.ignoreSignals = false; it.finish() }
        withTimeout(4000) { editing.join() }
    }

    @Test fun restartNeverLaunchesAfterUnconfirmedStop() = runBlocking {
        engine.start("one")
        assertTrue(withTimeout(2000) { runCatching { engine.restart("one") } }.isFailure)
        assertEquals(1, launched.size); assertTrue(launched.single().isAlive)
        assertEquals(Status.ERROR, row("one").state)
    }
}
