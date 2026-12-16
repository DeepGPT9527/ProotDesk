package dev.prootdesk

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class TerminalStoreTest {
    @Test fun inputCountersAndTimesContainMetadataOnlyAndSurviveStateAndOutputUpdates() {
        val store = TerminalStore(); store.create("s", "c"); store.update("s", "RUNNING")
        store.inputSubmitted("s", 4)
        val submitted = store.sessions.value.single()
        assertEquals(4L, submitted.inputSubmittedBytes); assertEquals(0L, submitted.inputAcceptedBytes)
        assertNotNull(submitted.lastInputAt)
        store.inputAccepted("s", 4)
        val output = "private output body"
        store.append("s", output.toByteArray())
        store.update("s", "CLOSING")
        val row = store.sessions.value.single()
        assertEquals(4L, row.inputSubmittedBytes); assertEquals(4L, row.inputAcceptedBytes)
        assertNotNull(row.lastInputAt); assertNotNull(row.lastOutputAt); assertEquals(output.toByteArray().size.toLong(), row.outputSequence)
        assertFalse(row.toString().contains(output))
    }

    @Test fun inputAcceptanceCannotExceedSubmittedBytesAndClosedSessionRejectsNewInput() {
        val store = TerminalStore(); store.create("s", "c")
        assertTrue(runCatching { store.inputAccepted("s", 1) }.isFailure)
        store.inputSubmitted("s", 2); store.inputAccepted("s", 1)
        assertTrue(runCatching { store.inputAccepted("s", 2) }.isFailure)
        store.update("s", "CLOSED", closed = true)
        assertTrue(runCatching { store.inputSubmitted("s", 1) }.isFailure)
        assertEquals(1L, store.sessions.value.single().inputAcceptedBytes)
    }

    @Test fun byteCursorSupportsPartialReadsWithoutDroppingUtf8Bytes() {
        val store = TerminalStore(20); store.create("s", "c"); store.update("s", "RUNNING")
        val bytes = "a中文z".toByteArray(); store.append("s", bytes)
        val first = store.read("s", 0, 3); val second = store.read("s", first.sequence, 20)
        assertArrayEquals(bytes, Base64.getDecoder().decode(first.dataBase64) + Base64.getDecoder().decode(second.dataBase64))
        assertEquals(bytes.size.toLong(), second.sequence); assertFalse(first.trimmed)
        assertEquals(bytes.size.toLong(), store.sessions.value.single().outputSequence)
    }
    @Test fun oversizedNativeChunkKeepsOnlyNewestRingBytesAndReportsTrimmed() {
        val store = TerminalStore(8); store.create("s", "c"); store.append("s", ByteArray(30) { it.toByte() })
        val result = store.read("s", 0, 100); assertTrue(result.trimmed); assertEquals(30L, result.sequence)
        assertArrayEquals(ByteArray(8) { (22 + it).toByte() }, Base64.getDecoder().decode(result.dataBase64))
        assertFalse(store.read("s", 30, 1).trimmed)
    }
    @Test fun wraparoundAndIncrementalReadsRetainExactlyTheLastCapacityBytes() {
        val store = TerminalStore(5); store.create("s", "c")
        store.append("s", "abcd".toByteArray()); val first = store.read("s", 0, 2)
        store.append("s", "efghi".toByteArray()); val rest = store.read("s", first.sequence, 10)
        assertTrue(rest.trimmed); assertEquals("efghi", String(Base64.getDecoder().decode(rest.dataBase64))); assertEquals(9L, rest.sequence)
    }
    @Test fun cleanupErrorCannotPretendClosedAndLateOutputAfterConfirmedCloseIsIgnored() {
        val store = TerminalStore(); store.create("s", "c"); store.update("s", "ERROR", error = "IO pending")
        assertFalse(store.read("s", 0, 1).closed)
        store.update("s", "ERROR", exitCode = 1, error = "failed", closed = true); store.append("s", byteArrayOf(1))
        assertTrue(store.read("s", 0, 1).closed); assertEquals(0L, store.sessions.value.single().outputSequence)
    }
    @Test fun activeSessionsAreNeverEvictedAndClosedHistoryIsBounded() {
        val store = TerminalStore(8, 2); store.create("a", "c"); store.create("b", "c")
        assertTrue(runCatching { store.create("c", "c") }.isFailure)
        store.update("a", "CLOSED", closed = true); store.create("c", "c")
        assertEquals(listOf("b", "c"), store.sessions.value.map { it.id }); assertTrue(runCatching { store.read("a", 0, 1) }.isFailure)
    }
    @Test fun invalidCursorsAndUnboundedReadRequestsReject() {
        val store = TerminalStore(); store.create("s", "c")
        assertTrue(runCatching { store.read("s", -1, 1) }.isFailure); assertTrue(runCatching { store.read("s", 1, 1) }.isFailure)
        assertTrue(runCatching { store.read("s", 0, 0) }.isFailure); assertTrue(runCatching { store.read("s", 0, 1048577) }.isFailure)
    }
}
