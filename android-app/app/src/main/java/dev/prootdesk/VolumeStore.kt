package dev.prootdesk

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

data class PreparedMounts(val mounts: List<VolumeMount>, val created: List<String>)

/** All prepare/commit/delete calls are serialized by Engine's volumeMutex. */
class VolumeStore(private val home: File, private val isTargetIdle: (File) -> Boolean = { true },
    private val core: suspend (List<String>) -> Unit) {
    private fun managedRoot(name: String): File {
        val file = File(home.canonicalFile, name)
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(file.toPath())
        require(Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)) { "$name 必须是非链接真实目录" }
        return file
    }
    private fun rootKey(file: File): Any? = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
    private val root = managedRoot("volumes")
    private val definitions = managedRoot("volume-meta")
    private val rootIdentity = rootKey(root)
    private val definitionsIdentity = rootKey(definitions)
    private fun checkRoots() {
        require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(definitions.toPath(), LinkOption.NOFOLLOW_LINKS)) { "卷或元数据根目录已变为链接/非目录" }
        require((rootIdentity == null || rootKey(root) == rootIdentity) && (definitionsIdentity == null || rootKey(definitions) == definitionsIdentity)) { "卷根目录身份已改变，拒绝操作其它目录" }
    }
    val workspace = WorkspaceStore(home, isTargetIdle) { core(it) }
    fun source(mount: VolumeMount): File = if (mount.sourceKind == MountSource.WORKSPACE) workspace.existing(mount.sourcePath, mount.kind) else directory(mount.sourceId)
    private fun validateId(id: String) { require(id.matches(Regex("[A-Za-z0-9-]{1,64}"))) { "无效数据卷 ID" } }
    private fun path(id: String): File { checkRoots(); validateId(id); return File(root, id) }
    private fun definition(id: String): File { checkRoots(); validateId(id); return File(definitions, "$id.json") }
    private fun systemVolume(id: String): Boolean {
        val file = definition(id)
        if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        return JSONObject(file.readText()).optBoolean("system")
    }
    fun directory(id: String): File {
        val dir = path(id)
        require(Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) { "数据卷 $id 不存在；不会自动创建空卷替代它" }
        return dir
    }
    private fun schema(meta: JSONObject): Int {
        if (!meta.has("schemaVersion")) return 0
        val raw = meta.get("schemaVersion")
        require(raw is Int || raw is Long) { "挂载 schemaVersion 必须是整数" }
        val version = (raw as Number).toLong()
        require(version in 0L..3L) { "未知挂载 schema，拒绝猜测来源" }
        return version.toInt()
    }
    fun readMounts(meta: JSONObject, containerId: String): List<VolumeMount> {
        val version = schema(meta)
        require(version < 3 || !meta.isNull("mounts")) { "新 schema 缺少明确 mounts，拒绝猜测旧 /data" }
        // Runtime keeps historical schema 0/1/2 missing-field /data behavior.
        // Deletion auditing below is deliberately stricter for schema >= 2.
        val a = if (meta.has("mounts")) meta.getJSONArray("mounts") else JSONArray().put(VolumeMount(containerId, "/data").json())
        val result = (0 until a.length()).map { VolumeMount.from(a.getJSONObject(it)) }
        MountRules.validate(result.map { it.request() })
        return result
    }
    fun json(mounts: List<VolumeMount>): JSONArray = JSONArray().apply { mounts.forEach { put(it.json()) } }
    suspend fun prepare(requests: List<MountRequest>, sourceObject: File, owner: String,
        previous: List<VolumeMount> = emptyList(), restoring: Boolean = false): PreparedMounts {
        MountRules.validate(requests)
        val created = mutableListOf<String>(); val result = mutableListOf<VolumeMount>()
        try {
            for (request in requests) {
                val target = MountRules.target(request.target)
                if (request.sourceKind == MountSource.WORKSPACE) {
                    val relative = MountRules.workspacePath(request.sourcePath)
                    val missing = !Files.exists(workspace.path(relative).toPath(), LinkOption.NOFOLLOW_LINKS)
                    require(!missing || previous.none { it.sourceKind == MountSource.WORKSPACE && it.sourcePath == relative }) { "原映射来源已缺失，不创建空来源替代旧数据" }
                    if (request.copyInitial && missing) {
                        require(previous.none { target == it.target || target.startsWith("${it.target}/") || it.target.startsWith("$target/") }) { "目标原来已挂载，请复用旧来源，不复制隐藏的 rootfs 数据" }
                    }
                    val (mount, isNew) = workspace.prepare(request, sourceObject)
                    if (isNew) created.add("workspace:$relative")
                    result.add(mount)
                    continue
                }
                if (request.sourceId.isNotEmpty()) {
                    val src = directory(request.sourceId)
                    require(systemVolume(request.sourceId) == (target == "/")) { "系统卷只能用于根目录，普通卷不能作为系统卷" }
                    if (target == "/") {
                        require(!src.list().isNullOrEmpty()) { "系统卷为空或无法读取" }
                        if (previous.none { it.sourceId == request.sourceId && it.target == "/" }) {
                            require(allReferences(File(home, "containers")).none { it.sourceId == request.sourceId }) { "系统卷已被引用" }
                        }
                    }
                    result.add(VolumeMount(request.sourceId, target))
                    continue
                }
                if (request.copyInitial) {
                    require(previous.none { target == it.target || target.startsWith("${it.target}/") || it.target.startsWith("$target/") }) {
                        "目标原来已挂载数据卷，请复用原卷；新建空卷会隐藏旧数据，不会自动迁移已挂载的数据"
                    }
                }
                val id = UUID.randomUUID().toString(); created.add(id)
                val dest = path(id)
                if (restoring) check(dest.mkdir())
                else if (target == "/") core(listOf("copy-path", File(sourceObject, "rootfs").canonicalPath, dest.canonicalPath))
                else if (request.copyInitial) core(listOf("volume-init", sourceObject.canonicalPath, target, dest.canonicalPath))
                else check(dest.mkdir()) { "无法创建新卷" }
                require(Files.isDirectory(dest.toPath(), LinkOption.NOFOLLOW_LINKS)) { "数据卷初始化未完成" }
                atomicJson(definition(id), JSONObject().put("id", id).put("name", request.volumeName.trim().ifBlank { "$owner:$target" })
                    .put("system", target == "/").put("createdAt", System.currentTimeMillis()))
                result.add(VolumeMount(id, target))
            }
            return PreparedMounts(result, created)
        } catch (e: Exception) {
            withContext(NonCancellable) { runCatching { rollback(created) }.onFailure(e::addSuppressed) }
            throw e
        }
    }
    fun rollback(created: List<String>) {
        var failure: Exception? = null
        created.forEach { id ->
            try {
                if (id.startsWith("workspace:")) {
                    workspace.removeCreated(id.removePrefix("workspace:"))
                } else {
                    val target = path(id)
                    check(isTargetIdle(target)) { "数据卷 $id 仍有核心进程或IO写入；保留目录等待收尾" }
                    SafeFiles.deleteTree(target)
                    Files.deleteIfExists(definition(id).toPath())
                }
            } catch (e: Exception) {
                if (failure == null) failure = e else failure!!.addSuppressed(e)
            }
        }
        failure?.let { throw it }
    }
    data class Reference(val containerId: String, val previous: Boolean, val mount: VolumeMount)
    fun references(containers: File): List<Reference> {
        checkRoots()
        require(Files.isDirectory(containers.toPath(), LinkOption.NOFOLLOW_LINKS)) { "容器目录不是安全真实目录，无法审核引用" }
        val entries = containers.listFiles() ?: error("容器目录无法列举，拒绝当作无引用")
        return entries.filter { !it.name.startsWith(".") || it.name.startsWith(".creating-") }.flatMap { dir ->
            require(Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) { "容器对象不是非链接目录，无法审核引用" }
            // A completed stage can be recovered after restart and still owns its mounts.
            val staged = dir.name.startsWith(".creating-")
            if (staged && Files.notExists(File(dir, "meta.json").toPath(), LinkOption.NOFOLLOW_LINKS)) {
                return@flatMap emptyList()
            }
            val id = dir.name.removePrefix(".creating-")
            validateId(id)
            listOf("meta.json", "meta.prev.json").flatMap { name ->
                val file = File(dir, name)
                val attrs = try { Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
                catch (e: java.nio.file.NoSuchFileException) { if (name == "meta.prev.json") null else throw IllegalStateException("容器缺少当前元数据，拒绝删除或备份", e) }
                if (attrs == null) emptyList() else {
                    require(attrs.isRegularFile) { "容器元数据必须是 NOFOLLOW 普通文件" }
                    val j = JSONObject(file.readText()); val version = schema(j)
                    require(version < 2 || !j.isNull("mounts")) { "挂载记录不完整，删除审计不假定历史 /data" }
                    readMounts(j, id).map { Reference(id, name == "meta.prev.json", it) }
                }
            }
        }
    }
    private fun restoreBytes(file: File, bytes: ByteArray?) {
        if (bytes == null) { Files.deleteIfExists(file.toPath()); return }
        // Recovery must not depend on a collided/broken normal *.tmp filename.
        val tmp = File.createTempFile(".restore-", ".json", file.parentFile)
        try { tmp.writeBytes(bytes); check(tmp.renameTo(file)) { "备份元数据恢复失败" } }
        finally { tmp.delete() }
    }
    /** Caller holds both container locks and volumeMutex; runtime source reservations
     * prevent another main/exec from starting while these stopped sources are copied. */
    inner class UpgradeCopies(val containerId: String, private val containers: File, val suffix: String) {
        private val oldDir = File(containers, containerId)
        private val oldFiles = listOf("meta.json", "meta.prev.json").map { File(oldDir, it) }.filter { it.isFile }.associateWith { it.readBytes() }
        private val oldMeta = JSONObject(oldFiles.getValue(File(oldDir, "meta.json")).toString(Charsets.UTF_8))
        val mounts = readMounts(oldMeta, containerId)
        val originalName: String = oldMeta.getString("name")
        private val volumes = mounts.filter { it.sourceKind == MountSource.VOLUME }.map { it.sourceId }.distinct()
        private val workspaces = mounts.filter { it.sourceKind == MountSource.WORKSPACE }.distinctBy { it.sourcePath }
        private val newIds = volumes.associateWith { UUID.randomUUID().toString() }
        private val oldDefinitions = volumes.associateWith { id -> definition(id).takeIf { it.isFile }?.readBytes() }
        private val backups = workspaces.associate { it.sourcePath to (it.sourcePath + suffix) }
        private val candidatePaths = workspaces.associate { it.sourcePath to it.sourcePath }.toMutableMap()
        private val renamed = mutableListOf<VolumeMount>()
        private val copiedVolumes = mutableSetOf<String>()
        private val copiedWorkspaces = mutableSetOf<String>()
        var safeToRestart = true; private set
        val complete: Boolean get() = copiedVolumes.size == volumes.size && copiedWorkspaces.size == workspaces.size
        fun candidateMounts(): List<VolumeMount> = mounts.mapNotNull { mount ->
            when (mount.sourceKind) {
                MountSource.VOLUME -> if (mount.sourceId in copiedVolumes) mount.copy(sourceId = newIds.getValue(mount.sourceId)) else null
                MountSource.WORKSPACE -> if (mount.sourcePath in copiedWorkspaces) mount.copy(sourcePath = candidatePaths.getValue(mount.sourcePath)) else null
            }
        }
        fun preflight(isActive: (String) -> Boolean) {
            mounts.forEach { source(it) }
            val refs = references(containers)
            volumes.forEach { id ->
                require(refs.none { it.containerId != containerId && it.mount.sourceKind == MountSource.VOLUME && it.mount.sourceId == id && isActive(it.containerId) }) {
                    "旧数据卷仍被其它运行容器/exec使用，无法一致复制；不会停止其它容器"
                }
                oldDefinitions[id]?.let { JSONObject(it.toString(Charsets.UTF_8)) }
            }
            fun overlaps(a: String, b: String) = a == "." || b == "." || a == b || a.startsWith("$b/") || b.startsWith("$a/")
            workspaces.forEach { mount ->
                require(mount.sourcePath != ".") { "映射根目录不能安全改名备份，请使用独立子目录或文件" }
                require(workspaces.none { it.sourcePath != mount.sourcePath && overlaps(it.sourcePath, mount.sourcePath) }) { "工作区来源互相覆盖，不能猜测备份关系" }
                require(refs.none { it.mount.sourceKind == MountSource.WORKSPACE && overlaps(it.mount.sourcePath, mount.sourcePath) &&
                    (it.containerId != containerId || it.mount.sourcePath != mount.sourcePath || it.mount.kind != mount.kind) }) {
                    "工作区来源被其它容器/旧配置共享或重叠，不能安全改名备份"
                }
                require(refs.none { it.mount.sourceKind == MountSource.WORKSPACE && overlaps(it.mount.sourcePath, backups.getValue(mount.sourcePath)) }) { "备份路径被配置引用，不能占用" }
                require(!Files.exists(workspace.path(backups.getValue(mount.sourcePath)).toPath(), LinkOption.NOFOLLOW_LINKS)) { "备份路径已存在" }
            }
        }
        private fun changedMeta(bytes: ByteArray): JSONObject {
            val j = JSONObject(bytes.toString(Charsets.UTF_8))
            val changed = readMounts(j, containerId).map { mount ->
                if (mount.sourceKind == MountSource.WORKSPACE && mount.sourcePath in backups) mount.copy(sourcePath = backups.getValue(mount.sourcePath)) else mount
            }
            return j.put("schemaVersion", 3).put("mounts", json(changed)).put("name", originalName + suffix).put("upgradeOriginalName", originalName)
        }
        suspend fun copy(newRoot: File? = null, onPrepared: suspend () -> Unit) {
            // Payload of old volume IDs is never moved/modified. Only its display metadata changes.
            volumes.forEach { id ->
                val j = oldDefinitions[id]?.let { JSONObject(it.toString(Charsets.UTF_8)) } ?: JSONObject().put("id", id).put("name", "旧卷 ${id.take(8)}")
                val name = j.optString("name").ifBlank { "旧卷 ${id.take(8)}" }
                atomicJson(definition(id), JSONObject(j.toString()).put("name", name + suffix))
            }
            workspaces.forEach { mount ->
                workspace.rename(mount.sourcePath, backups.getValue(mount.sourcePath), mount.kind); renamed.add(mount)
            }
            oldFiles.forEach { (file, bytes) -> atomicJson(file, changedMeta(bytes)) }
            onPrepared() // Publish old backup names/paths before potentially slow copy IO.
            volumes.forEach { id ->
                val newId = newIds.getValue(id)
                val src = if (mounts.any { it.target == "/" && it.sourceId == id }) requireNotNull(newRoot) else directory(id)
                core(listOf("copy-path", src.canonicalPath, path(newId).canonicalPath))
                directory(newId); copiedVolumes.add(id)
                val j = oldDefinitions[id]?.let { JSONObject(it.toString(Charsets.UTF_8)) } ?: JSONObject().put("name", "旧卷 ${id.take(8)}")
                atomicJson(definition(newId), j.put("id", newId).put("copyFrom", id).put("copyFromContainer", containerId).put("createdAt", System.currentTimeMillis()))
            }
            workspaces.forEach { mount ->
                workspace.copyFrom(workspace.existing(backups.getValue(mount.sourcePath), mount.kind), mount.sourcePath, mount.kind)
                copiedWorkspaces.add(mount.sourcePath)
            }
        }
        suspend fun restore() {
            var failure: Exception? = null
            // Keep completed new copies under separate failed-copy names; never delete
            // either the old payload or a candidate's possibly modified data.
            renamed.asReversed().forEach { mount ->
                try {
                    if (Files.exists(workspace.path(mount.sourcePath).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        val failed = mount.sourcePath + ".failed-" + UUID.randomUUID().toString().take(8)
                        workspace.rename(mount.sourcePath, failed, mount.kind); candidatePaths[mount.sourcePath] = failed
                    }
                    workspace.rename(backups.getValue(mount.sourcePath), mount.sourcePath, mount.kind)
                } catch (e: Exception) { safeToRestart = false; if (failure == null) failure = e else failure!!.addSuppressed(e) }
            }
            oldFiles.forEach { (file, bytes) ->
                try { restoreBytes(file, bytes) }
                catch (e: Exception) { safeToRestart = false; if (failure == null) failure = e else failure!!.addSuppressed(e) }
            }
            oldDefinitions.forEach { (id, bytes) ->
                try { restoreBytes(definition(id), bytes) }
                catch (e: Exception) { if (failure == null) failure = e else failure!!.addSuppressed(e) }
            }
            failure?.let { throw it }
        }
    }
    // Invalid metadata fails closed: do not delete volumes if references cannot be audited.
    fun allReferences(containers: File): List<VolumeMount> = references(containers).map { it.mount }
    fun records(containers: File): List<VolumeRecord> = listRecords(allReferences(containers))
    internal fun unverifiedRecords(): List<VolumeRecord> = listRecords(null)
    private fun listRecords(refs: List<VolumeMount>?): List<VolumeRecord> {
        checkRoots()
        val entries = root.listFiles() ?: error("卷目录无法列举")
        return entries.filter { !it.name.startsWith(".") && Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .map { dir ->
                validateId(dir.name)
                val name = runCatching { JSONObject(definition(dir.name).readText()).getString("name") }.getOrDefault("旧卷 ${dir.name.take(8)}")
                VolumeRecord(dir.name, name, refs?.count { it.sourceId == dir.name } ?: -1,
                    runCatching { systemVolume(dir.name) }.getOrDefault(false))
            }
    }
    fun remove(id: String, containers: File) {
        require(allReferences(containers).none { it.sourceId == id }) { "卷仍被容器或上一份配置引用" }
        SafeFiles.deleteTree(path(id)); Files.deleteIfExists(definition(id).toPath())
    }
}
