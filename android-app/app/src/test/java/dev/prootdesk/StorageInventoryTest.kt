package dev.prootdesk

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageInventoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val home get() = temp.root
    private val cache get() = File(home, "download-cache/sha256")
    private fun put(path: String, text: String) = File(home, path).apply { parentFile!!.mkdirs(); writeText(text) }

    @Test fun countsSharedFilesOnlyOnceAndDoesNotFollowLinks() {
        val data = put("containers/source/rootfs/db", "hello")
        put("images/base/rootfs/etc", "image")
        put("volumes/shared/a", "db")
        put("mapping-root/config", "mapping")
        put("download-cache/sha256/partial.part", "blob")
        put("restore-tasks/pending.json", "record")
        Files.createLink(File(home, "volumes/shared/link").toPath(), data.toPath())
        Files.createSymbolicLink(File(home, "containers/source/loop").toPath(), home.toPath())
        val report = StorageInventory.scan(home, 100L, emptyList())
        assertEquals(100L, report.availableBytes)
        assertEquals(29L, report.appBytes)
        assertEquals(listOf(5L, 5L, 2L, 7L, 4L, 6L), report.groups.map { it.bytes })
        assertFalse(report.incomplete)
        assertTrue(report.cleanup.files.isEmpty())
    }

    @Test fun cleanupKeepsPartialDownloadsLocksOtherObjectsAndAllUnfinishedLayers() {
        val tasks = PullState.values().mapIndexed { i, state ->
            val name = i.toString().repeat(64)
            put("download-cache/sha256/$name", "blob")
            PullTask("task$i", "image", state, "pull", "", listOf(LayerProgress("sha256:$name", 4, 4, "cached")))
        }
        val part = "a".repeat(64)
        val done = PullState.DONE.ordinal.toString().repeat(64)
        val retained = listOf(part, "$part.part", "$done.lock", "tmp", "c".repeat(63)).map {
            put("download-cache/sha256/$it", "keep")
        }
        val record = put("restore-tasks/pending", "pending")
        Files.createSymbolicLink(File(cache, "b".repeat(64)).toPath(), record.toPath())
        File(cache, "d".repeat(64)).mkdirs()
        val plan = StorageInventory.preview(home, tasks)
        assertEquals(listOf(done), plan.files.map { it.digest })
        assertEquals(4L, StorageInventory.clear(home, tasks, plan))
        assertFalse(File(cache, done).exists())
        assertTrue(retained.all { it.readText() == "keep" })
        assertEquals("pending", record.readText())
        assertTrue(Files.isSymbolicLink(File(cache, "b".repeat(64)).toPath()))
        assertTrue(File(cache, "d".repeat(64)).isDirectory)
    }

    @Test fun stalePreviewNeverDeletesNewFilesOrPreviouslyApprovedFiles() {
        val first = put("download-cache/sha256/" + "1".repeat(64), "old")
        val plan = StorageInventory.preview(home, emptyList())
        val second = put("download-cache/sha256/" + "2".repeat(64), "new")
        assertThrows(CacheChanged::class.java) { StorageInventory.clear(home, emptyList(), plan) }
        assertEquals("old", first.readText())
        assertEquals("new", second.readText())
    }

    @Test fun replacedCacheRootCannotRedirectCleanup() {
        val original = put("download-cache/sha256/" + "f".repeat(64), "protected")
        val plan = StorageInventory.preview(home, emptyList())
        val moved = File(home, "other")
        Files.move(cache.parentFile!!.toPath(), moved.toPath())
        Files.createSymbolicLink(cache.parentFile!!.toPath(), moved.toPath())
        assertThrows(CacheChanged::class.java) { StorageInventory.clear(home, emptyList(), plan) }
        assertEquals("protected", original.readText())
        val report = StorageInventory.scan(home, 0, emptyList())
        assertTrue(report.incomplete)
        assertTrue(report.cleanup.files.isEmpty())
    }

    @Test fun swappedParentIsRejectedEvenWhenItPointsBackToTheOriginalDirectory() {
        val original = put("download-cache/sha256/" + "a".repeat(64), "keep")
        val plan = StorageInventory.preview(home, emptyList())
        val moved = File(home, "new-location")
        assertThrows(CacheChanged::class.java) {
            StorageInventory.clear(home, emptyList(), plan, beforeIdentityCheck = {
                Files.move(cache.parentFile!!.toPath(), moved.toPath())
                Files.createSymbolicLink(cache.parentFile!!.toPath(), moved.toPath())
            })
        }
        assertEquals("keep", original.readText())
    }

    @Test fun replacedSha256DirectoryIsRejectedEvenWithTheSameHardLinkedFile() {
        val original = put("download-cache/sha256/" + "a".repeat(64), "keep")
        val plan = StorageInventory.preview(home, emptyList())
        val moved = File(home, "saved")
        assertThrows(CacheChanged::class.java) {
            StorageInventory.clear(home, emptyList(), plan, beforeIdentityCheck = {
                Files.move(cache.toPath(), moved.toPath())
                Files.createDirectory(cache.toPath())
                Files.createLink(original.toPath(), File(moved, original.name).toPath())
            })
        }
        assertEquals("keep", original.readText())
    }

    @Test fun replacingSecondFileWithSameLengthAndTimestampStopsRemainingCleanup() {
        val first = put("download-cache/sha256/" + "a".repeat(64), "first")
        val second = put("download-cache/sha256/" + "b".repeat(64), "old")
        val third = put("download-cache/sha256/" + "c".repeat(64), "untouched")
        val time = Files.getLastModifiedTime(second.toPath())
        val plan = StorageInventory.preview(home, emptyList())
        assertThrows(CacheChanged::class.java) {
            StorageInventory.clear(home, emptyList(), plan, beforeIdentityCheck = { name ->
                if (name == second.name) {
                    Files.move(second.toPath(), File(home, "old").toPath())
                    second.writeText("new")
                    Files.setLastModifiedTime(second.toPath(), time)
                }
            })
        }
        assertFalse(first.exists())
        assertEquals("new", second.readText())
        assertEquals("untouched", third.readText())
    }

    @Test fun newPartialFileAfterRecheckProtectsTheCompleteLayer() {
        val original = put("download-cache/sha256/" + "a".repeat(64), "keep")
        val plan = StorageInventory.preview(home, emptyList())
        assertThrows(CacheChanged::class.java) {
            StorageInventory.clear(home, emptyList(), plan, beforeIdentityCheck = { name ->
                put("download-cache/sha256/$name.part", "in progress")
            })
        }
        assertEquals("keep", original.readText())
    }

    @Test fun directoryHandlePreventsRedirectAfterFinalIdentityCheck() {
        val name = "f".repeat(64)
        put("download-cache/sha256/$name", "cache")
        val outside = put("external/$name", "protected")
        val plan = StorageInventory.preview(home, emptyList())
        val moved = File(home, "original-cache")
        var hookRan = false
        val result = runCatching {
            StorageInventory.clear(home, emptyList(), plan, beforeDelete = {
                hookRan = true
                Files.move(cache.toPath(), moved.toPath())
                Files.createSymbolicLink(cache.toPath(), outside.parentFile!!.toPath())
            })
        }
        if (hookRan) {
            assertTrue(result.isSuccess)
            assertEquals(5L, result.getOrThrow())
            assertFalse(File(moved, name).exists())
        } else {
            // Providers without SecureDirectoryStream must leave all cache files intact.
            assertTrue(result.isFailure)
            assertEquals("cache", File(cache, name).readText())
        }
        assertEquals("protected", outside.readText())
    }
}
