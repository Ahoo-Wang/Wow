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
import java.util.Currency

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
)

/**
 * The flat columns of the state, computed on `<ctx>__<agg>__state` and selected by `<ctx>__<agg>__state_flat`: one per
 * top-level scalar property of the state schema, a JSON Schema of the Manifest's `$defs`, in the schema's order. A
 * column follows its property alone:
 *
 * **Its type** is the property's, however the schema spells it ([SchemaProperties]): in place, by a `$ref`, by a
 * nullable one, or in a part of the state (an unwrapped member's). An object, an array, a value of several types and a
 * union, its alternatives of one type or not, are left out: nested expansion is deferred.
 *
 * | Schema | Column | Read from |
 * | --- | --- | --- |
 * | `string` (an enum too) | `String` | `JSONExtractString(state, …)` |
 * | `integer` | `Int64` | `JSONExtract(state, …, 'Int64')` |
 * | `number` with `x-wow-decimal` or `x-wow-money` | `Decimal(38, scale)` | `toDecimal128OrZero(state_numbers[…], scale)` |
 * | other `number` | `Float64` | `JSONExtract(state, …, 'Float64')` |
 * | `boolean` | `Bool` | `JSONExtract(state, …, 'Bool')` |
 *
 * A type that admits `null` makes the column `Nullable`; in any other, a property the state's JSON leaves out reads as
 * the type's empty value. A decimal's scale is the keyword's `scale`, else the currency's default digits for a money,
 * else [DEFAULT_SCALE].
 *
 * Decimals are read from the record's `state_numbers`, the exact text of each top-level number:
 * ClickHouse's JSON functions parse numbers as `Float64` (`12.30` becomes `12.3`, 27 digits become `1.23e26`).
 *
 * **Its name** is the property's, with the prefix `state_` exactly when the name is Wow's ([isWows]) or would be without
 * the `state_` it starts with: `version` is `state_version`, `state_version` is `state_state_version`, and `state_note`
 * keeps its name. No other property and no access attribute of the aggregate changes it, so adding one renames no
 * column, and two properties never share a name.
 */
internal object FlatColumns {
    /** The scale of a decimal that declares none and whose currency, if it is a money, is another field. */
    const val DEFAULT_SCALE: Int = 18
    private const val DECIMAL_PRECISION = 38
    private const val PREFIX = "state_"
    private const val DECIMAL = "x-wow-decimal"
    private const val MONEY = "x-wow-money"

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
            "number" -> scaleOf(property)?.let { scale -> decimalOf(key, scale, nullable) }
                ?: extracted(key, "Float64", nullable)

            "string" -> if (nullable) extracted(key, "String", true) else "String" to "JSONExtractString(state, $key)"
            "integer" -> extracted(key, "Int64", nullable)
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

    private fun decimalOf(key: String, scale: Int, nullable: Boolean): Pair<String, String> {
        val function = if (nullable) "toDecimal128OrNull" else "toDecimal128OrZero"
        return "Decimal($DECIMAL_PRECISION, $scale)" to "$function(state_numbers[$key], $scale)"
    }

    private fun extracted(key: String, type: String, nullable: Boolean): Pair<String, String> =
        type to "JSONExtract(state, $key, '${nullableOf(type, nullable)}')"

    private fun nullableOf(type: String, nullable: Boolean): String = if (nullable) "Nullable($type)" else type

    /** The scale of the decimal or the money [property] is, as the first of its schemas that says either says it. */
    private fun scaleOf(property: SchemaProperty): Int? {
        val semantic = property.saying(DECIMAL, MONEY) ?: return null
        (semantic[DECIMAL] as? Map<*, *>)?.let { decimal ->
            return (decimal["scale"] as? Number)?.toInt() ?: DEFAULT_SCALE
        }
        val money = semantic[MONEY] as? Map<*, *> ?: return null
        (money["scale"] as? Number)?.let { return it.toInt() }
        val currency = money["currency"] as? String ?: return DEFAULT_SCALE
        return Currency.getInstance(currency).defaultFractionDigits.takeIf { it >= 0 } ?: DEFAULT_SCALE
    }
}
