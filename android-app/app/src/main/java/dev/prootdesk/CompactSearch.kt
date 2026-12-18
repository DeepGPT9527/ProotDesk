package dev.prootdesk

import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsIcons

@Composable
internal fun CompactSearch(value: String, onValueChange: (String) -> Unit, label: String, modifier: Modifier = Modifier) {
    val colors = Ds.colors
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.heightIn(min = 40.dp).clip(Ds.controlShape)
            .background(colors.sunken).border(1.dp, colors.border, Ds.controlShape)
            .semantics { contentDescription = label },
        singleLine = true,
        textStyle = Ds.monoSmall.copy(color = colors.text),
        cursorBrush = SolidColor(colors.accent),
        decorationBox = { input ->
            Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (value.isEmpty()) Icon(DsIcons.Search, null, Modifier.size(14.dp), tint = colors.textMuted)
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(label, color = colors.textMuted, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = Ds.monoSmall)
                    input()
                }
                if (value.isNotEmpty()) {
                    androidx.compose.material3.IconButton({ onValueChange("") }, Modifier.size(32.dp)) {
                        Icon(DsIcons.X, stringResource(R.string.home_clear, label), Modifier.size(16.dp), tint = colors.textMuted)
                    }
                }
            }
        },
    )
}
