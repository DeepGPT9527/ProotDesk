package dev.prootdesk

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.CheckRow
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsField
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.DsMenuItem
import dev.prootdesk.ui.FullScreenPage
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.LabeledValue
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.SectionTitle
import dev.prootdesk.ui.Segmented
import dev.prootdesk.ui.Tag
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class EditorSeed(
    val defaults: ImageDefaults, val name: String, val cmd: String, val env: String,
    val workdir: String, val ports: String, val mounts: List<MountRequest>,
    val originalMounts: List<VolumeMount>,
)

internal data class EditorOverrides(
    val name: String, val cmd: List<String>?, val env: Map<String, String>,
    val workdir: String, val ports: List<String>?, val mounts: List<MountRequest>,
)

/** Pure input rules. Error messages deliberately never interpolate Cmd or Env content. */
internal object EditorInput {
    fun reserved(key: String) = key.startsWith("PROOT_") || key == "PROOTDESK_DNS" || key == "LD_LIBRARY_PATH"

    fun seed(defaults: ImageDefaults, metadata: JSONObject?, mounts: List<VolumeMount>, name: String): EditorSeed {
        val effectiveEnv = LinkedHashMap(defaults.env)
        metadata?.optJSONObject("env")?.let { j -> j.keys().forEach { effectiveEnv[it] = j.getString(it) } }
        val command = metadata?.optJSONArray("cmd") ?: JSONArray(defaults.cmd)
        val workdir = metadata?.optString("workdir").orEmpty().ifBlank { defaults.workdir }
        val ports = metadata?.optJSONArray("portsOverride")?.let { a ->
            (0 until a.length()).map { a.getString(it) }
        } ?: defaults.ports
        return EditorSeed(defaults, metadata?.optString("name")?.ifBlank { name } ?: name,
            command.toString(), effectiveEnv.entries.joinToString("\n") { "${it.key}=${it.value}" },
            workdir, ports.joinToString("\n"),
            if (metadata == null) defaults.volumeTargets.map { MountRequest(it) }
            else mounts.map { it.request() }, mounts)
    }

    /** Strict JSON string-array parser; unlike the legacy parser, [] is a valid override. */
    fun argv(raw: String): List<String>? {
        if (raw.isBlank()) return null
        var pos = 0
        fun fail(): Nothing = throw IllegalArgumentException("Cmd 必须是 JSON 字符串数组；可填 []，或留空继承")
        fun space() { while (pos < raw.length && raw[pos] in " \t\r\n") pos++ }
        fun expect(c: Char) { space(); if (pos >= raw.length || raw[pos++] != c) fail() }
        fun string(): String {
            expect('"')
            val out = StringBuilder()
            while (pos < raw.length) {
                val c = raw[pos++]
                if (c == '"') {
                    if (out.contains('\u0000')) throw IllegalArgumentException("Cmd 参数不能包含 NUL 字符")
                    return out.toString()
                }
                if (c < ' ') fail()
                if (c != '\\') { out.append(c); continue }
                if (pos == raw.length) fail()
                out.append(when (raw[pos++]) {
                    '"' -> '"'; '\\' -> '\\'; '/' -> '/'; 'b' -> '\b'; 'f' -> '\u000c'
                    'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'
                    'u' -> {
                        if (pos + 4 > raw.length) fail()
                        val value = raw.substring(pos, pos + 4).takeIf { s -> s.all { it in "0123456789abcdefABCDEF" } }?.toIntOrNull(16) ?: fail()
                        pos += 4; value.toChar()
                    }
                    else -> fail()
                })
            }
            fail()
        }
        expect('['); space()
        val values = mutableListOf<String>()
        if (pos < raw.length && raw[pos] == ']') pos++
        else {
            while (true) {
                values.add(string()); space()
                if (pos >= raw.length) fail()
                when (raw[pos++]) { ']' -> break; ',' -> Unit; else -> fail() }
            }
        }
        space(); if (pos != raw.length) fail()
        return values
    }

    fun environment(defaults: Map<String, String>, raw: String): Map<String, String> {
        val entered = linkedMapOf<String, String>()
        raw.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            require(line.contains('=')) { "Env 每行须为 KEY=VALUE" }
            val key = line.substringBefore('=')
            val value = line.substringAfter('=')
            require(key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && !value.contains('\u0000')) { "Env 变量名无效或值包含 NUL 字符" }
            require(!entered.containsKey(key)) { "Env 变量名不能重复" }
            require(!reserved(key) || defaults[key] == value) { "运行时保留变量不可新增或修改，请恢复镜像默认值" }
            entered[key] = value
        }
        require(defaults.filterKeys(::reserved).all { (key, value) -> entered[key] == value }) {
            "运行时保留变量不可删除或修改，请恢复镜像默认值"
        }
        // Removing an image Env line means inherit, not unset. Only differences are persisted.
        return ConfigEdits.envOverrides(defaults, entered)
    }

    fun mountTarget(raw: String): String {
        val text = raw.trim()
        require(text.isNotEmpty()) { "请输入容器内挂载目标" }
        return MountRules.target(if (text.startsWith('/')) text else "/$text")
    }

    fun sameSource(request: MountRequest, old: VolumeMount): Boolean {
        if (request.sourceId != old.sourceId || request.sourceKind != old.sourceKind || request.kind != old.kind) return false
        if (request.sourceKind != MountSource.WORKSPACE) return request.sourcePath == old.sourcePath
        // New rows can be incomplete while typing; source identity checks must not crash composition.
        val entered = runCatching { MountRules.workspacePath(request.sourcePath) }.getOrNull() ?: return false
        val previous = runCatching { MountRules.workspacePath(old.sourcePath) }.getOrNull() ?: return false
        return entered == previous
    }

    fun mounts(requests: List<MountRequest>, original: List<VolumeMount>): List<MountRequest> {
        val normalized = requests.map {
            it.copy(target = mountTarget(it.target), sourcePath =
                if (it.sourceKind == MountSource.WORKSPACE) MountRules.workspacePath(it.sourcePath) else it.sourcePath)
        }
        MountRules.validate(normalized)
        normalized.forEach { request ->
            original.forEach { old ->
                val target = MountRules.target(old.target)
                val overlaps = request.target == target || request.target.startsWith("$target/") || target.startsWith("${request.target}/")
                require(!overlaps || (request.target == target && sameSource(request, old))) {
                    "原挂载目录必须复用原来源及类型，不能用其他卷、目录或文件覆盖；这会隐藏旧数据"
                }
            }
        }
        return normalized
    }

    fun overrides(seed: EditorSeed, name: String, cmd: String, env: String, workdir: String,
        ports: String, mounts: List<MountRequest>): EditorOverrides {
        require(name.isNotBlank() && !name.contains('\u0000')) { "请输入有效容器名称" }
        val command = argv(cmd)?.let { ConfigEdits.cmdOverride(seed.defaults.cmd, it) }
        val vars = environment(seed.defaults.env, env)
        val cwd = ConfigEdits.workdirOverride(seed.defaults.workdir, workdir)
        RuntimeRules.workdir(seed.defaults.workdir, cwd)
        // An empty list explicitly hides suggested ports; equal defaults remain inherited.
        val declared = ConfigEdits.ports(ports)
        val defaultPorts = ConfigEdits.ports(seed.defaults.ports.joinToString(" "))
        val portOverride = declared.takeUnless { it.toSet() == defaultPorts.toSet() }
        return EditorOverrides(name.trim(), command, vars, cwd, portOverride, mounts(mounts, seed.originalMounts))
    }
}

internal data class EditorMountRow(val key: Int, val request: MountRequest)

internal class ConfigurationDraft(val session: String) {
    val seed = mutableStateOf<EditorSeed?>(null)
    val name = mutableStateOf("")
    val cmd = mutableStateOf("")
    val env = mutableStateOf("")
    val workdir = mutableStateOf("")
    val ports = mutableStateOf("")
    val mounts = mutableStateOf<List<EditorMountRow>>(emptyList())
    val nextKey = mutableIntStateOf(0)

    fun dirty(): Boolean {
        val initial = seed.value ?: return false
        return initial.name != name.value || initial.cmd != cmd.value || initial.env != env.value ||
            initial.workdir != workdir.value || initial.ports != ports.value || initial.mounts != mounts.value.map { it.request }
    }
}

@Composable
fun ConfigurationEditor(engine: Engine, image: ImageRecord?, container: ContainerRecord?,
    onDismiss: () -> Unit, onFinished: (String) -> Unit) {
    val volumes by engine.volumes.collectAsStateWithLifecycle()
    val containers by engine.containers.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val objectId = container?.id ?: image?.id
    val drafts = rememberUiDrafts()
    val context = LocalContext.current
    val session = rememberSaveable(objectId) { java.util.UUID.randomUUID().toString() }
    var wasEditing by rememberSaveable(session) { mutableStateOf(false) }
    val draft = remember(session) {
        drafts.config?.takeIf { it.session == session } ?: ConfigurationDraft(session).also { drafts.config = it }
    }
    var seed by draft.seed
    var loadFailure by remember(engine, objectId) { mutableStateOf(false) }
    var retry by remember(engine, objectId) { mutableIntStateOf(0) }
    var name by draft.name
    var cmd by draft.cmd
    var env by draft.env
    var workdir by draft.workdir
    var ports by draft.ports
    var mounts by draft.mounts
    var nextKey by draft.nextKey
    var discard by remember { mutableStateOf(false) }
    var saving by remember(engine, objectId) { mutableStateOf(false) }
    var error by remember(engine, objectId) { mutableStateOf<String?>(null) }
    var pendingRestart by remember(engine, objectId) { mutableStateOf<EditorOverrides?>(null) }
    var removeMount by remember(engine, objectId) { mutableStateOf<EditorMountRow?>(null) }
    var repaired by remember(engine, objectId) { mutableStateOf(false) }
    val current = container?.let { c -> containers.find { it.id == c.id } }
    val transition = current?.state == Status.STARTING || current?.state == Status.STOPPING
    val missing = container != null && current == null
    val staleMounts = current != null && seed != null && current.mounts != seed?.originalMounts

    fun reload() {
        pendingRestart = null; removeMount = null
        seed = null; wasEditing = false; retry++
    }

    // An in-flight repair can finish during rotation. Never save a stale binding over its replacement.
    LaunchedEffect(current?.mounts, saving) {
        if (staleMounts && !saving && !draft.dirty()) reload()
    }

    LaunchedEffect(engine, objectId, retry) {
        if (seed != null) return@LaunchedEffect
        loadFailure = false
        error = if (wasEditing) context.getString(R.string.ui_draft_lost) else null
        try {
            val loaded = withContext(Dispatchers.IO) {
                if (container != null) EditorInput.seed(engine.containerDefaults(container.id), engine.editable(container.id),
                    engine.configuredMounts(container.id), container.name)
                else {
                    val im = image ?: error("未选择镜像")
                    EditorInput.seed(engine.imageDefaults(im.id), null, emptyList(),
                        im.reference.substringAfterLast('/').substringBefore(':').substringBefore('@').ifBlank { "container" })
                }
            }
            name = loaded.name; cmd = loaded.cmd; env = loaded.env; workdir = loaded.workdir; ports = loaded.ports
            mounts = loaded.mounts.mapIndexed { i, request -> EditorMountRow(i, request) }; nextKey = mounts.size
            seed = loaded; wasEditing = true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            withContext(Dispatchers.IO) { engine.clientEvent("读取配置失败：${e.javaClass.simpleName}", true) }
            loadFailure = true
        }
    }

    fun save(values: EditorOverrides, restartApproved: Boolean) {
        if (saving) return
        val original = seed?.originalMounts ?: return
        val latest = container?.let { c -> engine.containers.value.find { it.id == c.id } }
        if (container != null && latest == null) { error = "容器已不存在，不能保存"; return }
        if (latest != null && latest.mounts != original) {
            pendingRestart = null; error = context.getString(R.string.mapping_stale); return
        }
        if (latest?.state == Status.STARTING || latest?.state == Status.STOPPING) {
            error = "正在启动或停止，请等待状态稳定后保存"; return
        }
        if (latest?.state == Status.RUNNING && !restartApproved) { pendingRestart = values; return }
        saving = true; error = null; pendingRestart = null
        scope.launch {
            val id: String
            try {
                id = withContext(Dispatchers.IO) {
                    if (container != null) {
                        // Do not automatically start a container that stopped while confirmation was open.
                        val state = engine.containers.value.find { it.id == container.id }?.state
                            ?: throw IllegalStateException("容器已不存在")
                        check(state != Status.STARTING && state != Status.STOPPING)
                        check(state != Status.RUNNING || restartApproved)
                        engine.editAndRestart(container.id, values.cmd, values.env, values.workdir,
                            values.ports, values.mounts, restart = state == Status.RUNNING && restartApproved, name = values.name,
                            expectedMounts = original)
                        container.id
                    } else {
                        val imageId = image?.id ?: throw IllegalStateException("未选择镜像")
                        engine.create(imageId, values.name, values.cmd, values.env, values.workdir.ifBlank { null },
                            values.ports, values.mounts).also { engine.clientEvent("已创建容器配置") }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                withContext(Dispatchers.IO) { engine.clientEvent("保存配置失败：${e.javaClass.simpleName}", true) }
                error = if (e is MappingSourceUnavailable) context.getString(R.string.mapping_unavailable)
                else "保存失败（${e.javaClass.simpleName}）。请检查目录、挂载及运行状态；编辑失败会恢复旧配置，数据内容不自动回退。"
                return@launch
            } finally { saving = false }
            if (drafts.config === draft) drafts.config = null
            onFinished(id)
        }
    }

    val dismiss = {
        if (drafts.config === draft) drafts.config = null
        onDismiss()
    }
    val close: () -> Unit = {
        if (!saving) {
            if (draft.dirty()) discard = true else dismiss()
        }
    }
    if (discard) DiscardChangesDialog(dismiss) { discard = false }
    BackHandler(onBack = close)
    FullScreenPage(title = if (container == null) "创建容器" else "编辑容器配置", subtitle = container?.image ?: image?.reference.orEmpty(),
        onBack = close, backIcon = DsIcons.X, backDescription = "取消并关闭", progress = saving,
        bottomBar = {
            if (staleMounts && !saving) Callout(context.getString(R.string.mapping_stale), tone = Tone.Warn)
            error?.let { Callout(it, Modifier.padding(bottom = 8.dp), tone = Tone.Danger) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsButton("取消", close, Modifier.weight(1f), kind = ButtonKind.Outline, enabled = !saving)
                DsButton(if (saving) "保存中…" else if (container == null) "创建容器" else "保存", {
                    val initial = seed ?: return@DsButton
                    try {
                        val values = EditorInput.overrides(initial, name, cmd, env, workdir, ports, mounts.map { it.request })
                        error = null; save(values, restartApproved = false)
                    } catch (e: IllegalArgumentException) { error = e.message ?: "配置输入无效" }
                }, Modifier.weight(2f), icon = DsIcons.Check, busy = saving, enabled = seed != null && !transition && !missing && !staleMounts)
            }
        }) {
        val loaded = seed
        if (loaded == null) {
            Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (loadFailure) {
                    Callout("读取默认值或挂载元数据失败。为保护原配置，暂不允许保存。", tone = Tone.Danger)
                    DsButton("重新读取", { retry++ }, kind = ButtonKind.Tonal, icon = DsIcons.RefreshCw)
                } else CircularProgressIndicator(color = Ds.colors.accent)
            }
        } else {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(Ds.gutter), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (current != null || transition || missing) item(key = "state") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (repaired) Callout(context.getString(R.string.mapping_repaired), tone = Tone.Ok, onDismiss = { repaired = false })
                        if (current != null && current.mounts.any { it.sourceKind == MountSource.WORKSPACE }) {
                            MappingRepairPanel(engine, current, draft.dirty(), saving || staleMounts) { action ->
                                if (!saving && !draft.dirty()) {
                                    saving = true; error = null; repaired = false
                                    scope.launch {
                                        try {
                                            engine.repairMapping(current.id, action.old, action.replacement)
                                            repaired = true
                                            reload()
                                        } catch (e: Exception) {
                                            if (e is CancellationException) throw e
                                            error = context.getString(R.string.mapping_repair_failed)
                                        } finally { saving = false }
                                    }
                                }
                            }
                        }
                        if (current != null && !transition) {
                            DsButton("载入上次启动配置", {
                                saving = true
                                scope.launch {
                                    try {
                                        val old = withContext(Dispatchers.IO) {
                                            EditorInput.seed(loaded.defaults, engine.previousLaunchSettings(current.id),
                                                loaded.originalMounts, current.name)
                                        }
                                        if (!draft.dirty()) {
                                            name = old.name
                                            cmd = old.cmd
                                            env = old.env
                                            workdir = old.workdir
                                            ports = old.ports
                                            error = null
                                        }
                                    } catch (e: Exception) {
                                        if (e is CancellationException) throw e
                                        error = "没有可读取的上一份配置，当前配置已保留。"
                                    } finally { saving = false }
                                }
                            }, enabled = !saving && !draft.dirty())
                            Hint("载入上次保存前的名称、命令、环境变量、工作目录和端口。请核对后保存。挂载和文件保持不变。")
                        }
                        current?.let { StatusLine(it.state, it.exitCode) }
                        if (transition || missing) Callout(if (missing) "容器已不存在" else "启动/停止期间不能保存", tone = Tone.Danger)
                        else Hint("Cmd / Env 在启动主进程时生效：停止态保存后，下次启动使用；运行中保存需确认停止并重启，当前进程不会即时更新。")
                    }
                }
                item(key = "command") {
                    EditorSection("名称与命令") {
                        DsField(name, { name = it }, label = "容器名称", enabled = !saving, mono = true)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Entrypoint（镜像固定，只读）", color = Ds.colors.textMuted, style = androidx.compose.material3.MaterialTheme.typography.labelSmall)
                            SelectionContainer { Text(JSONArray(loaded.defaults.entrypoint).toString(), color = Ds.colors.textSecondary, style = Ds.mono) }
                        }
                        DsField(cmd, { cmd = it }, label = "Cmd · JSON argv", enabled = !saving, mono = true, singleLine = false, minLines = 2,
                            helper = "启动执行 Entrypoint + Cmd；只覆盖 Cmd，[] 表示不附加，留空继承。argv 不按空格拆分、不经 Shell；变量展开、管道或重定向需显式用 [\"sh\",\"-c\",\"命令\"]。")
                        ResetButton("恢复镜像 Cmd", !saving) { cmd = JSONArray(loaded.defaults.cmd).toString() }
                    }
                }
                item(key = "env") {
                    EditorSection("环境变量") {
                        DsField(env, { env = it }, label = "Env · 每行 KEY=VALUE", enabled = !saving, mono = true, singleLine = false, minLines = 3, maxLines = 8,
                            helper = "显示镜像默认值和现有覆盖，仅保存差异；删除默认行表示继承，不是 unset。值中的 = 会保留。")
                        Hint("PROOT_*、PROOTDESK_DNS、LD_LIBRARY_PATH 为保留变量：镜像中的值可查看，但不会控制运行时，不可改动。")
                        ResetButton("恢复镜像 Env", !saving) { env = loaded.defaults.env.entries.joinToString("\n") { "${it.key}=${it.value}" } }
                    }
                }
                item(key = "workdir") {
                    EditorSection("工作目录与端口") {
                        DsField(workdir, { workdir = it }, label = "Workdir · 绝对目录，留空继承", enabled = !saving, mono = true,
                            helper = "工作目录只决定进程从哪里执行，不是持久化目录；持久数据请配置下方挂载。")
                        DsField(ports, { ports = it }, label = "展示端口 · 如 8080/tcp、53/udp", enabled = !saving, mono = true, singleLine = false, minLines = 2,
                            helper = "可用换行、空格或逗号分隔多个 TCP/UDP 端口，省略协议默认 TCP。清空表示不展示端口。")
                        Callout("仅供界面展示/打开，不是 -p 映射，不会自动监听或修改服务配置。容器共享手机网络，请在服务内配置监听地址及端口。")
                        ResetButton("恢复镜像目录与端口", !saving) { workdir = loaded.defaults.workdir; ports = loaded.defaults.ports.joinToString("\n") }
                    }
                }
                item(key = "mounts-head") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SectionTitle("目录与文件挂载")
                        Hint("新容器预填镜像 VOLUME 目录建议；原容器保留全部来源（包括旧版 /data 与映射根文件）。已有挂载应复用原来源及类型，不要用其他来源覆盖旧数据。")
                        Hint("新空目录/文件会隐藏目标原内容；新来源可复制未挂载目标的初始内容。移除挂载或删除容器默认保留卷和映射根来源，卸载应用会清除所有数据。")
                        if (mounts.isEmpty()) Callout("无挂载：rootfs 内数据随容器删除。", tone = Tone.Warn)
                    }
                }
                items(mounts, key = { "mount-${it.key}" }) { row ->
                    val original = loaded.originalMounts.any { it.target == row.request.target && EditorInput.sameSource(row.request, it) }
                    EditorMount(engine, row.request, volumes, original, !saving, onChanged = { request ->
                        mounts = mounts.map { if (it.key == row.key) it.copy(request = request) else it }
                    }, onRemove = {
                        if (original) removeMount = row else mounts = mounts.filterNot { it.key == row.key }
                    })
                }
                item(key = "mount-add") {
                    DsButton("添加挂载", { mounts = mounts + EditorMountRow(nextKey++, MountRequest("")) }, Modifier.fillMaxWidth(),
                        kind = ButtonKind.Outline, icon = DsIcons.Plus, enabled = !saving)
                }
            }
        }
    }
    pendingRestart?.let { values ->
        ConfirmDialog(title = "停止并重启容器？",
            text = "容器正在运行。保存需要先停止主进程及命令会话，再以新配置重启，服务会暂时中断。失败将恢复旧配置，数据内容不自动回退。若容器已自行停止，保存不会自动启动。",
            confirmLabel = "确认停止并重启", confirmEnabled = !saving && !transition && !missing, dismissLabel = "返回编辑",
            onConfirm = { save(values, restartApproved = true) }, onDismiss = { pendingRestart = null })
    }
    removeMount?.let { row ->
        ConfirmDialog(title = "移除原挂载？", subtitle = row.request.target,
            text = "原来源（卷、映射目录或文件）仍会保留，目标将重新显示 rootfs 内的内容，不会迁移来源数据。原目标不能替换成其他来源或类型；需要保留数据时请取消并复用原挂载。",
            confirmLabel = "仅移除挂载", danger = true,
            onConfirm = { mounts = mounts.filterNot { it.key == row.key }; removeMount = null }, onDismiss = { removeMount = null })
    }
}

@Composable
private fun EditorSection(title: String, tone: Tone? = null, content: @Composable ColumnScope.() -> Unit) {
    Panel(tone = tone, spacing = 10.dp) {
        PanelHeading(title)
        content()
    }
}

@Composable
private fun ResetButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    DsButton(text, onClick, kind = ButtonKind.Ghost, icon = DsIcons.Undo2, enabled = enabled, compact = true)
}

@Composable
private fun EditorMount(engine: Engine, request: MountRequest, volumes: List<VolumeRecord>, original: Boolean, enabled: Boolean,
    onChanged: (MountRequest) -> Unit, onRemove: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var browse by remember { mutableStateOf(false) }
    val workspace = request.sourceKind == MountSource.WORKSPACE
    Panel(spacing = 10.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelHeading(if (original) "原挂载" else "新增挂载", Modifier.weight(1f))
            if (original) Tag("保留原来源", icon = DsIcons.Lock)
        }
        DsField(request.target, { onChanged(request.copy(target = it)) }, label = if (original) "原目标（保留）" else "容器内目标 · 可省略开头 /",
            placeholder = "app/data 或 etc/app.conf", enabled = enabled, readOnly = original, mono = true)
        if (!original) {
            val selection = when { !workspace -> "volume"; request.kind == MountKind.FILE -> "file"; else -> "directory" }
            Segmented(listOf("volume" to "命名卷", "directory" to "根来源目录", "file" to "根来源文件"), selection, { choice ->
                when (choice) {
                    "volume" -> if (workspace) onChanged(MountRequest(request.target))
                    "directory" -> if (!workspace || request.kind != MountKind.DIRECTORY) onChanged(MountRequest(request.target, sourceKind = MountSource.WORKSPACE, kind = MountKind.DIRECTORY))
                    else -> if (!workspace || request.kind != MountKind.FILE) onChanged(MountRequest(request.target, sourceKind = MountSource.WORKSPACE, kind = MountKind.FILE))
                }
            }, enabled = enabled)
        }
        if (workspace) {
            DsField(request.sourcePath, { onChanged(request.copy(sourcePath = it)) },
                label = if (request.kind == MountKind.FILE) "映射根内的单个文件 → 容器内文件" else "映射根内的目录 → 容器内目录",
                placeholder = if (request.kind == MountKind.FILE) "config/app.conf" else "data", enabled = enabled, readOnly = original, mono = true,
                helper = "相对映射根的来源路径，不是手机或宿主绝对路径；禁止 / 开头、.. 和符号链接。映射根由应用管理，可在设置里创建或导入来源。")
            if (!original) DsButton(if (request.kind == MountKind.FILE) "选择已有文件" else "选择已有目录", { browse = true },
                kind = ButtonKind.Tonal, icon = DsIcons.FolderOpen, enabled = enabled, compact = true)
        } else {
            val volume = volumes.find { it.id == request.sourceId }
            val label = if (request.sourceId.isEmpty()) "新建命名卷（目录）" else "${volume?.name ?: "原卷"} · ${request.sourceId.take(8)}"
            if (original) LabeledValue("数据卷", label)
            else Box {
                DsButton(label, { menu = true }, Modifier.fillMaxWidth(), kind = ButtonKind.Outline, icon = DsIcons.Database, enabled = enabled)
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DsMenuItem("新建命名卷（目录）", { onChanged(MountRequest(request.target)); menu = false }, icon = DsIcons.Plus)
                    volumes.forEach { v ->
                        val references = if (v.references < 0) LocalContext.current.getString(R.string.ui_unknown_references) else "${v.references} 配置引用"
                        DsMenuItem("${v.name} · ${v.id.take(8)} · $references", { onChanged(MountRequest(request.target, v.id, false)); menu = false }, icon = DsIcons.Database)
                    }
                }
            }
        }
        if (!original && !workspace && request.sourceId.isEmpty()) {
            DsField(request.volumeName, { onChanged(request.copy(volumeName = it)) },
                label = "卷名称（可选）", placeholder = "留空自动命名", enabled = enabled,
                error = if (request.volumeName.trim().length > 64) "卷名称最多 64 个字符" else null)
        }
        if (!original && (workspace || request.sourceId.isEmpty())) {
            CheckRow(if (request.kind == MountKind.FILE) "新来源复制未挂载目标的初始文件" else "新来源复制未挂载目录的初始内容",
                request.copyInitial, { onChanged(request.copy(copyInitial = it)) }, enabled = enabled)
            if (workspace) Hint("已有来源直接复用，不覆盖；只有来源不存在时才复制或创建对应类型的空来源。")
            if (!request.copyInitial) Callout(if (request.kind == MountKind.FILE) "新空文件会隐藏目标文件原内容。" else "新空目录/卷会隐藏目标目录原内容。", tone = Tone.Warn)
        } else Hint("复用原来源，不复制或迁移内容。共享同一来源的容器会共享数据。")
        DsButton("移除此挂载", onRemove, kind = ButtonKind.DangerGhost, icon = DsIcons.Trash2, enabled = enabled, compact = true)
    }
    if (browse) MappingSourcePicker(engine, request.kind, onSelected = { entry ->
        onChanged(request.copy(sourceKind = MountSource.WORKSPACE, sourceId = "", sourcePath = entry.path, kind = entry.kind, copyInitial = false))
        browse = false
    }, onDismiss = { browse = false })
}
