package dev.prootdesk

import org.json.JSONObject

/** org.json deliberately accepts JavaScript-like syntax; MCP accepts only strict, complete JSON objects. */
internal object McpStrictJson {
    fun objectValue(text: String): JSONObject {
        Parser(text).check()
        return JSONObject(text)
    }
    private class Parser(val text: String) {
        var at = 0
        var tokens = 0
        fun check() { space(); require(at < text.length && text[at] == '{'); value(0); space(); require(at == text.length) }
        fun space() { while (at < text.length && text[at] in " \t\r\n") at++ }
        fun value(depth: Int) {
            require(depth <= 32 && ++tokens <= 65536)
            space(); require(at < text.length)
            when (text[at]) {
                '{' -> {
                    at++; space(); if (take('}')) return
                    val keys = HashSet<String>()
                    while (true) {
                        space(); val start = at; string(); val end = at
                        // Decode escaped keys before checking duplicates (e.g. name and \u006eame).
                        require(keys.add(JSONObject("{${text.substring(start, end)}:0}").keys().next()))
                        space(); require(take(':')); value(depth + 1); space()
                        if (take('}')) return
                        require(take(','))
                    }
                }
                '[' -> {
                    at++; space(); if (take(']')) return
                    while (true) { value(depth + 1); space(); if (take(']')) return; require(take(',')) }
                }
                '"' -> string()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                '-', in '0'..'9' -> number()
                else -> error("Invalid JSON")
            }
        }
        fun take(c: Char): Boolean = if (at < text.length && text[at] == c) { at++; true } else false
        fun literal(s: String) { require(text.startsWith(s, at)); at += s.length }
        fun number() {
            take('-'); require(at < text.length)
            if (!take('0')) { require(text[at] in '1'..'9'); while (at < text.length && text[at].isDigit()) at++ }
            if (take('.')) { val start = at; while (at < text.length && text[at] in '0'..'9') at++; require(at > start) }
            if (take('e') || take('E')) { if (!take('+')) take('-'); val start = at; while (at < text.length && text[at] in '0'..'9') at++; require(at > start) }
        }
        fun string() {
            require(take('"'))
            while (at < text.length) {
                val c = text[at++]
                if (c == '"') return
                require(c >= ' ')
                if (c == '\\') {
                    require(at < text.length)
                    when (text[at++]) {
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                        'u' -> { require(at + 4 <= text.length && text.substring(at, at + 4).all { it in "0123456789abcdefABCDEF" }); at += 4 }
                        else -> error("Invalid escape")
                    }
                }
            }
            error("Unterminated string")
        }
    }
}
