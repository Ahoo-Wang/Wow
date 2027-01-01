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

import me.ahoo.wow.api.query.AggregationDateUnit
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
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.postgres.query.PostgresAggregationCompiler.Companion.function
import me.ahoo.wow.postgres.query.PostgresAggregationCompiler.Companion.group
import me.ahoo.wow.postgres.query.PostgresAggregationCompiler.Companion.metric
import me.ahoo.wow.postgres.query.PostgresAggregationCompiler.Companion.part
import me.ahoo.wow.postgres.query.PostgresAggregationCompiler.Companion.region
import me.ahoo.wow.postgres.query.PostgresAggregationCompiler.Companion.unit
import me.ahoo.wow.postgres.query.PostgresAggregationCompiler.Companion.zone
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.exactHavingOperand
import me.ahoo.wow.query.error.QueryExecutionException
import java.math.BigDecimal

/**
 * Storage-specific hooks plugged into [PostgresAggregationSql] for snapshot JSONB tables ([PostgresAggregationCompiler])
 * and flat typed dataset tables/views ([PostgresDatasetAggregationCompiler]).
 */
internal interface PostgresAggregationTarget {
    fun prepareFrom() {}

    fun fromAndWhere(present: List<String>): Pair<String, String>

    fun filterSql(filter: FilterExpression): String

    fun computed(expression: AggregationExpression): String

    fun numeric(expression: AggregationExpression): String

    fun termsFieldValue(field: QueryField<*>): String

    fun histogramFieldBucket(field: QueryField<*>, interval: Double, parameters: SqlParameters): String

    /**
     * Returns the `timestamptz` instant SQL expression for [field] and appends the non-null guard expression to
     * [present].
     */
    fun dateInstant(field: QueryField<*>, present: MutableList<String>): String

    fun isFloatField(field: QueryField<*>): Boolean = false

    fun distinctFieldValue(field: QueryField<*>): String

    fun anyMetric(metric: AggregationMetric.Any, andClause: String): String

    fun edgeMetric(metric: AggregationMetric.Edge, andClause: String): String

    fun orderColumn(
        column: String,
        sort: Sort,
        metrics: Map<String, AggregationMetric>,
        groups: Map<String, AggregationGroup>,
    ): String

    /** Whether [query] needs materialized inner `HAVING` guards evaluated before outer `HAVING` and `LIMIT`. */
    fun needsMaterializedGuards(query: AggregationQuery): Boolean = false

    /** Inner `HAVING` predicates evaluated on every group when [needsMaterializedGuards] is true. */
    fun havingGuards(query: AggregationQuery): List<String> = emptyList()
}

/**
 * Shared three-layer PostgreSQL aggregation SQL compiler used by both [PostgresAggregationCompiler] and
 * [PostgresDatasetAggregationCompiler].
 *
 * Parameter binding follows exact left-to-right SQL order:
 * - plain form: layer-2 derived metrics, layer-1 SELECT (groups and base metrics), FROM/WHERE, outer HAVING, LIMIT;
 * - materialized-guard form (`WITH _agg AS MATERIALIZED`): layer-1 SELECT, FROM/WHERE, inner HAVING guards, outer
 *   derived metrics, outer HAVING, LIMIT.
 */
internal object PostgresAggregationSql {
    private const val PERCENT_SCALE = 2

    /**
     * The largest IEEE-754 `double` not exceeding the exact decimal `percentile / 100`: PostgreSQL's
     * `percentile_disc` computes `ceil(fraction * n)` in `float8`, so a fraction rounded up (such as `7.0 / 100.0`,
     * `55.0 / 100.0`, or `99.9 / 100.0`) overshoots exact integer ranks by 1; rounding down to the nearest `float8`
     * `<= exact` aligns `percentile_disc` with the reference `BigDecimal` ceiling rule.
     */
    internal fun percentileFraction(percentile: Double): Double {
        val exact = BigDecimal.valueOf(percentile).movePointLeft(PERCENT_SCALE)
        var fraction = exact.toDouble()
        if (fraction > 0.0 && BigDecimal(fraction) > exact) {
            fraction = Math.nextDown(fraction)
        }
        return fraction
    }

    fun compile(
        query: AggregationQuery,
        window: GroupWindow,
        parameters: SqlParameters,
        target: PostgresAggregationTarget,
    ): SqlStatement {
        val columns = HashMap<String, String>()
        query.groupBy.forEachIndexed { index, group -> columns[group.alias] = group(index) }
        query.metrics.forEachIndexed { index, metric -> columns[metric.alias] = metric(index) }

        val materialized = target.needsMaterializedGuards(query)
        val derived = if (materialized) emptyList() else compileDerivedMetrics(parameters, query, columns)

        target.prepareFrom()

        val present = ArrayList<String>()
        val select = ArrayList<String>()
        query.groupBy.forEachIndexed { index, group ->
            select += compileGroup(parameters, target, group, present) + " AS " + group(index)
        }
        query.metrics.forEachIndexed { index, metric ->
            if (metric !is AggregationMetric.Derived) {
                select += compileMetric(parameters, target, metric) + " AS " + metric(index)
            }
        }
        // An ungrouped query with only derived metrics (e.g. Derived(Constant(7))) must still execute an aggregate
        // inner query so PostgreSQL always returns exactly one summary row rather than one row per input record.
        if (select.isEmpty()) {
            select += "count(*) AS _c"
        }

        val (fromClause, whereClause) = target.fromAndWhere(present)
        var inner = "SELECT " + select.joinToString(", ") + " FROM " + fromClause + " WHERE " + whereClause
        if (query.groupBy.isNotEmpty()) inner += " GROUP BY " + (1..query.groupBy.size).joinToString(", ")
        if (materialized) {
            val guards = target.havingGuards(query)
            if (guards.isNotEmpty()) inner += " HAVING " + guards.joinToString(" AND ")
            val materializedDerived = compileDerivedMetrics(parameters, query, columns)
            val source = if (materializedDerived.isEmpty()) {
                "_agg"
            } else {
                "(SELECT a.*, " + materializedDerived.joinToString(", ") + " FROM _agg AS a)"
            }
            return finishOuter(
                StringBuilder("WITH _agg AS MATERIALIZED (").append(inner).append(") SELECT * FROM ")
                    .append(source).append(" AS h"),
                query,
                window,
                parameters,
                target,
                columns,
            )
        }
        if (derived.isNotEmpty()) inner = "SELECT a.*, " + derived.joinToString(", ") + " FROM ($inner) AS a"
        return finishOuter(
            StringBuilder("SELECT * FROM (").append(inner).append(") AS h"),
            query,
            window,
            parameters,
            target,
            columns,
        )
    }

    private fun compileDerivedMetrics(
        parameters: SqlParameters,
        query: AggregationQuery,
        columns: Map<String, String>,
    ): List<String> = query.metrics.mapIndexedNotNull { index, metric ->
        (metric as? AggregationMetric.Derived)?.let {
            compileDerived(parameters, query, columns, it.expression, hashSetOf(metric.alias)) +
                " AS " + metric(index)
        }
    }

    private fun finishOuter(
        outer: StringBuilder,
        query: AggregationQuery,
        window: GroupWindow,
        parameters: SqlParameters,
        target: PostgresAggregationTarget,
        columns: Map<String, String>,
    ): SqlStatement {
        query.having?.let { outer.append(" WHERE ").append(compileHaving(parameters, columns, it)) }
        val order = compileOrder(target, query, columns)
        if (order.isNotEmpty()) outer.append(" ORDER BY ").append(order.joinToString(", "))
        if (window is GroupWindow.First) {
            outer.append(" LIMIT ").append(parameters.bind(SqlParameter.Int8(window.limit.toLong())))
        }
        return parameters.statement(outer.toString())
    }

    fun floatHistogramBucket(value: String, interval: Double, parameters: SqlParameters): String {
        // Each `?` binds its own value: the interval is bound twice.
        fun boundInterval() = "${parameters.bind(SqlParameter.Float8(interval))}::float8"
        return "(floor($value / ${boundInterval()}) * ${boundInterval()})"
    }

    fun numericHistogramBucket(value: String, interval: Double, parameters: SqlParameters): String {
        // The value less its floored remainder: `mod` is exact, where `floor(value / step)` rounds the quotient to a
        // scale first. Each `?` binds its own value: the step is bound three times.
        fun step() = parameters.bind(SqlParameter.Numeric(BigDecimal.valueOf(interval)))
        return "($value - mod(mod($value, ${step()}) + ${step()}, ${step()}))"
    }

    private fun compileOrder(
        target: PostgresAggregationTarget,
        query: AggregationQuery,
        columns: Map<String, String>,
    ): List<String> {
        val metrics = query.metrics.associateBy { it.alias }
        val groups = query.groupBy.associateBy { it.alias }
        return query.effectiveSort().map { sort ->
            val column = "h." + columns.getValue(sort.field.path)
            PostgresSnapshotSqlCompiler.direction(target.orderColumn(column, sort, metrics, groups), sort.direction)
        }
    }

    private fun compileGroup(
        parameters: SqlParameters,
        target: PostgresAggregationTarget,
        group: AggregationGroup,
        present: MutableList<String>,
    ): String = when (group) {
        is AggregationGroup.Terms -> {
            val expression = group.expression
            if (expression != null) {
                target.computed(expression)
            } else {
                val field = checkNotNull(group.field) { "A group without an expression reads a field." }
                val value = target.termsFieldValue(field)
                group.missingKey?.let { "coalesce($value, ${parameters.bind(SqlParameter.Text(it))})" } ?: value
            }
        }
        is AggregationGroup.Histogram -> {
            val expression = group.expression
            if (expression != null) {
                floatHistogramBucket(target.computed(expression), group.interval, parameters)
            } else {
                val field = checkNotNull(group.field) { "A group without an expression reads a field." }
                target.histogramFieldBucket(field, group.interval, parameters)
            }
        }
        is AggregationGroup.DateHistogram -> {
            val instant = target.dateInstant(group.field, present)
            val tz = group.effectiveTimeZone()
            val start = if (region(tz)) {
                regionDateTrunc(group.unit, instant, tz, parameters)
            } else {
                val unitSql = unit(group.unit)
                val boundZone = zone(parameters, tz)
                "(date_trunc('$unitSql', $instant AT TIME ZONE $boundZone) AT TIME ZONE ${zone(parameters, tz)})"
            }
            "(extract(epoch from $start) * 1000)::bigint"
        }
        is AggregationGroup.DatePart -> {
            val instant = target.dateInstant(group.field, present)
            val boundZone = zone(parameters, group.effectiveTimeZone())
            "extract(${part(group.part)} from ($instant AT TIME ZONE $boundZone))::integer"
        }
    }

    private fun compileMetric(
        parameters: SqlParameters,
        target: PostgresAggregationTarget,
        metric: AggregationMetric,
    ): String = when (metric) {
        is AggregationMetric.Count -> "count(*)" + filterClause(target, metric.filter)
        is AggregationMetric.Numeric -> when (metric.function) {
            AggregationFunction.AVG -> compileAverage(target, metric)
            AggregationFunction.VARIANCE,
            AggregationFunction.STDDEV,
            -> "${function(metric.function)}(${target.computed(metric.expression)})" +
                filterClause(target, metric.filter)
            else -> "${function(metric.function)}(${target.numeric(metric.expression)})" +
                filterClause(target, metric.filter)
        }
        is AggregationMetric.DistinctCount -> {
            val expression = metric.expression
            val value = if (expression is AggregationExpression.Field) {
                target.distinctFieldValue(expression.field)
            } else {
                target.computed(expression)
            }
            "count(DISTINCT $value)" + filterClause(target, metric.filter)
        }
        is AggregationMetric.Percentile -> {
            val fractionValue = BigDecimal.valueOf(percentileFraction(metric.percentile))
            val fraction = parameters.bind(SqlParameter.Numeric(fractionValue))
            "percentile_disc($fraction::float8) WITHIN GROUP (ORDER BY ${target.computed(metric.expression)})" +
                filterClause(target, metric.filter)
        }
        is AggregationMetric.Any -> target.anyMetric(metric, andClause(target, metric.filter))
        is AggregationMetric.Edge -> target.edgeMetric(metric, andClause(target, metric.filter))
        is AggregationMetric.Derived -> throw QueryExecutionException("A derived metric is not a column of the groups.")
    }

    private fun compileAverage(target: PostgresAggregationTarget, metric: AggregationMetric.Numeric): String {
        val expr = metric.expression
        if (expr !is AggregationExpression.Field || target.isFloatField(expr.field)) {
            return "avg(${target.computed(expr)})${filterClause(target, metric.filter)}"
        }
        val value = target.numeric(expr)
        val sumFilter = filterClause(target, metric.filter)
        val countFilter = filterClause(target, metric.filter)
        return exactAverage(value, sumFilter, countFilter)
    }

    private fun filterClause(target: PostgresAggregationTarget, filter: FilterExpression): String =
        if (filter === MatchAllFilter) "" else " FILTER (WHERE ${target.filterSql(filter)})"

    private fun andClause(target: PostgresAggregationTarget, filter: FilterExpression): String =
        if (filter === MatchAllFilter) "" else " AND ${target.filterSql(filter)}"

    private fun compileDerived(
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
                compileDerived(parameters, query, columns, named.expression, visiting).also {
                    visiting.remove(named.alias)
                }
            } else {
                "(a." + columns.getValue(expression.metric) + ")::float8"
            }
        }
        is DerivedExpression.Constant -> "${parameters.bind(SqlParameter.Float8(expression.value))}::float8"
        is DerivedExpression.Binary -> {
            val left = compileDerived(parameters, query, columns, expression.left, visiting)
            val right = compileDerived(parameters, query, columns, expression.right, visiting)
            when (expression.operator) {
                AggregationExpressionOperator.ADD -> "($left + $right)"
                AggregationExpressionOperator.SUBTRACT -> "($left - $right)"
                AggregationExpressionOperator.MULTIPLY -> "($left * $right)"
                AggregationExpressionOperator.DIVIDE -> "($left / NULLIF($right, 0))"
            }
        }
        is DerivedExpression.Window -> throw QueryExecutionException("Windows are computed by the core.")
    }

    private fun compileHaving(
        parameters: SqlParameters,
        columns: Map<String, String>,
        having: HavingExpression,
    ): String = when (having) {
        is HavingExpression.And -> having.operands.joinToString(" AND ", "(", ")") {
            compileHaving(parameters, columns, it)
        }
        is HavingExpression.Or -> having.operands.joinToString(" OR ", "(", ")") {
            compileHaving(parameters, columns, it)
        }
        is HavingExpression.IsNull -> "h.${columns.getValue(having.metric)} IS " +
            if (having.negated) "NOT NULL" else "NULL"
        is HavingExpression.Condition -> "h.${columns.getValue(having.metric)} " +
            PostgresFilterCompiler.comparison(having.operator) + " " + havingNumber(parameters, having.value)
        is HavingExpression.Between -> {
            val metricCol = "h.${columns.getValue(having.metric)}"
            "($metricCol >= ${havingNumber(parameters, having.lower)} " +
                "AND $metricCol <= ${havingNumber(parameters, having.upper)})"
        }
        is HavingExpression.In -> "h.${columns.getValue(having.metric)} = ANY(" +
            parameters.bind(SqlParameter.Array("numeric", having.values.map(BigDecimal::exactHavingOperand))) + ")"
    }

    private fun havingNumber(parameters: SqlParameters, value: BigDecimal): String =
        parameters.bind(SqlParameter.Numeric(value.exactHavingOperand()))

    /**
     * Truncates [instant] to [unit] in region time zone [timeZone].
     *
     * For [AggregationDateUnit.HOUR] and [AggregationDateUnit.MINUTE], PostgreSQL's `date_trunc(unit, ts, tz)` keeps
     * `ts`'s current offset across a partial-unit fall-back (such as Australia/Lord_Howe's 30-minute shift or
     * pre-1970 LMT shifts), landing mid-unit; when its local wall clock differs from the truncated local unit start,
     * resolve that local start in `tz` instead — but only when the resolved instant is `<= ts`, so an off-hour
     * spring-forward gap (e.g. Pacific/Chatham) never emits a bucket key after its record or merges into the next unit.
     * Seconds have no sub-unit offset shift. For `DAY` and coarser units, plain `date_trunc(unit, ts, tz)` groups
     * each local calendar period cleanly, while resolving an ambiguous repeated DST midnight (such as
     * `Atlantic/Azores` or `America/Havana`) to its later offset; core aggregation re-keys those buckets to the
     * period's first instant via `DateBuckets` before dense fill and `PREVIOUS` windows run.
     */
    private fun regionDateTrunc(
        unit: AggregationDateUnit,
        instant: String,
        timeZone: String,
        parameters: SqlParameters,
    ): String {
        val unitSql = unit(unit)
        val z = { zone(parameters, timeZone) }
        if (unit != AggregationDateUnit.HOUR && unit != AggregationDateUnit.MINUTE) {
            return "date_trunc('$unitSql', $instant, ${z()})"
        }
        return "(CASE WHEN (date_trunc('$unitSql', $instant, ${z()}) AT TIME ZONE ${z()}) = " +
            "date_trunc('$unitSql', $instant AT TIME ZONE ${z()}) " +
            "THEN date_trunc('$unitSql', $instant, ${z()}) " +
            "WHEN (date_trunc('$unitSql', $instant AT TIME ZONE ${z()}) AT TIME ZONE ${z()}) <= $instant " +
            "THEN (date_trunc('$unitSql', $instant AT TIME ZONE ${z()}) AT TIME ZONE ${z()}) " +
            "ELSE date_trunc('$unitSql', $instant, ${z()}) END)"
    }
}
