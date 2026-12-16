package dev.prootdesk

import org.junit.Assert.*
import org.junit.Test

class UpgradeTaskPolicyTest {
    @Test fun onlyDoneAndFailedWithoutAnActiveRunAreDeletable() {
        listOf("DONE", "FAILED").forEach { state ->
            assertTrue(state, UpgradeTaskPolicy.canDelete(state, active = false))
            assertFalse(state, UpgradeTaskPolicy.canDelete(state, active = true))
        }
        listOf("QUEUE", "DOWNLOADING", "PREPARING", "COPYING", "SWITCHING", "NO_CHANGE", "CANCELLED", "INTERRUPTED", "", "unknown").forEach { state ->
            assertFalse(state, UpgradeTaskPolicy.canDelete(state, active = false))
            assertFalse(state, UpgradeTaskPolicy.canDelete(state, active = true))
        }
    }

    @Test fun activeTerminalRunIsRejectedWithAnActionableReason() {
        listOf("DONE", "FAILED").forEach { state ->
            val error = runCatching { UpgradeTaskPolicy.requireDeletable(UpgradeTask("task", "old", state, ""), active = true) }.exceptionOrNull()
            assertNotNull(error)
            assertTrue(error!!.message.orEmpty().contains("收尾"))
        }
    }
}
