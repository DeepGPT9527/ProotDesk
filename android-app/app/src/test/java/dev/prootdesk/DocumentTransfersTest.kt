package dev.prootdesk

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class DocumentTransfersTest {
    private suspend fun DocumentTransfers.finished() = withTimeout(2000) {
        state.first { it is DocumentTransfer.Finished } as DocumentTransfer.Finished
    }

    @Test fun resubscribesToTheSameTaskAndDeliversTheResultJustOnce() = runBlocking {
        val transfers = DocumentTransfers(this, {}, {})
        val ready = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        assertTrue(transfers.start(true) {
            it.report(ContainerTransferProgress("read", 41))
            ready.complete(Unit)
            release.await()
            "restored"
        })
        ready.await()
        val running = transfers.state.first() as DocumentTransfer.Running
        assertFalse(transfers.start(false) { error("duplicate") })
        assertSame(running, transfers.state.first())
        assertEquals(41L, running.task.progress.value.bytes)
        release.complete(Unit)
        val result = transfers.finished()
        assertEquals("restored", result.containerId)
        assertFalse(transfers.start(false) { null })
        assertTrue(transfers.consume(result))
        assertTrue(transfers.start(false) { null })
        val backup = transfers.finished()
        assertFalse(transfers.consume(result))
        assertFalse(backup.restoring)
        assertNull(backup.failureHint)
        assertTrue(transfers.consume(backup))
    }

    @Test fun cancelledBeforeDispatchClearsRunningState() = runBlocking {
        val transfers = DocumentTransfers(this, {}, {})
        transfers.start(false) { error("never invoked") }
        val running = transfers.state.value as DocumentTransfer.Running
        assertTrue(running.task.requestCancel())
        assertTrue(running.task.cancelling.value)
        assertTrue(transfers.finished().cancelled)
    }

    @Test fun cloneStartsInPackingStageAndRetainsItsKindWhenCancelled() = runBlocking {
        val transfers = DocumentTransfers(this, {}, {})
        val ready = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        assertTrue(transfers.start(restoring = true, cloned = true) {
            assertEquals("pack", it.progress.value.stage)
            ready.complete(Unit)
            release.await()
            "copy-id"
        })
        ready.await()
        val running = transfers.state.value as DocumentTransfer.Running
        assertEquals("pack", running.task.progress.value.stage)
        assertTrue(running.task.requestCancel())
        val finished = transfers.finished()
        assertTrue(finished.cancelled)
        assertTrue(finished.cloned)
    }

    @Test fun shutdownWaitsForPublicationAndNeverStartsAnotherTask() = runBlocking {
        val transfers = DocumentTransfers(this, {}, {})
        val ready = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        transfers.start(true) {
            it.setStage("publish")
            ready.complete(Unit)
            release.await()
            "new"
        }
        ready.await()
        val closing = async(start = CoroutineStart.UNDISPATCHED) { transfers.shutdown() }
        assertFalse(closing.isCompleted)
        release.complete(Unit)
        closing.await()
        val done = transfers.finished()
        assertEquals("new", done.containerId)
        transfers.consume(done)
        assertFalse(transfers.start(false) { null })
    }

    @Test fun storageFailuresHaveSafeHintsEvenWhenTheJournalIsFull() = runBlocking {
        val messages = mutableListOf<String>()
        val transfers = DocumentTransfers(this, { error("service") }, { messages += it; error("journal") })
        for ((failure, expected) in listOf(
            IOException("ENOSPC /private") to R.string.files_space,
            SecurityException("/private") to R.string.files_denied,
            RestoreNameConflict() to R.string.restore_duplicate_name,
            BackupConflict("/private") to R.string.transfer_shared,
            ArchiveSizeExceeded() to R.string.transfer_limit,
            IOException("/private") to R.string.restore_failed,
        )) {
            assertTrue(transfers.start(true) { throw failure })
            val result = transfers.finished()
            assertEquals(expected, result.failureHint)
            assertTrue(transfers.consume(result))
        }
        assertEquals(6, messages.size)
        assertTrue(messages.none { it.contains("/private") })
    }
}
