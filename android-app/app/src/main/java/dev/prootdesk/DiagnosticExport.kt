package dev.prootdesk

import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.DsButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

// Only fixed keys and numeric counts. Never serialize log messages, scopes or arbitrary level strings.
internal fun diagnosticSummary(entries: List<LogEntry>, states: List<Status>, sdk: Int): String {
    val counts = JSONObject()
    LogSource.values().forEach { source ->
        val rows = entries.filter { it.source == source }
        counts.put(source.name, JSONObject().put("entries", rows.size)
            .put("warnings", rows.count { it.level.equals("WARN", true) })
            .put("errors", rows.count { it.level.equals("ERROR", true) }))
    }
    val containers = JSONObject()
    Status.values().forEach { state -> containers.put(state.name, states.count { it == state }) }
    return JSONObject().put("appVersion", BuildConfig.VERSION_NAME).put("androidApi", sdk)
        .put("containers", containers).put("retainedLogs", counts).toString(2)
}

@Composable
internal fun DiagnosticExport(entries: List<LogEntry>, containers: List<ContainerRecord>, onError: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val title = stringResource(R.string.diagnostics_export)
    val error = stringResource(R.string.diagnostics_failed)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val summary = pending
        pending = null
        if (uri != null && summary != null) {
            saving = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                            it.write(summary.toByteArray(Charsets.UTF_8))
                        }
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
    DsButton(title, { confirm = true }, kind = ButtonKind.Outline, compact = true, busy = saving, enabled = pending == null && !saving)
    if (confirm) ConfirmDialog(title, stringResource(R.string.diagnostics_description),
        stringResource(R.string.diagnostics_choose), onConfirm = {
            confirm = false
            try {
                pending = diagnosticSummary(entries, containers.map { it.state }, Build.VERSION.SDK_INT)
                picker.launch("prootdesk-diagnostics.json")
            } catch (_: Exception) {
                pending = null
                onError(error)
            }
        }, onDismiss = { confirm = false })
}
