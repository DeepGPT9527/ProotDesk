package dev.prootdesk

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.CheckRow
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.DsField
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.DsMenuItem
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.LabeledValue
import dev.prootdesk.ui.Segmented
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun suggestedUpgradeReference(reference: String): String {
    val base = reference.substringBefore('@')
    val colon = base.lastIndexOf(':'); val slash = base.lastIndexOf('/')
    return (if (colon > slash) base.substring(0, colon) else base) + ":latest"
}

@Composable fun UpgradeDialog(engine: Engine, container: ContainerRecord, rollback: Boolean,
    onDismiss: () -> Unit, onFinished: (String, Boolean) -> Unit) {
    val containers by engine.containers.collectAsStateWithLifecycle()
    val images by engine.images.collectAsStateWithLifecycle()
    val current = containers.find { it.id == container.id }
    val old = containers.find { it.id == container.upgradeFromId }
    val system = current?.mounts?.any { it.target == "/" } == true
    var acknowledged by remember(container.id, rollback, current?.mounts) { mutableStateOf(false) }
    var local by remember(container.id, rollback) { mutableStateOf(false) }
    var reference by remember(container.id, rollback) { mutableStateOf(suggestedUpgradeReference(container.image)) }
    var imageId by remember(container.id, rollback) { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    DsDialog(title = if (rollback) "确认回退" else "选择镜像并备份升级", subtitle = container.name, onDismiss = onDismiss,
        dismissible = !busy, progress = busy, buttons = {
            DsButton("取消", onDismiss, kind = ButtonKind.Ghost, enabled = !busy)
            DsButton(if (rollback) "停止候选并回退" else if (system) "保留旧卷并升级" else "提交后台升级", {
                scope.launch {
                    busy = true; error = null
                    try {
                        if (rollback) {
                            val restored = engine.rollbackUpgrade(container.id)
                            onFinished(restored, false)
                        } else {
                            require(!local || imageId != null) { "请选择本地镜像" }
                            require(local || reference.isNotBlank()) { "请输入镜像引用" }
                            withContext(Dispatchers.IO) { engine.enqueueUpgrade(container.id, true, if (local) null else reference.trim(), if (local) imageId else null) }
                            // enqueue returns before download/copy. Removing this dialog must not cancel Engine's job.
                            onFinished(container.id, false)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = operationFailure(e, "提交升级/回退失败") { engine.clientEvent(it, true) } }
                    finally { busy = false }
                }
            }, kind = if (rollback) ButtonKind.Danger else ButtonKind.Primary,
                enabled = acknowledged && !busy && current != null && (!rollback || old != null))
        }) {
        if (rollback) {
            Hint("将停止当前候选并启动旧容器及其当前备份数据，不合并新容器期间写入。旧0.2升级记录可能仍共享卷，请先确认备份。")
            LabeledValue("旧容器", old?.name ?: "已不存在")
        } else {
            Segmented(listOf(false to "镜像引用", true to "本地镜像"), local, { if (!busy) local = it }, enabled = !busy)
            if (!local) DsField(reference, { reference = it }, label = "镜像引用", helper = "可填 latest / beta / 二开版本", enabled = !busy, mono = true)
            else Box {
                DsButton(images.find { it.id == imageId }?.reference ?: "选择已拉取或导入的镜像", { menu = true }, Modifier.fillMaxWidth(),
                    kind = ButtonKind.Outline, icon = DsIcons.Layers, enabled = !busy)
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    images.forEach { image -> DsMenuItem("${image.reference} · ${image.digest.take(15)}", { imageId = image.id; menu = false }) }
                }
            }
            Hint("任务在后台执行，提交后可继续操作其它卡片。默认 latest 只是建议，可更换任何有效引用或本地镜像。")
            if (system) {
                Callout("检测到根目录 / 挂载了系统卷。升级或更换镜像时，原系统卷随旧容器保留，新容器从新镜像创建系统卷。手动安装的软件和系统修改不会迁移，其他挂载数据将单独复制。", tone = Tone.Warn)
                val transfers = rememberContainerTransfers(engine, containers, onError = { error = it }, onRestored = {})
                val stopped = current?.state == Status.STOPPED || current?.state == Status.ERROR
                DsButton(if (stopped) "先备份容器和数据" else "停机后可先备份", {
                    current?.let { transfers.backup(it) }
                }, kind = ButtonKind.Outline, icon = DsIcons.Database, enabled = stopped && !busy)
            } else {
                Hint("镜像准备好后停止旧容器，旧容器/卷加备份后缀；复制本地挂载数据，再用原名部署新容器。原来停止则不自动启动。")
            }
            LabeledValue("当前挂载", current?.mounts?.joinToString { it.target }?.ifBlank { "无；请先配置实际数据目录" } ?: "容器已不存在", maxLines = 4)
        }
        if (!system) Callout("备份仅覆盖配置的本地数据来源。rootfs手工修改、未挂载数据及外部服务不自动迁移/恢复；复制期间共享来源可能使操作被拒绝。", tone = Tone.Warn)
        CheckRow(if (system && !rollback) "我了解升级后将启用全新的系统卷" else "我了解备份范围和新旧数据不会自动合并",
            acknowledged, { if (!busy) acknowledged = it }, enabled = !busy)
        error?.let { Callout(it, tone = Tone.Danger) }
    }
}
