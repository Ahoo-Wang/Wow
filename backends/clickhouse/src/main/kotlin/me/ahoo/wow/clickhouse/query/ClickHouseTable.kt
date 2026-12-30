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

import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.DistributedFinal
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
        get() = if (textual) "toString(${ClickHouseSql.identifier(name)})" else ClickHouseSql.identifier(name)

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
     * The fraction digits of a `Decimal` of 19 to 38 digits, whose sum is taken in a `Decimal256`; null for another
     * column. ClickHouse sums every `Decimal` of up to 38 digits in 128 bits and wraps past them without an error: two
     * values of a `Decimal(38, 2)` may reach there. One of up to 18 digits needs more than 10^20 rows to, and a
     * [wideDecimal] sums in 256 bits already.
     */
    val widenedScale: Int?
        get() = decimal?.takeIf { (precision, _) ->
            precision > DECIMAL_PRECISION.getValue(DECIMAL64) && precision <= DECIMAL_PRECISION.getValue(DECIMAL128)
        }?.second

    /**
     * [value], of this column's type, as the double nearest it, which every computed value reads: a [wideDecimal]'s by
     * [decimal256Double], another's as ClickHouse converts it.
     */
    fun double(value: String): String = if (wideDecimal) decimal256Double(value) else "toFloat64($value)"

    /**
     * [value], of this column's type, with `-0.0` normalized to `+0.0` for float columns without widening `Float32`;
     * non-float columns stay untouched (#11281).
     */
    fun canonicalFloat(value: String): String = when {
        family != ClickHouseTypeFamily.FLOAT -> value
        baseType == "Float32" -> "if($value = 0, toFloat32(0), $value)"
        else -> canonicalFloat64(value)
    }

    /** The type an operand of this column is bound as: its base type, except where the text form differs. */
    val parameterType: String
        get() = when (family) {
            ClickHouseTypeFamily.STRING, ClickHouseTypeFamily.ENUM, ClickHouseTypeFamily.STRING_ARRAY -> "String"
            ClickHouseTypeFamily.DATE, ClickHouseTypeFamily.DATE_TIME -> "Int64"
            else -> baseType
        }

    override fun toString(): String = "TypedColumn($name $type)"

    companion object {
        /** Normalizes IEEE-754 `-0.0` to `+0.0` on a `Float64` / `Nullable(Float64)` expression (#11281). */
        fun canonicalFloat64(expression: String): String = "($expression + toFloat64(0))"

        /**
         * A `Decimal256` [value] as the double nearest it. ClickHouse turns it into another: it divides one rounded double
         * by another, and 0.1 of a `Decimal(76, 38)` is 0.09999999999999999. So it is read from its text, as the state's
         * JSON is; with an exponent, since ClickHouse's JSON functions read a whole number past 64 bits as 0.
         */
        fun decimal256Double(value: String): String = "JSONExtractFloat(concat(toString($value), 'e0'))"

        private const val LOW_CARDINALITY = "LowCardinality("
        private const val NULLABLE = "Nullable("
        private const val ARRAY = "Array("
        private val INTEGER_TYPES = Regex("U?Int(8|16|32|64|128|256)")

        private val STRING_TYPES = setOf("String", "UUID")
        private val FLOAT_TYPES = setOf("Float32", "Float64")
        private val DATE_TYPES = setOf("Date", "Date32")
        private val DATE_TIME64 = Regex("""DateTime64\((\d+)(,.*)?\)""")
        private val CANONICAL_UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val ENUM_LABEL = Regex("""'((?:[^'\\]|\\.)*)'\s*=\s*-?\d+""")
        private val DECIMAL_PS = Regex("""Decimal\((\d+),\s*(\d+)\)""")
        private val DECIMAL_N = Regex("""Decimal(32|64|128|256)\((\d+)\)""")
        private const val DECIMAL64 = 64
        private const val DECIMAL128 = 128
        private val DECIMAL_PRECISION = mapOf(32 to 9, DECIMAL64 to 18, DECIMAL128 to 38, 256 to 76)

        private fun familyOf(baseType: String): ClickHouseTypeFamily = when {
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
        private fun stringArray(type: String): Boolean {
            if (!type.startsWith(ARRAY) || !type.endsWith(")")) return false
            val element = unwrap(unwrap(type, ARRAY), LOW_CARDINALITY)
            return element == "String" || element.startsWith("FixedString(")
        }

        private fun unwrap(type: String, wrapper: String): String {
            val wrapped = type.startsWith(wrapper) && type.endsWith(")")
            return if (wrapped) type.substring(wrapper.length, type.length - 1) else type
        }
    }
}

/**
 * A table or view as `system.tables` and `system.columns` describe it: its [engine], its full engine definition
 * ([engineFull]), the underlying local table's engine and sorting key when [engine] is `Distributed` and that local
 * table is readable on this node ([localEngine], [localSortingKey]), and its columns by name.
 */
internal class ClickHouseTable(
    val database: String,
    val name: String,
    val engine: String,
    columns: List<ClickHouseColumn>,
    val engineFull: String = "",
    val localEngine: String? = null,
    val localSortingKey: String? = null,
    /** Concrete `(database, table)` local target of a `Distributed` table when confirmed [me.ahoo.wow.clickhouse.ObjectLookup.Absent]. */
    val absentLocalTarget: Pair<String, String>? = null,
) {
    val columns: Map<String, TypedColumn> = columns.associate { it.name to TypedColumn(it) }

    /** `database`.`name`, quoted. */
    val qualifiedName: String
        get() = ClickHouseSql.qualified(database, name)

    /** Classification of how this table is read with respect to `FINAL` under [DistributedFinal]. */
    val finalVerdict: DistributedFinal.Verdict
        get() = DistributedFinal.evaluate(engine, engineFull, localEngine, localSortingKey)

    /**
     * Whether `FINAL` merges rows at read time: a merging `MergeTree` engine, or a `Distributed` table whose local
     * engine merges and whose sharding key names columns of the local sorting key only.
     */
    val supportsFinal: Boolean
        get() = finalVerdict == DistributedFinal.Verdict.Final

    /** Why this table cannot be read safely with `FINAL`, or null when [finalVerdict] is [DistributedFinal.Verdict.Final]. */
    fun finalProblem(): String? = when (val verdict = finalVerdict) {
        DistributedFinal.Verdict.Final -> null
        DistributedFinal.Verdict.Direct -> if (engine == DistributedFinal.DISTRIBUTED) {
            "Distributed table [$name] targets non-merging local engine [$localEngine]"
        } else {
            "table [$name] has engine [$engine]"
        }

        is DistributedFinal.Verdict.Unsupported -> "table [$name] ${verdict.reason}"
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
}
