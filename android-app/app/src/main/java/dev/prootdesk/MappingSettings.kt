package dev.prootdesk

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.DsField
import dev.prootdesk.ui.DsIconButton
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.LabeledValue
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.ProgressLine
import dev.prootdesk.ui.Segmented
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class MappingListing(val root: String = "", val entries: List<WorkspaceEntry> = emptyList(),
    val loading: Boolean = true, val error: String? = null)
internal data class MappingFileRequest(val path: String, val input: String, val revision: Int) : java.io.Serializable

@Composable
private fun mappingListing(engine: Engine, directory: String, revision: Int): MappingListing {
    val result by produceState(MappingListing(), engine, directory, revision) {
        value = MappingListing()
        try {
            value = withContext(Dispatchers.IO) {
                MappingListing(root = engine.mappingRootPath, entries = engine.listMappingSources(directory), loading = false)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            withContext(Dispatchers.IO) { engine.clientEvent("读取映射来源失败：${e.javaClass.simpleName}", true) }
            value = MappingListing(loading = false, error = "读取映射来源失败（${e.javaClass.simpleName}），请刷新或返回根目录")
        }
    }
    return result
}

private fun mappingParent(directory: String): String = directory.substringBeforeLast('/', "").ifBlank { "." }

/** Browses the app-managed mapping root. With [onSelected] it doubles as a typed picker. */
@Composable
private fun MappingBrowser(listing: MappingListing, directory: String, onDirectory: (String) -> Unit,
    onRefresh: () -> Unit, kind: MountKind? = null, onSelected: ((WorkspaceEntry) -> Unit)? = null) {
    val colors = Ds.colors
    Panel(padding = PaddingValues(0.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            LabeledValue("相对目录", directory, Modifier.weight(1f), maxLines = 1)
            DsIconButton(DsIcons.House, "根目录", { onDirectory(".") }, enabled = directory != ".")
            DsIconButton(DsIcons.CornerLeftUp, "上一级", { onDirectory(mappingParent(directory)) }, enabled = directory != ".")
            DsIconButton(DsIcons.RefreshCw, "刷新", onRefresh)
        }
        ProgressLine(listing.loading)
        Hairline()
        listing.error?.let { Callout(it, Modifier.padding(12.dp), tone = Tone.Danger) }
        if (!listing.loading && listing.error == null && listing.entries.isEmpty())
            Text("此目录暂无来源", Modifier.padding(14.dp), color = colors.textSecondary, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
        listing.entries.forEachIndexed { index, entry ->
            if (index > 0) Hairline()
            val directoryEntry = entry.kind == MountKind.DIRECTORY
            Row(
                Modifier.fillMaxWidth().then(if (directoryEntry) Modifier.clickable(role = Role.Button, onClickLabel = "进入目录") { onDirectory(entry.path) } else Modifier)
                    .heightIn(min = 56.dp).padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(if (directoryEntry) DsIcons.Folder else DsIcons.FileText, null, Modifier.size(20.dp), tint = if (directoryEntry) colors.accent else colors.textSecondary)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(entry.path.substringAfterLast('/'), color = colors.text, style = Ds.mono.copy(fontSize = Ds.monoTitle.fontSize), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (directoryEntry) "目录 · ${entry.path}" else "文件 · ${entry.path} · ${displayBytes(entry.bytes)}",
                        color = colors.textMuted, style = Ds.monoSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (onSelected != null && entry.kind == kind) DsButton(if (entry.kind == MountKind.FILE) "选择文件" else "选择目录", { onSelected(entry) }, kind = ButtonKind.Tonal, compact = true)
                else if (directoryEntry) Icon(DsIcons.ChevronRight, null, Modifier.padding(end = 6.dp).size(16.dp), tint = colors.textMuted)
            }
        }
        if (kind == MountKind.DIRECTORY && onSelected != null) {
            Hairline()
            DsButton("选此目录", { onSelected(WorkspaceEntry(MountRules.workspacePath(directory), MountKind.DIRECTORY, null)) }, Modifier.padding(8.dp).fillMaxWidth(),
                kind = ButtonKind.Tonal, icon = DsIcons.Check, enabled = !listing.loading && listing.error == null)
        }
    }
}

/** Both editors use typed entries: a FILE selection never silently becomes a directory. */
@Composable
internal fun MappingSourcePicker(engine: Engine, kind: MountKind, onSelected: (WorkspaceEntry) -> Unit, onDismiss: () -> Unit) {
    var directory by remember(engine, kind) { mutableStateOf(".") }
    var revision by remember(engine, kind) { mutableIntStateOf(0) }
    val listing = androidx.compose.runtime.key(directory) { mappingListing(engine, directory, revision) }
    DsDialog(title = if (kind == MountKind.FILE) "选择映射根文件" else "选择映射根目录", onDismiss = onDismiss,
        buttons = { DsButton("取消", onDismiss, kind = ButtonKind.Ghost) }) {
        Hint("仅选择应用管理的映射根来源，不接收任意宿主路径。")
        SelectionContainer { Text(listing.root, color = Ds.colors.textMuted, style = Ds.monoSmall) }
        MappingBrowser(listing, directory, { directory = it }, { revision++ }, kind, onSelected)
    }
}

/** Main passes its runner so importing continues when the Settings page is left. */
@Composable
fun MappingSettings(engine: Engine, onError: (String) -> Unit, runOperation: ((suspend () -> Unit) -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val execute: (suspend () -> Unit) -> Unit = runOperation ?: { operation -> scope.launch { operation() }; Unit }
    var directory by rememberSaveable(engine) { mutableStateOf(".") }
    var revision by remember(engine) { mutableIntStateOf(0) }
    var input by rememberSaveable(engine) { mutableStateOf("") }
    var inputRevision by rememberSaveable(engine) { mutableIntStateOf(0) }
    var kind by rememberSaveable(engine) { mutableStateOf(MountKind.DIRECTORY) }
    var working by remember(engine) { mutableStateOf(false) }
    var error by remember(engine) { mutableStateOf<String?>(null) }
    var status by remember(engine) { mutableStateOf<String?>(null) }
    var importRequest by rememberSaveable(engine) { mutableStateOf<MappingFileRequest?>(null) }
    val listing = androidx.compose.runtime.key(directory) { mappingListing(engine, directory, revision) }
    fun fail(message: String) { error = message; onError(message) }
    fun destination(): String = MountRules.workspacePath(input).also { require(it != ".") { "请为新来源指定非根目录的相对路径" } }
    fun perform(operation: suspend () -> Unit, request: MappingFileRequest, success: String) {
        if (working) return
        working = true; error = null; status = null
        execute {
            try {
                withContext(Dispatchers.IO) { operation() }
                if (inputRevision == request.revision && input == request.input) input = ""
                revision++; status = success
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                withContext(Dispatchers.IO) { engine.clientEvent("映射来源操作失败：${e.javaClass.simpleName}", true) }
                fail("映射来源操作失败（${e.javaClass.simpleName}）。请确认路径相对映射根、来源类型正确且没有同名来源；已有文件不会覆盖。")
            } finally { working = false }
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val request = importRequest
        importRequest = null
        if (uri == null) return@rememberLauncherForActivityResult
        if (request == null || working) fail(context.getString(R.string.ui_target_unavailable))
        else perform({ engine.importMappingFile(uri, request.path) }, request, "文件已导入映射根")
    }
    Callout("应用私有映射根可供多个容器共享。这里只创建或导入来源，不提供删除，避免误删容器数据。移除挂载会保留来源。删除容器时可勾选清理独占来源。卸载应用会清除全部。")
    Panel(spacing = 6.dp) {
        PanelHeading("映射根位置")
        SelectionContainer { Text(listing.root.ifBlank { "读取中…" }, color = Ds.colors.textSecondary, style = Ds.monoSmall) }
    }
    MappingBrowser(listing, directory, { directory = it }, { revision++ })
    Panel(spacing = 10.dp) {
        PanelHeading("新建来源")
        DsField(input, { if (it != input) { inputRevision++; input = it } }, label = "相对路径 · 如 data 或 config/app.conf", enabled = !working, mono = true,
            helper = "路径始终相对映射根，不是手机文件路径；禁止绝对路径和 ..。来源已存在时不会覆盖。")
        Segmented(listOf(MountKind.DIRECTORY to "目录", MountKind.FILE to "空文件"), kind, { kind = it }, enabled = !working)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsButton(if (kind == MountKind.FILE) "建空文件" else "建目录", {
                try {
                    val request = MappingFileRequest(destination(), input, inputRevision)
                    val selectedKind = kind
                    perform({ engine.createMappingSource(request.path, selectedKind) }, request,
                        if (selectedKind == MountKind.FILE) "空文件已创建" else "目录已创建")
                } catch (e: IllegalArgumentException) { fail(e.message ?: "来源路径无效") }
            }, Modifier.weight(1f), icon = if (kind == MountKind.FILE) DsIcons.FilePlus else DsIcons.FolderPlus, enabled = !working && input.isNotBlank())
            DsButton("导入文件", {
                try {
                    importRequest = MappingFileRequest(destination(), input, inputRevision)
                    importer.launch(arrayOf("*/*"))
                } catch (e: Exception) {
                    importRequest = null
                    if (e is CancellationException) throw e
                    fail(if (e is IllegalArgumentException) e.message ?: "来源路径无效" else "无法打开系统文件选择器（${e.javaClass.simpleName}）")
                }
            }, Modifier.weight(1f), kind = ButtonKind.Outline, icon = DsIcons.Import, enabled = !working && input.isNotBlank())
        }
        ProgressLine(working)
        Hint("导入通过系统文件选择器（SAF）复制为单个文件，不请求存储权限，不把文件当目录。导入较大文件时可继续使用其他页面。")
        status?.let { Callout(it, tone = Tone.Ok) }
        error?.let { Callout(it, tone = Tone.Danger) }
    }
}
