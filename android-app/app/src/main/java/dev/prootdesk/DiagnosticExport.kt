package dev.prootdesk

import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.CheckRow
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.Hint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DiagnosticExport(
    entries: List<LogEntry>,
    containers: List<ContainerRecord>,
    visible: List<LogEntry>,
    crash: UiCrash?,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<DiagnosticSnapshot?>(null) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val title = stringResource(R.string.diagnostics_export)
    val error = stringResource(R.string.diagnostics_failed)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val report = pending
        pending = null
        if (uri != null && report == null) onError(error)
        if (uri != null && report != null) {
            saving = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        writeDiagnosticDocument(report) { context.contentResolver.openOutputStream(uri, "wt") }
                    }
                    Toast.makeText(context, R.string.diagnostics_saved, Toast.LENGTH_SHORT).show()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    onError(error)
                } finally {
                    saving = false
                }
            }
        }
    }
    DsButton(title, {
        try {
            snapshot = DiagnosticSnapshot(entries, containers.map { it.state }, Build.VERSION.SDK_INT, visible, crash)
        } catch (_: Exception) {
            onError(error)
        }
    }, kind = ButtonKind.Outline, compact = true, busy = saving, enabled = pending == null && !saving)

    val frozen = snapshot ?: return
    var includeEvents by remember(frozen) { mutableStateOf(false) }
    var includeCrash by remember(frozen) { mutableStateOf(false) }
    var preview by remember(frozen) { mutableStateOf(false) }
    val report = remember(frozen, includeEvents, includeCrash) { frozen.report(includeEvents, includeCrash) }

    DsDialog(title = title, onDismiss = { snapshot = null }, buttons = {
        DsButton(stringResource(R.string.common_cancel), { snapshot = null }, kind = ButtonKind.Ghost)
        DsButton(stringResource(R.string.diagnostics_choose), {
            if (pending == null) {
                try {
                    pending = report
                    picker.launch("prootdesk-diagnostics.json")
                    snapshot = null
                } catch (_: Exception) {
                    pending = null
                    snapshot = null
                    onError(error)
                }
            }
        })
    }) {
        Hint(stringResource(R.string.diagnostics_description))
        frozen.crash?.let { crash ->
            CheckRow(stringResource(R.string.diagnostics_crash), includeCrash, { includeCrash = it })
            Text(crash.summary(), style = Ds.mono)
        }
        if (frozen.eventCount > 0) {
            CheckRow(stringResource(R.string.diagnostics_issues, frozen.eventCount), includeEvents, { includeEvents = it })
            Hint(stringResource(R.string.diagnostics_issues_hint))
        } else {
            Hint(stringResource(R.string.diagnostics_no_issues))
        }
        Hint(stringResource(R.string.diagnostics_privacy))
        DsButton(stringResource(if (preview) R.string.diagnostics_hide else R.string.diagnostics_preview),
            { preview = !preview }, kind = ButtonKind.Outline, compact = true)
        if (preview) SelectionContainer { Text(report, style = Ds.mono) }
    }
}
