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
internal fun CompactContainerSearch(value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = Ds.colors
    val label = stringResource(R.string.home_search_containers)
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
            Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(DsIcons.Search, null, Modifier.size(14.dp), tint = colors.textMuted)
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(label, color = colors.textMuted, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = Ds.monoSmall)
                    input()
                }
            }
        },
    )
}
