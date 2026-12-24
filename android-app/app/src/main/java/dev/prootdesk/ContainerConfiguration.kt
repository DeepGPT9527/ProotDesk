package dev.prootdesk

import android.net.Uri
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Coordinates saved settings, mapping repairs, restart on edit and deletion with optional mount cleanup. */
internal class ContainerConfiguration(
    private val scope: CoroutineScope,
    private val catalog: EngineInventory,
    private val registry: ContainerProcesses,
    private val lifecycle: ContainerRuntime,
    private val core: CoreRunner,
    private val activity: EngineActivity,
    private val transfers: EngineTransfers,
    private val lifecycleSettings: ContainerLifecycleSettings,
) {
    // Persist the intent on the retained source before retiring its candidate. A
    // same-parent rename is the commit point. Recovery never starts a process or
    // deletes a live container by inferring intent from a missing directory.
    private fun retiredCandidate(id: String) = File(catalog.containerRoot, ".retired-$id")
    private fun finishCandidateDelete(oldId: String, old: JSONObject, id: String) {
        requireObjectId(id)
        require(oldId != id && old.optString("supersededById") == id)
        val retired = retiredCandidate(id)
        if (Files.notExists(catalog.dir(id).toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (Files.exists(retired.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                check(Files.isDirectory(retired.toPath(), LinkOption.NOFOLLOW_LINKS))
                SafeFiles.deleteTree(retired)
            }
            check(Files.notExists(retired.toPath(), LinkOption.NOFOLLOW_LINKS))
            SafeFiles.deleteTree(File(catalog.home, "runtime/$id"))
            old.remove("supersededById")
        } else {
            // Interrupted before the rename. Keep both relationships intact.
            check(Files.notExists(retired.toPath(), LinkOption.NOFOLLOW_LINKS))
            check(catalog.meta(id).optString("upgradeFromId") == oldId)
        }
        old.remove("pendingCandidateDelete")
        catalog.recoverySave(File(catalog.dir(oldId), "meta.json"), old)
    }

    fun recoverCandidateDeletes() {
        catalog.containerRoot.listFiles().orEmpty().filterNot { it.name.startsWith(".") }.forEach { source ->
            val old = runCatching { catalog.meta(source.name) }.getOrNull() ?: return@forEach
            val id = old.optString("pendingCandidateDelete").takeIf { it.isNotBlank() } ?: return@forEach
            runCatching { finishCandidateDelete(source.name, old, id) }
                .onFailure { activity.task("升级容器删除尚未完成，请检查存储后重新打开应用", scopeId = source.name, level = TaskLevel.WARN) }
        }
    }

    internal suspend fun previewDeletion(id: String) = withContext(Dispatchers.IO) {
        catalog.lock(id).withLock { catalog.volumeMutex.withLock {
            catalog.volumeStore.deletionPlan(catalog.containerRoot, id, catalog.configuredMounts(id))
        } }
    }

    private suspend fun removeContainerLocked(id: String, oldId: String? = null, cleanup: ContainerDeletion? = null) {
        catalog.requireContainer(id); core.requireCoreTargetIdle(catalog.dir(id))
        if (cleanup != null) {
            check(cleanup.owner == id && catalog.configuredMounts(id) == cleanup.mounts) { "挂载配置已变更，请重新确认删除" }
        }
        lifecycle.stopLocked(id)
        check(!registry.hasProcesses(id)) { "Container cleanup pending" }
        catalog.volumeMutex.withLock {
            try {
                if (cleanup != null) {
                    check(catalog.volumeStore.deletionPlan(catalog.containerRoot, id, catalog.configuredMounts(id)) == cleanup) {
                        "挂载或引用已变更，请重新确认删除"
                    }
                    catalog.requireSourcesUnreserved(cleanup.removable.keys.toList())
                    cleanup.removable.keys.forEach { core.requireCoreTargetIdle(catalog.volumeStore.source(it)) }
                }
                val old = oldId?.takeUnless { Files.notExists(catalog.dir(it).toPath(), LinkOption.NOFOLLOW_LINKS) }?.let { catalog.meta(it) }
                if (oldId != null && old != null && old.optString("supersededById") == id) {
                    check(oldId != id && catalog.meta(id).optString("upgradeFromId") == oldId)
                    val retired = retiredCandidate(id)
                    check(Files.notExists(retired.toPath(), LinkOption.NOFOLLOW_LINKS)) { "上一次升级删除尚未完成" }
                    catalog.save(File(catalog.dir(oldId), "meta.json"), old.put("pendingCandidateDelete", id))
                    check(catalog.dir(id).renameTo(retired)) { "无法移出升级候选，原容器已保留" }
                    finishCandidateDelete(oldId, old, id)
                } else {
                    SafeFiles.deleteTree(catalog.dir(id)); SafeFiles.deleteTree(File(catalog.home, "runtime/$id"))
                }
                if (cleanup != null) {
                    try { catalog.volumeStore.deleteExclusiveSources(catalog.containerRoot, cleanup) }
                    catch (e: Exception) { throw IllegalStateException("容器已删除，但挂载数据未全部清理，请检查卷和映射来源", e) }
                }
            } finally {
                if (Files.notExists(catalog.dir(id).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    runCatching { lifecycleSettings.remove(id) }.onFailure { activity.clientEvent("容器已删除，自动化设置清理失败", true) }
                }
                catalog.refresh()
            }
        }
    }

    internal suspend fun removeContainer(id: String, cleanup: ContainerDeletion?) = withContext(Dispatchers.IO) {
        val oldId = catalog.lock(id).withLock {
            catalog.requireContainer(id)
            catalog.meta(id).optString("upgradeFromId").takeIf { it.isNotBlank() }?.also { requireObjectId(it) }
        }
        if (oldId == null) catalog.lock(id).withLock { removeContainerLocked(id, cleanup = cleanup) }
        else catalog.withContainerLocks(id, oldId) { removeContainerLocked(id, oldId, cleanup) }
    }

    suspend fun update(id: String, cmd: List<String>?, env: Map<String, String>, workdir: String) = withContext(Dispatchers.IO) {
        catalog.lock(id).withLock {
            require(registry.main(id) == null) { "Stop container before editing" }
            val cfg = catalog.config(catalog.dir(id))
            RuntimeRules.environment(metadataStrings(cfg.optJSONArray("env")), env); RuntimeRules.workdir(cfg.optString("workingDir"), workdir)
            val m = catalog.meta(id).put("env", JSONObject(env)).put("workdir", workdir)
            if (cmd == null) m.remove("cmd") else m.put("cmd", JSONArray(cmd))
            catalog.save(File(catalog.dir(id), "meta.json"), m)
            catalog.refresh()
        }
    }

    val mappingRootPath: String get() = catalog.volumeStore.workspace.root.canonicalPath
    fun listMappingSources(dir: String): List<WorkspaceEntry> = catalog.volumeStore.workspace.entries(dir)
    suspend fun createMappingSource(path: String, kind: MountKind): String = withContext(Dispatchers.IO) {
        catalog.volumeMutex.withLock { catalog.volumeStore.workspace.createEmpty(path, kind); MountRules.workspacePath(path) }
    }

    private suspend fun importMappingFrom(path: String, receive: suspend (File) -> Unit): String = withContext(Dispatchers.IO) {
        check(scope.isActive) { "引擎已经关闭" }
        activity.transferActivity {
            val relative = MountRules.workspacePath(path)
            requireOperation(!Files.exists(catalog.volumeStore.workspace.path(relative).toPath(), LinkOption.NOFOLLOW_LINKS), OperationProblem.MAPPING_EXISTS) { "映射来源已存在，不覆盖" }
            val temp = transfers.transferTemp()
            try {
                receive(temp)
                catalog.volumeMutex.withLock { catalog.volumeStore.workspace.copyFrom(temp, relative, MountKind.FILE) }
                relative
            } finally { temp.delete() }
        }
    }

    suspend fun importMappingFile(uri: Uri, path: String): String = importMappingFrom(path) { transfers.uriToTemp(uri, it, 8L shl 30) }
    suspend fun importMappingFileStream(input: InputStream, path: String): String = transfers.transferIo.ownedTransfer(input) { claim ->
        importMappingFrom(path) { claim(); transfers.transferIo.streamToTemp(input, it, 8L shl 30) }
    }

    suspend fun setDefaultOpenPort(id: String, port: String?) = withContext(Dispatchers.IO) {
        val normalized = port?.let { raw ->
            val match = Regex("^([0-9]{1,5})(?:/tcp)?$", RegexOption.IGNORE_CASE).matchEntire(raw.trim())
            require(match != null) { "默认打开端口必须是单个 TCP 端口" }
            val number = match.groupValues[1].toInt(); require(number in 1..65535) { "端口须在 1–65535 范围内" }
            "$number/tcp"
        }
        catalog.lock(id).withLock {
            catalog.requireContainer(id)
            val m = catalog.meta(id)
            if (normalized == null) m.remove("defaultOpenPort") else m.put("defaultOpenPort", normalized)
            catalog.save(File(catalog.dir(id), "meta.json"), m); catalog.refresh()
        }
    }

    internal suspend fun unavailableMappings(id: String): List<VolumeMount> = withContext(Dispatchers.IO) {
        catalog.volumeMutex.withLock { catalog.volumeStore.workspace.unavailableMappings(catalog.configuredMounts(id)) }
    }

    internal suspend fun repairMapping(id: String, old: VolumeMount, replacement: String?) = withContext(Dispatchers.IO) {
        catalog.lock(id).withLock { catalog.volumeMutex.withLock { catalog.runtimeMountMutex.withLock {
            catalog.requireContainer(id)
            check(scope.isActive && !registry.hasProcesses(id)) { "请先停止容器和终端会话" }
            core.requireCoreTargetIdle(catalog.dir(id))
            val current = catalog.meta(id)
            check(!current.optBoolean("upgradeRestoreRequired") && current.optBoolean("upgradeDataReady", true)) {
                "请先核对升级恢复状态"
            }
            val mounts = catalog.volumeStore.readMounts(current, id)
            val next = catalog.volumeStore.workspace.repairMapping(mounts, old, replacement)
            catalog.requireSourcesUnreserved(mounts + next)
            val updated = JSONObject(current.toString()).put("schemaVersion", 3).put("mounts", catalog.volumeStore.json(next))
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                catalog.save(File(catalog.dir(id), "meta.prev.json"), current)
                catalog.save(File(catalog.dir(id), "meta.json"), updated)
                catalog.refresh()
            }
        } } }
    }

    suspend fun removeVolume(id: String) = withContext(Dispatchers.IO) {
        catalog.volumeMutex.withLock { core.requireCoreTargetIdle(catalog.volumeStore.directory(id)); catalog.volumeStore.remove(id, catalog.containerRoot); catalog.refresh() }
    }

    suspend fun editAndRestart(id: String, cmd: List<String>?, env: Map<String, String>, workdir: String,
        ports: List<String>?, mounts: List<MountRequest>, restart: Boolean, name: String?,
        expectedMounts: List<VolumeMount>?) = withContext(Dispatchers.IO) {
        require(name == null || name.isNotBlank()) { "容器名称不能为空" }
        MountRules.validate(mounts)
        val normalizedPorts = ports?.let { ConfigEdits.ports(it.joinToString(" ")) }
        catalog.lock(id).withLock {
            val wasRunning = registry.main(id)?.isAlive == true
            requireOperation(!wasRunning || restart, OperationProblem.RESTART_REQUIRED) { "运行中保存需要确认停止并重启" }
            // UI confirmation may have been sampled before another stop/natural exit.
            // Saving an edit must never revive a generation that is already stopped.
            val effectiveRestart = restart && wasRunning
            val cfg = catalog.config(catalog.dir(id))
            RuntimeRules.environment(metadataStrings(cfg.optJSONArray("env")), env)
            RuntimeRules.workdir(cfg.optString("workingDir"), workdir)
            val old = catalog.meta(id); val previousMounts = catalog.volumeStore.readMounts(old, id)
            check(expectedMounts == null || expectedMounts == previousMounts) { "保存的挂载已变化，请重新载入配置后再试" }
            // Reject a known broken retained mapping before stopping a healthy generation.
            catalog.volumeMutex.withLock {
                val retained = mounts.filter { it.sourceKind == MountSource.WORKSPACE }
                    .associateBy { MountRules.workspacePath(it.sourcePath) }
                previousMounts.filter { it.sourceKind == MountSource.WORKSPACE && it.sourcePath in retained }
                    .forEach { catalog.volumeStore.source(it) }
            }
            catalog.save(File(catalog.dir(id), "meta.prev.json"), old)
            if (registry.main(id) != null) lifecycle.stopLocked(id)
            var committed = false
            try {
                catalog.volumeMutex.withLock {
                    val nextMounts = catalog.volumeStore.prepare(mounts, catalog.dir(id), old.getString("name"), previousMounts)
                    try {
                        val next = JSONObject(old.toString()).put("schemaVersion", 3).put("name", name ?: old.getString("name")).put("env", JSONObject(env)).put("workdir", workdir)
                            .put("mounts", catalog.volumeStore.json(nextMounts.mounts))
                        if (cmd == null) next.remove("cmd") else next.put("cmd", JSONArray(cmd))
                        if (normalizedPorts == null) next.remove("portsOverride") else next.put("portsOverride", JSONArray(normalizedPorts))
                        catalog.save(File(catalog.dir(id), "meta.json"), next)
                        committed = true
                    } catch (failure: Exception) {
                        // Only undisclosed sources can be removed, while still holding the original lock.
                        runCatching { catalog.volumeStore.rollback(nextMounts.created) }.onFailure(failure::addSuppressed)
                        throw failure
                    }
                    catalog.refresh()
                }
                // Launch/cleanup must never retain the global volume lock. The
                // container lock keeps this generation/configuration serialized.
                if (effectiveRestart) {
                    lifecycle.startLocked(id)
                    check(registry.main(id)?.isAlive == true) { "新配置进程已退出" }
                }
                activity.journal.append(LogSource.CLIENT, "已保存容器配置" + if (effectiveRestart) "并重启" else "", scope = id)
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    // A timeout is not permission to overwrite mounts or restart.
                    // Keep the current config and generation if it cannot stop.
                    try { if (registry.hasProcesses(id)) lifecycle.stopLocked(id) }
                    catch (cleanup: Exception) {
                        e.addSuppressed(cleanup)
                        throw IllegalStateException("保存或启动失败，进程仍在清理；保留当前配置，未启动另一代", e)
                    }
                    catalog.volumeMutex.withLock {
                        // Published sources may already be shared or have received writes.
                        if (committed) catalog.recoverySave(File(catalog.dir(id), "meta.json"), old)
                        catalog.refresh()
                    }
                    if (wasRunning) runCatching { lifecycle.startLocked(id) }.onFailure { activity.task("[config restore] ${it.javaClass.simpleName}", level = TaskLevel.WARN) }
                }
                throw IllegalStateException("保存或启动失败，已恢复旧配置（数据内容不自动回退）", e)
            }
        }
    }

    internal fun previousLaunchSettings(id: String): JSONObject {
        val current = catalog.meta(id)
        val file = File(catalog.dir(id), "meta.prev.json")
        check(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        val previous = JSONObject(file.readText())
        check(previous.getString("imageId") == current.getString("imageId"))
        previous.getJSONObject("env")
        previous.getString("name")
        return previous
    }

    fun editable(id: String): JSONObject = catalog.meta(id)
}
