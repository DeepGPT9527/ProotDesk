package dev.prootdesk

/** A per-source problem can be repaired. Failure to read or trust the root must stop the scan. */
internal fun WorkspaceStore.unavailableMappings(mounts: List<VolumeMount>): List<VolumeMount> =
    mounts.filter { mount ->
        if (mount.sourceKind != MountSource.WORKSPACE) return@filter false
        try {
            existing(mount.sourcePath, mount.kind)
            false
        } catch (_: MappingSourceUnavailable) {
            true
        }
    }

/** Caller holds the container and volume locks. Repair changes a single binding, never its data. */
internal fun WorkspaceStore.repairMapping(
    mounts: List<VolumeMount>, old: VolumeMount, replacement: String?,
): List<VolumeMount> {
    require(old in mounts && old in unavailableMappings(listOf(old))) { "映射已变更或恢复，请重新核对" }
    if (replacement == null) return mounts - old
    val path = MountRules.workspacePath(replacement)
    require(path == replacement && path != old.sourcePath) { "请选择不同的有效来源" }
    existing(path, old.kind)
    return mounts.map { if (it == old) it.copy(sourcePath = path) else it }
}
