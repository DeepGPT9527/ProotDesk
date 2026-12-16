package dev.prootdesk

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContainerServiceNotificationTest {
    @Test fun countsDomainContainersNotTheirMainExecAndPtyProcessCount() {
        val containers = listOf(
            ContainerRecord("a", "api", "im-a", "api:latest", state = Status.RUNNING),
            ContainerRecord("b", "old", "im-b", "old:latest", state = Status.STOPPED),
            ContainerRecord("c", "starting", "im-c", "c:latest", state = Status.STARTING),
            ContainerRecord("d", "stopping", "im-d", "d:latest", state = Status.STOPPING),
        )
        val creates = listOf(
            CreateTask("t1", "c1", "i1", "QUEUED", "waiting-image-lock", "queued"),
            CreateTask("t2", "c2", "i1", "RUNNING", "clone", "copying"),
            CreateTask("t3", "c3", "i1", "CLEANUP_PENDING", "cleanup-pending", "check"),
            CreateTask("t4", "c4", "i1", "SUCCEEDED", "committed", "done"),
        )
        val summary = ContainerServiceNotification.summary(containers, emptyList(), emptyList(), McpNotificationStatus.Stopped, creates)
        assertEquals(1, summary.runningContainers)
        assertEquals(2, summary.transitioningContainers)
        assertEquals(2, summary.activeCreates)
        assertEquals(McpNotificationStatus.Stopped, summary.mcpStatus)
    }

    @Test fun pullAndUpgradeCountsUseActiveDomainStatesOnly() {
        val pulls = listOf(
            PullTask("p1", "alpine", PullState.RUNNING, "download", "正在下载"),
            PullTask("p2", "busybox", PullState.RUNNING, "extract", "正在解压"),
            PullTask("p3", "done", PullState.DONE, "complete", "完成"),
            PullTask("p4", "failed", PullState.FAILED, "error", "失败"),
        )
        val upgrades = listOf("QUEUE", "DOWNLOADING", "PREPARING", "COPYING", "SWITCHING", "DONE", "FAILED")
            .mapIndexed { i, state -> UpgradeTask("u$i", "container", state, state) }
        val mcp = McpNotificationStatus.ProcessingArchives(3)
        val summary = ContainerServiceNotification.summary(emptyList(), pulls, upgrades, mcp)
        assertEquals(2, summary.activePulls)
        assertEquals(5, summary.activeUpgrades)
        assertEquals(mcp, summary.mcpStatus)
    }

    @Test fun stopActionScopeExplainsThatEngineTasksContinueInBothLanguages() {
        // Plain JVM tests have no Android resources. Check the actual templates and action labels.
        fun expanded(locale: String): String {
            val file = File("src/main/res/$locale/notification.xml")
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("string")
            val strings = (0 until nodes.length).associate { i ->
                val node = nodes.item(i)
                node.attributes.getNamedItem("name").nodeValue to node.textContent
            }
            val stop = strings.getValue("notification_stop")
            return strings.getValue("notification_expanded").format("SUMMARY", stop).also {
                assertTrue(it.contains("SUMMARY"))
                assertTrue(it.contains(stop))
            }
        }
        val en = expanded("values")
        assertTrue(en.contains("stops container processes and sessions"))
        assertTrue(en.contains("closes the MCP listener"))
        assertTrue(en.contains("Engine image pulls, container creation and upgrades continue"))
        val zh = expanded("values-zh-rCN")
        assertTrue(zh.contains("停止容器和 MCP"))
        assertTrue(zh.contains("停止容器进程及会话、关闭 MCP 监听"))
        assertTrue(zh.contains("不会暂停 Engine 镜像拉取、容器创建或升级任务"))
    }

    @Test fun mcpListenerStateIsSeparateFromCleanupCallsAndArchiveTransfers() {
        with(ContainerServiceNotification) {
            assertEquals(McpNotificationStatus.Running, mcpStatus(true, false, 0, 0))
            assertEquals(McpNotificationStatus.RunningCleaningUp, mcpStatus(true, true, 2, 1))
            assertEquals(McpNotificationStatus.StoppedCleaningUp, mcpStatus(false, true, 2, 1))
            assertEquals(McpNotificationStatus.ProcessingRequests(2), mcpStatus(true, false, 2, 3))
            assertEquals(McpNotificationStatus.ProcessingArchives(3), mcpStatus(true, false, 0, 3))
            assertEquals(McpNotificationStatus.FinishingRequests(2), mcpStatus(false, false, 2, 3, savedEnabled = true))
            assertEquals(McpNotificationStatus.FinishingArchives(3), mcpStatus(false, false, 0, 3, savedEnabled = true))
            assertEquals(McpNotificationStatus.Stopped, mcpStatus(false, false, 0, 0))
            assertEquals(McpNotificationStatus.StoppedAutoStart, mcpStatus(false, false, 0, 0, savedEnabled = true))
        }
    }
}
