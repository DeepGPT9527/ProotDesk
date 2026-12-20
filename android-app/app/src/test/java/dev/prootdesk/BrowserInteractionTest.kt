package dev.prootdesk

import java.nio.file.NoSuchFileException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BrowserInteractionTest {
    private val directory = BrowserDirectory("/app")
    private fun page(name: String, more: Boolean = false) = ContainerFileListing("/app",
        listOf(ContainerFileEntry(name, "/app/$name", "file", 0, "0644", 0, false)), 2, if (more) 1 else null)
    private val original = FileReadResult("", "old", 3, "a".repeat(64), false)

    @Test fun failedRefreshClearsStaleEntriesAndRetriesSamePathFromStart() = runBlocking {
        directory.load { _, _ -> page("before") }
        directory.refresh()
        assertNull(directory.listing)
        assertFalse(directory.load { _, _ -> throw NoSuchFileException("private") })
        assertFalse(directory.loading)
        assertEquals(R.string.files_missing, directory.failure)
        directory.refresh()
        assertTrue(directory.load { path, offset ->
            assertEquals("/app", path)
            assertEquals(0, offset)
            page("after")
        })
        assertEquals(page("after"), directory.listing)
        assertNull(directory.failure)
    }

    @Test fun failedPaginationKeepsGoodEntriesAndRetriesExactOffset() = runBlocking {
        val first = page("a", true)
        directory.load { _, _ -> first }
        assertFalse(directory.load(more = true) { _, _ -> throw SecurityException() })
        assertSame(first, directory.listing)
        assertEquals(R.string.files_denied, directory.failure)
        assertTrue(directory.load(more = true) { path, offset ->
            assertEquals("/app", path)
            assertEquals(1, offset)
            page("b")
        })
        assertNull(directory.failure)
        assertEquals(listOf("a", "b"), directory.listing?.entries?.map { it.name })
    }

    @Test fun stalePaginationFailureAndSuccessCannotReplaceRefreshedListing() = runBlocking {
        for (fail in listOf(false, true)) {
            directory.refresh()
            directory.load { _, _ -> page("before", true) }
            val gate = CompletableDeferred<Unit>()
            val old = launch(start = CoroutineStart.UNDISPATCHED) {
                assertFalse(directory.load(more = true) { _, _ ->
                    gate.await()
                    if (fail) throw SecurityException()
                    page("obsolete")
                })
            }
            assertTrue(directory.loadingMore)
            directory.refresh()
            directory.load { _, _ -> page("after") }
            gate.complete(Unit)
            old.join()
            assertNull(directory.failure)
            assertFalse(directory.loadingMore)
            assertEquals(page("after"), directory.listing)
        }
    }

    @Test fun mismatchedDirectoryAndOverlappingPagesAreNeverShown() = runBlocking {
        assertFalse(directory.load { _, _ -> page("wrong").copy(path = "/elsewhere") })
        assertNull(directory.listing)
        directory.refresh()
        directory.load { _, _ -> page("one", true) }
        assertFalse(directory.load(more = true) { _, _ -> page("one") })
        assertEquals(R.string.files_changed, directory.failure)
        assertEquals(page("one", true), directory.listing)
    }

    @Test fun readRetryRecoversAndNeverReplacesAnEditedDraft() = runBlocking {
        val draft = FileEditDraft("visit")
        draft.read { throw NoSuchFileException("private") }
        assertEquals(R.string.files_missing, draft.failure)
        draft.read { original }
        assertNull(draft.failure)
        draft.text.value = "pending"
        draft.read { error("must not reload") }
        assertSame(original, draft.original.value)
        assertNull(draft.failure)
        assertEquals("pending", draft.text.value)
    }

    @Test fun failedSaveRetainsTextAndHashUntilExplicitSuccessfulRetry() = runBlocking {
        val draft = FileEditDraft("visit")
        draft.read { original }
        draft.text.value = "new"
        val request = checkNotNull(draft.request("/app/a"))
        val writes = mutableListOf<BrowserWrite>()
        assertFalse(draft.save(request) { writes.add(it); throw browserFileFailure("SHA256 mismatch") })
        assertEquals(R.string.files_changed, draft.failure)
        assertTrue(draft.dirty())
        assertEquals("new", draft.text.value)
        assertSame(original, draft.original.value)
        assertEquals(1, writes.size)
        draft.text.value = "edited"
        assertFalse(draft.save(request) { writes.add(it) })
        val retry = checkNotNull(draft.request("/app/a"))
        assertEquals(request.copy(text = "edited"), retry)
        assertTrue(draft.save(retry) { writes.add(it) })
        assertEquals(listOf(request, retry), writes)
        assertFalse(draft.dirty())
        assertNull(draft.failure)
        assertNull(draft.original.value)
    }

    @Test fun interruptedSaveKeepsEditorAndDoesNotRetry() = runBlocking {
        val draft = FileEditDraft("visit")
        draft.read { original }
        draft.text.value = "new"
        val request = checkNotNull(draft.request("/app/a"))
        var writes = 0
        val failure = runCatching {
            draft.save(request) {
                writes++
                assertNull(draft.request("/app/a"))
                throw CancellationException()
            }
        }
        assertTrue(failure.exceptionOrNull() is CancellationException)
        assertEquals(1, writes)
        assertEquals(request, draft.request("/app/a"))
        assertEquals(R.string.files_save_interrupted, draft.failure)
    }
}
