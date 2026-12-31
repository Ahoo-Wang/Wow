/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.architecture

/**
 * Shared line-preserving Kotlin source lexer, delimiter matcher, string-literal extractor, and minimal zero-dependency
 * JSON parser used by [LogOnlyCatchRules], [RawThrowableLogRules], [KeyAndStorageReachabilityRules] and
 * [StorageFieldReachability].
 */
internal object SourceLexer {
    /** Blanks comments, string literals (handling nested `${...}` templates), and char literals while preserving lines. */
    fun blankCommentsAndStringsPreserveLines(source: String): String {
        val out = StringBuilder(source.length)
        blankScan(source, start = 0, stopAtBrace = false, blankStrings = true, out = out)
        return out.toString()
    }

    /** Strips comments while preserving string literals and newlines. */
    fun stripCommentsPreserveLines(source: String): String {
        val out = StringBuilder(source.length)
        blankScan(source, start = 0, stopAtBrace = false, blankStrings = false, out = out)
        return out.toString()
    }

    /**
     * [code] (from [blankCommentsAndStringsPreserveLines]) with the quote characters of [noComments] (from
     * [stripCommentsPreserveLines]) put back, so that `return "x"` stays distinguishable from a bare `return`.
     */
    fun restoreQuotes(code: String, noComments: String): String {
        require(code.length == noComments.length) { "Both texts must come from the same source." }
        return String(CharArray(code.length) { i -> if (noComments[i] == '"') '"' else code[i] })
    }

    /**
     * Extracts the raw contents of every double-quoted and triple-quoted string literal from comment-stripped text.
     * Char literals (`'"'`, `'\''`) are skipped, so that a quote in one never opens a string.
     */
    fun extractStringLiterals(noComments: String): List<String> {
        val result = ArrayList<String>()
        var i = 0
        while (i < noComments.length) {
            when {
                noComments.startsWith("\"\"\"", i) -> {
                    val end = noComments.indexOf("\"\"\"", i + 3)
                    if (end < 0) break
                    result += noComments.substring(i + 3, end)
                    i = end + 3
                }
                noComments[i] == '"' -> {
                    val end = findQuotedEnd(noComments, i + 1)
                    result += noComments.substring(i + 1, end)
                    i = (end + 1).coerceAtMost(noComments.length)
                }
                noComments[i] == '\'' -> i = skipCharLiteral(noComments, i)
                else -> i++
            }
        }
        return result
    }

    fun skipWhitespace(text: String, from: Int): Int {
        var i = from
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

    fun balanced(text: String, openIndex: Int, open: Char, close: Char): Int {
        var depth = 0
        for (i in openIndex until text.length) {
            when (text[i]) {
                open -> depth++
                close -> if (--depth == 0) return i
            }
        }
        return text.lastIndex
    }

    /** The index of the bracket that opens what the one at [closeIndex] closes, or 0. */
    fun openingOf(text: String, closeIndex: Int): Int {
        var depth = 0
        for (i in closeIndex downTo 0) {
            when (text[i]) {
                ')', ']', '}' -> depth++
                '(', '[', '{' -> if (--depth == 0) return i
            }
        }
        return 0
    }

    /**
     * Where the statement or expression that starts at [from] of [code] (blanked) ends: at its `;` or line break, a
     * bracket that closes what holds it, or the end. A line goes on over a break after `=`, `->`, `if (...)` and the
     * like, and before `?.`, `?:` or `else`.
     */
    fun statementEnd(code: String, from: Int): Int {
        var depth = 0
        val start = skipWhitespace(code, from)
        for (i in start until code.length) {
            when (code[i]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> if (--depth < 0) return i
                ';' -> if (depth == 0) return i
                '\n' -> if (depth == 0 && !continues(code.substring(start, i).trimEnd(), code, i)) return i
            }
        }
        return code.length
    }

    private fun continues(line: String, code: String, newline: Int): Boolean =
        OPEN_LINE_END.containsMatchIn(line) ||
            CONTINUED_LINE_START.matchesAt(code, skipWhitespace(code, newline)) ||
            CONTROL_HEADER.findAll(line).any { balanced(line, it.range.last, '(', ')') == line.lastIndex }

    private val CONTROL_HEADER = Regex("""\b(?:if|while|for)\s*\(""")
    private val OPEN_LINE_END = Regex("""(?:->|[=+*/,.:]|&&|\|\||\?:|(?<!\w)(?:else|return|is|as|in|to))$""")
    private val CONTINUED_LINE_START = Regex("""\?\.|\.|\?:|&&|\|\||else\b|as\b""")

    fun lineNumber(code: String, index: Int): Int {
        var line = 1
        for (i in 0 until index) {
            if (code[i] == '\n') line++
        }
        return line
    }

    /** The index after the char literal that opens at [start]; one that does not close on its line is no literal. */
    private fun skipCharLiteral(text: String, start: Int): Int {
        var i = start + 1
        while (i < text.length && text[i] != '\n') {
            when (text[i]) {
                '\\' -> i += 2
                '\'' -> return i + 1
                else -> i++
            }
        }
        return start + 1
    }

    private fun findQuotedEnd(text: String, start: Int): Int {
        var i = start
        while (i < text.length && text[i] != '"') {
            i += if (text[i] == '\\' && i + 1 < text.length) 2 else 1
        }
        return i
    }

    private fun blankScan(
        source: String,
        start: Int,
        stopAtBrace: Boolean,
        blankStrings: Boolean,
        out: StringBuilder,
    ): Int {
        var i = start
        var braceDepth = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> i = consumeLineComment(source, i, out)
                source.startsWith("/*", i) -> i = consumeBlockComment(source, i, out)
                source.startsWith("\"\"\"", i) -> i = consumeRawString(source, i, blankStrings, out)
                source[i] == '"' -> i = consumeQuoted(source, i, '"', blankStrings, out)
                source[i] == '\'' -> i = consumeQuoted(source, i, '\'', blankStrings, out)
                stopAtBrace && source[i] == '{' -> {
                    braceDepth++
                    out.append('{')
                    i++
                }
                stopAtBrace && source[i] == '}' -> {
                    if (braceDepth == 0) {
                        out.append(if (blankStrings) ' ' else '}')
                        return i + 1
                    }
                    braceDepth--
                    out.append('}')
                    i++
                }
                else -> {
                    out.append(source[i])
                    i++
                }
            }
        }
        return i
    }

    private fun consumeLineComment(source: String, start: Int, out: StringBuilder): Int {
        var i = start
        while (i < source.length && source[i] != '\n') {
            out.append(' ')
            i++
        }
        return i
    }

    private fun consumeBlockComment(source: String, start: Int, out: StringBuilder): Int {
        var depth = 1
        out.append("  ")
        var i = start + 2
        while (i < source.length && depth > 0) {
            when {
                source.startsWith("/*", i) -> {
                    depth++
                    out.append("  ")
                    i += 2
                }
                source.startsWith("*/", i) -> {
                    depth--
                    out.append("  ")
                    i += 2
                }
                else -> {
                    out.append(if (source[i] == '\n') '\n' else ' ')
                    i++
                }
            }
        }
        return i
    }

    private fun consumeRawString(source: String, start: Int, blankStrings: Boolean, out: StringBuilder): Int {
        out.append(if (blankStrings) "   " else "\"\"\"")
        var i = start + 3
        while (i < source.length) {
            when {
                source.startsWith("\"\"\"", i) -> {
                    out.append(if (blankStrings) "   " else "\"\"\"")
                    i += 3
                    while (i < source.length && source[i] == '"') {
                        out.append(if (blankStrings) ' ' else '"')
                        i++
                    }
                    return i
                }
                source.startsWith("\${", i) -> {
                    out.append(if (blankStrings) "  " else "\${")
                    i = blankScan(source, i + 2, stopAtBrace = true, blankStrings = blankStrings, out = out)
                }
                else -> {
                    out.append(if (blankStrings && source[i] != '\n') ' ' else source[i])
                    i++
                }
            }
        }
        return i
    }

    private fun consumeQuoted(
        source: String,
        start: Int,
        quote: Char,
        blankStrings: Boolean,
        out: StringBuilder,
    ): Int {
        out.append(if (blankStrings) ' ' else quote)
        var i = start + 1
        while (i < source.length) {
            val ch = source[i]
            if (ch == '\\' && i + 1 < source.length) {
                appendSlice(source, i, i + 2, blankStrings, out)
                i += 2
            } else if (ch == quote || ch == '\n') {
                appendChar(ch, blankStrings, out)
                return i + 1
            } else if (quote == '"' && source.startsWith("\${", i)) {
                out.append(if (blankStrings) "  " else "\${")
                i = blankScan(source, i + 2, stopAtBrace = true, blankStrings = blankStrings, out = out)
            } else {
                appendChar(ch, blankStrings, out)
                i++
            }
        }
        return i
    }

    private fun appendSlice(source: String, start: Int, end: Int, blank: Boolean, out: StringBuilder) {
        if (blank) {
            repeat(end - start) { out.append(' ') }
        } else {
            out.append(source, start, end)
        }
    }

    private fun appendChar(ch: Char, blank: Boolean, out: StringBuilder) {
        out.append(if (blank && ch != '\n') ' ' else ch)
    }

    /** Zero-dependency JSON parser for `spring-configuration-metadata.json` and `configuration-maps.json`. */
    @Suppress("UNCHECKED_CAST")
    fun parseJsonObject(text: String): Map<String, Any?> = JsonParser(text).parseValue() as Map<String, Any?>

    private class JsonParser(private val text: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            return when (val ch = peek()) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expect("true", true)
                'f' -> expect("false", false)
                'n' -> expect("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> error("Unexpected JSON character '$ch' at position $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                require(peek() == ':') { "Expected ':' at position $pos" }
                pos++
                map[key] = parseValue()
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> error("Expected ',' or '}' at position $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++
            val list = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list += parseValue()
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> error("Expected ',' or ']' at position $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> sb.append(parseEscape())
                    else -> sb.append(ch)
                }
            }
            error("Unterminated JSON string")
        }

        private fun parseEscape(): Char = when (val esc = text[pos++]) {
            '"', '\\', '/' -> esc
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> {
                val hex = text.substring(pos, pos + 4)
                pos += 4
                hex.toInt(16).toChar()
            }
            else -> esc
        }

        private fun parseNumber(): String {
            val start = pos
            while (pos < text.length && text[pos] in "0123456789+-.eE") pos++
            return text.substring(start, pos)
        }

        private fun expect(literal: String, value: Any?): Any? {
            require(text.startsWith(literal, pos)) { "Expected $literal at position $pos" }
            pos += literal.length
            return value
        }

        private fun skipWs() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        private fun peek(): Char = text[pos]
    }
}
