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

package me.ahoo.wow.query.observe

import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.PeriodFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.RelativeTimeFilter
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.childFilters
import me.ahoo.wow.api.query.windowFunction
import me.ahoo.wow.query.aggregation.groupLimit
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.filter.predicateField
import me.ahoo.wow.query.filter.valueCount
import me.ahoo.wow.query.state.StateRead
import java.security.MessageDigest
import java.util.HexFormat

/**
 * The SHA-256 of the shape of [query], a [queryType] query as submitted: see [queryShapeOf].
 */
internal fun fingerprintOf(queryType: QueryType, query: Any): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(queryShapeOf(queryType, query).toByteArray(Charsets.UTF_8))
    return HexFormat.of().formatHex(digest)
}

/**
 * The structure of [query], walked node by node rather than serialized and redacted: operators, fields, the number of
 * values an operator was given, sort, projection, groups, metrics and the paging kind and size. Nothing the caller
 * supplied as a value is emitted (filter values and bounds, search text, day counts, offsets, time zones, date
 * patterns, constants, histogram intervals, percentiles, missing keys, page index, cursor, aliases), so two queries
 * that differ only in values have one shape. A filter node's field, value count and children come from the
 * exhaustive structural helpers ([predicateField], [valueCount], [childFilters]); every other `when` is exhaustive over
 * its sealed type, so a new node does not compile until its shape is decided.
 */
internal fun queryShapeOf(queryType: QueryType, query: Any): String = QueryShapeWriter().apply {
    token(queryType.name)
    when (queryType) {
        QueryType.SINGLE -> queryable(query as SingleQuery)
        QueryType.LIST -> {
            val list = query as ListQuery
            queryable(list)
            token("limit", list.limit ?: 0) // No limit tokenizes as 0, as it was written before.
        }
        QueryType.PAGED -> {
            val paged = query as PagedQuery
            queryable(paged)
            token("size", paged.pagination.size)
            token("total", paged.total.ordinal)
        }
        QueryType.CURSOR -> {
            val cursor = query as CursorQuery
            queryable(cursor)
            token("size", cursor.size ?: 0) // No size tokenizes as 0, as a list without a limit.
            token(if (cursor.cursor == null) "first" else "next")
        }
        QueryType.COUNT -> {
            val count = query as CountQuery
            filter(count.filter)
            token("limit", count.limit ?: 0)
        }
        QueryType.AGGREGATION -> aggregation(query as AggregationQuery)
        // A state read's shape is what it asks for: no id, version or time.
        QueryType.STATE, QueryType.TRACE -> token((query as StateRead).name)
        // A descriptor's read runs no query, and is never observed.
        QueryType.DESCRIBE -> error("A descriptor's read has no query shape.")
    }
}.toString()

private class QueryShapeWriter {
    private val shape = StringBuilder()

    fun token(name: String) {
        shape.append(name).append(' ')
    }

    fun token(name: String, count: Int) {
        shape.append(name).append('=').append(count).append(' ')
    }

    private fun field(field: QueryField<*>?) {
        token(field?.path ?: "-")
    }

    private inline fun group(name: String, body: () -> Unit) {
        shape.append(name).append('(')
        body()
        shape.append(") ")
    }

    fun queryable(query: Queryable<*>) {
        filter(query.filter)
        projection(query.projection)
        sort(query.sort) { field(it) }
    }

    private fun projection(projection: Projection) = group("projection") {
        group("include") { projection.include.forEach(::field) }
        group("exclude") { projection.exclude.forEach(::field) }
    }

    private inline fun sort(sort: List<Sort>, crossinline field: (QueryField<*>) -> Unit) = group("sort") {
        sort.forEach {
            field(it.field)
            token(it.direction.name)
        }
    }

    /**
     * A filter node: its operator, the field it tests and the number of values it was given (read from the same
     * structural helpers the budget reads), the few shape tokens only some operators carry, then its children.
     */
    fun filter(filter: FilterExpression): Unit = group(filter.operator.name) {
        filter.predicateField()?.let(::field)
        when (filter) {
            is DeletionFilter -> token(filter.deletionState.name)
            is SearchFilter -> {
                token(filter.mode.name)
                filter.fields.forEach(::field)
            }
            is EqualFilter -> token("values", filter.value.arity())
            is NotEqualFilter -> token("values", filter.value.arity())
            is ContainsFilter -> token(filter.stringComparison.name)
            is StartsWithFilter -> token(filter.stringComparison.name)
            is EndsWithFilter -> token(filter.stringComparison.name)
            // Period unit is shape; its offset, zone, BEFORE_TODAY's time, day counts and now-offsets are values.
            is PeriodFilter -> token(filter.unit.name)
            is RelativeTimeFilter -> Unit
            is ExpressionFilter -> {
                expression(filter.expression)
                token(filter.comparison.name)
            }
            else -> Unit
        }
        filter.valueCount()?.let { token("values", it) }
        filter.childFilters().forEach(::filter)
    }

    fun aggregation(query: AggregationQuery) {
        val references = buildMap {
            query.groupBy.forEachIndexed { index, group -> put(group.alias, "group#$index") }
            query.metrics.forEachIndexed { index, metric -> put(metric.alias, "metric#$index") }
        }
        val reference: (String) -> String = { references[it] ?: "?" }
        filter(query.filter)
        group("elements") {
            query.elements.forEach { element ->
                field(element.path)
                filter(element.filter)
            }
        }
        group("groupBy") { query.groupBy.forEach(::group) }
        group("metrics") { query.metrics.forEach { metric(it, reference) } }
        sort(query.sort) { token(reference(it.path)) }
        token("limit", query.groupLimit)
        query.having?.let { group("having") { having(it, reference) } }
    }

    private fun group(group: AggregationGroup) = when (group) {
        is AggregationGroup.Terms -> group("TERMS") {
            field(group.field)
            group.expression?.let(::expression)
            if (group.missingKey != null) token("missingKey")
        }
        is AggregationGroup.Histogram -> group("HISTOGRAM") {
            field(group.field)
            group.expression?.let(::expression)
        }
        is AggregationGroup.DateHistogram -> group("DATE_HISTOGRAM") {
            field(group.field)
            token(group.unit.name)
            if (group.dense) token("dense")
        }
        is AggregationGroup.DatePart -> group("DATE_PART") {
            field(group.field)
            token(group.part.name)
            if (group.dense) token("dense")
        }
    }

    private fun metric(metric: AggregationMetric, reference: (String) -> String) {
        when (metric) {
            is AggregationMetric.Count -> group("COUNT") { filter(metric.filter) }
            is AggregationMetric.Numeric -> group("NUMERIC") {
                token(metric.function.name)
                expression(metric.expression)
                filter(metric.filter)
            }
            is AggregationMetric.AnyValue -> group("ANY") {
                field(metric.field)
                filter(metric.filter)
            }
            is AggregationMetric.DistinctCount -> group("DISTINCT_COUNT") {
                expression(metric.expression)
                filter(metric.filter)
            }
            is AggregationMetric.Percentile -> group("PERCENTILE") {
                expression(metric.expression)
                filter(metric.filter)
            }
            is AggregationMetric.Derived -> group("DERIVED") { derived(metric.expression, reference) }
            is AggregationMetric.First -> group("FIRST") { edge(metric) }
            is AggregationMetric.Last -> group("LAST") { edge(metric) }
        }
    }

    private fun edge(metric: AggregationMetric.Edge) {
        field(metric.field)
        field(metric.orderBy)
        filter(metric.filter)
    }

    private fun expression(expression: AggregationExpression): Unit = when (expression) {
        is AggregationExpression.Field -> field(expression.field)
        is AggregationExpression.Constant -> token("constant")
        is AggregationExpression.Binary -> group(expression.operator.name) {
            expression(expression.left)
            expression(expression.right)
        }
        is AggregationExpression.DateDiff -> group("DATE_DIFF") {
            field(expression.from)
            field(expression.to)
            token(expression.unit.name)
        }
    }

    private fun derived(expression: DerivedExpression, reference: (String) -> String): Unit = when (expression) {
        is DerivedExpression.MetricRef -> token(reference(expression.metric))
        is DerivedExpression.Constant -> token("constant")
        is DerivedExpression.Binary -> group(expression.operator.name) {
            derived(expression.left, reference)
            derived(expression.right, reference)
        }
        is DerivedExpression.Window -> window(expression, reference)
    }

    /** A window's shape: what it reads and the groups it names; its shift and frame are values. */
    private fun window(window: DerivedExpression.Window, reference: (String) -> String) =
        group(window.windowFunction.name) {
            token(reference(window.metric))
            when (window) {
                is DerivedExpression.Total -> window.within.forEach { token(reference(it)) }
                is DerivedExpression.Running -> {
                    token(window.function.name)
                    sort(listOf(window.order)) { token(reference(it.path)) }
                    group("within") { window.within.forEach { token(reference(it)) } }
                    if (window.frame != null) token("frame")
                }
                is DerivedExpression.Previous -> {
                    token(reference(window.along))
                    window.period?.let { token(it.name) }
                }
                is DerivedExpression.Rank -> {
                    token(window.direction.name)
                    window.within.forEach { token(reference(it)) }
                }
            }
        }

    private fun having(expression: HavingExpression, reference: (String) -> String): Unit = when (expression) {
        is HavingExpression.Condition -> group(expression.operator.name) { token(reference(expression.metric)) }
        is HavingExpression.Between -> group("BETWEEN") { token(reference(expression.metric)) }
        is HavingExpression.In -> group("IN") {
            token(reference(expression.metric))
            token("values", expression.values.size)
        }
        is HavingExpression.IsNull -> group(if (expression.negated) "IS_NOT_NULL" else "IS_NULL") {
            token(reference(expression.metric))
        }
        is HavingExpression.And -> group("AND") { expression.operands.forEach { having(it, reference) } }
        is HavingExpression.Or -> group("OR") { expression.operands.forEach { having(it, reference) } }
    }

    override fun toString(): String = shape.toString().trimEnd()
}

/** How many values an EQ or NE was given: the elements of an array, otherwise one. */
private fun Any?.arity(): Int = if (this is List<*>) size else 1
