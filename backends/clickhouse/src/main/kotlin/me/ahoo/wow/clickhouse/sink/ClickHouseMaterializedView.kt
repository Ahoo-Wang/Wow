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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * A materialized view of the Sink, as `system.tables` reads it: its [engine] (`MaterializedView`), the qualified
 * [target] table its `TO` clause writes into (null when it has no explicit `TO` target, such as an inner-storage or
 * refreshable view), and its normalized [select] query (`as_select`).
 *
 * The Sink depends on all three: a plain `View` never triggers on insert, a materialized view writing elsewhere or into
 * an inner table leaves `_state` or `_events` empty, and an altered `SELECT` (such as `WHERE 1 = 0` or a changed
 * projection) silently drops or corrupts rows while inserts succeed and checkpoints advance.
 */
@InternalWowApi
data class ClickHouseMaterializedView(
    val engine: String,
    val target: String?,
    val select: String,
) {
    /** Why [actual] differs from this materialized view; null when it does not. */
    fun mismatch(actual: ClickHouseMaterializedView): String? {
        if (actual.engine != engine) {
            return "is a ${actual.engine}, where the Sink makes a $engine"
        }
        val differences = buildList {
            if (actual.target != target) {
                if (actual.target == null) {
                    add("has no target table, where the Sink writes to $target")
                } else {
                    add("writes to ${actual.target}, where the Sink writes to $target")
                }
            }
            val actualSelect = normalizeSelect(actual.select)
            val expectedSelect = normalizeSelect(select)
            if (actualSelect != expectedSelect) {
                add("selects ($actualSelect), where the Sink selects ($expectedSelect)")
            }
        }
        return differences.takeIf { it.isNotEmpty() }?.joinToString(" and ")
    }

    @InternalWowApi
    companion object {
        const val ENGINE: String = "MaterializedView"
        private val SIMPLE_IDENTIFIER = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

        /** The materialized view the Sink expects: `MaterializedView` writing to [target] with [select]. */
        fun expected(target: String, select: String): ClickHouseMaterializedView =
            ClickHouseMaterializedView(ENGINE, target, normalizeSelect(select))

        /**
         * Reads a view from `system.tables`: its [database], [engine], [asSelect] (`as_select`) and
         * [createTableQuery] (`create_table_query`).
         */
        fun of(
            database: String,
            engine: String,
            asSelect: String,
            createTableQuery: String,
        ): ClickHouseMaterializedView = ClickHouseMaterializedView(
            engine = engine,
            target = if (engine == ENGINE) parseTarget(database, createTableQuery) else null,
            select = normalizeSelect(asSelect),
        )

        /**
         * Extracts the canonical ``"`db`.`table`"`` from the `TO` clause of [createTableQuery], or null when the view
         * has no direct `TO <table>` target (for example an inner storage table or a `REFRESH` materialized view).
         */
        internal fun parseTarget(database: String, createTableQuery: String): String? {
            val cursor = SqlCursor(createTableQuery)
            if (!cursor.consumeHeader() || !cursor.skipOptionalClauses(database)) return null
            if (!cursor.consumeKeyword("TO") || cursor.isInnerTarget()) return null
            val (targetDatabase, targetTable) = cursor.readQualifiedName(database) ?: return null
            return "${ClickHouseSql.identifier(targetDatabase)}.${ClickHouseSql.identifier(targetTable)}"
        }

        /**
         * Normalizes [sql] for comparison across ClickHouse's AST formatting: strips matching outer parentheses,
         * collapses whitespace outside string literals, and unquotes simple identifiers while preserving quoting on
         * identifiers that need it.
         */
        internal fun normalizeSelect(sql: String): String {
            val unwrapped = stripOuterParentheses(sql)
            val out = StringBuilder(unwrapped.length)
            var index = 0
            while (index < unwrapped.length) {
                val ch = unwrapped[index]
                when {
                    ch.isWhitespace() -> {
                        if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
                        index++
                    }
                    ch == '\'' -> index = appendStringLiteral(unwrapped, index, out)
                    ch == '`' || ch == '"' -> index = appendNormalizedIdentifier(unwrapped, index, ch, out)
                    else -> {
                        out.append(ch)
                        index++
                    }
                }
            }
            return out.toString().trimEnd()
        }

        private fun stripOuterParentheses(sql: String): String {
            var text = sql.trim()
            while (isWrappedInParentheses(text)) {
                text = text.substring(1, text.length - 1).trim()
            }
            return text
        }

        private fun isWrappedInParentheses(text: String): Boolean {
            if (text.length < 2 || text.first() != '(' || text.last() != ')') return false
            return outerParensMatch(text)
        }

        private fun outerParensMatch(text: String): Boolean {
            var depth = 0
            var index = 0
            while (index < text.length) {
                val ch = text[index]
                when {
                    ch == '\'' -> index = skipQuoted(text, index, '\'')
                    ch == '`' || ch == '"' -> index = skipQuoted(text, index, ch)
                    ch == '(' -> {
                        depth++
                        index++
                    }
                    ch == ')' -> {
                        depth--
                        if (depth == 0) return index == text.lastIndex
                        index++
                    }
                    else -> index++
                }
            }
            return false
        }

        private fun appendStringLiteral(text: String, start: Int, out: StringBuilder): Int {
            val end = skipQuoted(text, start, '\'')
            out.append(text, start, end)
            return end
        }

        private fun appendNormalizedIdentifier(text: String, start: Int, quote: Char, out: StringBuilder): Int {
            val (name, end) = readQuoted(text, start, quote)
            if (SIMPLE_IDENTIFIER.matches(name)) {
                out.append(name)
            } else {
                out.append(ClickHouseSql.identifier(name))
            }
            return end
        }

        private fun skipQuoted(text: String, start: Int, quote: Char): Int {
            var index = start + 1
            while (index < text.length) {
                val ch = text[index]
                when {
                    ch == '\\' && index + 1 < text.length -> index += 2
                    ch == quote && index + 1 < text.length && text[index + 1] == quote -> index += 2
                    ch == quote -> return index + 1
                    else -> index++
                }
            }
            return text.length
        }

        private fun readQuoted(text: String, start: Int, quote: Char): Pair<String, Int> {
            val out = StringBuilder()
            var index = start + 1
            while (index < text.length) {
                val ch = text[index]
                when {
                    ch == '\\' && index + 1 < text.length -> {
                        out.append(text[index + 1])
                        index += 2
                    }
                    ch == quote && index + 1 < text.length && text[index + 1] == quote -> {
                        out.append(quote)
                        index += 2
                    }
                    ch == quote -> return out.toString() to (index + 1)
                    else -> {
                        out.append(ch)
                        index++
                    }
                }
            }
            return out.toString() to text.length
        }

        /** Lightweight cursor over a ClickHouse `CREATE MATERIALIZED VIEW` header. */
        private class SqlCursor(private val text: String) {
            private var pos: Int = 0

            fun consumeHeader(): Boolean = consumeKeywords("CREATE", "MATERIALIZED", "VIEW")

            fun skipOptionalClauses(database: String): Boolean {
                consumeKeywords("IF", "NOT", "EXISTS")
                if (readQualifiedName(database) == null) return false
                if (consumeKeyword("UUID") && !skipStringLiteral()) return false
                if (consumeKeyword("ON") && (!consumeKeyword("CLUSTER") || !skipClusterName())) return false
                return true
            }

            /**
             * Whether the `TO` clause starts ClickHouse's `TO INNER ...` form rather than an unquoted database named
             * `inner` (`TO inner.<table>`).
             */
            fun isInnerTarget(): Boolean {
                val mark = pos
                if (!consumeKeyword("INNER")) return false
                skipWhitespace()
                val qualified = pos < text.length && text[pos] == '.'
                pos = mark
                return !qualified
            }

            private fun consumeKeywords(vararg keywords: String): Boolean {
                val mark = pos
                for (keyword in keywords) {
                    if (!consumeKeyword(keyword)) {
                        pos = mark
                        return false
                    }
                }
                return true
            }

            fun consumeKeyword(keyword: String): Boolean {
                skipWhitespace()
                val start = pos
                while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '_')) {
                    pos++
                }
                if (text.substring(start, pos).equals(keyword, ignoreCase = true)) {
                    return true
                }
                pos = start
                return false
            }

            fun skipStringLiteral(): Boolean {
                skipWhitespace()
                if (pos >= text.length || text[pos] != '\'') return false
                pos = skipQuoted(text, pos, '\'')
                return true
            }

            fun skipClusterName(): Boolean {
                skipWhitespace()
                if (pos >= text.length) return false
                if (text[pos] == '\'') return skipStringLiteral()
                return readIdentifier() != null
            }

            fun readQualifiedName(defaultDatabase: String): Pair<String, String>? {
                val first = readIdentifier() ?: return null
                skipWhitespace()
                if (pos < text.length && text[pos] == '.') {
                    pos++
                    val second = readIdentifier() ?: return null
                    return first to second
                }
                return defaultDatabase to first
            }

            private fun readIdentifier(): String? {
                skipWhitespace()
                if (pos >= text.length) return null
                val ch = text[pos]
                if (ch == '`' || ch == '"') {
                    val (name, next) = readQuoted(text, pos, ch)
                    pos = next
                    return name
                }
                val start = pos
                while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '_')) {
                    pos++
                }
                return text.substring(start, pos).takeIf { it.isNotEmpty() }
            }

            private fun skipWhitespace() {
                while (pos < text.length && text[pos].isWhitespace()) {
                    pos++
                }
            }
        }
    }
}
