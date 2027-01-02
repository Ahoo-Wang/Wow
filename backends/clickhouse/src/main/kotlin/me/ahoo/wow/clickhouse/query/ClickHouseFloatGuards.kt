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
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.query.dataset.DatasetAccessSql
import me.ahoo.wow.query.dataset.DatasetFloatPlan
import me.ahoo.wow.query.dataset.SqlAccessDialect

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
        postPredicateGuards: List<Pair<String, String>> = emptyList(),
    ): String {
        val (nonFloatFilter, floatFilter) = splitFloatConjuncts(compiler, filter)
        val filterFloatCols = floatColumnsIn(compiler, floatFilter)
        if (filterFloatCols.isEmpty() && postGuards.isEmpty() && postPredicateGuards.isEmpty()) {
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
                val check = ClickHouseExecutor.nonFiniteCheck(ClickHouseSql.identifier(col.name))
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
            val check = ClickHouseExecutor.nonFiniteCheck(ClickHouseSql.identifier(col.name))
            val cond = if (postGate == null) check else "ifNull(($postGate) AND $check, 0)"
            "${ClickHouseExecutor.nonFiniteThrowIf(cond, message)} = 0"
        } + postPredicateGuards.map { (check, message) ->
            val cond = if (postGate == null) check else "ifNull(($postGate) AND ($check), 0)"
            "${ClickHouseExecutor.guardedThrowIf(cond, message)} = 0"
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
    ): List<Pair<TypedColumn, String>> = DatasetFloatPlan.groupFloatGuards(
        query,
        compiler::columnOf,
        { it.family == ClickHouseTypeFamily.FLOAT },
        TypedColumn::name,
    )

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
    ): Pair<FilterExpression, FilterExpression> = DatasetFloatPlan.splitFloatConjuncts(
        filter,
        compiler::columnOf,
        { it.family == ClickHouseTypeFamily.FLOAT },
        TypedColumn::name,
    )

    /** Distinct `FLOAT` columns whose numeric values are compared or computed by [filter]. */
    fun floatColumnsIn(compiler: ClickHouseFilterCompiler, filter: FilterExpression): List<TypedColumn> =
        DatasetFloatPlan.floatColumnsIn(
            filter,
            compiler::columnOf,
            { it.family == ClickHouseTypeFamily.FLOAT },
            TypedColumn::name,
        )

    /** Distinct `FLOAT` columns referenced by [expression]. */
    fun floatColumnsIn(compiler: ClickHouseFilterCompiler, expression: AggregationExpression): List<TypedColumn> =
        DatasetFloatPlan.floatColumnsIn(
            expression,
            compiler::columnOf,
            { it.family == ClickHouseTypeFamily.FLOAT },
            TypedColumn::name,
        )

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
            val check = ClickHouseExecutor.nonFiniteCheck(ClickHouseSql.identifier(col.name))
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
                ClickHouseExecutor.nonFiniteCheck(ClickHouseSql.identifier(col.name)),
            )
            add("${ClickHouseExecutor.nonFiniteThrowIf("countIf(${parts.joinToString(" AND ")}) > 0", message)} = 0")
        }
    }

    private fun metricFloatInputs(
        compiler: ClickHouseFilterCompiler,
        metric: AggregationMetric,
    ): List<Pair<TypedColumn, String?>> = DatasetFloatPlan.metricFloatInputs(
        metric,
        compiler::columnOf,
        { it.family == ClickHouseTypeFamily.FLOAT },
        TypedColumn::name,
    ).map { (col, requiredNotNullField) ->
        col to requiredNotNullField?.let { "isNotNull(${compiler.column(it)})" }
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
}
