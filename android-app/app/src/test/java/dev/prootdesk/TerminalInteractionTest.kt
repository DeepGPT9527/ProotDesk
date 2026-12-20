package dev.prootdesk

import android.view.KeyEvent
import dev.prootdesk.ProtectedTerminalReceipt.Status as ProtectedStatus
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class TerminalInteractionTest {
    @Test fun emulatorServesOnlyFixedAssetUrlsAndGetRequests() {
        val path = "https://terminal.prootdesk.local/terminal/"
        for (name in listOf("index.html", "terminal.js", "xterm.js", "addon-fit.js", "terminal.css", "xterm.css")) {
            assertEquals(name, terminalAssetName("GET", path + name))
        }
        assertNull(terminalAssetName("POST", path + "index.html"))
        for (url in listOf("file:///terminal/index.html", "http://terminal.prootdesk.local/terminal/index.html",
                "https://other.invalid/terminal/terminal.js", "https://terminal.prootdesk.local:8080/terminal/index.html",
                path + "%69ndex.html", path + "index.html?other", path + "../index.html", path + "other.js")) {
            assertNull(url, terminalAssetName("GET", url))
        }
    }

    @Test(timeout = 5000) fun protectedLinesStayInSessionOrderAndRefusalDoesNotBlockCommands() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val channel = TerminalChannel(this, writeProtected = { _, _ ->
            writes.add("protected")
            throw ProtectedTerminalInputRefused()
        }) { _, text ->
            writes.add(text)
            if (text == "before") {
                entered.complete(Unit)
                release.await()
            }
        }
        try {
            channel.binding.select("a")
            val epoch = channel.binding.generation
            val first = async { channel.send("a", "before", epoch) }
            entered.await()
            val password = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { channel.sendProtected("a", "private", epoch) }
            }
            assertEquals(listOf("before"), writes)
            release.complete(Unit)
            first.await()
            assertTrue(password.await().exceptionOrNull() is ProtectedTerminalInputRefused)
            channel.send("a", "after", epoch)
            channel.binding.select("b")
            assertTrue(runCatching { channel.sendProtected("a", "stale", epoch) }.isFailure)
            assertEquals(listOf("before", "protected", "after"), writes)
        } finally {
            release.complete(Unit)
            channel.close()
        }
    }

    @Test fun protectedReceiptStaysWithTheSessionAcrossPageRecreationWithoutSavingText() {
        val a = NativeTerminalConnection()
        val b = NativeTerminalConnection()
        val firstPage = a.protectedReceipt
        assertTrue(firstPage.begin())
        val recreated = a.protectedReceipt
        assertEquals(ProtectedStatus.PENDING, recreated.status.value)
        assertFalse(recreated.begin())
        recreated.dismiss(ProtectedStatus.PENDING)
        assertEquals(ProtectedStatus.PENDING, recreated.status.value)
        assertEquals(ProtectedStatus.IDLE, b.protectedReceipt.status.value)
        firstPage.finish(ProtectedStatus.REFUSED)
        assertEquals(ProtectedStatus.REFUSED, recreated.status.value)
        assertTrue(recreated.begin())
        firstPage.dismiss(ProtectedStatus.REFUSED)
        assertEquals(ProtectedStatus.PENDING, recreated.status.value)
        recreated.finish(ProtectedStatus.UNKNOWN)
        assertEquals(ProtectedStatus.UNKNOWN, a.protectedReceipt.status.value)
        recreated.dismiss(ProtectedStatus.UNKNOWN)
        assertEquals(ProtectedStatus.IDLE, a.protectedReceipt.status.value)
        assertTrue(recreated.begin())
        recreated.finish(ProtectedStatus.ACCEPTED)
        assertEquals(ProtectedStatus.ACCEPTED, a.protectedReceipt.status.value)
        assertEquals(ProtectedStatus.IDLE, b.protectedReceipt.status.value)
    }

    @Test fun nativeGridFollowsViewSizeAndFontScaleWithinPtyLimits() {
        assertEquals(TerminalGrid(22, 75), terminalGridSize(640, 420, 1f, 1f))
        assertTrue(terminalGridSize(1080, 2200, 3f, 1f).rows in 1..1000)
        assertTrue(terminalGridSize(1080, 2200, 3f, 1f).cols in 1..1000)
        assertTrue(terminalGridSize(320, 400, 1f, 2f).cols < terminalGridSize(320, 400, 1f, 1f).cols)
        assertTrue(terminalGridSize(320, 400, 1f, 2f).rows < terminalGridSize(320, 400, 1f, 1f).rows)
    }

    @Test fun protectedLinesAreBoundedSingleLineUtf8WithoutControls() {
        assertTrue(validProtectedTerminalLine("中文"))
        assertTrue(validProtectedTerminalLine("🙂".repeat(1023)))
        assertFalse(validProtectedTerminalLine(""))
        assertFalse(validProtectedTerminalLine("a\nb"))
        assertFalse(validProtectedTerminalLine("a\u0085b"))
        assertFalse(validProtectedTerminalLine("x".repeat(4096)))
        assertFalse(validProtectedTerminalLine("🙂".repeat(1024)))
        assertTrue(validProtectedTerminalLine("a".repeat(4095))) // CR is the final canonical delimiter
    }

    @Test fun hardwareEnterLeavesImeCompositionAndSelectionCopyAlone() {
        val draft = TextFieldValue("中文")
        val composing = draft.copy(composition = TextRange(0, 2))
        assertNull(terminalHardwareKey(KeyEvent.KEYCODE_ENTER, false, false, composing))
        assertNull(terminalHardwareKey(KeyEvent.KEYCODE_DPAD_LEFT, false, false, composing))
        assertNull(terminalHardwareKey(KeyEvent.KEYCODE_C, true, false, draft.copy(selection = TextRange(2, 1))))
        assertNull(terminalHardwareKey(KeyEvent.KEYCODE_DPAD_RIGHT, false, true, draft))
        assertEquals("\r", terminalHardwareKey(KeyEvent.KEYCODE_NUMPAD_ENTER, false, false, draft))
        assertEquals("\u0003", terminalHardwareKey(KeyEvent.KEYCODE_C, true, false, draft))
        assertEquals("\u0004", terminalHardwareKey(KeyEvent.KEYCODE_D, true, false, draft))
        assertEquals("\u000c", terminalHardwareKey(KeyEvent.KEYCODE_L, true, false, draft))
    }

    @Test fun hardwareNavigationUsesTheSameDraftShortcutsAsTheKeyBar() {
        val draft = TextFieldValue("echo a")
        for (code in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END)) {
            val sequence = checkNotNull(terminalHardwareKey(code, false, false, draft))
            assertEquals(TerminalShortcut.MOVE, terminalShortcut(sequence, draft.text))
            assertEquals(TerminalShortcut.CONTROL, terminalShortcut(sequence, ""))
        }
        for (symbol in listOf(">", "<", "&", "$", "=", "*", "'", "\"", "\\")) {
            assertEquals(TerminalShortcut.INSERT, terminalShortcut(symbol, ""))
            assertEquals("echo " + symbol, insertTerminalSymbol(draft.copy(selection = TextRange(6, 5)), symbol).text)
        }
    }

    @Test fun unconfirmedLineAndNewDraftRemainSeparateAndSessionLocal() {
        val drafts = TerminalDrafts()
        drafts.edit("a", "first")
        val first = drafts.begin("a", 1)
        drafts.edit("a", "second")
        drafts.edit("b", "other")
        drafts.finish(first, false)
        drafts.dismissNotice("a")
        assertEquals("second", drafts.get("a").text)
        assertEquals("first", drafts.get("a").unconfirmed)
        assertNull(drafts.get("b").unconfirmed)
        assertEquals("other", drafts.get("b").text)
        drafts.engineClosing()
        assertNull(drafts.get("a").unconfirmed)
        assertEquals("", drafts.get("a").text)
    }

    @Test(timeout = 5000) fun waitingOrCancelledWriteDoesNotBlockAnotherSessionOrReplay() = runBlocking {
        val sent = mutableListOf<Pair<String, String>>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val channel = TerminalChannel(this) { id, text ->
            sent.add(id to text)
            if (id == "a") {
                entered.complete(Unit)
                release.await()
                throw CancellationException("interrupted")
            }
        }
        try {
            channel.binding.select("a")
            val firstEpoch = channel.binding.generation
            val first = async { runCatching { channel.send("a", "one", firstEpoch) } }
            entered.await()
            channel.binding.select("b")
            withTimeout(2000) { channel.send("b", "two", channel.binding.generation) }
            assertFalse(first.isCompleted)
            release.complete(Unit)
            assertTrue(first.await().exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { channel.send("a", "stale", firstEpoch) }.isFailure)
            channel.send("b", "three", channel.binding.generation)
            assertEquals(listOf("a" to "one", "b" to "two", "b" to "three"), sent)
        } finally {
            release.complete(Unit)
            channel.close()
        }
    }

    @Test(timeout = 5000) fun cancelledQueuedTerminalInputIsSkippedBeforeItStarts() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        val channel = TerminalChannel(this) { _, text ->
            sent.add(text)
            if (text == "first") {
                entered.complete(Unit)
                release.await()
            }
        }
        try {
            channel.binding.select("session")
            val epoch = channel.binding.generation
            val first = async { channel.send("session", "first", epoch) }
            entered.await()
            val queued = async(start = CoroutineStart.UNDISPATCHED) { channel.send("session", "stale", epoch) }
            queued.cancelAndJoin()
            release.complete(Unit)
            first.await()
            channel.send("session", "current", epoch)
            assertEquals(listOf("first", "current"), sent)
        } finally {
            release.complete(Unit)
            channel.close()
        }
    }

    @Test(timeout = 5000) fun cancelledWriteDoesNotCloseAnActiveQueue() = runBlocking {
        val submitted = mutableListOf<String>()
        val channel = TerminalChannel(this) { _, text ->
            submitted.add(text)
            if (text == "one") throw CancellationException("write cancelled")
        }
        try {
            channel.binding.select("a")
            val epoch = channel.binding.generation
            assertTrue(runCatching { channel.send("a", "one", epoch) }.isFailure)
            channel.send("a", "two", epoch)
            assertEquals(listOf("one", "two"), submitted)
        } finally { channel.close() }
    }
}
