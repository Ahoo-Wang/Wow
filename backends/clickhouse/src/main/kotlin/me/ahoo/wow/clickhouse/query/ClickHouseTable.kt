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

package me.ahoo.wow.clickhouse.query

import me.ahoo.wow.clickhouse.sink.ClickHouseColumn
import me.ahoo.wow.clickhouse.sink.ClickHouseSql
import me.ahoo.wow.query.error.QueryExecutionException

/** The family of a column's base type: what decides its capabilities and how its operands are bound. */
internal enum class ClickHouseTypeFamily {
    STRING,
    ENUM,
    INTEGER,
    FLOAT,
    DECIMAL,
    BOOLEAN,
    DATE,
    DATE_TIME,

    /** `Array(String)`, the one array a dataset column may be: several strings per record. */
    STRING_ARRAY,

    /** Other arrays, maps, tuples and the other types a dataset column cannot have. */
    UNSUPPORTED,
}

/** A column of a dataset's table, with what its `system.columns` [type] says about it. */
internal class TypedColumn(val column: ClickHouseColumn) {
    val name: String
        get() = column.name

    val type: String
        get() = column.type

    /** Whether the column is `Nullable(T)`: the only scalar columns that can tell a missing value from a default. */
    val nullable: Boolean = unwrap(type, LOW_CARDINALITY).startsWith(NULLABLE)

    /** The type without `LowCardinality(...)` and `Nullable(...)`. */
    val baseType: String = unwrap(unwrap(type, LOW_CARDINALITY), NULLABLE)

    val family: ClickHouseTypeFamily = familyOf(baseType)

    /** Whether the column holds several values per record: an empty array is a record without any. */
    val array: Boolean
        get() = family == ClickHouseTypeFamily.STRING_ARRAY

    /** Whether the column stores instants natively; its operands and positions travel as epoch milliseconds. */
    val temporal: Boolean
        get() = family == ClickHouseTypeFamily.DATE || family == ClickHouseTypeFamily.DATE_TIME

    /**
     * The fraction digits of the instants a temporal column stores: `p` of `DateTime64(p)`, none for a `DateTime`, a
     * `Date` or a `Date32`.
     */
    val scale: Int
        get() = DATE_TIME64.matchEntire(baseType)?.groupValues?.get(1)?.toInt() ?: 0

    /**
     * Whether its field reads the column as its text: a UUID, or an Enum's label. Its field is a STRING, which compares,
     * orders and matches by characters; the native column orders a UUID by its second half and an Enum by its number,
     * and its string functions take no Enum (#6330, #6337).
     */
    val textual: Boolean
        get() = family == ClickHouseTypeFamily.ENUM || baseType == "UUID"

    /** The column as its field orders and matches it: its text for a [textual] column, else itself. */
    val compared: String
        get() = if (textual) "toString(${quoteIdentifier(name)})" else quoteIdentifier(name)

    /**
     * Whether [text] is what this column prints for one of its values: a lower-case canonical UUID, or one of an Enum's
     * labels. Equal to such an operand, the native column is equal to it as text too, and keeps its key's index
     * (`toString(col)` reads every granule); any other operand is equal to no value but as text.
     */
    fun prints(text: String): Boolean = when {
        baseType == "UUID" -> CANONICAL_UUID.matches(text)
        family == ClickHouseTypeFamily.ENUM -> text in labels
        else -> true
    }

    private val labels: Set<String> by lazy {
        ENUM_LABEL.findAll(baseType).map { it.groupValues[1].replace("\\'", "'").replace("\\\\", "\\") }.toSet()
    }

    /**
     * The digits and the fraction digits a `Decimal` column holds, from `Decimal(P, S)` or `DecimalN(S)`; null for
     * another column.
     */
    val decimal: Pair<Int, Int>?
        get() {
            DECIMAL_PS.matchEntire(baseType)?.let { return it.groupValues[1].toInt() to it.groupValues[2].toInt() }
            val sized = DECIMAL_N.matchEntire(baseType) ?: return null
            val precision = DECIMAL_PRECISION.getValue(sized.groupValues[1].toInt())
            return precision to sized.groupValues[2].toInt()
        }

    /** The most fraction digits of a column of exact numbers, none of an integer's; null for another column. */
    val exactScale: Int?
        get() = decimal?.second ?: 0.takeIf { family == ClickHouseTypeFamily.INTEGER }

    /** Whether the column is a `Decimal` of more than 38 digits, such as the Sink's flat column of an exact decimal. */
    val wideDecimal: Boolean
        get() = decimal?.let { (precision, _) -> precision > DECIMAL_PRECISION.getValue(DECIMAL128) } == true

    /**
     * [value], of this column's type, as the double nearest it, which every computed value reads. ClickHouse turns a
     * [wideDecimal] into another: it divides one rounded double by another, and 0.1 of a `Decimal(76, 38)` is
     * 0.09999999999999999. Such a one is read from its text, as the state's JSON is; with an exponent, since
     * ClickHouse's JSON functions read a whole number past 64 bits as 0.
     */
    fun double(value: String): String =
        if (wideDecimal) "JSONExtractFloat(concat(toString($value), 'e0'))" else "toFloat64($value)"

    /** The type an operand of this column is bound as: its base type, except where the text form differs. */
    val parameterType: String
        get() = when (family) {
            ClickHouseTypeFamily.STRING, ClickHouseTypeFamily.ENUM, ClickHouseTypeFamily.STRING_ARRAY -> "String"
            ClickHouseTypeFamily.DATE, ClickHouseTypeFamily.DATE_TIME -> "Int64"
            else -> baseType
        }

    override fun toString(): String = "TypedColumn($name $type)"

    private companion object {
        const val LOW_CARDINALITY = "LowCardinality("
        const val NULLABLE = "Nullable("
        const val ARRAY = "Array("
        val INTEGER_TYPES = Regex("U?Int(8|16|32|64|128|256)")

        val STRING_TYPES = setOf("String", "UUID")
        val FLOAT_TYPES = setOf("Float32", "Float64")
        val DATE_TYPES = setOf("Date", "Date32")
        val DATE_TIME64 = Regex("""DateTime64\((\d+)(,.*)?\)""")
        val CANONICAL_UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val ENUM_LABEL = Regex("""'((?:[^'\\]|\\.)*)'\s*=\s*-?\d+""")
        val DECIMAL_PS = Regex("""Decimal\((\d+),\s*(\d+)\)""")
        val DECIMAL_N = Regex("""Decimal(32|64|128|256)\((\d+)\)""")
        const val DECIMAL128 = 128
        val DECIMAL_PRECISION = mapOf(32 to 9, 64 to 18, DECIMAL128 to 38, 256 to 76)

        fun familyOf(baseType: String): ClickHouseTypeFamily = when {
            baseType in STRING_TYPES || baseType.startsWith("FixedString(") -> ClickHouseTypeFamily.STRING
            baseType.startsWith("Enum8(") || baseType.startsWith("Enum16(") -> ClickHouseTypeFamily.ENUM
            INTEGER_TYPES.matches(baseType) -> ClickHouseTypeFamily.INTEGER
            baseType in FLOAT_TYPES -> ClickHouseTypeFamily.FLOAT
            baseType.startsWith("Decimal") -> ClickHouseTypeFamily.DECIMAL
            baseType == "Bool" -> ClickHouseTypeFamily.BOOLEAN
            baseType in DATE_TYPES -> ClickHouseTypeFamily.DATE
            baseType.startsWith("DateTime") -> ClickHouseTypeFamily.DATE_TIME
            stringArray(baseType) -> ClickHouseTypeFamily.STRING_ARRAY
            else -> ClickHouseTypeFamily.UNSUPPORTED
        }

        /** `Array(String)` or `Array(FixedString(n))`, optionally of `LowCardinality`; never of `Nullable`. */
        fun stringArray(type: String): Boolean {
            if (!type.startsWith(ARRAY) || !type.endsWith(")")) return false
            val element = unwrap(unwrap(type, ARRAY), LOW_CARDINALITY)
            return element == "String" || element.startsWith("FixedString(")
        }

        fun unwrap(type: String, wrapper: String): String {
            val wrapped = type.startsWith(wrapper) && type.endsWith(")")
            return if (wrapped) type.substring(wrapper.length, type.length - 1) else type
        }
    }
}

/**
 * A table or view as `system.tables` and `system.columns` describe it: its [engine], its full engine definition
 * ([engineFull]), the underlying local table's engine when [engine] is `Distributed` and that local table is readable
 * on this node ([localEngine]), and its columns by name.
 */
internal class ClickHouseTable(
    val database: String,
    val name: String,
    val engine: String,
    columns: List<ClickHouseColumn>,
    val engineFull: String = "",
    val localEngine: String? = null,
) {
    val columns: Map<String, TypedColumn> = columns.associate { it.name to TypedColumn(it) }

    /** `database`.`name`, quoted. */
    val qualifiedName: String
        get() = "${quoteIdentifier(database)}.${quoteIdentifier(name)}"

    /**
     * Whether `FINAL` merges rows at read time: the MergeTree engines that collapse or replace rows, or a `Distributed`
     * table with a deterministic sharding key (and a merging [localEngine] whenever the local table is present on this
     * node).
     */
    val supportsFinal: Boolean
        get() = when {
            isFinalEngine(engine) -> true
            engine == DISTRIBUTED -> supportsDistributedFinal(engineFull, localEngine)
            else -> false
        }

    /** The column [name], which the compiled schema bound; a missing one means the table changed under it. */
    fun column(name: String): TypedColumn =
        columns[name] ?: throw QueryExecutionException("Column [$name] is not in table [$database.${this.name}].")

    /**
     * What a statement names a column it selects for itself: [name], or that name with leading underscores added until
     * it names no column of this table and none of the [taken] names, so it never replaces either. ClickHouse
     * resolves an alias before a column, quoted or not.
     */
    fun ownName(name: String, taken: Set<String> = emptySet()): String =
        generateSequence(name) { "_$it" }.first { it !in columns && it !in taken }

    override fun toString(): String = "ClickHouseTable($database.$name, $engine)"

    internal companion object {
        const val DISTRIBUTED: String = "Distributed"
        private val REPLICATED_PREFIXES = listOf("Replicated", "Shared")
        private val FINAL_ENGINES = setOf(
            "ReplacingMergeTree",
            "CollapsingMergeTree",
            "VersionedCollapsingMergeTree",
            "SummingMergeTree",
            "AggregatingMergeTree",
            "CoalescingMergeTree",
        )

        private fun isFinalEngine(engine: String): Boolean {
            val base = REPLICATED_PREFIXES.firstOrNull { engine.startsWith(it) && engine.length > it.length }
                ?.let { engine.removePrefix(it) }
                ?: engine
            return base in FINAL_ENGINES
        }

        private fun supportsDistributedFinal(engineFull: String, localEngine: String?): Boolean {
            if (localEngine != null && !isFinalEngine(localEngine)) return false
            val shardingKey = DistributedEngine.shardingKey(engineFull) ?: return false
            return DistributedEngine.isDeterministic(shardingKey)
        }
    }
}

/**
 * Parses `Distributed(cluster, database, table[, sharding_key[, policy_name]])` definitions from `system.tables`'s
 * `engine_full` and validates whether the sharding key is deterministic (fail-closed).
 */
internal object DistributedEngine {
    private const val ENGINE_PREFIX = "${ClickHouseTable.DISTRIBUTED}("
    private const val MIN_LOCAL_ARGS = 3
    private const val MIN_SHARDING_ARGS = 4
    private const val MAX_ARGS = 5
    private const val SHARDING_KEY_INDEX = 3

    private val NON_DETERMINISTIC_KEYWORDS = setOf(
        "null",
        "current_timestamp",
        "current_date",
        "current_user",
        "localtime",
        "localtimestamp",
    )

    private val NON_DETERMINISTIC_PREFIXES = listOf(
        "rand",
        "generate",
        "now",
        "current",
        "rownumber",
        "running",
        "dict",
        "sleep",
    )

    private val NON_DETERMINISTIC_FUNCTIONS = setOf(
        "canonicalrand",
        "fuzzbits",
        "today",
        "yesterday",
        "uptime",
        "user",
        "initialuser",
        "authenticateduser",
        "queryid",
        "initialqueryid",
        "querystarttime",
        "initialquerystarttime",
        "connectionid",
        "hostname",
        "fqdn",
        "serveruuid",
        "servertimezone",
        "shardnum",
        "shardcount",
        "transactionid",
        "transactionlatestsnapshot",
        "transactionoldestsnapshot",
        "version",
        "buildid",
        "tcpport",
        "getserverport",
        "getoskernelversion",
        "getclienthttpheader",
        "getsetting",
        "getmacro",
        "filesystemavailable",
        "filesystemfree",
        "filesystemcapacity",
        "blocknumber",
        "blocksize",
        "blockserializedsize",
        "neighbor",
        "throwif",
        "file",
        "url",
        "s3",
        "hdfs",
        "remote",
        "cluster",
        "jdbc",
        "mysql",
        "postgresql",
        "mongodb",
        "redis",
        "executable",
    )

    /**
     * The `(database, table)` referenced by a `Distributed` [engineFull] definition, resolving `currentDatabase()` to
     * [database]; null when [engineFull] is malformed or references a cluster macro/expression.
     */
    fun localTarget(database: String, engineFull: String): Pair<String, String>? {
        val args = arguments(engineFull)?.takeIf { it.size >= MIN_LOCAL_ARGS } ?: return null
        val localDb = if (args[1].equals("currentDatabase()", ignoreCase = true)) {
            database
        } else {
            unquoteLocalName(args[1]) ?: return null
        }
        val localTable = unquoteLocalName(args[2]) ?: return null
        return localDb to localTable
    }

    /** The 4th argument (sharding key) of a well-formed `Distributed(...)` definition, or null when absent/invalid. */
    fun shardingKey(engineFull: String): String? {
        val args = arguments(engineFull) ?: return null
        if (args.size !in MIN_SHARDING_ARGS..MAX_ARGS || args.any { it.isBlank() }) return null
        return args[SHARDING_KEY_INDEX]
    }

    /** Parses top-level arguments of `Distributed(...)`, respecting quotes, escapes, and nested parentheses. */
    fun arguments(engineFull: String): List<String>? {
        val trimmed = engineFull.trim()
        if (!trimmed.startsWith(ENGINE_PREFIX)) return null
        val args = mutableListOf<String>()
        val current = StringBuilder()
        var depth = 0
        var index = ENGINE_PREFIX.length
        while (index < trimmed.length) {
            val ch = trimmed[index]
            if (isQuote(ch)) {
                val end = scanQuoted(trimmed, index, current) ?: return null
                index = end + 1
                continue
            }
            when (ch) {
                '(' -> {
                    depth++
                    current.append(ch)
                }
                ')' -> {
                    if (depth == 0) {
                        val tail = trimmed.substring(index + 1)
                        if (tail.isNotEmpty() && !tail[0].isWhitespace()) return null
                        args += current.toString().trim()
                        return args
                    }
                    depth--
                    current.append(ch)
                }
                ',' -> if (depth == 0) {
                    args += current.toString().trim()
                    current.clear()
                } else {
                    current.append(ch)
                }
                else -> current.append(ch)
            }
            index++
        }
        return null
    }

    /**
     * Whether [expression] is a syntactically clean, deterministic ClickHouse sharding key expression.
     * Fails closed on bare string literals, comments/semicolons, non-deterministic keywords, and any call to a
     * non-deterministic function at any nesting depth.
     */
    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    fun isDeterministic(expression: String): Boolean {
        val expr = expression.trim()
        if (expr.isEmpty() || isSingleStringLiteral(expr)) return false
        var hasTerm = false
        var index = 0
        while (index < expr.length) {
            val ch = expr[index]
            when {
                ch == '\'' -> {
                    index = (scanQuoted(expr, index) ?: return false) + 1
                }
                ch == '`' || ch == '"' -> {
                    val end = scanQuoted(expr, index) ?: return false
                    val next = skipWhitespace(expr, end + 1)
                    if (next < expr.length && expr[next] == '(') {
                        val name = unquote(expr.substring(index, end + 1)).lowercase()
                        if (isNonDeterministicFunction(name)) return false
                    }
                    hasTerm = true
                    index = end + 1
                }
                ch == ';' || startsComment(expr, index) -> return false
                isIdentifierStart(ch) -> {
                    val end = scanIdentifier(expr, index)
                    val token = expr.substring(index, end).lowercase()
                    val next = skipWhitespace(expr, end)
                    if (next < expr.length && expr[next] == '(') {
                        if (isNonDeterministicFunction(token)) return false
                    } else if (token in NON_DETERMINISTIC_KEYWORDS) {
                        return false
                    }
                    hasTerm = true
                    index = end
                }
                ch.isDigit() -> {
                    hasTerm = true
                    index++
                }
                else -> index++
            }
        }
        return hasTerm
    }

    private fun isNonDeterministicFunction(name: String): Boolean =
        name in NON_DETERMINISTIC_FUNCTIONS || NON_DETERMINISTIC_PREFIXES.any { name.startsWith(it) }

    private fun isSingleStringLiteral(expr: String): Boolean =
        expr.startsWith('\'') && scanQuoted(expr, 0) == expr.lastIndex

    private fun startsComment(expr: String, index: Int): Boolean {
        if (index + 1 >= expr.length) return false
        val a = expr[index]
        val b = expr[index + 1]
        return (a == '-' && b == '-') || (a == '/' && b == '*') || (a == '*' && b == '/')
    }

    private fun isQuote(ch: Char): Boolean = ch == '\'' || ch == '`' || ch == '"'

    private fun isIdentifierStart(ch: Char): Boolean = ch == '_' || ch in 'a'..'z' || ch in 'A'..'Z'

    private fun isIdentifierPart(ch: Char): Boolean = isIdentifierStart(ch) || ch in '0'..'9'

    private fun scanIdentifier(text: String, start: Int): Int {
        var i = start + 1
        while (i < text.length && isIdentifierPart(text[i])) i++
        return i
    }

    private fun skipWhitespace(text: String, start: Int): Int {
        var i = start
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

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
                    out?.append(text[++i])
                }
                ch == quote && i + 1 < text.length && text[i + 1] == quote -> {
                    out?.append(text[++i])
                }
                ch == quote -> return i
            }
            i++
        }
        return null
    }

    private fun unquoteLocalName(raw: String): String? {
        val unquoted = unquote(raw.trim())
        if (unquoted.isBlank() || unquoted.any { it in MACRO_CHARS }) return null
        return unquoted
    }

    private val MACRO_CHARS = setOf('{', '}', '(', ')')

    private fun unquote(text: String): String {
        if (text.length < 2 || !isQuote(text.first()) || text.last() != text.first()) return text
        val quote = text.first()
        val inner = text.substring(1, text.length - 1)
        return inner.replace("$quote$quote", "$quote").replace("\\$quote", "$quote")
    }
}

/** Quotes an identifier that comes from the compiled schema, never from a caller. */
internal fun quoteIdentifier(identifier: String): String = ClickHouseSql.identifier(identifier)
