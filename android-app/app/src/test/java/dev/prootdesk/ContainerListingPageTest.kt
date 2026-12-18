package dev.prootdesk

import org.junit.Assert.*
import org.junit.Test

class ContainerListingPageTest {
    private fun entry(name: String) = ContainerFileEntry(name, "/$name", "file", 0, "0644", 0, false)
    private val first = ContainerFileListing("/", listOf(entry("a")), 2, 1, 1)
    private val last = ContainerFileListing("/", listOf(entry("b")), 2, null, 1)

    @Test fun appendsStablePagesInOrder() {
        val merged = first.appendPage(last)
        assertEquals(listOf(entry("a"), entry("b")), merged.entries)
        assertNull(merged.nextOffset)
        assertEquals(1, merged.skippedNonUtf8)
    }

    @Test fun requestsRefreshWhenDirectoryCountsChangeOrPathsOverlap() {
        for (page in listOf(last.copy(total = 3), last.copy(skippedNonUtf8 = 0), last.copy(entries = first.entries))) {
            val failure = assertThrows(BrowserFileFailure::class.java) { first.appendPage(page) }
            assertEquals(R.string.files_changed, fileErrorHint(failure))
            assertEquals(listOf(entry("a")), first.entries)
        }
    }
}
