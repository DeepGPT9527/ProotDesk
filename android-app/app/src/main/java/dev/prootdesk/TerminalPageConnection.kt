package dev.prootdesk

import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

/** Page failures never change Engine session state. A retry only replaces the renderer. */
internal class TerminalPageException(message: String) : Exception(message)

/** WebView encodes a JavaScript string result as a JSON string in its callback. */
internal fun decodeTerminalDiagnostics(raw: String?): JSONObject {
    if (raw == null || raw == "null") throw TerminalPageException("终端页面诊断返回空值")
    try {
        val tokener = JSONTokener(raw)
        val callbackValue = tokener.nextValue()
        if (tokener.nextClean() != '\u0000') throw TerminalPageException("终端页面诊断 JSON 格式异常")
        val json = when (callbackValue) {
            is String -> callbackValue
            is JSONObject -> return callbackValue
            else -> throw TerminalPageException("终端页面诊断返回类型异常")
        }
        return JSONObject(json)
    } catch (e: TerminalPageException) {
        throw e
    } catch (e: JSONException) {
        throw TerminalPageException("终端页面诊断 JSON 格式异常")
    }
}

internal fun formatTerminalTelemetry(d: JSONObject): String {
    fun number(o: JSONObject?, key: String): String = o?.optDouble(key)?.takeIf { it.isFinite() }?.toString() ?: "?"
    fun css(o: JSONObject?, key: String): String = o?.optString(key)?.takeIf {
        it.length in 1..80 && it.matches(Regex("[a-zA-Z0-9#.,()% -]+"))
    } ?: "?"
    fun snapshot(name: String, o: JSONObject?): String {
        val rect = o?.optJSONObject("rect")
        return "$name rect(${number(rect, "x")},${number(rect, "y")},${number(rect, "width")}×${number(rect, "height")})\n" +
            "display=${css(o, "display")} visibility=${css(o, "visibility")} opacity=${css(o, "opacity")}\n" +
            "fg=${css(o, "foreground")} bg=${css(o, "background")}"
    }
    val directives = listOf("default-src", "script-src", "script-src-elem", "script-src-attr", "style-src", "style-src-elem", "style-src-attr", "font-src", "img-src", "connect-src", "media-src", "object-src", "frame-src", "child-src", "worker-src", "base-uri", "form-action", "frame-ancestors", "sandbox", "trusted-types", "require-trusted-types-for", "other")
    fun counts(o: JSONObject?): String = directives.filter { (o?.optLong(it) ?: 0L) > 0L }
        .joinToString { "$it=${o!!.optLong(it)}" }.ifEmpty { "none" }
    val dom = d.optJSONObject("dom")
    val domFields = listOf("rowsElementCount", "rowClassCount", "rowElementCount", "nonEmptySpanCount", "sampledSpanCount", "spanCount", "spanScanTruncated")
    val domDetails = if (dom == null || dom.optBoolean("unavailable") || domFields.any { !dom.has(it) || dom.isNull(it) }) {
        "DOM诊断不可用"
    } else listOf(
        "DOM rows容器=${dom.optInt("rowsElementCount")} row类=${dom.optInt("rowClassCount")} 行子元素=${dom.optInt("rowElementCount")}",
        "非空span=${dom.optInt("nonEmptySpanCount")} 扫描=${dom.optInt("sampledSpanCount")}/${dom.optInt("spanCount")} 截断=${dom.optBoolean("spanScanTruncated")}",
        snapshot("xterm", dom.optJSONObject("xterm")), snapshot("screen", dom.optJSONObject("screen")),
    ).joinToString("\n")
    val csp = d.optJSONObject("csp")
    val view = d.optJSONObject("androidWebView")
    return listOf(
        "内部遥测，非屏幕像素或目视确认",
        "fit=${d.optInt("proposedRows")}×${d.optInt("proposedCols")} rows/cols=${d.optInt("rows")}×${d.optInt("cols")}",
        "render=${d.optBoolean("renderObserved")} rAF=${d.optBoolean("frameObserved")} consumed=${d.optLong("renderedSequence")}",
        domDetails,
        "CSP=${csp?.optLong("count")} blocked: ${counts(csp?.optJSONObject("blockedDirectiveCounts"))}\nviolated: ${counts(csp?.optJSONObject("violatedDirectiveCounts"))}",
        "WebView=${number(view, "width")}×${number(view, "height")} measured=${number(view, "measuredWidth")}×${number(view, "measuredHeight")} visibility=${css(view, "visibility")} shown=${view?.optBoolean("isShown")} alpha=${number(view, "alpha")} layer=${number(view, "layerType")}",
    ).joinToString("\n")
}

internal object TerminalPageConnection {
    const val PAGE_TIMEOUT_MS = 12_000L
    const val SCRIPT_TIMEOUT_MS = 2_000L

    suspend fun evaluateValue(timeoutMillis: Long = SCRIPT_TIMEOUT_MS, submit: ((String?) -> Unit) -> Unit): String? {
        val result = withTimeoutOrNull(timeoutMillis) {
            suspendCancellableCoroutine<EvaluationResult> { continuation ->
                submit { value -> if (continuation.isActive) continuation.resume(EvaluationResult(value)) }
            }
        } ?: throw TerminalPageException("终端页面 JavaScript 响应超时")
        return result.value?.takeUnless { it == "null" }
    }

    private data class EvaluationResult(val value: String?)

    suspend fun evaluate(timeoutMillis: Long = SCRIPT_TIMEOUT_MS, submit: ((String?) -> Unit) -> Unit): Boolean =
        evaluateValue(timeoutMillis, submit) == "true"


    suspend fun awaitReady(
        timeoutMillis: Long = PAGE_TIMEOUT_MS,
        pollMillis: Long = 100L,
        documentLoaded: () -> Boolean,
        probe: suspend () -> Boolean,
    ) {
        val ready = withTimeoutOrNull(timeoutMillis) {
            while (!documentLoaded() || !probe()) delay(pollMillis)
            true
        }
        if (ready != true) throw TerminalPageException("终端页面加载或 JavaScript 初始化超时")
    }

    /** Repeat the same sequence on rejection; callers advance their cursor only after success. */
    suspend fun requireAccepted(
        message: String,
        attempts: Int = 3,
        retryMillis: Long = 150L,
        submit: suspend () -> Boolean,
    ) {
        require(attempts > 0)
        repeat(attempts) { attempt ->
            if (submit()) return
            if (attempt + 1 < attempts) delay(retryMillis)
        }
        throw TerminalPageException(message)
    }
}
