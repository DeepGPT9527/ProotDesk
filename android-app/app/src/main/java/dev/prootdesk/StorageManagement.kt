package dev.prootdesk

import android.os.StatFs
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun StorageManagement(engine: Engine, onError: (String) -> Unit) {
    val context = LocalContext.current
    val containers by engine.containers.collectAsStateWithLifecycle()
    val images by engine.images.collectAsStateWithLifecycle()
    val volumes by engine.volumes.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var report by remember(engine) { mutableStateOf<StorageReport?>(null) }
    var pendingClear by remember(engine) { mutableStateOf<CachePreview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun reload(clear: CachePreview? = null) {
        if (busy) return
        busy = true
        notice = null
        scope.launch {
            try {
                if (clear != null) {
                    try {
                        val removed = engine.clearDownloadCache(clear)
                        notice = context.getString(R.string.storage_clear_done, displayBytes(removed))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onError(context.getString(when (e) {
                            is CacheBusy -> R.string.storage_busy
                            is CacheChanged -> R.string.storage_changed
                            else -> R.string.storage_clear_failed
                        }))
                    }
                }
                report = withContext(Dispatchers.IO) {
                    val root = context.filesDir
                    engine.storageReport(StatFs(root.absolutePath).availableBytes)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                report = null
                onError(context.getString(R.string.storage_read_failed))
            } finally { busy = false }
        }
    }
    LaunchedEffect(engine) { reload() }

    Panel {
        PanelHeading(stringResource(R.string.storage_total))
        StorageValue(stringResource(R.string.storage_available), report?.availableBytes)
        Hairline()
        StorageValue(stringResource(R.string.storage_app), report?.appBytes)
        Hint(stringResource(R.string.storage_explanation))
        if (report?.incomplete == true) Hint(stringResource(R.string.storage_incomplete), tone = Tone.Warn)
        DsButton(stringResource(if (busy) R.string.storage_loading else R.string.storage_refresh), { reload() },
            modifier = Modifier.fillMaxWidth(), kind = ButtonKind.Outline, enabled = !busy)
    }
    val preview = report?.cleanup
    Panel {
        PanelHeading(stringResource(R.string.storage_cleanup))
        if (preview != null) StorageValue(stringResource(R.string.storage_files, preview.files.size), preview.bytes)
        Hint(stringResource(R.string.storage_cleanup_hint))
        notice?.let { Hint(it, tone = Tone.Ok) }
        DsButton(stringResource(R.string.storage_clear_cache), { pendingClear = preview },
            modifier = Modifier.fillMaxWidth(), kind = ButtonKind.Outline, enabled = !busy && !preview?.files.isNullOrEmpty())
    }
    report?.groups?.forEach { group ->
        val title = stringResource(when (group.key) {
            "containers" -> R.string.storage_containers
            "images" -> R.string.storage_images
            "volumes" -> R.string.storage_volumes
            "mappings" -> R.string.storage_mappings
            "cache" -> R.string.storage_cache
            else -> R.string.storage_other
        })
        Panel {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                PanelHeading(title, Modifier.weight(1f))
                Text(displayBytes(group.bytes), color = Ds.colors.text, style = Ds.monoTitle)
            }
            val rows = group.entries.take(8).map { entry ->
                val label = when (group.key) {
                    "containers" -> containers.firstOrNull { it.id == entry.label }?.name ?: entry.label
                    "images" -> images.firstOrNull { it.id == entry.label }?.reference ?: entry.label
                    "volumes" -> volumes.firstOrNull { it.id == entry.label }?.name?.ifBlank { entry.label } ?: entry.label
                    else -> entry.label
                }
                StorageEntry(label, entry.bytes)
            }
            rows.forEach { row ->
                Hairline()
                StorageValue(row.label, row.bytes)
            }
            if (group.entries.size > rows.size) {
                Hint(stringResource(R.string.storage_more_entries, group.entries.size - rows.size))
            }
        }
    }
    Callout(stringResource(R.string.storage_protection), tone = Tone.Warn)
    pendingClear?.let { plan ->
        ConfirmDialog(
            title = stringResource(R.string.storage_clear_title),
            text = stringResource(R.string.storage_clear_confirm, plan.files.size, displayBytes(plan.bytes)),
            confirmLabel = stringResource(R.string.storage_clear_cache), onDismiss = { pendingClear = null },
            danger = true, confirmEnabled = !busy,
            onConfirm = { pendingClear = null; reload(plan) },
        )
    }
}

@Composable
private fun StorageValue(label: String, bytes: Long?) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = Ds.colors.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = androidx.compose.material3.MaterialTheme.typography.bodyMedium)
        Text(bytes?.let(::displayBytes) ?: stringResource(R.string.storage_loading), color = Ds.colors.text, style = Ds.mono)
    }
}
