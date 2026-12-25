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

package me.ahoo.wow.clickhouse

import me.ahoo.wow.api.annotation.InternalWowApi

/** The quoting and lexical scanning of the names, literals, and clauses ClickHouse SQL holds. */
@InternalWowApi
object ClickHouseSql {
    /** [name] as a quoted identifier. */
    fun identifier(name: String): String = "`" + name.replace("\\", "\\\\").replace("`", "\\`") + "`"

    /** `[database].[name]`, both quoted as ClickHouse identifiers. */
    fun qualified(database: String, name: String): String = "${identifier(database)}.${identifier(name)}"

    /** [value] as a quoted string literal. */
    fun literal(value: String): String = "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"

    /** Whether [ch] opens a ClickHouse string literal or quoted identifier (`'`, `` ` ``, or `"`). */
    fun isQuote(ch: Char): Boolean = ch == '\'' || ch == '`' || ch == '"'

    /**
     * Scans a ClickHouse quoted literal or identifier starting at [start] (where `text[start]` is the opening quote),
     * handling `\` and doubled-quote escapes. When [unescaped] is provided, appends the unescaped content to it.
     * Returns the index of the closing quote, or `null` if unclosed or [start] does not point at a quote.
     */
    fun scanQuoted(text: String, start: Int, unescaped: StringBuilder? = null): Int? {
        if (start !in text.indices || !isQuote(text[start])) return null
        val quote = text[start]
        var index = start + 1
        while (index < text.length) {
            val ch = text[index]
            when {
                ch == '\\' && index + 1 < text.length -> {
                    unescaped?.append(text[index + 1])
                    index += 2
                }
                ch == quote && index + 1 < text.length && text[index + 1] == quote -> {
                    unescaped?.append(quote)
                    index += 2
                }
                ch == quote -> return index
                else -> {
                    unescaped?.append(ch)
                    index++
                }
            }
        }
        return null
    }

    /**
     * Unquotes [text] when the entire string is a single ClickHouse quoted literal or identifier; returns `null` when
     * [text] is empty, does not open with a quote, is unclosed, or has trailing characters after the closing quote.
     */
    fun unquote(text: String): String? {
        if (text.isEmpty() || !isQuote(text[0])) return null
        val out = StringBuilder(text.length)
        val end = scanQuoted(text, 0, out) ?: return null
        return out.toString().takeIf { end == text.lastIndex }
    }

    /**
     * Removes one outer layer of matching `(...)` around [text] (trimmed), returning the trimmed inner text, or `null`
     * when [text] is not wrapped in a single matching pair of parentheses.
     */
    fun unwrapParentheses(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.length < 2 || trimmed.first() != '(' || trimmed.last() != ')') return null
        var depth = 0
        var index = 0
        while (index < trimmed.length) {
            val ch = trimmed[index]
            if (isQuote(ch)) {
                val end = scanQuoted(trimmed, index) ?: return null
                index = end + 1
                continue
            }
            when (ch) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) {
                        return if (index == trimmed.lastIndex) {
                            trimmed.substring(1, trimmed.length - 1).trim()
                        } else {
                            null
                        }
                    }
                }
            }
            index++
        }
        return null
    }

    /**
     * Splits [text] on top-level commas `,`, respecting quoted literals/identifiers and balanced `()` and `[]` pairs.
     * Returns `null` when quotes or brackets/parentheses are unbalanced.
     */
    fun splitTopLevel(text: String): List<String>? {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        val opens = ArrayDeque<Char>()
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            if (isQuote(ch)) {
                val end = scanQuoted(text, index) ?: return null
                current.append(text, index, end + 1)
                index = end + 1
                continue
            }
            if (!appendTopLevelChar(ch, opens, parts, current)) return null
            index++
        }
        if (opens.isNotEmpty()) return null
        parts += current.toString()
        return parts
    }

    /**
     * Finds the first index at or after [from] where [keyword] appears unquoted, at top level (outside `()` and `[]`),
     * as a whole word (case-sensitive, matching ClickHouse's uppercase clause keywords in `engine_full`); returns
     * `null` when [keyword] is empty or not found.
     */
    fun indexOfKeyword(text: String, keyword: String, from: Int = 0): Int? {
        if (keyword.isEmpty() || from > text.length) return null
        val opens = ArrayDeque<Char>()
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            if (isQuote(ch)) {
                val end = scanQuoted(text, index) ?: return null
                index = end + 1
                continue
            }
            if (!stepGrouping(ch, opens) && opens.isEmpty() && index >= from) {
                if (matchesWholeWord(text, index, keyword)) return index
            }
            index++
        }
        return null
    }

    private fun stepGrouping(ch: Char, opens: ArrayDeque<Char>): Boolean = when (ch) {
        '(', '[' -> {
            opens.addLast(ch)
            true
        }
        ')' -> {
            if (opens.lastOrNull() == '(') opens.removeLast()
            true
        }
        ']' -> {
            if (opens.lastOrNull() == '[') opens.removeLast()
            true
        }
        else -> false
    }

    private fun appendTopLevelChar(
        ch: Char,
        opens: ArrayDeque<Char>,
        parts: MutableList<String>,
        current: StringBuilder,
    ): Boolean {
        when (ch) {
            '(', '[' -> {
                opens.addLast(ch)
                current.append(ch)
            }
            ']' -> {
                if (opens.removeLastOrNull() != '[') return false
                current.append(ch)
            }
            ')' -> {
                if (opens.removeLastOrNull() != '(') return false
                current.append(ch)
            }
            ',' -> if (opens.isEmpty()) {
                parts += current.toString()
                current.clear()
            } else {
                current.append(ch)
            }
            else -> current.append(ch)
        }
        return true
    }

    private fun matchesWholeWord(text: String, index: Int, keyword: String): Boolean {
        val end = index + keyword.length
        if (end > text.length) return false
        if (index > 0 && isWordChar(text[index - 1])) return false
        if (end < text.length && isWordChar(text[end])) return false
        return text.regionMatches(index, keyword, 0, keyword.length, ignoreCase = false)
    }

    private fun isWordChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_'
}
