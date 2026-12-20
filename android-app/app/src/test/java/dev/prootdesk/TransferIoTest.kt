package dev.prootdesk

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class TransferIoTest {
    @Test(timeout = 5000) fun aBlockedInputCloseDoesNotHoldTheOutputOpen() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val io = TransferIo(scope) {}
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val input = object : ByteArrayInputStream(byteArrayOf(1)) {
            override fun close() { release.await(4, TimeUnit.SECONDS) }
        }
        val output = object : ByteArrayOutputStream() {
            override fun close() { closed.countDown() }
        }
        try {
            val result = runCatching { io.copyStreams(input, output, 2) }
            assertTrue(result.isFailure)
            assertEquals(0L, closed.count)
            assertEquals(1, io.pendingCount)
            release.countDown()
            io.shutdown()
            assertTrue(io.idle)
        } finally { release.countDown(); scope.cancel() }
    }

    @Test fun preservesTheOriginalWriteFailureAndRejectsAnUnconfirmedClose() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val io = TransferIo(scope) {}
        val output = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) { throw IOException("ENOSPC") }
            override fun close() { throw IOException("close") }
        }
        try {
            val error = runCatching { io.copyStreams(byteArrayOf(1).inputStream(), output, 2) }.exceptionOrNull()
            assertEquals("ENOSPC", error?.message)
            assertEquals("close", error?.suppressed?.single()?.message)
            assertEquals(0, io.pendingCount)
        } finally { scope.cancel() }
    }
}
