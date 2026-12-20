package dev.prootdesk

import android.widget.Toast
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Ds
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.Hint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CrashRecoveryPrompt(
    recovery: CrashRecovery,
    visible: Boolean,
    onReview: () -> Unit,
    onLogs: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(recovery) { mutableStateOf(false) }
    val pending by recovery.pending.collectAsStateWithLifecycle()
    val crash = pending ?: return
    if (!visible) return

    fun finish(next: () -> Unit = {}) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (!withContext(Dispatchers.IO) { recovery.acknowledge() }) {
                    Toast.makeText(context, R.string.crash_ack_failed, Toast.LENGTH_LONG).show()
                }
                next()
            } finally {
                busy = false
            }
        }
    }

    DsDialog(title = stringResource(R.string.crash_title), onDismiss = { finish() }, dismissible = !busy,
        progress = busy, buttons = {
            DsButton(stringResource(R.string.crash_dismiss), { finish() }, kind = ButtonKind.Ghost, enabled = !busy)
            DsButton(stringResource(R.string.crash_logs), { finish(onLogs) }, kind = ButtonKind.Outline, enabled = !busy)
            DsButton(stringResource(R.string.crash_review), { finish(onReview) }, enabled = !busy)
        }) {
        Text(crash.summary(), style = Ds.mono)
        Text(stringResource(R.string.crash_review_hint))
        Hint(stringResource(R.string.crash_logs_hint))
    }
}
