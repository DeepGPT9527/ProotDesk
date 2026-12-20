package dev.prootdesk

import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream

// No timestamp, scope, raw level or message is retained in the export snapshot.
internal fun diagnosticSummary(entries: List<LogEntry>, states: List<Status>, sdk: Int): String {
    val counts = JSONObject()
    LogSource.values().forEach { source ->
        val rows = entries.filter { it.source == source }
        counts.put(source.name, JSONObject().put("entries", rows.size)
            .put("warnings", rows.count { it.level.equals("WARN", true) })
            .put("errors", rows.count { it.level.equals("ERROR", true) }))
    }
    val containers = JSONObject()
    Status.values().forEach { state -> containers.put(state.name, states.count { it == state }) }
    return JSONObject().put("appVersion", BuildConfig.VERSION_NAME).put("androidApi", sdk)
        .put("containers", containers).put("retainedLogs", counts).toString(2)
}

/** Classify known client messages using only fixed output labels. Never export any matched text. */
private fun area(entry: LogEntry): String = when (entry.source) {
    LogSource.PULL -> "IMAGE_PULL"
    LogSource.ENGINE -> "RUNTIME"
    LogSource.CLIENT -> when {
        entry.message.startsWith("UI crash ") -> "UI_CRASH"
        entry.message.startsWith("document transfer failed") -> "CONTAINER_TRANSFER"
        entry.message.startsWith("MCP ") -> "MCP"
        entry.message.startsWith("容器文件操作失败") -> "FILES"
        entry.message.startsWith("映射来源操作失败") || entry.message.startsWith("读取映射来源失败") -> "MAPPINGS"
        entry.message.startsWith("保存配置失败") || entry.message.startsWith("读取配置失败") -> "CONFIGURATION"
        entry.message.startsWith("删除数据卷失败") -> "VOLUMES"
        entry.message.startsWith("提交升级/回退失败") -> "UPGRADE"
        entry.message.startsWith("执行命令失败") -> "EXEC"
        else -> "APP"
    }
}

/** Freeze the exact report when the user opens export, before the live journal changes again. */
internal class DiagnosticSnapshot(
    entries: List<LogEntry>,
    states: List<Status>,
    sdk: Int,
    visible: List<LogEntry>,
    val crash: UiCrash?,
) {
    private val base = diagnosticSummary(entries, states, sdk)
    private val events = visible.filter { it.level.equals("WARN", true) || it.level.equals("ERROR", true) }
        .sortedBy { it.at }.takeLast(30).map {
            JSONObject().put("source", it.source.name).put("area", area(it))
                .put("level", if (it.level.equals("WARN", true)) "WARN" else "ERROR")
        }
    val eventCount get() = events.size

    fun report(includeEvents: Boolean, includeCrash: Boolean): String = JSONObject(base).apply {
        if (includeEvents && events.isNotEmpty()) put("visibleIssues", JSONArray(events))
        if (includeCrash && crash != null) put("lastUiCrash", crash.json())
    }.toString(2)
}

internal fun writeDiagnosticDocument(report: String, open: () -> OutputStream?) {
    checkNotNull(open()).use { it.write(report.toByteArray(Charsets.UTF_8)) }
}
