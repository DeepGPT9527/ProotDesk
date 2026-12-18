package dev.prootdesk

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OperationFailureTest {
    @Test fun loggingFailurePreservesSanitizedMessage() = runBlocking {
        val result = operationFailure(IOException("token=private"), "failed") {
            assertFalse(it.contains("private"))
            throw IOException("disk full")
        }
        assertEquals("token=[redacted]", result)
    }

    @Test fun cancellationIsNotReported() {
        assertThrows(CancellationException::class.java) {
            runBlocking { operationFailure(CancellationException(), "failed") { fail() } }
        }
    }

    @Test fun blankMessageUsesFallback() = runBlocking {
        assertEquals("failed", operationFailure(IOException(" "), "failed") {})
    }
}
