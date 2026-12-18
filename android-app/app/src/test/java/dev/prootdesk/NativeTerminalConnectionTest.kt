package dev.prootdesk

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class NativeTerminalConnectionTest {
    private class NativeTerminalUiStateTestFixture { val connections = mutableMapOf<String, NativeTerminalConnection>() }
    private fun output(seq: Long, text: String, trimmed: Boolean = false, closed: Boolean = false) =
        TerminalOutput(seq, Base64.getEncoder().encodeToString(text.toByteArray()), trimmed, closed)
    @Test fun cursorShortcutsEditLocalDraftAndReachPtyOnlyWhenEmpty() {
        val text = "中😀a"
        val left = "\u001b[D"
        val right = "\u001b[C"
        val home = "\u001b[H"
        val end = "\u001b[F"
        for (key in listOf(left, right, home, end)) {
            assertEquals(TerminalShortcut.MOVE, terminalShortcut(key, text))
            assertEquals(TerminalShortcut.CONTROL, terminalShortcut(key, ""))
        }
        fun cursor(key: String, start: Int, finish: Int = start): Int {
            val moved = moveTerminalCursor(TextFieldValue(text, TextRange(start, finish)), key)
            assertEquals(text, moved.text)
            assertTrue(moved.selection.collapsed)
            return moved.selection.start
        }
        assertEquals(1, cursor(left, 3))
        assertEquals(3, cursor(right, 1))
        assertEquals(1, cursor(left, 3, 1))
        assertEquals(3, cursor(right, 3, 1))
        assertEquals(0, cursor(left, 0))
        assertEquals(4, cursor(right, 4))
        assertEquals(0, cursor(home, 3))
        assertEquals(4, cursor(end, 1))
    }
    @Test fun confirmedLineAndEnterResumeFollowButOtherKeysDoNot() {
        val paused = TerminalFollow().manual(false, 5)
        assertFalse(paused.enabled)
        assertFalse(paused.hasNewOutput(5))
        assertTrue(paused.hasNewOutput(6))
        for (text in listOf("\r", "ls\r", "中文\r")) {
            val following = paused.confirmed(paused.revision, text)
            assertTrue(following.enabled)
            assertFalse(following.hasNewOutput(8))
        }
        for (key in listOf("\t", "\u001b[A", "\u0003", "/")) {
            assertEquals(paused, paused.confirmed(paused.revision, key))
        }
    }
    @Test fun manualPauseAfterSendWinsOverLateReceipt() {
        val initial = TerminalFollow()
        val paused = initial.manual(false, 10)
        assertEquals(paused, paused.confirmed(initial.revision, "echo x\r"))
        val scrolledAgain = paused.manual(false, 25)
        assertTrue(scrolledAgain.hasNewOutput(25))
        assertEquals(scrolledAgain, scrolledAgain.confirmed(paused.revision, "\r"))
        assertTrue(scrolledAgain.manual(true, 25).enabled)
    }
    @Test fun restoredPageReattachesExactSessionIncludingHistory() {
        val rows = listOf(TerminalSessionRecord("live", "c", "RUNNING"), TerminalSessionRecord("old", "c", "CLOSED"))
        assertEquals(TerminalEntry("old", false), terminalEntry(rows, "old", "live", false, true))
        assertEquals(TerminalEntry("live", false), terminalEntry(rows, "expired", "live", false, true))
        assertEquals(TerminalEntry("live", false), terminalEntry(rows, null, "live", true, true))
    }
    @Test fun onlyFreshVisitToRunningContainerCanLaunchShell() {
        assertTrue(terminalEntry(emptyList(), null, null, true, true).launchDefault)
        assertFalse(terminalEntry(emptyList(), null, null, false, true).launchDefault)
        assertFalse(terminalEntry(emptyList(), "expired", null, false, true).launchDefault)
        assertFalse(terminalEntry(emptyList(), null, null, true, false).launchDefault)
    }
    @Test fun reopeningPrefersLastLiveSessionAndFallsBackAfterExit() {
        val a = TerminalSessionRecord("a", "c", "RUNNING")
        val b = TerminalSessionRecord("b", "c", "RUNNING")
        assertSame(b, preferredTerminalSession(listOf(a, b), "b"))
        assertSame(a, preferredTerminalSession(listOf(a, b.copy(state = "CLOSED")), "b"))
        assertSame(a, preferredTerminalSession(listOf(a), "removed"))
        assertNull(preferredTerminalSession(emptyList(), "b"))
    }
    @Test fun idlePollsSkipRenderingButGapsAndFinalUtf8FlushRefreshOnce() {
        val c = NativeTerminalConnection()
        assertTrue(c.accept(output(3, "abc")))
        repeat(100) { assertFalse(c.accept(output(3, ""))) }
        assertEquals("abc", c.buffer.text())
        assertTrue(c.accept(output(12, "", trimmed = true)))
        assertEquals("", c.buffer.text())
        assertTrue(c.accept(TerminalOutput(13, "5A==", false, false)))
        assertFalse(c.accept(output(13, "")))
        assertTrue(c.accept(output(13, "", closed = true)))
        assertEquals("�", c.buffer.text())
        assertFalse(c.accept(output(13, "", closed = true)))
    }
    @Test fun persistentSessionOutputCursorAndBufferStayIsolatedAcrossSwitches() {
        val state = NativeTerminalUiStateTestFixture()
        val a = state.connections.getOrPut("a") { NativeTerminalConnection() }
        val b = state.connections.getOrPut("b") { NativeTerminalConnection() }
        a.accept(output(4, "a>\nx")); b.accept(output(2, "b>")); a.accept(output(5, "y"))
        assertEquals("a>\nxy", a.buffer.text()); assertEquals("b>", b.buffer.text()); assertEquals(5L, a.after)
        assertSame(a, state.connections["a"])
    }
    @Test fun readFailureOrInvalidChunkNeverAdvancesCursorAndGapResetsParser() {
        val c = NativeTerminalConnection(); c.accept(output(5, "old\u001b]"))
        assertTrue(runCatching { c.accept(TerminalOutput(7, "!invalid", false, false)) }.isFailure); assertEquals(5L, c.after)
        assertTrue(runCatching { c.accept(output(12, "gap")) }.isFailure); assertEquals(5L, c.after)
        c.accept(output(12, "new", true)); assertEquals("new", c.buffer.text()); assertEquals(12L, c.after); assertTrue(c.buffer.truncated)
        c.accept(output(12, "", closed = true)); c.accept(output(12, "", closed = true)); assertEquals("new", c.buffer.text())
    }
    @Test fun utf8PendingBytesSurviveEmptyReadsAndCloseFlushesExactlyOnce() {
        val c = NativeTerminalConnection(); val bytes = "中".toByteArray()
        c.accept(TerminalOutput(1, Base64.getEncoder().encodeToString(bytes.copyOfRange(0, 1)), false, false))
        c.accept(output(1, "")); assertEquals("", c.buffer.text())
        c.accept(TerminalOutput(3, Base64.getEncoder().encodeToString(bytes.copyOfRange(1, 3)), false, true))
        c.accept(output(3, "", closed = true)); assertEquals("中", c.buffer.text())
    }
    @Test fun reopeningSelectsExistingErrorSessionBeforeOfferingNewShell() {
        val error = TerminalSessionRecord("old", "c", "ERROR", error = "PTY ACK unknown")
        assertSame(error, preferredTerminalSession(listOf(error)))
        val active = TerminalSessionRecord("active", "c", "RUNNING")
        assertSame(active, preferredTerminalSession(listOf(error, active)))
    }
    @Test fun saturatedChannelAcquisitionReturnsFailureForRecoverableCallout() {
        val result = acquireTerminalChannelSafely { throw IllegalStateException("繁忙") }
        assertTrue(result.isFailure); assertEquals("繁忙", result.exceptionOrNull()?.message)
    }
    @Test fun shellPresetsAndCustomPathsAreValidatedWithoutClaimsAboutInstalledShells() {
        assertEquals(listOf("/bin/sh", "/bin/bash", "/bin/ash"), TerminalShell.presets)
        TerminalShell.presets.forEach { assertEquals(it, TerminalShell.resolve(it, false, "ignored")) }
        assertEquals("/opt/my shell", TerminalShell.resolve("/bin/sh", true, "/opt/my shell"))
        listOf("", "sh", "/", "/bin/sh\u0000", "/bin/sh\n", "/bin/../sh", "/bin\\sh").forEach {
            assertTrue("reject $it", runCatching { TerminalShell.resolve("/bin/sh", true, it) }.isFailure)
        }
    }
    @Test fun inputRejectsMultilinePasteControlsAndOversizeBeforeQueueing() {
        listOf("echo a\necho b", "x\ry", "\u001b[31m", "\t", "\u0000", "x".repeat(65536)).forEach {
            assertTrue(runCatching { TerminalTextInput.validate(it) }.isFailure)
        }
        TerminalTextInput.validate("echo 中文"); TerminalTextInput.validate("x".repeat(65535))
    }
    @Test fun lateAckOrFailureOnlyMutatesOriginalDraftAndNeverClearsNewerEdits() {
        val d = TerminalDrafts(); d.edit("a", "first"); val a = d.begin("a", 1); d.edit("b", "second")
        d.finish(a, false); assertEquals("second", d.get("b").text); assertNull(d.get("b").notice)
        assertEquals("first", d.get("a").text); assertFalse(d.get("a").sending); assertEquals(TerminalNotice.UNKNOWN, d.get("a").notice)
        val a2 = d.begin("a", 1); d.edit("a", "newer"); d.finish(a, true); assertTrue(d.get("a").sending)
        d.finish(a2, true); assertEquals("newer", d.get("a").text); assertFalse(d.get("a").sending)
        val b = d.begin("b", 2); d.finish(b, true); assertEquals("", d.get("b").text); assertEquals("newer", d.get("a").text)
    }
    @Test fun unknownInputSurvivesDismissalEditingAndUnrelatedNoticesUntilClose() {
        val d = TerminalDrafts()
        d.edit("a", "original")
        val request = d.begin("a", 1)
        d.finish(request, false)
        d.dismissNotice("a")
        d.edit("a", "newer")
        d.notice("a", TerminalNotice.KEY_ACCEPTED)
        assertEquals(TerminalDrafts.Delivery.UNKNOWN, d.get("a").delivery)
        d.engineClosing()
        d.finish(request, true)
        assertEquals("", d.get("a").text)
        assertEquals(TerminalNotice.ENGINE_CLOSED, d.get("a").notice)
    }
    @Test fun closingPreservesOnlyUncertainResultsAndClearsBodies() {
        val d = TerminalDrafts()
        d.edit("sent", "command")
        d.finish(d.begin("sent", 1), true)
        assertEquals(TerminalDrafts.Delivery.ACCEPTED, d.get("sent").delivery)
        d.edit("key", "draft")
        d.notice("key", TerminalNotice.KEY_UNKNOWN)
        d.dismissNotice("key")
        d.engineClosing()
        assertEquals(TerminalDrafts.Draft(), d.get("sent"))
        assertEquals(TerminalNotice.ENGINE_CLOSED, d.get("key").notice)
        assertEquals("", d.get("key").text)
    }
    @Test fun validationReturnsStableReasonsWithoutParsingErrorText() {
        assertEquals(TerminalNotice.SINGLE_LINE, TerminalTextInput.problem("x\ny"))
        assertEquals(TerminalNotice.TOO_LONG, TerminalTextInput.problem("中".repeat(21846)))
        assertNull(TerminalTextInput.problem("中".repeat(21845)))
    }
    @Test fun waitingForReceiptKeepsEditorEnabledButPreventsDoubleSubmit() {
        val d = TerminalDrafts()
        d.edit("a", "wiwi")
        val first = d.begin("a", 1)
        assertEquals("wiwi", first.text)
        assertEquals("", d.get("a").text)
        val waiting = TerminalInputState(editable = true, sending = d.get("a").sending)
        assertTrue(waiting.editable)
        d.edit("a", "下一条")
        assertFalse(waiting.canSend(d.get("a").text))
        assertTrue(runCatching { d.begin("a", 1) }.isFailure)
        d.finish(first, true)
        assertEquals("下一条", d.get("a").text)
        assertTrue(TerminalInputState(true, d.get("a").sending).canSend(d.get("a").text))
        assertFalse(TerminalInputState(false, false).canSend("x"))
        assertFalse(TerminalInputState(true, false).canSend(""))
    }
    @Test fun missingReceiptNeverRestoresOverEditsEvenWhenNewDraftIsEmpty() {
        for (next in listOf("", "another")) {
            val d = TerminalDrafts()
            d.edit("a", "first")
            val request = d.begin("a", 1)
            d.edit("a", next)
            d.finish(request, false)
            assertEquals(next, d.get("a").text)
            assertEquals(TerminalNotice.UNKNOWN_EDITED, d.get("a").notice)
            assertFalse(d.get("a").sending)
        }
    }
    @Test fun ackDoesNotOverwriteValidationNoticeForNextLine() {
        val d = TerminalDrafts()
        d.edit("a", "ls")
        val request = d.begin("a", 1)
        d.notice("a", TerminalNotice.SINGLE_LINE)
        d.finish(request, true)
        assertEquals(TerminalNotice.SINGLE_LINE, d.get("a").notice)
    }
    @Test(timeout = 5000) fun silentRunningSessionEnablesFirstLineOnAttachmentWithoutOutput() = runBlocking {
        val binding = TerminalBinding()
        val stream = NativeTerminalConnection()
        val session = TerminalSessionRecord("silent", "c", "RUNNING")
        val selected = terminalEntry(listOf(session), null, null, true, true).sessionId
        assertNull(binding.boundSession.value)
        val attached = async(start = CoroutineStart.UNDISPATCHED) {
            binding.boundSession.first { it == selected }
            binding.generation
        }
        assertFalse(attached.isCompleted)
        binding.select(selected)
        val epoch = withTimeout(2000) { attached.await() }
        assertFalse(stream.accept(output(0, "")))
        assertEquals(0L, stream.after)
        val queue = TerminalInputQueue()
        val writes = mutableListOf<String>()
        val worker = launch {
            queue.consumeBound { id, text, generation ->
                binding.requireCurrent(id, generation)
                writes.add(text)
            }
        }
        try {
            queue.submit(session.id, "first\r", epoch).await()
            assertEquals(listOf("first\r"), writes)
        } finally {
            queue.close()
            worker.join()
        }
    }
    @Test fun staleReadFailureIsIgnoredAfterSwitchingAwayAndBack() {
        val binding = TerminalBinding(); binding.select("a"); val oldEpoch = binding.generation
        binding.select("b"); binding.select("a")
        assertFalse(binding.isCurrent("a", oldEpoch)); assertTrue(binding.isCurrent("a", binding.generation))
    }
    @Test fun pendingOldGenerationInputRejectsWithoutWriteAndUnknownWriteNeverReplays() = runBlocking {
        val binding = TerminalBinding(); binding.select("a"); val old = binding.generation
        val queue = TerminalInputQueue(); val stale = queue.submit("a", "old", old)
        binding.select("b"); binding.select("a") // Same id is still a new attachment.
        var writes = 0
        val worker = launch { queue.consumeBound { id, _, epoch -> binding.requireCurrent(id, epoch); writes++; error("unknown ACK") } }
        assertTrue(runCatching { stale.await() }.isFailure); assertEquals(0, writes)
        val unknown = queue.submit("a", "new", binding.generation)
        assertTrue(runCatching { unknown.await() }.isFailure); assertEquals(1, writes)
        yield(); assertEquals(1, writes); queue.close(); worker.join()
    }
}
