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

package me.ahoo.wow.query.dataset

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsEmptyStringFilter
import me.ahoo.wow.api.query.IsNotEmptyStringFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RelativeTimeFilter
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.toBigDecimalOrNull
import me.ahoo.wow.query.schema.QueryViolation

/**
 * Pure dataset query planning helpers shared across SQL dataset backends (PostgreSQL and ClickHouse):
 * - float-column dependency analysis and top-level `AND` float/non-float conjunct splitting;
 * - IEEE-754 single-precision (`Float32`) operand coercion with range and underflow refusal;
 * - offset pagination window bound validation.
 */
@InternalWowApi
object DatasetFloatPlan {
    private const val PAGINATION = "pagination"

    /**
     * Validates that [window]'s `offset + limit` does not exceed [maxOffsetWindow], throwing
     * [QueryViolation.SizeOutOfRange] without overflowing `Long`.
     */
    fun requireOffsetWindow(window: PageWindow.Offset, maxOffsetWindow: Int?) {
        val max = maxOffsetWindow?.toLong() ?: return
        val limit = window.limit.toLong()
        if (window.offset > max - limit) {
            val end = if (window.offset <= Long.MAX_VALUE - limit) window.offset + limit else Long.MAX_VALUE
            throw QueryViolation.SizeOutOfRange("Storage", "page window", end, null, max, PAGINATION).rejection()
        }
    }

    /**
     * Coerces [operand] to the finite IEEE-754 32-bit float nearest it. Refuses any non-finite value, value outside
     * `Float`'s finite range, or non-zero value that rounds to `0f` as [QueryViolation.StorageUnsupported].
     */
    fun coerceFloat32(operand: Any, field: QueryField<*>): Float {
        val exact = toBigDecimalOrNull(operand) ?: (operand as? String)?.toBigDecimalOrNull()
        val nearest = exact?.toFloat()?.takeIf {
            it.isFinite() && (exact.signum() == 0 || it != 0f)
        } ?: throw QueryViolation.StorageUnsupported("a numeric operand beyond the column's range", field).rejection()
        return nearest
    }

    /** Splits top-level `AND` conjuncts of [filter] into `(nonFloatGate, guardedConjuncts)`. */
    fun <C : Any> splitFloatConjuncts(
        filter: FilterExpression,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        columnName: (C) -> String,
    ): Pair<FilterExpression, FilterExpression> =
        splitFloatConjuncts(filter, columnOf, isFloat, { false }, columnName)

    /** Splits top-level `AND` conjuncts of [filter] into `(nonFloatGate, guardedConjuncts)`. */
    fun <C : Any> splitFloatConjuncts(
        filter: FilterExpression,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        holdsInfiniteTimes: (C) -> Boolean,
        columnName: (C) -> String,
    ): Pair<FilterExpression, FilterExpression> {
        val conjuncts = ArrayList<FilterExpression>()
        flattenAnd(filter, conjuncts)
        val (floatSide, nonFloatSide) = conjuncts.partition {
            floatColumnsIn(it, columnOf, isFloat, holdsInfiniteTimes, columnName).isNotEmpty()
        }
        return combineAnd(nonFloatSide) to combineAnd(floatSide)
    }

    /** Distinct float columns whose numeric values are compared or computed by [filter], in encounter order. */
    fun <C : Any> floatColumnsIn(
        filter: FilterExpression,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        columnName: (C) -> String,
    ): List<C> = floatColumnsIn(filter, columnOf, isFloat, { false }, columnName)

    /** Distinct float or computed-temporal columns guarded in [filter], in encounter order. */
    fun <C : Any> floatColumnsIn(
        filter: FilterExpression,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        holdsInfiniteTimes: (C) -> Boolean,
        columnName: (C) -> String,
    ): List<C> {
        val found = LinkedHashMap<String, C>()
        collectFilter(filter, columnOf, isFloat, columnName, holdsInfiniteTimes, found)
        return found.values.toList()
    }

    /** Distinct float columns referenced by [expression], in encounter order. */
    fun <C : Any> floatColumnsIn(
        expression: AggregationExpression,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        columnName: (C) -> String,
    ): List<C> = floatColumnsIn(expression, columnOf, isFloat, { false }, columnName)

    /** Distinct float or computed-temporal columns referenced by [expression], in encounter order. */
    fun <C : Any> floatColumnsIn(
        expression: AggregationExpression,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        holdsInfiniteTimes: (C) -> Boolean,
        columnName: (C) -> String,
    ): List<C> {
        val found = LinkedHashMap<String, C>()
        collectExpression(expression, columnOf, isFloat, columnName, holdsInfiniteTimes, found)
        return found.values.toList()
    }

    /** Distinct float columns read by [sort], paired with their non-finite refusal messages. */
    fun <C : Any> sortFloatGuards(
        sort: List<Sort>,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        columnName: (C) -> String,
    ): List<Pair<C, String>> = sort.map { columnOf(it.field) }
        .filter(isFloat)
        .distinctBy(columnName)
        .map { it to "Query result [${columnName(it)}] must be finite." }

    /** Float columns read by groups of [query], paired with their group refusal messages. */
    fun <C : Any> groupFloatGuards(
        query: AggregationQuery,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        columnName: (C) -> String,
    ): List<Pair<C, String>> = groupFloatGuards(query, columnOf, isFloat, { false }, columnName)

    /** Float or computed-temporal columns read by groups of [query], paired with their group refusal messages. */
    fun <C : Any> groupFloatGuards(
        query: AggregationQuery,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        holdsInfiniteTimes: (C) -> Boolean,
        columnName: (C) -> String,
    ): List<Pair<C, String>> = buildList {
        query.groupBy.forEach { group ->
            val message = "Aggregation group [${group.alias}] must be finite."
            val cols = when (group) {
                is AggregationGroup.Terms -> group.expression?.let {
                    floatColumnsIn(it, columnOf, isFloat, holdsInfiniteTimes, columnName)
                } ?: listOfNotNull(group.field?.let(columnOf)?.takeIf(isFloat))
                is AggregationGroup.Histogram -> group.expression?.let {
                    floatColumnsIn(it, columnOf, isFloat, holdsInfiniteTimes, columnName)
                } ?: listOfNotNull(group.field?.let(columnOf)?.takeIf(isFloat))
                is AggregationGroup.DateHistogram -> listOfNotNull(columnOf(group.field).takeIf(holdsInfiniteTimes))
                is AggregationGroup.DatePart -> listOfNotNull(columnOf(group.field).takeIf(holdsInfiniteTimes))
            }
            cols.forEach { add(it to message) }
        }
    }

    /** Float columns read by [metric]'s input expression, field, or `FIRST`/`LAST` order key. */
    fun <C : Any> metricFloatInputs(
        metric: AggregationMetric,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        columnName: (C) -> String,
    ): List<Pair<C, QueryField<*>?>> = metricFloatInputs(metric, columnOf, isFloat, { false }, columnName)

    /**
     * Float or computed-temporal columns read by [metric]'s input expression, field, or `FIRST`/`LAST` order key,
     * paired with the optional sibling field that must be non-null for the edge metric to read that column.
     */
    fun <C : Any> metricFloatInputs(
        metric: AggregationMetric,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        holdsInfiniteTimes: (C) -> Boolean,
        columnName: (C) -> String,
    ): List<Pair<C, QueryField<*>?>> = when (metric) {
        is AggregationMetric.Numeric ->
            floatColumnsIn(metric.expression, columnOf, isFloat, holdsInfiniteTimes, columnName).map { it to null }
        is AggregationMetric.DistinctCount ->
            floatColumnsIn(metric.expression, columnOf, isFloat, holdsInfiniteTimes, columnName).map { it to null }
        is AggregationMetric.Percentile ->
            floatColumnsIn(metric.expression, columnOf, isFloat, holdsInfiniteTimes, columnName).map { it to null }
        is AggregationMetric.Any -> listOfNotNull(
            columnOf(metric.field).takeIf(isFloat)?.let { it to null },
        )
        is AggregationMetric.Edge -> buildList {
            val orderBy = checkNotNull(metric.orderBy) { "Admission names every FIRST / LAST orderBy." }
            val orderCol = columnOf(orderBy)
            val valueCol = columnOf(metric.field)
            if (isFloat(orderCol)) add(orderCol to metric.field)
            if (isFloat(valueCol)) add(valueCol to orderBy)
        }
        is AggregationMetric.Count, is AggregationMetric.Derived -> emptyList()
    }

    @Suppress("LongParameterList")
    private fun <C : Any> collectFilter(
        filter: FilterExpression,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        columnName: (C) -> String,
        holdsInfiniteTimes: (C) -> Boolean,
        target: MutableMap<String, C>,
    ) {
        when (filter) {
            is AndFilter -> filter.operands.forEach {
                collectFilter(it, columnOf, isFloat, columnName, holdsInfiniteTimes, target)
            }
            is OrFilter -> filter.operands.forEach {
                collectFilter(it, columnOf, isFloat, columnName, holdsInfiniteTimes, target)
            }
            is NorFilter -> filter.operands.forEach {
                collectFilter(it, columnOf, isFloat, columnName, holdsInfiniteTimes, target)
            }
            is ExpressionFilter ->
                collectExpression(filter.expression, columnOf, isFloat, columnName, holdsInfiniteTimes, target)
            is EqualFilter, is NotEqualFilter, is InFilter, is NotInFilter,
            is GreaterThanFilter, is GreaterThanOrEqualFilter, is LessThanFilter, is LessThanOrEqualFilter,
            is BetweenFilter,
            -> {
                val col = columnOf(filter.field)
                if (isFloat(col)) target.putIfAbsent(columnName(col), col)
            }
            MatchAllFilter, MatchNoneFilter,
            is IdFilter, is IdsFilter, is AggregateIdFilter, is AggregateIdsFilter,
            is TenantIdFilter, is OwnerIdFilter, is SpaceIdFilter, is DeletionFilter,
            is SearchFilter,
            is ContainsFilter, is StartsWithFilter, is EndsWithFilter,
            is ContainsAllFilter, is ElementMatchFilter,
            is IsEmptyFilter, is IsEmptyStringFilter, is IsNotEmptyStringFilter,
            is IsNullFilter, is IsNotNullFilter, is ExistsFilter, is NotExistsFilter,
            is RelativeTimeFilter,
            -> Unit
        }
    }

    @Suppress("LongParameterList")
    private fun <C : Any> collectExpression(
        expression: AggregationExpression,
        columnOf: (QueryField<*>) -> C,
        isFloat: (C) -> Boolean,
        columnName: (C) -> String,
        holdsInfiniteTimes: (C) -> Boolean,
        target: MutableMap<String, C>,
    ) {
        when (expression) {
            is AggregationExpression.Field -> {
                val col = columnOf(expression.field)
                if (isFloat(col)) target.putIfAbsent(columnName(col), col)
            }
            is AggregationExpression.Binary -> {
                collectExpression(expression.left, columnOf, isFloat, columnName, holdsInfiniteTimes, target)
                collectExpression(expression.right, columnOf, isFloat, columnName, holdsInfiniteTimes, target)
            }
            is AggregationExpression.DateDiff -> {
                listOf(expression.from, expression.to).forEach { field ->
                    val col = columnOf(field)
                    if (holdsInfiniteTimes(col)) target.putIfAbsent(columnName(col), col)
                }
            }
            is AggregationExpression.Constant -> Unit
        }
    }

    private fun flattenAnd(filter: FilterExpression, target: MutableList<FilterExpression>) {
        when (filter) {
            MatchAllFilter -> Unit
            is AndFilter -> filter.operands.forEach { flattenAnd(it, target) }
            else -> target += filter
        }
    }

    private fun combineAnd(operands: List<FilterExpression>): FilterExpression = when (operands.size) {
        0 -> MatchAllFilter
        1 -> operands.single()
        else -> AndFilter(operands)
    }
}
