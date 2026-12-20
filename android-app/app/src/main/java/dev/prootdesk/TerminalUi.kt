package dev.prootdesk

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.app.Activity
import android.view.WindowManager
import android.view.KeyEvent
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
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
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.layout.onSizeChanged
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prootdesk.ProtectedTerminalReceipt.Status as ProtectedStatus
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
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Native transcript and optional interactive emulator share the same PTY. */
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
    var error by remember(container.id, selected) { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var protectedInput by remember(selected) { mutableStateOf(false) }
    var emulator by remember(selected) { mutableStateOf(false) }
    val emulatorPage = remember(selected, emulator) { TerminalEmulatorPage() }
    var protectedField by remember(selected, protectedInput) { mutableStateOf(TextFieldValue()) }
    var viewportSize by remember(selected) { mutableStateOf(IntSize.Zero) }
    var closing by remember { mutableStateOf(false) }
    var closeConfirm by remember { mutableStateOf<String?>(null) }
    var newSession by remember { mutableStateOf(false) }
    var shellMenu by remember { mutableStateOf(false) }
    var shellCustomError by remember { mutableStateOf<String?>(null) }
    var outputText by remember(selected) { mutableStateOf(AnnotatedString("")) }
    var outputTrimmed by remember(selected) { mutableStateOf(false) }
    var outputUnsupported by remember(selected) { mutableStateOf(false) }
    var outputBytes by remember(selected) { mutableStateOf(0L) }
    var follow by remember(selected) { mutableStateOf(TerminalFollow()) }
    val attachedId = selected
    var readFailed by remember(selected) { mutableStateOf(false) }
    var readAttempt by remember(selected) { mutableIntStateOf(0) }
    val connectionResult = remember(nativeState, selected, readAttempt) { selected?.let { id -> runCatching { nativeState.connection(id) } } }
    val connection = connectionResult?.getOrNull()
    val protectedReceipt = connection?.protectedReceipt
    val protectedStatus = key(connection) {
        protectedReceipt?.status?.collectAsStateWithLifecycle()?.value ?: ProtectedStatus.IDLE
    }
    val protectedSending = protectedStatus == ProtectedStatus.PENDING
    var sending by remember(selected) { mutableStateOf(false) }
    var normalField by remember(selected) { mutableStateOf(TextFieldValue()) }
    val protectedEditor = protectedInput
    fun currentField() = if (protectedEditor) protectedField else normalField
    val field = currentField()
    var draftNotice by remember(selected) { mutableStateOf<TerminalNotice?>(null) }
    var unconfirmed by remember(selected) { mutableStateOf<String?>(null) }
    val current = rows.find { it.id == selected }
    val live = current?.state == "RUNNING"
    val boundSession by binding.boundSession.collectAsStateWithLifecycle()
    val input = TerminalInputState(
        editable = channel != null && live && !readFailed && boundSession == selected,
        sending = sending || protectedSending,
    )

    fun syncDraft(id: String) {
        val draft = drafts.get(id)
        if (normalField.text != draft.text) normalField = TextFieldValue(draft.text, TextRange(draft.text.length))
        sending = draft.sending; draftNotice = draft.notice
        unconfirmed = draft.unconfirmed
    }
    fun editDraft(value: TextFieldValue) {
        val id = attachedId ?: return
        if (!input.editable || selected != id || binding.sessionId != id || protectedSending || protectedEditor != protectedInput) return
        val invalid = TerminalTextInput.problem(value.text)
        if (protectedInput) {
            if (invalid == null) protectedField = value
            else error = context.getString(R.string.term_protected_length)
            return
        }
        if (invalid == null) {
            if (value.text != normalField.text) drafts.edit(id, value.text)
            if (value.composition == null && drafts.get(id).notice == TerminalNotice.COMPOSING) drafts.dismissNotice(id)
            normalField = value
        } else drafts.notice(id, invalid)
        syncDraft(id)
    }
    fun copyText(text: String) {
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.page_terminal_title), text).apply {
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                }
            })
        } catch (_: RuntimeException) {
            error = context.getString(R.string.term_copy_failed)
        }
    }
    fun failureDetail(e: Exception): String? = when (e) {
        is MappingSourceUnavailable -> context.getString(R.string.mapping_unavailable)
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
            try { selected = withContext(Dispatchers.IO) { engine.openTerminal(container.id, "/bin/sh", 24, 80) } }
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
        outputText = stream.buffer.styledText(); outputTrimmed = stream.buffer.truncated; outputUnsupported = stream.buffer.unsupported; outputBytes = stream.after
        try {
            while (true) {
                val output = withContext(Dispatchers.IO) { engine.readTerminalOutput(id, stream.after, 65536) }
                binding.requireCurrent(id, epoch)
                if (stream.accept(output)) {
                    outputText = stream.buffer.styledText()
                    outputTrimmed = outputTrimmed || stream.buffer.truncated
                    outputUnsupported = stream.buffer.unsupported
                    outputBytes = stream.after
                }
                if (output.closed && output.dataBase64.isEmpty()) break
                delay(if (output.dataBase64.isEmpty()) 120 else 25)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (binding.isCurrent(id, epoch)) {
                readFailed = true
            }
        }
    }

    // Capture the reading position before queueing. Never let a previous attachment scroll this one.
    suspend fun sendToPty(id: String, text: String, epoch: Long, revision: Long) {
        checkNotNull(channel).send(id, text, epoch)
        if (binding.isCurrent(id, epoch)) follow = follow.confirmed(revision, text)
    }
    fun submitInput() {
        val id = attachedId ?: return
        if (protectedSending || protectedEditor != protectedInput || emulator) return
        val draftField = currentField()
        if (!input.canSend(draftField.text) || selected != id || binding.sessionId != id || drafts.get(id).sending) return
        if (draftField.composition != null) {
            drafts.notice(id, TerminalNotice.COMPOSING)
            syncDraft(id)
            return
        }
        TerminalTextInput.problem(draftField.text)?.let { drafts.notice(id, it); syncDraft(id); return }
        if (protectedInput && !validProtectedTerminalLine(draftField.text)) {
            error = context.getString(R.string.term_protected_length)
            return
        }
        val epoch = binding.generation
        val revision = follow.revision
        if (protectedInput) {
            val receipt = protectedReceipt ?: return
            if (!receipt.begin()) return
            val line = draftField.text
            protectedField = TextFieldValue()
            error = null
            nativeState.scope.launch {
                try {
                    checkNotNull(channel).sendProtected(id, line, epoch)
                    receipt.finish(ProtectedStatus.ACCEPTED)
                    if (binding.isCurrent(id, epoch)) follow = follow.confirmed(revision, "\r")
                } catch (_: ProtectedTerminalInputRefused) {
                    receipt.finish(ProtectedStatus.REFUSED)
                } catch (e: Exception) {
                    receipt.finish(ProtectedStatus.UNKNOWN)
                    if (e is CancellationException) throw e
                }
            }
            return
        }
        if (protectedReceipt?.status?.value == ProtectedStatus.PENDING) return
        protectedReceipt?.dismiss(protectedStatus)
        val submission = runCatching { drafts.begin(id, epoch) }.getOrElse { e -> error = e.message; return }
        syncDraft(id)
        nativeState.scope.launch {
            try {
                // CR is Enter. Nothing is appended locally; only guest echo appears in the transcript.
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
        val id = attachedId
        if (id != selected || binding.sessionId != id) return
        if (id == null || channel == null || !live || readFailed) { id?.let { drafts.notice(it, TerminalNotice.KEY_UNAVAILABLE); syncDraft(it) }; return }
        val epoch = binding.generation
        val revision = follow.revision
        nativeState.scope.launch {
            try {
                sendToPty(id, text, epoch, revision)
                if (binding.isCurrent(id, epoch)) { drafts.notice(id, TerminalNotice.KEY_ACCEPTED); syncDraft(id) }
            }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                drafts.notice(id, TerminalNotice.KEY_UNKNOWN)
                if (binding.isCurrent(id, epoch)) {
                    syncDraft(id)
                    report(e, context.getString(R.string.term_key_fail))
                }
            }
        }
    }
    fun shortcut(key: String) {
        if (emulator) { emulatorPage.shortcut(key); return }
        val draftField = currentField()
        if (protectedSending || protectedEditor != protectedInput || (protectedInput && key == "\r" && draftField.text.isEmpty())) return
        if (key == "\r" && (sending || attachedId?.let { drafts.get(it).sending } == true)) return
        when (terminalShortcut(key, draftField.text)) {
            TerminalShortcut.SUBMIT -> submitInput()
            TerminalShortcut.INSERT -> editDraft(insertTerminalSymbol(draftField, key))
            TerminalShortcut.MOVE -> editDraft(moveTerminalCursor(draftField, key))
            TerminalShortcut.CONTROL -> sendControl(key)
        }
    }
    fun openSession() {
        if (opening || !running) return
        if (channel == null) { error = context.getString(R.string.term_no_channel); return }
        val requested = runCatching { TerminalShell.resolve(shellPreset, customShellEnabled, customShell) }
            .getOrElse { shellCustomError = context.getString(R.string.term_invalid_path); return }
        opening = true; shellCustomError = null; error = null
        scope.launch {
            try { selected = withContext(Dispatchers.IO) { engine.openTerminal(container.id, requested, 24, 80) }; newSession = false }
            catch (e: Exception) { if (e is CancellationException) throw e; shellCustomError = JournalStore.sanitize(failureDetail(e) ?: context.getString(R.string.term_start_fail)).take(260); report(e, context.getString(R.string.term_open_fail)) }
            finally { opening = false }
        }
    }

    fun goBack() {
        if (emulator) emulator = false else onDismiss()
    }
    BackHandler(onBack = ::goBack)
    val colors = Ds.colors
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    LaunchedEffect(selected, live, viewportSize, emulator, configuration.fontScale) {
        val id = selected ?: return@LaunchedEffect
        if (!live || emulator || viewportSize.width <= 0 || viewportSize.height <= 0) return@LaunchedEffect
        delay(180)
        val grid = terminalGridSize(viewportSize.width, viewportSize.height, density.density, configuration.fontScale)
        runCatching { withContext(Dispatchers.IO) { engine.resizeTerminal(id, grid.rows, grid.cols) } }
            .onFailure {
                if (it is CancellationException) throw it
                if (selected == id) error = context.getString(R.string.term_resize_failed)
            }
    }
    LaunchedEffect(connection, protectedStatus) {
        if (!live) return@LaunchedEffect
        when (protectedStatus) {
            ProtectedStatus.PENDING, ProtectedStatus.REFUSED, ProtectedStatus.UNKNOWN -> protectedInput = true
            ProtectedStatus.ACCEPTED -> protectedInput = false
            ProtectedStatus.IDLE -> Unit
        }
    }
    LaunchedEffect(live, readFailed) {
        if (!live || readFailed) emulator = false
        if (!live) protectedInput = false
    }
    val secureView = LocalView.current
    DisposableEffect(secureView, protectedInput) {
        val window = secureView.context.findActivity()?.window
        val wasSecure = window?.let { it.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 } ?: false
        if (protectedInput) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (protectedInput && !wasSecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    FullScreenPage(
        title = context.getString(R.string.term_title, container.name),
        subtitle = current?.let { "${it.id.take(8)} · ${context.terminalStateLabel(it.state)}" } ?: if (opening) context.getString(R.string.term_starting) else context.getString(R.string.term_no_session),
        onBack = ::goBack, backDescription = context.getString(R.string.term_back), progress = opening,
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
        bottomBar = {
            key(attachedId, protectedInput) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    terminalKeys.forEach { (label, key) ->
                        KeyCap(label, enabled = input.editable && !protectedSending && (!emulator || emulatorPage.inputReady) && !(key == "\r" && sending)) { shortcut(key) }
                    }
                }
                if (!emulator) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    DsIconButton(if (protectedInput) DsIcons.Lock else DsIcons.LockOpen,
                        context.getString(if (protectedInput) R.string.term_protected_off else R.string.term_protected_on),
                        { protectedInput = !protectedInput; error = null },
                        enabled = !input.sending && (protectedInput || input.editable), tint = if (protectedInput) colors.ok else colors.textSecondary)
                    OutlinedTextField(field, { editDraft(it) },
                        modifier = Modifier.weight(1f).semantics {
                                contentDescription = context.getString(R.string.term_input_label)
                                if (protectedEditor) password()
                            }.onPreviewKeyEvent { event ->
                                val native = event.nativeKeyEvent
                                val sequence = terminalHardwareKey(native.keyCode, native.isCtrlPressed,
                                    native.isShiftPressed || native.isAltPressed || native.isMetaPressed, currentField())
                                if (sequence == null || !input.editable) false
                                else {
                                    if (native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0) shortcut(sequence)
                                    true
                                }
                            },
                        singleLine = true, enabled = input.editable && !protectedSending,
                        visualTransformation = if (protectedInput) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                        textStyle = Ds.mono.copy(color = colors.text), shape = Ds.controlShape,
                        placeholder = { Text(context.getString(if (protectedInput) R.string.term_protected_hint else R.string.term_input_hint), color = colors.textMuted, style = Ds.mono) },
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrect = false,
                            keyboardType = if (protectedInput) KeyboardType.Password else KeyboardType.Text,
                            imeAction = ImeAction.Send,
                        ),
                        keyboardActions = KeyboardActions(onSend = { submitInput() }),
                        colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = colors.sunken, unfocusedContainerColor = colors.sunken, disabledContainerColor = colors.sunken, focusedBorderColor = colors.accent, unfocusedBorderColor = colors.border, disabledBorderColor = colors.border, cursorColor = colors.accent))
                    DsIconButton(DsIcons.CornerDownLeft, context.getString(R.string.term_send), { submitInput() }, enabled = input.canSend(field.text), tint = colors.accent)
                }
            }
        },
    ) {
        val receipt = when {
            input.sending -> R.string.term_receipt_waiting
            protectedStatus == ProtectedStatus.ACCEPTED -> R.string.term_receipt_ok
            protectedStatus == ProtectedStatus.REFUSED || protectedStatus == ProtectedStatus.UNKNOWN -> null
            draftNotice == TerminalNotice.ACCEPTED || draftNotice == TerminalNotice.KEY_ACCEPTED -> R.string.term_receipt_ok
            else -> null
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Hint(context.getString(if (emulator) R.string.term_emulator_warning else if (protectedInput) R.string.term_protected_warning else R.string.page_terminal_warning),
                Modifier.weight(1f), tone = if (emulator || protectedInput) Tone.Ok else Tone.Warn)
            DsIconButton(DsIcons.SquareTerminal,
                context.getString(if (emulator) R.string.term_emulator_off else R.string.term_emulator_on),
                { emulator = !emulator; error = null },
                enabled = emulator || (input.editable && !protectedInput && !input.sending), tint = if (emulator) colors.accent else colors.textSecondary)
            HelpButton(context.getString(R.string.page_terminal_title), context.getString(R.string.page_terminal_help))
        }
        Column(Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
            connectionResult?.exceptionOrNull()?.let { cause ->
                Callout(context.getString(R.string.term_cache_error, JournalStore.sanitize(cause.message ?: context.getString(R.string.term_history)).take(180)), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), tone = Tone.Danger)
            }
            channelResult.exceptionOrNull()?.let { cause ->
                Callout(context.getString(R.string.term_channel_error, JournalStore.sanitize(cause.message ?: context.getString(R.string.term_busy)).take(180)), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), tone = Tone.Danger)
                DsButton(context.getString(R.string.term_retry), { channelAttempt++ }, Modifier.padding(horizontal = 12.dp), kind = ButtonKind.Outline, compact = true)
            }
            if (protectedStatus == ProtectedStatus.REFUSED || protectedStatus == ProtectedStatus.UNKNOWN) {
                val message = if (protectedStatus == ProtectedStatus.REFUSED) R.string.term_protected_refused else R.string.term_protected_unknown
                Callout(context.getString(message), Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    tone = Tone.Danger, onDismiss = { protectedReceipt?.dismiss(protectedStatus) })
            }
            error?.let { Callout(it, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), tone = Tone.Danger, onDismiss = { error = null }) }
            draftNotice?.takeUnless { it == TerminalNotice.WAITING || it == TerminalNotice.ACCEPTED || it == TerminalNotice.KEY_ACCEPTED }?.let { Callout(context.getString(it.stringId()), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), tone = Tone.Accent, onDismiss = { selected?.let { id -> drafts.dismissNotice(id); syncDraft(id) } }) }
            if (current != null && (current.state == "CLOSED" || current.state == "ERROR")) {
                val reason = current.error?.let { context.getString(R.string.term_pty_error, JournalStore.sanitize(it).take(220)) }
                val exit = current.exitCode?.let { context.getString(R.string.term_exit_code, it) }
                val hint = context.getString(if (running) R.string.term_ended else R.string.term_container_stopped)
                val failed = current.state == "ERROR" || (current.exitCode ?: 0) != 0
                Callout(listOfNotNull(reason, exit, hint).joinToString(" "), Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    tone = if (failed) Tone.Danger else Tone.Neutral)
            } else {
                current?.error?.let { Callout(context.getString(R.string.term_pty_error, JournalStore.sanitize(it).take(300)), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), tone = Tone.Danger) }
            }
            if (readFailed) {
                if (connection != null) Callout(context.getString(R.string.term_read_fail), Modifier.padding(horizontal = 12.dp), tone = Tone.Danger)
                DsButton(context.getString(R.string.term_resume), { readAttempt++ }, Modifier.padding(horizontal = 12.dp), kind = ButtonKind.Outline, compact = true)
            }
            if (!emulator && outputTrimmed) Hint(context.getString(R.string.term_trimmed))
            if (!emulator && outputUnsupported) Hint(context.getString(R.string.term_unsupported))
        }
        if (protectedInput && field.text.isNotEmpty() && !validProtectedTerminalLine(field.text))
            Callout(context.getString(R.string.term_protected_length), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), tone = Tone.Warn)
        if (!emulator) Column(Modifier.padding(horizontal = 12.dp, vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            val status = context.getString(R.string.term_output, outputBytes, context.terminalStateLabel(current?.state))
            val label = receipt?.let { "$status · ${context.getString(it)}" } ?: status
            Text(label, color = colors.textMuted, style = androidx.compose.material3.MaterialTheme.typography.labelSmall)
        }
        if (!emulator) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val followLabel = when {
                follow.enabled -> R.string.term_pause
                follow.hasNewOutput(outputBytes) -> R.string.term_new_output
                else -> R.string.term_follow
            }
            DsButton(context.getString(followLabel), { follow = follow.manual(!follow.enabled, outputBytes) }, kind = ButtonKind.Outline, compact = true)
            if (!protectedInput) DsButton(context.getString(R.string.term_copy), { copyText(outputText.text) }, kind = ButtonKind.Ghost, compact = true, enabled = outputText.isNotEmpty())
            if (!protectedInput && field.text.isNotEmpty() && (!input.editable || unconfirmed != null)) {
                DsButton(context.getString(R.string.term_copy_draft), { copyText(field.text) }, kind = ButtonKind.Ghost, compact = true)
            }
            if (!protectedInput) unconfirmed?.takeIf { it != field.text }?.let { previous ->
                DsButton(context.getString(R.string.term_copy_unconfirmed), { copyText(previous) }, kind = ButtonKind.Ghost, compact = true)
            }
        }
        key(selected) {
            val viewportModifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 6.dp)
                .onSizeChanged { viewportSize = it }
            if (emulator && channel != null && attachedId != null && input.editable) {
                val epoch = binding.generation
                TerminalEmulatorView(
                    modifier = viewportModifier.fillMaxWidth(),
                    page = emulatorPage,
                    historyEnd = current?.outputSequence ?: 0,
                    read = { after, limit -> engine.readTerminalOutput(attachedId, after, limit) },
                    send = { text -> channel.send(attachedId, text, epoch) },
                    resize = { rows, cols ->
                        binding.requireCurrent(attachedId, epoch)
                        engine.resizeTerminal(attachedId, rows, cols)
                    },
                    onFailure = { message ->
                        if (binding.isCurrent(attachedId, epoch)) {
                            error = context.getString(message)
                            emulator = false
                        }
                    },
                )
            } else {
                val renderedTranscript = if (outputText.isNotEmpty()) outputText
                    else AnnotatedString(context.getString(when (current?.state) {
                        null -> R.string.term_select
                        "CLOSED", "ERROR" -> R.string.term_no_output
                        else -> R.string.term_waiting
                    }))
                LogViewport(renderedTranscript, viewportModifier,
                    follow = follow.enabled, onFollowChanged = { follow = follow.manual(it, outputBytes) })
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
    TerminalNotice.COMPOSING -> R.string.term_notice_composing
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
    key in terminalSymbols -> TerminalShortcut.INSERT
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

/** Let the IME commit candidates and preserve selection-copy shortcuts before routing physical keys. */
internal fun terminalHardwareKey(code: Int, ctrl: Boolean, modified: Boolean, field: TextFieldValue): String? {
    if (modified || field.composition != null) return null
    if (ctrl) return when (code) {
        KeyEvent.KEYCODE_C -> if (field.selection.collapsed) "\u0003" else null
        KeyEvent.KEYCODE_D -> "\u0004"
        KeyEvent.KEYCODE_L -> "\u000c"
        else -> null
    }
    return when (code) {
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "\r"
        KeyEvent.KEYCODE_TAB -> "\t"
        KeyEvent.KEYCODE_ESCAPE -> "\u001b"
        KeyEvent.KEYCODE_DPAD_UP -> "\u001b[A"
        KeyEvent.KEYCODE_DPAD_DOWN -> "\u001b[B"
        KeyEvent.KEYCODE_DPAD_LEFT -> "\u001b[D"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "\u001b[C"
        KeyEvent.KEYCODE_MOVE_HOME -> "\u001b[H"
        KeyEvent.KEYCODE_MOVE_END -> "\u001b[F"
        else -> null
    }
}

private val terminalSymbols = listOf("|", "/", "-", "~", ">", "<", "&", "$", "=", "*", "'", "\"", "\\")
private val terminalKeys = listOf(
    "Esc" to "\u001b", "Tab" to "\t", "Ctrl-C" to "\u0003", "Ctrl-D" to "\u0004", "Ctrl-L" to "\u000c",
    "Enter" to "\r", "↑" to "\u001b[A", "↓" to "\u001b[B", "←" to "\u001b[D", "→" to "\u001b[C",
    "Home" to "\u001b[H", "End" to "\u001b[F",
) + terminalSymbols.map { it to it }

@Composable private fun KeyCap(label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = Ds.colors
    Box(Modifier.clip(Ds.chipShape).background(colors.raised).border(1.dp, colors.borderStrong, Ds.chipShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick).heightIn(min = 44.dp).widthIn(min = 44.dp).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) { Text(label, color = if (enabled) colors.text else colors.textMuted.copy(alpha = 0.5f), style = Ds.monoLabel.copy(fontSize = Ds.mono.fontSize)) }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is android.content.ContextWrapper -> baseContext?.findActivity()
    else -> null
}
