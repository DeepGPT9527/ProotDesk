package dev.prootdesk

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsField
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.EmptyState

@Composable
internal fun FileContainerPage(
    containers: List<ContainerRecord>, query: String, onQuery: (String) -> Unit,
    recentDirectories: Map<String, String>, onOpen: (ContainerRecord) -> Unit,
) {
    val candidates = MainFileNavigation.candidates(containers, query)
    Column(Modifier.fillMaxSize().padding(horizontal = Ds.gutter, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DsField(query, onQuery, label = stringResource(R.string.home_search_files),
            placeholder = stringResource(R.string.home_file_hint), mono = true,
            trailing = { HelpButton(stringResource(R.string.home_search_files), stringResource(R.string.home_file_help)) })
        if (candidates.isEmpty()) {
            EmptyState(DsIcons.FolderOpen, stringResource(R.string.home_file_empty), stringResource(R.string.home_file_empty_help))
        } else LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(candidates, key = { it.id }) { container ->
                OutlinedButton(
                    onClick = { onOpen(container) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = Ds.controlShape,
                    border = BorderStroke(1.dp, Ds.colors.borderStrong),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(DsIcons.FolderOpen, null, Modifier.size(20.dp), tint = Ds.colors.textSecondary)
                        Column(Modifier.weight(1f)) {
                            Text(container.name, color = Ds.colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            recentDirectories[container.id]?.let { path ->
                                Text(stringResource(R.string.home_recent, path), color = Ds.colors.textMuted,
                                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        StatusLine(container.state)
                    }
                }
            }
        }
    }
}
