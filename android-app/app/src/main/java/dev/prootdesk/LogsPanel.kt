package dev.prootdesk

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsField
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.DsMenuItem
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.Segmented
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A selectable mono viewport that follows new output only when follow mode is enabled. */
@Composable
internal fun LogViewport(text: AnnotatedString, modifier: Modifier = Modifier, scroll: ScrollState = rememberScrollState(),
    follow: Boolean? = null, newestFirst: Boolean = false, onFollowChanged: (Boolean) -> Unit = {}) {
    val colors = Ds.colors
    var automaticFollow by remember { mutableStateOf(true) }
    val dragged by scroll.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragged) {
        if (dragged) { automaticFollow = false; onFollowChanged(false) }
    }
    LaunchedEffect(text, scroll.maxValue, follow, automaticFollow, newestFirst) {
        if (follow ?: automaticFollow) scroll.scrollTo(if (newestFirst) 0 else scroll.maxValue)
    }
    Box(modifier.fillMaxWidth().clip(Ds.cardShape).background(colors.sunken).border(1.dp, colors.border, Ds.cardShape)) {
        SelectionContainer {
            Text(text, Modifier.fillMaxWidth().verticalScroll(scroll).padding(12.dp), color = colors.text, style = Ds.mono)
        }
    }
}

@Composable
private fun LogChoice(label: String, selected: String, options: List<Pair<String, String>>, onSelected: (String) -> Unit,
    modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        DsButton("$label: $selected", { expanded = true }, Modifier.fillMaxWidth(), kind = ButtonKind.Outline, compact = true)
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (value, title) -> DsMenuItem(title, { onSelected(value); expanded = false }) }
        }
    }
}

/** One live request per panel instance. Late completions belong to the original container. */
internal class ContainerExecState(val id: String?) {
    var command by mutableStateOf("[\"/bin/sh\",\"-c\",\"uname -a\"]")
    var output by mutableStateOf("")
        private set
    var executing by mutableStateOf(false)
        private set
    private var sequence = 0L

    fun begin(): Long? {
        if (id == null || executing) return null
        executing = true
        output = ""
        return ++sequence
    }
    fun finish(request: Long, result: String) {
        if (!executing || sequence != request) return
        output = result
        executing = false
    }
}

@Composable
fun LogsPanel(engine: Engine, containers: List<ContainerRecord>, selected: String?, onSelected: (String) -> Unit,
    mode: String, onMode: (String) -> Unit, onError: (String) -> Unit, active: Boolean = true) {
    val colors = Ds.colors
    val entries by engine.logEntries.collectAsState()
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var keyword by remember { mutableStateOf("") }
    var limit by remember { mutableStateOf("200") }
    var timeRange by remember { mutableStateOf(LogQuery.TimeRange.ALL.name) }
    var queryNow by remember { mutableStateOf(System.currentTimeMillis()) }
    var level by remember { mutableStateOf("ALL") }
    var source by remember(mode) { mutableStateOf("ALL") }
    var logScope by remember { mutableStateOf("ALL") }
    var order by remember { mutableStateOf(LogQuery.Order.OLDEST_FIRST.name) }
    var customFrom by remember { mutableStateOf("") }
    var customTo by remember { mutableStateOf("") }
    var follow by remember { mutableStateOf(true) }
    var pausedEntries by remember { mutableStateOf<List<LogEntry>>(emptyList()) }
    var log by remember(mode, selected) { mutableStateOf("") }
    var pausedRaw by remember(mode, selected) { mutableStateOf("") }
    var pausedAt by remember { mutableStateOf(queryNow) }
    val setFollowing: (Boolean) -> Unit = { enabled ->
        if (!enabled && follow) { pausedEntries = entries; pausedRaw = log; pausedAt = System.currentTimeMillis(); queryNow = pausedAt }
        else if (enabled) queryNow = System.currentTimeMillis()
        follow = enabled
    }
    val availableEntries = if (follow) entries else pausedEntries
    val availableRaw = if (follow) log else pausedRaw
    val exec = remember(engine, selected) { ContainerExecState(selected) }
    val activeExec by androidx.compose.runtime.rememberUpdatedState(exec)
    var execExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(mode, timeRange) {
        while (mode != "container" && timeRange != LogQuery.TimeRange.ALL.name && timeRange != LogQuery.TimeRange.CUSTOM.name) {
            queryNow = System.currentTimeMillis()
            delay(1000)
        }
    }
    LaunchedEffect(mode, selected) {
        log = ""
        if (mode == "container" && !follow) { pausedRaw = ""; follow = true }
    }
    LaunchedEffect(mode, selected, follow, active) {
        while (active && mode == "container" && selected != null && follow) {
            log = withContext(Dispatchers.IO) { runCatching { engine.logs(selected) }.getOrElse { "读取日志失败" } }
            delay(1000)
        }
    }
    val format = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    Column(Modifier.fillMaxSize().padding(start = Ds.gutter, end = Ds.gutter, top = 4.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Segmented(listOf("engine" to "引擎/客户端", "pull" to "镜像下载", "container" to "容器"), mode, onMode)
        if (mode != "container") {
            val parsedRange = runCatching { LogQuery.TimeRange.valueOf(timeRange) }.getOrDefault(LogQuery.TimeRange.ALL)
            val customStart = customFrom.trim().toLongOrNull()
            val customEnd = customTo.trim().toLongOrNull()
            val customValid = parsedRange != LogQuery.TimeRange.CUSTOM ||
                (customStart != null && customEnd != null && customStart <= customEnd)
            val customError = if (parsedRange == LogQuery.TimeRange.CUSTOM && !customValid)
                "自定义范围须输入有效 epoch 毫秒，起始值不得晚于结束值" else null
            val modeEntries = availableEntries.filter { if (mode == "pull") it.source == LogSource.PULL else it.source != LogSource.PULL }
            val query = if (customValid) LogQuery.query(modeEntries, LogQuery.Filter(
                keyword = keyword,
                source = source.takeUnless { it == "ALL" }?.let { runCatching { LogSource.valueOf(it) }.getOrNull() },
                level = level.takeUnless { it == "ALL" },
                scope = logScope.takeUnless { it == "ALL" },
                timeRange = parsedRange,
                fromEpochMillis = customStart,
                toEpochMillis = customEnd,
                limit = limit.toIntOrNull() ?: 100,
                order = runCatching { LogQuery.Order.valueOf(order) }.getOrDefault(LogQuery.Order.NEWEST_FIRST),
            ), nowEpochMillis = if (follow) queryNow else pausedAt) else LogQuery.Result(emptyList(), 0, false)
            val rows = query.entries
            val sourceOptions = listOf("ALL" to "当前页全部来源") + (if (mode == "pull") listOf(LogSource.PULL) else listOf(LogSource.ENGINE, LogSource.CLIENT)).map { it.name to it.name }
            val scopeOptions = listOf("ALL" to "全部容器范围") + modeEntries.mapNotNull { it.scope }.distinct().sorted().map { id ->
                id to (containers.find { it.id == id }?.let { "${it.name} · ${id.take(10)}" } ?: id)
            }
            val levelOptions = listOf("ALL" to "全部级别") + (listOf("INFO", "WARN", "ERROR") + availableEntries.map { it.level }).distinct().map { it to it }
            val timeOptions = listOf(
                LogQuery.TimeRange.ALL.name to "全部时间", LogQuery.TimeRange.LAST_5_MINUTES.name to "近 5 分钟",
                LogQuery.TimeRange.LAST_HOUR.name to "近 1 小时", LogQuery.TimeRange.LAST_24_HOURS.name to "近 24 小时",
                LogQuery.TimeRange.CUSTOM.name to "自定义 epoch",
            )
            DsField(keyword, { keyword = it }, label = "搜索消息", placeholder = "关键字（不区分大小写）", singleLine = true)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DsButton(stringResource(if (level == "ERROR") R.string.logs_all_levels else R.string.logs_errors_only),
                    { level = if (level == "ERROR") "ALL" else "ERROR" },
                    kind = if (level == "ERROR") ButtonKind.Tonal else ButtonKind.Outline, compact = true)
                LogChoice("条数", limit, listOf("100" to "最近 100", "200" to "最近 200", "500" to "最近 500（内存最多 400）", "1000" to "最近 1000（内存最多 400）"), { limit = it })
                LogChoice("时间", timeOptions.first { it.first == timeRange }.second, timeOptions, { timeRange = it })
                LogChoice("级别", level.takeUnless { it == "ALL" } ?: "全部", levelOptions, { level = it })
                LogChoice("顺序", if (order == LogQuery.Order.NEWEST_FIRST.name) "新→旧" else "旧→新",
                    listOf(LogQuery.Order.NEWEST_FIRST.name to "新到旧", LogQuery.Order.OLDEST_FIRST.name to "旧到新"), { order = it })
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LogChoice("来源", source.takeUnless { it == "ALL" } ?: "全部", sourceOptions, { source = it })
                LogChoice("容器范围", logScope.takeUnless { it == "ALL" }?.take(10) ?: "全部", scopeOptions, { logScope = it })
                DsButton(if (follow) "暂停跟随" else "恢复跟随", { setFollowing(!follow) },
                    kind = if (follow) ButtonKind.Outline else ButtonKind.Tonal, icon = if (follow) DsIcons.Pause else DsIcons.Play, compact = true)
            }
            if (parsedRange == LogQuery.TimeRange.CUSTOM) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DsField(customFrom, { customFrom = it }, label = "起始 epoch 毫秒", placeholder = "含边界", mono = true, modifier = Modifier.weight(1f))
                    DsField(customTo, { customTo = it }, label = "结束 epoch 毫秒", placeholder = "含边界", mono = true, modifier = Modifier.weight(1f))
                }
                customError?.let { Hint(it) }
            }
            val queryStatus = "命中 ${query.matchedCount} 条 · 显示 ${rows.size} 条${if (query.truncated) " · 已截取最近 ${rows.size} 条" else ""} · 当前样本 ${availableEntries.size} 条，内存保留上限 ${LogQuery.RETAINED_CAPACITY} 条"
            val availableRange = if (availableEntries.isEmpty()) "无时间样本" else
                "样本时间 ${format.format(Date(availableEntries.minOf { it.at }))} 至 ${format.format(Date(availableEntries.maxOf { it.at }))}"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Hint("${if (follow) "跟随中" else "已暂停"} · 命中 ${query.matchedCount} 条 · 显示 ${rows.size} 条", Modifier.weight(1f))
                DiagnosticExport(entries, containers, rows, engine.crashRecovery.latest, onError)
                HelpButton("日志范围", "$queryStatus\n$availableRange\n查询仅覆盖内存快照。启动时最多读取 JSONL 尾部 512 KiB，暂停后固定当前样本。")
            }
            val muted = colors.textMuted; val danger = colors.danger; val warn = colors.warn; val accent = colors.accent
            val text = remember(rows, muted, danger, warn, accent, keyword, format) {
                if (rows.isEmpty()) AnnotatedString(if (customValid) "暂无命中日志" else "请修正自定义时间范围") else buildAnnotatedString {
                    rows.forEachIndexed { index, row ->
                        if (index > 0) append('\n')
                        withStyle(SpanStyle(color = muted)) { append(format.format(Date(row.at))); append(' ') }
                        val levelColor = when (row.level.uppercase(Locale.ROOT)) { "ERROR" -> danger; "WARN" -> warn; else -> muted }
                        withStyle(SpanStyle(color = levelColor, fontWeight = FontWeight.Medium)) { append(row.level); append(' ') }
                        withStyle(SpanStyle(color = accent)) { append(row.source.toString()); row.scope?.let { append(" [${it.take(8)}]") }; append(' ') }
                        appendHighlighted(row.message, keyword, colors.soft(colors.accent))
                    }
                }
            }
            LogViewport(text, Modifier.weight(1f), follow = follow, newestFirst = order == LogQuery.Order.NEWEST_FIRST.name, onFollowChanged = setFollowing)
        } else {
            Box {
                val current = containers.find { it.id == selected }
                DsButton(current?.let { "${it.name} · ${statusLabel(it.state)}" } ?: "选择容器", { menu = true }, Modifier.fillMaxWidth(),
                    kind = ButtonKind.Outline, icon = DsIcons.Box, enabled = containers.isNotEmpty())
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    containers.forEach { c -> DsMenuItem("${c.name} · ${statusLabel(c.state)}", { onSelected(c.id); menu = false }) }
                }
            }
            Hint("容器原始日志 · 不提供结构化时间或级别，未应用时间/级别筛选")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("原始输出", Modifier.weight(1f), color = colors.textSecondary, style = Ds.monoLabel)
                DsButton(if (follow) "暂停跟随" else "恢复跟随", { setFollowing(!follow) }, kind = if (follow) ButtonKind.Outline else ButtonKind.Tonal,
                    icon = if (follow) DsIcons.Pause else DsIcons.Play, compact = true)
            }
            LogViewport(AnnotatedString(if (selected == null) "请选择容器" else availableRaw), Modifier.weight(1f), follow = follow,
                onFollowChanged = setFollowing)
            DsButton(if (execExpanded) "收起非交互执行" else "展开非交互执行", { execExpanded = !execExpanded },
                kind = ButtonKind.Outline, compact = true)
            if (execExpanded) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DsField(exec.command, { exec.command = it }, label = "非交互命令 · JSON argv", modifier = Modifier.weight(1f), mono = true, singleLine = false, maxLines = 3)
                    DsButton(if (exec.executing) "执行中" else "执行", {
                        val id = exec.id ?: return@DsButton
                        val command = exec.command
                        val request = exec.begin() ?: return@DsButton
                        scope.launch {
                            var result = ""
                            try { result = engine.exec(id, parseArgv(command) ?: error("请输入命令")) }
                            catch (e: Exception) {
                                if (e is CancellationException) throw e
                                engine.clientEvent("执行命令失败：${e.javaClass.simpleName}", true)
                                if (activeExec === exec) onError(e.message ?: "执行失败")
                            } finally { exec.finish(request, result) }
                        }
                    }, Modifier.padding(bottom = 4.dp), icon = DsIcons.Play, busy = exec.executing,
                        enabled = containers.any { it.id == selected && it.state == Status.RUNNING })
                }
                Hint("命令使用 JSON 数组。无 shell 的镜像请直接填可执行程序；不支持 TTY 全屏程序，交互请用容器卡片的终端。")
                if (exec.output.isNotEmpty()) LogViewport(AnnotatedString(exec.output), Modifier.heightIn(max = 140.dp), follow = true)
            }
        }
    }
}

private fun androidx.compose.ui.text.AnnotatedString.Builder.appendHighlighted(text: String, query: String, highlight: androidx.compose.ui.graphics.Color) {
    val needle = query.trim()
    if (needle.isEmpty()) { append(text); return }
    var cursor = 0
    while (cursor < text.length) {
        val start = text.indexOf(needle, cursor, ignoreCase = true)
        if (start < 0) { append(text.substring(cursor)); break }
        append(text.substring(cursor, start))
        withStyle(SpanStyle(background = highlight, fontWeight = FontWeight.Bold)) { append(text.substring(start, start + needle.length)) }
        cursor = start + needle.length
    }
}
