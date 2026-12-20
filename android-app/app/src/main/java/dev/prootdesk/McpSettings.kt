package dev.prootdesk

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.DsField
import dev.prootdesk.ui.DsMenuItem
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.DsIconButton
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.ProgressLine
import dev.prootdesk.ui.Segmented
import dev.prootdesk.ui.StatusLed
import dev.prootdesk.ui.SwitchRow
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Display-only grouping of the per-tool switches; the permission model itself is per feature. */
private fun mcpGroup(feature: McpFeature): Int = when (feature.name.substringBefore('_')) {
    "IMAGES", "IMAGE" -> R.string.mcp_group_images
    "CONTAINERS", "CONTAINER" -> R.string.mcp_group_containers
    "VOLUMES", "VOLUME", "MOUNTS", "MAPPING" -> R.string.mcp_group_volumes
    "PULLS", "PULL" -> R.string.mcp_group_pulls
    "UPGRADES", "UPGRADE" -> R.string.mcp_group_upgrades
    "LOGS" -> R.string.mcp_group_logs
    "DOWNLOAD" -> R.string.mcp_group_downloads
    "TERMINALS", "TERMINAL" -> R.string.mcp_group_terminal
    "FILES", "FILE" -> R.string.mcp_group_files
    "TRANSFER" -> R.string.mcp_group_transfer
    else -> R.string.mcp_group_other
}

/** Home shortcut uses the same host operations and persisted choices as the settings page. */
@Composable
internal fun McpQuickControls(engine: Engine, onConfigure: () -> Unit, onError: (String) -> Unit) {
    val context = LocalContext.current
    val host = remember(context, engine) { runCatching { McpHost.get(context, engine) }.getOrNull() }
    if (host == null) {
        DsButton(context.getString(R.string.mcp_quick_unavailable), onConfigure, Modifier.fillMaxWidth(), kind = ButtonKind.Outline, icon = DsIcons.Network)
        return
    }
    val settings by host.access.settings.collectAsState()
    val running by host.running.collectAsState()
    val cleaning by host.cleaningUp.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SwitchRow(context.getString(R.string.mcp_service), running, { enabled ->
                if (!busy) {
                    busy = true
                    scope.launch {
                        try { withContext(Dispatchers.IO) { if (enabled) host.start() else host.stop() } }
                        catch (e: Exception) {
                            if (e is CancellationException) throw e
                            onError(context.getString(McpSetting.toggle(enabled).failure(e)))
                        }
                        finally { busy = false }
                    }
                }
            }, Modifier.weight(1f), summary = context.getString(McpUiState.serviceLabel(running, cleaning)),
                enabled = !busy && !cleaning && (running || settings.authMode != McpAuthMode.REVOKED))
            DsButton(context.getString(R.string.mcp_configure), onConfigure, kind = ButtonKind.Outline, icon = DsIcons.Settings)
        }
        Hint(context.getString(McpUiState.savedServiceLabel(settings.autoStartOnOpen)))
        if (settings.authMode == McpAuthMode.REVOKED) Hint(context.getString(R.string.mcp_revoke_hint), tone = Tone.Warn)
    }
}

internal fun mcpLocalEndpoint(port: Int) = "http://127.0.0.1:$port/mcp"

/** Saved preferences never substitute for a real listener, including after a failed operation. */
internal fun mcpTopBarLabel(running: Boolean, cleaning: Boolean, requested: Boolean?, failed: Boolean): Int = when {
    cleaning -> when {
        failed -> R.string.mcp_top_failed_cleaning
        running -> R.string.mcp_top_paused_cleaning
        else -> R.string.mcp_top_cleaning
    }
    requested == true -> R.string.mcp_top_starting
    requested == false -> R.string.mcp_top_stopping
    failed -> if (running) R.string.mcp_top_failed_running else R.string.mcp_top_failed_stopped
    running -> R.string.mcp_top_running
    else -> R.string.mcp_top_stopped
}

internal fun mcpPermissionOptions(row: McpPermissionRow): List<Pair<McpPermission, Int>> = buildList {
    add(McpPermission.OFF to R.string.mcp_segment_off)
    if (row.read) add(McpPermission.READ_ONLY to R.string.mcp_segment_ro)
    if (row.write) add(McpPermission.READ_WRITE to R.string.mcp_segment_rw)
}

/** Compact top-bar service control; the adjacent status target always opens local MCP settings. */
@Composable
internal fun McpTopBarControl(engine: Engine, onSettings: () -> Unit, onError: (String) -> Unit) {
    val context = LocalContext.current
    val host = remember(context, engine) { runCatching { McpHost.get(context, engine) }.getOrNull() }
    val colors = Ds.colors
    if (host == null) {
        DsIconButton(DsIcons.Network, context.getString(R.string.mcp_top_unavailable), onSettings, tint = colors.warn)
        return
    }
    val settings by host.access.settings.collectAsState()
    val running by host.running.collectAsState()
    val cleaning by host.cleaningUp.collectAsState()
    val scope = rememberCoroutineScope()
    var requestedState by remember(host) { mutableStateOf<Boolean?>(null) }
    var failed by remember(host) { mutableStateOf(false) }
    val busy = requestedState != null
    val enabled = !busy && !cleaning && (running || settings.authMode != McpAuthMode.REVOKED)
    val stateLabel = context.getString(mcpTopBarLabel(running, cleaning, requestedState, failed))
    val ink = when {
        failed -> colors.danger
        busy || cleaning -> colors.warn
        running -> colors.ok
        else -> colors.textSecondary
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        DsIconButton(DsIcons.Power, context.getString(if (running) R.string.mcp_top_stop_action else R.string.mcp_top_start_action, stateLabel), {
            if (enabled) {
                val turnOn = !running
                failed = false
                requestedState = turnOn
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { if (turnOn) host.start() else host.stop() }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        failed = true
                        onError(context.getString(McpSetting.toggle(turnOn).failure(e)))
                    } finally {
                        failed = failed && (host.running.value != turnOn)
                        requestedState = null
                    }
                }
            }
        }, enabled = enabled, tint = ink)
        Column(
            Modifier.widthIn(max = 112.dp).heightIn(min = 48.dp).clip(Ds.controlShape)
                .clickable(role = Role.Button, onClickLabel = context.getString(R.string.mcp_open_settings), onClick = onSettings)
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(context.getString(R.string.mcp_abbreviation), color = colors.text, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            Text(stateLabel, color = ink, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Local UI is the only security-management surface. Never register these actions as MCP tools. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun McpSettings(engine: Engine, onError: (String) -> Unit) {
    val colors = Ds.colors
    val context = LocalContext.current
    var attempt by remember(context, engine) { mutableStateOf(0) }
    val hostResult = remember(context, engine, attempt) { runCatching { McpHost.get(context, engine) } }
    val host = hostResult.getOrNull()
    if (host == null) {
        Panel(Modifier.padding(Ds.gutter)) {
            Callout(context.getString(R.string.mcp_settings_unavailable), tone = Tone.Danger)
            DsButton(context.getString(R.string.mcp_reload), { attempt++ }, icon = DsIcons.RefreshCw)
        }
        return
    }
    val settings by host.access.settings.collectAsState()
    val running by host.running.collectAsState()
    val cleaning by host.cleaningUp.collectAsState()
    val scope = rememberCoroutineScope()
    val stopPending by host.stopPending.collectAsState()
    val editor = remember(host) { McpSettingsEditor(settings) }
    val busy = editor.busy
    var expanded by remember { mutableStateOf(emptySet<Int>()) }
    var feedback by remember { mutableStateOf<Int?>(null) }
    var confirmation by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<Int?>(null) }
    var toolQuery by remember { mutableStateOf("") }
    var editingToken by remember { mutableStateOf(false) }
    fun perform(setting: McpSetting, onSuccess: () -> Unit = {}, action: () -> Unit) {
        editor.perform(scope, setting, onFailure = { resource ->
            val message = context.getString(resource)
            runCatching { android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show() }
            onError(message)
        }, onSuccess = onSuccess, save = action)
    }
    val allRows = remember(host) { permissionRows(host.tools) }
    val configuration = LocalConfiguration.current
    val groups = remember(allRows, context, configuration, toolQuery) {
        allRows.filter { row ->
            toolQuery.isBlank() || row.tools.any { tool ->
                val description = context.getString(mcpToolTitleRes(tool.name)) + " " + context.getString(mcpToolDescriptionRes(tool.name))
                McpUiState.toolMatches(tool, context.getString(mcpGroup(row.feature)), description, toolQuery)
            }
        }.groupBy { mcpGroup(it.feature) }
    }
    val granted = host.tools.count { settings.permits(it.feature, it.operation) }
    fun showPermissionFeedback(message: Int) {
        feedback = message
        runCatching { android.widget.Toast.makeText(context, context.getString(message), android.widget.Toast.LENGTH_SHORT).show() }
    }
    fun propose(label: String, rows: List<McpPermissionRow>, mode: McpPermission) {
        if (busy) return
        val plan = McpPermissionPlan(settings, label, rows, mode)
        if (plan.changes.isEmpty()) showPermissionFeedback(R.string.permission_unchanged)
        else { feedback = null; editor.clearError(); editor.preview = plan }
    }
    val available = host.tools.count { McpUiState.available(settings, it, running, cleaning) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(Ds.gutter), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "status") {
            Panel(tone = if (running) Tone.Ok else null, spacing = 10.dp) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatusLed(if (running) colors.ok else colors.idle, lit = running, pulsing = cleaning, size = 12.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(context.getString(McpUiState.serviceLabel(running, cleaning)), color = colors.text, style = MaterialTheme.typography.titleMedium)
                        Text(context.getString(if (settings.lan) R.string.mcp_lan_address else R.string.mcp_local_address, settings.port.toString()), color = colors.textSecondary, style = Ds.mono)
                    }
                    DsIconButton(DsIcons.Copy, context.getString(R.string.mcp_copy_address), {
                        val message = try {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("MCP URL", mcpLocalEndpoint(settings.port)))
                            if (settings.lan) R.string.mcp_copied_address_lan else R.string.mcp_copied_address
                        } catch (_: RuntimeException) {
                            R.string.mcp_copy_address_failed
                        }
                        runCatching { android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show() }
                    })
                    HelpButton(context.getString(R.string.mcp_service), context.getString(R.string.mcp_service_hint))
                }
                ProgressLine(busy)
                SwitchRow(context.getString(R.string.mcp_service), running, { enabled -> perform(McpSetting.toggle(enabled)) { if (enabled) host.start() else host.stop() } },
                    summary = context.getString(R.string.mcp_listener_summary),
                    enabled = !busy && !cleaning && (running || settings.authMode != McpAuthMode.REVOKED))
                SwitchRow(context.getString(R.string.mcp_auto_start), settings.autoStartOnOpen,
                    { autoStart -> perform(McpSetting.AUTO_START) { host.setAutoStartOnOpen(autoStart) } },
                    enabled = !busy && (settings.autoStartOnOpen || settings.authMode != McpAuthMode.REVOKED))
                if (stopPending) {
                    Callout(context.getString(R.string.mcp_stop_save_failed), tone = Tone.Danger)
                    DsButton(context.getString(R.string.mcp_retry_stop), { perform(McpSetting.STOP) { host.stop() } },
                        enabled = !busy && !cleaning, kind = ButtonKind.Outline, icon = DsIcons.RefreshCw)
                }
                editor.failureFor(McpSetting.START, McpSetting.AUTO_START)?.let {
                    Callout(context.getString(it), tone = Tone.Danger)
                }
                if (settings.authMode == McpAuthMode.REVOKED) Hint(context.getString(R.string.mcp_revoked_hint), tone = Tone.Warn)
                if (cleaning) Callout(context.getString(R.string.mcp_cleaning_hint), tone = Tone.Accent)
            }
        }
        item(key = "token") {
            Panel(spacing = 10.dp) {
                HelpHeading(context.getString(R.string.mcp_auth_heading),
                    listOf(R.string.mcp_token_policy, R.string.mcp_none_policy, R.string.mcp_cancellation_note)
                        .joinToString("\n\n") { context.getString(it) })
                Text(when (settings.authMode) {
                    McpAuthMode.NONE -> context.getString(R.string.mcp_auth_none)
                    McpAuthMode.TOKEN -> context.getString(R.string.mcp_auth_token)
                    McpAuthMode.REVOKED -> context.getString(R.string.mcp_auth_revoked)
                }, color = colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    DsButton(context.getString(R.string.mcp_token_edit), { editor.clearError(); editor.tokenDraft = ""; editingToken = true }, kind = ButtonKind.Outline, icon = DsIcons.KeyRound, enabled = !busy)
                    if (settings.authMode == McpAuthMode.TOKEN) DsButton(context.getString(R.string.mcp_token_copy), {
                        status = try {
                            val token = checkNotNull(host.access.tokenForLocalCopy())
                            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(context.getString(R.string.mcp_clipboard_label), token).apply {
                                if (android.os.Build.VERSION.SDK_INT >= 33) description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                            })
                            R.string.mcp_copied
                        } catch (_: RuntimeException) { R.string.mcp_copy_token_failed }
                    }, kind = ButtonKind.Tonal, icon = DsIcons.Copy, enabled = !busy)
                    DsButton(context.getString(R.string.mcp_revoke), { confirmation = "revoke" }, kind = ButtonKind.DangerGhost, icon = DsIcons.KeyRound, enabled = !busy)
                }
                status?.let { Callout(context.getString(it), tone = if (it == R.string.mcp_copy_token_failed) Tone.Danger else Tone.Ok) }
                editor.failureFor(McpSetting.REVOKE)?.let { Callout(context.getString(it), tone = Tone.Danger) }
                if (settings.authMode == McpAuthMode.NONE) {
                    Hint(context.getString(if (settings.lan) R.string.permission_noauth_lan else R.string.permission_none), tone = Tone.Warn)
                }
            }
        }
        item(key = "listener") {
            Panel(spacing = 10.dp) {
                HelpHeading(context.getString(R.string.mcp_listener_heading), context.getString(R.string.mcp_lan_warning))
                DsField(editor.port, { editor.port = it; editor.clearError() }, label = context.getString(R.string.mcp_port),
                    error = editor.failureFor(McpSetting.LISTENER)?.let { context.getString(it) }, enabled = !busy, mono = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    DsButton(context.getString(R.string.mcp_local_only), { perform(McpSetting.LISTENER) { host.access.configureListener(editor.port.toInt(), false) } }, kind = ButtonKind.Tonal, icon = DsIcons.Lock, enabled = !busy)
                    DsButton(context.getString(R.string.mcp_enable_lan), { confirmation = "lan" }, kind = ButtonKind.Outline, icon = DsIcons.Globe, enabled = !busy)
                }
                Hint(context.getString(R.string.permission_lan), tone = Tone.Warn)
            }
        }
        item(key = "origins") {
            Panel(spacing = 10.dp) {
                HelpHeading(context.getString(R.string.mcp_origins_heading), context.getString(R.string.mcp_origins_hint))
                DsField(editor.origins, { editor.origins = it; editor.clearError() }, label = context.getString(R.string.mcp_origins_label),
                    error = editor.failureFor(McpSetting.ORIGINS)?.let { context.getString(it) },
                    enabled = !busy, mono = true, singleLine = false, minLines = 1)
                DsButton(context.getString(R.string.mcp_origins_save), { confirmation = "origins" }, kind = ButtonKind.Tonal, icon = DsIcons.Save, enabled = !busy)
            }
        }
        item(key = "permissions-head") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HelpHeading(context.getString(R.string.permission_title),
                        listOf(R.string.permission_bulk_help, R.string.mcp_tool_warning, R.string.mcp_cancellation_note)
                            .joinToString("\n\n") { context.getString(it) }, Modifier.weight(1f))
                    if (toolQuery.isBlank()) PermissionMenu(R.string.permission_batch, !busy) { mode ->
                        propose(context.getString(R.string.permission_all), allRows, mode)
                    }
                }
                Hint(context.getString(R.string.permission_counts, granted, host.tools.size, available))
                Hint(context.getString(R.string.permission_risk), tone = Tone.Warn)
                editor.failureFor(McpSetting.PERMISSIONS)?.let { Callout(context.getString(it), tone = Tone.Danger) }
                feedback?.let { message -> Callout(context.getString(message),
                    tone = if (message == R.string.permission_failed) Tone.Danger else Tone.Accent,
                    onDismiss = { feedback = null }) }
                DsField(toolQuery, { toolQuery = it }, label = context.getString(R.string.mcp_search_label),
                    placeholder = context.getString(R.string.permission_search),
                    trailing = if (toolQuery.isNotEmpty()) {
                        { DsIconButton(DsIcons.X, context.getString(R.string.mcp_search_clear), { toolQuery = "" }) }
                    } else null)
                if (toolQuery.isNotBlank()) Hint(context.getString(if (groups.isEmpty()) R.string.permission_none_results else R.string.permission_clear_search))
            }
        }
        groups.forEach { (group, rows) ->
            val searching = toolQuery.isNotBlank()
            val open = searching || group in expanded
            item(key = "group-$group") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val title = context.getString(group)
                    val tools = rows.flatMap { it.tools }
                    val count = tools.count { settings.permits(it.feature, it.operation) }
                    Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(enabled = !searching, role = Role.Button,
                        onClickLabel = context.getString(if (open) R.string.permission_hide else R.string.permission_open, title)) {
                        expanded = if (open) expanded - group else expanded + group
                    }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!searching) Icon(if (open) DsIcons.ChevronDown else DsIcons.ChevronRight, null, tint = colors.textSecondary)
                        Text(title, Modifier.weight(1f), color = colors.text, style = MaterialTheme.typography.titleSmall)
                        Text(context.getString(R.string.permission_group_count, count, tools.size), color = colors.textMuted, style = MaterialTheme.typography.labelSmall)
                    }
                    if (!searching) PermissionMenu(R.string.permission_group, !busy) { mode -> propose(title, rows, mode) }
                }
            }
            if (open) items(rows, key = { "permission-${it.feature.name}" }) { row ->
                val title = context.getString(if (row.tools.size > 1) R.string.permission_create else mcpToolTitleRes(row.tools.single().name))
                val permission = row.mode(settings)
                val options = mcpPermissionOptions(row).map { (mode, label) -> mode to context.getString(label) }
                Column(Modifier.fillMaxWidth().clip(Ds.controlShape).background(colors.surface).border(1.dp, colors.border, Ds.controlShape)
                    .padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(title, color = colors.text, style = MaterialTheme.typography.titleSmall)
                            if (row.tools.size == 1) Text(row.tools.single().name, color = colors.textMuted, style = Ds.monoSmall)
                        }
                        if (row.destructive) Icon(DsIcons.TriangleAlert, context.getString(R.string.mcp_operation_destructive), tint = colors.danger)
                        HelpButton(title, row.tools.joinToString("\n\n") { tool ->
                            tool.name + "\n" + context.getString(mcpToolDescriptionRes(tool.name)) + "\n" +
                                context.getString(McpUiState.toolStatus(settings, tool, running, cleaning))
                        })
                    }
                    if (row.tools.size > 1) Hint(context.getString(R.string.permission_create_hint))
                    Segmented(options, permission, { next ->
                        if (next != permission) {
                            if (next == McpPermission.READ_WRITE ||
                                (row.feature == McpFeature.CONTAINER_BACKUP && next == McpPermission.READ_ONLY)
                            ) propose(title, listOf(row), next)
                            else {
                                feedback = null
                                perform(McpSetting.PERMISSIONS) { host.access.setPermission(row.feature, next) }
                            }
                        }
                    }, enabled = !busy, compact = true)
                }
            }
        }
        item(key = "transfer-note") {
            HelpHeading(context.getString(R.string.permission_transfer), context.getString(R.string.mcp_transfers_note))
        }
    }
    if (editingToken) {
        val valid = McpAccessStore.isValidToken(editor.tokenDraft)
        DsDialog(title = context.getString(R.string.mcp_token_title), subtitle = context.getString(R.string.mcp_token_subtitle), onDismiss = {
            if (!busy) { editingToken = false; editor.tokenDraft = "" }
        }, buttons = {
            DsButton(context.getString(R.string.mcp_cancel), { editingToken = false; editor.tokenDraft = "" }, kind = ButtonKind.Ghost, enabled = !busy)
            DsButton(if (editor.tokenDraft.isEmpty()) context.getString(R.string.mcp_token_save_none) else context.getString(R.string.mcp_token_replace), {
                val replacement = editor.tokenDraft
                perform(McpSetting.TOKEN, onSuccess = {
                    editingToken = false
                    status = if (replacement.isEmpty()) R.string.mcp_saved_none else R.string.mcp_saved_token
                }) { host.access.setToken(replacement) }
            }, icon = DsIcons.Save, enabled = !busy && valid)
        }) {
            DsField(editor.tokenDraft, { editor.tokenDraft = it; editor.clearError() }, label = context.getString(R.string.mcp_token_field), enabled = !busy,
                error = if (!valid) context.getString(R.string.mcp_token_invalid) else editor.failureFor(McpSetting.TOKEN)?.let { context.getString(it) },
                helper = context.getString(R.string.mcp_token_hint),
                keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation())
            DsButton(context.getString(R.string.mcp_token_generate), { editor.tokenDraft = McpAccessStore.generateToken() }, kind = ButtonKind.Tonal, icon = DsIcons.RefreshCw, enabled = !busy)
            Hint(context.getString(R.string.mcp_token_generate_hint))
        }
    }
    editor.preview?.let { plan ->
        val single = plan.rows.singleOrNull()
        val mode = context.getString(when {
            single == null || plan.preset == McpPermission.OFF -> plan.preset.batchLabel()
            plan.preset == McpPermission.READ_WRITE -> R.string.mcp_segment_rw
            else -> R.string.mcp_segment_ro
        })
        val detail = buildList {
            if (single != null) add(single.tools.joinToString("\n\n") { it.name + "\n" + context.getString(mcpToolDescriptionRes(it.name)) })
            add(context.getString(R.string.permission_delta, plan.total, plan.before, plan.after, plan.writes))
            if (single == null && plan.after > 0) add(context.getString(if (plan.writes > 0) R.string.permission_full_warning else R.string.permission_read_warning))
            if (single == null && plan.changes[McpFeature.CONTAINER_BACKUP] == McpPermission.READ_ONLY) {
                add(context.getString(R.string.mcp_tool_desc_container_backup))
            }
            if (plan.after > 0 && plan.expected.authMode == McpAuthMode.NONE) {
                add(context.getString(if (plan.expected.lan) R.string.permission_noauth_lan else R.string.permission_none))
            }
            add(context.getString(R.string.permission_interrupt))
            editor.failureFor(McpSetting.PERMISSIONS)?.let { add(context.getString(it)) }
        }.joinToString("\n\n")
        ConfirmDialog(title = context.getString(R.string.permission_preview, plan.scope, mode), text = detail,
            confirmLabel = context.getString(R.string.permission_confirm), danger = plan.writes > 0, busy = busy,
            onDismiss = { if (!busy) editor.preview = null }, onConfirm = {
                var changed = false
                perform(McpSetting.PERMISSIONS, onSuccess = {
                    showPermissionFeedback(if (changed) R.string.permission_success else R.string.permission_unchanged)
                }) { changed = host.access.applyPermissions(plan.expected, plan.changes) }
            })
    }
    confirmation?.let { action ->
        val message = when (action) {
            "lan" -> context.getString(R.string.mcp_lan_confirm)
            "origins" -> context.getString(R.string.mcp_origins_confirm)
            else -> context.getString(R.string.mcp_revoke_confirm)
        }
        ConfirmDialog(title = context.getString(R.string.mcp_security_title), text = message, confirmLabel = context.getString(R.string.mcp_security_confirm), danger = action == "lan" || action == "revoke",
            onConfirm = {
                confirmation = null
                when (action) {
                    "lan" -> perform(McpSetting.LISTENER) { host.access.configureListener(editor.port.toInt(), true) }
                    "origins" -> perform(McpSetting.ORIGINS) {
                        host.access.setBrowserOrigins(editor.origins.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet())
                    }
                    else -> perform(McpSetting.REVOKE, onSuccess = { status = null }) { host.access.revokeToken() }
                }
            }, onDismiss = { confirmation = null })
    }
}

private fun McpPermission.batchLabel() = when (this) {
    McpPermission.OFF -> R.string.permission_off
    McpPermission.READ_ONLY -> R.string.permission_read
    McpPermission.READ_WRITE -> R.string.permission_all_on
}

@Composable
private fun PermissionMenu(label: Int, enabled: Boolean, onChoose: (McpPermission) -> Unit) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    Box {
        DsButton(context.getString(label), { open = true }, kind = ButtonKind.Tonal, compact = true, enabled = enabled)
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            McpPermission.entries.forEach { mode ->
                DsMenuItem(context.getString(mode.batchLabel()), { open = false; onChoose(mode) },
                    enabled = enabled, danger = mode == McpPermission.READ_WRITE)
            }
        }
    }
}
