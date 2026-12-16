package dev.prootdesk

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsIconButton
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.ProgressLine
import dev.prootdesk.ui.Tag
import dev.prootdesk.ui.Tone

internal fun pullStateLabel(state: PullState): String = when (state) {
    PullState.RUNNING -> "拉取中"
    PullState.PAUSED -> "已暂停"
    PullState.FAILED -> "失败"
    PullState.INTERRUPTED -> "已中断"
    PullState.DONE -> "完成"
}

/** A background image pull: one bar per layer, sized by bytes when every layer size is known. */
@Composable
fun PullTaskCard(task: PullTask, onPause: () -> Unit, onResume: () -> Unit,
    onDelete: () -> Unit, onLogs: () -> Unit, actionBusy: Boolean = false) {
    val colors = Ds.colors
    val tone = when (task.state) {
        PullState.RUNNING -> Tone.Accent
        PullState.FAILED -> Tone.Danger
        PullState.PAUSED, PullState.INTERRUPTED -> Tone.Warn
        PullState.DONE -> Tone.Ok
    }
    Panel(tone = if (task.state == PullState.FAILED) Tone.Danger else null, padding = PaddingValues(0.dp)) {
        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(task.reference, Modifier.weight(1f), color = colors.text, style = Ds.monoTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Tag(pullStateLabel(task.state), tone = tone, icon = DsIcons.Download)
            }
            val completed = task.layers.count { it.state == "cached" || it.state == "complete" }
            val totalKnown = task.layers.isNotEmpty() && task.layers.all { it.size > 0 }
            if (task.layers.isEmpty()) {
                ProgressLine(task.state == PullState.RUNNING)
            } else {
                val ok = colors.ok; val danger = colors.danger; val warn = colors.warn; val accent = colors.accent
                val idle = colors.borderStrong; val track = colors.sunken
                val summary = "层 $completed/${task.layers.size}"
                Canvas(Modifier.fillMaxWidth().height(8.dp).semantics { contentDescription = "分层进度：$summary" }) {
                    val total = task.layers.sumOf { it.size.coerceAtLeast(0).toDouble() }
                    val allKnown = total > 0 && task.layers.all { it.size > 0 }
                    val corner = CornerRadius(2.dp.toPx())
                    var x = 0f
                    task.layers.forEach { layer ->
                        val width = size.width * if (allKnown) (layer.size / total).toFloat() else 1f / task.layers.size
                        val gap = minOf(2.dp.toPx(), width * 0.2f)
                        val span = (width - gap).coerceAtLeast(0f)
                        val color = when (layer.state) {
                            "cached", "complete" -> ok
                            "failed" -> danger
                            "verifying" -> warn
                            "downloading" -> accent
                            else -> idle
                        }
                        drawRoundRect(track, Offset(x, 0f), Size(span, size.height), corner)
                        val fraction = when {
                            layer.state == "cached" || layer.state == "complete" -> 1f
                            layer.size > 0 -> (layer.downloaded.toDouble() / layer.size).coerceIn(0.0, 1.0).toFloat()
                            else -> 0f
                        }
                        if (fraction > 0) drawRoundRect(color, Offset(x, 0f), Size(span * fraction, size.height), corner)
                        if (layer.state == "failed") drawRoundRect(color.copy(alpha = 0.4f), Offset(x, 0f), Size(span, size.height), corner)
                        x += width
                    }
                }
                val percent = if (totalKnown && task.totalBytes > 0) " · ${(task.downloadedBytes * 100 / task.totalBytes).coerceIn(0, 100)}%" else ""
                Text("$summary · ${displayBytes(task.downloadedBytes)} / ${if (totalKnown) displayBytes(task.totalBytes) else "大小未知"}$percent",
                    color = colors.textSecondary, style = Ds.monoSmall)
            }
            if (task.message.isNotBlank()) Text(task.message, color = if (task.state == PullState.FAILED) colors.danger else colors.text,
                style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Text("${task.stage} · ${task.imageDigest?.take(20) ?: "解析中"}", color = colors.textMuted, style = Ds.monoSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        ProgressLine(actionBusy)
        Hairline()
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            when (task.state) {
                PullState.RUNNING -> DsButton("暂停", onPause, kind = ButtonKind.Ghost, icon = DsIcons.Pause, enabled = !actionBusy, compact = true)
                PullState.PAUSED, PullState.FAILED, PullState.INTERRUPTED ->
                    DsButton("继续/重试", onResume, kind = ButtonKind.Ghost, icon = DsIcons.Play, enabled = !actionBusy, compact = true)
                PullState.DONE -> Unit
            }
            DsButton("下载日志", onLogs, kind = ButtonKind.Ghost, icon = DsIcons.ScrollText, compact = true)
            Spacer(Modifier.weight(1f))
            if (task.state != PullState.DONE) DsIconButton(DsIcons.Trash2, "删除任务", onDelete, enabled = !actionBusy, tint = colors.danger)
        }
    }
}
