package dev.prootdesk

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Bounded, plain-text shell transcript, NOT a VT screen emulator.
 * UTF-8 and escape parsing survive arbitrary PTY read boundaries. No escape can perform an
 * external action (OSC clipboard/link/title, device queries and DCS are consumed, never answered).
 * Columns count Unicode code points, not terminal wcwidth cells; full-screen TUIs are unsupported.
 */
internal class BasicTerminalBuffer(private val maxChars: Int = 128 * 1024, private val maxLines: Int = 2000) {
    init { require(maxChars >= 16 && maxLines >= 2) }
    private val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pending = byteArrayOf()
    private val lines = ArrayDeque<MutableList<Int>>().apply { add(mutableListOf()) }
    private var row = 0
    private var col = 0
    private var saved = 0 to 0
    private var state = State.TEXT
    private val csi = StringBuilder()
    private var stringEsc = false
    private var highSurrogate: Char? = null
    var truncated = false; private set
    var unsupported = false; private set
    private var finished = false
    private val maxColumns get() = minOf(4096, maxChars / 2)
    private enum class State { TEXT, ESC, CSI, DISCARD_CSI, OSC, STRING, CHARSET }

    fun append(bytes: ByteArray, end: Boolean = false) {
        check(!finished) { "终端文本流已经结束" }
        val input = ByteBuffer.wrap(pending + bytes)
        val chars = CharBuffer.allocate(4096)
        while (true) {
            val result = decoder.decode(input, chars, end)
            chars.flip(); while (chars.hasRemaining()) consumeChar(chars.get()); chars.clear()
            if (!result.isOverflow) break
        }
        pending = ByteArray(input.remaining()).also { input.get(it) }
        if (end) {
            while (true) {
                val result = decoder.flush(chars)
                chars.flip(); while (chars.hasRemaining()) consumeChar(chars.get()); chars.clear()
                if (!result.isOverflow) break
            }
            highSurrogate?.let { consume(0xfffd); highSurrogate = null }
            finished = true
        }
        trim()
    }

    /** A gap means parser/decoder context is lost: never join partial UTF-8 or ESC across it. */
    fun outputGap() {
        decoder.reset(); pending = byteArrayOf(); highSurrogate = null
        state = State.TEXT; csi.clear(); stringEsc = false
        lines.clear(); lines.add(mutableListOf()); row = 0; col = 0; saved = 0 to 0
        truncated = true; finished = false
    }
    fun text(): String = buildString {
        lines.forEachIndexed { index, line ->
            if (index != 0) append('\n')
            line.forEach { appendCodePoint(it) }
        }
    }

    private fun consumeChar(ch: Char) {
        val high = highSurrogate
        if (high != null) {
            highSurrogate = null
            if (ch.isLowSurrogate()) { consume(Character.toCodePoint(high, ch)); return }
            consume(0xfffd)
        }
        if (ch.isHighSurrogate()) highSurrogate = ch else consume(ch.code)
    }
    private fun consume(cp: Int) {
        when (state) {
            State.OSC, State.STRING -> {
                if (cp == 0x9c || (state == State.OSC && cp == 7) || (stringEsc && cp == '\\'.code)) {
                    state = State.TEXT; stringEsc = false
                } else stringEsc = cp == 27
            }
            State.CHARSET -> { state = State.TEXT; unsupported = true }
            State.ESC -> {
                state = State.TEXT
                when (cp) {
                    '['.code -> { state = State.CSI; csi.clear() }
                    ']'.code -> { state = State.OSC; stringEsc = false; unsupported = true }
                    'P'.code, '^'.code, '_'.code, 'X'.code -> { state = State.STRING; stringEsc = false; unsupported = true }
                    '('.code, ')'.code, '*'.code, '+'.code -> state = State.CHARSET
                    '7'.code -> saved = row to col
                    '8'.code -> { row = saved.first.coerceIn(0, lines.lastIndex); col = saved.second }
                    'D'.code -> down()
                    'E'.code -> { down(); col = 0 }
                    'M'.code -> row = (row - 1).coerceAtLeast(0)
                    27 -> state = State.ESC
                    else -> unsupported = true
                }
            }
            State.CSI -> {
                if (cp == 27) { csi.clear(); state = State.ESC }
                else if (cp in 0x40..0x7e) { applyCsi(cp.toChar()); csi.clear(); state = State.TEXT }
                else if (cp in 0x20..0x3f) {
                    if (csi.length < 128) csi.append(cp.toChar())
                    else { csi.clear(); state = State.DISCARD_CSI; unsupported = true }
                } else { csi.clear(); state = State.TEXT; unsupported = true }
            }
            State.DISCARD_CSI -> {
                if (cp == 27) state = State.ESC
                else if (cp in 0x40..0x7e) { state = State.TEXT; csi.clear() }
            }
            State.TEXT -> when (cp) {
                27 -> state = State.ESC
                0x9b -> { csi.clear(); state = State.CSI }
                0x9d -> { state = State.OSC; stringEsc = false; unsupported = true }
                0x90, 0x98, 0x9e, 0x9f -> { state = State.STRING; stringEsc = false; unsupported = true }
                13 -> col = 0
                10, 11, 12 -> { down(); col = 0 }
                8 -> col = (col - 1).coerceAtLeast(0)
                9 -> col = ((col / 8 + 1) * 8).coerceAtMost(maxColumns)
                in 0..31, in 0x7f..0x9f -> Unit
                else -> put(cp)
            }
        }
    }
    private fun put(cp: Int) {
        if (col >= maxColumns) { truncated = true; return }
        val line = lines[row]
        while (line.size <= col) line.add(32)
        line[col++] = cp
    }
    private fun down() {
        row++
        if (row == lines.size) lines.add(mutableListOf())
        if (lines.size > maxLines) { lines.removeFirst(); row--; saved = (saved.first - 1).coerceAtLeast(0) to saved.second; truncated = true }
    }
    private fun applyCsi(command: Char) {
        val raw = csi.toString()
        // Private modes (including alternate screen), queries and extended syntax never mutate UI/system state.
        if (raw.any { it !in "0123456789;" }) { unsupported = true; return }
        val args = raw.split(';').map { it.toIntOrNull()?.coerceIn(0, 4096) ?: 0 }
        fun n(index: Int = 0) = (args.getOrNull(index) ?: 0).coerceAtLeast(1)
        when (command) {
            'm' -> Unit // Native theme owns the readable foreground/background; SGR styling is intentionally flattened.
            'A' -> row = (row - n()).coerceAtLeast(0)
            'B' -> { repeat(minOf(n(), maxLines - 1 - row)) { down() } }
            'C', 'a' -> col = (col + n()).coerceAtMost(maxColumns)
            'D' -> col = (col - n()).coerceAtLeast(0)
            'E' -> { repeat(minOf(n(), maxLines - 1 - row)) { down() }; col = 0 }
            'F' -> { row = (row - n()).coerceAtLeast(0); col = 0 }
            'G', '`' -> col = (n() - 1).coerceAtMost(maxColumns)
            'H', 'f', 'd' -> { unsupported = true } // Absolute screen addressing has no faithful meaning in a transcript.
            'K' -> when (args[0]) {
                0 -> { val line = lines[row]; if (col < line.size) line.subList(col, line.size).clear() }
                1 -> { val line = lines[row]; for (i in 0..minOf(col, line.lastIndex)) line[i] = 32 }
                2 -> lines[row].clear()
                else -> unsupported = true
            }
            'J' -> when (args[0]) {
                0 -> { if (row < lines.lastIndex) lines.subList(row + 1, lines.size).clear(); val line = lines[row]; if (col < line.size) line.subList(col, line.size).clear() }
                1 -> { for (i in 0 until row) lines[i].clear(); for (i in 0..minOf(col, lines[row].lastIndex)) lines[row][i] = 32 }
                2, 3 -> { lines.clear(); lines.add(mutableListOf()); row = 0; col = 0; saved = 0 to 0 }
                else -> unsupported = true
            }
            's' -> saved = row to col
            'u' -> { row = saved.first.coerceIn(0, lines.lastIndex); col = saved.second.coerceAtMost(maxColumns) }
            else -> unsupported = true
        }
    }
    private fun trim() {
        var chars = lines.sumOf { line -> line.sumOf { Character.charCount(it) } } + lines.size - 1
        if (chars > maxChars && lines.size == 1) {
            val line = lines.single()
            while (line.sumOf { Character.charCount(it) } > maxChars) { line.removeAt(0); col = (col - 1).coerceAtLeast(0); truncated = true }
        }
        while (chars > maxChars && lines.size > 1) {
            chars -= lines.removeFirst().sumOf { Character.charCount(it) } + 1
            row = (row - 1).coerceAtLeast(0); saved = (saved.first - 1).coerceAtLeast(0) to saved.second; truncated = true
        }
    }
}
