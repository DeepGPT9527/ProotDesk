package dev.prootdesk

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException

internal data class MappingRepair(val old: VolumeMount, val replacement: String?)

@Composable
internal fun MappingRepairPanel(
    engine: Engine, container: ContainerRecord, dirty: Boolean, busy: Boolean, onRepair: (MappingRepair) -> Unit,
) {
    var revision by remember { mutableIntStateOf(0) }
    var issues by remember { mutableStateOf<List<VolumeMount>>(emptyList()) }
    var checking by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf<VolumeMount?>(null) }
    var prompt by remember { mutableStateOf<MappingRepair?>(null) }
    LaunchedEffect(engine, container.id, container.state, container.mounts, revision) {
        checking = true
        failed = false
        try {
            issues = engine.unavailableMappings(container.id)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            issues = emptyList()
            failed = true
        } finally { checking = false }
    }
    val stopped = container.state == Status.STOPPED || container.state == Status.ERROR
    val canRepair = !dirty && !busy && !checking && stopped
    if (failed) Callout(stringResource(R.string.mapping_check_failed), tone = Tone.Warn)
    if (!checking && !failed && revision > 0 && issues.isEmpty()) Hint(stringResource(R.string.mapping_ok), tone = Tone.Ok)
    val broken = issues
    if (broken.isNotEmpty()) {
        Callout(stringResource(R.string.mapping_broken, broken.size), tone = Tone.Warn)
        if (!stopped) Hint(stringResource(R.string.mapping_stop_first))
        else if (dirty) Hint(stringResource(R.string.mapping_pending_draft))
        // Show one at a time so many broken bindings cannot bury all the configuration fields.
        var index by remember(broken) { mutableIntStateOf(0) }
        val old = broken[index]
        Panel(tone = Tone.Warn, spacing = 8.dp) {
            Text("${old.sourcePath} → ${old.target}", style = Ds.mono, color = Ds.colors.text)
            DsButton(stringResource(if (old.kind == MountKind.FILE) R.string.mapping_pick_file else R.string.mapping_pick_folder),
                { picker = old }, Modifier.fillMaxWidth(), kind = ButtonKind.Tonal, icon = DsIcons.FolderOpen, enabled = canRepair)
            DsButton(stringResource(R.string.mapping_detach), { prompt = MappingRepair(old, null) },
                kind = ButtonKind.DangerGhost, icon = DsIcons.Trash2, enabled = canRepair, compact = true)
            if (broken.size > 1) DsButton(stringResource(R.string.mapping_next), { index = (index + 1) % broken.size },
                kind = ButtonKind.Ghost, enabled = !busy && !checking, compact = true)
        }
    }
    DsButton(stringResource(R.string.mapping_recheck), { revision++ }, kind = ButtonKind.Ghost,
        icon = DsIcons.RefreshCw, enabled = !busy, busy = checking, compact = true)
    picker?.let { old ->
        MappingSourcePicker(engine, old.kind, onSelected = {
            picker = null
            prompt = MappingRepair(old, it.path)
        }, onDismiss = { picker = null })
    }
    prompt?.let { action ->
        val path = action.replacement
        ConfirmDialog(
            title = stringResource(if (path == null) R.string.mapping_detach_title else R.string.mapping_relink_title),
            text = if (path == null) stringResource(R.string.mapping_detach_hint, action.old.sourcePath, action.old.target)
                else stringResource(R.string.mapping_relink_hint, action.old.sourcePath, path, action.old.target),
            confirmLabel = stringResource(if (path == null) R.string.mapping_detach else R.string.mapping_relink),
            confirmEnabled = canRepair && action.old in issues,
            danger = path == null || path == ".", onDismiss = { prompt = null },
            extra = { if (path == ".") Callout(stringResource(R.string.mapping_root_warning), tone = Tone.Warn) },
            onConfirm = { prompt = null; onRepair(action) },
        )
    }
}
