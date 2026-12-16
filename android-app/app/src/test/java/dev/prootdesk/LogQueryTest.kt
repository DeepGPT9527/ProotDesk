package dev.prootdesk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogQueryTest {
    private fun row(at: Long, level: String = "INFO", source: LogSource = LogSource.ENGINE,
        scope: String? = null, message: String = "event") = LogEntry(at, level, source, scope, message)

    @Test fun filtersBeforeTakingNewestMatchesAndReportsTruncation() {
        val rows = listOf(row(1, message = "match one"), row(2, message = "other"), row(3, message = "MATCH two"), row(4, message = "match three"))
        val result = LogQuery.query(rows, LogQuery.Filter(keyword = "match", limit = 2), nowEpochMillis = 4)
        assertEquals(3, result.matchedCount)
        assertTrue(result.truncated)
        assertEquals(listOf(4L, 3L), result.entries.map { it.at })
    }

    @Test fun sourceLevelScopeAndCustomEpochBoundsAreInclusive() {
        val rows = listOf(
            row(10, "ERROR", LogSource.PULL, "c1", "low"),
            row(11, "ERROR", LogSource.PULL, "c1", "in"),
            row(12, "ERROR", LogSource.PULL, "c1", "high"),
            row(11, "WARN", LogSource.ENGINE, "c1", "wrong level"),
            row(11, "ERROR", LogSource.PULL, "c2", "wrong scope"),
        )
        val result = LogQuery.query(rows, LogQuery.Filter(source = LogSource.PULL, level = "error", scope = "c1",
            timeRange = LogQuery.TimeRange.CUSTOM, fromEpochMillis = 11, toEpochMillis = 11, order = LogQuery.Order.OLDEST_FIRST))
        assertEquals(1, result.matchedCount)
        assertEquals("in", result.entries.single().message)
        assertFalse(result.truncated)
    }

    @Test fun relativeWindowsAndBothOrdersUseTheNewestWindow() {
        val rows = listOf(row(0), row(100_000), row(200_000), row(300_000))
        val filter = LogQuery.Filter(timeRange = LogQuery.TimeRange.LAST_5_MINUTES, limit = 2)
        val newest = LogQuery.query(rows, filter, nowEpochMillis = 300_000)
        assertEquals(4, newest.matchedCount)
        assertEquals(listOf(300_000L, 200_000L), newest.entries.map { it.at })
        val oldest = LogQuery.query(rows, filter.copy(order = LogQuery.Order.OLDEST_FIRST), nowEpochMillis = 300_000)
        assertEquals(listOf(200_000L, 300_000L), oldest.entries.map { it.at })
    }

    @Test fun oneHourAndOneDayWindowsExcludeOldAndFutureRows() {
        val now = 100_000_000L
        val rows = listOf(row(now - 86_400_001), row(now - 86_400_000), row(now - 3_600_001), row(now - 3_600_000), row(now), row(now + 1))
        val hour = LogQuery.query(rows, LogQuery.Filter(timeRange = LogQuery.TimeRange.LAST_HOUR), now)
        assertEquals(listOf(now, now - 3_600_000), hour.entries.map { it.at })
        val day = LogQuery.query(rows, LogQuery.Filter(timeRange = LogQuery.TimeRange.LAST_24_HOURS), now)
        assertEquals(4, day.matchedCount)
        assertEquals(now - 86_400_000, day.entries.last().at)
    }

    @Test fun allTimeKeepsUntouchedFieldsAndSortsUnorderedInput() {
        val rows = listOf(row(3, "CUSTOM", LogSource.CLIENT, null, "literal [x]"), row(1), row(2))
        val result = LogQuery.query(rows, LogQuery.Filter(keyword = " [X] ", source = LogSource.CLIENT, level = "custom"))
        assertEquals(rows.first(), result.entries.single())
        val ascending = LogQuery.query(rows, LogQuery.Filter(limit = 2, order = LogQuery.Order.OLDEST_FIRST))
        assertEquals(listOf(2L, 3L), ascending.entries.map { it.at })
    }

    @Test fun largeRequestedLimitsDoNotInventRetainedRows() {
        val rows = (1L..400).map { row(it) }
        listOf(500, 1000).forEach { limit ->
            val result = LogQuery.query(rows, LogQuery.Filter(limit = limit))
            assertEquals(400, result.matchedCount)
            assertEquals(400, result.entries.size)
            assertFalse(result.truncated)
        }
    }

    @Test fun eachStructuredFilterRejectsIndependentMismatches() {
        val rows = listOf(row(1, "ERROR", LogSource.PULL, "c1"), row(2, "WARN", LogSource.PULL, "c1"),
            row(3, "ERROR", LogSource.ENGINE, "c1"), row(4, "ERROR", LogSource.PULL, "c2"), row(5, "ERROR", LogSource.PULL))
        val result = LogQuery.query(rows, LogQuery.Filter(source = LogSource.PULL, level = "ERROR", scope = "c1"))
        assertEquals(listOf(rows.first()), result.entries)
    }

    @Test fun noMatchesAreNotReportedAsTruncated() {
        val result = LogQuery.query(listOf(row(1)), LogQuery.Filter(keyword = "absent", limit = 1))
        assertTrue(result.entries.isEmpty())
        assertEquals(0, result.matchedCount)
        assertFalse(result.truncated)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidCustomRange() {
        LogQuery.query(emptyList(), LogQuery.Filter(timeRange = LogQuery.TimeRange.CUSTOM, fromEpochMillis = 2, toEpochMillis = 1))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMissingCustomBound() {
        LogQuery.query(emptyList(), LogQuery.Filter(timeRange = LogQuery.TimeRange.CUSTOM, fromEpochMillis = 2))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonpositiveLimit() {
        LogQuery.query(emptyList(), LogQuery.Filter(limit = 0))
    }
}
