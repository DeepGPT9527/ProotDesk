package dev.prootdesk

import kotlinx.coroutines.CancellationException
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

internal class BackupConflict(message: String) : IllegalStateException(message)

private fun Path.backupAttributes(): BasicFileAttributes =
    Files.readAttributes(this, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

/**
 * Caller holds volumeMutex and runtimeMountMutex. Only the backup target needs a
 * complete file namespace. A running process can still have a mapping in its
 * configuration after the file is removed, so compare paths even when absent.
 */
internal fun VolumeStore.requireBackupIsolation(
    paths: List<File>,
    activeIds: Collection<String>,
    configuredMounts: (String) -> List<VolumeMount>,
) {
    val targets = paths.map { it.toPath() }
    val identities = targets.mapNotNullTo(mutableSetOf()) { it.backupAttributes().fileKey() }
    for (id in activeIds) {
        val shared = try {
            configuredMounts(id).any { mount ->
                val source = when (mount.sourceKind) {
                    MountSource.VOLUME -> directory(mount.sourceId)
                    MountSource.WORKSPACE -> workspace.path(mount.sourcePath)
                }.toPath()
                if (targets.any { it.startsWith(source) || source.startsWith(it) }) return@any true
                // A disjoint name can still be a hard link to a mapped file.
                val attrs = try { source.backupAttributes() } catch (missing: NoSuchFileException) {
                    if (mount.sourceKind != MountSource.WORKSPACE) throw missing
                    return@any false
                }
                check(!attrs.isSymbolicLink)
                attrs.fileKey() in identities
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            throw IllegalStateException("无法核对运行中容器 ${id.take(8)} 的挂载，请检查配置或停止该容器后重试", e)
        }
        if (shared) throw BackupConflict("请停止使用相同数据的容器 ${id.take(8)} 后重试")
    }
}
