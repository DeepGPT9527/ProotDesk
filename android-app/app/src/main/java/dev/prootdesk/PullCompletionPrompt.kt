package dev.prootdesk

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.Hint

/** Pull task IDs are also the committed image-object IDs; a matching tag alone is insufficient. */
internal fun completedPullImage(task: PullTask, images: List<ImageRecord>): ImageRecord? =
    images.singleOrNull { task.state == PullState.DONE && it.id == task.id && it.reference == task.reference &&
        (task.imageDigest == null || it.digest == task.imageDigest) }

// Keep a selected object pinned while other pulls finish or the image inventory refreshes.
internal fun selectedCompletedImage(selectedId: String?, tasks: List<PullTask>, images: List<ImageRecord>): ImageRecord? {
    val task = tasks.firstOrNull { it.id == selectedId && it.state == PullState.DONE } ?: return null
    return completedPullImage(task, images)
}

@Composable
internal fun PullCompletionPrompt(tasks: List<PullTask>, images: List<ImageRecord>,
    onLater: () -> Unit, onDisable: () -> Unit, onCreate: (ImageRecord) -> Unit) {
    val repeated = tasks.groupingBy { it.reference }.eachCount()
    val available = tasks.mapNotNull { completedPullImage(it, images) }
    var selectedId by rememberSaveable { mutableStateOf(available.firstOrNull()?.id) }
    val selected = selectedCompletedImage(selectedId, tasks, images)
    DsDialog(title = if (tasks.size == 1) "镜像拉取完成，是否创建容器？" else "${tasks.size} 个镜像已就绪",
        onDismiss = onLater, buttons = {
            DsButton("不再提示", onDisable, kind = ButtonKind.Ghost)
            DsButton("稍后", onLater, kind = ButtonKind.Outline)
            DsButton("创建容器", { selected?.let(onCreate) }, icon = DsIcons.Plus, enabled = selected != null)
        }) {
        Hint("选择一个已就绪镜像。下一步只打开配置编辑器，不会自动创建或启动容器。")
        if (available.isEmpty()) Hint("对应镜像已被删除或列表尚未刷新，可稍后从镜像页创建。")
        else if (selected == null) Hint("请重新选择一个已就绪镜像。")
        tasks.forEach { task ->
            val image = completedPullImage(task, images)
            val label = if (repeated.getValue(task.reference) > 1) {
                "${task.reference} · ${task.id.take(8)}"
            } else task.reference
            DsButton(label, { selectedId = task.id }, Modifier.fillMaxWidth(),
                kind = if (selectedId == task.id) ButtonKind.Tonal else ButtonKind.Outline,
                icon = if (selectedId == task.id) DsIcons.Check else DsIcons.Layers, enabled = image != null)
        }
    }
}
