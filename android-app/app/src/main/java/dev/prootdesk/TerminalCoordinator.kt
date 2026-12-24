package dev.prootdesk

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Owns PTY sessions, ordered input acknowledgements and final output draining. */
internal class TerminalCoordinator(
    private val scope: CoroutineScope,
    private val catalog: EngineInventory,
    private val registry: ContainerProcesses,
    private val runtime: ProcessRuntime,
    private val activity: EngineActivity,
) {
    private val terminalStore = TerminalStore()
    val terminalSessions: StateFlow<List<TerminalSessionRecord>> get() = terminalStore.sessions
    internal var terminalInputAckTimeoutMs: Long = 5000
    private class TerminalInput(val bytes: Int, val protectedLine: Boolean, val accepted: CompletableDeferred<Unit> = CompletableDeferred())
    private class TerminalRun(val id: String, val containerId: String, val process: Process) {
        val ready = CompletableDeferred<Unit>()
        val writerMutex = Mutex()
        val inputLock = Any()
        val pendingInputs = mutableMapOf<Long, TerminalInput>()
        var nextInputRequestId = 1L
        val writes = ConcurrentHashMap.newKeySet<Job>()
        @Volatile var stopping = false
        @Volatile var error: String? = null
        @Volatile var reportedExit: Int? = null
        lateinit var reader: Deferred<Unit>
    }

    private val terminalRuns = ConcurrentHashMap<String, TerminalRun>()
    private fun terminalDimensions(rows: Int, cols: Int) { require(rows in 1..1000 && cols in 1..1000) { "终端尺寸须在1–1000行列" } }
    suspend fun openTerminal(containerId: String, shell: String, rows: Int, cols: Int, terminalType: String?): String = withContext(Dispatchers.IO) {
        require(terminalType == null || terminalType == "dumb") { "不支持的终端类型" }
        terminalDimensions(rows, cols); val sessionId = newObjectId()
        val run = catalog.lock(containerId).withLock { catalog.volumeMutex.withLock { catalog.runtimeMountMutex.withLock {
            check(scope.isActive) { "引擎已经关闭" }
            requireOperation(registry.main(containerId)?.isAlive == true && catalog.containers.value.any { it.id == containerId && it.state == Status.RUNNING }, OperationProblem.RUNNING_REQUIRED) { "交互终端需要正在运行的容器" }
            catalog.requireSourcesUnreserved(catalog.volumeStore.readMounts(catalog.meta(containerId), containerId))
            val namespace = catalog.fileNamespace(containerId); val validatedShell = namespace.requireShell(shell)
            val (args, imageEnv) = registry.argv(containerId, listOf(validatedShell))
            val env = imageEnv.toMutableMap().apply {
                if (terminalType != null) put("TERM", terminalType) else putIfAbsent("TERM", "xterm-256color")
            }
            activity.service(strict = true); terminalStore.create(sessionId, containerId)
            val process = try { runtime.launchRuntime(containerId, listOf(File(runtime.native, "libcore.so").canonicalPath, "pty-run", rows.toString(), cols.toString(), "--") + args, env) }
            catch (e: Exception) { terminalStore.update(sessionId, "ERROR", error = e.message, closed = true); throw e }
            val terminal = TerminalRun(sessionId, containerId, process)
            terminal.reader = scope.async(start = CoroutineStart.LAZY) {
                try {
                    runInterruptible {
                        process.inputStream.use { input ->
                            val line = java.io.ByteArrayOutputStream(); val bytes = ByteArray(8192)
                            while (true) {
                                val n = input.read(bytes); if (n < 0) break
                                for (i in 0 until n) {
                                    val b = bytes[i]
                                    if (b == '\n'.code.toByte()) {
                                        if (line.size() > 0) terminalEvent(terminal, JSONObject(line.toString("UTF-8")))
                                        line.reset()
                                    } else { require(line.size() < 131072) { "终端协议行过大" }; line.write(b.toInt()) }
                                }
                            }
                            require(line.size() == 0) { "终端协议被截断" }
                        }
                    }
                } catch (e: Exception) {
                    terminal.error = e.message ?: "终端读取失败"; terminal.ready.completeExceptionally(e)
                    failTerminalInputs(terminal, IllegalStateException("终端输入结果未知：${terminal.error}", e))
                    terminalStore.update(sessionId, "ERROR", error = terminal.error)
                    throw e
                } finally {
                    failTerminalInputs(terminal, IllegalStateException("终端输入结果未知：PTY输出通道已结束"))
                }
            }
            // Capture native process, reader and session while launch locks are held.
            terminalRuns[sessionId] = terminal
            registry.registerSession(containerId, process, terminal.reader)
            terminal.reader.invokeOnCompletion { cause ->
                if (cause != null) scope.launch { catalog.lock(containerId).withLock { runCatching { finishTerminal(terminal, requested = false) } } }
            }
            terminal.reader.start()
            scope.launch {
                try {
                    awaitProcessExit(process)
                    catalog.lock(containerId).withLock { if (terminalRuns[sessionId] === terminal) finishTerminal(terminal, requested = false) }
                } catch (e: Exception) {
                    if (terminalRuns[sessionId] === terminal) terminalStore.update(sessionId, "ERROR", error = e.message)
                }
            }
            activity.service(); terminal
        } } }
        try { withTimeout(5000) { run.ready.await() }; sessionId }
        catch (e: Exception) {
            withContext(NonCancellable) { runCatching { catalog.lock(containerId).withLock { finishTerminal(run, requested = true) } }.onFailure { e.addSuppressed(it) } }
            throw e
        }
    }

    private fun failTerminalInputs(run: TerminalRun, error: Exception) = synchronized(run.inputLock) {
        run.pendingInputs.values.forEach { it.accepted.completeExceptionally(error) }
        run.pendingInputs.clear()
    }

    private fun terminalEvent(run: TerminalRun, event: JSONObject) {
        require(event.optString("stage") == "terminal") { "无效终端协议事件" }
        when (event.getString("type")) {
            "ready" -> { require(!run.ready.isCompleted && !run.stopping) { "重复或过期terminal ready" }; terminalStore.update(run.id, "RUNNING"); run.ready.complete(Unit) }
            "output" -> {
                require(run.ready.isCompleted && !run.ready.isCancelled && run.reportedExit == null) { "终端输出顺序错误" }
                val data = java.util.Base64.getDecoder().decode(event.getString("dataBase64")); require(data.size <= 65536)
                terminalStore.append(run.id, data)
            }
            "input-accepted", "input-refused" -> synchronized(run.inputLock) {
                // Once failure/close has abandoned pending input, a late ACK cannot revive it or corrupt cleanup.
                if (run.stopping || run.error != null) return@synchronized
                val request = event.opt("requestId")
                val bytes = event.opt("bytes")
                require((request is Int || request is Long) && (request as Number).toLong() > 0 &&
                    (bytes is Int || bytes is Long) && (bytes as Number).toLong() in 0..65536) { "PTY输入确认协议错误：无效requestId或bytes" }
                val requestId = (request as Number).toLong()
                val pending = run.pendingInputs[requestId] ?: error("PTY输入确认协议错误：未知或重复requestId")
                if (event.getString("type") == "input-refused") {
                    require(pending.protectedLine && (bytes as Number).toLong() == 0L)
                    run.pendingInputs.remove(requestId)
                    pending.accepted.completeExceptionally(ProtectedTerminalInputRefused())
                    return@synchronized
                }
                require((bytes as Number).toLong() == pending.bytes.toLong()) { "PTY输入确认协议错误：字节数不匹配" }
                terminalStore.inputAccepted(run.id, pending.bytes)
                run.pendingInputs.remove(requestId)
                pending.accepted.complete(Unit)
                Unit
            }
            "exit" -> {
                require(run.reportedExit == null); run.reportedExit = event.getInt("exitCode")
                failTerminalInputs(run, IllegalStateException("终端输入结果未知：PTY已退出"))
            }
            "error" -> {
                run.error = event.optString("message", "PTY启动失败")
                val failure = IllegalStateException("PTY拒收或输入结果未知：${run.error}")
                run.ready.completeExceptionally(failure); failTerminalInputs(run, failure)
                terminalStore.update(run.id, "ERROR", error = run.error)
            }
            else -> error("未知终端事件")
        }
    }

    private suspend fun terminalFrameLocked(run: TerminalRun, event: JSONObject) {
        require((event.optString("type") == "close" || (!run.stopping && run.error == null)) && terminalRuns[run.id] === run && run.process.isAlive) { "终端已经关闭、失败或正在收尾" }
        val bytes = (event.toString() + "\n").toByteArray(Charsets.UTF_8)
        val writing = scope.async(start = CoroutineStart.LAZY) { runInterruptible { run.process.outputStream.write(bytes); run.process.outputStream.flush() } }
        run.writes.add(writing); writing.invokeOnCompletion { run.writes.remove(writing) }; writing.start()
        try { withTimeout(3000) { writing.await() } }
        finally { if (!writing.isCompleted) writing.cancel() }
    }

    private suspend fun terminalFrame(run: TerminalRun, event: JSONObject) = run.writerMutex.withLock { terminalFrameLocked(run, event) }
    private suspend fun terminalAction(sessionId: String, event: JSONObject) = withContext(Dispatchers.IO) {
        val run = terminalRuns[sessionId] ?: error("终端不在运行")
        // A viewport can disappear during a resize. Complete an in-flight frame so a UI
        // cancellation never interrupts JSONL halfway through or shuts down the PTY.
        try { withContext(NonCancellable) { terminalFrame(run, event) } }
        catch (e: Exception) {
            run.error = e.message ?: "终端输入失败"
            withContext(NonCancellable) { runCatching { catalog.lock(run.containerId).withLock { finishTerminal(run, requested = true) } }.onFailure { e.addSuppressed(it) } }
            throw e
        }
    }

    suspend fun sendTerminalInput(sessionId: String, input: String) =
        sendTerminalFrameInput(sessionId, input, protectedLine = false)

    internal suspend fun sendProtectedTerminalLine(sessionId: String, line: String) {
        require(validProtectedTerminalLine(line))
        sendTerminalFrameInput(sessionId, line + "\r", protectedLine = true)
    }

    private suspend fun sendTerminalFrameInput(sessionId: String, input: String, protectedLine: Boolean) = withContext(Dispatchers.IO) {
        val bytes = input.toByteArray(Charsets.UTF_8); require(bytes.size <= 65536) { "单次终端输入不能超过65536字节" }
        require(terminalInputAckTimeoutMs > 0)
        val run = terminalRuns[sessionId] ?: error("终端不在运行")
        try {
            run.writerMutex.withLock {
                val pending = TerminalInput(bytes.size, protectedLine)
                val requestId = synchronized(run.inputLock) {
                    check(!run.stopping && run.error == null && run.process.isAlive && terminalRuns[sessionId] === run) { "终端已经关闭、失败或正在收尾" }
                    check(run.nextInputRequestId > 0 && run.nextInputRequestId < Long.MAX_VALUE) { "PTY输入requestId已耗尽" }
                    val next = run.nextInputRequestId++
                    // Register and count before writing: the reader can receive an immediate ACK after flush.
                    terminalStore.inputSubmitted(sessionId, bytes.size)
                    run.pendingInputs[next] = pending
                    next
                }
                try {
                    terminalFrameLocked(run, JSONObject().put("type", if (protectedLine) "protected-input" else "input").put("requestId", requestId)
                        .put("dataBase64", java.util.Base64.getEncoder().encodeToString(bytes)))
                    try { withTimeout(terminalInputAckTimeoutMs) { pending.accepted.await() } }
                    catch (e: TimeoutCancellationException) {
                        throw IllegalStateException("PTY输入确认超时，结果未知；不得自动重发", e)
                    }
                } catch (e: ProtectedTerminalInputRefused) {
                    throw e
                } catch (e: Exception) {
                    val failure = if (e is TimeoutCancellationException)
                        IllegalStateException("PTY输入提交超时，结果未知；不得自动重发", e) else e
                    run.error = failure.message ?: "终端输入失败，结果未知；不得自动重发"
                    failTerminalInputs(run, IllegalStateException("终端输入结果未知：${run.error}", failure))
                    throw failure
                } finally {
                    synchronized(run.inputLock) { run.pendingInputs.remove(requestId) }
                }
            }
        } catch (e: ProtectedTerminalInputRefused) {
            // The master wrote no bytes. Leave the session running, without a retry.
            throw e
        } catch (e: Exception) {
            run.error = e.message ?: "终端输入失败，结果未知；不得自动重发"
            failTerminalInputs(run, IllegalStateException("终端输入结果未知：${run.error}", e))
            withContext(NonCancellable) {
                runCatching { catalog.lock(run.containerId).withLock { finishTerminal(run, requested = true) } }.onFailure { e.addSuppressed(it) }
            }
            throw e
        }
    }

    suspend fun resizeTerminal(sessionId: String, rows: Int, cols: Int) {
        terminalDimensions(rows, cols); terminalAction(sessionId, JSONObject().put("type", "resize").put("rows", rows).put("cols", cols))
    }

    suspend fun readTerminalOutput(sessionId: String, afterSequence: Long, maxBytes: Int): TerminalOutput =
        terminalStore.read(sessionId, afterSequence, maxBytes)
    suspend fun closeTerminal(sessionId: String) = withContext(Dispatchers.IO) {
        val run = terminalRuns[sessionId]
        if (run == null) { require(terminalStore.row(sessionId).state in listOf("CLOSED", "ERROR")); return@withContext }
        catalog.lock(run.containerId).withLock { finishTerminal(run, requested = true) }
    }

    /** Called with container lock. Failed cleanup stays registered and cannot hide a writer. */
    private suspend fun finishTerminal(run: TerminalRun, requested: Boolean, deadline: Long = System.nanoTime() + 4_000_000_000L) = withContext(NonCancellable) {
        if (terminalRuns[run.id] !== run) return@withContext
        val sendClose = requested && !run.stopping && run.process.isAlive
        try {
            withTimeout(runtime.remaining(deadline)) {
                // A dead wrapper can still have ready, ACK, output and exit frames in its pipe.
                // isAlive already rejects new writes. Keep pending ACKs valid until EOF.
                if (!requested && !run.process.isAlive && !run.reader.isCompleted) {
                    terminalStore.update(run.id, "CLOSING", error = run.error)
                    if (withTimeoutOrNull(1000) { run.reader.join(); true } != true && run.error == null) {
                        run.error = "PTY退出后读取超时，末尾输出可能不完整"
                    }
                }
                synchronized(run.inputLock) {
                    run.stopping = true
                    failTerminalInputs(run, IllegalStateException("终端输入结果未知：会话正在关闭；不得自动重发"))
                }
                if (sendClose) {
                    withTimeoutOrNull(200) { runCatching { terminalFrame(run, JSONObject().put("type", "close")) } }
                }
                terminalStore.update(run.id, "CLOSING", error = run.error)
                runtime.terminate(run.process, deadline)
                // Android interrupts a pending read if another thread closes its pipe.
                // Allow the PTY's final output and exit frame to reach EOF first. Natural
                // exit already had a grace period above while ACKs were still accepted.
                runtime.drainReader(run.process, run.reader, eofWaitMs = if (requested) 1000 else 150)
                runtime.closeProcessIo(run.process)
                val writes = run.writes.toList(); writes.forEach { it.cancel() }
                check(withTimeoutOrNull(600) { writes.joinAll(); true } == true) { "终端输入IO仍在收尾" }
                val code = run.reportedExit ?: run.process.exitValue()
                if (!requested && run.reportedExit == null && run.error == null) run.error = "PTY缺少退出事件（wrapper exit $code）"
                terminalRuns.remove(run.id, run)
                registry.releaseSession(run.containerId, run.process)
                terminalStore.update(run.id, if (run.error == null) "CLOSED" else "ERROR", code, run.error, closed = true)
                run.ready.completeExceptionally(IllegalStateException(run.error ?: "终端已结束"))
            }
        } catch (e: Exception) {
            run.error = e.message; terminalStore.update(run.id, "ERROR", error = e.message)
            throw e
        } finally { activity.service() }
    }

    /** Caller holds the container lock. A false result identifies a plain exec. */
    suspend fun closeProcess(process: Process, deadline: Long): Boolean {
        val terminal = terminalRuns.values.firstOrNull { it.process === process } ?: return false
        finishTerminal(terminal, requested = true, deadline = deadline)
        return true
    }
}
