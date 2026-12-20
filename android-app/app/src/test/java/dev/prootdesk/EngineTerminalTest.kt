package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class EngineTerminalTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var home: File
    private lateinit var engine: Engine
    private lateinit var id: String
    private val builds = CopyOnWriteArrayList<ProcessBuilder>()
    private val mains = CopyOnWriteArrayList<P>()
    private val terminals = CopyOnWriteArrayList<P>()
    private var gate: CountDownLatch? = null
    private val entered = CountDownLatch(1)
    private var pauseAfterReady = false
    private var malformed = false
    private var failKill = false
    private class C(private val home: File, private val cache: File, native: File) : ContextWrapper(null) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
        override fun getFilesDir() = home
        override fun getCacheDir() = cache
        override fun getApplicationInfo() = info
        override fun getApplicationContext(): Context = this
    }
    private class P(val tty: Boolean = false, initialExit: Int? = null) : Process() {
        private val done = CountDownLatch(1); private var code = 0
        val input = if (tty) PipedInputStream(262144) else null
        private val producer = input?.let { PipedOutputStream(it) }
        val sent = object : ByteArrayOutputStream() {
            private var consumed = 0
            override fun flush() {
                if (!tty) return
                val available = toByteArray()
                val frames = String(available, consumed, available.size - consumed, Charsets.UTF_8).trim().lines().filter { it.isNotBlank() }
                consumed = available.size
                frames.forEach { line ->
                    val frame = JSONObject(line)
                    if (frame.getString("type") == "close") onCloseFrame?.invoke()
                    if (frame.getString("type") == "resize") onResizeFrame?.invoke()
                    if (frame.getString("type") == "protected-input") {
                        val ev = JSONObject().put("stage", "terminal").put("type", "input-refused")
                            .put("requestId", frame.getLong("requestId")).put("bytes", 0)
                        producer!!.write((ev.toString() + "\n").toByteArray())
                        producer.flush()
                    }
                    if (frame.getString("type") == "input") {
                        inputFlushed.countDown()
                        val id = frame.getLong("requestId")
                        val size = Base64.getDecoder().decode(frame.getString("dataBase64")).size
                        if (rejectInput) event("error", message = "fixture rejected PTY input")
                        else if (autoAck) ack(id, size)
                    }
                }
            }
        }
        val inputFlushed = CountDownLatch(1)
        @Volatile var autoAck = true
        @Volatile var rejectInput = false
        var failKill = false
        init { if (initialExit != null) finish(initialExit) }
        @Synchronized fun event(type: String, data: String? = null, exit: Int? = null, message: String? = null) {
            val ev = JSONObject().put("stage", "terminal").put("type", type)
            if (data != null) ev.put("dataBase64", Base64.getEncoder().encodeToString(data.toByteArray()))
            if (exit != null) ev.put("exitCode", exit)
            if (message != null) ev.put("message", message)
            producer?.write((ev.toString() + "\n").toByteArray()); producer?.flush()
        }
        @Synchronized fun ack(requestId: Long, bytes: Int) {
            val ev = JSONObject().put("stage", "terminal").put("type", "input-accepted").put("requestId", requestId).put("bytes", bytes)
            producer?.write((ev.toString() + "\n").toByteArray()); producer?.flush()
        }
        fun malformed() { producer!!.write("not-json\n".toByteArray()); producer.flush() }
        fun finish(exit: Int) { code = exit; done.countDown(); runCatching { producer?.close() } }
        val readerPaused = CountDownLatch(1)
        val pipeClosed = CountDownLatch(1)
        @Volatile var onCloseFrame: (() -> Unit)? = null
        @Volatile var onResizeFrame: (() -> Unit)? = null
        val resumeReader = CountDownLatch(1)
        var pauseReader = false
        private val gatedInput by lazy {
            object : FilterInputStream(input!!) {
                private var reads = 0
                override fun close() {
                    pipeClosed.countDown()
                    super.close()
                }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    if (++reads == 2) {
                        readerPaused.countDown()
                        check(resumeReader.await(5, TimeUnit.SECONDS))
                        if (pipeClosed.count == 0L) throw IOException("read interrupted by close() on another thread")
                    }
                    return super.read(bytes, offset, length)
                }
            }
        }
        override fun getInputStream(): InputStream = if (pauseReader) gatedInput else input ?: ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = sent
        override fun waitFor(): Int { done.await(); return code }
        override fun exitValue(): Int { if (isAlive) throw IllegalThreadStateException(); return code }
        override fun isAlive() = done.count > 0
        override fun destroy() { if (!failKill) { runCatching { if (tty) event("exit", exit = 143) }; finish(143) } }
        override fun destroyForcibly(): Process { if (!failKill) finish(137); return this }
    }
    private fun image(dest: File, reference: String) {
        File(dest, "rootfs/bin").mkdirs(); File(dest, "rootfs/bin/sh").apply { writeText("fixture shell"); setExecutable(true, false) }
        File(dest, "config.json").writeText(JSONObject().put("image", reference).put("digest", "sha256:" + "a".repeat(64)).put("platform", "linux/arm64")
            .put("env", JSONArray(listOf("PATH=/bin", "VALUE=image"))).put("cmd", JSONArray(listOf("sleep", "999999"))).put("entrypoint", JSONArray()).put("workingDir", "/").toString())
    }
    private fun launch(pb: ProcessBuilder): Process {
        builds.add(pb); val a = pb.command()
        return when (a.getOrNull(1)) {
            "pull" -> { image(File(a[3]), a[2]); P(initialExit = 0) }
            "clone" -> { copyFixture(File(a[2]), File(a[3])); P(initialExit = 0) }
            "pty-run" -> P(true).also {
                terminals.add(it); it.failKill = failKill; entered.countDown(); gate?.let { latch -> check(latch.await(5, TimeUnit.SECONDS)) }
                it.pauseReader = pauseAfterReady
                if (malformed) it.malformed() else it.event("ready")
            }
            else -> P().also { mains.add(it) }
        }
    }
    @Before fun setup() = runBlocking {
        home = temp.newFolder(); val native = temp.newFolder(); File(native, "libtalloc.so").writeText("fixture")
        engine = Engine(C(home, temp.newFolder(), native), ::launch) {}
        id = engine.create(engine.pull("fixture:latest"), "terminal fixture")
    }
    @After fun cleanup() = runBlocking { gate?.countDown(); terminals.forEach { it.failKill = false; it.finish(137) }; mains.forEach { it.finish(137) }; engine.shutdown() }
    @Test fun stoppedMissingAndNonExecutableShellRejectWithoutLaunchingPty() = runBlocking {
        assertTrue(runCatching { engine.openTerminal(id) }.isFailure); assertTrue(terminals.isEmpty())
        engine.start(id); val shell = File(home, "containers/$id/rootfs/bin/sh")
        Files.delete(shell.toPath())
        val missing = runCatching { engine.openTerminal(id) }.exceptionOrNull() as ShellUnavailable
        assertEquals(ShellProblem.MISSING, missing.problem)
        shell.writeText("not executable"); Files.setPosixFilePermissions(shell.toPath(), PosixFilePermissions.fromString("rw-------"))
        val blocked = runCatching { engine.openTerminal(id) }.exceptionOrNull() as ShellUnavailable
        assertEquals(ShellProblem.NOT_EXECUTABLE, blocked.problem)
        assertTrue(terminals.isEmpty())
    }
    @Test fun engineOwnedTerminalUiStateSurvivesUiRecreationAndCloseMarksPendingInputUnknown() {
        val state = engine.nativeTerminalUiState
        state.drafts.edit("session", "sensitive command")
        val pending = state.drafts.begin("session", 9)
        assertSame(state, engine.nativeTerminalUiState)
        assertEquals("sensitive command", pending.text)
        assertEquals("", engine.nativeTerminalUiState.drafts.get("session").text)
        assertTrue(engine.nativeTerminalUiState.drafts.get("session").sending)
        state.close()
        val closed = engine.nativeTerminalUiState.drafts.get("session")
        assertEquals("", closed.text); assertFalse(closed.sending)
        assertEquals(TerminalDrafts.Delivery.UNKNOWN, closed.delivery)
        assertEquals(TerminalNotice.ENGINE_CLOSED, closed.notice)
        state.drafts.finish(pending, true)
        assertEquals("", state.drafts.get("session").text)
        assertTrue(runCatching { state.channel("container") }.isFailure)
    }
    @Test fun optionalDumbOverrideDoesNotChangeDefaultXtermEnvironment() = runBlocking {
        engine.start(id)
        assertTrue(runCatching { engine.openTerminal(id, terminalType = "xterm-256color") }.isFailure)
        assertTrue(terminals.isEmpty())
        val native = engine.openTerminal(id, terminalType = "dumb")
        assertEquals("dumb", builds.last().environment()["TERM"])
        engine.closeTerminal(native)
        val default = engine.openTerminal(id)
        assertEquals("xterm-256color", builds.last().environment()["TERM"])
        engine.closeTerminal(default)
    }
    @Test(timeout = 5000) fun cancellingAnInFlightResizeKeepsTheSessionUsable() = runBlocking {
        engine.start(id)
        val key = engine.openTerminal(id)
        val terminal = terminals.single()
        val resizeStarted = CountDownLatch(1)
        val releaseResize = CountDownLatch(1)
        terminal.onResizeFrame = {
            resizeStarted.countDown()
            check(releaseResize.await(2, TimeUnit.SECONDS))
        }
        val resize = launch(Dispatchers.IO) { engine.resizeTerminal(key, 30, 110) }
        try {
            assertTrue(resizeStarted.await(2, TimeUnit.SECONDS))
            resize.cancel()
        } finally {
            releaseResize.countDown()
        }
        resize.join()
        engine.sendTerminalInput(key, "still active\r")
        assertEquals("RUNNING", engine.terminalSessions.value.single().state)
        assertEquals(listOf("resize", "input"), terminal.sent.toString("UTF-8").trim().lines().map {
            JSONObject(it).getString("type")
        })
        engine.closeTerminal(key)
    }

    @Test fun protectedInputRefusalNeverRetriesOrClosesTheSession() = runBlocking {
        engine.start(id)
        val key = engine.openTerminal(id)
        val ex = runCatching { engine.sendProtectedTerminalLine(key, "fixture") }.exceptionOrNull()
        assertTrue(ex is ProtectedTerminalInputRefused)
        assertEquals(0L, engine.terminalSessions.value.single().inputAcceptedBytes)
        engine.sendTerminalInput(key, "ok\r")
        val sends = terminals.single().sent.toString("UTF-8").trim().lines().map(::JSONObject)
        assertEquals(listOf("protected-input", "input"), sends.map { it.getString("type") })
        assertEquals("RUNNING", engine.terminalSessions.value.single().state)
        assertEquals(3L, engine.terminalSessions.value.single().inputAcceptedBytes)
        assertEquals("", engine.nativeTerminalUiState.drafts.get(key).text)
        engine.closeTerminal(key)
    }
    @Test fun nativePtyWrapsIndependentShellWithRuntimeEnvironmentAndUtf8InputFrames() = runBlocking {
        engine.start(id); val session = engine.openTerminal(id, rows = 40, cols = 100)
        val args = builds.last().command(); assertEquals(listOf("pty-run", "40", "100", "--"), args.subList(1, 5)); assertEquals("/bin/sh", args.last())
        assertFalse(args.contains("999999")); assertEquals("image", builds.last().environment()["VALUE"])
        assertEquals("xterm-256color", builds.last().environment()["TERM"]); assertNotNull(builds.last().environment()["PROOT_LOADER"])
        engine.sendTerminalInput(session, "echo 中文\n"); engine.sendTerminalInput(session, "\u0003"); engine.resizeTerminal(session, 30, 90)
        val frames = terminals.single().sent.toString("UTF-8").trim().lines().map(::JSONObject)
        assertEquals("echo 中文\n", String(Base64.getDecoder().decode(frames[0].getString("dataBase64"))))
        assertArrayEquals(byteArrayOf(3), Base64.getDecoder().decode(frames[1].getString("dataBase64")))
        assertEquals("resize", frames[2].getString("type")); assertEquals(30, frames[2].getInt("rows")); assertEquals(90, frames[2].getInt("cols"))
        terminals.single().event("output", "abc中文")
        withTimeout(3000) { engine.terminalSessions.first { it.single().outputSequence == 9L } }
        val one = engine.readTerminalOutput(session, maxBytes = 4); val two = engine.readTerminalOutput(session, one.sequence)
        assertArrayEquals("abc中文".toByteArray(), Base64.getDecoder().decode(one.dataBase64) + Base64.getDecoder().decode(two.dataBase64))
        val record = engine.terminalSessions.value.single()
        assertEquals("echo 中文\n".toByteArray().size.toLong() + 1, record.inputSubmittedBytes)
        assertEquals(record.inputSubmittedBytes, record.inputAcceptedBytes)
        assertNotNull(record.lastInputAt); assertNotNull(record.lastOutputAt)
        engine.closeTerminal(session); assertFalse(terminals.single().isAlive); assertTrue(mains.single().isAlive)
        assertTrue(engine.readTerminalOutput(session).closed); engine.closeTerminal(session); assertEquals(0, engine.execProcessCount())
    }
    @Test fun absoluteGuestShellLinkNeverUsesHostBinAndLinkLoopsReject() = runBlocking {
        val root = File(home, "containers/$id/rootfs"); Files.createSymbolicLink(File(root, "bin/safe-shell").toPath(), java.nio.file.Path.of("/bin/sh"))
        engine.start(id); val session = engine.openTerminal(id, "/bin/safe-shell"); assertEquals("/bin/safe-shell", builds.last().command().last()); engine.closeTerminal(session)
        Files.createSymbolicLink(File(root, "bin/loop").toPath(), java.nio.file.Path.of("/bin/loop"))
        assertTrue(runCatching { engine.openTerminal(id, "/bin/loop") }.isFailure)
        assertTrue(runCatching { engine.openTerminal(id, "/proc/self/exe") }.isFailure)
    }
    @Test(timeout = 12000) fun stopRestartDeleteAndShutdownCloseAllRegisteredTerminalProcesses() = runBlocking {
        engine.start(id); val a = engine.openTerminal(id); val b = engine.openTerminal(id)
        engine.restart(id); assertTrue(terminals.none { it.isAlive }); assertTrue(engine.readTerminalOutput(a).closed); assertTrue(engine.readTerminalOutput(b).closed)
        val c = engine.openTerminal(id); engine.stop(id); assertTrue(engine.readTerminalOutput(c).closed); assertEquals(0, engine.execProcessCount())
        engine.start(id); val d = engine.openTerminal(id); engine.removeContainer(id); assertTrue(engine.readTerminalOutput(d).closed)
        val another = engine.create(engine.images.value.single().id, "shutdown"); engine.start(another); val e = engine.openTerminal(another)
        engine.shutdown(); assertTrue(engine.readTerminalOutput(e).closed); assertEquals(0, engine.activityCount())
    }
    @Test(timeout = 5000) fun requestedCloseDrainsFinalOutputBeforeClosingThePipe() = runBlocking {
        pauseAfterReady = true
        engine.start(id)
        val session = engine.openTerminal(id)
        val terminal = terminals.single()
        assertTrue(terminal.readerPaused.await(1, TimeUnit.SECONDS))
        terminal.onCloseFrame = {
            terminal.event("output", "last bytes")
            terminal.event("exit", exit = 0)
            terminal.finish(0)
        }
        val closing = async(Dispatchers.IO) { engine.closeTerminal(session) }
        try {
            withTimeout(1000) { engine.terminalSessions.first { it.single().state == "CLOSING" } }
            // Give cleanup a chance to close the pipe while the reader is still scheduled.
            terminal.pipeClosed.await(50, TimeUnit.MILLISECONDS)
        } finally { terminal.resumeReader.countDown() }
        closing.await()
        val row = engine.terminalSessions.value.single()
        assertEquals(row.error, "CLOSED", row.state)
        assertNull(row.error)
        assertEquals(0, row.exitCode)
        val output = engine.readTerminalOutput(session)
        assertTrue(output.closed)
        assertEquals("last bytes", String(Base64.getDecoder().decode(output.dataBase64)))
        assertEquals(0, engine.execProcessCount())
        assertTrue(mains.single().isAlive)
    }

    @Test(timeout = 5000) fun containerStopDrainsTerminalOutputWithoutInterruptingTheReader() = runBlocking {
        pauseAfterReady = true
        engine.start(id)
        val session = engine.openTerminal(id)
        val terminal = terminals.single()
        assertTrue(terminal.readerPaused.await(1, TimeUnit.SECONDS))
        terminal.event("output", "before stop")
        val stopping = async(Dispatchers.IO) { engine.stop(id) }
        try {
            withTimeout(1000) { engine.terminalSessions.first { it.single().state == "CLOSING" } }
            terminal.pipeClosed.await(50, TimeUnit.MILLISECONDS)
        } finally { terminal.resumeReader.countDown() }
        stopping.await()
        val row = engine.terminalSessions.value.single()
        assertEquals(row.error, "CLOSED", row.state)
        assertEquals(143, row.exitCode)
        assertEquals("before stop", String(Base64.getDecoder().decode(engine.readTerminalOutput(session).dataBase64)))
        assertEquals(0, engine.execProcessCount())
        assertEquals(Status.STOPPED, engine.containers.value.single().state)
    }

    @Test(timeout = 5000) fun requestedCloseStillReportsProtocolFailureWithZeroExitCode() = runBlocking {
        engine.start(id)
        val session = engine.openTerminal(id)
        val terminal = terminals.single()
        terminal.onCloseFrame = {
            terminal.event("error", message = "PTY cleanup failed")
            terminal.event("exit", exit = 0)
            terminal.finish(0)
        }
        engine.closeTerminal(session)
        val row = engine.terminalSessions.value.single()
        assertEquals("ERROR", row.state)
        assertEquals("PTY cleanup failed", row.error)
        assertEquals(0, row.exitCode)
        assertTrue(engine.readTerminalOutput(session).closed)
        assertEquals(0, engine.execProcessCount())
    }

    @Test(timeout = 10000) fun naturalTerminalExitKeepsMainAliveAndPreservesBufferedOutputAndExitCode() = runBlocking {
        pauseAfterReady = true
        engine.start(id); val session = engine.openTerminal(id); val terminal = terminals.single()
        terminal.autoAck = false
        val sending = async(Dispatchers.IO) { engine.sendTerminalInput(session, "abc") }
        try {
            assertTrue(terminal.readerPaused.await(2, TimeUnit.SECONDS))
            assertTrue(terminal.inputFlushed.await(2, TimeUnit.SECONDS))
            terminal.ack(1, 3)
            terminal.event("output", "final bytes"); terminal.event("exit", exit = 7); terminal.finish(0)
            withTimeout(3000) { engine.terminalSessions.first { it.single().state == "CLOSING" } }
            assertFalse(sending.isCompleted)
        } finally { terminal.resumeReader.countDown() }
        withTimeout(3000) { sending.await(); engine.terminalSessions.first { it.single().state == "CLOSED" } }
        assertEquals(3L, engine.terminalSessions.value.single().inputAcceptedBytes)
        assertEquals(7, engine.terminalSessions.value.single().exitCode); assertTrue(mains.single().isAlive)
        assertEquals("final bytes", String(Base64.getDecoder().decode(engine.readTerminalOutput(session).dataBase64)))
        engine.closeTerminal(session)
        assertEquals(0, engine.execProcessCount())
    }
    @Test(timeout = 10000) fun stalledReaderAfterNaturalExitIsClosedWithAnError() = runBlocking {
        pauseAfterReady = true
        engine.start(id); val session = engine.openTerminal(id); val terminal = terminals.single()
        try {
            assertTrue(terminal.readerPaused.await(2, TimeUnit.SECONDS))
            terminal.finish(0)
            withTimeout(4000) { engine.terminalSessions.first { it.single().state == "ERROR" && it.single().exitCode == 0 } }
            assertEquals(0, engine.execProcessCount())
            assertTrue(engine.readTerminalOutput(session).closed)
            assertTrue(mains.single().isAlive)
        } finally { terminal.resumeReader.countDown() }
    }
    @Test(timeout = 10000) fun mainNaturalExitClosesTerminalAndNoLaterStartHidesIt() = runBlocking {
        engine.start(id); val session = engine.openTerminal(id); mains.single().finish(0)
        withTimeout(3000) { engine.containers.first { it.single().state == Status.STOPPED } }
        assertFalse(terminals.single().isAlive); assertTrue(engine.readTerminalOutput(session).closed); assertEquals(0, engine.execProcessCount())
        engine.start(id); assertEquals(1, engine.activityCount())
    }
    @Test(timeout = 10000) fun malformedProtocolFailsOpenAndReapsNativeProcess() = runBlocking {
        engine.start(id); malformed = true
        assertTrue(runCatching { engine.openTerminal(id) }.isFailure); assertFalse(terminals.single().isAlive)
        assertEquals("ERROR", engine.terminalSessions.value.single().state); assertTrue(engine.terminalSessions.value.single().error != null)
        assertEquals(0, engine.execProcessCount()); assertTrue(engine.readTerminalOutput(engine.terminalSessions.value.single().id).closed)
    }
    @Test(timeout = 10000) fun cancellationDuringNativeLaunchStillRegistersAndReapsLateProcess() = runBlocking {
        engine.start(id); gate = CountDownLatch(1)
        val opening = async(Dispatchers.IO) { engine.openTerminal(id) }; assertTrue(entered.await(5, TimeUnit.SECONDS))
        opening.cancel(); gate!!.countDown(); withTimeout(3000) { opening.join() }
        assertTrue(terminals.none { it.isAlive }); assertEquals(0, engine.execProcessCount())
    }
    @Test(timeout = 10000) fun failedKillNeverClaimsTerminalClosedOrAllowsDeleteOrRestart() = runBlocking {
        engine.start(id); failKill = true; val session = engine.openTerminal(id)
        assertTrue(runCatching { engine.closeTerminal(session) }.isFailure); assertTrue(terminals.single().isAlive)
        assertFalse(engine.readTerminalOutput(session).closed); assertEquals("ERROR", engine.terminalSessions.value.single().state)
        assertEquals(1, engine.execProcessCount()); assertTrue(runCatching { engine.removeContainer(id) }.isFailure)
        assertTrue(File(home, "containers/$id").isDirectory); assertTrue(runCatching { engine.start(id) }.isFailure)
        terminals.single().failKill = false; engine.closeTerminal(session); assertEquals(0, engine.execProcessCount())
    }
    @Test(timeout = 5000) fun inputCompletionWaitsForMatchingAckAndSerializesNextFrame() = runBlocking {
        engine.start(id); val session = engine.openTerminal(id); val terminal = terminals.single(); terminal.autoAck = false
        val first = async(Dispatchers.IO) { engine.sendTerminalInput(session, "中文") }
        assertTrue(terminal.inputFlushed.await(1, TimeUnit.SECONDS))
        assertFalse(first.isCompleted)
        val second = async(Dispatchers.IO) { engine.sendTerminalInput(session, "x") }
        delay(30)
        val firstFrame = JSONObject(terminal.sent.toString("UTF-8").trim())
        assertEquals(1L, firstFrame.getLong("requestId"))
        val submitted = engine.terminalSessions.value.single()
        assertEquals(6L, submitted.inputSubmittedBytes); assertEquals(0L, submitted.inputAcceptedBytes); assertNotNull(submitted.lastInputAt)
        terminal.ack(1, 6); withTimeout(1000) { first.await() }
        withTimeout(1000) { engine.terminalSessions.first { it.single().inputSubmittedBytes == 7L } }
        terminal.ack(2, 1); withTimeout(1000) { second.await() }
        assertEquals(7L, engine.terminalSessions.value.single().inputAcceptedBytes)
    }
    @Test(timeout = 5000) fun nativeInputRejectionWakesSenderWithoutClaimingAcceptedBytes() = runBlocking {
        engine.start(id); val session = engine.openTerminal(id); val terminal = terminals.single(); terminal.rejectInput = true
        val failure = runCatching { engine.sendTerminalInput(session, "secret command") }.exceptionOrNull()
        assertNotNull(failure); assertTrue(failure!!.message.orEmpty().contains("拒收"))
        val row = engine.terminalSessions.value.single()
        assertEquals(14L, row.inputSubmittedBytes); assertEquals(0L, row.inputAcceptedBytes)
        assertFalse(row.error.orEmpty().contains("secret command")); assertFalse(terminal.isAlive)
    }
    @Test(timeout = 5000) fun absentAckTimesOutWithUnknownResultAndNeverResends() = runBlocking {
        engine.start(id); val session = engine.openTerminal(id); val terminal = terminals.single(); terminal.autoAck = false
        engine.terminalInputAckTimeoutMs = 50
        val failure = runCatching { engine.sendTerminalInput(session, "one") }.exceptionOrNull()
        assertTrue(failure!!.message.orEmpty().contains("结果未知")); assertTrue(failure.message.orEmpty().contains("不得自动重发"))
        val inputs = terminal.sent.toString("UTF-8").trim().lines().map(::JSONObject).filter { it.getString("type") == "input" }
        assertEquals(1, inputs.size); assertEquals(0L, engine.terminalSessions.value.single().inputAcceptedBytes)
        assertFalse(terminal.isAlive)
    }
    @Test(timeout = 5000) fun closingSessionWakesSenderBeforeAckDeadline() = runBlocking {
        engine.start(id); val session = engine.openTerminal(id); val terminal = terminals.single(); terminal.autoAck = false
        engine.terminalInputAckTimeoutMs = 20000
        val sending = async(Dispatchers.IO) { runCatching { engine.sendTerminalInput(session, "pending") } }
        assertTrue(terminal.inputFlushed.await(1, TimeUnit.SECONDS))
        withTimeout(1500) { engine.closeTerminal(session) }
        assertTrue(withTimeout(1500) { sending.await() }.isFailure)
        assertEquals(0L, engine.terminalSessions.value.single().inputAcceptedBytes)
        assertTrue(engine.readTerminalOutput(session).closed)
    }
    @Test(timeout = 5000) fun wrongByteCountAndUnknownAckAreProtocolFailures() = runBlocking {
        engine.start(id)
        for ((request, bytes) in listOf(1L to 99, 999L to 3)) {
            val session = engine.openTerminal(id); val terminal = terminals.last(); terminal.autoAck = false
            val sending = async(Dispatchers.IO) { runCatching { engine.sendTerminalInput(session, "abc") } }
            assertTrue(terminal.inputFlushed.await(1, TimeUnit.SECONDS)); terminal.ack(request, bytes)
            val failure = withTimeout(1500) { sending.await() }.exceptionOrNull()
            assertTrue(failure!!.message.orEmpty().contains("协议错误")); assertEquals(0L, engine.terminalSessions.value.last().inputAcceptedBytes)
        }
    }
    @Test(timeout = 5000) fun duplicateAckCannotIncrementAcceptedCounterTwice() = runBlocking {
        engine.start(id); val session = engine.openTerminal(id); val terminal = terminals.single()
        engine.sendTerminalInput(session, "abc"); terminal.ack(1, 3)
        withTimeout(1500) { engine.terminalSessions.first { it.single().state == "ERROR" } }
        assertEquals(3L, engine.terminalSessions.value.single().inputAcceptedBytes)
        assertTrue(engine.terminalSessions.value.single().error.orEmpty().contains("协议错误"))
    }

    @Test fun invalidDimensionsAndInputBoundsDoNotWriteNativeFrames() = runBlocking {
        engine.start(id); assertTrue(runCatching { engine.openTerminal(id, rows = 0) }.isFailure)
        val session = engine.openTerminal(id); assertTrue(runCatching { engine.sendTerminalInput(session, "x".repeat(65537)) }.isFailure)
        assertTrue(runCatching { engine.resizeTerminal(session, 1001, 80) }.isFailure); assertEquals(0, terminals.single().sent.size())
    }
}
