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

/** The quoting and scanning of the names and constants ClickHouse SQL holds. */
@InternalWowApi
object ClickHouseSql {
    /** [name] as a quoted identifier. */
    fun identifier(name: String): String = "`" + name.replace("\\", "\\\\").replace("`", "\\`") + "`"

    /** [value] as a quoted string literal. */
    fun literal(value: String): String = "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"

    /** Whether [ch] opens a ClickHouse string literal or quoted identifier (`'`, `` ` ``, or `"`). */
    fun isQuote(ch: Char): Boolean = ch == '\'' || ch == '`' || ch == '"'

    /**
     * Scans a ClickHouse quoted literal or identifier starting at [start] (where `text[start]` is the opening quote),
     * handling `\` and doubled-quote escapes. When [unescaped] is provided, appends the unescaped content to it.
     * Returns the index of the closing quote, or `null` if unclosed.
     */
    fun scanQuoted(text: String, start: Int, unescaped: StringBuilder? = null): Int? {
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
}
