package dev.prootdesk

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsIcons
import dev.prootdesk.ui.Hairline
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.SwitchRow
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun NetworkSettings(engine: Engine, onError: (String) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val current by engine.ipFamilies.collectAsStateWithLifecycle()
    var ipv4 by remember(current) { mutableStateOf(current.ipv4) }
    var ipv6 by remember(current) { mutableStateOf(current.ipv6) }
    var saving by remember(engine) { mutableStateOf(false) }
    var error by remember(engine) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun set(v4: Boolean, v6: Boolean) {
        if (!v4 && !v6) { error = context.getString(R.string.download_required); return }
        ipv4 = v4; ipv6 = v6; error = null
    }
    Panel(spacing = 8.dp) {
        HelpHeading(context.getString(R.string.download_heading), context.getString(R.string.page_ip_help))
        SwitchRow("IPv4", ipv4, { set(it, ipv6) }, enabled = !saving)
        Hairline()
        SwitchRow("IPv6", ipv6, { set(ipv4, it) }, enabled = !saving)
        Hint(context.getString(R.string.page_ip_required))
        error?.let { Callout(it, tone = Tone.Danger) }
        DsButton(if (saving) context.getString(R.string.download_saving) else context.getString(R.string.download_save), {
            val v4 = ipv4; val v6 = ipv6
            saving = true; error = null
            scope.launch {
                try { withContext(Dispatchers.IO) { engine.setIpFamilies(v4, v6) } }
                catch (e: Exception) {
                    if (e is CancellationException) throw e
                    withContext(Dispatchers.IO) { engine.clientEvent("保存下载地址族失败：${e.javaClass.simpleName}", true) }
                    val message = context.getString(R.string.download_save_failed, e.javaClass.simpleName)
                    error = message; onError(message)
                } finally { saving = false }
            }
        }, icon = DsIcons.Save, busy = saving, enabled = (ipv4 || ipv6) && (ipv4 != current.ipv4 || ipv6 != current.ipv6))
    }
}
