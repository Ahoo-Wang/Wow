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

import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.resolve.ResolvedField
import java.time.DateTimeException
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Compiles an admitted aggregation of one aggregate type to SQL over its own snapshot table,
 * whose columns are `g0`, `g1`, ... for the groups and `m0`, `m1`, ... for the metrics, in the query's order.
 * Three layers, each only when needed:
 * 1. the groups: each record, or each element of the expanded paths (`CROSS JOIN LATERAL jsonb_array_elements`),
 *    filtered, grouped by the group keys (`GROUP BY 1, 2, ...`) with count, sum, avg, min, max, var_pop, stddev_pop,
 *    `count(DISTINCT)`, exact-rank percentile via `array_agg`, ANY, FIRST and LAST, each metric under its own
 *    `FILTER (WHERE ...)`;
 * 2. the derived metrics, computed from the columns of the groups;
 * 3. HAVING, the order of the groups (`NULLS FIRST` ascending, as the core orders them) and the window's limit.
 *
 * ANY, FIRST and LAST read a field as a list does: a value of another kind than the field's type is missing, so each is
 * the value of the field's type on the first, earliest or latest record that holds one. Their groups order by the
 * list's typed key over the metric's `jsonb` (text `COLLATE "C"`, by code point), not by `jsonb`'s own order, which
 * follows the database's collation for text and ranks kinds: a list, the store's top N and the core's agree (#9024).
 *
 * Without groups the statement returns one summary row, `count` 0 and the other metrics `NULL` when no record
 * matched. Dense fill and the windows are the core's (`StorageSupport` RESIDUAL): they never arrive here. The columns
 * carry generated names, so no alias of the query reaches the SQL text.
 */
internal class PostgresAggregationCompiler(
    private val table: String,
    private val layout: PostgresQueryLayout = PostgresQueryLayout.SNAPSHOT,
) {
    fun compile(admitted: AdmittedQuery<AggregationQuery>, window: GroupWindow): SqlStatement {
        val parameters = SqlParameters()
        val compiler = PostgresFilterCompiler(admitted, parameters, layout.expressions)
        return PostgresAggregationSql.compile(
            query = admitted.query,
            window = window,
            parameters = parameters,
            target = SnapshotTarget(admitted, compiler),
        )
    }

    private inner class SnapshotTarget(
        private val admitted: AdmittedQuery<AggregationQuery>,
        private val compiler: PostgresFilterCompiler,
    ) : PostgresAggregationTarget {
        private val from = StringBuilder(table).append(" AS t")
        private val elementFilters = ArrayList<Pair<String, FilterExpression>>()

        override fun prepareFrom() {
            admitted.query.elements.forEach { element ->
                val container = admitted.field(element.path)
                val alias = compiler.nextAlias()
                from.append(" CROSS JOIN LATERAL ")
                    .append(PostgresFilterCompiler.objectElements(compiler.node(container), alias))
                compiler.enter(container.physicalField, "$alias.v")
                elementFilters += alias to element.filter
            }
        }

        override fun fromAndWhere(present: List<String>): Pair<String, String> {
            val where = ArrayList<String>()
            layout.scope?.let { where += it }
            where += compiler.filter(admitted.query.filter)
            elementFilters.forEach { (alias, filter) ->
                where += "jsonb_typeof($alias.v) = 'object'"
                if (filter !== MatchAllFilter) where += compiler.filter(filter)
            }
            present.forEach { where += "$it IS NOT NULL" }
            return from.toString() to where.joinToString(" AND ")
        }

        override fun filterSql(filter: FilterExpression): String = compiler.filter(filter)

        override fun computed(expression: AggregationExpression): String = compiler.computed(expression)

        override fun numeric(expression: AggregationExpression): String = compiler.numeric(expression)

        override fun termsFieldValue(field: QueryField<*>): String = compiler.typed(compiler.field(field)).first

        override fun histogramFieldBucket(
            field: QueryField<*>,
            interval: Double,
            parameters: SqlParameters,
        ): String = PostgresAggregationSql.numericHistogramBucket(
            compiler.typed(compiler.field(field)).first,
            interval,
            parameters,
        )

        override fun dateInstant(field: QueryField<*>, present: MutableList<String>): String {
            present += compiler.typed(compiler.field(field)).first
            val millis = compiler.epochMillis(field)
            return "to_timestamp($millis / 1000.0)"
        }

        override fun distinctFieldValue(field: QueryField<*>): String = compiler.typed(admitted.field(field)).first

        override fun anyMetric(metric: AggregationMetric.AnyValue, andClause: String): String {
            val resolved = admitted.field(metric.field)
            val node = compiler.node(resolved)
            val order = ties("").takeIf { it.isNotEmpty() }?.let { " ORDER BY $it" } ?: ""
            return "(array_agg($node$order) FILTER (WHERE ${held(resolved, node)}$andClause))[1]"
        }

        override fun edgeMetric(metric: AggregationMetric.Edge, andClause: String): String {
            val resolved = admitted.field(metric.field)
            val node = compiler.node(resolved)
            val orderBy = compiler.typed(
                admitted.field(checkNotNull(metric.orderBy) { "Admission names every FIRST / LAST orderBy." }),
            ).first
            val direction = if (metric is AggregationMetric.First) "ASC" else "DESC"
            val tie = ties(" $direction").takeIf { it.isNotEmpty() }?.let { ", $it" } ?: ""
            return "(array_agg($node ORDER BY $orderBy $direction$tie) " +
                "FILTER (WHERE $orderBy IS NOT NULL AND ${held(resolved, node)}$andClause))[1]"
        }

        override fun orderColumn(
            column: String,
            sort: Sort,
            metrics: Map<String, AggregationMetric>,
            groups: Map<String, AggregationGroup>,
        ): String {
            val field = when (val metric = metrics[sort.field.path]) {
                is AggregationMetric.AnyValue -> metric.field
                is AggregationMetric.Edge -> metric.field
                else -> null
            }
            return field?.let {
                layout.expressions.value(column, emptyList(), compiler.type(admitted.field(it)))
            } ?: column
        }

        /**
         * Whether [field], whose `jsonb` node is [node], holds a value as a list reads it: one of its type, a value of
         * another kind being missing (its typed value, read once, is `NULL`); for a `jsonb` field, any value but a
         * JSON `null`, a guard: no `jsonb` field is granted the capabilities ANY, FIRST and LAST need.
         */
        private fun held(field: ResolvedField, node: String): String {
            val (value, type) = compiler.typed(field)
            return if (type == PostgresQueryType.JSONB) {
                "coalesce(jsonb_typeof($node), 'null') <> 'null'"
            } else {
                "$value IS NOT NULL"
            }
        }

        /** The admitted aggregation tie-key columns on the table's rows, each in [direction] (`""` for ascending). */
        private fun ties(direction: String): String =
            admitted.aggregationTieKey.joinToString(", ") { field ->
                "t.${layout.expressions.COLUMNS.getValue(field.path)}$direction"
            }
    }

    companion object {
        fun group(index: Int): String = "g$index"

        fun metric(index: Int): String = "m$index"

        fun function(function: AggregationFunction): String = when (function) {
            AggregationFunction.SUM -> "sum"
            AggregationFunction.AVG -> "avg"
            AggregationFunction.MIN -> "min"
            AggregationFunction.MAX -> "max"
            AggregationFunction.VARIANCE -> "var_pop"
            AggregationFunction.STDDEV -> "stddev_pop"
        }

        fun unit(unit: AggregationDateUnit): String = unit.name.lowercase()

        fun part(part: AggregationDatePart): String = when (part) {
            AggregationDatePart.DAY_OF_WEEK -> "isodow"
            AggregationDatePart.DAY_OF_MONTH -> "day"
            AggregationDatePart.HOUR_OF_DAY -> "hour"
            AggregationDatePart.MONTH_OF_YEAR -> "month"
        }

        /**
         * [timeZone] bound for `AT TIME ZONE`: a fixed offset as an interval (ISO sign, east positive), since PostgreSQL
         * reads a text offset such as `+08:00` with the POSIX sign; a region by its tz database ID, as Java names it.
         */
        fun zone(parameters: SqlParameters, timeZone: String): String {
            val zone = zoneOf(timeZone)
            return if (zone is ZoneOffset) {
                parameters.bind(SqlParameter.Text("${zone.totalSeconds} seconds")) + "::interval"
            } else {
                parameters.bind(SqlParameter.Text(zone.id)) + "::text"
            }
        }

        /** Whether [timeZone] is a region, whose offset changes, rather than a fixed offset. */
        fun region(timeZone: String): Boolean = zoneOf(timeZone) !is ZoneOffset

        private fun zoneOf(timeZone: String): ZoneId = try {
            ZoneId.of(timeZone).normalized()
        } catch (error: DateTimeException) {
            throw QueryExecutionException("Time zone [$timeZone] is not a time zone.", error)
        }
    }
}
