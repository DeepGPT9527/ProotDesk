package dev.prootdesk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsIconButton
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.EmptyState
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.IconTile
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.ProgressLine
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun VolumeSettings(engine: Engine, onError: (String) -> Unit) {
    val colors = Ds.colors
    val volumes by engine.volumes.collectAsStateWithLifecycle()
    val auditFailed by engine.volumeAuditFailed.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var confirmId by remember(engine) { mutableStateOf<String?>(null) }
    var deleting by remember(engine) { mutableStateOf(false) }
    Callout("卷独立于容器：删除容器默认保留数据卷。仅无配置引用的卷可删除；删除卷会永久清除其数据。")
    CreationReview(engine, onError)
    if (auditFailed) Callout("暂时无法核实卷引用，已停用删除。请检查容器配置是否完整。")
    if (volumes.isEmpty() && !auditFailed) EmptyState(DsIcons.Database, "暂无数据卷", "在创建/编辑容器时添加挂载即可创建或复用卷。")
    else if (volumes.isNotEmpty()) Panel(padding = PaddingValues(0.dp)) {
        ProgressLine(deleting)
        volumes.forEachIndexed { index, volume ->
            if (index > 0) Hairline()
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconTile(DsIcons.Database)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(if (volume.system) "系统卷 · ${volume.name}" else volume.name, color = colors.text, style = Ds.mono.copy(fontSize = Ds.monoTitle.fontSize), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(if (auditFailed || volume.references < 0) "${volume.id.take(8)} · 引用未知" else "${volume.id.take(8)} · ${volume.references} 配置引用" + if (volume.references == 0) "" else " · 仍被引用，不可删除", color = colors.textMuted, style = Ds.monoSmall)
                }
                if (!auditFailed && volume.references == 0) DsIconButton(DsIcons.Trash2, "删除未引用卷 ${volume.name}", { confirmId = volume.id }, enabled = !deleting, tint = colors.danger)
                else Icon(DsIcons.Lock, null, Modifier.padding(end = 12.dp).size(16.dp), tint = colors.textMuted)
            }
        }
    }
    Callout("引用数包含当前配置和上一份配置（prev），不是运行中的容器数。上一份配置仍引用的卷也不能删。\n移除挂载不会自动删卷；卸载应用会清除所有数据。新空卷覆盖目录时会隐藏原内容，请优先复用已有挂载。")
    confirmId?.takeUnless { auditFailed }?.let { id ->
        val current = volumes.find { it.id == id }
        ConfirmDialog(title = if (current?.system == true) "永久删除完整系统卷？" else "永久删除数据卷？", subtitle = "${current?.name ?: "数据卷已不存在"} · ${id.take(8)} · ${current?.references ?: 0} 配置引用",
            text = if (current != null && current.references == 0) "这会永久清除卷内所有文件，无法撤销。只有当前及上一份配置都未引用时才允许删除。"
            else "卷不存在或仍被当前/上一份配置引用，不能删除。",
            confirmLabel = if (deleting) "删除中…" else "永久删除", danger = true, busy = deleting,
            confirmEnabled = current != null && current.references == 0,
            onConfirm = {
                // Recheck the latest inventory; Engine audits references again under its volume lock.
                val latest = engine.volumes.value.find { it.id == id }
                if (latest == null || latest.references != 0) {
                    confirmId = null; onError("卷不存在或仍被当前/上一份配置引用，不能删除")
                } else {
                    deleting = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { engine.removeVolume(id); engine.clientEvent("已删除未引用数据卷") }
                            confirmId = null
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            withContext(Dispatchers.IO) { engine.clientEvent("删除数据卷失败：${e.javaClass.simpleName}", true) }
                            confirmId = null
                            onError("删除卷失败（${e.javaClass.simpleName}）。请确认当前及上一份配置均未引用该卷。")
                        } finally { deleting = false }
                    }
                }
            },
            onDismiss = { confirmId = null })
    }
}

@Composable
private fun CreationReview(engine: Engine, onError: (String) -> Unit) {
    val issues by engine.createRecoveryIssues.collectAsStateWithLifecycle()
    val reviews by engine.pendingReviews.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var selected by remember(engine) { mutableStateOf<CreateTask?>(null) }
    var restoring by remember(engine) { mutableStateOf(false) }
    var busy by remember(engine) { mutableStateOf(false) }
    var limit by remember(engine) { mutableStateOf(5) }
    var result by remember(engine) { mutableStateOf<String?>(null) }

    fun runReview(failure: String, action: suspend () -> String) {
        if (busy) return
        busy = true
        result = null
        scope.launch {
            try {
                result = action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onError(failure)
            } finally {
                selected = null
                busy = false
            }
        }
    }

    if (issues.isNotEmpty()) Callout("以下目录或任务需要核对。请先备份并核对原配置，勿直接删除共享卷。\n" +
        issues.take(limit).joinToString("\n") + if (issues.size > limit) "\n共 ${issues.size} 项" else "")
    DsButton("重新核对容器和卷引用", {
        runReview("核对失败。请检查应用存储是否可用，再重新核对。") {
            engine.recheckCreates()
            "核对完成，仍有 ${engine.pendingReviews.value.size} 条创建任务待处理。"
        }
    }, kind = ButtonKind.Tonal, busy = busy, enabled = !busy)
    result?.let { Callout(it, onDismiss = { result = null }) }
    if (reviews.isNotEmpty()) {
        Text("待核对的创建任务 · ${reviews.size}", color = Ds.colors.text)
        reviews.take(limit).forEach { row ->
            Panel(spacing = 6.dp) {
                Text(if (row.state == CreateTaskStore.INTERRUPTED) "创建中断" else "等待清理", color = Ds.colors.text)
                Text("任务 ${row.id}\n容器 ${row.containerId}\n镜像 ${row.imageId}\n阶段 ${row.stage}",
                    color = Ds.colors.textMuted, style = Ds.monoSmall)
                val id = row.containerId
                val staged = ".creating-$id" in issues
                val conflicted = id in issues || issues.any {
                    it.startsWith(".staging-clone-.creating-$id-") || it.startsWith(".staging-clone-$id-")
                }
                when {
                    conflicted || (staged && row.state != CreateTaskStore.INTERRUPTED) -> Text("仍有容器目录或复制残留。请先备份，核对配置后再检查。", color = Ds.colors.textMuted)
                    staged -> DsButton("核对并恢复", { restoring = true; selected = row }, enabled = !busy)
                    else -> DsButton("核对并归档", { restoring = false; selected = row },
                        kind = ButtonKind.Tonal, enabled = !busy)
                }
            }
        }
    }
    if (limit < maxOf(issues.size, reviews.size)) {
        DsButton("显示更多", { limit += 5 }, kind = ButtonKind.Ghost, enabled = !busy)
    }
    selected?.let { row ->
        ConfirmDialog(
            title = if (restoring) "恢复中断的容器？" else "归档已核对的任务？",
            subtitle = "容器 ${row.containerId}",
            text = if (restoring) "仅在暂存目录、容器配置和挂载记录完整且目标目录不存在时恢复。恢复后请检查配置再启动。"
                else "请确认已核对容器列表和日志。仅在没有对应容器或暂存目录时归档。归档只更新任务记录，不会删除数据或重试创建。",
            confirmLabel = if (restoring) "恢复容器" else "确认归档",
            busy = busy,
            confirmEnabled = row in reviews,
            onConfirm = {
                if (restoring) {
                    runReview("未能确认恢复结果。请重新核对容器列表、暂存配置和挂载记录，保留原始数据。") {
                        engine.restoreInterruptedTask(row)
                        "已恢复容器 ${row.containerId}。启动前请核对配置。"
                    }
                } else {
                    runReview("未能确认归档结果。请重新核对任务状态、容器目录和暂存文件。") {
                        engine.archiveReviewedTask(row)
                        "已归档任务 ${row.id}。"
                    }
                }
            },
            onDismiss = { selected = null }
        )
    }
}
