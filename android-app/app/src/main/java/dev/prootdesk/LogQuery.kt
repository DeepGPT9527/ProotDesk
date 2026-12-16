package dev.prootdesk

/** Filters the in-memory structured journal before limiting the newest matches. */
object LogQuery {
    const val RETAINED_CAPACITY = 400

    enum class TimeRange { ALL, LAST_5_MINUTES, LAST_HOUR, LAST_24_HOURS, CUSTOM }
    enum class Order { OLDEST_FIRST, NEWEST_FIRST }

    data class Filter(
        val keyword: String = "",
        val source: LogSource? = null,
        val level: String? = null,
        val scope: String? = null,
        val timeRange: TimeRange = TimeRange.ALL,
        val fromEpochMillis: Long? = null,
        val toEpochMillis: Long? = null,
        val limit: Int = 100,
        val order: Order = Order.NEWEST_FIRST,
    )

    data class Result(val entries: List<LogEntry>, val matchedCount: Int, val truncated: Boolean)

    fun query(entries: List<LogEntry>, filter: Filter, nowEpochMillis: Long = System.currentTimeMillis()): Result {
        require(filter.limit > 0) { "limit must be positive" }
        val (from, to) = when (filter.timeRange) {
            TimeRange.ALL -> null to null
            TimeRange.LAST_5_MINUTES -> (nowEpochMillis - 5 * 60_000L) to nowEpochMillis
            TimeRange.LAST_HOUR -> (nowEpochMillis - 60 * 60_000L) to nowEpochMillis
            TimeRange.LAST_24_HOURS -> (nowEpochMillis - 24 * 60 * 60_000L) to nowEpochMillis
            TimeRange.CUSTOM -> {
                require(filter.fromEpochMillis != null && filter.toEpochMillis != null) { "custom range requires both epoch bounds" }
                require(filter.fromEpochMillis <= filter.toEpochMillis) { "custom range start must not exceed end" }
                filter.fromEpochMillis to filter.toEpochMillis
            }
        }
        val keyword = filter.keyword.trim()
        val matches = entries.filter { entry ->
            (filter.source == null || entry.source == filter.source) &&
                (filter.level == null || entry.level.equals(filter.level, ignoreCase = true)) &&
                (filter.scope == null || entry.scope == filter.scope) &&
                (keyword.isEmpty() || entry.message.contains(keyword, ignoreCase = true)) &&
                (from == null || entry.at >= from) && (to == null || entry.at <= to)
        }.sortedBy { it.at }
        val recent = matches.takeLast(filter.limit)
        val ordered = when (filter.order) {
            Order.OLDEST_FIRST -> recent
            Order.NEWEST_FIRST -> recent.asReversed()
        }
        return Result(ordered, matches.size, matches.size > filter.limit)
    }
}
