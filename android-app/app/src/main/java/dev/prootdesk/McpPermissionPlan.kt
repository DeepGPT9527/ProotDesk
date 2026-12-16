package dev.prootdesk

/** One row per persisted permission. Some tools share a permission across operations. */
internal data class McpPermissionRow(val feature: McpFeature, val tools: List<McpTool>) {
    val read = tools.any { it.operation == McpOperation.READ }
    val write = tools.any { it.operation == McpOperation.WRITE }
    val destructive = tools.any { it.destructive }
    fun mode(settings: McpLocalSettings): McpPermission = when {
        write && settings.permits(feature, McpOperation.WRITE) -> McpPermission.READ_WRITE
        read && settings.permits(feature, McpOperation.READ) -> McpPermission.READ_ONLY
        else -> McpPermission.OFF
    }
    fun target(preset: McpPermission) = when {
        preset == McpPermission.READ_WRITE && write -> McpPermission.READ_WRITE
        preset != McpPermission.OFF && read -> McpPermission.READ_ONLY
        else -> McpPermission.OFF
    }
}

internal fun permissionRows(tools: List<McpTool>) = tools.groupBy { it.feature }
    .map { (feature, members) -> McpPermissionRow(feature, members) }

internal data class McpPermissionPlan(
    val expected: McpLocalSettings,
    val scope: String,
    val rows: List<McpPermissionRow>,
    val preset: McpPermission,
) {
    // Legacy grants can encode the same effective mode in more than one way.
    // Rewriting such rows would unnecessarily cancel active calls and terminals.
    val changes = rows.filter { it.mode(expected) != it.target(preset) }
        .associate { it.feature to it.target(preset) }
    private val tools = rows.flatMap { it.tools }
    private val result = expected.copy(permissions = expected.permissions + changes)
    val before = tools.count { expected.permits(it.feature, it.operation) }
    val after = tools.count { result.permits(it.feature, it.operation) }
    val writes = tools.count { it.operation == McpOperation.WRITE && result.permits(it.feature, it.operation) }
    val total = tools.size
}
