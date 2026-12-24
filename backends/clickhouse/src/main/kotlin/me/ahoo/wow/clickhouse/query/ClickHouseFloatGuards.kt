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

import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.query.dataset.DatasetAccessSql
import me.ahoo.wow.query.dataset.SqlAccessDialect
import me.ahoo.wow.query.filter.predicateField

/**
 * ClickHouse non-finite float guards (#10747): detects float columns read by filters, sorts, groups, and metrics, and
 * emits gated `throwIf` checks so stored `NaN`/`±Infinity` values fail with the named field, group, or metric before
 * any float comparison, `HAVING`, or `LIMIT` can drop or swallow them, while rows excluded by a non-float filter,
 * tenant, or access policy never trigger a refusal.
 */
internal object ClickHouseFloatGuards {
    private val EXACT_FUNCTIONS = setOf(AggregationFunction.SUM, AggregationFunction.MIN, AggregationFunction.MAX)

    /**
     * Compiles [filter] alongside [gatePrefix] row conditions (such as access restrictions), [postConditions] (such as
     * required date-group presence checks that drop rows after `WHERE` and before `GROUP BY`), and [postGuards] (such
     * as float `ORDER BY` or `GROUP BY` columns).
     */
    fun compileGuarded(
        compiler: ClickHouseFilterCompiler,
        filter: FilterExpression,
        gatePrefix: List<String> = emptyList(),
        postConditions: List<String> = emptyList(),
        postGuards: List<Pair<TypedColumn, String>> = emptyList(),
    ): String {
        val (nonFloatFilter, floatFilter) = splitFloatConjuncts(compiler, filter)
        val filterFloatCols = floatColumnsIn(compiler, floatFilter)
        if (filterFloatCols.isEmpty() && postGuards.isEmpty()) {
            return DatasetAccessSql.combineAnd(
                gatePrefix + compiler.compile(filter) + postConditions,
                SqlAccessDialect.CLICKHOUSE,
            )
        }
        val nonFloatSql = if (nonFloatFilter === MatchAllFilter) null else compiler.compile(nonFloatFilter)
        val gateTerms = gatePrefix + listOfNotNull(nonFloatSql)
        val gateSql = if (gateTerms.isEmpty()) {
            "1"
        } else {
            DatasetAccessSql.combineAnd(gateTerms, SqlAccessDialect.CLICKHOUSE)
        }
        val floatFilterSql = if (floatFilter === MatchAllFilter) null else compiler.compile(floatFilter)
        val filterClause = if (filterFloatCols.isEmpty()) {
            null
        } else {
            val guards = filterFloatCols.map { col ->
                val check = ClickHouseExecutor.nonFiniteCheck(quoteIdentifier(col.name))
                val cond = if (gateSql == "1") check else "ifNull(($gateSql) AND $check, 0)"
                ClickHouseExecutor.nonFiniteThrowIf(cond, "Query result [${col.name}] must be finite.")
            }
            // Addition forces evaluation of every throwIf (which answers 0 on finite values) alongside floatFilterSql,
            // so ClickHouse cannot push a false float predicate (such as score < 100 on NaN) ahead of the guard.
            "(${guards.joinToString(" + ")} + toUInt8(ifNull(($floatFilterSql), 0))) != 0"
        }
        val filterNames = filterFloatCols.mapTo(HashSet(), TypedColumn::name)
        val postGateTerms = buildList {
            if (gateSql != "1") add(gateSql)
            if (floatFilterSql != null) add("ifNull(($floatFilterSql), 0)")
            addAll(postConditions)
        }
        val postGate = if (postGateTerms.isEmpty()) {
            null
        } else {
            DatasetAccessSql.combineAnd(postGateTerms, SqlAccessDialect.CLICKHOUSE)
        }
        val postClauses = postGuards.filter { (col, _) -> col.name !in filterNames }.map { (col, message) ->
            val check = ClickHouseExecutor.nonFiniteCheck(quoteIdentifier(col.name))
            val cond = if (postGate == null) check else "ifNull(($postGate) AND $check, 0)"
            "${ClickHouseExecutor.nonFiniteThrowIf(cond, message)} = 0"
        }
        val combined = listOfNotNull(gateSql.takeUnless { it == "1" }, filterClause) + postConditions + postClauses
        return DatasetAccessSql.combineAnd(combined, SqlAccessDialect.CLICKHOUSE)
    }

    /** Presence predicates for date groups (`DateHistogram`, `DatePart`), dropping null-date rows before grouping. */
    fun datePresenceConditions(query: AggregationQuery, compiler: ClickHouseFilterCompiler): List<String> =
        query.groupBy.mapNotNull { group ->
            when (group) {
                is AggregationGroup.DateHistogram -> "isNotNull(${compiler.column(group.field)})"
                is AggregationGroup.DatePart -> "isNotNull(${compiler.column(group.field)})"
                is AggregationGroup.Terms, is AggregationGroup.Histogram -> null
            }
        }.distinct()

    /**
     * Stored float columns read by `Terms` and `Histogram` groups, checked in the inner `WHERE` before bucketing so
     * stored `NaN`/`±Infinity` is refused with the group's alias while finite values whose histogram bucket overflows
     * still collapse to `NULL` (#9423, #10747).
     */
    fun groupGuards(
        query: AggregationQuery,
        compiler: ClickHouseFilterCompiler,
    ): List<Pair<TypedColumn, String>> = buildList {
        query.groupBy.forEach { group ->
            val message = "Aggregation group [${group.alias}] must be finite."
            val cols = when (group) {
                is AggregationGroup.Terms -> group.expression?.let { floatColumnsIn(compiler, it) }
                    ?: listOfNotNull(
                        group.field?.let(compiler::columnOf)?.takeIf { it.family == ClickHouseTypeFamily.FLOAT },
                    )
                is AggregationGroup.Histogram -> group.expression?.let { floatColumnsIn(compiler, it) }
                    ?: listOfNotNull(
                        group.field?.let(compiler::columnOf)?.takeIf { it.family == ClickHouseTypeFamily.FLOAT },
                    )
                is AggregationGroup.DateHistogram, is AggregationGroup.DatePart -> emptyList()
            }
            cols.forEach { add(it to message) }
        }
    }

    /**
     * Per-metric inner `HAVING` guards, evaluated on every group BEFORE outer `HAVING` and `LIMIT`:
     * - stored non-finite float columns compared by `metric.filter` (gated by its non-float conjuncts);
     * - stored non-finite float columns read by the metric's expression, field, or `orderBy` (under `metric.filter`);
     * - floating-point metric results that left the double range (such as `SUM(1e308, 1e308)`).
     */
    fun metricHavingGuards(
        query: AggregationQuery,
        metricNames: List<String>,
        compiler: ClickHouseFilterCompiler,
    ): List<String> = buildList {
        query.metrics.forEachIndexed { index, metric ->
            if (metric is AggregationMetric.Derived) return@forEachIndexed
            val message = "Aggregation metric [${metric.alias}] must be finite."
            addMetricFilterGuards(compiler, metric, message)
            addMetricInputGuards(compiler, metric, message)
            if (isFloatingOutput(compiler, metric)) {
                val check = ClickHouseExecutor.nonFiniteCheck(metricNames[index])
                add("${ClickHouseExecutor.nonFiniteThrowIf(check, message)} = 0")
            }
        }
    }

    /** Splits top-level `AND` conjuncts into non-float-reading conjuncts (the row gate) and float-reading conjuncts. */
    fun splitFloatConjuncts(
        compiler: ClickHouseFilterCompiler,
        filter: FilterExpression,
    ): Pair<FilterExpression, FilterExpression> {
        val conjuncts = ArrayList<FilterExpression>()
        flattenAnd(filter, conjuncts)
        val (floatSide, nonFloatSide) = conjuncts.partition { floatColumnsIn(compiler, it).isNotEmpty() }
        return combineAnd(nonFloatSide) to combineAnd(floatSide)
    }

    /** Distinct `FLOAT` columns whose numeric values are compared or computed by [filter]. */
    fun floatColumnsIn(compiler: ClickHouseFilterCompiler, filter: FilterExpression): List<TypedColumn> {
        val found = LinkedHashMap<String, TypedColumn>()
        collectFloatColumns(compiler, filter, found)
        return found.values.toList()
    }

    /** Distinct `FLOAT` columns referenced by [expression]. */
    fun floatColumnsIn(compiler: ClickHouseFilterCompiler, expression: AggregationExpression): List<TypedColumn> {
        val found = LinkedHashMap<String, TypedColumn>()
        collectFloatColumns(compiler, expression, found)
        return found.values.toList()
    }

    private fun MutableList<String>.addMetricFilterGuards(
        compiler: ClickHouseFilterCompiler,
        metric: AggregationMetric,
        message: String,
    ) {
        if (metric.filter === MatchAllFilter) return
        val (nonFloat, floatSide) = splitFloatConjuncts(compiler, metric.filter)
        val filterFloatCols = floatColumnsIn(compiler, floatSide)
        if (filterFloatCols.isEmpty()) return
        val nonFloatSql = if (nonFloat === MatchAllFilter) null else compiler.compile(nonFloat)
        filterFloatCols.forEach { col ->
            val check = ClickHouseExecutor.nonFiniteCheck(quoteIdentifier(col.name))
            val cond = if (nonFloatSql == null) check else "ifNull(($nonFloatSql) AND $check, 0)"
            add("${ClickHouseExecutor.nonFiniteThrowIf("countIf($cond) > 0", message)} = 0")
        }
    }

    private fun MutableList<String>.addMetricInputGuards(
        compiler: ClickHouseFilterCompiler,
        metric: AggregationMetric,
        message: String,
    ) {
        val inputs = metricFloatInputs(compiler, metric)
        if (inputs.isEmpty()) return
        val filterGate = metric.filter.takeUnless { it === MatchAllFilter }?.let {
            "ifNull((${compiler.compile(it)}), 0)"
        }
        inputs.forEach { (col, extraGuard) ->
            val parts = listOfNotNull(
                filterGate,
                extraGuard,
                ClickHouseExecutor.nonFiniteCheck(quoteIdentifier(col.name)),
            )
            add("${ClickHouseExecutor.nonFiniteThrowIf("countIf(${parts.joinToString(" AND ")}) > 0", message)} = 0")
        }
    }

    private fun metricFloatInputs(
        compiler: ClickHouseFilterCompiler,
        metric: AggregationMetric,
    ): List<Pair<TypedColumn, String?>> = when (metric) {
        is AggregationMetric.Numeric -> floatColumnsIn(compiler, metric.expression).map { it to null }
        is AggregationMetric.DistinctCount -> floatColumnsIn(compiler, metric.expression).map { it to null }
        is AggregationMetric.Percentile -> floatColumnsIn(compiler, metric.expression).map { it to null }
        is AggregationMetric.Any -> listOfNotNull(
            compiler.columnOf(metric.field).takeIf { it.family == ClickHouseTypeFamily.FLOAT }?.let { it to null },
        )
        is AggregationMetric.Edge -> buildList {
            val orderBy = checkNotNull(metric.orderBy) { "Admission names every FIRST / LAST orderBy." }
            val orderCol = compiler.columnOf(orderBy)
            val valueCol = compiler.columnOf(metric.field)
            if (orderCol.family == ClickHouseTypeFamily.FLOAT) {
                add(orderCol to "isNotNull(${compiler.column(metric.field)})")
            }
            if (valueCol.family == ClickHouseTypeFamily.FLOAT) {
                add(valueCol to "isNotNull(${compiler.column(orderBy)})")
            }
        }
        is AggregationMetric.Count, is AggregationMetric.Derived -> emptyList()
    }

    private fun isFloatingOutput(compiler: ClickHouseFilterCompiler, metric: AggregationMetric): Boolean =
        when (metric) {
            is AggregationMetric.Numeric -> metric.expression.let {
                it !is AggregationExpression.Field ||
                    compiler.columnOf(it.field).family == ClickHouseTypeFamily.FLOAT ||
                    metric.function !in EXACT_FUNCTIONS
            }
            is AggregationMetric.Percentile -> true
            else -> false
        }

    private fun collectFloatColumns(
        compiler: ClickHouseFilterCompiler,
        filter: FilterExpression,
        target: MutableMap<String, TypedColumn>,
    ) {
        when (filter) {
            is AndFilter -> filter.operands.forEach { collectFloatColumns(compiler, it, target) }
            is OrFilter -> filter.operands.forEach { collectFloatColumns(compiler, it, target) }
            is NorFilter -> filter.operands.forEach { collectFloatColumns(compiler, it, target) }
            is ExpressionFilter -> collectFloatColumns(compiler, filter.expression, target)
            is EqualFilter, is NotEqualFilter, is InFilter, is NotInFilter,
            is GreaterThanFilter, is GreaterThanOrEqualFilter, is LessThanFilter, is LessThanOrEqualFilter,
            is BetweenFilter,
            -> {
                val col = compiler.columnOf(checkNotNull(filter.predicateField()))
                if (col.family == ClickHouseTypeFamily.FLOAT) target.putIfAbsent(col.name, col)
            }
            else -> Unit
        }
    }

    private fun collectFloatColumns(
        compiler: ClickHouseFilterCompiler,
        expression: AggregationExpression,
        target: MutableMap<String, TypedColumn>,
    ) {
        when (expression) {
            is AggregationExpression.Field -> {
                val col = compiler.columnOf(expression.field)
                if (col.family == ClickHouseTypeFamily.FLOAT) target.putIfAbsent(col.name, col)
            }
            is AggregationExpression.Binary -> {
                collectFloatColumns(compiler, expression.left, target)
                collectFloatColumns(compiler, expression.right, target)
            }
            is AggregationExpression.Constant, is AggregationExpression.DateDiff -> Unit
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
