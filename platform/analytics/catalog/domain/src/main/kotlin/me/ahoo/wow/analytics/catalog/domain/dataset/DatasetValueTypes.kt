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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind

/** What the ClickHouse types of a definition's sources say of the values its expressions read. */
internal object DatasetValueTypes {
    /** What a type may stand in: a state of one in an aggregating table (`SimpleAggregateFunction(f, T)`), a null. */
    private const val STATE = "^(?:SimpleAggregateFunction\\(\\w+, ?)?"

    /** The types a null can stand in, a state of an aggregating table's by its `T`. */
    private val NULLABLE = Regex("$STATE(?:LowCardinality\\()?(?:Nullable\\(|Dynamic|Variant\\()")
    private val JSON = Regex("^(Nullable\\()?(JSON|Object\\()")

    /** The text types: `String` and `FixedString`, maybe `Nullable` or `LowCardinality`. */
    private val TEXT = Regex("^(LowCardinality\\()?(Nullable\\()?(String|FixedString\\(\\d+\\))\\)*$")

    /** A `Decimal` of 39 to 76 digits, as a Wow table's of a `BigDecimal` is, and its fraction digits. */
    private val WIDE_DECIMAL = Regex("$STATE(?:Nullable\\()?Decimal\\((?:39|[4-7]\\d), ?(\\d+)\\)")

    /** An integer of more than 64 bits, as a Wow table's of a `BigInteger` is. */
    private val WIDE_INTEGER = Regex("$STATE(?:Nullable\\()?(U?Int(?:128|256))\\b")
    private val NUMBER = Regex("$STATE(?:Nullable\\()?(?:U?Int|Float|Decimal)")

    /** The most digits of a whole literal a decimal takes as one of its own type. */
    private const val LITERAL_DIGITS = 18

    /** The type of [column] of the source [alias], a rollup's source by the rollup's alias. */
    fun of(alias: String, column: String, dataset: BoundDataset): String =
        dataset.sources.first { it.alias == alias }.state.columns.first { it.name == column }.type

    /** Whether a value inside [type] is read by its subcolumn, not out of JSON text. */
    fun isJson(type: String): Boolean = JSON.containsMatchIn(type)

    /** Whether [expression] is text already: a column of a text type, or a value read out of JSON text. */
    fun isText(expression: DatasetExpression, dataset: BoundDataset): Boolean {
        val ref = expression as? DatasetExpression.Ref ?: return false
        if (ref.alias in dataset.unnestsByAlias) return true
        val rollup = dataset.rollupsByAlias[ref.alias]
        val read = if (rollup == null) ref else rollup.keyByName(ref.column)?.ref ?: return false
        val type = of(ref.alias, read.column, dataset)
        return if (read.path.isEmpty()) TEXT.matches(type) else !isJson(type)
    }

    /**
     * Whether [ref] may be null: any value of a source or a rollup a left join brings in (`join_use_nulls`), a column of
     * a type a null can stand in, a value inside a `JSON` column, a rollup's key or metric that reads one of these.
     */
    fun isNullable(ref: DatasetExpression.Ref, dataset: BoundDataset): Boolean {
        val unnest = dataset.unnestsByAlias[ref.alias]
        val source = unnest?.rootSourceAlias ?: ref.alias
        if (dataset.joins.any { it.kind == DatasetJoinKind.LEFT && it.source.alias == source }) return true
        if (unnest != null) return false
        val rollup = dataset.rollupsByAlias[ref.alias]
        val read = if (rollup == null) ref else rollup.nullFrom(ref.column) ?: return false
        val type = of(ref.alias, read.column, dataset)
        return NULLABLE.containsMatchIn(type) || read.path.isNotEmpty() && isJson(type)
    }

    /**
     * The fraction digits of [expression] when it is a decimal of more than 38 digits: a source's column, a rollup's
     * key, total or edge of one, or a call that gives one of its arguments ([DatasetExpression.Call.choices]), each
     * such a decimal, a whole number or null. Null for any other value.
     */
    fun wideScale(expression: DatasetExpression, dataset: BoundDataset): Int? = when (expression) {
        is DatasetExpression.Ref -> columnType(expression, dataset)?.let(::scaleOf)
        is DatasetExpression.Call -> expression.choices.filterNot(::isWhole).map { wideScale(it, dataset) }
            // ClickHouse has no common type of decimals of two scales, nor of one and a double.
            .distinct().singleOrNull()
        else -> null
    }

    /** The columns of [dataset] that are a number wider than a double or 64 bits, each with the type that holds it. */
    fun wideColumns(dataset: BoundDataset): Map<String, String> = dataset.columns.mapNotNull { column ->
        val decimal = wideScale(column.expression, dataset)?.let(::widest)
        val type = decimal ?: (column.expression as? DatasetExpression.Ref)?.let { columnType(it, dataset) }?.let(::wide)
        type?.let { column.name to it }
    }.toMap()

    /**
     * Whether a view that gives a column as the type [given], when that is a number's, casts a number of the type
     * [held] to it ([wideColumns]). ClickHouse gives the sum of a `Decimal(40, 2)` as a `Decimal(76, 2)`, which holds
     * the same digits in the same bits.
     */
    fun casts(given: String, held: String): Boolean = NUMBER.containsMatchIn(given) && wide(given) != held

    /** The type that holds what [type] does when it is a number's of more than 64 bits; null for any other. */
    private fun wide(type: String): String? =
        scaleOf(type)?.let(::widest) ?: WIDE_INTEGER.find(type)?.groupValues?.get(1)

    private fun widest(scale: Int): String = "Decimal(76, $scale)"

    private fun scaleOf(type: String): Int? = WIDE_DECIMAL.find(type)?.groupValues?.get(1)?.toInt()

    /** The type of the column [ref] takes whole, a rollup's by the source's it reads; null for a value inside one. */
    private fun columnType(ref: DatasetExpression.Ref, dataset: BoundDataset): String? {
        if (ref.alias in dataset.unnestsByAlias) return null
        val rollup = dataset.rollupsByAlias[ref.alias]
        val read = if (rollup == null) ref else rollup.nullFrom(ref.column) ?: return null
        return if (read.path.isEmpty()) of(ref.alias, read.column, dataset) else null
    }

    /** Whether [expression] is a literal a decimal of any scale takes as one of its own type: null, or a whole number. */
    private fun isWhole(expression: DatasetExpression): Boolean = when (expression) {
        is DatasetExpression.Literal ->
            expression.isNull ||
                expression.kind == DatasetExpression.Literal.Kind.NUMBER &&
                expression.text.length <= LITERAL_DIGITS && expression.text.all(Char::isDigit)
        is DatasetExpression.Unary -> expression.operand is DatasetExpression.Literal && isWhole(expression.operand)
        else -> false
    }
}
