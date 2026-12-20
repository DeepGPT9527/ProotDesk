package dev.prootdesk

import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContainerTransferTaskTest {
    @Test fun countsCompressedBytesWithoutGuessingAnUnknownTotal() {
        val task = ContainerTransferTask(Job(), "pack")
        task.report(ContainerTransferProgress("pack", 8192))
        assertEquals(8192L, task.progress.value.bytes)
        assertNull(task.progress.value.stagePercent())
    }

    @Test fun switchesToSavingWithoutReusingPackBytesOrLateCallbacks() {
        val task = ContainerTransferTask(Job(), "pack")
        task.report(ContainerTransferProgress("pack", 8192))
        task.setStage("write")
        assertEquals(ContainerTransferProgress("write", 0), task.progress.value)
        task.report(ContainerTransferProgress("write", 2048, 8192))
        task.report(ContainerTransferProgress("pack", 9000))
        task.report(ContainerTransferProgress("write", 1024, 8192))
        assertEquals(25, task.progress.value.stagePercent())
    }

    @Test fun doesNotRoundUpLargeArchiveProgressBeforeAllBytesArrive() {
        val total = 10L shl 30
        assertEquals(0, ContainerTransferProgress("unpack", 0, total).stagePercent())
        assertEquals(99, ContainerTransferProgress("unpack", total - 1, total).stagePercent())
        assertEquals(100, ContainerTransferProgress("unpack", total, total).stagePercent())
    }

    @Test fun hidesPercentageWhenDocumentSizeIsInvalidOrTooSmall() {
        assertNull(ContainerTransferProgress("read", 0, 0).stagePercent())
        assertNull(ContainerTransferProgress("read", 42, -1).stagePercent())
        assertNull(ContainerTransferProgress("read", 42, 40).stagePercent())
    }

    @Test fun rejectsCancellationAndLateUnpackBytesDuringPublication() {
        val job = Job()
        val task = ContainerTransferTask(job, "unpack")
        task.report(ContainerTransferProgress("unpack", 900, 1000))
        task.setStage("publish")
        task.report(ContainerTransferProgress("unpack", 1000, 1000))
        assertEquals(ContainerTransferProgress("publish", 0), task.progress.value)
        assertFalse(task.requestCancel())
        assertTrue(job.isActive)
    }

    @Test fun cancelsActiveReadOnlyOnce() {
        val job = Job()
        val task = ContainerTransferTask(job, "read")
        assertTrue(task.requestCancel())
        assertTrue(job.isCancelled)
        assertFalse(task.requestCancel())
    }
}
