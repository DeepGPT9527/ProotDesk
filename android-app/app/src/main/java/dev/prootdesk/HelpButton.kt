package dev.prootdesk

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog

@Composable
internal fun HelpButton(title: String, detail: String, modifier: Modifier = Modifier) {
    var open by remember(title) { mutableStateOf(false) }
    val label = stringResource(R.string.help_for, title)
    IconButton(onClick = { open = true }, modifier = modifier.size(44.dp)) {
        Box(Modifier.size(22.dp).border(1.5.dp, Ds.colors.accent, CircleShape)
            .clearAndSetSemantics { contentDescription = label }, contentAlignment = Alignment.Center) {
            Text("?", color = Ds.colors.accent, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
    if (open) DsDialog(title = title, onDismiss = { open = false }, buttons = {
        DsButton(stringResource(R.string.help_close), { open = false }, kind = ButtonKind.Ghost)
    }) {
        Text(detail, color = Ds.colors.text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun HelpHeading(title: String, detail: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        PanelHeading(title, Modifier.weight(1f))
        HelpButton(title, detail)
    }
}
