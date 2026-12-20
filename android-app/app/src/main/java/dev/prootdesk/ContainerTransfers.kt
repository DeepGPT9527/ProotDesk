package dev.prootdesk

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.DsField
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal class ContainerTransfers(val backup: (ContainerRecord) -> Unit, val clone: (ContainerRecord) -> Unit, val restore: () -> Unit)

internal class ContainerTransferTask(private val job: Job, initialStage: String) {
    private val latest = MutableStateFlow(ContainerTransferProgress(initialStage, 0))
    val progress = latest.asStateFlow()
    private val cancellation = MutableStateFlow(false)
    val cancelling = cancellation.asStateFlow()

    @Synchronized
    fun setStage(stage: String) {
        latest.update { if (it.stage == stage) it else ContainerTransferProgress(stage, 0) }
    }

    // The button may still be visible for a frame after the IO thread enters publication.
    @Synchronized
    fun requestCancel(): Boolean {
        if (!job.isActive || latest.value.stage == "publish") return false
        cancellation.value = true
        job.cancel()
        return true
    }

    fun report(event: ContainerTransferProgress) {
        // A delayed IO callback must not replace a newer stage or roll its counter back.
        latest.update { current ->
            if (current.stage == event.stage && event.bytes >= current.bytes) event else current
        }
    }
}

internal fun ContainerTransferProgress.stagePercent(): Int? {
    val total = totalBytes?.takeIf { it > 0 && bytes in 0..it } ?: return null
    return (bytes * 100.0 / total).toInt()
}

@Composable
internal fun rememberContainerTransfers(
    engine: Engine,
    containers: List<ContainerRecord>,
    onError: (String) -> Unit,
    onRestored: (String) -> Unit,
): ContainerTransfers {
    val context = LocalContext.current
    val transfers = engine.documentTransfers
    val transfer by transfers.state.collectAsStateWithLifecycle()
    var prompt by remember { mutableStateOf<ContainerRecord?>(null) }
    var destinationId by rememberSaveable { mutableStateOf<String?>(null) }
    var source by rememberSaveable { mutableStateOf<Uri?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var cloneTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var cloneName by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(transfer) {
        val result = transfer as? DocumentTransfer.Finished ?: return@LaunchedEffect
        if (!transfers.consume(result)) return@LaunchedEffect
        val hint = result.failureHint
        if (hint != null) {
            onError(context.getString(hint))
        } else {
            result.containerId?.let(onRestored)
            val notice = when {
                result.cancelled && result.cloned -> R.string.clone_cancelled
                result.cancelled && result.restoring -> R.string.restore_cancelled
                result.cancelled -> R.string.backup_cancelled
                result.cloned -> R.string.clone_done
                result.restoring -> R.string.restore_done
                else -> R.string.backup_done
            }
            Toast.makeText(context, notice, Toast.LENGTH_LONG).show()
        }
    }

    fun startClone(record: ContainerRecord) {
        val newName = cloneName.trim()
        val owner = engine
        val started = transfers.start(restoring = true, cloned = true) { task ->
            owner.cloneContainer(record.id, newName, onProgress = task::report, progress = task::setStage)
        }
        if (!started) onError(context.getString(R.string.transfer_busy))
    }

    fun start(uri: Uri, backupId: String? = null) {
        val newName = name.trim()
        val owner = engine
        val started = transfers.start(backupId == null) { task ->
            if (backupId == null) {
                owner.restoreContainer(uri, newName, onProgress = task::report, progress = task::setStage)
            } else {
                owner.backupContainer(backupId, uri, onProgress = task::report, progress = task::setStage)
                null
            }
        }
        if (!started) onError(context.getString(R.string.transfer_busy))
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
    cloneTarget?.let { id ->
        val invalid = when {
            cloneName.any { it.isISOControl() } -> R.string.restore_invalid_name
            containers.any { it.name == cloneName.trim() } -> R.string.restore_duplicate_name
            else -> null
        }
        ConfirmDialog(
            stringResource(R.string.clone_title), stringResource(R.string.clone_hint),
            stringResource(R.string.clone_action), {
                val record = containers.firstOrNull { it.id == id }
                cloneTarget = null
                when {
                    record == null -> onError(context.getString(R.string.clone_failed))
                    record.state != Status.STOPPED -> onError(context.getString(R.string.clone_stop))
                    else -> startClone(record)
                }
            }, { cloneTarget = null },
            confirmEnabled = cloneName.isNotBlank() && invalid == null,
            extra = {
                DsField(cloneName, { cloneName = it }, stringResource(R.string.restore_name),
                    mono = true, error = invalid?.let { stringResource(it) })
            },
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
    (transfer as? DocumentTransfer.Running)?.let {
        ContainerTransferDialog(it.task)
    }

    return ContainerTransfers(
        clone = { record ->
            if (record.state != Status.STOPPED) onError(context.getString(R.string.clone_stop))
            else {
                cloneTarget = record.id
                cloneName = "${record.name}-copy"
            }
        },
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

@Composable
internal fun ContainerTransferDialog(task: ContainerTransferTask) {
    val cancelling by task.cancelling.collectAsStateWithLifecycle()
    val current = task.progress.collectAsStateWithLifecycle().value
    val stage = current.stage
    val showBytes = !cancelling && stage != "publish"
    val percent = if (showBytes) current.stagePercent() else null
    val message = when {
        cancelling -> R.string.transfer_cancelling
        stage == "read" -> R.string.restore_read
        stage == "unpack" -> R.string.restore_unpack
        stage == "publish" -> R.string.restore_publish
        stage == "write" -> R.string.backup_write
        else -> R.string.backup_pack
    }
    DsDialog(stringResource(message), onDismiss = {}, dismissible = false, progress = percent == null, buttons = {
        DsButton(stringResource(R.string.common_cancel), {
            task.requestCancel()
        }, kind = ButtonKind.Ghost, enabled = !cancelling && stage != "publish")
    }) {
        if (showBytes) {
            val bytes = displayBytes(current.bytes)
            val summary = if (percent == null) {
                stringResource(R.string.transfer_bytes_unknown, bytes)
            } else {
                LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth(),
                    color = Ds.colors.accent, trackColor = Ds.colors.sunken)
                stringResource(R.string.transfer_bytes_known, bytes, displayBytes(current.totalBytes), "$percent%")
            }
            Text(summary, style = Ds.mono)
        }
        Text(stringResource(R.string.transfer_wait))
    }
}
