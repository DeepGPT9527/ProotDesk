package dev.prootdesk

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeControlsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun failedRequestCanRetryWithoutRecreatingAStaleChannel() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val controls = RuntimeControls(temp.root, scope)
        lateinit var control: File
        val process = controls.launch("app") { control = it; ProcessBuilder("sleep", "20").start() }
        try {
            val marker = File(control.path + ".pid")
            assertTrue(controls.supervisors(listOf(process)).isEmpty())
            marker.writeText("456")
            assertEquals(456, controls.supervisors(listOf(process))[process])
            assertTrue(control.delete())
            val request = controls.stop(process)!!
            assertTrue(runCatching { request.await() }.exceptionOrNull() is IOException)
            assertFalse(control.exists())
            control.writeText("")
            controls.stop(process)!!.await()
            assertEquals("stop\n", control.readText())
            controls.release(process)
            assertFalse(marker.exists())
            assertFalse(control.exists())
            assertNull(controls.stop(process))
        } finally {
            scope.cancel()
            process.destroyForcibly().waitFor()
        }
        Unit
    }

    @Test fun ignoresSymlinksAndInvalidPidMarkers() = runBlocking {
        val controls = RuntimeControls(temp.root, this)
        lateinit var marker: File
        val process = controls.launch("app") { marker = File(it.path + ".pid"); ProcessBuilder("sleep", "20").start() }
        try {
            for (pid in listOf("", "0", "-1", "999999999999", "1\n2", " 53")) {
                marker.writeText(pid)
                assertTrue(controls.supervisors(listOf(process)).isEmpty())
            }
            assertTrue(marker.delete())
            val other = temp.newFile().apply { writeText("32") }
            Files.createSymbolicLink(marker.toPath(), other.toPath())
            assertTrue(controls.supervisors(listOf(process)).isEmpty())
            controls.release(process)
            assertEquals("32", other.readText())
        } finally { process.destroyForcibly().waitFor() }
    }

    @Test fun unreadableLogDoesNotCloseTheGuestPipeOrRepeatedlyReport() {
        val input = ByteArray(131072).inputStream()
        var writes = 0
        var errors = 0
        drainRuntimeOutput(input, { _, _ -> writes++; throw IOException("ENOSPC") }) {
            errors++
            error("journal also full")
        }
        assertEquals(0, input.available())
        assertEquals(1, writes)
        assertEquals(1, errors)
    }
}
