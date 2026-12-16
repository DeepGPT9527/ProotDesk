package dev.prootdesk

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prootdesk.ui.ButtonKind
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.CheckRow
import dev.prootdesk.ui.DsButton
import dev.prootdesk.ui.DsDialog
import dev.prootdesk.ui.DsField
import dev.prootdesk.ui.Hint
import dev.prootdesk.ui.RadioRow
import dev.prootdesk.ui.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object ContainerOpenInput {
    // Defaults accept old bare numbers too, but UDP can never become a web-page target.
    fun tcpPort(raw: String?): Int? {
        val match = Regex("^([0-9]{1,5})(?:/tcp)?$", RegexOption.IGNORE_CASE).matchEntire(raw?.trim().orEmpty()) ?: return null
        return match.groupValues[1].toIntOrNull()?.takeIf { it in 1..65535 }
    }
    fun tcpPorts(ports: List<String>): List<Int> = ports.mapNotNull(::tcpPort).distinct()
    fun manualPort(raw: String): Int {
        require(raw.matches(Regex("[0-9]{1,5}"))) { "手工端口须为 1–65535 的整数，不含协议或地址" }
        return raw.toInt().also { require(it in 1..65535) { "端口须在 1–65535 范围内" } }
    }
    fun url(port: Int): String {
        require(port in 1..65535) { "端口须在 1–65535 范围内" }
        return "http://127.0.0.1:$port/"
    }
}

private fun openContainerWeb(context: Context, port: Int) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(ContainerOpenInput.url(port)))
        .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}

/** What a container card needs to offer "open in browser": state plus one request entry point. */
@Stable
class ContainerOpener internal constructor(val running: Boolean, val opening: Boolean, val request: (forceChooser: Boolean) -> Unit)

/**
 * Opens a local HTTP URL only; it neither publishes a service nor configures a listener.
 * Call once per container card: it also owns the port chooser dialog.
 */
@Composable
fun rememberContainerOpener(engine: Engine, container: ContainerRecord, onError: (String) -> Unit): ContainerOpener {
    val context = LocalContext.current
    val containers by engine.containers.collectAsStateWithLifecycle()
    val current = containers.find { it.id == container.id }
    val scope = rememberCoroutineScope()
    var choosing by remember(engine, container.id) { mutableStateOf(false) }
    var opening by remember(engine, container.id) { mutableStateOf(false) }
    var selectedPort by remember(engine, container.id) { mutableStateOf<Int?>(null) }
    var manual by remember(engine, container.id) { mutableStateOf("") }
    var rememberDefault by remember(engine, container.id) { mutableStateOf(false) }
    var error by remember(engine, container.id) { mutableStateOf<String?>(null) }
    val running = current?.state == Status.RUNNING
    val tcpPorts = ContainerOpenInput.tcpPorts(current?.ports.orEmpty())
    val storedDefault = ContainerOpenInput.tcpPort(current?.defaultOpenPort)

    fun report(message: String) { error = message; onError(message) }
    fun showChooser(latest: ContainerRecord) {
        val ports = ContainerOpenInput.tcpPorts(latest.ports)
        val preferred = ContainerOpenInput.tcpPort(latest.defaultOpenPort)
        selectedPort = if (preferred != null && preferred in ports) preferred else if (preferred == null) ports.firstOrNull() else null
        manual = if (preferred != null && preferred !in ports) preferred.toString() else ""
        rememberDefault = preferred != null
        error = null; choosing = true
    }
    fun open(port: Int, storePreference: Boolean?) {
        if (opening) return
        if (engine.containers.value.none { it.id == container.id && it.state == Status.RUNNING }) {
            report("容器未运行，不能打开服务。请先启动容器并确认服务正在监听 TCP 端口。"); return
        }
        opening = true; error = null
        scope.launch {
            var phase = "default"
            try {
                if (storePreference != null) {
                    withContext(Dispatchers.IO) {
                        engine.setDefaultOpenPort(container.id, if (storePreference) "$port/tcp" else null)
                    }
                }
                // A container can stop while its preference is being committed.
                check(engine.containers.value.any { it.id == container.id && it.state == Status.RUNNING }) {
                    "容器已停止，请重新启动后再打开服务"
                }
                phase = "browser"
                openContainerWeb(context, port)
                choosing = false
                withContext(Dispatchers.IO) { engine.clientEvent("已请求浏览器打开容器本机 TCP 服务") }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                withContext(Dispatchers.IO) { engine.clientEvent("打开容器服务失败：${e.javaClass.simpleName}", true) }
                report(when (e) {
                    is ActivityNotFoundException -> "没有可以打开 HTTP 网页的应用，请先安装或启用浏览器。"
                    is SecurityException -> "系统拒绝打开浏览器，请检查应用权限或设备限制。"
                    else -> if (phase == "default" && storePreference != null)
                        "保存默认端口或检查容器状态失败（${e.javaClass.simpleName}）。请确认容器仍在运行后重试。"
                    else "无法请求浏览器打开服务（${e.javaClass.simpleName}）。请确认容器仍在运行且有可用浏览器。"
                })
            } finally { opening = false }
        }
    }
    fun requestOpen(forceChooser: Boolean) {
        val latest = engine.containers.value.find { it.id == container.id }
        if (latest == null || latest.state != Status.RUNNING) {
            report("容器未运行，请先启动容器后再打开服务"); return
        }
        val preferred = ContainerOpenInput.tcpPort(latest.defaultOpenPort)
        val ports = ContainerOpenInput.tcpPorts(latest.ports)
        if (forceChooser || (preferred == null && ports.size != 1)) showChooser(latest)
        else open(preferred ?: ports.single(), storePreference = null)
    }

    if (choosing) DsDialog(title = "打开容器服务", subtitle = current?.name ?: "容器已不存在", onDismiss = { choosing = false },
        dismissible = !opening, progress = opening, buttons = {
            DsButton("取消", { choosing = false }, kind = ButtonKind.Ghost, enabled = !opening)
            DsButton("打开", {
                try { open(selectedPort ?: ContainerOpenInput.manualPort(manual), rememberDefault) }
                catch (e: IllegalArgumentException) { report(e.message ?: "打开端口无效") }
            }, enabled = running && !opening)
        }) {
        Hint("以 HTTP 打开手机本机地址 127.0.0.1。不会配置端口映射或自动监听；服务需要自行启动并监听该 TCP 端口。")
        if (tcpPorts.isEmpty()) Callout(if (current?.ports.orEmpty().any { it.endsWith("/udp", true) })
            "只有 UDP 或没有有效 TCP 声明；UDP 不能作为 HTTP 网页打开。请手工输入真正的 TCP 服务端口。"
        else "未声明 TCP 端口，请手工输入服务实际监听的端口。")
        Column {
            tcpPorts.forEach { port ->
                RadioRow("$port/tcp", selected = selectedPort == port, onClick = { selectedPort = port }, enabled = !opening, mono = true)
            }
            RadioRow("手工选择 TCP 端口", selected = selectedPort == null, onClick = { selectedPort = null }, enabled = !opening)
        }
        if (selectedPort == null) DsField(manual, { manual = it }, label = "端口 · 1–65535", enabled = !opening, mono = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        CheckRow("记为此容器的默认打开端口", rememberDefault, { rememberDefault = it }, enabled = !opening)
        if (storedDefault != null) Hint("取消勾选并打开，可清除已记住的默认端口。")
        if (!running) Callout("容器已停止或正在切换状态，暂不能打开。", tone = Tone.Danger)
        error?.let { Callout(it, tone = Tone.Danger) }
    }
    return ContainerOpener(running, opening) { requestOpen(it) }
}
