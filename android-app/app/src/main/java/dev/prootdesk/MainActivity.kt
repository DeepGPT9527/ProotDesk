package dev.prootdesk

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.CheckRow
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsBottomNav
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.DsField
import dev.prootdesk.ui.EmptyState
import dev.prootdesk.ui.DsIconButton
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.DsTheme
import dev.prootdesk.ui.DsTopBar
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.NavItem
import dev.prootdesk.ui.ProgressLine
import dev.prootdesk.ui.Segmented
import dev.prootdesk.ui.StatusLed
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** Activity-scoped, memory-only. Neither file contents nor environment values enter saved state. */
internal class UiDrafts : androidx.lifecycle.ViewModel() {
    var file: FileEditDraft? = null
    var config: ConfigurationDraft? = null
}

@Composable
internal fun rememberUiDrafts(): UiDrafts {
    val owner = LocalLifecycleOwner.current as? androidx.lifecycle.ViewModelStoreOwner
        ?: return remember { UiDrafts() }
    return remember(owner) { androidx.lifecycle.ViewModelProvider(owner)[UiDrafts::class.java] }
}

@Composable
internal fun DiscardChangesDialog(onDiscard: () -> Unit, onContinue: () -> Unit) {
    val context = LocalContext.current
    ConfirmDialog(title = context.getString(R.string.ui_discard_title),
        text = context.getString(R.string.ui_discard_detail), danger = true,
        confirmLabel = context.getString(R.string.ui_discard), dismissLabel = context.getString(R.string.ui_continue),
        onConfirm = onDiscard, onDismiss = onContinue)
}

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase.withAppLanguage())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        val engine = Engine.get(this)
        engine.startConfiguredContainers()
        val main = Thread.currentThread()
        val previous = main.uncaughtExceptionHandler
        if (previous != null && previous !is UiCrashHandler) {
            main.uncaughtExceptionHandler = UiCrashHandler(engine, previous)
        }
        setContent { DsTheme { App(engine) } }
    }
}

fun parseArgv(text: String): List<String>? {
    if (text.isBlank()) return null
    val a = JSONArray(text)
    require(a.length() > 0) { "命令数组不能为空" }
    return (0 until a.length()).map { require(a.get(it) is String) { "argv 每项必须是字符串" }; a.getString(it) }
}

fun parseEnv(text: String): Map<String, String> {
    val result = linkedMapOf<String, String>()
    text.lines().filter { it.isNotBlank() }.forEach {
        require(it.contains('=')) { "环境变量应为 KEY=VALUE" }
        val key = it.substringBefore('=')
        require(key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "环境变量名无效" }
        require(!key.startsWith("PROOT_") && key != "PROOTDESK_DNS" && key != "LD_LIBRARY_PATH") { "该变量由运行时保留" }
        result[key] = it.substringAfter('=')
    }
    return result
}

@Suppress("DEPRECATION")
private fun packageVersion(context: android.content.Context): String = runCatching {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "未知版本"
}.getOrDefault("未知版本")

private data class PullInputSubmission(val taskId: String, val input: String, val revision: Int)
internal data class ImageImportSubmission(val input: String, val revision: Int) : java.io.Serializable {
    val reference: String? get() = input.trim().ifBlank { null }
}
internal data class ImageExportRequest(val imageId: String, val format: String) : java.io.Serializable

/** Common references offered as one-tap starting points; all of them publish linux/arm64. */
private val pullSuggestions = listOf("alpine:latest", "debian:stable-slim", "nginx:alpine", "busybox:latest")

@Composable
fun App(engine: Engine) {
    val colors = Ds.colors
    val context = LocalContext.current
    val uiSettings = remember(context) { UiSettings.get(context) }
    val version = remember(context) { packageVersion(context) }
    var settingsPage by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    var terminalContainerId by rememberSaveable { mutableStateOf<String?>(null) }
    val nativeTerminalState = engine.nativeTerminalUiState
    var filesContainerId by rememberSaveable { mutableStateOf<String?>(null) }
    val images by engine.images.collectAsStateWithLifecycle()
    val containers by engine.containers.collectAsStateWithLifecycle()
    val terminalContainer = terminalContainerId?.let { id -> containers.firstOrNull { it.id == id } }
    LaunchedEffect(terminalContainerId, terminalContainer != null) {
        if (terminalContainer == null) terminalContainerId = null
    }
    val pullTasks by engine.pullTasks.collectAsStateWithLifecycle()
    val visiblePulls = pullTasks.filter { it.state != PullState.DONE }
    val promptCreateAfterPull by uiSettings.promptCreateAfterPull.collectAsStateWithLifecycle()
    val upgradeTasks by engine.upgradeTasks.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var pull by remember { mutableStateOf(false) }
    var newContainer by remember { mutableStateOf(false) }
    var newContainerQuery by rememberSaveable { mutableStateOf("") }
    var filesPickerQuery by rememberSaveable { mutableStateOf("") }
    var recentFileDirectories by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var ref by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableIntStateOf(0) }
    var refRevision by remember { mutableIntStateOf(0) }
    var enqueueBusy by remember { mutableStateOf(false) }
    var enqueueError by remember { mutableStateOf<String?>(null) }
    var pullSubmissions by remember(engine) { mutableStateOf<List<PullInputSubmission>>(emptyList()) }
    val completionTracker = remember(engine, uiSettings) { uiSettings.pullCompletionTracker() }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val tabStates = rememberSaveableStateHolder()
    var pullCompletionNotices by remember(engine) { mutableStateOf<List<PullTask>>(emptyList()) }
    var pullActions by remember(engine) { mutableStateOf<Set<String>>(emptySet()) }
    var deletePullId by remember(engine) { mutableStateOf<String?>(null) }
    var deletePullError by remember(engine) { mutableStateOf<String?>(null) }
    var importDialog by remember { mutableStateOf(false) }
    var importReference by rememberSaveable { mutableStateOf("") }
    var importRevision by rememberSaveable { mutableIntStateOf(0) }
    var importRequest by rememberSaveable { mutableStateOf<ImageImportSubmission?>(null) }
    var exportDialog by remember { mutableStateOf<ImageRecord?>(null) }
    var archiveDialog by remember { mutableStateOf<ImageRecord?>(null) }
    var exportFormat by remember { mutableStateOf("docker") }
    var exportRequest by rememberSaveable { mutableStateOf<ImageExportRequest?>(null) }
    var imageIoBusy by remember { mutableStateOf(false) }
    var editImageId by rememberSaveable { mutableStateOf<String?>(null) }
    var editContainerId by rememberSaveable { mutableStateOf<String?>(null) }
    val filesContainer = containers.firstOrNull { it.id == filesContainerId }
    val editImage = images.firstOrNull { it.id == editImageId }
    val editContainer = containers.firstOrNull { it.id == editContainerId }
    LaunchedEffect(filesContainerId, filesContainer, editImageId, editImage, editContainerId, editContainer) {
        if ((filesContainerId != null && filesContainer == null) || (editImageId != null && editImage == null) ||
            (editContainerId != null && editContainer == null)) {
            filesContainerId = null; editImageId = null; editContainerId = null
            error = context.getString(R.string.ui_target_unavailable)
        }
    }
    var logMode by rememberSaveable { mutableStateOf("engine") }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var deletion by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var upgrade by remember { mutableStateOf<Pair<ContainerRecord, Boolean>?>(null) }
    var observedUpgrades by remember(engine) { mutableStateOf<Map<String, String>?>(null) }
    var upgradeNotice by remember(engine) { mutableStateOf<String?>(null) }

    val run: (suspend () -> Unit) -> Unit = { op ->
        scope.launch {
            busy++
            try { op() }
            catch (e: Exception) {
                val detail = operationFailure(e, "操作失败") { engine.clientEvent(it, true) }
                error = if (e is MappingSourceUnavailable) context.getString(R.string.mapping_unavailable) else detail
            } finally { busy-- }
        }
    }
    LaunchedEffect(engine) {
        try { withContext(Dispatchers.IO) { McpHost.get(context, engine).restoreIfEnabled() } }
        catch (e: Exception) {
            operationFailure(e, "MCP listener restore failed") { engine.clientEvent(it, true) }
            error = context.getString(R.string.nav_mcp_restore)
        }
    }
    fun selectContainer(id: String) {
        if (engine.containers.value.none { it.id == id }) { error = "容器已不存在，请查看升级任务和日志"; return }
        selected = id; tab = 0
    }
    LaunchedEffect(upgradeTasks) {
        val previous = observedUpgrades
        if (previous != null) {
            val changed = upgradeTasks.firstOrNull { previous[it.id] != it.state && it.state in setOf("DONE", "NO_CHANGE", "FAILED", "CANCELLED", "INTERRUPTED") }
            if (changed != null) upgradeNotice = when (changed.state) {
                "DONE" -> if (changed.candidateId == changed.containerId) "镜像摘要未变化，无需升级。" else "升级任务完成。可从任务卡打开候选；共享数据内容不会自动回退。"
                "NO_CHANGE" -> "镜像摘要未变化，无需升级。"
                "FAILED" -> "升级任务失败。请检查任务卡、旧容器状态和日志；共享数据不自动回退。"
                "CANCELLED" -> "升级任务已取消。请检查旧容器状态；共享数据不自动回退。"
                else -> "升级任务已中断，请查看任务卡与日志。"
            }
        }
        observedUpgrades = upgradeTasks.associate { it.id to it.state }
    }
    fun imageIo(operation: suspend () -> Unit) {
        if (imageIoBusy) return
        imageIoBusy = true
        run { try { operation() } finally { imageIoBusy = false } }
    }
    val imageImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val request = importRequest; importRequest = null
        if (uri == null) return@rememberLauncherForActivityResult
        if (request == null || imageIoBusy) error = context.getString(R.string.ui_target_unavailable)
        else imageIo {
            withContext(Dispatchers.IO) { engine.importImage(uri, request.reference) }
            tab = 1
            if (importRevision == request.revision && importReference == request.input) importReference = ""
        }
    }
    val imageExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-tar")) { uri ->
        val request = exportRequest; exportRequest = null
        if (uri == null) return@rememberLauncherForActivityResult
        if (request == null || imageIoBusy || engine.images.value.none { it.id == request.imageId }) {
            error = context.getString(R.string.ui_target_unavailable)
        } else imageIo { withContext(Dispatchers.IO) { engine.exportImage(request.imageId, uri, request.format) } }
    }
    LaunchedEffect(pullTasks, promptCreateAfterPull) {
        val fresh = runCatching { completionTracker.observe(pullTasks, promptCreateAfterPull) }
            .onFailure { error = "保存拉取完成提示记录失败；本次不显示重复提示" }
            .getOrDefault(emptyList())
        if (!promptCreateAfterPull) pullCompletionNotices = emptyList()
        else if (fresh.isNotEmpty()) {
            pullCompletionNotices = (pullCompletionNotices + fresh).distinctBy { it.id }
        }
    }
    LaunchedEffect(pullTasks, pullSubmissions, ref, refRevision) {
        // Track the submitted task, not the reference: a different task with the same ref must not clear this draft.
        val latest = engine.pullTasks.value.associateBy { it.id }
        val done = pullSubmissions.filter { latest[it.taskId]?.state == PullState.DONE }
        if (done.any { it.revision == refRevision && it.input == ref }) ref = ""
        pullSubmissions = pullSubmissions.filter { latest[it.taskId] != null && latest[it.taskId]?.state != PullState.DONE }
    }
    fun pullAction(id: String, operation: suspend () -> Unit, onSuccess: () -> Unit = {}, onFailure: (String) -> Unit = {}) {
        if (id in pullActions) return
        pullActions = pullActions + id
        scope.launch {
            try { withContext(Dispatchers.IO) { operation() }; onSuccess() }
            catch (e: Exception) {
                val message = operationFailure(e, "拉取任务操作失败") { engine.clientEvent(it, true) }
                error = message; onFailure(message)
            } finally { pullActions = pullActions - id }
        }
    }

    val editing = editImage != null || editContainer != null
    val covered = settingsPage != null || terminalContainer != null || filesContainer != null || editing
    BackHandler(enabled = settingsPage != null) { settingsPage = if (settingsPage == SettingsPage.Home) null else SettingsPage.Home }

    Surface(Modifier.fillMaxSize(), color = colors.bg, contentColor = colors.text) {
        Box(Modifier.fillMaxSize()) {
            // Preserve tab state under a full-screen page,
            // but they are removed from the accessibility tree while covered.
            Column(Modifier.fillMaxSize().imePadding().then(if (covered) Modifier.clearAndSetSemantics { } else Modifier)) {
                DsTopBar(actions = {
                    McpTopBarControl(engine, { settingsPage = SettingsPage.Mcp }, { error = it })
                    DsIconButton(DsIcons.Settings, context.getString(R.string.nav_settings), { settingsPage = SettingsPage.Home })
                }) {
                    val runningCount = containers.count { it.state == Status.RUNNING }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StatusLed(if (runningCount > 0) colors.ok else colors.idle, lit = runningCount > 0, size = 12.dp)
                        Column {
                            Text("ProotDesk", color = colors.text, style = Ds.brand)
                        }
                    }
                }
                ProgressLine(busy > 0)
                Column(Modifier.fillMaxWidth().padding(horizontal = Ds.gutter), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (busy > 0) Text(context.resources.getQuantityString(R.plurals.nav_busy, busy, busy), color = colors.textSecondary, style = MaterialTheme.typography.labelSmall)
                    error?.let { message -> Callout(message, tone = Tone.Danger, onDismiss = { error = null }, dismissDescription = context.getString(R.string.nav_dismiss_error)) }
                    upgradeNotice?.let { message -> Callout(message, tone = Tone.Accent, onDismiss = { upgradeNotice = null }, dismissDescription = context.getString(R.string.nav_dismiss_upgrade)) }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (tab) {
                        0, 1 -> tabStates.SaveableStateProvider(if (tab == 0) "containers" else "images") { HomePane(
                            engine = engine, containers = containers, images = images, pulls = visiblePulls, upgrades = upgradeTasks,
                            imageMode = tab == 1, selected = selected, pullActions = pullActions, imageIoBusy = imageIoBusy,
                            onError = { error = it },
                            onPower = { c -> run { if (c.state == Status.RUNNING) engine.stop(c.id) else engine.start(c.id) } },
                            onRestart = { c -> run { engine.restart(c.id) } },
                            onTerminal = { terminalContainerId = it.id }, onFiles = { filesContainerId = it.id },
                            onEdit = { editContainerId = it.id; editImageId = null },
                            onContainerLogs = { c -> selected = c.id; logMode = "container"; tab = 3 },
                            onUpgrade = { upgrade = it to false }, onRollback = { upgrade = it to true },
                            onDeleteContainer = { deletion = false to it.id },
                            onUpgradeLogs = { task -> logMode = "engine"; selected = task.containerId; tab = 3 },
                            onDeleteUpgrade = { task -> run { engine.deleteUpgradeTask(task.id) } },
                            onSelectContainer = { selectContainer(it) },
                            onPausePull = { task -> pullAction(task.id, { engine.pausePull(task.id) }) },
                            onResumePull = { task -> pullAction(task.id, { engine.resumePull(task.id) }) },
                            onDeletePull = { task -> deletePullError = null; deletePullId = task.id },
                            onPullLogs = { logMode = "pull"; tab = 3 },
                            onCreateFrom = { im -> editImageId = im.id; editContainerId = null },
                            onExport = { im -> exportFormat = "docker"; exportDialog = im },
                            onDeleteImage = { im -> deletion = true to im.id },
                            onConfirmArchive = { archiveDialog = it },
                            onPull = { pull = true }, onImport = { importDialog = true }, onNewContainer = { newContainer = true },
                        )
                        }
                        2 -> FileContainerPage(containers, filesPickerQuery, { filesPickerQuery = it }, recentFileDirectories) { candidate ->
                            val latest = MainFileNavigation.resolve(engine.containers.value, candidate.id)
                            if (latest == null) error = context.getString(R.string.nav_missing_container)
                            else filesContainerId = latest.id
                        }
                        3 -> LogsPanel(engine, containers, selected, { selected = it }, logMode, { logMode = it }, { error = it },
                            active = tab == 3 && !covered && lifecycleState == Lifecycle.State.RESUMED)
                    }
                }
                DsBottomNav(listOf(
                    NavItem(DsIcons.Box, context.getString(R.string.nav_containers)), NavItem(DsIcons.Layers, context.getString(R.string.nav_images)),
                    NavItem(DsIcons.FolderOpen, context.getString(R.string.nav_files)), NavItem(DsIcons.ScrollText, context.getString(R.string.nav_logs))), tab, { tab = it })
            }
            settingsPage?.let { page -> SettingsScreen(engine, uiSettings, version, page, { settingsPage = it }, { error = it }, run) }
            terminalContainer?.let { c -> TerminalUi(engine, c, { terminalContainerId = null }, { error = it }, nativeTerminalState) }
            filesContainer?.let { c -> ContainerFileBrowser(engine, c, { filesContainerId = null }, { error = it }, run,
                initialDirectory = recentFileDirectories[c.id] ?: "/",
                onDirectoryOpened = { directory -> recentFileDirectories = recentFileDirectories + (c.id to directory) }) }
            if (editing) ConfigurationEditor(engine, editImage, editContainer, { editImageId = null; editContainerId = null },
                { id -> editImageId = null; editContainerId = null; selected = id; tab = 0 })
        }
    }

    if (newContainer) DsDialog(title = context.getString(R.string.home_new_container), onDismiss = { newContainer = false }, buttons = {
        DsButton(context.getString(R.string.common_cancel), { newContainer = false }, kind = ButtonKind.Ghost)
        DsButton(context.getString(R.string.action_new_pull), { newContainer = false; pull = true }, kind = ButtonKind.Tonal, icon = DsIcons.Download)
    }) {
        if (images.isEmpty()) Hint(context.getString(R.string.action_new_empty))
        else {
            val pickerSort = remember { runCatching { HomeImageSort.valueOf(context.getSharedPreferences("prootdesk-ui", android.content.Context.MODE_PRIVATE).getString("imageSort", HomeImageSort.NAME_ASC.name)!!) }.getOrDefault(HomeImageSort.NAME_ASC) }
            val matchingImages = filterHomeImages(sortHomeImages(images, pickerSort), newContainerQuery)
            DsField(newContainerQuery, { newContainerQuery = it }, label = context.getString(R.string.action_new_search), placeholder = context.getString(R.string.action_new_query), mono = true,
                trailing = if (newContainerQuery.isBlank()) null else ({
                    DsIconButton(DsIcons.X, context.getString(R.string.action_new_clear), { newContainerQuery = "" })
                }))
            if (matchingImages.isEmpty()) {
                EmptyState(DsIcons.Search, context.getString(R.string.home_no_image_match), context.getString(R.string.action_new_retry))
            } else {
                LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(matchingImages, key = { it.id }) { im ->
                        ImagePickRow(im) { newContainer = false; editImageId = im.id; editContainerId = null }
                    }
                }
            }
        }
    }
    if (importDialog) DsDialog(title = context.getString(R.string.action_import_title), onDismiss = { importDialog = false }, buttons = {
        DsButton(context.getString(R.string.common_cancel), { importDialog = false }, kind = ButtonKind.Ghost)
        DsButton(context.getString(R.string.action_import_choose), {
            importRequest = ImageImportSubmission(importReference, importRevision); importDialog = false
            try { imageImporter.launch(arrayOf("*/*")) }
            catch (e: Exception) { importRequest = null; if (e is CancellationException) throw e; error = "无法打开系统镜像文件选择器（${e.javaClass.simpleName}）" }
        }, icon = DsIcons.Import, enabled = !imageIoBusy)
    }) {
        Hint(context.getString(R.string.action_import_hint))
        DsField(importReference, { if (it != importReference) { importRevision++; importReference = it } }, label = context.getString(R.string.action_import_reference), mono = true)
        Callout(context.getString(R.string.action_import_warning))
    }
    archiveDialog?.let { im ->
        ConfirmDialog(title = context.getString(R.string.home_archive_title), subtitle = im.reference,
            text = context.getString(R.string.home_archive_warning), confirmLabel = context.getString(R.string.home_archive_confirm),
            confirmEnabled = !imageIoBusy, onDismiss = { archiveDialog = null }, onConfirm = {
                archiveDialog = null
                imageIo {
                    engine.refreshImageMetadata(im.id, im.digest)
                    android.widget.Toast.makeText(context, R.string.home_archive_done, android.widget.Toast.LENGTH_SHORT).show()
                }
            }, extra = { Text(im.digest, style = Ds.mono) })
    }
    exportDialog?.let { im ->
        DsDialog(title = context.getString(R.string.action_export_title), subtitle = im.reference, onDismiss = { exportDialog = null }, buttons = {
            DsButton(context.getString(R.string.common_cancel), { exportDialog = null }, kind = ButtonKind.Ghost)
            DsButton(context.getString(R.string.action_export_choose), {
                val format = exportFormat; exportRequest = ImageExportRequest(im.id, format); exportDialog = null
                val name = im.reference.substringAfterLast('/').substringBefore('@').replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "image" }
                try { imageExporter.launch("$name-$format.tar") }
                catch (e: Exception) { exportRequest = null; if (e is CancellationException) throw e; error = "无法打开系统镜像保存位置选择器（${e.javaClass.simpleName}）" }
            }, icon = DsIcons.Upload, enabled = !imageIoBusy)
        }) {
            Segmented(listOf("docker" to "Docker-save", "oci" to "OCI archive"), exportFormat, { exportFormat = it })
            Hint(context.getString(R.string.action_export_hint))
            Callout(context.getString(R.string.action_export_warning))
        }
    }
    if (pull) DsDialog(title = context.getString(R.string.home_pull), onDismiss = { pull = false }, dismissible = !enqueueBusy, progress = enqueueBusy, buttons = {
        DsButton(context.getString(R.string.common_cancel), { pull = false }, kind = ButtonKind.Ghost, enabled = !enqueueBusy)
        DsButton(if (enqueueBusy) context.getString(R.string.action_pull_creating) else context.getString(R.string.action_pull_start), {
            val input = ref; val revision = refRevision; val request = input.trim(); enqueueError = null; enqueueBusy = true
            scope.launch {
                try {
                    val id = withContext(Dispatchers.IO) { engine.enqueuePull(request) }
                    pullSubmissions = pullSubmissions + PullInputSubmission(id, input, revision)
                    pull = false; tab = 1
                } catch (e: Exception) {
                    error = operationFailure(e, context.getString(R.string.action_pull_failed)) { engine.clientEvent(it, true) }
                    enqueueError = error
                } finally { enqueueBusy = false }
            }
        }, icon = DsIcons.Download, enabled = ref.isNotBlank() && !enqueueBusy)
    }) {
        DsField(ref, { if (it != ref) { refRevision++; ref = it } }, label = context.getString(R.string.action_pull_label), placeholder = "alpine:latest",
            enabled = !enqueueBusy, mono = true, error = enqueueError)
        SuggestionRow(pullSuggestions, enabled = !enqueueBusy) { if (it != ref) { refRevision++; ref = it } }
        Hint(context.getString(R.string.action_pull_hint))
    }
    deletePullId?.let { id ->
        val task = pullTasks.find { it.id == id }; val working = id in pullActions
        val deletable = task != null && task.state != PullState.DONE
        ConfirmDialog(title = context.getString(R.string.action_delete_pull), subtitle = task?.reference ?: context.getString(R.string.action_task_gone),
            text = if (deletable) context.getString(if (task?.state == PullState.RUNNING) R.string.action_remove_active else R.string.action_remove_paused) else context.getString(R.string.action_pull_done),
            confirmLabel = if (working) context.getString(R.string.action_deleting) else context.getString(R.string.action_delete_task), danger = true, busy = working, confirmEnabled = deletable,
            onConfirm = {
                val latest = engine.pullTasks.value.find { it.id == id }
                if (latest == null || latest.state == PullState.DONE) deletePullError = context.getString(R.string.action_pull_close)
                else { deletePullError = null; pullAction(id, { engine.removePull(id) }, { deletePullId = null }, { deletePullError = it }) }
            },
            onDismiss = { deletePullId = null; deletePullError = null },
            extra = { deletePullError?.let { message -> Callout(message, tone = Tone.Danger) } })
    }
    upgrade?.let { (c, back) ->
        UpgradeDialog(engine, c, back, { upgrade = null }, { id, noChange ->
            upgrade = null; tab = 0
            if (back) selectContainer(id)
            else {
                selected = c.id
                val latest = engine.upgradeTasks.value.firstOrNull { it.containerId == c.id }
                upgradeNotice = when {
                    noChange || (latest?.state == "DONE" && latest.candidateId == c.id) -> "镜像摘要未变化，无需升级。"
                    latest?.state == "DONE" -> "升级任务完成，请从任务卡选择候选；共享数据内容不会自动回退。"
                    latest?.state == "FAILED" -> "升级任务失败，请查看任务卡、旧容器状态与日志。"
                    else -> "已创建后台升级任务；完成前仍保留旧容器，请查看任务卡。"
                }
            }
        })
    }
    val documentTransfer by engine.documentTransfers.state.collectAsStateWithLifecycle()
    val canShowPrompt = !covered && busy == 0 && archiveDialog == null &&
        importRequest == null && exportRequest == null && documentTransfer == null &&
        !pull && !newContainer && !importDialog && exportDialog == null && !imageIoBusy &&
        deletion == null && upgrade == null && deletePullId == null && lifecycleState == Lifecycle.State.RESUMED
    val showPull = canShowPrompt && promptCreateAfterPull && tab == 1 && pullCompletionNotices.isNotEmpty()
    CrashRecoveryPrompt(engine.crashRecovery, visible = canShowPrompt && !showPull,
        onReview = { settingsPage = SettingsPage.Volumes },
        onLogs = { logMode = "engine"; tab = 3 })
    if (showPull) {
        PullCompletionPrompt(pullCompletionNotices, images,
            onLater = { pullCompletionNotices = emptyList() },
            onDisable = {
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { uiSettings.setPromptCreateAfterPull(false) } }
                        .onSuccess { pullCompletionNotices = emptyList() }
                        .onFailure { error = "保存提示设置失败，请到设置中重试" }
                }
            },
            onCreate = { im ->
                pullCompletionNotices = emptyList()
                val live = engine.images.value.firstOrNull {
                    it.id == im.id && it.digest == im.digest && it.reference == im.reference
                }
                if (live == null) error = context.getString(R.string.ui_target_unavailable)
                else {
                    editImageId = live.id
                    editContainerId = null
                }
            })
    }
    deletion?.let { d ->
        var plan by remember(d) { mutableStateOf<ContainerDeletion?>(null) }
        var checked by remember(d) { mutableStateOf(false) }
        var auditFailed by remember(d) { mutableStateOf(false) }
        val volumes by engine.volumes.collectAsStateWithLifecycle()
        LaunchedEffect(d) {
            if (!d.first) {
                try { plan = engine.previewDeletion(d.second) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { auditFailed = true }
            }
        }
        ConfirmDialog(title = if (d.first) context.getString(R.string.action_delete_image) else context.getString(R.string.action_delete_container),
            subtitle = if (d.first) images.find { it.id == d.second }?.reference else containers.find { it.id == d.second }?.name,
            text = if (d.first) context.getString(R.string.action_delete_image_hint) else context.getString(R.string.action_delete_container_hint),
            confirmLabel = context.getString(R.string.action_delete), danger = true,
            onConfirm = {
                val cleanup = if (checked) plan else null
                deletion = null
                run {
                    if (d.first) engine.removeImage(d.second)
                    else {
                        engine.removeContainer(d.second, cleanup)
                        if (selected == d.second) selected = null
                    }
                }
            },
            onDismiss = { deletion = null },
            extra = {
                if (!d.first) {
                    val sources = plan?.removable?.keys.orEmpty()
                    CheckRow(context.getString(R.string.action_delete_sources), checked, { checked = it }, enabled = sources.isNotEmpty())
                    when {
                        auditFailed -> Hint(context.getString(R.string.action_sources_unavailable))
                        plan == null -> Hint(context.getString(R.string.action_sources_checking))
                        sources.isEmpty() -> Hint(context.getString(R.string.action_sources_none))
                        else -> {
                            Hint(context.getString(R.string.action_sources_scope), tone = if (checked) Tone.Danger else null)
                            sources.forEach { mount ->
                                val source = if (mount.sourceKind == MountSource.VOLUME) {
                                    volumes.find { it.id == mount.sourceId }?.name ?: mount.sourceId
                                } else mount.sourcePath
                                Text("${mount.target}  ·  $source", color = Ds.colors.textSecondary, style = Ds.monoSmall)
                            }
                        }
                    }
                }
            })
    }
}
