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

package me.ahoo.wow.postgres

import me.ahoo.wow.spi.log.EventRecord

/**
 * Single-pass RFC 8259 scanner over stored `events` and `headers` JSON text: avoids `JsonNode` tree allocation,
 * re-serialization, and Jackson `RecyclerPool` contention while preserving exact raw `body` JSON slices.
 */
internal class LogJsonScanner(private val text: String) {
    private val length: Int = text.length
    private var pos: Int = 0

    fun readEvents(): List<EventRecord> {
        skipWhitespace()
        expect('[')
        skipWhitespace()
        if (peek() == ']') {
            pos++
            expectEnd()
            return emptyList()
        }
        val events = ArrayList<EventRecord>()
        while (true) {
            events += readEvent()
            skipWhitespace()
            if (peek() == ',') {
                pos++
                skipWhitespace()
            } else {
                expect(']')
                expectEnd()
                return events
            }
        }
    }

    private fun readEvent(): EventRecord {
        expect('{')
        skipWhitespace()
        var name: String? = null
        var revision: Int? = null
        var body: String? = null
        if (peek() != '}') {
            while (true) {
                val field = readString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                when (field) {
                    "name" -> name = readString()
                    "revision" -> revision = readInt()
                    "body" -> body = readRawValue()
                    else -> skipValue()
                }
                skipWhitespace()
                if (peek() == ',') {
                    pos++
                    skipWhitespace()
                } else {
                    break
                }
            }
        }
        expect('}')
        return EventRecord(
            name = requireNotNull(name) { "Stored event JSON is missing 'name'." },
            revision = requireNotNull(revision) { "Stored event JSON is missing 'revision'." },
            body = requireNotNull(body) { "Stored event JSON is missing 'body'." },
        )
    }

    fun readStringMap(): Map<String, String> {
        skipWhitespace()
        expect('{')
        skipWhitespace()
        if (peek() == '}') {
            pos++
            expectEnd()
            return emptyMap()
        }
        val values = LinkedHashMap<String, String>()
        while (true) {
            val key = readString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            values[key] = readString()
            skipWhitespace()
            if (peek() == ',') {
                pos++
                skipWhitespace()
            } else {
                expect('}')
                expectEnd()
                return values
            }
        }
    }

    private fun readRawValue(): String {
        if (pos >= length) invalid("Unexpected end of JSON")
        val c = text[pos]
        if (c == '{' || c == '[') return readCompactContainer()
        val start = pos
        skipValue()
        return text.substring(start, pos)
    }

    /**
     * Reads a JSON object or array while stripping insignificant whitespace outside string literals (such as the spaces
     * PostgreSQL `jsonb::text` inserts after `:` and `,`), so decoded `body` strings match compact JSON produced by
     * Jackson. Allocates no [StringBuilder] when the container is already compact.
     */
    private fun readCompactContainer(): String {
        val start = pos
        var depth = 0
        var compact: StringBuilder? = null
        var copyFrom = start
        while (pos < length) {
            when (text[pos]) {
                '"' -> skipString()
                '{', '[' -> {
                    depth++
                    pos++
                }
                '}', ']' -> {
                    depth--
                    pos++
                    if (depth == 0) {
                        val out = compact ?: return text.substring(start, pos)
                        out.append(text, copyFrom, pos)
                        return out.toString()
                    }
                }
                ' ', '\t', '\n', '\r' -> {
                    val out = compact ?: StringBuilder(64).also { compact = it }
                    out.append(text, copyFrom, pos)
                    pos++
                    while (pos < length && isWhitespace(text[pos])) pos++
                    copyFrom = pos
                }
                else -> pos++
            }
        }
        invalid("Unterminated JSON container")
    }

    private fun skipValue() {
        if (pos >= length) invalid("Unexpected end of JSON")
        when (text[pos]) {
            '{', '[' -> skipContainer()
            '"' -> skipString()
            't' -> expectLiteral("true")
            'f' -> expectLiteral("false")
            'n' -> expectLiteral("null")
            '-', in '0'..'9' -> skipNumber()
            else -> invalid("Unexpected JSON token '${text[pos]}'")
        }
    }

    private fun skipContainer() {
        var depth = 0
        while (pos < length) {
            when (text[pos]) {
                '"' -> skipString()
                '{', '[' -> {
                    depth++
                    pos++
                }
                '}', ']' -> {
                    depth--
                    pos++
                    if (depth == 0) return
                }
                else -> pos++
            }
        }
        invalid("Unterminated JSON container")
    }

    private fun skipString() {
        pos++
        while (pos < length) {
            val c = text[pos++]
            if (c == '"') return
            if (c == '\\') {
                if (pos >= length) invalid("Unterminated string escape")
                pos++
            }
        }
        invalid("Unterminated JSON string")
    }

    private fun skipNumber() {
        if (pos < length && text[pos] == '-') pos++
        consumeDigits()
        if (pos < length && text[pos] == '.') {
            pos++
            consumeDigits()
        }
        if (pos < length && (text[pos] == 'e' || text[pos] == 'E')) {
            pos++
            if (pos < length && (text[pos] == '+' || text[pos] == '-')) pos++
            consumeDigits()
        }
    }

    private fun consumeDigits() {
        val start = pos
        while (pos < length && text[pos] in '0'..'9') pos++
        if (pos == start) invalid("Expected digits in JSON number")
    }

    private fun readString(): String {
        expect('"')
        val start = pos
        while (pos < length) {
            val c = text[pos]
            if (c == '"') {
                val plain = text.substring(start, pos)
                pos++
                return plain
            }
            if (c == '\\') {
                return readEscapedString(start)
            }
            pos++
        }
        invalid("Unterminated JSON string")
    }

    private fun readEscapedString(start: Int): String {
        val out = StringBuilder(pos - start + 16)
        out.append(text, start, pos)
        while (pos < length) {
            val c = text[pos++]
            when (c) {
                '"' -> return out.toString()
                '\\' -> {
                    if (pos >= length) invalid("Unterminated string escape")
                    out.append(readEscapeChar())
                }
                else -> out.append(c)
            }
        }
        invalid("Unterminated JSON string")
    }

    private fun readEscapeChar(): Char = when (val escaped = text[pos++]) {
        '"', '\\', '/' -> escaped
        'b' -> '\b'
        'f' -> '\u000C'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> readUnicodeEscape()
        else -> invalid("Invalid JSON escape '\\$escaped'")
    }

    private fun readUnicodeEscape(): Char {
        if (pos + 4 > length) invalid("Truncated unicode escape")
        var code = 0
        repeat(4) {
            code = (code shl 4) or hexDigit(text[pos++])
        }
        return code.toChar()
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> invalid("Invalid hex digit '$c'")
    }

    private fun readInt(): Int {
        val start = pos
        val negative = pos < length && text[pos] == '-'
        if (negative) pos++
        val digitsStart = pos
        var value = 0L
        while (pos < length) {
            val c = text[pos]
            if (c !in '0'..'9') break
            value = value * 10 + (c - '0')
            if (value > Int.MAX_VALUE.toLong() + 1) invalid("Integer overflow at $start")
            pos++
        }
        if (pos == digitsStart) invalid("Expected integer at $start")
        val signed = if (negative) -value else value
        if (signed < Int.MIN_VALUE || signed > Int.MAX_VALUE) invalid("Integer overflow at $start")
        return signed.toInt()
    }

    private fun expectLiteral(literal: String) {
        if (!text.regionMatches(pos, literal, 0, literal.length)) invalid("Expected '$literal'")
        pos += literal.length
    }

    private fun expect(expected: Char) {
        if (pos >= length || text[pos] != expected) invalid("Expected '$expected'")
        pos++
    }

    private fun expectEnd() {
        skipWhitespace()
        if (pos != length) invalid("Unexpected trailing JSON content")
    }

    private fun peek(): Char = if (pos < length) text[pos] else '\u0000'

    private fun skipWhitespace() {
        while (pos < length && isWhitespace(text[pos])) pos++
    }

    private fun isWhitespace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r'

    private fun invalid(message: String): Nothing = throw IllegalArgumentException("$message at index $pos.")
}
