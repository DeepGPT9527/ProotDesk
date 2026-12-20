package dev.prootdesk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class DiagnosticSnapshotTest {
    private val crash = UiCrash.capture(IllegalStateException("PRIVATE command").apply {
        stackTrace = arrayOf(StackTraceElement("dev.prootdesk.Engine", "PRIVATE_METHOD", "/PRIVATE/path", 442))
    })
    private fun row(at: Long, source: LogSource = LogSource.CLIENT, level: String = "ERROR", message: String = "PRIVATE") =
        LogEntry(at, level, source, "PRIVATE_CONTAINER", message)

    @Test fun detailsRequireSeparateOptInAndContainNoFreeText() {
        val rows = listOf(
            row(123456789, message = "MCP listener failed authorization=PRIVATE"),
            row(123456780, LogSource.ENGINE, "wArN", "/PRIVATE/filename"),
            row(123456781, LogSource.PULL, "PRIVATE_LEVEL", "https://PRIVATE@example.invalid"),
            row(123456782, message = "UI crash PRIVATE forged text"),
            row(123456783, message = "容器文件操作失败：PRIVATE"),
            row(123456784, message = "PRIVATE arbitrary command")
        )
        val snapshot = DiagnosticSnapshot(rows, emptyList(), 34, rows, crash)
        assertEquals(5, snapshot.eventCount)
        val base = JSONObject(snapshot.report(false, false))
        assertFalse(base.has("visibleIssues"))
        assertFalse(base.has("lastUiCrash"))
        assertFalse(JSONObject(snapshot.report(true, false)).has("lastUiCrash"))
        assertFalse(JSONObject(snapshot.report(false, true)).has("visibleIssues"))

        val text = snapshot.report(true, true)
        assertFalse(text.contains("PRIVATE"))
        assertFalse(text.contains("12345678"))
        val json = JSONObject(text)
        val events = json.getJSONArray("visibleIssues")
        assertEquals(5, events.length())
        assertEquals("WARN", events.getJSONObject(0).getString("level"))
        assertEquals("RUNTIME", events.getJSONObject(0).getString("area"))
        assertEquals("UI_CRASH", events.getJSONObject(1).getString("area"))
        assertEquals("FILES", events.getJSONObject(2).getString("area"))
        assertEquals("APP", events.getJSONObject(3).getString("area"))
        assertEquals("MCP", events.getJSONObject(4).getString("area"))
        val failure = json.getJSONObject("lastUiCrash")
        assertEquals("IllegalStateException", failure.getString("type"))
        assertEquals("Engine", failure.getString("component"))
        assertEquals(442, failure.getInt("line"))
    }

    @Test fun currentResultsAndLiveTotalsUseIndependentFrozenSnapshots() {
        val entries = mutableListOf(row(1000, level = "INFO"), row(2000, level = "INFO"))
        val visible = (1L..40L).map { row(it, if (it <= 10) LogSource.ENGINE else LogSource.PULL) }
            .reversed().toMutableList()
        val snapshot = DiagnosticSnapshot(entries, listOf(Status.RUNNING), 34, visible, null)
        val preview = snapshot.report(true, true)
        entries.clear()
        visible.clear()
        assertEquals(preview, snapshot.report(true, true))
        val json = JSONObject(preview)
        val events = json.getJSONArray("visibleIssues")
        assertEquals(30, events.length())
        assertTrue((0 until events.length()).all { events.getJSONObject(it).getString("source") == "PULL" })
        assertEquals(2, json.getJSONObject("retainedLogs").getJSONObject("CLIENT").getInt("entries"))
        assertFalse(json.has("lastUiCrash"))
    }

    @Test fun emptyFilterDoesNotFallBackToOtherIssues() {
        val snapshot = DiagnosticSnapshot(listOf(row(1)), emptyList(), 28, emptyList(), null)
        val json = JSONObject(snapshot.report(true, true))
        assertFalse(json.has("visibleIssues"))
        assertEquals(1, json.getJSONObject("retainedLogs").getJSONObject("CLIENT").getInt("errors"))
    }

    @Test fun savesExactlyThePreviewAndClosesEvenWhenTheProviderFails() {
        val preview = DiagnosticSnapshot(emptyList(), emptyList(), 28, listOf(row(1)), crash).report(true, true)
        val buffer = ByteArrayOutputStream()
        writeDiagnosticDocument(preview) { buffer }
        assertArrayEquals(preview.toByteArray(Charsets.UTF_8), buffer.toByteArray())

        var closed = false
        val provider = object : OutputStream() {
            override fun write(b: Int) = throw IOException("storage full")
            override fun close() { closed = true }
        }
        assertThrows(IOException::class.java) { writeDiagnosticDocument(preview) { provider } }
        assertTrue(closed)
        assertThrows(IllegalStateException::class.java) { writeDiagnosticDocument(preview) { null } }
        assertThrows(SecurityException::class.java) { writeDiagnosticDocument(preview) { throw SecurityException() } }
    }
}
