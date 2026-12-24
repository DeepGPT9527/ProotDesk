package dev.prootdesk

import android.net.Uri
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Validates namespace snapshots, invokes filesystem commands and manages file transfers. */
internal class ContainerFileOperations(
    private val scope: CoroutineScope,
    private val catalog: EngineInventory,
    private val core: CoreRunner,
    private val activity: EngineActivity,
    private val transfers: EngineTransfers,
) {
    private fun writePrivateTemp(file: File, data: ByteArray) {
        Files.newOutputStream(file.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).use { it.write(data) }
    }

    suspend fun <T> withFileNamespace(id: String, mutation: Boolean, action: suspend (ContainerNamespace, File) -> T): T = withContext(Dispatchers.IO) {
        catalog.lock(id).withLock { catalog.volumeMutex.withLock { catalog.runtimeMountMutex.withLock {
            check(scope.isActive) { "引擎已经关闭" }
            val namespace = catalog.fileNamespace(id)
            val mounts = catalog.volumeStore.readMounts(catalog.meta(id), id)
            catalog.requireSourcesUnreserved(mounts)
            core.requireCoreTargetIdle(catalog.dir(id)); namespace.mounts.forEach { core.requireCoreTargetIdle(it.source) }
            if (mutation) {
                val saved = catalog.meta(id)
                requireOperation(!saved.optBoolean("upgradeRestoreRequired") && (!saved.has("upgradeDataReady") || saved.optBoolean("upgradeDataReady")), OperationProblem.UPGRADE_DATA_PENDING) { "数据恢复未确认，不能修改候选文件" }
            }
            val manifest = transfers.transferTemp()
            try { writePrivateTemp(manifest, namespace.json().toString().toByteArray()); action(namespace, manifest) }
            finally { core.cleanupFileTemps(manifest) }
        } } }
    }

    private suspend fun fsOperation(namespace: ContainerNamespace, manifest: File, operation: String, args: List<String>, temps: List<File> = emptyList()): JSONObject {
        var event: JSONObject? = null
        val targets = listOf(namespace.rootfs.canonicalPath, manifest.canonicalPath) + namespace.mounts.map { it.source.canonicalPath } + temps.map { it.canonicalPath }
        core.run(listOf("fs-$operation", manifest.canonicalPath) + args, namespaceTargets = targets) { value ->
            if (value.optString("stage") == "fs" && value.optString("type") == "error") {
                val failure = browserFileFailure(value.optString("message"))
                if (operation == "batch") throw BatchFileFailure(value.optInt("completed", 0), failure.hint)
                throw failure
            }
            if (value.optString("stage") == "fs" && value.optString("type") == operation) {
                require(event == null) { "重复文件操作结果" }; event = value
            }
        }
        return event ?: error("文件操作缺少完整结果")
    }

    suspend fun listContainerFiles(id: String, path: String, offset: Int, limit: Int): ContainerFileListing {
        require(offset >= 0) { "offset 必须大于等于 0" }
        require(limit in 1..FILE_LIST_MAX_LIMIT) { "limit 必须在 1..$FILE_LIST_MAX_LIMIT 范围内" }
        val guest = ContainerNamespace.guestPath(path)
        return withFileNamespace(id, false) { namespace, manifest ->
            val value = fsOperation(namespace, manifest, "list", listOf(guest, offset.toString(), limit.toString()))
            require(value.getString("path") == guest)
            val entries = value.getJSONArray("entries"); require(entries.length() <= limit)
            val seenPaths = HashSet<String>()
            val result = (0 until entries.length()).map { index ->
                val e = entries.getJSONObject(index); val entryPath = ContainerNamespace.guestPath(e.getString("path"))
                require(seenPaths.add(entryPath)) { "文件列表包含重复路径" }
                require(entryPath.substringBeforeLast('/', "").ifEmpty { "/" } == guest && e.getString("name") == entryPath.substringAfterLast('/')) { "文件列表返回路径不属于请求目录" }
                val kind = e.getString("kind"); require(kind in listOf("file", "directory", "symlink"))
                val size = e.getLong("size"); require(size >= 0)
                val mode = e.getString("mode"); require(mode.matches(Regex("0?[0-7]{3,4}")))
                ContainerFileEntry(e.getString("name"), entryPath, kind, size, mode, e.getLong("modifiedMs"),
                    e.getBoolean("mounted"), e.optString("identity", ""))
            }
            val total = value.getInt("total"); require(total >= 0)
            val next = if (value.isNull("nextOffset")) null else value.getInt("nextOffset").also { require(it > offset && it <= total) }
            val skipped = value.optInt("skippedNonUtf8", 0)
            require(skipped >= 0)
            ContainerFileListing(guest, result, total, next, skipped)
        }
    }

    private suspend fun readFileTemp(namespace: ContainerNamespace, manifest: File, guest: String, output: File, maxBytes: Long): JSONObject {
        val value = fsOperation(namespace, manifest, "read", listOf(guest, output.canonicalPath, maxBytes.toString()), listOf(output))
        require(Files.isRegularFile(output.toPath(), LinkOption.NOFOLLOW_LINKS) && output.length() <= maxBytes) { "读取输出不是完整私有文件" }
        require(value.getLong("size") >= output.length() && value.getString("sha256").matches(Regex("[a-fA-F0-9]{64}")))
        require(value.getBoolean("truncated") == (value.getLong("size") > output.length())) { "文件读取长度不一致" }
        return value
    }

    suspend fun readContainerFile(id: String, path: String, maxBytes: Int): FileReadResult {
        val guest = ContainerNamespace.guestPath(path); require(maxBytes in 0..16777216) { "文件读取上限为16MiB" }
        return withFileNamespace(id, false) { namespace, manifest ->
            val output = transfers.transferTemp()
            try {
                val value = readFileTemp(namespace, manifest, guest, output, maxBytes.toLong()); val bytes = output.readBytes()
                val text = runCatching { Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull()
                FileReadResult(java.util.Base64.getEncoder().encodeToString(bytes), text, value.getLong("size"), value.getString("sha256").lowercase(), value.getBoolean("truncated"))
            } finally { core.cleanupFileTemps(output) }
        }
    }

    suspend fun writeContainerFile(id: String, path: String, data: ByteArray, overwrite: Boolean, expectedSha256: String?) {
        require(data.size <= 64 * 1048576) { "单次写入上限为64MiB" }
        requireOperation(expectedSha256 == null || expectedSha256.matches(Regex("[a-fA-F0-9]{64}")), OperationProblem.INVALID_EXPECTED_DIGEST) { "无效SHA256" }
        withFileNamespace(id, true) { namespace, manifest ->
            val guest = namespace.requireMutation(path, protectMountRoots = false); val input = transfers.transferTemp()
            try {
                writePrivateTemp(input, data)
                fsOperation(namespace, manifest, "write", listOf(guest, input.canonicalPath, overwrite.toString(), expectedSha256?.lowercase() ?: "-"), listOf(input))
            } finally { core.cleanupFileTemps(input) }
        }
    }

    suspend fun importContainerFile(id: String, path: String, uri: Uri, overwrite: Boolean) = withContext(Dispatchers.IO) {
        // Read the provider without holding any container locks. Refuse to publish
        // if a concurrent edit or upgrade changed the destination namespace.
        val initial = withFileNamespace(id, true) { namespace, _ ->
            namespace.requireMutation(path, protectMountRoots = false)
            namespace
        }
        activity.transferActivity {
            val input = transfers.transferTemp()
            try {
                transfers.uriToTemp(uri, input, 64L * 1048576)
                withFileNamespace(id, true) { namespace, manifest ->
                    check(initial.rootfs == namespace.rootfs && initial.mounts == namespace.mounts) { "导入期间挂载已变化，请重新选择文件" }
                    val guest = namespace.requireMutation(path, protectMountRoots = false)
                    fsOperation(namespace, manifest, "write", listOf(guest, input.canonicalPath, overwrite.toString(), "-"), listOf(input))
                    Unit
                }
            } finally { core.cleanupFileTemps(input) }
        }
    }

    suspend fun exportContainerFile(id: String, path: String, uri: Uri) = withContext(Dispatchers.IO) {
        val guest = ContainerNamespace.guestPath(path)
        activity.transferActivity {
            val output = transfers.transferTemp()
            try {
                withFileNamespace(id, false) { namespace, manifest ->
                    val value = readFileTemp(namespace, manifest, guest, output, 10L shl 30)
                    require(!value.getBoolean("truncated")) { "文件超过导出上限，未打开目的文档" }
                }
                val input = Files.newInputStream(output.toPath())
                val destination = try { transfers.uriOutput(uri) ?: error("无法写入所选文档") } catch (e: Exception) { input.close(); throw e }
                transfers.transferIo.copyStreams(input, destination, 10L shl 30)
            } finally { core.cleanupFileTemps(output) }
        }
    }

    suspend fun createContainerDirectory(id: String, path: String) {
        withFileNamespace(id, true) { namespace, manifest -> fsOperation(namespace, manifest, "mkdir", listOf(namespace.requireMutation(path))) }
    }

    suspend fun renameContainerPath(id: String, from: String, to: String) {
        withFileNamespace(id, true) { namespace, manifest -> fsOperation(namespace, manifest, "rename", listOf(namespace.requireMutation(from), namespace.requireMutation(to))) }
    }

    internal suspend fun batchContainerFiles(
        id: String,
        entries: List<ContainerFileEntry>,
        action: BatchAction,
        target: String,
        confirmedDelete: Boolean,
    ) {
        withFileNamespace(id, true) { namespace, manifest ->
            val request = selectionRequest(namespace, entries, action, target, confirmedDelete)
            val input = transfers.transferTemp()
            try {
                writePrivateTemp(input, request.toString().toByteArray())
                val result = fsOperation(namespace, manifest, "batch", listOf(input.canonicalPath), listOf(input))
                check(result.getInt("completed") == entries.size) { "批量操作未确认完成" }
            } finally { core.cleanupFileTemps(input) }
        }
    }

    suspend fun deleteContainerPath(id: String, path: String, recursive: Boolean) {
        withFileNamespace(id, true) { namespace, manifest -> fsOperation(namespace, manifest, "delete", listOf(namespace.requireMutation(path), recursive.toString())) }
    }
}
