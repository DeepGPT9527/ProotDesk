package dev.prootdesk

import android.net.Uri
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Publishes complete imports, recovers markers and handles image maintenance. */
internal class ImageOperations(
    private val scope: CoroutineScope,
    private val catalog: EngineInventory,
    private val core: CoreRunner,
    private val activity: EngineActivity,
    private val transfers: EngineTransfers,
    private val archiveChanged: () -> String,
) {
    // The native importer publishes a complete directory by rename. Never publish
    // malformed or partial objects, and never discard them just because a marker exists.
    fun recoverImports() {
        for (id in catalog.pendingImages.toList()) {
            val marker = File(catalog.pendingImportRoot, "$id.json")
            runCatching {
                check(Files.isDirectory(catalog.pendingImportRoot.toPath(), LinkOption.NOFOLLOW_LINKS))
                check(Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS))
                check(JSONObject(marker.readText()).getString("id") == id)
                val dir = catalog.imageDir(id)
                if (Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    Files.delete(marker.toPath()); catalog.pendingImages.remove(id)
                    return@runCatching
                }
                val cfg = catalog.config(dir)
                check(cfg.getString("platform") == "linux/arm64" && cfg.getString("image").isNotBlank())
                check(cfg.getString("digest").matches(Regex("sha256:[a-f0-9]{64}")))
                check(Files.isDirectory(File(dir, "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS))
                ImageDefaults.from(cfg)
                Files.delete(marker.toPath()); catalog.pendingImages.remove(id)
                catalog.recordImageFacts(id)
                activity.task("已恢复中断前完成导入的镜像", scopeId = id)
            }.onFailure { activity.task("镜像导入中断，无法确认完整性，已保留原数据", scopeId = id, level = TaskLevel.WARN) }
        }
    }

    suspend fun removeImage(id: String) = withContext(Dispatchers.IO) {
        catalog.lock("image-$id").withLock {
            core.requireCoreTargetIdle(catalog.imageDir(id))
            requireOperation(catalog.containers.value.none { it.imageId == id }, OperationProblem.IMAGE_IN_USE) { "Image is referenced by a container" }
            SafeFiles.deleteTree(catalog.imageDir(id))
            Files.deleteIfExists(File(catalog.pendingImportRoot, "$id.json").toPath()); catalog.pendingImages.remove(id)
            catalog.refresh()
        }
    }

    suspend fun importImage(uri: Uri, reference: String?): String = importImageFrom(reference) { transfers.uriToTemp(uri, it, 10L shl 30) }
    suspend fun importImageStream(input: InputStream, reference: String?): String = transfers.transferIo.ownedTransfer(input) { claim ->
        importImageFrom(reference) { claim(); transfers.transferIo.streamToTemp(input, it, 10L shl 30) }
    }

    private suspend fun importImageFrom(reference: String?, receive: suspend (File) -> Unit): String = withContext(Dispatchers.IO) {
        check(scope.isActive) { "引擎已经关闭" }
        requireOperation(reference == null || reference.isNotBlank(), OperationProblem.EMPTY_REFERENCE) { "镜像名称不能为空" }
        activity.transferActivity {
            val imageId = newObjectId(); val temp = transfers.transferTemp(); catalog.pendingImages.add(imageId)
            atomicJson(File(catalog.pendingImportRoot, "$imageId.json"), JSONObject().put("id", imageId))
            try {
                receive(temp)
                catalog.lock("image-$imageId").withLock {
                    core.run(listOf("image-import", temp.canonicalPath, catalog.imageDir(imageId).canonicalPath) + listOfNotNull(reference?.trim()))
                    val cfg = catalog.config(catalog.imageDir(imageId))
                    require(cfg.getString("platform") == "linux/arm64" && cfg.optString("digest").isNotBlank() &&
                        Files.isDirectory(File(catalog.imageDir(imageId), "rootfs").toPath(), LinkOption.NOFOLLOW_LINKS)) { "镜像导入没有提交完整 ARM64 对象" }
                    Files.deleteIfExists(File(catalog.pendingImportRoot, "$imageId.json").toPath())
                    catalog.recordImageFacts(imageId)
                    catalog.pendingImages.remove(imageId); catalog.refresh()
                }
                imageId
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    // Never publish a failed import; no existing image is overwritten.
                    if (!core.pendingTarget(catalog.imageDir(imageId).canonicalPath)) {
                        runCatching { SafeFiles.deleteTree(catalog.imageDir(imageId)) }.onFailure { activity.task("[import cleanup $imageId] ${it.message}", level = TaskLevel.WARN) }
                        if (!Files.exists(catalog.imageDir(imageId).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                            Files.deleteIfExists(File(catalog.pendingImportRoot, "$imageId.json").toPath()); catalog.pendingImages.remove(imageId)
                        }
                    }
                    catalog.refresh()
                }
                throw e
            } finally { temp.delete() }
        }
    }

    suspend fun exportImage(id: String, uri: Uri, format: String) = exportImageTo(id, format) { temp ->
        val output = transfers.uriOutput(uri) ?: error("无法写入所选归档位置")
        val input = try { Files.newInputStream(temp.toPath()) } catch (e: Exception) { runCatching { transfers.transferIo.closeOwnedTransfer(output) }.onFailure { e.addSuppressed(it) }; throw e }
        transfers.transferIo.copyStreams(input, output, 10L shl 30)
    }

    suspend fun exportImageStream(id: String, output: OutputStream, format: String) = transfers.transferIo.ownedTransfer(output) { claim ->
        exportImageTo(id, format) { temp ->
            val input = Files.newInputStream(temp.toPath()); claim(); transfers.transferIo.copyStreams(input, output, 10L shl 30)
        }
    }

    private suspend fun exportImageTo(id: String, format: String, deliver: suspend (File) -> Unit) = withContext(Dispatchers.IO) {
        check(scope.isActive) { "引擎已经关闭" }
        require(format in listOf("docker", "oci")) { "归档格式应为 docker 或 oci" }
        activity.transferActivity {
            val temp = transfers.transferTemp()
            try {
                catalog.lock("image-$id").withLock {
                    catalog.config(catalog.imageDir(id)); core.run(listOf("image-export", catalog.imageDir(id).canonicalPath, temp.canonicalPath, format))
                    require(Files.isRegularFile(temp.toPath(), LinkOption.NOFOLLOW_LINKS)) { "镜像归档尚未完整生成" }
                }
                // A destination sees bytes only AFTER the core produced the complete archive.
                deliver(temp)
            } finally { temp.delete() }
        }
    }

    suspend fun refreshImageMetadata(id: String, confirmedArchiveDigest: String?) = withContext(Dispatchers.IO) {
        catalog.lock("image-$id").withLock {
            val directory = catalog.imageDir(id)
            core.requireCoreTargetIdle(directory)
            val args = mutableListOf("metadata-refresh", directory.canonicalPath)
            if (confirmedArchiveDigest != null) {
                val saved = catalog.config(directory)
                require(catalog.images.value.any { it.id == id && it.canConfirmArchive && it.digest == confirmedArchiveDigest } &&
                    saved.optString("digest") == confirmedArchiveDigest &&
                    ImageLocalMetadata.read(directory).canConfirmArchive(saved, catalog.hasPullRecord(id))) {
                    archiveChanged()
                }
                args.addAll(listOf("--confirm-archive", confirmedArchiveDigest))
            }
            core.run(args, namespaceTargets = listOf(directory.canonicalPath))
            catalog.refresh()
        }
    }
}
