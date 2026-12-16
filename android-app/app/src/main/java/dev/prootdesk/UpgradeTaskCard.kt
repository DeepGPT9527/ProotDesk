package dev.prootdesk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.DsIconButton
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.StepTrack
import dev.prootdesk.ui.Tag
import dev.prootdesk.ui.Tone

/** The stages Engine reports for a background upgrade, in the order they happen. */
private val upgradeStages = listOf("QUEUE" to "排队", "DOWNLOADING" to "下载镜像", "PREPARING" to "准备候选", "COPYING" to "复制备份", "SWITCHING" to "切换")

internal fun upgradeStateLabel(state: String): String = upgradeStages.firstOrNull { it.first == state }?.second ?: when (state) {
    "DONE" -> "完成"
    "FAILED" -> "失败"
    "NO_CHANGE" -> "无变化"
    "CANCELLED" -> "已取消"
    "INTERRUPTED" -> "已中断"
    else -> state
}

@Composable
fun UpgradeTaskCard(task: UpgradeTask, onLogs: () -> Unit, onSelect: (String) -> Unit, onDelete: () -> Unit) {
    val colors = Ds.colors
    var confirmDelete by remember(task.id) { mutableStateOf(false) }
    val stage = upgradeStages.indexOfFirst { it.first == task.state }
    val tone = when (task.state) {
        "FAILED" -> Tone.Danger
        "DONE", "NO_CHANGE" -> Tone.Ok
        "CANCELLED", "INTERRUPTED" -> Tone.Warn
        else -> Tone.Accent
    }
    Panel(tone = if (task.state == "FAILED") Tone.Danger else null, padding = PaddingValues(0.dp)) {
        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("后台升级 · ${task.containerId.take(8)}", Modifier.weight(1f), color = colors.text,
                    style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Tag(upgradeStateLabel(task.state), tone = tone, icon = DsIcons.CircleArrowUp)
                if (UpgradeTaskPolicy.canDelete(task.state)) {
                    DsIconButton(DsIcons.Trash2, "删除升级记录", { confirmDelete = true }, tint = colors.danger)
                }
            }
            Text(task.reference ?: "本地镜像 ${task.imageId?.take(8).orEmpty()}", color = colors.textSecondary, style = Ds.mono, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (stage >= 0) {
                StepTrack(upgradeStages.size, stage)
                Text("步骤 ${stage + 1}/${upgradeStages.size} · ${upgradeStages[stage].second}", color = colors.textSecondary, style = MaterialTheme.typography.labelSmall)
            }
            if (task.message.isNotBlank()) Text(task.message, color = if (task.state == "FAILED") colors.danger else colors.text,
                style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        Hairline()
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            DsButton("升级日志", onLogs, kind = ButtonKind.Ghost, icon = DsIcons.ScrollText, compact = true)
            DsButton("旧容器", { onSelect(task.containerId) }, kind = ButtonKind.Ghost, compact = true)
            task.candidateId?.takeIf { it != task.containerId }?.let { id -> DsButton("新候选", { onSelect(id) }, kind = ButtonKind.Ghost, compact = true) }
        }
    }
    if (confirmDelete) DsDialog(title = "删除升级记录", subtitle = task.id.take(8), onDismiss = { confirmDelete = false }, buttons = {
        DsButton("取消", { confirmDelete = false }, kind = ButtonKind.Ghost)
        DsButton("删除记录", { confirmDelete = false; onDelete() }, kind = ButtonKind.Danger, icon = DsIcons.Trash2)
    }) {
        Callout("仅删除这条升级记录。旧容器、候选、卷、备份和镜像都会保留。仍在运行或收尾的任务不能删除。")
    }
}
