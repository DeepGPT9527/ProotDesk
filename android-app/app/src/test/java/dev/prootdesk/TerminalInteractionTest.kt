package dev.prootdesk

import android.view.KeyEvent
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class TerminalInteractionTest {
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
