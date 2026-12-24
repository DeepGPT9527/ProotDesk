package dev.prootdesk

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Owns the create queue, cancellation, staged clones and reconciliation of interrupted jobs. */
internal class ContainerCreation(
    private val scope: CoroutineScope,
    private val catalog: EngineInventory,
    private val core: CoreRunner,
    private val activity: EngineActivity,
    private val createTaskStore: CreateTaskStore,
) {
    private val createJobs = ConcurrentHashMap<String, Job>()
    private val createRegistryLock = Any()
    private var createAccepting = true
    val pendingReviews = MutableStateFlow<List<CreateTask>>(emptyList())
    val createRecoveryIssues = MutableStateFlow<List<String>>(emptyList())

    private fun logCreate(id: String, message: String, level: TaskLevel = TaskLevel.INFO) {
        activity.task("[container-create $id] $message", level = level)
    }

    // Only a published, readable container can resolve an interrupted create as successful.
    // A missing legacy meta.json is ambiguous even when there is a matching task ID.
    fun reconcileCreates() {
        val entries = catalog.containerRoot.listFiles() ?: return
        val issues = sortedSetOf<String>()
        val visible = catalog.containers.value.associateBy { it.id }
        entries.forEach { entry ->
            when {
                entry.name.startsWith(".creating-") || entry.name.startsWith(".staging-clone-") -> issues.add(entry.name)
                !entry.name.startsWith(".") && entry.name !in visible -> issues.add(entry.name)
            }
        }
        for (row in createTaskStore.unresolvedTasks()) {
            val id = row.containerId
            val published = visible[id]
            if (published?.imageId == row.imageId && !catalog.hasCreateStage(id) &&
                Files.isDirectory(File(catalog.dir(id), "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS) &&
                runCatching { catalog.meta(id).getJSONArray("mounts") }.isSuccess) {
                runCatching { createTaskStore.update(row.id, "SUCCEEDED", "committed", "已核对容器提交结果") }
                    .onFailure {
                        issues.add(id)
                        logCreate(row.id, "reconciled status could not be saved", TaskLevel.WARN)
                    }
            } else if (published != null || !Files.notExists(catalog.dir(id).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                issues.add(id)
            } else if (!catalog.hasCreateStage(id)) {
                issues.add("未找到容器目录，创建任务待核对：" + row.id)
            }
        }
        pendingReviews.value = createTaskStore.unresolvedTasks()
        createRecoveryIssues.value = issues.toList()
    }

    suspend fun archiveReviewedTask(row: CreateTask) = reviewCreate(row, restore = false)

    suspend fun restoreInterruptedTask(row: CreateTask) = reviewCreate(row, restore = true)

    private suspend fun reviewCreate(row: CreateTask, restore: Boolean) = withContext(Dispatchers.IO) {
        catalog.volumeMutex.withLock {
            catalog.inventoryMutex.withLock {
                val id = row.containerId
                val stage = catalog.createStage(id)
                check(row in createTaskStore.unresolvedTasks() && !createJobs.containsKey(row.id))
                core.requireCoreTargetIdle(stage)
                val target = catalog.dir(id).toPath()
                check(Files.notExists(target, LinkOption.NOFOLLOW_LINKS))
                if (restore) {
                    check(row.state == CreateTaskStore.INTERRUPTED)
                    val entries = checkNotNull(catalog.containerRoot.listFiles())
                    check(entries.none { it.name.startsWith(".staging-clone-.creating-$id-") ||
                        it.name.startsWith(".staging-clone-$id-") })
                    catalog.config(stage).getString("image")
                    check(Files.isDirectory(File(stage, "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS))
                    val file = File(stage, "meta.json")
                    check(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
                    val metadata = JSONObject(file.readText())
                    check(metadata.getString("imageId") == row.imageId && metadata.getString("name").isNotBlank())
                    check(metadata.getInt("schemaVersion") == 3)
                    catalog.volumeStore.readMounts(metadata, id).forEach { catalog.volumeStore.source(it) }
                    Files.move(stage.toPath(), target, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                } else {
                    check(!catalog.hasCreateStage(id))
                    createTaskStore.archive(row.id)
                }
                catalog.refreshLocked()
                reconcileCreates()
                check(row !in pendingReviews.value)
            }
        }
    }

    private suspend fun cleanupCancelledCreate(operationId: String): Throwable? = withContext(NonCancellable) {
        val target = catalog.createStage(operationId)
        runCatching {
            check(!core.busyTarget(target.canonicalPath)) {
                "创建 $operationId 的核心进程或IO仍在收尾；保留目标与暂存目录，不自动重复创建"
            }
            CloneStagingCleanup.removeFor(catalog.containerRoot, operationId, creating = true)
            require(target.parentFile == catalog.containerRoot.absoluteFile) { "创建目标目录越界" }
            SafeFiles.deleteTree(target)
            catalog.refresh()
        }.exceptionOrNull()?.also {
            logCreate(operationId, "cleanup pending: ${it.javaClass.simpleName}", TaskLevel.WARN)
        }
    }

    private fun recordCancellation(taskId: String, committed: Boolean, unresolved: Boolean) {
        when {
            committed -> {
                createTaskStore.update(taskId, "SUCCEEDED", "committed", "取消到达前容器已提交，结果保留")
                logCreate(taskId, "cancel requested after commit; result preserved")
            }
            unresolved -> {
                createTaskStore.update(taskId, "CLEANUP_PENDING", "cleanup-pending", "取消已发出；目录状态待核对，请勿重复创建")
                logCreate(taskId, "cancel requested; cleanup pending", TaskLevel.WARN)
            }
            else -> {
                createTaskStore.update(taskId, "CANCELLED", "cancelled", "创建已取消并完成清理")
                logCreate(taskId, "cancelled; cleanup complete")
            }
        }
    }

    val createTasks: StateFlow<List<CreateTask>> get() = createTaskStore.tasks

    fun launchContainerCreate(imageId: String, name: String, cmd: List<String>?,
        env: Map<String, String>, workdir: String?,
        ports: List<String>?, mounts: List<MountRequest>): String {
        val taskId = newObjectId()
        val containerId = newObjectId()
        synchronized(createRegistryLock) {
            check(createAccepting && scope.isActive) { "引擎已经关闭" }
            createTaskStore.enqueue(taskId, containerId, imageId)
        }
        val safeCmd = cmd?.toList(); val safeEnv = env.toMap(); val safePorts = ports?.toList(); val safeMounts = mounts.toList()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val workerJob = currentCoroutineContext()[Job]!!
            activity.begin()
            try {
                activity.service()
                synchronized(createRegistryLock) {
                    if (createTaskStore.get(taskId).state == CreateTaskStore.QUEUED)
                        createTaskStore.update(taskId, "RUNNING", "waiting-image-lock", "正在等待镜像锁")
                }
                val createdId = createWithId(containerId, imageId, name, safeCmd, safeEnv, workdir, safePorts, safeMounts) { stage ->
                    synchronized(createRegistryLock) {
                        if (createTaskStore.get(taskId).state == CreateTaskStore.RUNNING) {
                            runCatching { createTaskStore.update(taskId, "RUNNING", stage, when (stage) {
                                "clone" -> "正在复制镜像rootfs"
                                "mount-initialization" -> "正在初始化挂载和容器元数据"
                                "committed" -> "容器已提交"
                                else -> "正在处理容器创建"
                            }) }.onFailure { logCreate(taskId, "stage status persistence failed", TaskLevel.WARN) }
                        }
                    }
                    activity.service()
                }
                synchronized(createRegistryLock) {
                    if (workerJob.isActive && createTaskStore.get(taskId).state == CreateTaskStore.RUNNING) {
                        runCatching { createTaskStore.update(taskId, "SUCCEEDED", "committed", "容器已创建") }
                            .onFailure { logCreate(taskId, "succeeded as $createdId; terminal task status could not be saved", TaskLevel.WARN) }
                    }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    val target = catalog.dir(containerId)
                    val committed = runCatching { catalog.meta(containerId).getString("imageId") == imageId }.getOrDefault(false)
                    val hasStaging = catalog.hasCreateStage(containerId)
                    val unresolved = Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS) || hasStaging || e.suppressed.isNotEmpty() ||
                        core.busyTarget(catalog.createStage(containerId).canonicalPath)
                    synchronized(createRegistryLock) {
                        runCatching { recordCancellation(taskId, committed, unresolved) }
                            .onFailure { logCreate(taskId, "cancellation status could not be saved", TaskLevel.WARN) }
                    }
                }
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    val committed = runCatching { catalog.meta(containerId).getString("imageId") == imageId }.getOrDefault(false)
                    val unresolved = Files.exists(catalog.dir(containerId).toPath(), LinkOption.NOFOLLOW_LINKS) ||
                        catalog.hasCreateStage(containerId) || e.suppressed.isNotEmpty()
                    synchronized(createRegistryLock) {
                        runCatching { createTaskStore.update(taskId,
                            when { committed -> "SUCCEEDED"; unresolved -> "CLEANUP_PENDING"; else -> "FAILED" },
                            when { committed -> "committed"; unresolved -> "cleanup-pending"; else -> "failed" },
                            if (committed) "容器已提交，报告异常不回滚结果" else "创建失败，核对目录状态：${e.javaClass.simpleName}") }
                            .onFailure { logCreate(taskId, "terminal task status could not be saved", TaskLevel.WARN) }
                    }
                    if (committed) logCreate(taskId, "committed-result-preserved: ${e.javaClass.simpleName}", TaskLevel.WARN)
                    else logCreate(taskId, "failed: ${e.javaClass.simpleName}", TaskLevel.ERROR)
                }
            } finally {
                synchronized(createRegistryLock) { createJobs.remove(taskId) }
                activity.end()
                activity.service()
            }
        }
        synchronized(createRegistryLock) {
            if (createTaskStore.get(taskId).state == CreateTaskStore.QUEUED && createAccepting && scope.isActive) {
                check(createJobs.putIfAbsent(taskId, job) == null)
                job.invokeOnCompletion {
                    synchronized(createRegistryLock) {
                        createJobs.remove(taskId, job)
                        val row = createTaskStore.getOrNull(taskId)
                        if (row?.state in setOf("QUEUED", "RUNNING", "CANCELLING")) {
                            runCatching { createTaskStore.update(taskId, "INTERRUPTED", row!!.stage, "任务已结束但最终状态未确认；核对容器ID后再操作") }
                                .onFailure { logCreate(taskId, "interrupted status could not be saved", TaskLevel.WARN) }
                        }
                    }
                    activity.service()
                }
                job.start()
            } else if (createTaskStore.getOrNull(taskId)?.state == CreateTaskStore.QUEUED) {
                createTaskStore.update(taskId, "CANCELLED", "cancelled", "引擎开始关闭；任务未启动clone")
                logCreate(taskId, "cancelled before clone during shutdown")
            }
            Unit
        }
        runCatching { activity.service() }
        return taskId
    }

    fun containerCreateTask(taskId: String): CreateTask? = createTaskStore.getOrNull(taskId)

    suspend fun cancelContainerCreate(taskId: String) = withContext(Dispatchers.IO + NonCancellable) {
        val job = synchronized(createRegistryLock) {
            val row = createTaskStore.getOrNull(taskId) ?: throw IllegalArgumentException("创建任务不存在")
            if (row.state !in setOf("QUEUED", "RUNNING", "CANCELLING")) return@withContext
            val current = createJobs[taskId]
            if (current == null) {
                // A QUEUED task with no published worker can only be in the enqueue/register window.
                createTaskStore.update(taskId, "CANCELLED", "cancelled", "创建在启动前已取消，没有启动clone")
                logCreate(taskId, "cancelled before clone")
                return@withContext
            }
            if (current.isCompleted) return@withContext
            createTaskStore.update(taskId, "CANCELLING", row.stage, "正在取消并等待核心进程收尾")
            current.cancel(CancellationException("用户请求取消容器创建"))
            current
        }
        job.join()
        val row = createTaskStore.getOrNull(taskId) ?: return@withContext
        if (row.state in setOf("CANCELLING", "INTERRUPTED", "QUEUED", "RUNNING")) {
            val committed = runCatching { catalog.meta(row.containerId).getString("imageId") == row.imageId }.getOrDefault(false)
            val target = catalog.dir(row.containerId)
            val unresolved = Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                catalog.hasCreateStage(row.containerId) || !core.coreTargetIdle(catalog.createStage(row.containerId))
            synchronized(createRegistryLock) {
                val latest = createTaskStore.getOrNull(taskId)
                if (latest?.state in setOf("CANCELLING", "INTERRUPTED", "QUEUED", "RUNNING")) {
                    recordCancellation(taskId, committed, unresolved)
                }
            }
        }
    }

    suspend fun create(imageId: String, name: String, cmd: List<String>?,
        env: Map<String, String>, workdir: String?,
        ports: List<String>?, mounts: List<MountRequest>): String =
        createWithId(newObjectId(), imageId, name, cmd, env, workdir, ports, mounts) {}

    private suspend fun createWithId(operationId: String, imageId: String, name: String, cmd: List<String>?,
        env: Map<String, String>, workdir: String?, ports: List<String>?, mounts: List<MountRequest>, onStage: (String) -> Unit): String = withContext(Dispatchers.IO) {
        require(name.isNotBlank()); MountRules.validate(mounts)
        val normalizedPorts = ports?.let { ConfigEdits.ports(it.joinToString(" ")) }
        val operationStarted = System.nanoTime()
        var stage = "waiting-image-lock"
        var committed = false
        onStage(stage)
        logCreate(operationId, "stage=$stage")
        catalog.lock("image-$imageId").withLock {
            logCreate(operationId, "stage=image-lock-acquired elapsedMs=${(System.nanoTime() - operationStarted) / 1_000_000}")
            catalog.requireStageAvailable(operationId)
            try {
                val cfg = catalog.config(catalog.imageDir(imageId))
                RuntimeRules.environment(metadataStrings(cfg.optJSONArray("env")), env)
                RuntimeRules.workdir(cfg.optString("workingDir"), workdir ?: "")
                val cloneTarget = catalog.createStage(operationId)
                stage = "clone"
                onStage(stage)
                logCreate(operationId, "stage=$stage started")
                val cloneStarted = System.nanoTime()
                core.run(listOf("clone", catalog.imageDir(imageId).canonicalPath, cloneTarget.canonicalPath),
                    namespaceTargets = listOf(catalog.imageDir(imageId).canonicalPath))
                check(!core.pendingTarget(cloneTarget.canonicalPath)) { "clone核心进程/IO尚未settled；保留路径并等待收尾" }
                logCreate(operationId, "stage=clone completed elapsedMs=${(System.nanoTime() - cloneStarted) / 1_000_000}")
                catalog.volumeMutex.withLock {
                    stage = "mount-initialization"
                    onStage(stage)
                    logCreate(operationId, "stage=$stage started")
                    val prepared = catalog.volumeStore.prepare(mounts, catalog.imageDir(imageId), name)
                    try {
                        val m = JSONObject().put("schemaVersion", 3).put("name", name).put("imageId", imageId)
                            .put("env", JSONObject(env)).put("workdir", workdir ?: "").put("mounts", catalog.volumeStore.json(prepared.mounts))
                        if (cmd != null) m.put("cmd", JSONArray(cmd))
                        if (normalizedPorts != null) m.put("portsOverride", JSONArray(normalizedPorts))
                        currentCoroutineContext().ensureActive()
                        withContext(NonCancellable) {
                            catalog.inventoryMutex.withLock {
                                catalog.publishStage(operationId, m)
                                // A concurrent refresh may publish this metadata after this lock is released.
                                committed = true
                                catalog.refreshLocked()
                            }
                        }
                        stage = "committed"
                        onStage(stage)
                        logCreate(operationId, "stage=$stage elapsedMs=${(System.nanoTime() - operationStarted) / 1_000_000}")
                    } catch (e: Exception) {
                        if (!committed) withContext(NonCancellable) {
                            var cleanupFailure: Throwable? = null
                            runCatching { SafeFiles.deleteTree(cloneTarget) }.onFailure { cleanupFailure = it }
                            runCatching { catalog.volumeStore.rollback(prepared.created) }.onFailure {
                                if (cleanupFailure == null) cleanupFailure = it else cleanupFailure!!.addSuppressed(it)
                            }
                            cleanupFailure?.let(e::addSuppressed)
                        }
                        throw e
                    }
                }
                operationId
            } catch (e: Exception) {
                if (!committed) {
                    val cleanup = cleanupCancelledCreate(operationId)
                    if (cleanup != null) e.addSuppressed(cleanup)
                }
                val (outcome, level) = when {
                    committed && e is CancellationException -> "committed-result-preserved" to TaskLevel.INFO
                    committed -> "committed-result-preserved" to TaskLevel.WARN
                    e !is CancellationException -> "failed" to TaskLevel.ERROR
                    e.suppressed.isNotEmpty() -> "cancel requested; cleanup pending" to TaskLevel.WARN
                    else -> "cancelled" to TaskLevel.INFO
                }
                val elapsedMs = (System.nanoTime() - operationStarted) / 1_000_000
                logCreate(operationId, "stage=$stage $outcome elapsedMs=$elapsedMs: ${e.javaClass.simpleName}", level)
                throw e
            }
        }
    }

    val pendingCount get() = createJobs.size

    suspend fun shutdown() {
        val creating = synchronized(createRegistryLock) {
            createAccepting = false
            createJobs.values.toList()
        }
        creating.forEach { it.cancel() }
        check(withTimeoutOrNull(7000) { creating.joinAll(); true } == true) { "容器创建仍在收尾，不能宣称引擎已关闭" }
    }
}
