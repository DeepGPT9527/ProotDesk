package dev.prootdesk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

@Composable
internal fun ContainerUsageDialog(engine: Engine, container: ContainerRecord, onDismiss: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val running = container.state == Status.RUNNING
    var usage by remember(container.id, running) { mutableStateOf<ContainerUsage?>(null) }
    var loading by remember(container.id, running) { mutableStateOf(running) }

    LaunchedEffect(lifecycle, engine, container.id, running) {
        if (!running) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val sampler = ProcUsageSampler()
            usage = null
            loading = true
            while (isActive) {
                usage = withContext(Dispatchers.IO) { sampler.sample { engine.usageSupervisors(container.id) } }
                loading = false
                delay(2000)
            }
        }
    }

    DsDialog(title = stringResource(R.string.usage_title), subtitle = container.name, onDismiss = onDismiss,
        progress = loading, buttons = {
            DsButton(stringResource(R.string.usage_close), onDismiss, kind = ButtonKind.Outline)
        }) {
        val current = usage
        val unknown = stringResource(R.string.usage_unknown)
        val waiting = stringResource(R.string.usage_waiting)
        val fallback = if (loading) waiting else unknown
        UsageRow(stringResource(R.string.usage_cpu), current?.cpuPercent?.let(::formatUsageCpu)
            ?: if (current != null) waiting else fallback)
        Hairline()
        UsageRow(stringResource(R.string.usage_memory), current?.rssBytes?.let(::displayBytes) ?: fallback)
        Hairline()
        UsageRow(stringResource(R.string.usage_processes), current?.processCount?.toString() ?: fallback)
        when {
            !running -> Callout(stringResource(R.string.usage_stopped), tone = Tone.Warn)
            !loading && current == null -> Callout(stringResource(R.string.usage_unavailable), tone = Tone.Warn)
            else -> Hint(stringResource(R.string.usage_interval))
        }
        Hint(stringResource(R.string.usage_notes))
    }
}

@Composable
private fun UsageRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = Ds.colors.textSecondary)
        Text(value, style = Ds.monoTitle, color = Ds.colors.text)
    }
}
