package dev.prootdesk

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class UpgradeTaskStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private fun task(state: String = "FAILED", id: String = "task") =
        UpgradeTask(id, "old", state, "fixture", imageId = "image", candidateId = "candidate")
    private fun root(home: File) = File(home, "upgrade-tasks").apply { mkdirs() }

    @Test fun removalDeletesOnlyTheTaskJsonAndPreservesAllRelatedResources() {
        val home = temp.newFolder()
        val root = root(home)
        val record = File(root, "task.json").apply { writeText("task record") }
        val keep = listOf(
            "upgrade-tasks/other.json", "upgrade-tasks/task.json.tmp",
            "containers/old/rootfs/data", "containers/candidate/rootfs/data",
            "volumes/old/data", "volumes/candidate/data", "volume-meta/old.json",
            "mapping-root/data.backup-fixture/file", "mapping-root/data/file",
            "images/image/rootfs/data", "download-cache/sha256/blob",
        ).map { path -> File(home, path).apply { parentFile!!.mkdirs(); writeText(path) } }
        UpgradeTaskStore(root).remove(task(), active = false)
        assertFalse(record.exists())
        keep.forEach { assertEquals(it.relativeTo(home).invariantSeparatorsPath, it.readText()) }
    }

    @Test fun runningAndActiveTerminalTasksNeverReachFileDeletion() {
        val root = root(temp.newFolder())
        val record = File(root, "task.json").apply { writeText("keep") }
        var attempts = 0
        val store = UpgradeTaskStore(root) { attempts++; true }
        listOf("QUEUE", "DOWNLOADING", "PREPARING", "COPYING", "SWITCHING").forEach { state ->
            assertTrue(runCatching { store.remove(task(state), active = false) }.isFailure)
        }
        listOf("DONE", "FAILED").forEach { state ->
            assertTrue(runCatching { store.remove(task(state), active = true) }.isFailure)
        }
        assertEquals(0, attempts)
        assertEquals("keep", record.readText())
    }

    @Test fun fileDeletionFailureThrowsAndKeepsTheRecordForRetry() {
        val root = root(temp.newFolder())
        val record = File(root, "task.json").apply { writeText("keep") }
        val failure = runCatching { UpgradeTaskStore(root) { false }.remove(task(), active = false) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(failure!!.message.orEmpty().contains("删除升级记录失败"))
        assertEquals("keep", record.readText())
        UpgradeTaskStore(root).remove(task(), active = false)
        assertFalse(record.exists())
    }

    @Test fun claimedDeletionWithoutRemovingTheFileCannotReportSuccess() {
        val root = root(temp.newFolder())
        val record = File(root, "task.json").apply { writeText("keep") }
        assertTrue(runCatching { UpgradeTaskStore(root) { true }.remove(task(), active = false) }.isFailure)
        assertEquals("keep", record.readText())
    }

    @Test fun alreadyAbsentFileNeedsNoDeletionAndCannotResurrectOnReload() {
        val root = root(temp.newFolder())
        var attempted = false
        UpgradeTaskStore(root) { attempted = true; false }.remove(task(), active = false)
        assertFalse(attempted)
        assertTrue(root.listFiles().orEmpty().isEmpty())
    }

    @Test fun unsafeIdsAndNonRegularRecordsAreRejectedWithoutRemovingResources() {
        val root = root(temp.newFolder())
        val outside = File(root.parentFile, "outside.json").apply { writeText("outside") }
        val store = UpgradeTaskStore(root)
        assertTrue(runCatching { store.remove(task(id = "../outside"), active = false) }.isFailure)
        val directory = File(root, "task.json").apply { mkdirs() }
        val child = File(directory, "resource").apply { writeText("keep") }
        assertTrue(runCatching { store.remove(task(), active = false) }.isFailure)
        assertEquals("outside", outside.readText())
        assertEquals("keep", child.readText())
    }

    @Test fun recordAndRootLinksAreNotFollowedOrRemoved() {
        val home = temp.newFolder()
        val root = root(home)
        val target = File(home, "outside.json").apply { writeText("keep") }
        val link = File(root, "task.json")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        assertTrue(runCatching { UpgradeTaskStore(root).remove(task(), active = false) }.isFailure)
        assertTrue(Files.isSymbolicLink(link.toPath()))
        val rootLink = File(home, "linked-tasks")
        Files.createSymbolicLink(rootLink.toPath(), root.toPath())
        assertTrue(runCatching { UpgradeTaskStore(rootLink).remove(task(), active = false) }.isFailure)
        assertEquals("keep", target.readText())
    }
}
