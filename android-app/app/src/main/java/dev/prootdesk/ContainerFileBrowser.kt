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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
/** All guest paths and mutations go through Engine; never resolves a host File in the UI. */
@Composable
fun ContainerFileBrowser(engine: Engine, container: ContainerRecord, onDismiss: () -> Unit, onError: (String) -> Unit,
    runOperation: ((suspend () -> Unit) -> Unit)? = null, initialDirectory: String = "/",
    onDirectoryOpened: (String) -> Unit = {}) {
    val context = LocalContext.current
    val drafts = rememberUiDrafts()
    val scope = rememberCoroutineScope()
    val execute: (suspend () -> Unit) -> Unit = runOperation ?: { op -> scope.launch { op() }; Unit }
    var directory by rememberSaveable(container.id) { mutableStateOf(runCatching { ContainerNamespace.guestPath(initialDirectory) }.getOrDefault("/")) }
    var address by remember(container.id) { mutableStateOf(directory) }
    val folderView = remember(engine, container.id, directory) { BrowserDirectory(directory) }
    val listState = key(container.id, directory) { rememberLazyListState() }
    var mutating by remember(container.id) { mutableStateOf(false) }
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
    var readLoading by remember(container.id, selectedFile) { mutableStateOf(false) }
    var readRevision by remember { mutableIntStateOf(0) }
    val session = rememberSaveable(container.id, selectedFile) { java.util.UUID.randomUUID().toString() }
    val draft = remember(session) {
        drafts.file?.takeIf { it.session == session } ?: FileEditDraft(session).also { drafts.file = it }
    }
    var wasEditing by rememberSaveable(session) { mutableStateOf(false) }
    val working = mutating || draft.saving
    var error by remember(container.id, directory, selectedFile) { mutableStateOf<String?>(null) }
    val readResult by draft.original
    var fileText by draft.text
    var discard by remember { mutableStateOf(false) }
    var pendingWrite by remember(session) { mutableStateOf<BrowserWrite?>(null) }
    var deleting by remember { mutableStateOf<ContainerFileEntry?>(null) }
    var recursiveDelete by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<ContainerFileEntry?>(null) }
    var renameTarget by remember { mutableStateOf("") }
    var selecting by remember(container.id, directory) { mutableStateOf(false) }
    // A refresh invalidates selections even when the guest path stays the same.
    var selectedEntries by remember(folderView, folderView.revision) { mutableStateOf(emptyList<ContainerFileEntry>()) }
    var batchAction by remember(folderView, folderView.revision) { mutableStateOf<BatchAction?>(null) }
    var batchTarget by remember(folderView, folderView.revision) { mutableStateOf("") }
    var batchError by remember(folderView, folderView.revision) { mutableStateOf<String?>(null) }
    var confirmBatchDeleteAck by remember(folderView, folderView.revision) { mutableStateOf(false) }
    fun invalid(e: IllegalArgumentException) { error = context.getString(fileErrorHint(e)) }
    fun navigate(path: String) {
        if (mutating) return
        try {
            // An entry may legitimately end in a space. Only trim user-entered paths.
            val next = ContainerNamespace.guestPath(path)
            rowMenu = null
            if (next == directory) folderView.refresh()
            directory = next; address = directory; selectedFile = null; error = null
        }
        catch (e: IllegalArgumentException) { invalid(e) }
    }
    fun perform(operation: suspend () -> Unit, onSuccess: () -> Unit = {}, batchSize: Int? = null) {
        if (working) return
        mutating = true; error = null
        execute {
            try { withContext(Dispatchers.IO) { operation() }; folderView.refresh(); onSuccess() }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                operationFailure(e, "容器文件操作失败") { engine.clientEvent(it, true) }
                val reason = context.getString(fileErrorHint(e))
                val message = if (batchSize == null) reason else {
                    selecting = false
                    folderView.refresh()
                    if (e is BatchFileFailure) context.getString(R.string.files_batch_partial, e.completed, batchSize, reason)
                    else context.getString(R.string.files_batch_unconfirmed, reason)
                }
                error = message; onError(message)
            } finally { mutating = false }
        }
    }
    suspend fun page(path: String, offset: Int) = withContext(Dispatchers.IO) {
        engine.listContainerFiles(container.id, path, offset, FILE_LIST_DEFAULT_LIMIT)
    }
    LaunchedEffect(folderView, folderView.revision) {
        if (folderView.load(fetch = ::page)) onDirectoryOpened(folderView.path)
    }
    LaunchedEffect(engine, session, readRevision) {
        val path = selectedFile ?: return@LaunchedEffect
        if (readResult != null) return@LaunchedEffect
        if (wasEditing) {
            error = context.getString(R.string.ui_draft_lost)
            wasEditing = false
        }
        readLoading = true
        try {
            draft.read { withContext(Dispatchers.IO) { engine.readContainerFile(container.id, path, 262144) } }
            wasEditing = draft.original.value != null
        } finally { readLoading = false }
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
        if (selecting && !working) {
            selectedEntries = emptyList()
            selecting = false
        } else if (!draft.saving && !mutating) {
            if (file != null && draft.dirty()) discard = true else dismiss()
        }
    }
    if (discard) DiscardChangesDialog(dismiss) { discard = false }
    BackHandler(onBack = leave)
    val colors = Ds.colors
    val canCreate = !working && folderView.listing != null && folderView.failure == null
    val listActions: (@Composable ColumnScope.() -> Unit)? = if (file != null) null else { {
        if (!selecting) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsButton(context.getString(R.string.files_select), {
                selecting = true
                selectedEntries = emptyList()
            }, Modifier.weight(1f), kind = ButtonKind.Ghost, enabled = canCreate)
            DsButton("新建", { newPath = ""; newDirectory = false; creating = true }, Modifier.weight(1f), kind = ButtonKind.Tonal, icon = DsIcons.Plus, enabled = canCreate)
            DsButton("导入文件", { newPath = ""; overwriteImport = false; importing = true }, Modifier.weight(1f), kind = ButtonKind.Outline, icon = DsIcons.Import, enabled = canCreate)
        } else {
            val allLoaded = folderView.listing?.entries.orEmpty()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(context.getString(R.string.files_selected_count, selectedEntries.size, BrowserSelection.MAX_ITEMS),
                    Modifier.weight(1f), color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                DsButton(context.getString(if (allLoaded.isNotEmpty() && selectedEntries.containsAll(allLoaded)) R.string.files_deselect_loaded else R.string.files_select_loaded), {
                    val next = if (allLoaded.isNotEmpty() && selectedEntries.containsAll(allLoaded))
                        selectedEntries.filterNot { item -> allLoaded.any { it.path == item.path } }
                    else BrowserSelection.selectPage(selectedEntries, allLoaded)
                    if (next == null) error = context.getString(R.string.files_selection_limit) else selectedEntries = next
                }, kind = ButtonKind.Ghost, enabled = canCreate && allLoaded.isNotEmpty(), compact = true)
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                BatchAction.entries.forEach { action ->
                    DsButton(context.getString(action.label), {
                        confirmBatchDeleteAck = false
                        batchError = null
                        batchTarget = if (action == BatchAction.ARCHIVE) "archive.tar.gz" else ""
                        batchAction = action
                    }, kind = if (action == BatchAction.DELETE) ButtonKind.Danger else ButtonKind.Tonal,
                        enabled = canCreate && selectedEntries.isNotEmpty(), compact = true)
                }
            }
        }
    } }
    FullScreenPage(
        title = file?.substringAfterLast('/') ?: context.getString(R.string.nav_files), subtitle = if (file != null) file else container.name,
        onBack = leave, backDescription = if (file != null) "返回目录列表" else context.getString(R.string.files_close),
        progress = working || readLoading || (file == null && (folderView.loading || folderView.loadingMore)),
        actions = {
            if (file == null) {
                DsIconButton(DsIcons.CornerDownLeft, context.getString(R.string.files_jump), { address = directory; jumping = true }, enabled = !working)
                DsIconButton(DsIcons.RefreshCw, context.getString(R.string.files_refresh), {
                    error = null
                    folderView.refresh()
                }, enabled = !working && !folderView.loading)
                if (selecting) DsIconButton(DsIcons.X, context.getString(R.string.files_cancel_selection), {
                    selecting = false
                    selectedEntries = emptyList()
                }, enabled = !working)
            } else {
                val result = readResult
                if (result != null && result.text != null && !result.truncated) DsButton(context.getString(if (draft.failure == null) R.string.files_save else R.string.files_retry_save), {
                    pendingWrite = draft.request(file)
                }, Modifier.padding(end = 8.dp), icon = DsIcons.Save, enabled = !working && fileText != result.text, compact = true)
            }
        },
        bottomBar = listActions,
    ) {
        error?.let { Callout(it, Modifier.padding(start = Ds.gutter, end = Ds.gutter, top = 10.dp), tone = Tone.Danger, onDismiss = { error = null }) }
        if (file != null) {
            val result = readResult
            Column(Modifier.fillMaxSize().padding(Ds.gutter), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                draft.failure?.let { reason ->
                    Callout(context.getString(reason), title = if (result != null) context.getString(R.string.files_draft_kept) else null, tone = Tone.Danger)
                }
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
                } else if (!readLoading && draft.failure != null) {
                    DsButton(context.getString(R.string.files_retry_read), { error = null; readRevision++ },
                        kind = ButtonKind.Outline, icon = DsIcons.RefreshCw, enabled = !working)
                }
            }
        } else {
            PathBar(directory, onNavigate = { navigate(it) })
            Hairline()
            folderView.failure?.let { reason ->
                Callout(context.getString(reason), Modifier.padding(horizontal = Ds.gutter, vertical = 8.dp), tone = Tone.Danger)
            }
            val visible = folderView.listing
            val entries = visible?.entries.orEmpty()
            val skipped = visible?.skippedNonUtf8 ?: 0
            if (!folderView.loading && visible == null && folderView.failure != null) {
                DsButton(context.getString(R.string.files_retry_directory), { error = null; folderView.refresh() },
                    Modifier.fillMaxWidth().padding(horizontal = Ds.gutter, vertical = 12.dp),
                    kind = ButtonKind.Outline, icon = DsIcons.RefreshCw, enabled = !working)
            } else if (!folderView.loading && visible != null && entries.isEmpty() && skipped == 0) EmptyState(DsIcons.FolderOpen, "空目录", "可以在这里新建文件、目录，或从手机导入一个文件。")
            else LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(vertical = 4.dp)) {
                if (skipped > 0) item(key = "skippedNonUtf8") {
                    Callout(context.getString(R.string.ui_skipped_non_utf8, skipped), Modifier.padding(horizontal = Ds.gutter), tone = Tone.Warn)
                }
                item(key = "note") {
                    Hint(context.getString(R.string.files_mount_note), Modifier.padding(horizontal = Ds.gutter, vertical = 8.dp))
                }
                items(entries, key = { it.path }) { entry ->
                    val isDirectory = entry.kind == "directory"; val isFile = entry.kind == "file"
                    val checked = selectedEntries.any { it.path == entry.path }
                    val open: (() -> Unit)? = when {
                        selecting -> ({
                            val next = BrowserSelection.toggle(selectedEntries, entry)
                            if (next == null) error = context.getString(R.string.files_selection_limit) else selectedEntries = next
                        })
                        isDirectory -> ({ navigate(entry.path) })
                        isFile -> ({ selectedFile = entry.path; error = null })
                        else -> null
                    }
                    Row(
                        Modifier.fillMaxWidth().then(if (open != null) Modifier.clickable(enabled = !working, role = Role.Button, onClickLabel = if (selecting) context.getString(if (checked) R.string.files_deselect_item else R.string.files_select_item) else if (isDirectory) "进入目录" else "查看或编辑", onClick = open) else Modifier)
                            .heightIn(min = 60.dp).padding(start = Ds.gutter, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (selecting) Checkbox(checked = checked, onCheckedChange = null, enabled = !working)
                        Icon(when { isDirectory -> DsIcons.Folder; isFile -> DsIcons.FileText; entry.kind == "symlink" -> DsIcons.FileSymlink; else -> DsIcons.File }, null,
                            Modifier.size(22.dp), tint = if (isDirectory) colors.accent else colors.textSecondary)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(entry.name, color = colors.text, style = Ds.mono.copy(fontSize = Ds.monoTitle.fontSize), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(listOfNotNull(context.fileKindLabel(entry.kind), displayBytes(entry.size).takeIf { isFile }, entry.mode).joinToString(" · "),
                                color = colors.textMuted, style = Ds.monoSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (entry.kind == "symlink") Text(context.getString(R.string.files_link_hint), color = colors.textMuted, style = MaterialTheme.typography.labelSmall)
                        }
                        if (entry.mounted) Tag(context.getString(R.string.files_mount), tone = Tone.Accent, icon = DsIcons.Link2)
                        if (!selecting) Box {
                            DsIconButton(DsIcons.EllipsisVertical, "${entry.name} 的更多操作", { rowMenu = entry.path }, enabled = !working)
                            DropdownMenu(expanded = rowMenu == entry.path && !selecting, onDismissRequest = { rowMenu = null }) {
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
                if (visible?.nextOffset != null) item(key = "more") {
                    val changed = folderView.failure == R.string.files_changed
                    val label = when {
                        changed -> context.getString(R.string.files_refresh)
                        folderView.failure != null -> context.getString(R.string.files_retry_more)
                        else -> context.getString(R.string.files_load_more, entries.size, visible.total)
                    }
                    DsButton(label, {
                        if (changed) folderView.refresh()
                        else scope.launch { folderView.load(more = true, fetch = ::page) }
                    }, Modifier.fillMaxWidth().padding(horizontal = Ds.gutter, vertical = 8.dp),
                        kind = ButtonKind.Ghost, enabled = !working && !folderView.loading && !folderView.loadingMore)
                }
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
        ConfirmDialog(title = context.getString(R.string.files_save_title), subtitle = request.path,
            text = context.getString(R.string.files_save_warning),
            confirmLabel = context.getString(R.string.files_save_confirm), busy = working,
            onConfirm = {
                pendingWrite = null
                error = null
                execute {
                    val saved = draft.save(request, onFailure = { failure ->
                        operationFailure(failure, "容器文件保存失败") { engine.clientEvent(it, true) }
                    }) { write ->
                        withContext(Dispatchers.IO) {
                            engine.writeContainerFile(container.id, write.path, write.text.toByteArray(Charsets.UTF_8), true, write.hash)
                        }
                    }
                    if (saved) {
                        folderView.refresh()
                        wasEditing = false
                        readRevision++
                    }
                }
            }, onDismiss = { pendingWrite = null })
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
    batchAction?.let { action ->
        val captured = selectedEntries.toList()
        val removing = action == BatchAction.DELETE
        val archive = action == BatchAction.ARCHIVE
        val warning = when (action) {
            BatchAction.DELETE -> context.getString(R.string.files_batch_delete_warning,
                BrowserSelection.directoryCount(captured), captured.count { it.kind != "directory" })
            BatchAction.COPY -> context.getString(R.string.files_batch_copy_hint)
            BatchAction.MOVE -> context.getString(R.string.files_batch_move_hint)
            BatchAction.ARCHIVE -> context.getString(R.string.files_batch_archive_hint)
        }
        ConfirmDialog(
            title = context.getString(if (removing) R.string.files_batch_delete_title else action.label),
            subtitle = context.getString(R.string.files_selected_count, captured.size, BrowserSelection.MAX_ITEMS),
            text = warning, confirmLabel = context.getString(action.label), danger = removing, busy = working,
            confirmEnabled = captured.isNotEmpty() && if (removing) confirmBatchDeleteAck else batchTarget.isNotBlank(),
            onConfirm = {
                try {
                    val target = if (removing) "" else ContainerFileUiInput.path(batchTarget, directory)
                    require(removing || captured.none { it.path == target || target.startsWith(it.path + "/") })
                    if (!removing && !archive) require(target != directory)
                    if (archive) require(target != "/")
                    val acknowledged = confirmBatchDeleteAck
                    batchAction = null
                    perform({ engine.batchContainerFiles(container.id, captured, action, target, acknowledged) },
                        onSuccess = { selecting = false }, batchSize = captured.size)
                } catch (_: IllegalArgumentException) {
                    batchError = context.getString(R.string.files_path)
                }
            },
            onDismiss = { batchAction = null },
            extra = {
                if (!removing) {
                    DsField(batchTarget, { batchTarget = it; batchError = null },
                        label = context.getString(if (archive) R.string.files_archive_path else R.string.files_destination),
                        enabled = !working, mono = true, error = batchError)
                }
                Hint(captured.joinToString("\n") { "• ${it.path} · ${context.fileKindLabel(it.kind)}" })
                if (removing) CheckRow(context.getString(R.string.files_batch_delete_ack), confirmBatchDeleteAck,
                    { confirmBatchDeleteAck = it }, enabled = !working)
            },
        )
    }
    deleting?.let { entry ->
        ConfirmDialog(title = "确认删除？", subtitle = entry.path,
            text = "类型：${context.fileKindLabel(entry.kind)}。操作无法撤销；挂载内容可能影响其他容器。Engine 会拒绝受保护或升级占用的来源。",
            confirmLabel = "确认删除", danger = true, busy = working,
            confirmEnabled = entry.kind != "directory" || recursiveDelete,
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

private fun android.content.Context.fileKindLabel(kind: String): String = when (kind) {
    "directory" -> getString(R.string.files_directory)
    "file" -> getString(R.string.files_regular)
    "symlink" -> getString(R.string.files_link)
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
        DsIconButton(DsIcons.House, LocalContext.current.getString(R.string.files_root), { onNavigate("/") }, tint = if (segments.isEmpty()) colors.text else colors.textSecondary)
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
