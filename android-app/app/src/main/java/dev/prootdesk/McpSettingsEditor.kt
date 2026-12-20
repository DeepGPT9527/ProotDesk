package dev.prootdesk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.BindException
import java.net.URISyntaxException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class McpSetting {
    START, STOP, AUTO_START, LISTENER, ORIGINS, TOKEN, REVOKE, PERMISSIONS;

    fun failure(error: Exception): Int = when {
        error is McpStalePreview -> R.string.mcp_preview_changed
        this == START && error is BindException -> R.string.mcp_port_busy
        this == START && error is McpForegroundRejected -> R.string.mcp_foreground_denied
        this == START -> R.string.mcp_start_failed
        this == STOP -> R.string.mcp_stop_save_failed
        this == REVOKE -> R.string.mcp_revoke_failed
        this == LISTENER && error is IllegalArgumentException -> R.string.mcp_port_invalid
        this == ORIGINS && (error is IllegalArgumentException || error is URISyntaxException) -> R.string.mcp_origins_invalid
        this == TOKEN && error is IllegalArgumentException -> R.string.mcp_token_invalid
        this == PERMISSIONS -> R.string.mcp_permission_save_failed
        else -> R.string.mcp_save_failed
    }

    companion object {
        fun toggle(enabled: Boolean) = if (enabled) START else STOP
    }
}

/** Kept only while this screen is open. In particular, do not put the token in saved instance state. */
internal class McpSettingsEditor(initial: McpLocalSettings) {
    var port by mutableStateOf(initial.port.toString())
    var origins by mutableStateOf(initial.origins.joinToString("\n"))
    var tokenDraft by mutableStateOf("")
    var preview by mutableStateOf<McpPermissionPlan?>(null)
    var busy by mutableStateOf(false)
        private set
    private var error by mutableStateOf<Pair<McpSetting, Int>?>(null)

    fun failureFor(vararg settings: McpSetting): Int? = error?.takeIf { it.first in settings }?.second
    fun clearError() { error = null }

    fun perform(scope: CoroutineScope, setting: McpSetting, onFailure: (Int) -> Unit,
        onSuccess: () -> Unit = {}, save: () -> Unit): Job? {
        if (busy) return null
        busy = true
        error = null
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                try {
                    withContext(Dispatchers.IO) { save() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val message = setting.failure(failure)
                    error = setting to message
                    if (failure is McpStalePreview) preview = null
                    onFailure(message)
                    return@launch
                }
                when (setting) {
                    McpSetting.TOKEN -> tokenDraft = ""
                    McpSetting.PERMISSIONS -> preview = null
                    else -> Unit
                }
                onSuccess()
            } finally {
                busy = false
            }
        }
    }
}
