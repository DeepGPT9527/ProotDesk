package dev.prootdesk

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

/** Serializes start, exit, stop and exec for each container generation. */
internal class ContainerRuntime(
    private val scope: CoroutineScope,
    private val catalog: EngineInventory,
    private val registry: ContainerProcesses,
    private val runtime: ProcessRuntime,
    private val activity: EngineActivity,
    private val terminals: TerminalCoordinator,
    settings: ContainerLifecycleSettings,
    upgrading: (String) -> Boolean,
) {
    val automation = ContainerAutomation(
        scope, catalog, activity, settings, upgrading, { startLocked(it) }, ::stopLocked,
    )

    private val requestedStops = ConcurrentHashMap.newKeySet<Process>()
    private val readers = ConcurrentHashMap<Process, Job>()
    private val exitJobs = ConcurrentHashMap<Process, Job>()
    private fun appendLog(id: String, bytes: ByteArray, n: Int) {
        val f = File(catalog.dir(id), "container.log")
        synchronized(f.path.intern()) {
            if (f.length() + n > 1048576) f.writeBytes(if (f.exists()) f.readBytes().takeLast(524288).toByteArray() else byteArrayOf())
            f.appendBytes(bytes.copyOf(n))
        }
    }

    private fun log(id: String, text: String) { val b = (text + "\n").toByteArray(); appendLog(id, b, b.size) }
    fun warnLog(id: String, text: String): String? = runCatching<String?> { log(id, text); null }.getOrElse {
        activity.task("[log $id] ${it.message}", level = TaskLevel.WARN); "Log write failed: ${it.message}"
    }

    private suspend fun drain(p: Process) {
        readers[p]?.let { reader -> runtime.drainReader(p, reader); readers.remove(p, reader) }
    }

    private suspend fun closeSessions(id: String, deadline: Long = System.nanoTime() + 4_000_000_000L) {
        val snapshot = registry.sessionProcesses(id).toList()
        snapshot.forEach { runtime.requestRuntimeStop(it) }
        val failures = supervisorScope {
            snapshot.map { p -> async {
                runCatching {
                    withTimeout(runtime.remaining(deadline)) {
                        if (!terminals.closeProcess(p, deadline)) {
                            runtime.terminate(p, deadline); runtime.drainReader(p, registry.reader(p)); runtime.closeProcessIo(p)
                            registry.releaseSession(id, p)
                        }
                    }
                }.exceptionOrNull()
            } }.awaitAll().filterNotNull()
        }
        registry.pruneSessions(id)
        failures.firstOrNull()?.let { failure -> failures.drop(1).forEach { failure.addSuppressed(it) }; throw failure }
    }

    private suspend fun settleExit(id: String, p: Process, code: Int, message: String) {
        // Caller holds the container lock. Remove only the matching generation.
        if (registry.main(id) !== p) return
        var warning = warnLog(id, message)
        try { closeSessions(id) }
        catch (e: Exception) {
            activity.task("[exec cleanup $id] ${e.message}", level = TaskLevel.ERROR)
            catalog.state(id, Status.ERROR, code, "退出清理未完成：${e.message}"); activity.service()
            return // Keep this generation registered: no new main may hide live execs.
        }
        if (!registry.removeMain(id, p)) return
        runtime.releaseRuntime(p)
        try { catalog.save(File(catalog.dir(id), "meta.json"), catalog.meta(id).put("exitCode", code)) }
        catch (e: Exception) { activity.task("[metadata $id] ${e.message}", level = TaskLevel.WARN); warning = "Metadata write failed: ${e.message}" }
        catalog.state(id, Status.STOPPED, code, warning)
        if (!requestedStops.remove(p)) automation.scheduleAutomaticRestart(id, code)
        activity.service()
    }

    suspend fun startLocked(id: String, allowSuperseded: Boolean = false, allowDataReservation: Boolean = false) {
        var starting = false
        try {
            catalog.runtimeMountMutex.withLock {
                requireOperation(!registry.hasProcesses(id), OperationProblem.CONTAINER_BUSY) { "Already running or exit cleanup pending" }
                requireOperation(catalog.containers.value.any { it.id == id }, OperationProblem.CONTAINER_MISSING) { "Container missing" }
                val saved = catalog.meta(id)
                requireOperation(!saved.optBoolean("upgradeRestoreRequired"), OperationProblem.UPGRADE_DATA_PENDING) { "升级备份恢复尚未确认，不能启动" }
                requireOperation(!saved.has("upgradeDataReady") || saved.optBoolean("upgradeDataReady"), OperationProblem.UPGRADE_DATA_PENDING) { "候选数据副本未完成，不能启动隐藏旧数据的候选" }
                requireOperation(saved.optString("upgradeFromId").let { it.isBlank() || !registry.isContainerActive(it) }, OperationProblem.PREDECESSOR_ACTIVE) { "旧容器仍在运行，请先停止旧容器再启动候选" }
                if (!allowDataReservation) {
                    catalog.requireSourcesUnreserved(catalog.volumeStore.readMounts(saved, id), "数据来源正在升级备份，请等待完成")
                }
                requireOperation(allowSuperseded || saved.optString("supersededById").isBlank(), OperationProblem.SUPERSEDED) {
                    "容器已被升级替代，请使用显式回滚后再启动"
                }
                starting = true
                catalog.state(id, Status.STARTING)
                val (a, e) = registry.argv(id)
                activity.begin()
                val p = try { activity.service(strict = true); runtime.launchRuntime(id, a, e) }
                finally { activity.end() }
                registry.registerMain(id, p)
                warnLog(id, "[start]")
                catalog.state(id, Status.RUNNING)
                currentCoroutineContext().ensureActive()
                readers[p] = scope.launch {
                    try {
                        runInterruptible {
                            p.inputStream.use { stream ->
                                drainRuntimeOutput(stream, { bytes, count -> appendLog(id, bytes, count) }) {
                                    activity.task("[log $id] Container log unavailable, output will be discarded", level = TaskLevel.WARN)
                                }
                            }
                        }
                    }
                    catch (e: Exception) { activity.task("[log reader $id] ${e.message}", level = TaskLevel.WARN) }
                }
                exitJobs[p] = scope.launch {
                    try {
                        val exit = awaitProcessExit(p)
                        try { drain(p) }
                        catch (e: Exception) {
                            catalog.lock(id).withLock { if (registry.main(id) === p) catalog.state(id, Status.ERROR, exit, "读取清理未完成：${e.message}") }
                            return@launch
                        }
                        catalog.lock(id).withLock { settleExit(id, p, exit, "[exit $exit]") }
                    } finally { exitJobs.remove(p) }
                }
                activity.service()
            }
        } catch (e: Exception) {
            if (!starting) throw e
            // The shared mount lock has been released before any potentially
            // slow process/reader cleanup. The caller still owns this container.
            withContext(NonCancellable) {
                registry.main(id)?.let { p ->
                    runCatching { runtime.terminate(p); drain(p); runtime.closeProcessIo(p) }
                        .onFailure { e.addSuppressed(it); activity.task("[start cleanup $id] ${it.message}", level = TaskLevel.WARN) }
                    if (!p.isAlive && readers[p]?.isCompleted != false && runtime.ioClosed(p) && registry.removeMain(id, p)) runtime.releaseRuntime(p)
                }
                runCatching { closeSessions(id) }.onFailure { e.addSuppressed(it) }
                catalog.state(id, Status.ERROR, error = e.message); activity.service()
            }
            throw e
        }
    }

    suspend fun start(id: String) = withContext(Dispatchers.IO) {
        catalog.lock(id).withLock { automation.cancelAutomaticRestart(id); startLocked(id) }
    }

    suspend fun stopLocked(id: String): Unit = withContext(NonCancellable) {
        automation.cancelAutomaticRestart(id)
        val p = registry.main(id)
        // Keep the stop intent through timeouts. A later exit callback for this exact
        // process must not treat its non-zero exit as a new failure.
        if (p != null) requestedStops.add(p)
        val deadline = System.nanoTime() + 4_000_000_000L
        // Publish stop to the WHOLE generation before waiting for any one of its
        // main/exec/PTY processes. N sessions share one deadline, not N timeouts.
        (listOfNotNull(p) + registry.sessionProcesses(id)).forEach { runtime.requestRuntimeStop(it) }
        catalog.state(id, Status.STOPPING)
        val failures = supervisorScope {
            listOf(async { runCatching { closeSessions(id, deadline) }.exceptionOrNull() }, async {
                runCatching { if (p != null) withTimeout(runtime.remaining(deadline)) { runtime.terminate(p, deadline); drain(p); runtime.closeProcessIo(p) } }.exceptionOrNull()
            }).awaitAll().filterNotNull()
        }
        val stopFailure = failures.firstOrNull()
        if (stopFailure != null) {
            failures.drop(1).forEach { stopFailure.addSuppressed(it) }
            catalog.state(id, Status.ERROR, error = "停止未完成：${stopFailure.message}"); activity.service()
            throw stopFailure
        }
        if (p != null) {
            settleExit(id, p, p.exitValue(), "[stopped ${p.exitValue()}]")
        } else {
            catalog.state(id, Status.STOPPED, catalog.containers.value.find { it.id == id }?.exitCode)
            activity.service()
        }
    }

    suspend fun stop(id: String) = withContext(Dispatchers.IO) {
        catalog.lock(id).withLock { stopLocked(id) }
    }

    suspend fun restart(id: String) = withContext(Dispatchers.IO) {
        catalog.lock(id).withLock { stopLocked(id); startLocked(id) }
    }

    fun logs(id: String): String { val f = File(catalog.dir(id), "container.log"); return synchronized(f.path.intern()) { if (f.exists()) f.readText().takeLast(32768) else "暂无日志" } }
    suspend fun exec(id: String, command: List<String>): String = withContext(Dispatchers.IO) {
        require(command.isNotEmpty())
        val (p, reading) = catalog.lock(id).withLock { catalog.runtimeMountMutex.withLock {
            requireOperation(registry.main(id)?.isAlive == true, OperationProblem.RUNNING_REQUIRED) { "Exec requires a running container" }
            val mounts = catalog.volumeStore.readMounts(catalog.meta(id), id)
            catalog.requireSourcesUnreserved(mounts)
            val (a, e) = registry.argv(id, command)
            val process = runtime.launchRuntime(id, a, e)
            val reader = scope.async(start = CoroutineStart.LAZY) {
                runInterruptible {
                    process.outputStream.close()
                    val out = StringBuilder(); val b = CharArray(4096)
                    process.inputStream.reader(Charsets.UTF_8).use { s -> while (true) {
                        val n = s.read(b); if (n < 0) break
                        out.append(b, 0, n)
                        if (out.length > 65536) {
                            val cut = out.length - 65536
                            out.delete(0, cut + if (out[cut].isLowSurrogate()) 1 else 0)
                        }
                    } }
                    out.toString()
                }
            }
            // Register both before a container stop can acquire this same lock.
            registry.registerSession(id, process, reader)
            reader.start()
            activity.service()
            process to reader
        } }
        try { reading.await() + "\n[exec exit ${awaitProcessExit(p)}]" }
        finally {
            withContext(NonCancellable) {
                try {
                    runtime.terminate(p); runtime.closeProcessIo(p); runtime.drainReader(p, registry.reader(p))
                    registry.releaseSession(id, p)
                } finally { activity.service() }
            }
        }
    }

    internal fun stopAll() { scope.launch {
        (catalog.containers.value.map { it.id } + registry.ids()).toSet().forEach { id ->
            runCatching { catalog.lock(id).withLock { if (registry.hasProcesses(id)) stopLocked(id) } }
                .onFailure { e -> activity.task("[stop $id] ${e.javaClass.simpleName}", level = TaskLevel.ERROR) }
        }
    } }
    internal suspend fun awaitExitCleanup() { exitJobs.entries.filter { !it.key.isAlive }.forEach { it.value.join() } }

    suspend fun shutdown() {
        registry.ids().forEach { stop(it) }
        awaitExitCleanup()
    }
}
