package dev.prootdesk

import org.junit.Assert.*
import org.junit.Test

class BrowserSelectionTest {
    private fun entry(name: String, kind: String = "file", size: Long = 1) =
        ContainerFileEntry(name, "/work/$name", kind, size, "0644", 100, true, "a".repeat(64))

    @Test fun togglesByPathAndLimitsSelection() {
        val first = entry("a")
        assertEquals(listOf(first), BrowserSelection.toggle(emptyList(), first))
        assertEquals(emptyList<ContainerFileEntry>(), BrowserSelection.toggle(listOf(first), first))
        val limit = (0 until BrowserSelection.MAX_ITEMS).map { entry("f$it") }
        assertNull(BrowserSelection.toggle(limit, entry("extra")))
        val removedFromFullSelection = checkNotNull(BrowserSelection.toggle(limit + entry("extra"), entry("f3")))
        assertEquals(64, removedFromFullSelection.size)
        assertFalse(removedFromFullSelection.any { it.path == "/work/f3" })
    }

    @Test fun selectingLoadedPageDeduplicatesAndRefusesOverLimit() {
        val first = (0 until 40).map { entry("f$it") }
        assertEquals(50, BrowserSelection.selectPage(first, (30 until 50).map { entry("f$it") })?.size)
        assertNull(BrowserSelection.selectPage(first, (30 until 70).map { entry("f$it") }))
    }

    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()
    private fun namespace() = ContainerNamespace(temp.newFolder().canonicalFile, emptyList())

    @Test fun oneSnapshotIncludesEverySelectedFieldWithUntrimmedNames() {
        val rows = listOf(entry("a "), entry("folder", "directory", 0))
        val request = selectionRequest(namespace(), rows, BatchAction.ARCHIVE, "/work/save.tar.gz", false)
        assertEquals("archive", request.getString("action"))
        assertFalse(request.getBoolean("recursive"))
        val item = request.getJSONArray("entries").getJSONObject(0)
        assertEquals("/work/a ", item.getString("path"))
        assertEquals("a ", item.getString("name"))
        assertEquals(100L, item.getLong("modifiedMs"))
        assertTrue(item.getBoolean("mounted"))
        assertEquals("0644", item.getString("mode"))
        assertEquals(1L, item.getLong("size"))
        assertEquals("file", item.getString("kind"))
        assertEquals("a".repeat(64), item.getString("identity"))
    }

    @Test fun missingOrMalformedIdentityCannotAuthorizeDeletion() {
        val ns = namespace()
        for (bad in listOf("", "a".repeat(63), "g".repeat(64))) {
            assertThrows(BrowserFileFailure::class.java) {
                selectionRequest(ns, listOf(entry("old").copy(identity = bad)), BatchAction.DELETE, "", true)
            }
        }
    }

    @Test fun recursiveDeleteNeedsFreshExplicitConfirmation() {
        val rows = listOf(entry("folder", "directory", 0))
        assertThrows(IllegalArgumentException::class.java) { selectionRequest(namespace(), rows, BatchAction.DELETE, "", false) }
        assertTrue(selectionRequest(namespace(), rows, BatchAction.DELETE, "", true).getBoolean("recursive"))
        assertFalse(selectionRequest(namespace(), listOf(entry("f")), BatchAction.DELETE, "", true).getBoolean("recursive"))
    }

    @Test fun rejectsMixedDirectoriesDuplicatesAndSelfCopy() {
        val a = entry("a")
        val ns = namespace()
        listOf(listOf(a, a), listOf(a, a.copy(path = "/a")), listOf(a.copy(name = "b")),
            emptyList(), (0..64).map { entry("f$it") }).forEach { rows ->
            assertThrows(IllegalArgumentException::class.java) { selectionRequest(ns, rows, BatchAction.MOVE, "/", false) }
        }
        for (target in listOf("/work/a", "/work/a/nested", "/proc", "../relative")) {
            assertThrows(IllegalArgumentException::class.java) { selectionRequest(ns, listOf(a), BatchAction.COPY, target, false) }
        }
    }
}
