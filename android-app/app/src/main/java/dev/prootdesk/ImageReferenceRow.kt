package dev.prootdesk

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsIcons
import kotlinx.coroutines.delay

/** Copy the model value verbatim, independently of the row's visual ellipsis. */
internal fun copyImageReference(reference: String, write: (String) -> Unit): Result<Unit> =
    runCatching { write(reference) }

/** Non-overlapping text and copy control. Short text keeps the control immediately alongside it. */
@Composable
internal fun ImageReferenceRow(reference: String, modifier: Modifier = Modifier, leadingIcon: Boolean = false,
    compact: Boolean = false, dense: Boolean = false) {
    val context = LocalContext.current
    val colors = Ds.colors
    var copied by remember(reference) { mutableStateOf(false) }
    LaunchedEffect(reference, copied) {
        if (copied) { delay(1500); copied = false }
    }
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (leadingIcon) Icon(DsIcons.Layers, null, Modifier.size(14.dp), tint = colors.textMuted)
        Text(reference, Modifier.weight(1f, fill = false), color = if (compact) colors.textMuted else colors.textSecondary,
            style = if (compact) Ds.monoSmall else Ds.mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButton(onClick = {
            val result = copyImageReference(reference) { value ->
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: error("Clipboard service unavailable")
                clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.home_ref), value))
            }
            copied = result.isSuccess
            if (result.isFailure) Toast.makeText(context, context.getString(R.string.home_ref_copy_failed), Toast.LENGTH_SHORT).show()
        }, modifier = Modifier.size(40.dp, if (dense) 26.dp else 40.dp)) {
            Icon(if (copied) DsIcons.Check else DsIcons.Copy,
                if (copied) context.getString(R.string.home_ref_copied) else context.getString(R.string.home_ref_copy), Modifier.size(if (dense) 14.dp else 18.dp),
                tint = if (copied) colors.ok else colors.textMuted)
        }
    }
}
