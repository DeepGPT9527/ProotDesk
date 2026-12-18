package dev.prootdesk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Display state is derived from the real listener and existing policy, never just saved enablement. */
class McpUiStateTest {
    private fun tool(operation: McpOperation) = McpTool("fixture", "fixture", McpFeature.FILE_READ, operation, JSONObject()) { Unit }
    private fun settings(permission: McpPermission, autoStartOnOpen: Boolean = false, auth: McpAuthMode = McpAuthMode.NONE) =
        McpLocalSettings(permissions = mapOf(McpFeature.FILE_READ to permission), autoStartOnOpen = autoStartOnOpen, authMode = auth)

    @Test fun clipboardEndpointIsACompleteLocalUrlWithoutCredentials() {
        assertEquals("http://127.0.0.1:9108/mcp", mcpLocalEndpoint(9108))
        assertEquals("http://127.0.0.1:12345/mcp", mcpLocalEndpoint(12345))
    }

    @Test fun serviceLabelsDistinguishListenerAndCleanup() {
        assertEquals(R.string.mcp_service_stopped, McpUiState.serviceLabel(false, false))
        assertEquals(R.string.mcp_service_running, McpUiState.serviceLabel(true, false))
        assertEquals(R.string.mcp_service_stopped_cleaning, McpUiState.serviceLabel(false, true))
        assertEquals(R.string.mcp_service_running_paused, McpUiState.serviceLabel(true, true))
    }

    @Test fun savedRestoreChoiceIsExplicitlyAPreference() {
        assertEquals(R.string.mcp_saved_start_on_open, McpUiState.savedServiceLabel(true))
        assertEquals(R.string.mcp_saved_no_start, McpUiState.savedServiceLabel(false))
    }

    @Test fun savedEnablementDoesNotAssertARunningOrCallableService() {
        val s = settings(McpPermission.READ_ONLY, autoStartOnOpen = true)
        assertFalse(McpUiState.available(s, tool(McpOperation.READ), false, false))
        assertEquals(R.string.mcp_tool_status_stopped, McpUiState.toolStatus(s, tool(McpOperation.READ), false, false))
    }

    @Test fun liveStateDoesNotDependOnRememberedRestoreChoice() {
        val s = settings(McpPermission.READ_ONLY, autoStartOnOpen = false)
        assertTrue(McpUiState.available(s, tool(McpOperation.READ), true, false))
        assertEquals(R.string.mcp_tool_status_effective, McpUiState.toolStatus(s, tool(McpOperation.READ), true, false))
    }

    @Test fun serviceStopPreservesSavedReadWriteLabelButDeniesCalls() {
        val s = settings(McpPermission.READ_WRITE)
        assertEquals(R.string.mcp_permission_read_write, McpUiState.permissionLabel(s.permissions.getValue(McpFeature.FILE_READ)))
        assertFalse(McpUiState.available(s, tool(McpOperation.WRITE), false, false))
        assertEquals(R.string.mcp_tool_status_stopped, McpUiState.toolStatus(s, tool(McpOperation.WRITE), false, false))
    }

    @Test fun readOnlyWriteToolRemainsHiddenEvenWithRunningListener() {
        val s = settings(McpPermission.READ_ONLY)
        assertEquals(R.string.mcp_permission_read_only, McpUiState.permissionLabel(McpPermission.READ_ONLY))
        assertFalse(McpUiState.available(s, tool(McpOperation.WRITE), true, false))
        assertEquals(R.string.mcp_tool_status_read_only_write, McpUiState.toolStatus(s, tool(McpOperation.WRITE), true, false))
    }

    @Test fun cleaningListenerDoesNotClaimEffectivePermission() {
        val s = settings(McpPermission.READ_WRITE)
        assertFalse(McpUiState.available(s, tool(McpOperation.READ), true, true))
        assertEquals(R.string.mcp_tool_status_cleaning, McpUiState.toolStatus(s, tool(McpOperation.READ), true, true))
    }

    @Test fun revokedAccessNeverShowsEffectivePermission() {
        val s = settings(McpPermission.READ_WRITE, auth = McpAuthMode.REVOKED)
        assertFalse(McpUiState.available(s, tool(McpOperation.WRITE), true, false))
        assertEquals(R.string.mcp_tool_status_revoked, McpUiState.toolStatus(s, tool(McpOperation.WRITE), true, false))
    }

    @Test fun ungrantedToolIsDistinctFromStoppedService() {
        val s = McpLocalSettings()
        assertEquals(R.string.mcp_permission_off, McpUiState.permissionLabel(McpPermission.OFF))
        assertFalse(McpUiState.available(s, tool(McpOperation.READ), true, false))
        assertEquals(R.string.mcp_tool_status_ungranted, McpUiState.toolStatus(s, tool(McpOperation.READ), false, false))
    }

    @Test fun topBarLabelsReflectListenerTransitionCleanupAndFailure() {
        assertEquals(R.string.mcp_top_stopped, mcpTopBarLabel(false, false, null, false))
        assertEquals(R.string.mcp_top_running, mcpTopBarLabel(true, false, null, false))
        assertEquals(R.string.mcp_top_starting, mcpTopBarLabel(false, false, true, false))
        assertEquals(R.string.mcp_top_starting, mcpTopBarLabel(true, false, true, false))
        assertEquals(R.string.mcp_top_stopping, mcpTopBarLabel(true, false, false, false))
        assertEquals(R.string.mcp_top_cleaning, mcpTopBarLabel(false, true, null, false))
        assertEquals(R.string.mcp_top_paused_cleaning, mcpTopBarLabel(true, true, null, false))
        assertEquals(R.string.mcp_top_failed_stopped, mcpTopBarLabel(false, false, null, true))
        assertEquals(R.string.mcp_top_failed_running, mcpTopBarLabel(true, false, null, true))
        assertEquals(R.string.mcp_top_failed_cleaning, mcpTopBarLabel(false, true, null, true))
    }

    @Test fun permissionSegmentsMatchTheOperationsInEachRow() {
        val off = McpPermission.OFF to R.string.mcp_segment_off
        val read = McpPermission.READ_ONLY to R.string.mcp_segment_ro
        val write = McpPermission.READ_WRITE to R.string.mcp_segment_rw
        fun options(vararg operations: McpOperation) = mcpPermissionOptions(permissionRows(operations.map(::tool)).single())
        assertEquals(listOf(off, read), options(McpOperation.READ))
        assertEquals(listOf(off, write), options(McpOperation.WRITE))
        assertEquals(listOf(off, read, write), options(McpOperation.READ, McpOperation.WRITE, McpOperation.WRITE))
    }

    @Test fun searchMatchesToolNamesAndLocalizedDescriptionsOrGroups() {
        val entry = McpTool("file_read", "raw protocol text", McpFeature.FILE_READ, McpOperation.READ, JSONObject()) { Unit }
        assertTrue(McpUiState.toolMatches(entry, "容器文件", "读取指定路径", "  FiLe_REad  "))
        assertTrue(McpUiState.toolMatches(entry, "容器文件", "读取指定路径", "容器"))
        assertTrue(McpUiState.toolMatches(entry, "容器文件", "读取指定路径", "指定路径"))
        assertTrue(McpUiState.toolMatches(entry, "Container files", "Read the selected path", "SELECTED"))
        assertTrue(McpUiState.toolMatches(entry, "Container files", "Read the selected path", "CONTAINER"))
        assertFalse(McpUiState.toolMatches(entry, "容器文件", "读取指定路径", "raw protocol text"))
        assertFalse(McpUiState.toolMatches(entry, "Container files", "Read the selected path", "指定路径"))
    }

    @Test fun emptySearchRestoresAllRowsWithoutTouchingGrantsOrAvailability() {
        val rows = listOf(tool(McpOperation.READ), tool(McpOperation.WRITE))
        val s = settings(McpPermission.READ_ONLY)
        fun filtered(query: String) = rows.filter { McpUiState.toolMatches(it, "Files", it.operation.name, query) }
        assertTrue(filtered("nothing matches").isEmpty())
        assertEquals(listOf(rows.last()), filtered("write"))
        assertEquals(rows, filtered("  "))
        assertEquals(rows, filtered(""))
        assertEquals(mapOf(McpFeature.FILE_READ to McpPermission.READ_ONLY), s.permissions)
        assertEquals(1, rows.count { McpUiState.available(s, it, running = true, cleaning = false) })
    }

    @Test fun activeDisplayUsesExistingPermissionRulesInBothAuthenticationModes() {
        for (auth in listOf(McpAuthMode.NONE, McpAuthMode.TOKEN)) {
            for (permission in McpPermission.entries) {
                for (operation in McpOperation.entries) {
                    val s = settings(permission, auth = auth)
                    assertEquals(s.permits(McpFeature.FILE_READ, operation), McpUiState.available(s, tool(operation), true, false))
                    assertFalse(McpUiState.available(s, tool(operation), true, true))
                    assertFalse(McpUiState.available(s, tool(operation), false, false))
                }
            }
        }
    }
}
