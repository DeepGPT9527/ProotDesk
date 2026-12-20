package dev.prootdesk

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.ConfirmDialog
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.Panel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun RestoreReviewPanel(engine: Engine, onError: (String) -> Unit) {
    val reviews by engine.restoreReviews.collectAsStateWithLifecycle()
    if (reviews.isEmpty()) return
    val scope = rememberCoroutineScope()
    var selected by remember(engine) { mutableStateOf<RestoreReview?>(null) }
    var busy by remember(engine) { mutableStateOf(false) }
    var limit by remember(engine) { mutableStateOf(5) }
    val failed = stringResource(R.string.restore_review_failed)
    Text(stringResource(R.string.restore_review_count, reviews.size), color = Ds.colors.text)
    reviews.take(limit).forEach { row ->
        Panel(spacing = 6.dp) {
            if (row.id.isNotEmpty()) Text(row.id, color = Ds.colors.textMuted, style = Ds.monoSmall)
            when (row.state) {
                RestoreReview.State.BLOCKED -> Callout(stringResource(R.string.restore_review_blocked))
                RestoreReview.State.PUBLISHED -> Text(stringResource(R.string.restore_review_published), color = Ds.colors.text)
                RestoreReview.State.TEMP -> Text(stringResource(R.string.restore_review_temp), color = Ds.colors.text)
                RestoreReview.State.UNPUBLISHED -> Text(
                    stringResource(R.string.restore_review_sources, row.removable.size, row.retained), color = Ds.colors.text)
            }
            if (row.state != RestoreReview.State.BLOCKED) {
                DsButton(stringResource(R.string.restore_review_cleanup), { selected = row },
                    kind = ButtonKind.Tonal, enabled = !busy)
            }
        }
    }
    if (reviews.size > limit) DsButton(stringResource(R.string.restore_review_more), { limit += 5 })
    selected?.let { row ->
        val details = if (row.removable.isEmpty()) stringResource(R.string.restore_review_private)
            else stringResource(R.string.restore_review_delete, row.removable.size, row.retained) +
                "\n" + row.removable.take(4).joinToString("\n") + if (row.removable.size > 4) "\n…" else ""
        ConfirmDialog(title = stringResource(R.string.restore_review_confirm), subtitle = row.id,
            text = details, confirmLabel = stringResource(R.string.restore_review_cleanup),
            busy = busy, danger = true, confirmEnabled = row in reviews,
            onDismiss = { selected = null },
            onConfirm = {
                if (!busy) {
                    busy = true
                    scope.launch {
                        try { engine.cleanupRestore(row) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { onError(failed) }
                        finally { busy = false; selected = null }
                    }
                }
            })
    }
}
