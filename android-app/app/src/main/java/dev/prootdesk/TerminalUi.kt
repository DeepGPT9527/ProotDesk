package dev.prootdesk

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.DsField
import dev.prootdesk.ui.DsIconButton
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.DsMenuItem
import dev.prootdesk.ui.FullScreenPage
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Native Compose terminal transcript. It is a basic interactive terminal, not a full VT/TUI emulator. */
@Composable
internal fun TerminalUi(engine: Engine, container: ContainerRecord, onDismiss: () -> Unit, onError: (String) -> Unit, nativeState: NativeTerminalUiState) {
    val context = LocalContext.current
    val sessions by engine.terminalSessions.collectAsStateWithLifecycle()
    val rows = sessions.filter { it.containerId == container.id }
    val containers by engine.containers.collectAsStateWithLifecycle()
    val running = containers.any { it.id == container.id && it.state == Status.RUNNING }
    val scope = rememberCoroutineScope()
    var channelAttempt by remember(nativeState, container.id) { mutableIntStateOf(0) }
    val channelResult = remember(nativeState, container.id, channelAttempt) { acquireTerminalChannelSafely { nativeState.channel(container.id) } }
    val channel = channelResult.getOrNull()
    val fallbackQueue = remember(nativeState, container.id) { TerminalInputQueue().apply { close() } }
    val inputQueue = channel?.inputQueue ?: fallbackQueue
    val drafts = nativeState.drafts
    val binding = channel?.binding ?: remember(nativeState, container.id) { TerminalBinding() }
    val draftVersion by drafts.changes.collectAsStateWithLifecycle()
    // Keep command text and output out of Android saved state.
    var selected by rememberSaveable(container.id) { mutableStateOf<String?>(null) }
    var freshEntry by rememberSaveable(container.id) { mutableStateOf(true) }
    var opening by remember { mutableStateOf(false) }
    var shellPreset by remember { mutableStateOf("/bin/sh") }
    var customShell by remember { mutableStateOf("") }
    var customShellEnabled by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var closeConfirm by remember { mutableStateOf<String?>(null) }
    var newSession by remember { mutableStateOf(false) }
    var shellMenu by remember { mutableStateOf(false) }
    var shellCustomError by remember { mutableStateOf<String?>(null) }
    var outputText by remember(selected) { mutableStateOf("") }
    var outputTrimmed by remember(selected) { mutableStateOf(false) }
    var outputUnsupported by remember(selected) { mutableStateOf(false) }
    var outputBytes by remember(selected) { mutableStateOf(0L) }
    var follow by remember(selected) { mutableStateOf(TerminalFollow()) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var readFailed by remember(selected) { mutableStateOf(false) }
    var readAttempt by remember(selected) { mutableIntStateOf(0) }
    val connectionResult = remember(nativeState, selected, readAttempt) { selected?.let { id -> runCatching { nativeState.connection(id) } } }
    val connection = connectionResult?.getOrNull()
    var sending by remember(selected) { mutableStateOf(false) }
    var field by remember(selected) { mutableStateOf(TextFieldValue()) }
    var draftNotice by remember(selected) { mutableStateOf<TerminalNotice?>(null) }
    val current = rows.find { it.id == selected }
    val live = current?.state == "RUNNING"
    val boundSession by binding.boundSession.collectAsStateWithLifecycle()
    val input = TerminalInputState(
        editable = channel != null && live && !readFailed && boundSession == selected,
        sending = sending,
    )

    fun syncDraft(id: String) {
        val draft = drafts.get(id)
        if (field.text != draft.text) field = TextFieldValue(draft.text, TextRange(draft.text.length))
        sending = draft.sending; draftNotice = draft.notice
    }
    fun editDraft(value: TextFieldValue) {
        val id = selected ?: return
        if (!input.editable || binding.sessionId != id) return
        val invalid = TerminalTextInput.problem(value.text)
        if (invalid == null) {
            if (value.text != field.text) drafts.edit(id, value.text)
            field = value
        } else drafts.notice(id, invalid)
        syncDraft(id)
    }
    fun failureDetail(e: Exception): String? = when (e) {
        is ShellUnavailable -> context.getString(when (e.problem) {
            ShellProblem.MISSING -> R.string.term_shell_missing
            ShellProblem.NOT_EXECUTABLE -> R.string.term_shell_not_executable
        })
        else -> e.message
    }
    fun report(e: Exception, operation: String) {
        val message = failureDetail(e)?.takeIf { it.isNotBlank() }?.let { context.getString(R.string.term_failure, operation, JournalStore.sanitize(it).take(260)) }
            ?: context.getString(R.string.term_failure, operation, e.javaClass.simpleName)
        error = message; onError(message)
    }
    LaunchedEffect(selected, draftVersion) { selected?.let { syncDraft(it) } }
    LaunchedEffect(container.id, channel) {
        if (channel == null) return@LaunchedEffect
        val known = engine.terminalSessions.value.filter { it.containerId == container.id }
        val entry = terminalEntry(known, selected, binding.sessionId, freshEntry, running)
        freshEntry = false
        selected = entry.sessionId
        if (entry.launchDefault && !opening) {
            opening = true
            try { selected = withContext(Dispatchers.IO) { engine.openTerminal(container.id, "/bin/sh", 24, 80, "dumb") } }
            catch (e: Exception) { if (e is CancellationException) throw e; report(e, context.getString(R.string.term_open_fail)) }
            finally { opening = false }
        }
    }
    LaunchedEffect(selected, readAttempt, channel) {
        if (channel == null) return@LaunchedEffect
        val id = selected ?: return@LaunchedEffect
        if (engine.terminalSessions.value.none { it.id == id && it.containerId == container.id }) return@LaunchedEffect
        if (binding.sessionId != id) binding.select(id)
        val epoch = binding.generation
        syncDraft(id)
        readFailed = false
        val stream = connection
        if (stream == null) { readFailed = true; return@LaunchedEffect }
        outputText = stream.buffer.text(); outputTrimmed = stream.buffer.truncated; outputUnsupported = stream.buffer.unsupported; outputBytes = stream.after
        try {
            while (true) {
                val output = withContext(Dispatchers.IO) { engine.readTerminalOutput(id, stream.after, 65536) }
                binding.requireCurrent(id, epoch)
                if (stream.accept(output)) {
                    outputText = stream.buffer.text()
                    outputTrimmed = outputTrimmed || stream.buffer.truncated
                    outputUnsupported = stream.buffer.unsupported
                    outputBytes = stream.after
                }
                if (output.closed && output.dataBase64.isEmpty()) break
                delay(if (output.dataBase64.isEmpty()) 120 else 25)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (binding.isCurrent(id, epoch)) { readFailed = true; report(e, context.getString(R.string.term_read_fail)) }
        }
    }

    // Capture the reading position before queueing. Never let a previous attachment scroll this one.
    suspend fun sendToPty(id: String, text: String, epoch: Long, revision: Long) {
        inputQueue.submit(id, text, epoch).await()
        if (binding.isCurrent(id, epoch)) follow = follow.confirmed(revision, text)
    }
    fun submitInput() {
        val id = selected ?: return
        if (!input.canSend(field.text) || drafts.get(id).sending || binding.sessionId != id) return
        TerminalTextInput.problem(field.text)?.let { drafts.notice(id, it); syncDraft(id); return }
        val epoch = binding.generation
        val revision = follow.revision
        val submission = runCatching { drafts.begin(id, epoch) }.getOrElse { e -> error = e.message; return }
        syncDraft(id)
        nativeState.scope.launch {
            try {
                // CR is the terminal Enter key. Nothing is appended to the transcript locally;
                // shell echo, when enabled by the guest, is the only displayed input echo.
                sendToPty(id, submission.text + "\r", epoch, revision)
                drafts.finish(submission, true)
            } catch (e: Exception) {
                drafts.finish(submission, false)
                if (e is CancellationException) throw e
                if (binding.isCurrent(id, epoch)) report(e, context.getString(R.string.term_ack_fail))
            } finally { if (binding.isCurrent(id, epoch)) syncDraft(id) }
        }
    }
    fun sendControl(text: String) {
        val id = selected
        if (id == null || channel == null || !live || readFailed) { id?.let { drafts.notice(it, TerminalNotice.KEY_UNAVAILABLE); syncDraft(it) }; return }
        val epoch = binding.generation
        val revision = follow.revision
        nativeState.scope.launch {
            try {
                sendToPty(id, text, epoch, revision)
                if (binding.isCurrent(id, epoch)) { drafts.notice(id, TerminalNotice.KEY_ACCEPTED); syncDraft(id) }
            }
            catch (e: Exception) { if (e is CancellationException) throw e; if (binding.isCurrent(id, epoch)) { drafts.notice(id, TerminalNotice.KEY_UNKNOWN); syncDraft(id); report(e, context.getString(R.string.term_key_fail)) } }
        }
    }
    fun openSession() {
        if (opening || !running) return
        if (channel == null) { error = context.getString(R.string.term_no_channel); return }
        val requested = runCatching { TerminalShell.resolve(shellPreset, customShellEnabled, customShell) }
            .getOrElse { shellCustomError = context.getString(R.string.term_invalid_path); return }
        opening = true; shellCustomError = null; error = null
        scope.launch {
            try { selected = withContext(Dispatchers.IO) { engine.openTerminal(container.id, requested, 24, 80, "dumb") }; newSession = false }
            catch (e: Exception) { if (e is CancellationException) throw e; shellCustomError = JournalStore.sanitize(failureDetail(e) ?: context.getString(R.string.term_start_fail)).take(260); report(e, context.getString(R.string.term_open_fail)) }
            finally { opening = false }
        }
    }

    BackHandler(onBack = onDismiss)
    val colors = Ds.colors
    FullScreenPage(
        title = context.getString(R.string.term_title, container.name),
        subtitle = current?.let { "${it.id.take(8)} · ${context.terminalStateLabel(it.state)}" } ?: if (opening) context.getString(R.string.term_starting) else context.getString(R.string.term_no_session),
        onBack = onDismiss, backDescription = context.getString(R.string.term_back), progress = opening,
        actions = {
            Box {
                DsIconButton(DsIcons.Layers, pluralStringResource(R.plurals.term_sessions, rows.size, rows.size), { menu = true }, enabled = rows.isNotEmpty())
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    rows.forEach { session -> DsMenuItem("${session.id.take(8)} · ${context.terminalStateLabel(session.state)}", { if (selected != session.id) { binding.select(session.id); selected = session.id }; menu = false }, icon = if (session.id == selected) DsIcons.Check else DsIcons.SquareTerminal) }
                }
            }
            DsIconButton(DsIcons.Plus, context.getString(R.string.term_new), { newSession = true }, enabled = running && !opening)
            DsIconButton(DsIcons.X, context.getString(R.string.term_close), { closeConfirm = selected }, tint = colors.danger, enabled = current != null && current.state !in listOf("CLOSED", "CLOSING") && !closing)
        },
    ) {
        connectionResult?.exceptionOrNull()?.let { cause ->
            Callout(context.getString(R.string.term_cache_error, JournalStore.sanitize(cause.message ?: context.getString(R.string.term_history)).take(180)), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), tone = Tone.Danger)
        }
        channelResult.exceptionOrNull()?.let { cause ->
            Callout(context.getString(R.string.term_channel_error, JournalStore.sanitize(cause.message ?: context.getString(R.string.term_busy)).take(180)), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), tone = Tone.Danger)
            DsButton(context.getString(R.string.term_retry), { channelAttempt++ }, Modifier.padding(horizontal = 12.dp), kind = ButtonKind.Outline, compact = true)
        }
        error?.let { Callout(it, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), tone = Tone.Danger, onDismiss = { error = null }) }
        val receipt = when {
            sending -> R.string.term_receipt_waiting
            draftNotice == TerminalNotice.ACCEPTED || draftNotice == TerminalNotice.KEY_ACCEPTED -> R.string.term_receipt_ok
            else -> null
        }
        draftNotice?.takeUnless { it == TerminalNotice.WAITING || it == TerminalNotice.ACCEPTED || it == TerminalNotice.KEY_ACCEPTED }?.let { Callout(context.getString(it.stringId()), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), tone = Tone.Accent, onDismiss = { selected?.let { id -> drafts.dismissNotice(id); syncDraft(id) } }) }
        current?.error?.let { Callout(context.getString(R.string.term_pty_error, JournalStore.sanitize(it).take(300)), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), tone = Tone.Danger) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Hint(context.getString(R.string.page_terminal_warning), Modifier.weight(1f), tone = Tone.Warn)
            HelpButton(context.getString(R.string.page_terminal_title), context.getString(R.string.page_terminal_help))
        }
        if (readFailed) DsButton(context.getString(R.string.term_resume), { readAttempt++ }, kind = ButtonKind.Outline, compact = true)
        if (outputTrimmed) Hint(context.getString(R.string.term_trimmed))
        if (outputUnsupported) Hint(context.getString(R.string.term_unsupported))
        Column(Modifier.padding(horizontal = 12.dp, vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            val status = context.getString(R.string.term_output, outputBytes, context.terminalStateLabel(current?.state))
            val label = receipt?.let { "$status · ${context.getString(it)}" } ?: status
            Text(label, color = colors.textMuted, style = androidx.compose.material3.MaterialTheme.typography.labelSmall)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val followLabel = when {
                follow.enabled -> R.string.term_pause
                follow.hasNewOutput(outputBytes) -> R.string.term_new_output
                else -> R.string.term_follow
            }
            DsButton(context.getString(followLabel), { follow = follow.manual(!follow.enabled, outputBytes) }, kind = ButtonKind.Outline, compact = true)
            DsButton(context.getString(R.string.term_copy), { clipboard.setText(AnnotatedString(outputText)) }, kind = ButtonKind.Ghost, compact = true, enabled = outputText.isNotEmpty())
        }
        key(selected) {
            val transcript = outputText.ifEmpty { context.getString(if (current == null) R.string.term_select else R.string.term_waiting) }
            LogViewport(remember(transcript) { AnnotatedString(transcript) },
                Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 6.dp),
                follow = follow.enabled, onFollowChanged = { follow = follow.manual(it, outputBytes) })
        }
        Hairline()
        Column(Modifier.fillMaxWidth().background(colors.surface)) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                terminalKeys.forEach { (label, key) ->
                    KeyCap(label, enabled = input.editable && !(key == "\r" && sending)) {
                        when (terminalShortcut(key, field.text)) {
                            TerminalShortcut.SUBMIT -> submitInput()
                            TerminalShortcut.INSERT -> editDraft(insertTerminalSymbol(field, key))
                            TerminalShortcut.MOVE -> editDraft(moveTerminalCursor(field, key))
                            TerminalShortcut.CONTROL -> sendControl(key)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(field, { editDraft(it) },
                    modifier = Modifier.weight(1f).semantics { contentDescription = context.getString(R.string.term_input_label) }, singleLine = true, enabled = input.editable,
                    textStyle = Ds.mono.copy(color = colors.text), shape = Ds.controlShape,
                    placeholder = { Text(context.getString(R.string.term_input_hint), color = colors.textMuted, style = Ds.mono) }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { submitInput() }),
                    colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = colors.sunken, unfocusedContainerColor = colors.sunken, disabledContainerColor = colors.sunken, focusedBorderColor = colors.accent, unfocusedBorderColor = colors.border, disabledBorderColor = colors.border, cursorColor = colors.accent))
                DsIconButton(DsIcons.CornerDownLeft, context.getString(R.string.term_send), { submitInput() }, enabled = input.canSend(field.text), tint = colors.accent)
            }
        }
    }
    if (newSession) DsDialog(title = context.getString(R.string.term_new), subtitle = container.name, onDismiss = { newSession = false }, buttons = {
        DsButton(context.getString(R.string.term_cancel), { newSession = false }, kind = ButtonKind.Ghost)
        DsButton(if (opening) context.getString(R.string.term_opening_now) else context.getString(R.string.term_open), { openSession() }, icon = DsIcons.SquareTerminal, enabled = running && !opening)
    }) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                DsButton(context.getString(R.string.term_preset, shellPreset), { shellMenu = true }, Modifier.fillMaxWidth(), kind = ButtonKind.Outline)
                DropdownMenu(expanded = shellMenu, onDismissRequest = { shellMenu = false }) {
                    TerminalShell.presets.forEach { path -> DsMenuItem(path, { shellPreset = path; customShellEnabled = false; shellMenu = false; shellCustomError = null }) }
                }
            }
            HelpButton(context.getString(R.string.page_shell_title), context.getString(R.string.term_shell_hint))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsButton(if (customShellEnabled) context.getString(R.string.term_use_preset) else context.getString(R.string.term_custom), { customShellEnabled = !customShellEnabled; shellCustomError = null }, kind = ButtonKind.Outline, compact = true)
            Text(if (customShellEnabled) context.getString(R.string.term_custom_on) else context.getString(R.string.term_preset_on), color = Ds.colors.textSecondary, style = Ds.monoLabel)
        }
        if (customShellEnabled) DsField(customShell, { customShell = it }, label = context.getString(R.string.term_path), mono = true, placeholder = "/bin/sh", singleLine = true)
        shellCustomError?.let { Callout(it, tone = Tone.Danger) }
    }
    closeConfirm?.let { id -> ConfirmDialog(title = context.getString(R.string.term_close_title), subtitle = id.take(8), text = context.getString(R.string.term_close_body), confirmLabel = context.getString(R.string.term_end), dismissLabel = context.getString(R.string.term_cancel), danger = true, busy = closing,
        onConfirm = { closing = true; scope.launch { try { withContext(Dispatchers.IO) { engine.closeTerminal(id) }; closeConfirm = null } catch (e: Exception) { if (e is CancellationException) throw e; report(e, context.getString(R.string.term_close_fail)) } finally { closing = false } } }, onDismiss = { closeConfirm = null })
    }
}

private fun TerminalNotice.stringId(): Int = when (this) {
    TerminalNotice.WAITING -> R.string.term_notice_waiting
    TerminalNotice.ACCEPTED -> R.string.term_notice_accepted
    TerminalNotice.UNKNOWN -> R.string.term_notice_unknown
    TerminalNotice.UNKNOWN_EDITED -> R.string.term_notice_unknown_edited
    TerminalNotice.ENGINE_CLOSED -> R.string.term_notice_engine_closed
    TerminalNotice.UNAVAILABLE -> R.string.term_notice_unavailable
    TerminalNotice.SINGLE_LINE -> R.string.term_notice_single_line
    TerminalNotice.TOO_LONG -> R.string.term_notice_too_long
    TerminalNotice.KEY_UNAVAILABLE -> R.string.term_notice_key_unavailable
    TerminalNotice.KEY_ACCEPTED -> R.string.term_notice_key_accepted
    TerminalNotice.KEY_UNKNOWN -> R.string.term_notice_key_unknown
}

private fun android.content.Context.terminalStateLabel(state: String?): String = when (state) {
    "OPENING" -> getString(R.string.term_opening)
    "RUNNING" -> getString(R.string.term_running)
    "CLOSING" -> getString(R.string.term_closing)
    "CLOSED" -> getString(R.string.term_closed)
    "ERROR" -> getString(R.string.term_failed)
    null -> getString(R.string.term_none)
    else -> state
}
internal enum class TerminalShortcut { SUBMIT, INSERT, MOVE, CONTROL }
internal fun terminalShortcut(key: String, draft: String) = when {
    key == "\r" && draft.isNotEmpty() -> TerminalShortcut.SUBMIT
    key == "|" || key == "/" || key == "-" || key == "~" -> TerminalShortcut.INSERT
    draft.isNotEmpty() && key in cursorKeys -> TerminalShortcut.MOVE
    else -> TerminalShortcut.CONTROL
}

private val cursorKeys = setOf("\u001b[D", "\u001b[C", "\u001b[H", "\u001b[F")

internal fun moveTerminalCursor(field: TextFieldValue, key: String): TextFieldValue {
    val selection = field.selection
    val cursor = when (key) {
        "\u001b[H" -> 0
        "\u001b[F" -> field.text.length
        "\u001b[D", "\u001b[C" -> {
            val left = key == "\u001b[D"
            if (!selection.collapsed) {
                if (left) selection.min else selection.max
            } else {
                val chars = java.text.BreakIterator.getCharacterInstance().apply { setText(field.text) }
                val next = if (left) chars.preceding(selection.start) else chars.following(selection.start)
                if (next == java.text.BreakIterator.DONE) selection.start else next
            }
        }
        else -> return field
    }
    return field.copy(selection = TextRange(cursor), composition = null)
}

internal fun insertTerminalSymbol(field: TextFieldValue, symbol: String): TextFieldValue {
    val begin = field.selection.min
    return TextFieldValue(field.text.replaceRange(begin, field.selection.max, symbol), TextRange(begin + symbol.length))
}

private val terminalKeys = listOf("Esc" to "\u001b", "Tab" to "\t", "Ctrl-C" to "\u0003", "Ctrl-D" to "\u0004", "Ctrl-L" to "\u000c", "Enter" to "\r", "↑" to "\u001b[A", "↓" to "\u001b[B", "←" to "\u001b[D", "→" to "\u001b[C", "Home" to "\u001b[H", "End" to "\u001b[F", "|" to "|", "/" to "/", "-" to "-", "~" to "~")
@Composable private fun KeyCap(label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = Ds.colors
    Box(Modifier.clip(Ds.chipShape).background(colors.raised).border(1.dp, colors.borderStrong, Ds.chipShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick).heightIn(min = 40.dp).widthIn(min = 44.dp).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) { Text(label, color = if (enabled) colors.text else colors.textMuted.copy(alpha = 0.5f), style = Ds.monoLabel.copy(fontSize = Ds.mono.fontSize)) }
}
