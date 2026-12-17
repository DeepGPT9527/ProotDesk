package dev.prootdesk

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.CheckRow
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.DsField
import dev.prootdesk.ui.DsIconButton
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.DsMenuItem
import dev.prootdesk.ui.EmptyState
import dev.prootdesk.ui.FullScreenPage
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.Segmented
import dev.prootdesk.ui.Tag
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object ContainerFileUiInput {
    fun path(raw: String, base: String = "/"): String {
        val input = raw.trim()
        require(input.isNotEmpty() && !input.contains('\u0000') && !input.contains('\\')) { "请输入有效的容器内逻辑路径" }
        require(input.split('/').none { it == ".." }) { "逻辑路径不能包含 ..，返回上级请使用按钮" }
        val absolute = if (input.startsWith('/')) input else "${base.trimEnd('/')}/$input"
        return "/" + absolute.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
    }
    fun parent(path: String): String = path.substringBeforeLast('/', "").ifBlank { "/" }
}
internal data class BrowserImport(val path: String, val overwrite: Boolean) : java.io.Serializable
internal class FileEditDraft(val session: String) {
    val original = mutableStateOf<FileReadResult?>(null)
    val text = mutableStateOf("")
    fun dirty() = original.value?.let { !it.truncated && it.text != null && it.text != text.value } == true
}
private data class BrowserWrite(val path: String, val bytes: ByteArray, val hash: String)

/** All guest paths and mutations go through Engine; never resolves a host File in the UI. */
@Composable
fun ContainerFileBrowser(engine: Engine, container: ContainerRecord, onDismiss: () -> Unit, onError: (String) -> Unit,
    runOperation: ((suspend () -> Unit) -> Unit)? = null, initialDirectory: String = "/",
    onDirectoryOpened: (String) -> Unit = {}) {
    val context = LocalContext.current
    val drafts = rememberUiDrafts()
    val scope = rememberCoroutineScope()
    val execute: (suspend () -> Unit) -> Unit = runOperation ?: { op -> scope.launch { op() }; Unit }
    var directory by rememberSaveable(container.id) { mutableStateOf(runCatching { ContainerFileUiInput.path(initialDirectory) }.getOrDefault("/")) }
    var address by remember(container.id) { mutableStateOf(directory) }
    var listing by remember(container.id, directory) { mutableStateOf<ContainerFileListing?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var loadingMore by remember(container.id, directory) { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var newPath by remember { mutableStateOf("") }
    var newDirectory by remember { mutableStateOf(false) }
    var overwriteImport by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var jumping by remember { mutableStateOf(false) }
    var rowMenu by remember { mutableStateOf<String?>(null) }
    var pendingImport by rememberSaveable(container.id) { mutableStateOf<BrowserImport?>(null) }
    var pickedUri by rememberSaveable(container.id) { mutableStateOf<Uri?>(null) }
    var exportPath by rememberSaveable(container.id) { mutableStateOf<String?>(null) }
    var selectedFile by rememberSaveable(container.id) { mutableStateOf<String?>(null) }
    var readLoading by remember { mutableStateOf(false) }
    var readRevision by remember { mutableIntStateOf(0) }
    val session = rememberSaveable(container.id, selectedFile) { java.util.UUID.randomUUID().toString() }
    val draft = remember(session) {
        drafts.file?.takeIf { it.session == session } ?: FileEditDraft(session).also { drafts.file = it }
    }
    var wasEditing by rememberSaveable(session) { mutableStateOf(false) }
    var readResult by draft.original
    var fileText by draft.text
    var discard by remember { mutableStateOf(false) }
    var pendingWrite by remember { mutableStateOf<BrowserWrite?>(null) }
    var deleting by remember { mutableStateOf<ContainerFileEntry?>(null) }
    var recursiveDelete by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<ContainerFileEntry?>(null) }
    var renameTarget by remember { mutableStateOf("") }
    fun invalid(e: IllegalArgumentException) { error = context.getString(fileErrorHint(e)) }
    fun navigate(path: String) {
        try {
            val next = ContainerFileUiInput.path(path)
            if (next != directory) { listing = null; rowMenu = null }
            directory = next; address = directory; selectedFile = null; error = null
        }
        catch (e: IllegalArgumentException) { invalid(e) }
    }
    fun perform(operation: suspend () -> Unit, onSuccess: () -> Unit = {}) {
        if (working) return
        working = true; error = null
        execute {
            try { withContext(Dispatchers.IO) { operation() }; revision++; onSuccess() }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                withContext(Dispatchers.IO) { engine.clientEvent("容器文件操作失败：${e.javaClass.simpleName}", true) }
                val message = context.getString(fileErrorHint(e))
                error = message; onError(message)
            } finally { working = false }
        }
    }
    LaunchedEffect(engine, container.id, directory, revision) {
        loading = true
        try {
            listing = withContext(Dispatchers.IO) { engine.listContainerFiles(container.id, directory, 0, 100) }
            onDirectoryOpened(directory)
        }
        catch (e: Exception) { if (e is CancellationException) throw e; error = context.getString(fileErrorHint(e)); listing = null }
        finally { loading = false }
    }
    LaunchedEffect(engine, selectedFile, readRevision) {
        val path = selectedFile ?: return@LaunchedEffect
        if (readResult != null) return@LaunchedEffect
        if (wasEditing) error = context.getString(R.string.ui_draft_lost)
        readLoading = true
        try {
            val result = withContext(Dispatchers.IO) { engine.readContainerFile(container.id, path, 262144) }
            readResult = result; fileText = result.text.orEmpty(); wasEditing = true
        } catch (e: Exception) { if (e is CancellationException) throw e; error = context.getString(fileErrorHint(e)) }
        finally { readLoading = false }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        when {
            uri == null -> pendingImport = null
            pendingImport == null || working -> {
                pendingImport = null; error = context.getString(R.string.ui_target_unavailable)
            }
            else -> pickedUri = uri
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val path = exportPath; exportPath = null
        if (uri == null) return@rememberLauncherForActivityResult
        if (path == null || working) error = context.getString(R.string.ui_target_unavailable)
        else perform({ engine.exportContainerFile(container.id, path, uri) })
    }
    val file = selectedFile
    val dismiss = {
        discard = false
        if (drafts.file === draft) drafts.file = null
        if (file != null) selectedFile = null else onDismiss()
    }
    val leave: () -> Unit = {
        if (!working || file == null) {
            if (file != null && draft.dirty()) discard = true else dismiss()
        }
    }
    if (discard) DiscardChangesDialog(dismiss) { discard = false }
    BackHandler(onBack = leave)
    val colors = Ds.colors
    val listActions: (@Composable ColumnScope.() -> Unit)? = if (file != null) null else { {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsButton("新建", { newPath = ""; newDirectory = false; creating = true }, Modifier.weight(1f), kind = ButtonKind.Tonal, icon = DsIcons.Plus, enabled = !working)
            DsButton("导入文件", { newPath = ""; overwriteImport = false; importing = true }, Modifier.weight(1f), kind = ButtonKind.Outline, icon = DsIcons.Import, enabled = !working)
        }
    } }
    FullScreenPage(
        title = file?.substringAfterLast('/') ?: "文件", subtitle = if (file != null) file else container.name,
        onBack = leave, backDescription = if (file != null) "返回目录列表" else "关闭文件管理",
        progress = loading || loadingMore || working || readLoading,
        actions = {
            if (file == null) {
                DsIconButton(DsIcons.CornerDownLeft, "跳转到路径", { address = directory; jumping = true })
                DsIconButton(DsIcons.RefreshCw, "刷新目录", { revision++ })
            } else {
                val result = readResult
                if (result != null && result.text != null && !result.truncated) DsButton("保存", {
                    pendingWrite = BrowserWrite(file, fileText.toByteArray(Charsets.UTF_8), result.sha256)
                }, Modifier.padding(end = 8.dp), icon = DsIcons.Save, enabled = !working && fileText != result.text, compact = true)
            }
        },
        bottomBar = listActions,
    ) {
        error?.let { Callout(it, Modifier.padding(start = Ds.gutter, end = Ds.gutter, top = 10.dp), tone = Tone.Danger, onDismiss = { error = null }) }
        if (file != null) {
            val result = readResult
            Column(Modifier.fillMaxSize().padding(Ds.gutter), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (result != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Tag(displayBytes(result.size), mono = true)
                        Tag("SHA256 ${result.sha256.take(12)}", mono = true)
                        if (result.truncated) Tag("仅预览前256KiB", tone = Tone.Warn)
                    }
                    val frame = Modifier.weight(1f).fillMaxWidth().clip(Ds.cardShape).background(colors.sunken).border(1.dp, colors.border, Ds.cardShape)
                    if (result.text != null && !result.truncated) {
                        BasicTextField(fileText, { fileText = it }, frame.semantics { contentDescription = "UTF-8 文本" }.verticalScroll(rememberScrollState()).padding(12.dp),
                            enabled = !working, textStyle = Ds.mono.copy(color = colors.text), cursorBrush = SolidColor(colors.accent))
                        Hint("运行中改文件需服务自行 reload，不自动重启。保存前会校验读取时的完整 SHA256。")
                    } else {
                        Box(frame.verticalScroll(rememberScrollState()).padding(12.dp)) {
                            SelectionContainer { Text(result.text ?: "非 UTF-8 文本，不能直接编辑；可导出或用 SAF 显式覆盖。", color = colors.text, style = Ds.mono) }
                        }
                        if (result.truncated) Callout("截断预览禁止写回，避免丢失剩余内容。", tone = Tone.Warn)
                    }
                }
            }
        } else {
            PathBar(directory, onNavigate = { navigate(it) })
            Hairline()
            val visible = listing?.takeIf { it.path == directory }
            val entries = visible?.entries.orEmpty()
            val skipped = visible?.skippedNonUtf8 ?: 0
            if (!loading && visible != null && entries.isEmpty() && skipped == 0) EmptyState(DsIcons.FolderOpen, "空目录", "可以在这里新建文件、目录，或从手机导入一个文件。")
            else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 4.dp)) {
                if (skipped > 0) item(key = "skippedNonUtf8") {
                    Callout(context.getString(R.string.ui_skipped_non_utf8, skipped), Modifier.padding(horizontal = Ds.gutter), tone = Tone.Warn)
                }
                item(key = "note") {
                    Hint("容器内逻辑路径；挂载数据可能与其他容器共享。所有操作由 Engine 检查升级来源占用。", Modifier.padding(horizontal = Ds.gutter, vertical = 8.dp))
                }
                items(entries, key = { it.path }) { entry ->
                    val isDirectory = entry.kind == "directory"; val isFile = entry.kind == "file"
                    val open: (() -> Unit)? = when { isDirectory -> ({ navigate(entry.path) }); isFile -> ({ selectedFile = entry.path; error = null }); else -> null }
                    Row(
                        Modifier.fillMaxWidth().then(if (open != null) Modifier.clickable(role = Role.Button, onClickLabel = if (isDirectory) "进入目录" else "查看或编辑", onClick = open) else Modifier)
                            .heightIn(min = 60.dp).padding(start = Ds.gutter, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(when { isDirectory -> DsIcons.Folder; isFile -> DsIcons.FileText; entry.kind == "symlink" -> DsIcons.FileSymlink; else -> DsIcons.File }, null,
                            Modifier.size(22.dp), tint = if (isDirectory) colors.accent else colors.textSecondary)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(entry.name, color = colors.text, style = Ds.mono.copy(fontSize = Ds.monoTitle.fontSize), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(listOfNotNull(fileKindLabel(entry.kind), displayBytes(entry.size).takeIf { isFile }, entry.mode).joinToString(" · "),
                                color = colors.textMuted, style = Ds.monoSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (entry.kind == "symlink") Text("符号链接不在界面中跟随；只可经 Engine 受控处理。", color = colors.textMuted, style = MaterialTheme.typography.labelSmall)
                        }
                        if (entry.mounted) Tag("挂载来源", tone = Tone.Accent, icon = DsIcons.Link2)
                        Box {
                            DsIconButton(DsIcons.EllipsisVertical, "${entry.name} 的更多操作", { rowMenu = entry.path })
                            DropdownMenu(expanded = rowMenu == entry.path, onDismissRequest = { rowMenu = null }) {
                                if (isDirectory) DsMenuItem("进入", { rowMenu = null; navigate(entry.path) }, icon = DsIcons.FolderOpen)
                                if (isFile) {
                                    DsMenuItem("查看/编辑", { rowMenu = null; selectedFile = entry.path; error = null }, icon = DsIcons.Pencil)
                                    DsMenuItem("导出", {
                                        rowMenu = null; exportPath = entry.path
                                        try { exporter.launch(entry.name) }
                                        catch (e: Exception) { exportPath = null; if (e is CancellationException) throw e; error = context.getString(R.string.files_picker) }
                                    }, icon = DsIcons.Upload, enabled = !working)
                                }
                                if (entry.path != "/") {
                                    DsMenuItem("重命名/移动", { rowMenu = null; renaming = entry; renameTarget = entry.name }, icon = DsIcons.CornerDownLeft, enabled = !working)
                                    DsMenuItem("删除", { rowMenu = null; deleting = entry; recursiveDelete = false }, icon = DsIcons.Trash2, enabled = !working, danger = true)
                                }
                            }
                        }
                    }
                    Hairline(Modifier.padding(start = 50.dp))
                }
                visible?.nextOffset?.let { offset -> item(key = "more") {
                    DsButton("加载更多 · 已显示 ${listing?.entries?.size ?: 0}/${listing?.total ?: 0}", {
                        val snapshot = listing?.takeIf { it.path == directory } ?: return@DsButton
                        val requestedDirectory = directory; val requestedRevision = revision
                        loadingMore = true
                        scope.launch {
                            try {
                                val more = withContext(Dispatchers.IO) { engine.listContainerFiles(container.id, requestedDirectory, offset, 100) }
                                if (directory == requestedDirectory && revision == requestedRevision && listing === snapshot)
                                    listing = more.copy(entries = (snapshot.entries + more.entries).distinctBy { it.path })
                            } catch (e: Exception) { if (e is CancellationException) throw e; error = context.getString(fileErrorHint(e)) }
                            finally { loadingMore = false }
                        }
                    }, Modifier.fillMaxWidth().padding(horizontal = Ds.gutter, vertical = 8.dp), kind = ButtonKind.Ghost, enabled = !loading && !loadingMore)
                } }
            }
        }
    }
    if (jumping) DsDialog(title = "跳转到路径", onDismiss = { jumping = false }, buttons = {
        DsButton("取消", { jumping = false }, kind = ButtonKind.Ghost)
        DsButton("进入", { try { navigate(ContainerFileUiInput.path(address)); jumping = false } catch (e: IllegalArgumentException) { invalid(e); jumping = false } })
    }) { DsField(address, { address = it }, label = "逻辑目录", mono = true, helper = "容器内的绝对路径，或相对根目录的路径；不能包含 ..。") }
    if (creating) DsDialog(title = "新建", subtitle = directory, onDismiss = { creating = false }, buttons = {
        DsButton("取消", { creating = false }, kind = ButtonKind.Ghost)
        DsButton("创建（不覆盖）", {
            try {
                val target = ContainerFileUiInput.path(newPath, directory); val folder = newDirectory
                creating = false
                perform({ if (folder) engine.createContainerDirectory(container.id, target) else engine.writeContainerFile(container.id, target, byteArrayOf(), false, null) }, { newPath = "" })
            } catch (e: IllegalArgumentException) { invalid(e); creating = false }
        }, enabled = !working && newPath.isNotBlank())
    }) {
        Segmented(listOf(false to "空文件", true to "目录"), newDirectory, { newDirectory = it }, enabled = !working)
        DsField(newPath, { newPath = it }, label = "名称或逻辑路径 · 相对当前目录", enabled = !working, mono = true, helper = "已存在的目标不会被覆盖。")
    }
    if (importing) DsDialog(title = "导入文件", subtitle = directory, onDismiss = { importing = false }, buttons = {
        DsButton("取消", { importing = false }, kind = ButtonKind.Ghost)
        DsButton("选择文件", {
            try {
                pendingImport = BrowserImport(ContainerFileUiInput.path(newPath, directory), overwriteImport)
                importing = false
                importer.launch(arrayOf("*/*"))
            } catch (e: Exception) { pendingImport = null; importing = false; if (e is CancellationException) throw e; error = if (e is IllegalArgumentException) context.getString(fileErrorHint(e)) else context.getString(R.string.files_picker) }
        }, icon = DsIcons.Import, enabled = !working && newPath.isNotBlank())
    }) {
        DsField(newPath, { newPath = it }, label = "目标名称或逻辑路径 · 相对当前目录", enabled = !working, mono = true)
        Segmented(listOf(false to "导入为新文件", true to "导入覆盖"), overwriteImport, { overwriteImport = it }, enabled = !working)
        Hint("通过系统文件选择器（SAF）读取，不请求存储权限。选好文件后还会再确认一次。")
    }
    pendingWrite?.let { request ->
        ConfirmDialog(title = "覆盖文件内容？", subtitle = request.path,
            text = "保存 UTF-8 修改，将校验读取时的完整 SHA256；并发变化会拒绝写入。挂载文件可能与其他容器共享。服务需要自行 reload，不自动重启。",
            confirmLabel = "确认覆盖", busy = working,
            onConfirm = { pendingWrite = null; perform({ engine.writeContainerFile(container.id, request.path, request.bytes, true, request.hash) }, {
                pendingWrite = null; if (selectedFile == request.path) { readResult = null; wasEditing = false; readRevision++ }
            }) }, onDismiss = { pendingWrite = null })
    }
    pendingImport?.takeIf { pickedUri != null }?.let { request ->
        ConfirmDialog(title = if (request.overwrite) "覆盖导入文件？" else "创建并导入文件？", subtitle = request.path,
            text = "${if (request.overwrite) "允许覆盖已有普通文件；可能影响共享挂载数据。" else "仅创建新文件，已有目标将拒绝。"}\n类型为文件，不会当目录导入。运行中更改需自行 reload，不自动重启。",
            confirmLabel = if (request.overwrite) "确认覆盖" else "确认创建", danger = request.overwrite, busy = working,
            onConfirm = {
                val uri = pickedUri
                if (uri != null) {
                    pendingImport = null; pickedUri = null
                    perform({ engine.importContainerFile(container.id, request.path, uri, request.overwrite) })
                }
            }, onDismiss = { pendingImport = null; pickedUri = null })
    }
    deleting?.let { entry ->
        ConfirmDialog(title = "确认删除？", subtitle = entry.path,
            text = "类型：${fileKindLabel(entry.kind)}。操作无法撤销；挂载内容可能影响其他容器。Engine 会拒绝受保护或升级占用的来源。",
            confirmLabel = "确认删除", danger = true, busy = working,
            onConfirm = {
                val recursive = entry.kind == "directory" && recursiveDelete
                deleting = null
                perform({ engine.deleteContainerPath(container.id, entry.path, recursive) }, { deleting = null })
            }, onDismiss = { deleting = null },
            extra = { if (entry.kind == "directory") CheckRow("递归删除目录内全部内容", recursiveDelete, { recursiveDelete = it }, enabled = !working) })
    }
    renaming?.let { entry ->
        DsDialog(title = "重命名/移动", subtitle = entry.path, onDismiss = { renaming = null }, dismissible = !working, buttons = {
            DsButton("取消", { renaming = null }, kind = ButtonKind.Ghost, enabled = !working)
            DsButton("确认重命名", {
                try {
                    val target = ContainerFileUiInput.path(renameTarget, ContainerFileUiInput.parent(entry.path)); require(target != entry.path) { "新路径与原路径相同" }
                    renaming = null
                    perform({ engine.renameContainerPath(container.id, entry.path, target) }, { renaming = null })
                } catch (e: IllegalArgumentException) { invalid(e) }
            }, enabled = !working)
        }) {
            Hint("不会覆盖已存在的目标；文件/目录类型保持不变。")
            DsField(renameTarget, { renameTarget = it }, label = "新名称或逻辑路径", enabled = !working, mono = true, error = error)
        }
    }
}

private fun fileKindLabel(kind: String): String = when (kind) {
    "directory" -> "目录"
    "file" -> "文件"
    "symlink" -> "符号链接"
    else -> kind
}

/** The current directory as tappable segments; the last one is where you are. */
@Composable
private fun PathBar(directory: String, onNavigate: (String) -> Unit) {
    val colors = Ds.colors
    val segments = directory.split('/').filter { it.isNotEmpty() }
    val scroll = rememberScrollState()
    LaunchedEffect(directory, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        DsIconButton(DsIcons.House, "根目录 /", { onNavigate("/") }, tint = if (segments.isEmpty()) colors.text else colors.textSecondary)
        segments.forEachIndexed { index, segment ->
            Icon(DsIcons.ChevronRight, null, Modifier.size(14.dp), tint = colors.textMuted)
            val last = index == segments.lastIndex
            Box(Modifier.clip(Ds.chipShape).clickable(enabled = !last, role = Role.Button) { onNavigate("/" + segments.take(index + 1).joinToString("/")) }
                .heightIn(min = 48.dp).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                Text(segment, color = if (last) colors.text else colors.textSecondary, style = Ds.mono.copy(fontSize = Ds.monoTitle.fontSize), maxLines = 1)
            }
        }
    }
}
