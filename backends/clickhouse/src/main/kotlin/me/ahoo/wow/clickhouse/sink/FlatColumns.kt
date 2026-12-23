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
import me.ahoo.wow.manifest.SchemaProperties
import me.ahoo.wow.manifest.SchemaProperty
import java.math.BigDecimal

/**
 * A flat column of the state: its [name], its ClickHouse [type] as `system.columns` reads it, the [expression] it is
 * computed by on `_state` ([ComputedColumn]), the state's [property] it is read from, and whether the state marks that
 * property write-only ([writeOnly]): no read answers it.
 */
@InternalWowApi
data class FlatColumn(
    val name: String,
    val type: String,
    val expression: String,
    val property: String = name,
    val writeOnly: Boolean = false,
) {
    /** Whether a number of the property may be one the column does not hold ([holds]): the Manifest bounds the others. */
    internal val bounded: Boolean get() = FlatColumns.DECIMAL in type || FlatColumns.BIG_INTEGER in type

    /**
     * Whether the column holds [number] with its every digit. ClickHouse does not say when it does not: it cuts what
     * is past a decimal's scale, wraps an integer around, and reads a decimal of too many whole digits as 0 or `NULL`.
     */
    internal fun holds(number: BigDecimal): Boolean {
        val exact = number.stripTrailingZeros()
        val whole = exact.precision().toLong() - exact.scale()
        return when {
            FlatColumns.DECIMAL in type ->
                whole <= FlatColumns.DECIMAL_PRECISION - FlatColumns.DECIMAL_SCALE && exact.scale() <= FlatColumns.DECIMAL_SCALE
            // Its text is an integer's, or ClickHouse reads it as 0; its digits first, as an exponent may name millions.
            FlatColumns.BIG_INTEGER in type ->
                number.scale() <= 0 && whole <= FlatColumns.BIG_INTEGER_DIGITS &&
                    number.toBigInteger().bitLength() <= FlatColumns.BIG_INTEGER_BITS
            else -> true
        }
    }
}

/**
 * A number of the state's [property] its flat [column][FlatColumn] does not hold: the cause of the refusal of its
 * commit, by which the reason the aggregate parks with names the property (`ClickHouseFailureDescriber`).
 */
internal class FlatColumnOverflowException(column: FlatColumn) :
    ArithmeticException("The state's ${column.property} does not fit the column ${column.name} ${column.type}.") {
    val property: String = column.property
}

/**
 * The flat columns of the state, computed on `<ctx>__<agg>__state` and selected by `<ctx>__<agg>__state_flat`: one per
 * top-level scalar property of the state schema, a JSON Schema of the Manifest's `$defs`, in the schema's order. A
 * column follows its property alone:
 *
 * **Its type** is the property's, however the schema spells it ([SchemaProperties]): in place, by a `$ref`, by a
 * nullable one, or in a part of the state (an unwrapped member's). An object, an array, a value of several types and a
 * union, its alternatives of one type or not, are left out: `state` holds them.
 *
 * | Schema | Column | Read from |
 * | --- | --- | --- |
 * | `string` (an enum too) | `String` | `JSONExtractString(state, …)` |
 * | `integer` of `format` `int32` or `int64` | `Int64` | `JSONExtract(state, …, 'Int64')` |
 * | other `integer` (`bigint`) | `Int256` | `toInt256OrZero(state_numbers[…])` |
 * | `number` of `format` `decimal` | `Decimal(76, 38)` | `toDecimal256OrZero(state_numbers[…], 38)` |
 * | other `number` (a double) | `Float64` | `JSONExtract(state, …, 'Float64')` |
 * | `boolean` | `Bool` | `JSONExtract(state, …, 'Bool')` |
 *
 * A type that admits `null` makes the column `Nullable`; in any other, a property the state's JSON leaves out reads as
 * the type's empty value.
 *
 * An exact number's column follows its `format` alone, never the scale it is shown with (`x-wow-decimal`,
 * `x-wow-money`), and is read from the record's `state_numbers`, the exact text of each top-level number: ClickHouse's
 * JSON functions parse numbers as `Float64` (27 digits become `1.23e26`). The Sink writes no number its column does not
 * hold ([FlatColumn.holds]), so its 0 is a 0, or a property left out.
 *
 * **Its name** is the property's, with the prefix `state_` exactly when the name is Wow's ([isWows]) or would be without
 * the `state_` it starts with: `version` is `state_version`, `state_version` is `state_state_version`, and `state_note`
 * keeps its name. No other property and no access attribute of the aggregate changes it, so adding one renames no
 * column, and two properties never share a name.
 */
internal object FlatColumns {
    /** The widest `Decimal`, half of its digits fraction digits: a quotient of `MathContext.DECIMAL128` fits. */
    const val DECIMAL_PRECISION: Int = 76
    const val DECIMAL_SCALE: Int = 38
    const val DECIMAL: String = "Decimal($DECIMAL_PRECISION, $DECIMAL_SCALE)"

    /** The widest signed integer: its bits but the sign's, and the most digits they write. */
    const val BIG_INTEGER: String = "Int256"
    const val BIG_INTEGER_BITS: Int = 255
    const val BIG_INTEGER_DIGITS: Int = 77
    private const val PREFIX = "state_"
    private const val FORMAT = "format"

    /** The `format` of the integers a `Long` holds. */
    private val LONG_FORMATS = setOf("int32", "int64")

    /** What every column Wow adds to `_state` from now on starts with, so that none takes a property's name. */
    private const val WOW_PREFIX = "wow_"

    /** The columns `_state` has besides the access columns and the flat ones. */
    private val STATE_COLUMNS: Set<String> =
        ClickHouseSinkSchema.STATE_COLUMNS.mapTo(HashSet()) { it.name } + ReplacingOrder.NAME

    /** The flat columns of the state [schema] describes, its references into [defs]. */
    fun of(schema: Map<String, Any?>?, defs: Map<String, Any?>): List<FlatColumn> =
        schema?.let { SchemaProperties.of(it, defs) }.orEmpty().mapNotNull(::columnOf)

    /** The name of the column of [property]. */
    private fun nameOf(property: String): String {
        val bare = generateSequence(property) { name -> name.removePrefix(PREFIX).takeIf { it != name } }
        return if (bare.any(::isWows)) PREFIX + property else property
    }

    /** Whether [name] is one `_state` has of its own or may have: a column's, an access attribute's, a later one's. */
    private fun isWows(name: String): Boolean =
        name in STATE_COLUMNS || name.startsWith(AccessColumns.PREFIX) || name.startsWith(WOW_PREFIX)

    private fun columnOf(property: SchemaProperty): FlatColumn? {
        val key = ClickHouseSql.literal(property.name)
        val nullable = property.nullable
        val (base, expression) = when (property.scalar) {
            "number" -> if (property[FORMAT] == "decimal") {
                DECIMAL to "toDecimal256${absent(nullable)}(state_numbers[$key], $DECIMAL_SCALE)"
            } else {
                extracted(key, "Float64", nullable)
            }

            "string" -> if (nullable) extracted(key, "String", true) else "String" to "JSONExtractString(state, $key)"
            "integer" -> if (property[FORMAT] in LONG_FORMATS) {
                extracted(key, "Int64", nullable)
            } else {
                BIG_INTEGER to "toInt256${absent(nullable)}(state_numbers[$key])"
            }

            "boolean" -> extracted(key, "Bool", nullable)
            else -> return null
        }
        return FlatColumn(
            nameOf(property.name),
            nullableOf(base, nullable),
            expression,
            property.name,
            property.writeOnly,
        )
    }

    /** The end of a parsing function's name: what it reads of a property the state's JSON leaves out. */
    private fun absent(nullable: Boolean): String = if (nullable) "OrNull" else "OrZero"

    private fun extracted(key: String, type: String, nullable: Boolean): Pair<String, String> =
        type to "JSONExtract(state, $key, '${nullableOf(type, nullable)}')"

    private fun nullableOf(type: String, nullable: Boolean): String = if (nullable) "Nullable($type)" else type
}
