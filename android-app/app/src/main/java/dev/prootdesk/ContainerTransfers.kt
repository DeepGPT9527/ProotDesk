package dev.prootdesk

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.DsField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal class ContainerTransfers(val backup: (ContainerRecord) -> Unit, val restore: () -> Unit)

@Composable
internal fun rememberContainerTransfers(
    engine: Engine,
    containers: List<ContainerRecord>,
    onError: (String) -> Unit,
    onRestored: (String) -> Unit,
): ContainerTransfers {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var prompt by remember { mutableStateOf<ContainerRecord?>(null) }
    var destinationId by rememberSaveable { mutableStateOf<String?>(null) }
    var source by rememberSaveable { mutableStateOf<Uri?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var transfer by remember { mutableStateOf<Job?>(null) }
    var stage by remember { mutableStateOf("") }
    var cancelling by remember { mutableStateOf(false) }

    fun start(uri: Uri, backupId: String? = null) {
        if (transfer != null) return
        val restoring = backupId == null
        val newName = name.trim()
        stage = if (restoring) "read" else "pack"
        cancelling = false
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transfer = coroutineContext.job
            try {
                if (backupId == null) {
                    val id = engine.restoreContainer(uri, newName) { stage = it }
                    onRestored(id)
                } else {
                    engine.backupContainer(backupId, uri) { stage = it }
                }
                val result = if (restoring) R.string.restore_done else R.string.backup_done
                Toast.makeText(context, result, Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) {
                if (cancelling) {
                    val notice = if (restoring) R.string.restore_cancelled else R.string.backup_cancelled
                    Toast.makeText(context, notice, Toast.LENGTH_LONG).show()
                }
                throw e
            } catch (e: Exception) {
                val hint = context.getString(if (restoring) R.string.restore_failed else R.string.backup_failed)
                val detail = operationFailure(e, hint) { engine.clientEvent(it, true) }
                onError(if (detail == hint) hint else "$hint\n${detail.take(200)}")
            } finally {
                transfer = null
            }
        }
    }

    val destination = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri ->
        val id = destinationId
        destinationId = null
        if (uri != null && id != null) start(uri, id)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        source = uri
        name = ""
    }

    prompt?.let { record ->
        ConfirmDialog(
            stringResource(R.string.backup_action), stringResource(R.string.backup_hint),
            stringResource(R.string.backup_choose), {
                prompt = null
                destinationId = record.id
                try {
                    destination.launch("ProotDesk-${record.id}.tar.gz")
                } catch (_: Exception) {
                    destinationId = null
                    onError(context.getString(R.string.transfer_picker_failed))
                }
            }, { prompt = null }, subtitle = record.name,
        )
    }
    source?.let { uri ->
        val invalid = when {
            name.any { it.isISOControl() } -> R.string.restore_invalid_name
            containers.any { it.name == name.trim() } -> R.string.restore_duplicate_name
            else -> null
        }
        ConfirmDialog(
            stringResource(R.string.restore_title), stringResource(R.string.restore_hint),
            stringResource(R.string.restore_action), {
                source = null
                start(uri)
            }, { source = null },
            confirmEnabled = name.isNotBlank() && invalid == null,
            extra = {
                DsField(name, { name = it }, stringResource(R.string.restore_name),
                    mono = true, error = invalid?.let { stringResource(it) })
            },
        )
    }
    transfer?.let { task ->
        val message = when {
            cancelling -> R.string.transfer_cancelling
            stage == "read" -> R.string.restore_read
            stage == "unpack" -> R.string.restore_unpack
            stage == "publish" -> R.string.restore_publish
            stage == "write" -> R.string.backup_write
            else -> R.string.backup_pack
        }
        DsDialog(stringResource(message), onDismiss = {}, dismissible = false, progress = true, buttons = {
            DsButton(stringResource(R.string.common_cancel), {
                cancelling = true
                task.cancel()
            }, kind = ButtonKind.Ghost, enabled = !cancelling && stage != "publish")
        }) {
            Text(stringResource(R.string.transfer_wait))
        }
    }

    return ContainerTransfers(
        backup = { record ->
            if (record.state == Status.RUNNING) onError(context.getString(R.string.backup_stop))
            else prompt = record
        },
        restore = {
            try {
                picker.launch(arrayOf("*/*"))
            } catch (_: Exception) {
                onError(context.getString(R.string.transfer_picker_failed))
            }
        },
    )
}
