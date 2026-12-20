package dev.prootdesk

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.font.FontWeight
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
    @Test fun ansiSgrRetainsBasicBrightAndTrueColorSpansAcrossOutputChunks() {
        val bytes = ("plain\u001b[1;31mred\u001b[22;94;4m🙂blue\u001b[24;38;5;45mcyan" +
            "\u001b[48;2;1;2;3mblock\u001b[0m tail").toByteArray()
        for (split in 0..bytes.size) {
            val buffer = BasicTerminalBuffer()
            buffer.append(bytes.copyOfRange(0, split))
            buffer.append(bytes.copyOfRange(split, bytes.size), end = true)
            val rendered = buffer.styledText()
            assertEquals("plainred🙂bluecyanblock tail", rendered.text)
            assertEquals(buffer.text(), rendered.text)
            val spans = rendered.spanStyles
            assertEquals(listOf("red", "🙂blue", "cyan", "block"), spans.map { rendered.text.substring(it.start, it.end) })
            assertEquals(0xffcd3131.toInt(), spans[0].item.color.toArgb())
            assertEquals(FontWeight.Bold, spans[0].item.fontWeight)
            assertEquals(0xff3b8eea.toInt(), spans[1].item.color.toArgb())
            assertNull(spans[1].item.fontWeight)
            assertEquals(TextDecoration.Underline, spans[1].item.textDecoration)
            assertEquals(0xff00d7ff.toInt(), spans[2].item.color.toArgb())
            assertNull(spans[2].item.textDecoration)
            assertEquals(0xff010203.toInt(), spans[3].item.background.toArgb())
        }
    }

    @Test fun indexedGrayscaleAndTrueColorSurviveOverwritesButNotAnOutputGap() {
        val buffer = BasicTerminalBuffer()
        buffer.feed("\u001b[38;2;12;34;56;48;5;255mabc\r\u001b[0mX")
        val rendered = buffer.styledText()
        assertEquals("Xbc", rendered.text)
        val span = rendered.spanStyles.single()
        assertEquals(1, span.start)
        assertEquals(3, span.end)
        assertEquals(0xff0c2238.toInt(), span.item.color.toArgb())
        assertEquals(0xffeeeeee.toInt(), span.item.background.toArgb())
        buffer.feed("\u001b[92m")
        buffer.outputGap()
        buffer.feed("plain")
        assertTrue(buffer.styledText().spanStyles.isEmpty())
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
