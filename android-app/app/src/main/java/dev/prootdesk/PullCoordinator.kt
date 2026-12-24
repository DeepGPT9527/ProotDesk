package dev.prootdesk

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Runtime state for one pull generation. It is separate from the persisted task row. */
internal class PullRun(val id: String, private val current: (PullRun) -> Boolean) {
    fun isCurrent() = current(this) && !stopRequested
    lateinit var job: Job
    val result = CompletableDeferred<Unit>()
    @Volatile var stopRequested = false
    @Volatile var process: Process? = null
    @Volatile var reader: Job? = null
}

/** Coordinates pull generations, cancellation, resumption and cache cleanup. */
internal class PullCoordinator(
    private val scope: CoroutineScope,
    private val store: PullTaskStore,
    private val catalog: EngineInventory,
    private val core: CoreRunner,
    private val activity: EngineActivity,
) {
    private val runs = ConcurrentHashMap<String, PullRun>()

    private var accepting = true

    // Only cache cleanup holds this gate during IO. Register each worker before crossing it.
    private val cacheMutex = Mutex()
    val tasks get() = store.tasks
    private fun isCurrent(run: PullRun) = runs[run.id] === run

    private fun readyImage(task: PullTask): Boolean = runCatching {
        val d = catalog.imageDir(task.id); val c = catalog.config(d)
        c.getString("image") == task.reference && c.getString("platform") == "linux/arm64" &&
            (task.imageDigest == null || c.getString("digest") == task.imageDigest) &&
            Files.isDirectory(File(d, "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS)
    }.getOrDefault(false)

    // Register the worker and publish its row before shutdown can take a snapshot.
    // Neither the worker nor its stop path needs this monitor.
    @Synchronized
    private fun startRun(id: String, reference: String? = null): PullRun {
        check(accepting && scope.isActive) { "引擎已经关闭" }
        val run = PullRun(id, ::isCurrent)
        run.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                catalog.lock("pull-$id").withLock { runPull(run) }
                run.result.complete(Unit)
            } catch (e: Exception) {
                if (!run.stopRequested && e !is CancellationException)
                    store.failedInMemory(id, e.message ?: "拉取失败")
                run.result.completeExceptionally(e)
                if (!run.stopRequested && e !is CancellationException) activity.task("[pull $id] ${e.message}", LogSource.PULL, id, level = TaskLevel.ERROR)
            }
        }
        if (runs.putIfAbsent(id, run) != null) {
            run.job.cancel()
            error("拉取进程正在运行或清理")
        }
        run.job.invokeOnCompletion { cause ->
            if (!run.result.isCompleted) run.result.completeExceptionally(cause ?: CancellationException("拉取已停止"))
            if (run.process?.let { core.settledCore(it) } != false && run.reader?.isCompleted != false) runs.remove(id, run)
        }
        try {
            if (reference == null) store.begin(id) else store.create(id, reference)
        } catch (e: Exception) {
            run.job.cancel()
            runs.remove(id, run)
            throw e
        }
        run.job.start()
        return run
    }

    private fun newRun(ref: String): PullRun {
        require(ref.isNotBlank())
        return startRun(newObjectId(), ref.trim())
    }

    fun enqueue(ref: String): String = newRun(ref).id

    suspend fun pull(ref: String): String = withContext(Dispatchers.IO) {
        val run = newRun(ref)
        try {
            run.result.await()
            run.id
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) withContext(NonCancellable) { stop(run.id, remove = false, paused = false) }
            throw e
        }
    }

    private suspend fun runPull(run: PullRun) {
        cacheMutex.withLock { currentCoroutineContext().ensureActive() }
        val id = run.id
        val task = store.get(id)
        var pullExecuted = false
        try {
            if (!readyImage(task)) {
                pullExecuted = true
                val pin = task.imageDigest?.let { mapOf("PROOTDESK_PIN_DIGEST" to it) } ?: emptyMap()
                core.run(listOf("pull", task.reference, catalog.imageDir(id).canonicalPath), pin, run) { event ->
                    if (run.isCurrent()) store.event(id, event)
                }
            }
            check(readyImage(store.getOrNull(id) ?: task)) { "引擎未生成完整镜像" }
            val completed = store.getOrNull(id) ?: task
            catalog.recordImageFacts(id, completed.layers.takeIf { it.isNotEmpty() }?.let { completed.totalBytes }, recordAddition = pullExecuted)
            catalog.refresh()
            if (!run.stopRequested) {
                store.finish(id, true, "镜像已就绪")
                activity.service()
            } else throw CancellationException("拉取已停止")
        } catch (e: Exception) {
            val ready = readyImage(store.getOrNull(id) ?: task)
            val reaped = run.process?.let { core.settledCore(it) } != false
            withContext(NonCancellable) {
                if (ready) {
                    val completed = store.getOrNull(id) ?: task
                    catalog.recordImageFacts(id, completed.layers.takeIf { it.isNotEmpty() }?.let { completed.totalBytes }, recordAddition = pullExecuted)
                    catalog.refresh()
                }
                if (!run.stopRequested) {
                    store.finish(id, ready && reaped,
                        if (ready && reaped) "镜像已完成" else e.message ?: "拉取失败，可继续重试")
                    activity.service()
                }
            }
            if (run.stopRequested || !ready || !reaped) throw e
        }
    }

    internal suspend fun storageReport(availableBytes: Long): StorageReport = withContext(Dispatchers.IO) {
        val scanContext = currentCoroutineContext()
        StorageInventory.scan(catalog.home, availableBytes, tasks.value) { scanContext.ensureActive() }
    }

    internal suspend fun clearDownloadCache(preview: CachePreview): Long = withContext(Dispatchers.IO) {
        if (!cacheMutex.tryLock()) throw CacheBusy()
        try {
            if (runs.isNotEmpty()) throw CacheBusy()
            StorageInventory.clear(catalog.home, tasks.value, preview)
        } finally {
            cacheMutex.unlock()
        }
    }

    private suspend fun resumeRun(id: String): PullRun = catalog.lock("pull-control-$id").withLock {
        check(scope.isActive) { "引擎已经关闭" }
        requireObjectId(id)
        val previous = runs[id]
        if (previous != null) {
            val state = store.get(id).state
            require(state in listOf(PullState.FAILED, PullState.PAUSED, PullState.INTERRUPTED) &&
                previous.process?.let { core.settledCore(it) } != false && previous.reader?.isCompleted != false) {
                "拉取进程仍在运行或清理，请稍后重试"
            }
            check(withTimeoutOrNull(1000) { previous.job.join(); true } == true) { "上一代拉取仍在收尾" }
            runs.remove(id, previous)
        }
        startRun(id)
    }

    suspend fun resume(id: String) = withContext(Dispatchers.IO) { resumeRun(id); Unit }

    suspend fun retry(id: String) = withContext(Dispatchers.IO) {
        val run = resumeRun(id)
        try {
            run.result.await()
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) withContext(NonCancellable) { stop(id, remove = false, paused = false) }
            throw e
        }
    }

    private suspend fun stop(id: String, remove: Boolean, paused: Boolean) = catalog.lock("pull-control-$id").withLock {
        requireObjectId(id)
        val task = store.getOrNull(id) ?: return@withLock
        val run = runs[id]
        try {
            if (run != null) {
                run.stopRequested = true
                run.job.cancel(CancellationException("用户停止拉取"))
                core.stopPull(run)
                runs.remove(id, run)
            }
            val complete = readyImage(store.getOrNull(id) ?: task)
            if (complete) catalog.refresh()
            if (remove) store.remove(id)
            else if (complete) store.completed(id, "镜像已提交，无需继续下载")
            else if (paused) store.paused(id) else store.interrupted(id)
            activity.service()
        } catch (e: Exception) {
            try { store.failedCleanup(id, "停止未完成：${e.message}") }
            catch (persist: Exception) {
                if (persist is CancellationException) throw persist
                e.addSuppressed(persist)
                store.failedInMemory(id, "停止状态保存失败：${e.message}")
            }
            activity.task("[pull cleanup $id] ${e.message}", LogSource.PULL, id, level = TaskLevel.WARN)
            throw e
        }
    }

    suspend fun pause(id: String) = withContext(Dispatchers.IO + NonCancellable) { stop(id, remove = false, paused = true) }
    suspend fun remove(id: String) = withContext(Dispatchers.IO + NonCancellable) { stop(id, remove = true, paused = false) }

    @Synchronized
    fun closeRegistration() {
        accepting = false
    }

    suspend fun shutdown() {
        runs.keys.toList().forEach { stop(it, remove = false, paused = false) }
    }
}
