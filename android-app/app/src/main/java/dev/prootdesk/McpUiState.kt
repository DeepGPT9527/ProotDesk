package dev.prootdesk

/** Stable display state for MCP UI; visible text is resolved from the current Compose context. */
internal object McpUiState {
    fun serviceLabel(running: Boolean, cleaning: Boolean): Int = when {
        running && cleaning -> R.string.mcp_service_running_paused
        running -> R.string.mcp_service_running
        cleaning -> R.string.mcp_service_stopped_cleaning
        else -> R.string.mcp_service_stopped
    }

    fun savedServiceLabel(autoStartOnOpen: Boolean): Int =
        if (autoStartOnOpen) R.string.mcp_saved_start_on_open else R.string.mcp_saved_no_start

    fun permissionLabel(permission: McpPermission): Int = when (permission) {
        McpPermission.OFF -> R.string.mcp_permission_off
        McpPermission.READ_ONLY -> R.string.mcp_permission_read_only
        McpPermission.READ_WRITE -> R.string.mcp_permission_read_write
    }

    fun available(settings: McpLocalSettings, tool: McpTool, running: Boolean, cleaning: Boolean): Boolean =
        running && !cleaning && settings.authMode != McpAuthMode.REVOKED && settings.permits(tool.feature, tool.operation)

    fun toolStatus(settings: McpLocalSettings, tool: McpTool, running: Boolean, cleaning: Boolean): Int = when {
        (settings.permissions[tool.feature] ?: McpPermission.OFF) == McpPermission.OFF -> R.string.mcp_tool_status_ungranted
        !settings.permits(tool.feature, tool.operation) -> R.string.mcp_tool_status_read_only_write
        settings.authMode == McpAuthMode.REVOKED -> R.string.mcp_tool_status_revoked
        !running -> R.string.mcp_tool_status_stopped
        cleaning -> R.string.mcp_tool_status_cleaning
        else -> R.string.mcp_tool_status_effective
    }

    /** Immediate filter over tool name, localized description and localized group label. */
    fun toolMatches(tool: McpTool, group: String, localizedDescription: String, query: String): Boolean {
        val needle = query.trim()
        if (needle.isEmpty()) return true
        return listOf(tool.name, group, localizedDescription).any { it.contains(needle, ignoreCase = true) }
    }
}
