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

/** Coordinates upgrade tasks, data copies, candidate publication and explicit rollback. */
internal class UpgradeCoordinator(
    private val scope: CoroutineScope,
    private val catalog: EngineInventory,
    private val core: CoreRunner,
    private val activity: EngineActivity,
    private val registry: ContainerProcesses,
    private val lifecycle: ContainerRuntime,
    private val pulls: PullCoordinator,
) {
    private val upgradeRoot = File(catalog.home, "upgrade-tasks").apply { mkdirs() }
    private val upgradeRows = MutableStateFlow(loadUpgradeTasks())
    val upgradeTasks: StateFlow<List<UpgradeTask>> get() = upgradeRows
    private class UpgradeRun(val id: String, val containerId: String) { lateinit var job: Deferred<String> }
    private val upgradeRuns = ConcurrentHashMap<String, UpgradeRun>()
    private fun upgradeOverrides(old: JSONObject, oldId: String, imageId: String): JSONObject {
        // Copy overrides, NOT effective image defaults or rootfs modifications. Legacy
        // implicit /data must become an explicit reference to the OLD container's volume.
        return JSONObject(old.toString()).put("schemaVersion", 3).put("name", old.getString("name"))
            .put("imageId", imageId).put("workdir", old.optString("workdir"))
            .put("mounts", JSONArray()).put("upgradeOriginalName", old.getString("name"))
            .put("upgradeFromId", oldId).put("upgradeStatus", "prepared").put("upgradeDataReady", false).apply {
                remove("supersededById"); remove("exitCode"); remove("upgradeError"); remove("upgradeRestoreRequired")
                if (old.isNull("cmd")) remove("cmd")
                if (old.isNull("portsOverride")) remove("portsOverride")
            }
    }

    // Both container locks must be held. Publish relationships only after both saves.
    // If a save fails, try restoring the first file; never return success on partial IO.
    private suspend fun commitUpgradeMetadata(oldId: String, old: JSONObject, candidateId: String, candidate: JSONObject) {
        catalog.volumeMutex.withLock {
            catalog.inventoryMutex.withLock {
                val previousCandidate = catalog.meta(candidateId)
                var candidateSaved = false
                try {
                    catalog.save(File(catalog.dir(candidateId), "meta.json"), candidate); candidateSaved = true
                    catalog.save(File(catalog.dir(oldId), "meta.json"), old)
                } catch (e: Exception) {
                    if (candidateSaved) runCatching { catalog.save(File(catalog.dir(candidateId), "meta.json"), previousCandidate) }
                        .onFailure { e.addSuppressed(it); activity.task("[upgrade metadata restore] ${it.message}", scopeId = candidateId, level = TaskLevel.WARN) }
                    throw e
                } finally { catalog.refreshLocked() }
            }
        }
    }

    private suspend fun markUpgradeFailure(candidateId: String, failure: String) {
        catalog.volumeMutex.withLock {
            runCatching {
                catalog.save(File(catalog.dir(candidateId), "meta.json"), catalog.meta(candidateId).put("upgradeStatus", "failed").put("upgradeError", failure))
            }.onFailure { activity.task("[upgrade metadata] ${it.message}", scopeId = candidateId, level = TaskLevel.WARN) }
            catalog.refresh()
        }
        catalog.state(candidateId, Status.ERROR, catalog.containers.value.find { it.id == candidateId }?.exitCode, failure)
        lifecycle.warnLog(candidateId, "[upgrade failed] $failure")
    }

    private suspend fun checkUpgradeStartup(id: String) {
        // This bounded observation detects immediate exit, NOT application readiness.
        check(registry.main(id)?.isAlive == true) { "升级候选进程立即退出" }
        delay(250)
        check(registry.main(id)?.isAlive == true) { "升级候选进程立即退出" }
    }

    private fun loadUpgradeTasks(): List<UpgradeTask> = upgradeRoot.listFiles().orEmpty().filter { it.extension == "json" }.mapNotNull { file ->
        runCatching {
            val j = JSONObject(file.readText()); val id = j.getString("id"); requireObjectId(id)
            require(file.name == "$id.json")
            val oldState = j.getString("state"); val interrupted = oldState !in listOf("DONE", "FAILED")
            UpgradeTask(id, j.getString("containerId"), if (interrupted) "FAILED" else oldState,
                if (interrupted) "上次升级中断；请检查备份与候选，不自动续跑" else j.optString("message"),
                j.optString("reference").takeIf { it.isNotBlank() }, j.optString("imageId").takeIf { it.isNotBlank() },
                j.optString("candidateId").takeIf { it.isNotBlank() }, j.optLong("createdAt"), j.optLong("updatedAt"))
        }.getOrNull()
    }.sortedByDescending { it.createdAt }
    private fun putUpgrade(task: UpgradeTask) = synchronized(upgradeRows) {
        val j = JSONObject().put("id", task.id).put("containerId", task.containerId).put("state", task.state)
            .put("message", task.message).put("reference", task.reference ?: "").put("imageId", task.imageId ?: "")
            .put("candidateId", task.candidateId ?: "").put("createdAt", task.createdAt).put("updatedAt", task.updatedAt)
        runCatching { atomicJson(File(upgradeRoot, "${task.id}.json"), j) }.onFailure { activity.task("[upgrade task metadata] ${it.message}", level = TaskLevel.WARN) }
        upgradeRows.value = if (upgradeRows.value.any { it.id == task.id }) upgradeRows.value.map { if (it.id == task.id) task else it }
            else listOf(task) + upgradeRows.value
    }

    private fun upgradePhase(id: String, state: String, message: String, candidateId: String? = null, imageId: String? = null, reference: String? = null) {
        synchronized(upgradeRows) {
            val old = upgradeRows.value.first { it.id == id }
            putUpgrade(old.copy(state = state, message = JournalStore.sanitize(message), candidateId = candidateId ?: old.candidateId,
                imageId = imageId ?: old.imageId, reference = reference ?: old.reference, updatedAt = System.currentTimeMillis()))
        }
        activity.service()
    }

    /** Forget one terminal task record, without removing any upgrade resources. */
    suspend fun deleteUpgradeTask(id: String) = withContext(Dispatchers.IO) {
        requireObjectId(id)
        synchronized(upgradeRows) {
            val record = upgradeRows.value.firstOrNull { it.id == id } ?: error("升级任务不存在或已删除")
            UpgradeTaskStore(upgradeRoot).remove(record, active = upgradeRuns.values.any { it.id == id })
            upgradeRows.value = upgradeRows.value.filterNot { it.id == id }
        }
    }

    private var accepting = true

    @Synchronized
    private fun startUpgrade(id: String, ack: Boolean, reference: String?, imageId: String?): UpgradeRun {
        requireOperation(ack, OperationProblem.DATA_RISK) { "请先确认本地停止后复制的数据风险；外部服务与未挂载数据不保证" }; requireObjectId(id)
        require(reference == null || reference.isNotBlank()); require(reference == null || imageId == null) { "标签与本地镜像不能同时选择" }
        imageId?.let { requireObjectId(it) }
        check(accepting && scope.isActive) { "引擎已经关闭" }
        val run = UpgradeRun(newObjectId(), id)
        run.job = scope.async(start = CoroutineStart.LAZY) {
            activity.transferActivity {
                try {
                    val result = performUpgrade(run, reference?.trim(), imageId)
                    upgradePhase(run.id, "DONE", if (result == id) "摘要相同，保留旧容器" else "升级完成；本地旧数据副本保留", result)
                    result
                } catch (e: Exception) {
                    withContext(NonCancellable) { upgradePhase(run.id, "FAILED", e.message ?: "升级失败") }
                    throw e
                }
            }
        }
        if (upgradeRuns.putIfAbsent(id, run) != null) { run.job.cancel(); error("该容器已有排队或运行中的升级") }
        run.job.invokeOnCompletion { cause ->
            synchronized(upgradeRows) {
                if (cause != null && upgradeRows.value.any { it.id == run.id && it.state !in listOf("DONE", "FAILED") })
                    upgradePhase(run.id, "FAILED", cause.message ?: "升级任务已停止")
                upgradeRuns.remove(id, run)
            }
        }
        synchronized(upgradeRows) {
            val now = maxOf(System.currentTimeMillis(), (upgradeRows.value.maxOfOrNull { it.createdAt } ?: 0) + 1)
            putUpgrade(UpgradeTask(run.id, id, "QUEUE", "升级已排队", reference, imageId, createdAt = now))
        }
        activity.service()
        if (!run.job.start() && run.job.isCancelled) upgradePhase(run.id, "FAILED", "升级任务已取消")
        return run
    }

    fun enqueueUpgrade(id: String, acknowledgedDataRisk: Boolean, reference: String?, imageId: String?): String =
        startUpgrade(id, acknowledgedDataRisk, reference, imageId).id
    suspend fun upgradeContainer(id: String, acknowledgedDataRisk: Boolean, reference: String?, imageId: String?): String = withContext(Dispatchers.IO) {
        val run = startUpgrade(id, acknowledgedDataRisk, reference, imageId)
        try { run.job.await() }
        catch (e: CancellationException) { withContext(NonCancellable) { run.job.cancel(); check(withTimeoutOrNull(5000) { run.job.join(); true } == true) { "升级仍在收尾，请检查任务状态" } }; throw e }
    }

    private fun latestReference(source: String): String {
        val repo = source.substringBefore('@').let { if (it.lastIndexOf(':') > it.lastIndexOf('/')) it.substringBeforeLast(':') else it }
        return "$repo:latest"
    }

    private suspend fun performUpgrade(run: UpgradeRun, reference: String?, imageId: String?): String = withContext(Dispatchers.IO) {
        val id = run.containerId
        val sourceReference = catalog.lock(id).withLock {
            catalog.requireContainer(id)
            require(catalog.meta(id).optString("supersededById").isBlank()) { "旧容器已经被替代，请升级当前候选或先回滚" }
            require(!catalog.meta(id).optBoolean("upgradeRestoreRequired") && (!catalog.meta(id).has("upgradeDataReady") || catalog.meta(id).optBoolean("upgradeDataReady"))) { "该对象的数据备份未确认，不能再次升级" }
            catalog.config(catalog.dir(id)).getString("image")
        }
        val selectedRef = reference ?: latestReference(sourceReference)
        if (imageId == null) upgradePhase(run.id, "DOWNLOADING", "正在获取新镜像；旧容器仍可操作", reference = selectedRef)
        val newImageId = imageId ?: pulls.pull(selectedRef)
        val candidateId = newObjectId()
        upgradePhase(run.id, "PREPARING", "准备独立新 rootfs", candidateId, newImageId)
        catalog.withContainerLocks(id, candidateId) {
            catalog.requireContainer(id)
            val old = catalog.meta(id); val oldConfig = catalog.config(catalog.dir(id))
            require(old.optString("supersededById").isBlank()) { "下载期间旧容器已经被另一次升级替代" }
            require(oldConfig.getString("image") == sourceReference) { "下载期间来源镜像配置改变，请重新升级" }
            catalog.lock("image-$newImageId").withLock {
                val newConfig = catalog.config(catalog.imageDir(newImageId))
                require(newConfig.getString("platform") == "linux/arm64" && newConfig.optString("digest").isNotBlank() && Files.isDirectory(File(catalog.imageDir(newImageId), "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS)) { "目标不是已提交的 ARM64 镜像" }
                val digest = oldConfig.optString("digest")
                if (digest.isNotBlank() && digest == newConfig.optString("digest")) {
                    activity.task("升级镜像摘要相同，保留旧容器；重复镜像可手动清理", scopeId = id)
                    return@withLock id
                }
                val next = upgradeOverrides(old, id, newImageId)
                val overrides = linkedMapOf<String, String>()
                val environment = next.optJSONObject("env") ?: JSONObject(); next.put("env", environment)
                environment.keys().forEach { key -> overrides[key] = environment.getString(key) }
                RuntimeRules.environment(metadataStrings(newConfig.optJSONArray("env")), overrides)
                RuntimeRules.workdir(newConfig.optString("workingDir"), next.optString("workdir"))
                RuntimeRules.command(metadataStrings(newConfig.optJSONArray("entrypoint")), metadataStrings(newConfig.optJSONArray("cmd")),
                    if (next.has("cmd")) metadataStrings(next.getJSONArray("cmd")) else null).let { command ->
                    require(command.isNotEmpty() && command.none { it.contains('\u0000') }) { "新镜像没有有效启动命令" }
                }
                val stage = catalog.createStage(candidateId)
                var cloneAttempted = false
                var published = false
                var registered = false
                // Only the successful atomic move establishes ownership of the public path.
                suspend fun publishCandidate() {
                    check(core.coreTargetIdle(stage)) { "升级克隆仍在收尾，保留暂存目录" }
                    check(Files.isDirectory(File(stage, "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS) &&
                        catalog.config(stage).getString("digest") == newConfig.getString("digest")) { "升级克隆不完整" }
                    catalog.inventoryMutex.withLock {
                        catalog.publishStage(candidateId, next)
                        published = true
                        catalog.refreshLocked()
                        catalog.requireContainer(candidateId)
                        registered = true
                    }
                }
                var stoppedOld = false
                var wasRunning = false
                var dataTouched = false
                var dataPrepared = false
                var copies: VolumeStore.UpgradeCopies? = null
                val suffix = ".backup-${System.currentTimeMillis()}-${candidateId.take(8)}"
                try {
                    catalog.requireStageAvailable(candidateId)
                    cloneAttempted = true
                    core.run(listOf("clone", catalog.imageDir(newImageId).canonicalPath, stage.absolutePath),
                        namespaceTargets = listOf(catalog.imageDir(newImageId).canonicalPath))
                    catalog.volumeMutex.withLock {
                        publishCandidate()
                        val plan = catalog.volumeStore.UpgradeCopies(id, catalog.containerRoot, suffix)
                        catalog.runtimeMountMutex.withLock {
                            plan.preflight(registry::isContainerActive)
                            catalog.reserveSources(id, plan.mounts, suffix)
                        }
                        copies = plan
                    }
                    wasRunning = registry.main(id)?.isAlive == true
                    if (registry.hasProcesses(id)) { stoppedOld = true; lifecycle.stopLocked(id) }
                    upgradePhase(run.id, "COPYING", "旧来源已停止，创建本地独立数据副本")
                    catalog.volumeMutex.withLock {
                        val plan = catalog.volumeStore.UpgradeCopies(id, catalog.containerRoot, suffix); copies = plan
                        catalog.runtimeMountMutex.withLock { plan.preflight(registry::isContainerActive) }
                        dataTouched = true
                        plan.copy { catalog.refresh() }
                        check(plan.complete) { "数据副本未完成" }; dataPrepared = true
                        next.put("mounts", catalog.volumeStore.json(plan.candidateMounts())).put("upgradeDataReady", true).put("upgradeBackupSuffix", suffix)
                        catalog.save(File(catalog.dir(candidateId), "meta.json"), next)
                        catalog.refresh(); catalog.requireContainer(candidateId); registered = true
                    }
                    upgradePhase(run.id, "SWITCHING", "切换到新候选，旧数据备份保留")
                    if (wasRunning) { lifecycle.startLocked(candidateId, allowDataReservation = true); checkUpgradeStartup(candidateId) }
                    val candidate = catalog.meta(candidateId).put("upgradeStatus", if (wasRunning) "active" else "ready")
                    commitUpgradeMetadata(id, catalog.meta(id).put("supersededById", candidateId), candidateId, candidate)
                    activity.task("升级候选已就绪；本地旧数据副本与旧镜像保留", scopeId = candidateId)
                    candidateId
                } catch (e: Exception) {
                    withContext(NonCancellable) {
                        var candidateStopped = true
                        if (registered) runCatching { lifecycle.stopLocked(candidateId) }.onFailure { e.addSuppressed(it); candidateStopped = false }
                        if (dataTouched && candidateStopped) {
                            runCatching { catalog.volumeMutex.withLock { copies?.restore(); catalog.refresh() } }
                                .onFailure { e.addSuppressed(it); activity.task("[upgrade backup restore] ${it.message}", scopeId = id, level = TaskLevel.WARN) }
                        }
                        val safeOld = copies?.safeToRestart != false && candidateStopped
                        if (!safeOld) {
                            if (copies?.safeToRestart == false) runCatching { catalog.save(File(catalog.dir(id), "meta.json"), catalog.meta(id).put("upgradeRestoreRequired", true)) }.onFailure { e.addSuppressed(it) }
                            catalog.state(id, Status.ERROR, error = "备份或候选停止尚未恢复，旧容器没有自动启动")
                        }
                        next.put("mounts", catalog.volumeStore.json(copies?.candidateMounts().orEmpty()))
                            .put("upgradeDataReady", dataPrepared).put("name", old.getString("name") + ".failed-" + candidateId.take(8))
                            .put("upgradeStatus", "failed").put("upgradeError", e.message ?: "升级失败")
                        if (published || (cloneAttempted && Files.isDirectory(stage.toPath(), LinkOption.NOFOLLOW_LINKS))) {
                            runCatching {
                                catalog.volumeMutex.withLock {
                                    if (!published) {
                                        // A complete clone may survive a core error. Publish it only as failed.
                                        publishCandidate()
                                    } else {
                                        val file = File(catalog.dir(candidateId), "meta.json")
                                        runCatching { catalog.save(file, next) }.getOrElse { catalog.recoverySave(file, next) }
                                        catalog.refresh()
                                        registered = catalog.containers.value.any { it.id == candidateId }
                                    }
                                }
                            }.onFailure { e.addSuppressed(it); activity.task("[upgrade candidate registration] ${it.message}", scopeId = candidateId, level = TaskLevel.WARN) }
                        }
                        if (registered) markUpgradeFailure(candidateId, e.message ?: "升级失败")
                        if (stoppedOld && wasRunning && safeOld) runCatching { lifecycle.startLocked(id, allowDataReservation = true) }
                            .onFailure { e.addSuppressed(it); activity.task("[upgrade old restore failed] ${it.message}", scopeId = id, level = TaskLevel.ERROR) }
                        activity.task("[upgrade failed] 候选 $candidateId；旧数据未删除；${e.message}", scopeId = id, level = TaskLevel.ERROR)
                    }
                    if (e is CancellationException) throw e
                    throw IllegalStateException("升级失败，候选 $candidateId 保留（若已创建）；旧数据未删除，请检查备份/进程状态", e)
                } finally {
                    withContext(NonCancellable) { catalog.releaseSources(id) }
                }
            }
        }
    }

    /** Explicit process switch only; this never restores shared volume/database contents. */
    suspend fun rollbackUpgrade(candidateId: String): String = withContext(Dispatchers.IO) {
        requireObjectId(candidateId)
        val oldId = catalog.lock(candidateId).withLock {
            catalog.requireContainer(candidateId)
            catalog.meta(candidateId).optString("upgradeFromId").also { require(it.isNotBlank()) { "容器不是升级候选" }; requireObjectId(it) }
        }
        catalog.withContainerLocks(oldId, candidateId) {
            catalog.requireContainer(candidateId); catalog.requireContainer(oldId)
            val candidate = catalog.meta(candidateId); val old = catalog.meta(oldId)
            require(candidate.optString("upgradeFromId") == oldId) { "升级来源关系已改变" }
            require(candidate.optString("supersededById").isBlank()) { "候选已经被后续升级替代，请先回滚后续升级" }
            require(old.optString("supersededById").let { it.isBlank() || it == candidateId }) { "旧容器已被其他候选替代" }
            // Validate all old bindings AND runtime command before interrupting a
            // healthy candidate. Existing metadata alone is not proof of a backup.
            catalog.volumeMutex.withLock {
                require(!old.optBoolean("upgradeRestoreRequired") && (!old.has("upgradeDataReady") || old.optBoolean("upgradeDataReady"))) { "旧数据恢复尚未确认，保持候选运行" }
                catalog.volumeStore.readMounts(old, oldId).forEach { catalog.volumeStore.source(it) }; registry.argv(oldId)
            }
            try {
                // Validate source exists BEFORE stopping the candidate. Source removal
                // cannot race now. Never use public stop/start while holding these locks.
                lifecycle.stopLocked(candidateId)
                if (registry.main(oldId)?.isAlive != true) {
                    if (registry.hasProcesses(oldId)) lifecycle.stopLocked(oldId)
                    lifecycle.startLocked(oldId, allowSuperseded = true)
                    checkUpgradeStartup(oldId)
                }
                val restored = catalog.meta(oldId).apply {
                    if (optString("supersededById") == candidateId) remove("supersededById")
                    optString("upgradeOriginalName").takeIf { it.isNotBlank() }?.let { put("name", it) }
                }
                val retired = catalog.meta(candidateId).put("upgradeStatus", "rolled_back").apply {
                    remove("upgradeError"); put("name", optString("upgradeOriginalName", getString("name")) + ".retired-" + candidateId.take(8))
                }
                commitUpgradeMetadata(oldId, restored, candidateId, retired)
                catalog.state(candidateId, Status.STOPPED, catalog.containers.value.find { it.id == candidateId }?.exitCode)
                activity.task("已显式切回旧容器；共享数据卷/数据库内容没有回退", scopeId = oldId)
                oldId
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    markUpgradeFailure(candidateId, "回滚未完成：${e.message}")
                    activity.task("[rollback failed] ${e.message}", scopeId = oldId, level = TaskLevel.ERROR)
                }
                throw e
            }
        }
    }

    fun active(containerId: String) = upgradeRuns.containsKey(containerId)

    suspend fun shutdown() {
        val upgrading = synchronized(this) {
            accepting = false
            upgradeRuns.values.map { it.job }
        }
        upgrading.forEach { it.cancel() }
        check(withTimeoutOrNull(7000) { upgrading.joinAll(); true } == true) { "升级备份仍在收尾，不能宣称引擎已关闭" }
    }
}
