package dev.prootdesk

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Owns backup, clone, restore publication and review of interrupted transactions. */
internal class ContainerArchives(
    private val context: Context,
    private val scope: CoroutineScope,
    private val catalog: EngineInventory,
    private val core: CoreRunner,
    private val registry: ContainerProcesses,
    private val activity: EngineActivity,
    private val transfers: EngineTransfers,
    private val files: ContainerFileOperations,
) {
    private val activeRestores = ConcurrentHashMap.newKeySet<String>()
    internal val restoreReviews = MutableStateFlow<List<RestoreReview>>(emptyList())
    fun recheckRestores() {
        restoreReviews.value = pendingRestores(catalog.home, catalog.volumeStore, activeRestores)
    }

    internal suspend fun cleanupRestore(row: RestoreReview) = withContext(Dispatchers.IO) {
        catalog.volumeMutex.withLock { catalog.runtimeMountMutex.withLock { catalog.inventoryMutex.withLock {
            check(row in restoreReviews.value && row.id !in activeRestores && row.state != RestoreReview.State.BLOCKED)
            val tx = RestoreTransaction(catalog.home, row.id)
            try {
                core.requireCoreTargetIdle(tx.work)
                check(transfers.transferIo.idle)
                val sources = row.removable.map { key ->
                    if (key.startsWith("workspace:")) VolumeMount("", "/data", MountSource.WORKSPACE, key.substringAfter(':'))
                    else VolumeMount(key, "/data")
                }
                catalog.requireSourcesUnreserved(sources)
                withContext(NonCancellable) { tx.cleanup(catalog.volumeStore, row) }
            } finally {
                catalog.refreshLocked()
                recheckRestores()
            }
        } } }
    }

    internal suspend fun backupContainer(id: String, uri: Uri,
        onProgress: (ContainerTransferProgress) -> Unit, progress: (String) -> Unit,
    ) = backupContainerTo(id, 10L shl 30, onProgress, progress) { archive, report ->
        val output = transfers.uriOutput(uri) ?: error("无法写入所选位置")
        try {
            val input = try { archive.inputStream() } catch (e: Exception) {
                transfers.transferIo.closeOwnedTransfer(output)
                throw e
            }
            transfers.transferIo.copyStreams(input, output, 10L shl 30, report)
        } catch (e: Exception) {
            // Only the picker creates a new document specifically for this backup.
            runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri) }
            throw e
        }
    }

    internal suspend fun backupContainerStream(id: String, output: OutputStream,
        onProgress: (ContainerTransferProgress) -> Unit,
    ) = transfers.transferIo.ownedTransfer(output) { claim ->
        backupContainerTo(id, MCP_TRANSFER_MAX, onProgress, {}) { archive, report ->
            val input = archive.inputStream()
            claim()
            transfers.transferIo.copyStreams(input, output, MCP_TRANSFER_MAX, report)
        }
    }

    private suspend fun packContainer(id: String, archive: File, maxBytes: Long,
        onProgress: (ContainerTransferProgress) -> Unit, transaction: File? = null,
    ): Long {
        onProgress(ContainerTransferProgress("pack", 0))
        files.withFileNamespace(id, true) { ns, manifest ->
            if (registry.isContainerActive(id)) throw BackupConflict("请先停止容器")
            catalog.config(catalog.dir(id))
            val paths = ns.mounts.map { it.source.canonicalFile }
            catalog.volumeStore.requireBackupIsolation(paths, registry.ids().filter(registry::isContainerActive), catalog::configuredMounts)
            val targets = listOfNotNull(catalog.dir(id).absolutePath, archive.path, transaction?.path) + paths.map { it.path }
            core.run(listOf("container-backup", manifest.path, archive.path), namespaceTargets = targets) { event ->
                event.archiveProgress("pack")?.let {
                    if (it.bytes > maxBytes) throw ArchiveSizeExceeded()
                    onProgress(it)
                }
            }
        }
        check(archive.canonicalFile == archive.absoluteFile && Files.isRegularFile(archive.toPath(), LinkOption.NOFOLLOW_LINKS))
        val length = archive.length()
        if (length > maxBytes) throw ArchiveSizeExceeded()
        check(length > 0L)
        currentCoroutineContext().ensureActive()
        return length
    }

    private suspend fun backupContainerTo(id: String, maxBytes: Long, onProgress: (ContainerTransferProgress) -> Unit,
        progress: (String) -> Unit, deliver: suspend (File, (Long) -> Unit) -> Unit,
    ) = withContext(Dispatchers.IO) {
        activity.transferActivity {
            val archive = transfers.transferTemp()
            try {
                progress("pack")
                val length = packContainer(id, archive, maxBytes, onProgress)
                progress("write")
                onProgress(ContainerTransferProgress("write", 0, length))
                currentCoroutineContext().ensureActive()
                deliver(archive) { bytes -> onProgress(ContainerTransferProgress("write", bytes, length)) }
            } finally { core.cleanupFileTemps(archive) }
        }
    }

    internal suspend fun cloneContainer(id: String, name: String,
        onProgress: (ContainerTransferProgress) -> Unit, progress: (String) -> Unit,
    ): String = restoreContainerFrom(name, onProgress, progress, {}, initialStage = "pack") { archive ->
        // Keep the sole archive inside the restore transaction so a restart can account for it.
        packContainer(id, archive, 10L shl 30, onProgress, transaction = archive.parentFile)
    }

    internal suspend fun restoreContainer(uri: Uri, name: String,
        onProgress: (ContainerTransferProgress) -> Unit, progress: (String) -> Unit,
    ): String = restoreContainerFrom(name, onProgress, progress, {}) { archive ->
        val size = runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) it.getLong(0).takeIf { n -> n > 0 } else null
            }
        }.getOrNull()
        if (size != null && size > (10L shl 30)) throw ArchiveSizeExceeded()
        val input = transfers.uriInput(uri) ?: error("无法读取所选文件")
        transfers.transferIo.streamToTemp(input, archive, 10L shl 30) { onProgress(ContainerTransferProgress("read", it, size)) }
        if (size != null) check(archive.length() == size) { "备份文件大小已变化" }
    }

    internal suspend fun restoreContainerStream(input: InputStream, size: Long, name: String,
        onProgress: (ContainerTransferProgress) -> Unit, onPublished: (String) -> Unit,
    ): String = transfers.transferIo.ownedTransfer(input) { claim ->
        restoreContainerFrom(name, onProgress, {}, onPublished) { archive ->
            claim()
            transfers.transferIo.streamToTemp(input, archive, MCP_TRANSFER_MAX) { onProgress(ContainerTransferProgress("read", it, size)) }
            check(archive.length() == size)
        }
    }

    internal fun requireRestoreNameAvailable(label: String) {
        if (catalog.containers.value.any { it.name == label }) throw RestoreNameConflict()
    }

    private suspend fun restoreContainerFrom(name: String, onProgress: (ContainerTransferProgress) -> Unit,
        progress: (String) -> Unit, onPublished: (String) -> Unit, initialStage: String = "read",
        receive: suspend (File) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val label = name.trim()
        require(label.isNotBlank() && label.none { it.isISOControl() }) { "容器名称无效" }
        requireRestoreNameAvailable(label)
        activity.transferActivity {
            val newId = newObjectId()
            val tx = RestoreTransaction(catalog.home, newId)
            val work = tx.work
            var removeWork = false
            val archive = File(work, "backup")
            val unpacked = File(work, "payload")
            activeRestores.add(newId)
            try {
                tx.begin()
                removeWork = true
                progress(initialStage)
                receive(archive)
                progress("unpack")
                onProgress(ContainerTransferProgress("unpack", 0, archive.length()))
                core.run(listOf("container-restore", archive.path, unpacked.path), namespaceTargets = listOf(work.path)) { event ->
                    event.archiveProgress("unpack")?.let(onProgress)
                }
                core.requireCoreTargetIdle(work)
                val original = JSONObject(File(unpacked, "meta.json").readText())
                val mounts = catalog.volumeStore.readMounts(original, newId)
                val cfg = catalog.config(unpacked)
                val imageId = catalog.images.value.firstOrNull {
                    it.digest.isNotBlank() && it.digest == cfg.optString("digest") && it.reference == cfg.optString("image")
                }?.id ?: newObjectId()
                val settings = restoredSettings(original, cfg, label, imageId)
                catalog.volumeMutex.withLock { catalog.runtimeMountMutex.withLock { catalog.inventoryMutex.withLock {
                    requireRestoreNameAvailable(label)
                    catalog.requireStageAvailable(newId)
                    check(scope.isActive)
                    if (mounts.any { it.sourceKind == MountSource.WORKSPACE }) {
                        check(catalog.containers.value.filter { registry.isContainerActive(it.id) }.none { active ->
                            catalog.configuredMounts(active.id).any { it.sourceKind == MountSource.WORKSPACE && it.sourcePath == "." }
                        }) { "请先停止映射整个工作区的容器" }
                    }
                    progress("publish")
                    onProgress(ContainerTransferProgress("publish", 0))
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        val created = mutableListOf<String>()
                        val stage = tx.stage
                        try {
                            val fresh = catalog.volumeStore.restorePayloads(File(unpacked, "mounts"), mounts, label, created, tx)
                            catalog.requireSourcesUnreserved(fresh)
                            settings.put("mounts", catalog.volumeStore.json(fresh))
                            for (entry in listOf("rootfs", "config.json")) {
                                Files.move(File(unpacked, entry).toPath(), File(stage, entry).toPath())
                            }
                            catalog.publishStage(newId, settings, stage)
                        } catch (e: Exception) {
                            if (Files.notExists(catalog.dir(newId).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                                runCatching { catalog.volumeStore.rollback(created) }.onFailure {
                                    removeWork = false
                                    e.addSuppressed(it)
                                }
                            } else removeWork = false
                            throw e
                        }
                        // Refresh before exposing DONE. A committed restore must survive a late timeout.
                        try { catalog.refreshLocked() } finally { onPublished(newId) }
                    }
                } } }
                newId
            } finally {
                withContext(NonCancellable) {
                    if (removeWork && core.coreTargetIdle(work) && transfers.transferIo.idle) {
                        runCatching { SafeFiles.deleteTree(work) }.onFailure { activity.task("恢复临时文件待核对", level = TaskLevel.WARN) }
                    }
                    catalog.volumeMutex.withLock {
                        activeRestores.remove(newId)
                        recheckRestores()
                    }
                }
            }
        }
    }
}
