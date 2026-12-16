package dev.prootdesk

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class TerminalPageConnectionTest {
    @Test fun diagnosticsUnwrapsAndroidJavascriptStringCallbackOnce() {
        val json = "{\"dimensionsReady\":true,\"renderObserved\":false}"
        val callbackValue = org.json.JSONObject.quote(json)
        val diagnostics = decodeTerminalDiagnostics(callbackValue)
        assertTrue(diagnostics.getBoolean("dimensionsReady"))
        assertFalse(diagnostics.getBoolean("renderObserved"))
    }

    @Test fun diagnosticsDecodeAndFormatExtendedRendererAndCspTelemetry() {
        val json = """{"rows":24,"cols":80,"proposedRows":24,"proposedCols":80,"renderObserved":true,"frameObserved":true,"renderedSequence":89,"dom":{"rowsElementCount":1,"rowClassCount":24,"rowElementCount":24,"spanCount":4,"sampledSpanCount":4,"nonEmptySpanCount":3,"spanScanTruncated":false,"xterm":{"display":"block","visibility":"visible","opacity":"1","foreground":"rgb(233, 235, 237)","background":"rgb(12, 14, 16)","rect":{"x":0,"y":0,"width":640,"height":480}},"screen":{"display":"block","visibility":"visible","opacity":"1","foreground":"rgb(233, 235, 237)","background":"rgba(0, 0, 0, 0)","rect":{"x":0,"y":0,"width":640,"height":460}}},"csp":{"count":2,"blockedDirectiveCounts":{"script-src-elem":1,"other":1},"violatedDirectiveCounts":{"script-src":1,"other":1}},"androidWebView":{"width":640,"height":900,"measuredWidth":640,"measuredHeight":900,"visibility":"VISIBLE","isShown":true,"alpha":1,"layerType":2},"sensitiveText":"must-not-be-rendered"}"""
        val diagnostics = decodeTerminalDiagnostics(org.json.JSONObject.quote(json))
        val formatted = formatTerminalTelemetry(diagnostics)
        assertTrue(formatted.contains("非屏幕像素或目视确认"))
        assertTrue(formatted.contains("非空span=3"))
        assertTrue(formatted.contains("script-src-elem=1"))
        assertTrue(formatted.contains("WebView=640.0×900.0"))
        assertFalse(formatted.contains("must-not-be-rendered"))
        assertFalse(formatted.contains("sensitiveText"))
    }

    @Test fun telemetryFormatterFiltersUnsafeCssAndUnknownCspCategories() {
        val hostile = "<b>https://secret.example/path\nforged line</b>"
        val longValue = "a".repeat(4096)
        val diagnostics = org.json.JSONObject()
            .put("proposedRows", 24).put("proposedCols", 80).put("rows", 24).put("cols", 80)
            .put("dom", org.json.JSONObject().put("rowsElementCount", 1).put("rowClassCount", 1)
                .put("rowElementCount", 1).put("spanCount", 1).put("sampledSpanCount", 1)
                .put("nonEmptySpanCount", 1).put("spanScanTruncated", false)
                .put("xterm", org.json.JSONObject().put("display", hostile).put("visibility", longValue)
                    .put("opacity", "1\ninjected").put("foreground", "url(https://secret.example)")
                    .put("background", "#000000").put("rect", org.json.JSONObject().put("x", 0)
                        .put("y", 0).put("width", 10).put("height", 20))))
            .put("csp", org.json.JSONObject().put("count", 1).put("blockedDirectiveCounts", org.json.JSONObject().put("custom-secret-uri", 1))
                .put("violatedDirectiveCounts", org.json.JSONObject().put("custom-secret-uri", 1)))
        val formatted = formatTerminalTelemetry(diagnostics)
        assertTrue(formatted.contains("display=? visibility=? opacity=?"))
        assertTrue(formatted.contains("fg=? bg=#000000"))
        assertTrue(formatted.contains("blocked: none"))
        assertFalse(formatted.contains("secret.example"))
        assertFalse(formatted.contains("custom-secret-uri"))
        assertFalse(formatted.contains("forged line"))
        assertTrue(formatted.length < 2000)
    }

    @Test fun telemetryFormatterReportsUnavailableOrMissingDomFields() {
        val variants = listOf(
            org.json.JSONObject().put("dom", org.json.JSONObject().put("unavailable", true)),
            org.json.JSONObject(),
            org.json.JSONObject().put("dom", org.json.JSONObject().put("rowsElementCount", 0)),
        )
        variants.forEach { diagnostics ->
            val formatted = formatTerminalTelemetry(diagnostics)
            assertTrue(formatted.contains("DOM诊断不可用"))
            assertFalse(formatted.contains("DOM rows容器="))
            assertFalse(formatted.contains("非空span="))
            assertFalse(formatted.contains("截断=false"))
        }
    }

    @Test fun diagnosticsAcceptsObjectCallbackAndRejectsMalformedResultsVisibly() {
        assertTrue(decodeTerminalDiagnostics("{\"rows\":24}").getInt("rows") == 24)
        listOf(null, "null", "false", "not-json", org.json.JSONObject.quote("not-json")).forEach { raw ->
            try {
                decodeTerminalDiagnostics(raw)
                fail("Invalid diagnostics callback must be reported")
            } catch (e: TerminalPageException) {
                assertTrue(e.message!!.contains("诊断"))
            }
        }
    }

    @Test fun onlyLiteralJavascriptTrueAcknowledges() = runBlocking {
        assertTrue(TerminalPageConnection.evaluate { it("true") })
        listOf(null, "null", "false", "\"true\"", "undefined").forEach { value ->
            assertFalse(TerminalPageConnection.evaluate { it(value) })
        }
    }

    @Test fun missingCallbackFailsAndLateCallbackIsIgnored() = runBlocking {
        var complete: ((String?) -> Unit)? = null
        try {
            TerminalPageConnection.evaluate(timeoutMillis = 30) { complete = it }
            fail("Missing callback must fail")
        } catch (e: TerminalPageException) { assertTrue(e.message!!.contains("响应超时")) }
        complete!!("true")
    }

    @Test fun pageFinishedAloneIsNotReadyAndProbeWaitsForDocument() = runBlocking {
        var documentChecks = 0
        var probes = 0
        TerminalPageConnection.awaitReady(timeoutMillis = 1000, pollMillis = 1,
            documentLoaded = { ++documentChecks >= 3 }) { ++probes >= 2 }
        assertEquals(2, probes)
        assertEquals(4, documentChecks)
    }

    @Test fun missingDocumentOrJavascriptReadyBothTimeOut() = runBlocking {
        for (documentLoaded in listOf(false, true)) {
            var probes = 0
            try {
                TerminalPageConnection.awaitReady(timeoutMillis = 30, pollMillis = 1,
                    documentLoaded = { documentLoaded }) { probes++; false }
                fail("Page must fail without a completed handshake")
            } catch (e: TerminalPageException) { assertTrue(e.message!!.contains("初始化超时")) }
            if (!documentLoaded) assertEquals(0, probes)
        }
    }

    @Test fun rejectedOutputRetriesSameCursorAndAdvancesOnlyAfterAcknowledgement() = runBlocking {
        var after = 7L
        val observedCursors = mutableListOf<Long>()
        TerminalPageConnection.requireAccepted("output", retryMillis = 1) {
            observedCursors.add(after)
            observedCursors.size == 3
        }
        after = 19L
        assertEquals(listOf(7L, 7L, 7L), observedCursors)
        assertEquals(19L, after)
    }

    @Test fun permanentRejectionIsBoundedAndDoesNotAdvanceCursor() = runBlocking {
        var after = 7L
        var submissions = 0
        try {
            TerminalPageConnection.requireAccepted("output rejected", retryMillis = 1) { submissions++; false }
            after = 19L
            fail("Permanent rejection must fail")
        } catch (e: TerminalPageException) { assertEquals("output rejected", e.message) }
        assertEquals(3, submissions)
        assertEquals(7L, after)
    }

    @Test fun resetRejectionFailsImmediately() = runBlocking {
        var resets = 0
        try {
            TerminalPageConnection.requireAccepted("reset rejected", attempts = 1) { resets++; false }
            fail("Reset rejection must fail")
        } catch (e: TerminalPageException) { assertEquals("reset rejected", e.message) }
        assertEquals(1, resets)
    }

    @Test fun leavingPageCancelsPendingCallbackWithoutReportingPageFailure() = runBlocking {
        var pageFailure = false
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            try { TerminalPageConnection.evaluate { /* WebView has not replied. */ } }
            catch (_: TerminalPageException) { pageFailure = true }
        }
        waiting.cancelAndJoin()
        assertTrue(waiting.isCancelled)
        assertFalse(pageFailure)
    }
}
