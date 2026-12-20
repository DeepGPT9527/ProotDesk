package dev.prootdesk

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/** Snapshot of what the confirmation dialog actually offered to remove. */
internal data class ContainerDeletion(
    val owner: String,
    val mounts: List<VolumeMount>,
    val removable: Map<VolumeMount, Any?>,
)

internal fun VolumeMount.overlaps(other: VolumeMount): Boolean {
    if (sourceKind != other.sourceKind) return false
    if (sourceKind == MountSource.VOLUME) return sourceId == other.sourceId
    return sourcePath == "." || other.sourcePath == "." || sourcePath == other.sourcePath ||
        sourcePath.startsWith(other.sourcePath + "/") || other.sourcePath.startsWith(sourcePath + "/")
}

/** Caller holds the volume lock. Audit other containers, including previous and staged configs. */
internal fun VolumeStore.deletionPlan(containers: File, id: String, mounts: List<VolumeMount>): ContainerDeletion {
    check(Files.notExists(File(containers, ".creating-$id").toPath(), LinkOption.NOFOLLOW_LINKS))
    val retained = references(containers).filter { it.containerId != id }
    val candidates = mounts.filter { mount ->
        !(mount.sourceKind == MountSource.WORKSPACE && mount.sourcePath == ".") &&
            retained.none { mount.overlaps(it.mount) }
    }.distinctBy { it.sourceKind to (if (it.sourceKind == MountSource.VOLUME) it.sourceId else it.sourcePath) }
    // A selected parent directory also removes any nested mapping of this same container.
    val selected = candidates.filter { child ->
        child.sourceKind == MountSource.VOLUME || candidates.none { parent ->
            parent.sourceKind == MountSource.WORKSPACE && child.sourcePath.startsWith(parent.sourcePath + "/")
        }
    }
    return ContainerDeletion(id, mounts.toList(), selected.associateWith {
        Files.readAttributes(source(it).toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
    })
}

/** Only after successful removal of the container, still under the same volume lock. */
internal fun VolumeStore.deleteExclusiveSources(containers: File, plan: ContainerDeletion) {
    check(allReferences(containers).none { ref -> plan.removable.keys.any { ref.overlaps(it) } })
    for ((mount, identity) in plan.removable) {
        val current = source(mount)
        check(Files.readAttributes(current.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey() == identity)
        when (mount.sourceKind) {
            MountSource.VOLUME -> remove(mount.sourceId, containers)
            MountSource.WORKSPACE -> {
                check(mount.sourcePath != ".")
                workspace.removeCreated(mount.sourcePath)
            }
        }
    }
}
