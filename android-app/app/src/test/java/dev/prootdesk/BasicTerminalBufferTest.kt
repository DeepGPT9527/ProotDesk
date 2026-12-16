package dev.prootdesk

import org.junit.Assert.*
import org.junit.Test

class BasicTerminalBufferTest {
    private fun BasicTerminalBuffer.feed(s: String) = append(s.toByteArray())
    @Test fun utf8AndEmojiSurviveEveryByteBoundary() {
        val text = "a中文🙂z"
        for (split in 0..text.toByteArray().size) {
            val bytes = text.toByteArray(); val b = BasicTerminalBuffer()
            b.append(bytes.copyOfRange(0, split)); b.append(bytes.copyOfRange(split, bytes.size), true)
            assertEquals("split $split", text, b.text())
        }
        val oneByte = BasicTerminalBuffer(); text.toByteArray().forEach { oneByte.append(byteArrayOf(it)) }; assertEquals(text, oneByte.text())
    }
    @Test fun overlongCsiIsDiscardedThroughItsFinalByteAndDoesNotLeakPayload() {
        val b = BasicTerminalBuffer()
        b.feed("before\u001b[" + "1".repeat(129) + "mhidden")
        assertEquals("beforehidden", b.text()); assertTrue(b.unsupported)
        val split = BasicTerminalBuffer(); split.feed("\u001b[" + "9".repeat(129))
        split.feed(";0mshown"); assertEquals("shown", split.text())
        val eof = BasicTerminalBuffer(); eof.append(("\u001b[" + "8".repeat(200)).toByteArray(), true)
        assertEquals("", eof.text())
    }
    @Test fun incompleteUtf8WaitsUntilFinalStreamAndMalformedBytesReplace() {
        val b = BasicTerminalBuffer(); b.append(byteArrayOf(0xe4.toByte())); assertEquals("", b.text())
        b.append(byteArrayOf(), true); assertEquals("�", b.text())
    }
    @Test fun carriageReturnBackspaceTabAndClearLineHandleProgressAndPromptEditing() {
        val b = BasicTerminalBuffer(); b.feed("progress 10%\rprogress 20%\u001b[K\nabc\bX\tZ")
        assertEquals("progress 20%\nabX     Z", b.text())
        b.feed("\r\u001b[2Kdone"); assertEquals("progress 20%\ndone", b.text())
    }
    @Test fun ansiAndEscapesRemainIncrementalAtEverySplitAndNeverAppearAsGarbage() {
        val input = "\u001b[31mred\u001b[0m\r\u001b[2KOK\u001b]52;c;not-a-clipboard\u001b\\!\u001bPprivate-data\u001b\\x"
        val bytes = input.toByteArray()
        for (split in 0..bytes.size) {
            val b = BasicTerminalBuffer(); b.append(bytes.copyOfRange(0, split)); b.append(bytes.copyOfRange(split, bytes.size))
            assertEquals("split $split", "OK!x", b.text()); assertTrue(b.unsupported)
        }
    }
    @Test fun relativeCursorMovesAndEraseDisplayAreBoundedAndDeterministic() {
        val b = BasicTerminalBuffer(); b.feed("one\ntwo\u001b[1A\rONE\u001b[1B\rTWO")
        assertEquals("ONE\nTWO", b.text())
        b.feed("\u001b[2Jnew"); assertEquals("new", b.text())
        b.feed("\u001b[999999999999B\u001b[?1049h\u001b[6n"); assertTrue(b.unsupported); assertTrue(b.text().length < 100000)
    }
    @Test fun longOscAndDcsAreConsumedWithoutRetainingTheirContentOrResponding() {
        val b = BasicTerminalBuffer(64, 4); b.feed("before\u001b]8;;")
        repeat(1000) { b.feed("x".repeat(1000)) }
        b.feed("\u0007after\u001bP"); repeat(100) { b.feed("secret".repeat(100)) }; b.feed("\u001b\\!")
        assertEquals("beforeafter!", b.text()); assertTrue(b.unsupported)
    }
    @Test fun lineAndCharacterCapsRetainRecentOutputInOrderAndNeverSplitEmoji() {
        val b = BasicTerminalBuffer(32, 3)
        (1..20).forEach { b.feed("line$it🙂\n") }
        assertEquals("line19🙂\nline20🙂\n", b.text()); assertTrue(b.truncated); assertTrue(b.text().length <= 32)
        val line = BasicTerminalBuffer(16, 2); line.feed("🙂".repeat(100)); assertTrue(line.text().length <= 16); assertTrue(line.truncated)
    }
    @Test fun wrappedHistorySupportsCursorEditingAndErasingAfterManyEvictions() {
        val b = BasicTerminalBuffer(128, 5)
        b.feed((1..10000).joinToString("\n") { "行$it" })
        assertTrue(b.truncated)
        assertEquals("行9996\n行9997\n行9998\n行9999\n行10000", b.text())
        b.feed("\u001b[2A\rnew\u001b[J")
        assertEquals("行9996\n行9997\nnew", b.text())
        b.feed("\u001b[2J🙂")
        assertEquals("🙂", b.text())
    }
    @Test fun outputGapDropsDecoderAndEscapeStateRatherThanJoiningUnrelatedBytes() {
        val b = BasicTerminalBuffer(); b.feed("old\u001b]"); b.append(byteArrayOf(0xe4.toByte())); b.outputGap(); b.feed("new")
        assertEquals("new", b.text()); assertTrue(b.truncated)
    }
}
