package dev.prootdesk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DiagnosticSummaryTest {
    @Test fun countsRetainedEventsWithoutExportingFreeText() {
        val rows = listOf(LogEntry(123456789, "ERROR", LogSource.ENGINE, "secret-id", "secret-path"),
            LogEntry(123456789, "secret-level", LogSource.ENGINE, null, "secret-token"),
            LogEntry(123456789, "warn", LogSource.PULL, null, "secret-url"))
        val text = diagnosticSummary(rows, listOf(Status.RUNNING, Status.RUNNING, Status.ERROR), 34)
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("123456789"))
        val json = JSONObject(text)
        assertEquals(34, json.getInt("androidApi"))
        assertEquals(2, json.getJSONObject("containers").getInt("RUNNING"))
        val logs = json.getJSONObject("retainedLogs")
        assertEquals(2, logs.getJSONObject("ENGINE").getInt("entries"))
        assertEquals(1, logs.getJSONObject("ENGINE").getInt("errors"))
        assertEquals(1, logs.getJSONObject("PULL").getInt("warnings"))
    }

    @Test fun emptySnapshotHasExplicitZeroCounts() {
        val json = JSONObject(diagnosticSummary(emptyList(), emptyList(), 26))
        assertEquals(0, json.getJSONObject("containers").getInt("ERROR"))
        assertEquals(0, json.getJSONObject("retainedLogs").getJSONObject("CLIENT").getInt("entries"))
    }
}
