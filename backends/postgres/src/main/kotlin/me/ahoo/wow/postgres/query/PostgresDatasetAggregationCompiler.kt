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

package me.ahoo.wow.postgres.query

import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.exactHavingOperand
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryExecutionException
import java.math.BigDecimal

/**
 * Compiles an admitted dataset [AggregationQuery] into parameterized PostgreSQL SQL over a flat table or view.
 *
 * Emits columns `g0`, `g1`, ... for groups and `m0`, `m1`, ... for metrics, keeping all user aliases out of the SQL
 * text. Plain-field `SUM`/`AVG`/`MIN`/`MAX` over `INTEGER`/`DECIMAL` columns compute in exact `numeric` (34-digit
 * scale on `AVG`); `FLOAT` columns, `STDDEV`, `VARIANCE`, `PERCENTILE`, and derived/computed expressions compute in
 * `float8`; `ANY`/`FIRST`/`LAST` break ties by the dataset's identity and order text metrics by `COLLATE "C"`.
 */
internal class PostgresDatasetAggregationCompiler(
    private val dataset: QueryDataset,
    private val table: PostgresDatasetTable,
) {
    @Suppress("LongMethod")
    fun compile(admitted: AdmittedQuery<AggregationQuery>, window: GroupWindow): SqlStatement {
        val query = admitted.query
        val parameters = SqlParameters()
        val effectiveTable = PostgresDatasetAccessPlan.effectiveTable(dataset, table)
        val filters = PostgresDatasetFilterCompiler(admitted, effectiveTable, parameters, tableAlias = "t")
        val columns = HashMap<String, String>()
        query.groupBy.forEachIndexed { index, group -> columns[group.alias] = PostgresAggregationCompiler.group(index) }
        query.metrics.forEachIndexed { index, metric -> columns[metric.alias] = PostgresAggregationCompiler.metric(index) }

        val derived = query.metrics.mapIndexedNotNull { index, metric ->
            (metric as? AggregationMetric.Derived)?.let {
                derived(parameters, query, columns, it.expression, hashSetOf(metric.alias)) +
                    " AS " + PostgresAggregationCompiler.metric(index)
            }
        }

        val present = ArrayList<String>()
        val select = ArrayList<String>()
        query.groupBy.forEachIndexed { index, group ->
            select += group(parameters, filters, group, present) + " AS " + PostgresAggregationCompiler.group(index)
        }
        query.metrics.forEachIndexed { index, metric ->
            if (metric !is AggregationMetric.Derived) {
                select += metric(parameters, filters, metric) + " AS " + PostgresAggregationCompiler.metric(index)
            }
        }

        // Compile FROM/WHERE access plan after SELECT/derived so SQL parameters match exact left-to-right SQL order.
        val plan = PostgresDatasetAccessPlan.of(dataset, admitted, table, parameters, query.filter, tableAlias = "t")
        val where = ArrayList<String>()
        where += plan.where
        present.forEach { where += "$it IS NOT NULL" }

        var sql = "SELECT " + select.joinToString(", ") +
            " FROM ${plan.fromSource} WHERE " + where.joinToString(" AND ")
        if (query.groupBy.isNotEmpty()) sql += " GROUP BY " + (1..query.groupBy.size).joinToString(", ")
        if (derived.isNotEmpty()) sql = "SELECT a.*, " + derived.joinToString(", ") + " FROM ($sql) AS a"

        val outer = StringBuilder("SELECT * FROM (").append(sql).append(") AS h")
        query.having?.let { outer.append(" WHERE ").append(having(parameters, columns, it)) }
        val order = order(filters, admitted, columns)
        if (order.isNotEmpty()) outer.append(" ORDER BY ").append(order.joinToString(", "))
        if (window is GroupWindow.First) {
            outer.append(" LIMIT ").append(parameters.bind(SqlParameter.Int8(window.limit.toLong())))
        }
        return parameters.statement(outer.toString())
    }

    private fun order(
        filters: PostgresDatasetFilterCompiler,
        admitted: AdmittedQuery<AggregationQuery>,
        columns: Map<String, String>,
    ): List<String> {
        val metrics = admitted.query.metrics.associateBy { it.alias }
        val groups = admitted.query.groupBy.associateBy { it.alias }
        return admitted.query.effectiveSort().map { sort ->
            val column = "h." + columns.getValue(sort.field.path)
            val isTextMetric = when (val metric = metrics[sort.field.path]) {
                is AggregationMetric.Any -> filters.columnOf(metric.field).family == PostgresDatasetTypeFamily.STRING
                is AggregationMetric.Edge -> filters.columnOf(metric.field).family == PostgresDatasetTypeFamily.STRING
                else -> false
            }
            val isTextGroup = (groups[sort.field.path] as? AggregationGroup.Terms)?.let { group ->
                group.expression == null && group.field?.let { filters.columnOf(it).family == PostgresDatasetTypeFamily.STRING } == true
            } == true
            val ordered = if (isTextMetric || isTextGroup) "($column COLLATE \"C\")" else column
            PostgresSnapshotSqlCompiler.direction(ordered, sort.direction)
        }
    }

    private fun group(
        parameters: SqlParameters,
        filters: PostgresDatasetFilterCompiler,
        group: AggregationGroup,
        present: MutableList<String>,
    ): String = when (group) {
        is AggregationGroup.Terms -> {
            val expression = group.expression
            if (expression != null) {
                filters.computed(expression)
            } else {
                val column = filters.columnOf(
                    checkNotNull(group.field) { "A group without an expression reads a field." }
                )
                val value = filters.compared(column)
                group.missingKey?.let { "coalesce($value, ${parameters.bind(SqlParameter.Text(it))})" } ?: value
            }
        }
        is AggregationGroup.Histogram -> {
            val expression = group.expression
            if (expression != null) {
                val value = filters.computed(expression)
                fun interval() = "${parameters.bind(SqlParameter.Float8(group.interval))}::float8"
                "(floor($value / ${interval()}) * ${interval()})"
            } else {
                val column = filters.columnOf(
                    checkNotNull(group.field) { "A histogram without an expression reads a field." }
                )
                if (column.family == PostgresDatasetTypeFamily.FLOAT) {
                    val value = "(${filters.raw(column)})::float8"
                    fun interval() = "${parameters.bind(SqlParameter.Float8(group.interval))}::float8"
                    "(floor($value / ${interval()}) * ${interval()})"
                } else {
                    val value = "(${filters.raw(column)})::numeric"
                    fun step() = parameters.bind(SqlParameter.Numeric(BigDecimal.valueOf(group.interval)))
                    "($value - mod(mod($value, ${step()}) + ${step()}, ${step()}))"
                }
            }
        }
        is AggregationGroup.DateHistogram -> {
            val instant = filters.instant(group.field).also(present::add)
            val tz = group.effectiveTimeZone()
            val unit = PostgresAggregationCompiler.unit(group.unit)
            val start = if (PostgresAggregationCompiler.region(tz)) {
                val z = { PostgresAggregationCompiler.zone(parameters, tz) }
                // date_trunc(unit, ts, tz) keeps ts's current offset on a partial-unit fall-back (e.g. Lord Howe's
                // 30-min shift or pre-1970 LMT shifts), landing mid-unit; when its local wall clock differs from the
                // truncated local unit start, resolve that local start in tz instead.
                "(CASE WHEN (date_trunc('$unit', $instant, ${z()}) AT TIME ZONE ${z()}) = " +
                    "date_trunc('$unit', $instant AT TIME ZONE ${z()}) " +
                    "THEN date_trunc('$unit', $instant, ${z()}) " +
                    "ELSE (date_trunc('$unit', $instant AT TIME ZONE ${z()}) AT TIME ZONE ${z()}) END)"
            } else {
                "(date_trunc('$unit', $instant AT TIME ZONE ${PostgresAggregationCompiler.zone(parameters, tz)}) " +
                    "AT TIME ZONE ${PostgresAggregationCompiler.zone(parameters, tz)})"
            }
            "(extract(epoch from $start) * 1000)::bigint"
        }
        is AggregationGroup.DatePart -> {
            val instant = filters.instant(group.field).also(present::add)
            "extract(${PostgresAggregationCompiler.part(group.part)} from " +
                "($instant AT TIME ZONE ${PostgresAggregationCompiler.zone(parameters, group.effectiveTimeZone())}))::integer"
        }
    }

    private fun metric(
        parameters: SqlParameters,
        filters: PostgresDatasetFilterCompiler,
        metric: AggregationMetric,
    ): String = when (metric) {
        is AggregationMetric.Count -> "count(*)" + filterClause(filters, metric.filter)
        is AggregationMetric.Numeric -> when (metric.function) {
            AggregationFunction.AVG -> average(filters, metric)
            AggregationFunction.VARIANCE,
            AggregationFunction.STDDEV,
            -> "${PostgresAggregationCompiler.function(metric.function)}(${filters.computed(metric.expression)})" +
                filterClause(filters, metric.filter)
            else -> "${PostgresAggregationCompiler.function(metric.function)}(${filters.numeric(metric.expression)})" +
                filterClause(filters, metric.filter)
        }
        is AggregationMetric.DistinctCount -> {
            val expression = metric.expression
            val value = if (expression is AggregationExpression.Field) {
                filters.compared(filters.columnOf(expression.field))
            } else {
                filters.computed(expression)
            }
            "count(DISTINCT $value)" + filterClause(filters, metric.filter)
        }
        is AggregationMetric.Percentile -> {
            val fraction = parameters.bind(SqlParameter.Numeric(BigDecimal.valueOf(metric.percentile / PERCENT)))
            "percentile_disc($fraction::float8) WITHIN GROUP (ORDER BY ${filters.computed(metric.expression)})" +
                filterClause(filters, metric.filter)
        }
        is AggregationMetric.Any -> {
            val col = filters.columnOf(metric.field)
            val expr = filters.compared(col)
            val orderClause = tieOrder(filters, direction = "")
            "(array_agg($expr$orderClause) FILTER (WHERE ${filters.raw(
                col
            )} IS NOT NULL${andClause(filters, metric.filter)}))[1]"
        }
        is AggregationMetric.Edge -> {
            val col = filters.columnOf(metric.field)
            val orderCol = filters.columnOf(
                checkNotNull(metric.orderBy) { "Admission names every FIRST / LAST orderBy." }
            )
            val direction = if (metric is AggregationMetric.First) "ASC" else "DESC"
            val tie = tieColumns(filters).joinToString("") { ", $it $direction" }
            "(array_agg(${filters.compared(col)} ORDER BY ${filters.compared(orderCol)} $direction$tie) " +
                "FILTER (WHERE ${filters.raw(orderCol)} IS NOT NULL AND ${filters.raw(col)} IS NOT NULL" +
                "${andClause(filters, metric.filter)}))[1]"
        }
        is AggregationMetric.Derived -> throw QueryExecutionException("A derived metric is not a column of the groups.")
    }

    private fun average(filters: PostgresDatasetFilterCompiler, metric: AggregationMetric.Numeric): String {
        val expr = metric.expression
        if (expr !is AggregationExpression.Field || filters.columnOf(expr.field).family == PostgresDatasetTypeFamily.FLOAT) {
            return "avg(${filters.computed(expr)})${filterClause(filters, metric.filter)}"
        }
        val value = filters.numeric(expr)
        val sumFilter = filterClause(filters, metric.filter)
        val countFilter = filterClause(filters, metric.filter)
        return "trim_scale(sum($value)$sumFilter / NULLIF(count($value)$countFilter * $DECIMAL128_UNIT, 0))"
    }

    private fun tieColumns(filters: PostgresDatasetFilterCompiler): List<String> =
        listOfNotNull(dataset.identity?.let { filters.compared(table.column(it.path)) })

    private fun tieOrder(filters: PostgresDatasetFilterCompiler, direction: String): String {
        val cols = tieColumns(filters)
        return if (cols.isEmpty()) "" else " ORDER BY " + cols.joinToString(", ") { "$it$direction" }
    }

    private fun filterClause(filters: PostgresDatasetFilterCompiler, filter: FilterExpression): String =
        if (filter === MatchAllFilter) "" else " FILTER (WHERE ${filters.compile(filter)})"

    private fun andClause(filters: PostgresDatasetFilterCompiler, filter: FilterExpression): String =
        if (filter === MatchAllFilter) "" else " AND ${filters.compile(filter)}"

    private fun derived(
        parameters: SqlParameters,
        query: AggregationQuery,
        columns: Map<String, String>,
        expression: DerivedExpression,
        visiting: MutableSet<String>,
    ): String = when (expression) {
        is DerivedExpression.MetricRef -> {
            val named = query.metrics.firstOrNull { it.alias == expression.metric }
            if (named is AggregationMetric.Derived) {
                requireExecution(visiting.add(named.alias)) { "Derived metric [${named.alias}] names itself." }
                derived(parameters, query, columns, named.expression, visiting).also { visiting.remove(named.alias) }
            } else {
                "(a." + columns.getValue(expression.metric) + ")::float8"
            }
        }
        is DerivedExpression.Constant -> "${parameters.bind(SqlParameter.Float8(expression.value))}::float8"
        is DerivedExpression.Binary -> {
            val left = derived(parameters, query, columns, expression.left, visiting)
            val right = derived(parameters, query, columns, expression.right, visiting)
            when (expression.operator) {
                AggregationExpressionOperator.ADD -> "($left + $right)"
                AggregationExpressionOperator.SUBTRACT -> "($left - $right)"
                AggregationExpressionOperator.MULTIPLY -> "($left * $right)"
                AggregationExpressionOperator.DIVIDE -> "($left / NULLIF($right, 0))"
            }
        }
        is DerivedExpression.Window -> throw QueryExecutionException("Windows are computed by the core.")
    }

    private fun having(parameters: SqlParameters, columns: Map<String, String>, having: HavingExpression): String =
        when (having) {
            is HavingExpression.And -> having.operands.joinToString(
                " AND ",
                "(",
                ")"
            ) { having(parameters, columns, it) }
            is HavingExpression.Or -> having.operands.joinToString(" OR ", "(", ")") { having(parameters, columns, it) }
            is HavingExpression.IsNull -> "h.${columns.getValue(having.metric)} IS " +
                if (having.negated) "NOT NULL" else "NULL"
            is HavingExpression.Condition -> "h.${columns.getValue(having.metric)} " +
                PostgresFilterCompiler.comparison(having.operator) + " " +
                parameters.bind(SqlParameter.Numeric(having.value.exactHavingOperand()))
            is HavingExpression.Between -> "(h.${columns.getValue(having.metric)} >= " +
                "${parameters.bind(SqlParameter.Numeric(having.lower.exactHavingOperand()))} AND " +
                "h.${columns.getValue(having.metric)} <= " +
                "${parameters.bind(SqlParameter.Numeric(having.upper.exactHavingOperand()))})"
            is HavingExpression.In -> "h.${columns.getValue(having.metric)} = ANY(" +
                parameters.bind(SqlParameter.Array("numeric", having.values.map(BigDecimal::exactHavingOperand))) + ")"
        }

    private companion object {
        const val PERCENT = 100.0
        const val DECIMAL128_UNIT = "1.0000000000000000000000000000000000"
    }
}
