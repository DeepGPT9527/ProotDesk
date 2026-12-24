package dev.prootdesk

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

enum class Status { STOPPED, STARTING, RUNNING, STOPPING, ERROR }
data class ImageRecord(val id: String, val reference: String, val digest: String, val defaults: ImageDefaults = ImageDefaults(), val addedAt: Long? = null,
    val downloadBytes: Long? = null, val canConfirmArchive: Boolean = false)
data class ContainerRecord(
    val id: String, val name: String, val imageId: String, val image: String,
    val state: Status = Status.STOPPED, val exitCode: Int? = null, val error: String? = null,
    val workdir: String = "/", val ports: List<String> = emptyList(), val imageBytes: Long? = null,
    val mounts: List<VolumeMount> = emptyList(),
    val upgradeFromId: String? = null, val supersededById: String? = null,
    val defaultOpenPort: String? = null,
)

data class UpgradeTask(val id: String, val containerId: String, val state: String, val message: String,
    val reference: String? = null, val imageId: String? = null, val candidateId: String? = null,
    val createdAt: Long = System.currentTimeMillis(), val updatedAt: Long = createdAt)

internal fun newObjectId() = UUID.randomUUID().toString()
internal fun requireObjectId(id: String) { require(id.matches(Regex("[a-zA-Z0-9-]{1,64}"))) { "Invalid object ID" } }
internal fun metadataStrings(j: JSONArray?): List<String> = if (j == null) emptyList() else (0 until j.length()).map { j.getString(it) }

/** Owns on-disk metadata, publication, shared mount reservations and per-object locks. */
internal class EngineInventory(
    val home: File,
    private val core: CoreRunner,
    private val activity: EngineActivity,
    private val pullTaskStore: PullTaskStore,
) {
    private val imageRoot = File(home, "images").apply { mkdirs() }
    val containerRoot = File(home, "containers").apply { mkdirs() }
    val volumeMutex = Mutex()
    val volumeStore = VolumeStore(home, { target -> core.coreTargetIdle(target) }) { core.run(it) }
    val runtimeMountMutex = Mutex()
    private val reservedSources = ConcurrentHashMap<String, String>()
    val pendingImportRoot = File(home, "image-import-pending").apply { mkdirs() }
    val pendingImages = ConcurrentHashMap.newKeySet<String>().apply {
        pendingImportRoot.listFiles().orEmpty().filter { it.extension == "json" && it.nameWithoutExtension.matches(Regex("[A-Za-z0-9-]{1,64}")) }.forEach { add(it.nameWithoutExtension) }
    }

    private val locks = ConcurrentHashMap<String, Mutex>()
    // Acquire container IDs in sorted order, then image, volume, runtime mounts
    // and inventory as needed. Never wait for process exit while holding inventory.
    val inventoryMutex = Mutex()
    val images = MutableStateFlow<List<ImageRecord>>(emptyList())
    val containers = MutableStateFlow<List<ContainerRecord>>(emptyList())
    val volumes = MutableStateFlow<List<VolumeRecord>>(emptyList())
    val volumeAuditFailed = MutableStateFlow(false)
    internal fun auditedVolumes(): List<VolumeRecord> {
        val result = volumes.value
        check(!volumeAuditFailed.value && result.none { it.references < 0 }) { "卷引用信息不完整，请检查容器元数据" }
        return result
    }

    fun imageDir(id: String): File { requireObjectId(id); return File(imageRoot, id) }
    fun dir(id: String): File { requireObjectId(id); return File(containerRoot, id) }
    fun lock(id: String) = locks.computeIfAbsent(id) { Mutex() }
    fun meta(id: String): JSONObject {
        val d = dir(id); val file = File(d, "meta.json")
        require(Files.isDirectory(d.toPath(), LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) { "容器元数据不是安全普通文件" }
        return JSONObject(file.readText())
    }

    fun config(d: File): JSONObject {
        val file = File(d, "config.json")
        require(Files.isDirectory(d.toPath(), LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) { "对象配置不是安全普通文件" }
        return JSONObject(file.readText())
    }

    fun save(file: File, j: JSONObject) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        writeSyncedJson(tmp, j)
        check(tmp.renameTo(file)) { "Metadata commit failed" }
    }

    fun recoverySave(file: File, j: JSONObject) {
        val temp = File.createTempFile(".metadata-recovery-", ".json", file.parentFile)
        try { writeSyncedJson(temp, j); check(temp.renameTo(file)) { "恢复元数据写入失败" } }
        finally { temp.delete() }
    }

    private fun defaultsFor(c: JSONObject, imageId: String): ImageDefaults {
        val base = ImageDefaults.from(c)
        val digest = c.optString("digest")
        if (digest.isBlank()) return base // Missing identity is not proof of a matching image.
        val stored = images.value.firstOrNull { it.id == imageId && it.digest == digest }?.defaults ?: return base
        // JSONObject.has is true for JSON null. Only explicit non-null fields,
        // including empty arrays, override newly completed image metadata.
        return base.copy(ports = if (!c.isNull("exposedPorts")) base.ports else stored.ports,
            volumeTargets = if (!c.isNull("volumes")) base.volumeTargets else stored.volumeTargets,
            rootfsBytes = base.rootfsBytes ?: stored.rootfsBytes)
    }

    suspend fun refresh() = inventoryMutex.withLock { refreshLocked() }

    // Caller holds inventory, or the engine has not yet been published.
    fun refreshLocked() {
        val pulled = pullTaskStore.tasks.value.mapTo(hashSetOf()) { it.id }
        images.value = imageRoot.listFiles().orEmpty().filter { !it.name.startsWith(".") && it.name !in pendingImages && it.isDirectory }.mapNotNull { d ->
            runCatching {
                val c = config(d); val local = ImageLocalMetadata.read(d)
                ImageRecord(d.name, c.getString("image"), c.optString("digest"), ImageDefaults.from(c), local.addedAt,
                    local.downloadBytes, local.canConfirmArchive(c, d.name in pulled))
            }.getOrNull()
        }
        val old = containers.value.associateBy { it.id }
        containers.value = containerRoot.listFiles().orEmpty().filter { !it.name.startsWith(".") && it.isDirectory }.mapNotNull { d ->
            runCatching {
                val m = meta(d.name); val c = config(d); val prior = old[d.name]
                ContainerRecord(d.name, m.getString("name"), m.getString("imageId"), c.getString("image"),
                    when {
                        prior?.state in listOf(Status.STARTING, Status.RUNNING, Status.STOPPING) -> prior!!.state
                        m.optString("upgradeStatus") == "failed" -> Status.ERROR
                        else -> prior?.state ?: Status.STOPPED
                    },
                    prior?.exitCode ?: if (m.has("exitCode")) m.getInt("exitCode") else null,
                    prior?.error ?: m.optString("upgradeError").takeIf { it.isNotBlank() },
                    workdir = m.optString("workdir").ifBlank { ImageDefaults.from(c).workdir },
                    ports = if (!m.isNull("portsOverride")) metadataStrings(m.getJSONArray("portsOverride")) else defaultsFor(c, m.getString("imageId")).ports,
                    imageBytes = defaultsFor(c, m.getString("imageId")).rootfsBytes, mounts = volumeStore.readMounts(m, d.name),
                    upgradeFromId = m.optString("upgradeFromId").takeIf { it.isNotBlank() },
                    supersededById = m.optString("supersededById").takeIf { it.isNotBlank() },
                    defaultOpenPort = m.optString("defaultOpenPort").takeIf { it.isNotBlank() })
            }.getOrNull()
        }
        try {
            volumes.value = volumeStore.records(containerRoot)
            volumeAuditFailed.value = false
        } catch (_: Exception) {
            volumeAuditFailed.value = true
            // A broken container must not make healthy volumes disappear or look unused.
            volumes.value = runCatching { volumeStore.unverifiedRecords() }
                .getOrElse { volumes.value.map { row -> row.copy(references = -1) } }
        }
    }

    suspend fun state(id: String, status: Status, exit: Int? = null, error: String? = null) {
        inventoryMutex.withLock { containers.value = containers.value.map { if (it.id == id) it.copy(state = status, exitCode = exit, error = error) else it } }
        activity.journal.append(LogSource.ENGINE, "容器 ${id.take(8)} 状态 ${status.name}", if (status == Status.ERROR) "ERROR" else "INFO", id)
    }

    fun recordImageFacts(id: String, downloadBytes: Long? = null, recordAddition: Boolean = true) {
        runCatching { ImageLocalMetadata.record(imageDir(id), downloadBytes, if (recordAddition) System.currentTimeMillis() else null) }
            .onFailure { activity.task("[image metadata $id] ${it.javaClass.simpleName}", level = TaskLevel.WARN) }
    }

    fun createStage(id: String): File {
        requireObjectId(id)
        return File(containerRoot, ".creating-$id").absoluteFile
    }

    fun requireStageAvailable(id: String) {
        require(Files.isDirectory(containerRoot.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.notExists(dir(id).toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.notExists(createStage(id).toPath(), LinkOption.NOFOLLOW_LINKS)) { "创建目标已存在或不可安全访问" }
    }

    fun hasCreateStage(id: String): Boolean = containerRoot.listFiles()?.any {
        it.name == ".creating-$id" || it.name.startsWith(".staging-clone-.creating-$id-") ||
            it.name.startsWith(".staging-clone-$id-")
    } ?: true

    // Called under inventory. A same-filesystem rename is the sole publication point.
    fun publishStage(id: String, metadata: JSONObject, stage: File = createStage(id)) {
        core.requireCoreTargetIdle(stage)
        config(stage).getString("image")
        require(Files.isDirectory(File(stage, "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS))
        require(Files.notExists(File(stage, "meta.json.tmp").toPath(), LinkOption.NOFOLLOW_LINKS))
        save(File(stage, "meta.json"), metadata)
        val target = dir(id).toPath()
        check(Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) { "容器目标目录已存在" }
        Files.move(stage.toPath(), target, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    // Two-container operations always acquire IDs in lexical order. Neither an image
    // operation nor a volume operation acquires container locks in the other direction.
    suspend fun <T> withContainerLocks(a: String, b: String, action: suspend () -> T): T {
        requireObjectId(a); requireObjectId(b); require(a != b) { "升级来源不能是候选自身" }
        val ordered = listOf(a, b).sorted()
        return lock(ordered[0]).withLock { lock(ordered[1]).withLock { action() } }
    }

    fun requireContainer(id: String) {
        requireOperation(containers.value.any { it.id == id } && File(dir(id), "meta.json").isFile, OperationProblem.CONTAINER_MISSING) { "容器 $id 不存在，可能已被手动删除" }
    }

    fun hasPullRecord(id: String) = pullTaskStore.getOrNull(id) != null
    fun imageDefaults(id: String): ImageDefaults = ImageDefaults.from(config(imageDir(id)))
    fun containerDefaults(id: String): ImageDefaults = defaultsFor(config(dir(id)), meta(id).getString("imageId"))
    fun configuredMounts(id: String): List<VolumeMount> = volumeStore.readMounts(meta(id), id)
    fun fileNamespace(id: String): ContainerNamespace {
        requireContainer(id)
        val root = File(dir(id), "rootfs")
        require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) { "rootfs不是非链接目录" }
        return ContainerNamespace(root.canonicalFile, volumeStore.readMounts(meta(id), id).map {
            FileMount(volumeStore.source(it).canonicalFile, it.target, it.kind)
        })
    }

    private fun sourceKey(mount: VolumeMount) = if (mount.sourceKind == MountSource.VOLUME)
        "volume:${mount.sourceId}" else "workspace:${mount.sourcePath}"

    // Called under runtimeMountMutex. Upgrade holds the reservation across the stop and copy.
    fun reserveSources(id: String, mounts: List<VolumeMount>, suffix: String) {
        val keys = mounts.map(::sourceKey) + mounts.filter { it.sourceKind == MountSource.WORKSPACE }
            .map { "workspace:${it.sourcePath}$suffix" }
        require(keys.all { reservedSources[it].let { owner -> owner == null || owner == id } }) { "来源正在被另一升级复制" }
        keys.forEach { reservedSources[it] = id }
    }

    suspend fun releaseSources(id: String) {
        runtimeMountMutex.withLock { reservedSources.entries.removeIf { it.value == id } }
    }

    fun requireSourcesUnreserved(mounts: List<VolumeMount>, message: String = "来源正在升级复制，请等待完成") {
        require(mounts.all { mount ->
            val key = sourceKey(mount)
            reservedSources.keys.none { reserved ->
                reserved == key || (key.startsWith("workspace:") && reserved.startsWith("workspace:") &&
                    (mount.sourcePath == "." || reserved == "workspace:." || key.startsWith("$reserved/") || reserved.startsWith("$key/")))
            }
        }) { message }
    }
}
