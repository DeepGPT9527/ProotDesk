package dev.prootdesk

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val BASE = "https://terminal.prootdesk.local/terminal/"
private const val INDEX = BASE + "index.html"
private const val BRIDGE = "ProotDeskTerminalBridge"

internal fun terminalAssetName(method: String, url: String): String? {
    if (method != "GET") return null
    return when (url) {
        INDEX, BASE + "terminal.js", BASE + "xterm.js", BASE + "addon-fit.js",
        BASE + "terminal.css", BASE + "xterm.css" -> url.removePrefix(BASE)
        else -> null
    }
}

private fun terminalAsset(assets: AssetManager, request: WebResourceRequest): WebResourceResponse {
    fun missing() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), null)
    val name = terminalAssetName(request.method, request.url.toString()) ?: return missing()
    val mime = when (name.substringAfterLast('.')) {
        "js" -> "application/javascript"
        "css" -> "text/css"
        else -> "text/html"
    }
    return try {
        WebResourceResponse(mime, "UTF-8", assets.open("terminal/$name"))
    } catch (_: java.io.IOException) {
        missing()
    }
}

/** One instance per full-screen attachment. Never carry a WebView or pending callbacks across sessions. */
internal class TerminalEmulatorPage {
    var inputReady by mutableStateOf(false)
        private set
    private var browser: WebView? = null
    private var loaded = false
    private var reader: Job? = null
    private var onFailure: ((Int) -> Unit)? = null
    private var bridge: TerminalEmulatorBridge? = null

    private fun fail(reason: Int) {
        val report = onFailure ?: return
        bridge?.close()
        onFailure = null
        inputReady = false
        reader?.cancel()
        report(reason)
    }

    fun release(host: FrameLayout) {
        onFailure = null
        bridge?.close()
        bridge = null
        inputReady = false
        reader?.cancel()
        loaded = false
        reader = null
        val view = browser ?: return
        browser = null
        host.removeView(view)
        runCatching { view.removeJavascriptInterface(BRIDGE) }
        runCatching { view.stopLoading() }
        runCatching { view.destroy() }
    }

    fun shortcut(key: String) {
        if (!inputReady) return
        try {
            browser?.evaluateJavascript("window.ProotDeskTerminal.key(" + JSONObject.quote(key) + ")") {
                if (it != "true") fail(R.string.term_notice_key_unknown)
            }
        } catch (_: RuntimeException) {
            fail(R.string.term_notice_key_unknown)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun attach(
        host: FrameLayout, scope: CoroutineScope, historyEnd: Long,
        read: suspend (Long, Int) -> TerminalOutput,
        send: suspend (String) -> Unit,
        resize: suspend (Int, Int) -> Unit,
        report: (Int) -> Unit,
    ) {
        onFailure = report
        try {
            val assets = host.context.assets
            val view = WebView(host.context)
            browser = view
            host.addView(view, FrameLayout.LayoutParams(-1, -1))
            view.setBackgroundColor(android.graphics.Color.rgb(12, 14, 16))
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                // Intercept every HTTP(S) request, including failures. WebView's global
                // network block can reject this virtual HTTPS origin before interception.
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            val inputBridge = TerminalEmulatorBridge(scope, send, resize, ::fail) { requestId, result ->
                browser?.evaluateJavascript(
                    "window.ProotDeskTerminal.inputResult($requestId, '$result')", null)
            }
            bridge = inputBridge
            view.addJavascriptInterface(inputBridge, BRIDGE)
            view.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                    terminalAsset(assets, request)

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                override fun onPageFinished(view: WebView, url: String) {
                    if (url == INDEX && browser === view) loaded = true
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    fail(R.string.term_emulator_error)
                    release(host)
                    return true
                }
            }
            view.loadUrl(INDEX)
            reader = scope.launch {
                try {
                    pumpOutput(view, historyEnd, read)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    fail(R.string.term_emulator_error)
                }
            }
        } catch (_: RuntimeException) {
            fail(R.string.term_emulator_error)
            release(host)
        } catch (_: LinkageError) {
            fail(R.string.term_emulator_error)
            release(host)
        }
    }

    private suspend fun pumpOutput(view: WebView, historyEnd: Long, read: suspend (Long, Int) -> TerminalOutput) {
        suspend fun invoke(script: String) = TerminalPageConnection.evaluate { reply ->
            view.evaluateJavascript("window.ProotDeskTerminal && window.ProotDeskTerminal.$script") { reply(it) }
        }
        TerminalPageConnection.awaitReady(documentLoaded = { loaded }, probe = { invoke("ready()") })
        TerminalPageConnection.requireAccepted("reset", attempts = 1) { invoke("beginReplay()") }
        var after = 0L
        while (true) {
            if (!inputReady && after >= historyEnd) {
                // Retained device queries must not inject old replies into a live guest.
                TerminalPageConnection.awaitReady(documentLoaded = { loaded }, pollMillis = 30,
                    probe = { invoke("endReplay($after)") })
                inputReady = true
            }
            val limit = if (inputReady) 65536 else minOf(historyEnd - after, 65536L).toInt()
            val output = withContext(Dispatchers.IO) { read(after, limit) }
            if (output.dataBase64.isEmpty()) {
                if (output.closed) return
                delay(90)
                continue
            }
            TerminalPageConnection.requireAccepted("write") {
                invoke("accept(${output.sequence}, '${output.dataBase64}', ${output.trimmed})")
            }
            after = output.sequence
        }
    }
}

@Composable
internal fun TerminalEmulatorView(
    modifier: Modifier, page: TerminalEmulatorPage, historyEnd: Long,
    read: suspend (Long, Int) -> TerminalOutput, send: suspend (String) -> Unit,
    resize: suspend (Int, Int) -> Unit, onFailure: (Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    AndroidView(
        modifier = modifier,
        factory = { context: Context ->
            FrameLayout(context).also { host -> page.attach(host, scope, historyEnd, read, send, resize, onFailure) }
        },
        update = {},
        onRelease = page::release,
    )
}

private class TerminalEmulatorBridge(
    private val scope: CoroutineScope,
    private val send: suspend (String) -> Unit,
    private val sendResize: suspend (Int, Int) -> Unit,
    private val fail: (Int) -> Unit,
    private val reply: (Int, String) -> Unit,
) {
    @Volatile private var closed = false
    private var lastGrid: TerminalGrid? = null
    private var pendingFit: Job? = null

    fun close() {
        closed = true
        pendingFit?.cancel()
    }

    @JavascriptInterface fun input(requestId: Int, text: String): Boolean {
        if (closed || !scope.isActive || requestId <= 0 || text.isEmpty() || text.toByteArray().size > 65536) return false
        scope.launch {
            try {
                if (closed) return@launch
                send(text)
                if (!closed) reply(requestId, "accepted")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                runCatching { reply(requestId, "unknown") }
                fail(R.string.term_notice_key_unknown)
            }
        }
        return true
    }

    @Suppress("UNUSED_PARAMETER")
    @JavascriptInterface fun inputBlocked(text: String) {
        // Never log, copy, restore or replay unconfirmed interactive keystrokes.
        scope.launch { fail(R.string.term_notice_key_unknown) }
    }

    @JavascriptInterface fun resize(rows: Int, cols: Int) {
        if (rows !in 1..1000 || cols !in 1..1000) return
        scope.launch {
            val grid = TerminalGrid(rows, cols)
            if (closed || grid == lastGrid) return@launch
            lastGrid = grid
            pendingFit?.cancel()
            pendingFit = launch {
                delay(100)
                try {
                    sendResize(rows, cols)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    fail(R.string.term_resize_failed)
                }
            }
        }
    }

    @JavascriptInterface fun failed() {
        scope.launch { fail(R.string.term_emulator_error) }
    }
}
