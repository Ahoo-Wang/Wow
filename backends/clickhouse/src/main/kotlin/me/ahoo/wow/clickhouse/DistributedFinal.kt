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

/**
 * Unified rule for reading ClickHouse tables with `FINAL`, shared by the ClickHouse Sink, dataset query backend, and
 * analytics catalog.
 *
 * `FINAL` merges rows within each shard by the local table's sorting key. Over a `Distributed` table, `FINAL` is valid
 * only when the local table can be inspected on the server, its engine is a merging `MergeTree` engine, and the
 * `Distributed` sharding key is a pure deterministic expression from the accepted function set referencing columns of
 * the local sorting key only.
 */
@InternalWowApi
object DistributedFinal {
    const val DISTRIBUTED: String = "Distributed"
    private const val ENGINE_PREFIX = "$DISTRIBUTED("
    private const val MIN_LOCAL_ARGS = 3
    private const val MIN_SHARDING_ARGS = 4
    private const val MAX_ARGS = 5
    private const val SHARDING_KEY_INDEX = 3
    private const val CURRENT_DATABASE = "currentDatabase()"

    private val REPLICATED_PREFIXES = listOf("Replicated", "Shared")
    private val MERGING_ENGINES = setOf(
        "ReplacingMergeTree",
        "CollapsingMergeTree",
        "VersionedCollapsingMergeTree",
        "SummingMergeTree",
        "AggregatingMergeTree",
        "CoalescingMergeTree",
    )
    private val DIRECT_LOCAL_ENGINES = setOf("MergeTree", "Memory", "Log", "TinyLog", "StripeLog")

    private val MACRO_CHARS = setOf('{', '}', '(', ')')
    private val BINARY_OPERATORS = setOf('+', '-', '*', '%')
    private val BARE_IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val TRAILING_SORT_MODIFIER = Regex("""(?i)\s+(?:NULLS\s+(?:FIRST|LAST)|ASC|DESC)$""")

    /** Unquoted keywords that are never valid column references in a sharding key expression. */
    private val RESERVED_KEYWORDS = setOf(
        "null",
        "true",
        "false",
        "current_timestamp",
        "current_date",
        "current_user",
        "localtime",
        "localtimestamp",
    )

    /**
     * Pure deterministic ClickHouse functions accepted inside a `Distributed` sharding key (matched lowercased).
     * Every function here is side-effect-free and independent of node, session, timezone, or external state.
     */
    private val ALLOWED_FUNCTIONS = setOf(
        // Hash functions
        "siphash64", "siphash64keyed", "siphash128", "siphash128keyed", "siphash128reference",
        "cityhash64", "inthash32", "inthash64", "xxhash32", "xxhash64", "xxh3",
        "farmhash64", "farmfingerprint64", "metrohash64",
        "murmurhash2_32", "murmurhash2_64", "murmurhash3_32", "murmurhash3_64", "murmurhash3_128",
        "gccmurmurhash", "wyhash64", "halfmd5", "md5", "sha1", "sha224", "sha256", "sha512", "blake3",
        "crc32", "crc32ieee", "crc64", "javahash", "javahashutf16le", "hivehash", "urlhash",
        // Pure integer / binary / text conversions
        "touint8", "touint16", "touint32", "touint64", "touint128", "touint256",
        "toint8", "toint16", "toint32", "toint64", "toint128", "toint256",
        "touint8orzero", "touint16orzero", "touint32orzero", "touint64orzero",
        "toint8orzero", "toint16orzero", "toint32orzero", "toint64orzero",
        "tostring", "touuid", "touuidorzero",
        "reinterpretasuint8", "reinterpretasuint16", "reinterpretasuint32", "reinterpretasuint64",
        "reinterpretasint8", "reinterpretasint16", "reinterpretasint32", "reinterpretasint64",
        // Pure arithmetic, bitwise, null handling, string and tuple composition
        "abs", "modulo", "moduloorzero", "positivemodulo", "intdiv", "intdivorzero",
        "plus", "minus", "multiply",
        "bitand", "bitor", "bitxor", "bitnot", "bitshiftleft", "bitshiftright",
        "coalesce", "ifnull", "assumenotnull",
        "concat", "concatwithseparator", "lower", "upper", "substring", "substr", "length", "hex", "unhex", "tuple",
    )

    /** Result of classifying how a ClickHouse table should be read with respect to `FINAL`. */
    @InternalWowApi
    sealed interface Verdict {
        /** Table does not merge rows and is read directly without `FINAL`. */
        @InternalWowApi
        data object Direct : Verdict

        /** Table merges rows (locally or via aligned `Distributed` sharding) and is read with `FINAL`. */
        @InternalWowApi
        data object Final : Verdict

        /** `Distributed` table cannot be safely read because local storage or sharding alignment is invalid. */
        @InternalWowApi
        data class Unsupported(val reason: String) : Verdict
    }

    private fun baseEngine(engine: String): String =
        REPLICATED_PREFIXES.firstOrNull { engine.startsWith(it) && engine.length > it.length }
            ?.let { engine.removePrefix(it) } ?: engine

    /** Whether [engine] is a merging `MergeTree` engine (including `Replicated*` and `Shared*` variants). */
    fun isMergingEngine(engine: String): Boolean = baseEngine(engine) in MERGING_ENGINES

    /** Whether [engine] is a plain non-merging storage engine allowed behind a `Distributed` table. */
    fun isDirectLocalEngine(engine: String): Boolean = baseEngine(engine) in DIRECT_LOCAL_ENGINES

    /**
     * Evaluates how a table with [engine] and [engineFull] should be read, given its resolved [localEngine] and
     * [localSortingKey] when [engine] is `Distributed`.
     */
    fun evaluate(
        engine: String,
        engineFull: String,
        localEngine: String? = null,
        localSortingKey: String? = null,
    ): Verdict {
        if (isMergingEngine(engine)) return Verdict.Final
        if (engine != DISTRIBUTED) return Verdict.Direct
        if (localEngine == null || localSortingKey == null) {
            return Verdict.Unsupported(
                "is a Distributed table whose local table cannot be inspected to verify FINAL sharding alignment",
            )
        }
        if (isMergingEngine(localEngine)) {
            val problem = shardingKeyProblem(shardingKey(engineFull), localSortingKey)
            return if (problem == null) Verdict.Final else Verdict.Unsupported(problem)
        }
        if (isDirectLocalEngine(localEngine)) return Verdict.Direct
        return Verdict.Unsupported(
            "is a Distributed table over [$localEngine], whose underlying storage cannot be verified",
        )
    }

    /**
     * The `(database, table)` referenced by a `Distributed` [engineFull] definition, resolving `currentDatabase()` to
     * [database]; null when [engineFull] is malformed, leaves the table name empty, or references a macro/expression.
     *
     * ClickHouse interprets an explicitly quoted empty database (`''`) as the cluster's default database rather than
     * the `Distributed` table's own database, so verdicts and sink resolution leave [emptyDatabase] null and fail
     * closed; callers that conservatively link tables for access-policy propagation (such as catalog spreads) may
     * supply [emptyDatabase] and set [allowMacroChars] to keep quoted names containing `(`, `)`, `{` or `}`.
     */
    fun localTarget(
        database: String,
        engineFull: String,
        emptyDatabase: String? = null,
        allowMacroChars: Boolean = false,
    ): Pair<String, String>? {
        val args = arguments(engineFull)?.takeIf { it.size in MIN_LOCAL_ARGS..MAX_ARGS } ?: return null
        val localDb = if (args[1].equals(CURRENT_DATABASE, ignoreCase = true)) {
            database
        } else {
            val parsed = unquoteLocalName(
                args[1],
                allowEmpty = emptyDatabase != null,
                allowMacroChars = allowMacroChars,
            ) ?: return null
            parsed.ifEmpty { emptyDatabase ?: return null }
        }
        val localTable = unquoteLocalName(
            args[2],
            allowEmpty = false,
            allowMacroChars = allowMacroChars,
        ) ?: return null
        return localDb to localTable
    }

    /** The 4th argument (sharding key) of a well-formed `Distributed(...)` definition, or null when absent/invalid. */
    fun shardingKey(engineFull: String): String? {
        val args = arguments(engineFull) ?: return null
        if (args.size !in MIN_SHARDING_ARGS..MAX_ARGS || args.any { it.isBlank() }) return null
        return args[SHARDING_KEY_INDEX]
    }

    /** Parses top-level arguments of `Distributed(...)`, respecting quotes, escapes, parentheses, and brackets. */
    fun arguments(engineFull: String): List<String>? {
        val trimmed = engineFull.trim()
        if (!trimmed.startsWith(ENGINE_PREFIX)) return null
        val args = mutableListOf<String>()
        val current = StringBuilder()
        val opens = ArrayDeque<Char>()
        var index = ENGINE_PREFIX.length
        while (index < trimmed.length) {
            val ch = trimmed[index]
            if (isQuote(ch)) {
                val end = scanQuoted(trimmed, index, current) ?: return null
                index = end + 1
                continue
            }
            if (ch == ')' && opens.isEmpty()) return finishArguments(trimmed, index, args, current)
            if (!appendArgumentChar(ch, opens, args, current)) return null
            index++
        }
        return null
    }

    private fun appendArgumentChar(
        ch: Char,
        opens: ArrayDeque<Char>,
        args: MutableList<String>,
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
                args += current.toString().trim()
                current.clear()
            } else {
                current.append(ch)
            }
            else -> current.append(ch)
        }
        return true
    }

    private fun finishArguments(
        trimmed: String,
        closeIndex: Int,
        args: MutableList<String>,
        current: StringBuilder,
    ): List<String>? {
        val tail = trimmed.substring(closeIndex + 1)
        if (tail.isNotEmpty() && !tail[0].isWhitespace()) return null
        args += current.toString().trim()
        return args
    }

    /**
     * Plain column names present directly in a ClickHouse `sorting_key` expression (e.g. `"tenant_id, aggregate_id"`).
     * Computed sorting-key terms such as `toDate(commit_time)` or `tuple()` do not contribute column names, because
     * hashing the underlying column can split rows that share the computed sorting-key value across shards.
     */
    fun sortingKeyColumns(sortingKey: String): Set<String> {
        val stripped = stripOuterParens(sortingKey.trim())
        if (stripped.isEmpty()) return emptySet()
        val parts = splitTopLevelCommas(stripped) ?: return emptySet()
        return buildSet {
            for (part in parts) {
                var item = part.trim()
                while (true) {
                    val next = TRAILING_SORT_MODIFIER.replace(item, "").trimEnd()
                    if (next == item) break
                    item = next
                }
                extractColumnName(item)?.let(::add)
            }
        }
    }

    /**
     * Validates [shardingKey] against the local table's [sortingKey]. Returns `null` when [shardingKey] is a valid
     * pure deterministic expression from [ALLOWED_FUNCTIONS] referencing columns in [sortingKeyColumns] only, or a
     * human-readable refusal reason otherwise.
     */
    fun shardingKeyProblem(shardingKey: String?, sortingKey: String): String? {
        val expr = shardingKey?.trim().orEmpty()
        if (expr.isEmpty()) return "has no sharding key"
        val parsed = ShardingKeyParser(expr).parse()
            ?: return "has an unsupported sharding key ($expr)"
        val sortingColumns = sortingKeyColumns(sortingKey)
        val outside = parsed.columns.filter { it !in sortingColumns }.distinct()
        if (outside.isNotEmpty()) {
            return "has sharding key ($expr) referencing columns $outside outside the local sorting key ($sortingKey)"
        }
        return null
    }

    private fun extractColumnName(item: String): String? {
        if (item.isEmpty()) return null
        if (item[0] == '`' || item[0] == '"') {
            val end = scanQuoted(item, 0) ?: return null
            if (end != item.lastIndex) return null
            return unquote(item).takeIf { it.isNotEmpty() }
        }
        if (!BARE_IDENTIFIER.matches(item)) return null
        if (item.lowercase() in RESERVED_KEYWORDS) return null
        return item
    }

    private fun stripOuterParens(text: String): String {
        if (!text.startsWith('(') || !text.endsWith(')')) return text
        var depth = 0
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            if (isQuote(ch)) {
                val end = scanQuoted(text, index) ?: return text
                index = end + 1
                continue
            }
            when (ch) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0 && index < text.lastIndex) return text
                }
            }
            index++
        }
        return if (depth == 0) text.substring(1, text.length - 1).trim() else text
    }

    private fun splitTopLevelCommas(text: String): List<String>? {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var depth = 0
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            if (isQuote(ch)) {
                val end = scanQuoted(text, index, current) ?: return null
                index = end + 1
                continue
            }
            when (ch) {
                '(' -> {
                    depth++
                    current.append(ch)
                }
                ')' -> {
                    if (depth == 0) return null
                    depth--
                    current.append(ch)
                }
                ',' -> if (depth == 0) {
                    parts += current.toString()
                    current.clear()
                } else {
                    current.append(ch)
                }
                else -> current.append(ch)
            }
            index++
        }
        if (depth != 0) return null
        parts += current.toString()
        return parts
    }

    private fun unquoteLocalName(
        raw: String,
        allowEmpty: Boolean = false,
        allowMacroChars: Boolean = false,
    ): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (isQuote(trimmed[0])) {
            val end = scanQuoted(trimmed, 0) ?: return null
            if (end != trimmed.lastIndex) return null
        } else if (!BARE_IDENTIFIER.matches(trimmed)) {
            return null
        }
        val unquoted = unquote(trimmed)
        if (unquoted.isEmpty()) return if (allowEmpty) "" else null
        if (unquoted.isBlank() || (!allowMacroChars && unquoted.any { it in MACRO_CHARS })) return null
        return unquoted
    }

    private fun isQuote(ch: Char): Boolean = ch == '\'' || ch == '`' || ch == '"'

    private fun isIdentifierStart(ch: Char): Boolean = ch == '_' || ch in 'a'..'z' || ch in 'A'..'Z'

    private fun isIdentifierPart(ch: Char): Boolean = isIdentifierStart(ch) || ch in '0'..'9'

    /** Scans a quoted literal/identifier starting at [start], returning the closing quote index or null if unclosed. */
    private fun scanQuoted(text: String, start: Int, out: StringBuilder? = null): Int? {
        val quote = text[start]
        out?.append(quote)
        var i = start + 1
        while (i < text.length) {
            val ch = text[i]
            out?.append(ch)
            when {
                ch == '\\' && i + 1 < text.length -> {
                    i++
                    out?.append(text[i])
                }
                ch == quote && i + 1 < text.length && text[i + 1] == quote -> {
                    i++
                    out?.append(text[i])
                }
                ch == quote -> return i
            }
            i++
        }
        return null
    }

    private fun unquote(text: String): String {
        if (text.length < 2 || !isQuote(text.first()) || text.last() != text.first()) return text
        val quote = text.first()
        val inner = text.substring(1, text.length - 1)
        val result = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            when {
                ch == '\\' && i + 1 < inner.length -> {
                    result.append(inner[++i])
                }
                ch == quote && i + 1 < inner.length && inner[i + 1] == quote -> {
                    result.append(quote)
                    i++
                }
                else -> result.append(ch)
            }
            i++
        }
        return result.toString()
    }

    private class ParsedShardingKey(val columns: List<String>)

    /**
     * Strict recursive-descent parser for ClickHouse sharding key expressions.
     * Accepts only columns, integer literals, string literals inside allowed function calls, arithmetic (`+`, `-`,
     * `*`, `%`), parenthesized subexpressions, and calls to [ALLOWED_FUNCTIONS] with at least one argument.
     */
    private class ShardingKeyParser(private val text: String) {
        private var pos: Int = 0
        private val columns = mutableListOf<String>()

        fun parse(): ParsedShardingKey? {
            skipWhitespace()
            if (pos >= text.length) return null
            if (!parseExpr(allowStringLiteral = false)) return null
            skipWhitespace()
            if (pos != text.length) return null
            return ParsedShardingKey(columns)
        }

        private fun parseExpr(allowStringLiteral: Boolean): Boolean {
            if (!parseTerm(allowStringLiteral)) return false
            while (true) {
                skipWhitespace()
                if (pos >= text.length) return true
                val op = text[pos]
                if (op !in BINARY_OPERATORS) return true
                // Reject SQL comment markers (`--`, `/*`, `*/`).
                if (startsComment(pos)) return false
                pos++
                if (!parseTerm(allowStringLiteral = false)) return false
            }
        }

        private fun parseTerm(allowStringLiteral: Boolean): Boolean {
            skipWhitespace()
            if (pos >= text.length || startsComment(pos)) return false
            if (text[pos] == '-') {
                pos++
                return parseTerm(allowStringLiteral = false)
            }
            return parsePrimary(allowStringLiteral)
        }

        @Suppress("ReturnCount") // One branch per grammar production.
        private fun parsePrimary(allowStringLiteral: Boolean): Boolean {
            skipWhitespace()
            if (pos >= text.length || startsComment(pos)) return false
            val ch = text[pos]
            return when {
                ch == '(' -> parseGrouped()
                ch == '\'' -> parseStringLiteral(allowStringLiteral)
                ch == '`' || ch == '"' -> parseQuotedIdentifier()
                ch.isDigit() -> parseIntegerLiteral()
                isIdentifierStart(ch) -> parseBareIdentifierOrCall()
                else -> false
            }
        }

        private fun parseGrouped(): Boolean {
            pos++ // consume '('
            if (!parseExpr(allowStringLiteral = false)) return false
            skipWhitespace()
            if (pos >= text.length || text[pos] != ')') return false
            pos++ // consume ')'
            return true
        }

        private fun parseStringLiteral(allowed: Boolean): Boolean {
            if (!allowed) return false
            val end = scanQuoted(text, pos) ?: return false
            pos = end + 1
            return true
        }

        private fun parseIntegerLiteral(): Boolean {
            val start = pos
            while (pos < text.length && text[pos].isDigit()) pos++
            // Reject float literals or identifier suffixes immediately attached to digits.
            if (pos < text.length && (text[pos] == '.' || isIdentifierStart(text[pos]))) return false
            return pos > start
        }

        private fun parseQuotedIdentifier(): Boolean {
            val end = scanQuoted(text, pos) ?: return false
            val name = unquote(text.substring(pos, end + 1))
            if (name.isEmpty()) return false
            pos = end + 1
            skipWhitespace()
            return if (pos < text.length && text[pos] == '(') {
                parseFunctionCall(name)
            } else {
                columns += name
                true
            }
        }

        private fun parseBareIdentifierOrCall(): Boolean {
            val start = pos
            pos++
            while (pos < text.length && isIdentifierPart(text[pos])) pos++
            val name = text.substring(start, pos)
            skipWhitespace()
            return if (pos < text.length && text[pos] == '(') {
                parseFunctionCall(name)
            } else {
                if (name.lowercase() in RESERVED_KEYWORDS) return false
                columns += name
                true
            }
        }

        private fun parseFunctionCall(name: String): Boolean {
            if (name.lowercase() !in ALLOWED_FUNCTIONS) return false
            pos++ // consume '('
            skipWhitespace()
            if (pos >= text.length || text[pos] == ')') return false // zero-arg calls are never accepted
            if (!parseExpr(allowStringLiteral = true)) return false
            while (true) {
                skipWhitespace()
                if (pos >= text.length) return false
                when (text[pos]) {
                    ',' -> {
                        pos++
                        if (!parseExpr(allowStringLiteral = true)) return false
                    }
                    ')' -> {
                        pos++
                        return true
                    }
                    else -> return false
                }
            }
        }

        private fun startsComment(index: Int): Boolean {
            if (index + 1 >= text.length) return false
            val a = text[index]
            val b = text[index + 1]
            return (a == '-' && b == '-') || (a == '/' && b == '*') || (a == '*' && b == '/')
        }

        private fun skipWhitespace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }
    }
}
