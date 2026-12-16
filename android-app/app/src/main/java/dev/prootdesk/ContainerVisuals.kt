package dev.prootdesk

import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.StatusLed
import java.util.Locale

fun displayBytes(value: Long?): String {
    if (value == null) return "—"
    var number = value.toDouble(); val units = listOf("B", "KB", "MB", "GB", "TB"); var i = 0
    while (number >= 1024 && i < units.lastIndex) { number /= 1024; i++ }
    return String.format(Locale.getDefault(), if (i == 0) "%.0f %s" else "%.1f %s", number, units[i])
}

/** Display split of an image reference. Purely cosmetic: the full reference stays the identity. */
internal data class ImageRefParts(val name: String, val prefix: String, val tag: String)

internal fun imageRefParts(reference: String): ImageRefParts {
    val digest = reference.substringAfter('@', "")
    val base = reference.substringBefore('@')
    val slash = base.lastIndexOf('/'); val colon = base.lastIndexOf(':')
    val tagged = colon > slash
    val repository = if (tagged) base.substring(0, colon) else base
    val tag = when {
        tagged -> base.substring(colon + 1)
        digest.isNotEmpty() -> digest.substringAfter(':').take(12)
        else -> ""
    }
    return ImageRefParts(repository.substringAfterLast('/').ifBlank { reference }, repository.substringBeforeLast('/', ""), tag)
}

@Composable
internal fun statusLabel(status: Status, exitCode: Int? = null): String = when (status) {
    Status.RUNNING -> stringResource(R.string.home_state_running)
    Status.ERROR -> stringResource(R.string.home_error)
    Status.STARTING -> stringResource(R.string.home_state_starting)
    Status.STOPPING -> stringResource(R.string.home_state_stopping)
    Status.STOPPED -> if (exitCode != null) stringResource(R.string.home_exit, exitCode) else stringResource(R.string.home_state_stopped)
}

@Composable
@ReadOnlyComposable
internal fun statusColor(status: Status): Color = when (status) {
    Status.RUNNING -> Ds.colors.ok
    Status.ERROR -> Ds.colors.danger
    Status.STARTING, Status.STOPPING -> Ds.colors.warn
    Status.STOPPED -> Ds.colors.idle
}

/** Indicator light plus the state in words; colour is never the only carrier of the state. */
@Composable
fun StatusLine(status: Status, exitCode: Int? = null, modifier: Modifier = Modifier) {
    val color = statusColor(status)
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        StatusLed(color, lit = status != Status.STOPPED, pulsing = status == Status.STARTING || status == Status.STOPPING)
        Text(statusLabel(status, exitCode), color = if (status == Status.STOPPED) Ds.colors.textSecondary else color,
            style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}
