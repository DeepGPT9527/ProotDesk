package dev.prootdesk

/** Notification counts are derived from user-visible domain records, never process counts. */
internal data class ContainerServiceActivitySummary(
    val runningContainers: Int,
    val transitioningContainers: Int,
    val activeCreates: Int,
    val activePulls: Int,
    val activeUpgrades: Int,
    val mcpStatus: McpNotificationStatus,
)

internal sealed interface McpNotificationStatus {
    data object Running : McpNotificationStatus
    data object RunningCleaningUp : McpNotificationStatus
    data object StoppedCleaningUp : McpNotificationStatus
    data class ProcessingRequests(val count: Int) : McpNotificationStatus
    data class ProcessingArchives(val count: Int) : McpNotificationStatus
    data class FinishingRequests(val count: Int) : McpNotificationStatus
    data class FinishingArchives(val count: Int) : McpNotificationStatus
    data object StoppedAutoStart : McpNotificationStatus
    data object Stopped : McpNotificationStatus
}

internal object ContainerServiceNotification {
    private val activeUpgradeStates = setOf("QUEUE", "DOWNLOADING", "PREPARING", "COPYING", "SWITCHING")

    fun summary(
        containers: List<ContainerRecord>, pulls: List<PullTask>, upgrades: List<UpgradeTask>,
        mcpStatus: McpNotificationStatus, creates: List<CreateTask> = emptyList(),
    ) = ContainerServiceActivitySummary(
        runningContainers = containers.count { it.state == Status.RUNNING },
        transitioningContainers = containers.count { it.state == Status.STARTING || it.state == Status.STOPPING },
        activeCreates = creates.count { it.state in setOf("QUEUED", "RUNNING", "CANCELLING") },
        activePulls = pulls.count { it.state == PullState.RUNNING },
        activeUpgrades = upgrades.count { it.state in activeUpgradeStates },
        mcpStatus = mcpStatus,
    )

    fun mcpStatus(running: Boolean, cleaning: Boolean, activeCalls: Int, activeTransfers: Int,
        savedEnabled: Boolean = false): McpNotificationStatus = when {
        cleaning && running -> McpNotificationStatus.RunningCleaningUp
        cleaning -> McpNotificationStatus.StoppedCleaningUp
        running && activeCalls > 0 -> McpNotificationStatus.ProcessingRequests(activeCalls)
        running && activeTransfers > 0 -> McpNotificationStatus.ProcessingArchives(activeTransfers)
        running -> McpNotificationStatus.Running
        activeCalls > 0 -> McpNotificationStatus.FinishingRequests(activeCalls)
        activeTransfers > 0 -> McpNotificationStatus.FinishingArchives(activeTransfers)
        savedEnabled -> McpNotificationStatus.StoppedAutoStart
        else -> McpNotificationStatus.Stopped
    }
}
