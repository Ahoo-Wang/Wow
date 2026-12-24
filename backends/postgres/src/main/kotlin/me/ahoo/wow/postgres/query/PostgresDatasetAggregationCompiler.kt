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
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.dataset.QueryDataset

/**
 * Compiles an admitted dataset [AggregationQuery] into parameterized PostgreSQL SQL over a flat table or view.
 *
 * Emits columns `g0`, `g1`, ... for groups and `m0`, `m1`, ... for metrics, keeping all user aliases out of the SQL
 * text. Plain-field `SUM`/`AVG`/`MIN`/`MAX` over `INTEGER`/`DECIMAL` columns compute in exact `numeric` (34-digit
 * scale on `AVG`); `FLOAT` columns, `STDDEV`, `VARIANCE`, `PERCENTILE`, and derived/computed expressions compute in
 * `float8`; `ANY`/`FIRST`/`LAST` break ties by the record's key and order text metrics by `COLLATE "C"`.
 */
internal class PostgresDatasetAggregationCompiler(
    private val dataset: QueryDataset,
    private val table: PostgresDatasetTable,
) {
    fun compile(admitted: AdmittedQuery<AggregationQuery>, window: GroupWindow): SqlStatement {
        val parameters = SqlParameters()
        val effectiveTable = PostgresDatasetAccessPlan.effectiveTable(dataset, table)
        val filters = PostgresDatasetFilterCompiler(admitted, effectiveTable, parameters, tableAlias = "t")
        return PostgresAggregationSql.compile(
            query = admitted.query,
            window = window,
            parameters = parameters,
            target = DatasetTarget(admitted, parameters, filters),
        )
    }

    private inner class DatasetTarget(
        private val admitted: AdmittedQuery<AggregationQuery>,
        private val parameters: SqlParameters,
        private val filters: PostgresDatasetFilterCompiler,
    ) : PostgresAggregationTarget {
        override fun fromAndWhere(present: List<String>): Pair<String, String> {
            // Compile FROM/WHERE access plan after SELECT (and derived when unmaterialized) so SQL parameters match
            // exact left-to-right order; date presence predicates sit inside the guarded WHERE ahead of group guards.
            val plan = PostgresDatasetAccessPlan.of(
                dataset,
                admitted,
                table,
                parameters,
                admitted.query.filter,
                tableAlias = "t",
                postConditions = present.map { "$it IS NOT NULL" },
                postFloatGuards = { _, compiler -> groupFloatGuards(admitted.query, compiler) },
            )
            return plan.fromSource to plan.where
        }

        override fun needsMaterializedGuards(query: AggregationQuery): Boolean =
            query.metrics.any { metric ->
                metric !is AggregationMetric.Derived &&
                    (
                        (metric.filter !== MatchAllFilter && filters.floatColumnsIn(metric.filter).isNotEmpty()) ||
                            metricFloatInputs(metric).isNotEmpty()
                        )
            }

        override fun havingGuards(query: AggregationQuery): List<String> = buildList {
            query.metrics.forEach { metric ->
                if (metric is AggregationMetric.Derived) return@forEach
                val message = "Aggregation metric [${metric.alias}] must be finite."
                addMetricFilterFloatGuards(metric, message)
                addMetricInputFloatGuards(metric, message)
            }
        }

        private fun groupFloatGuards(
            query: AggregationQuery,
            compiler: PostgresDatasetFilterCompiler,
        ): List<Pair<PostgresDatasetColumn, String>> = buildList {
            query.groupBy.forEach { group ->
                val message = "Aggregation group [${group.alias}] must be finite."
                val cols = when (group) {
                    is AggregationGroup.Terms -> group.expression?.let(compiler::floatColumnsIn)
                        ?: listOfNotNull(
                            group.field?.let(compiler::columnOf)?.takeIf { it.family == PostgresDatasetTypeFamily.FLOAT },
                        )
                    is AggregationGroup.Histogram -> group.expression?.let(compiler::floatColumnsIn)
                        ?: listOfNotNull(
                            group.field?.let(compiler::columnOf)?.takeIf { it.family == PostgresDatasetTypeFamily.FLOAT },
                        )
                    is AggregationGroup.DateHistogram, is AggregationGroup.DatePart -> emptyList()
                }
                cols.forEach { add(it to message) }
            }
        }

        private fun MutableList<String>.addMetricFilterFloatGuards(metric: AggregationMetric, message: String) {
            if (metric.filter === MatchAllFilter) return
            val (nonFloat, floatSide) = filters.splitFloatConjuncts(metric.filter)
            val filterFloatCols = filters.floatColumnsIn(floatSide)
            if (filterFloatCols.isEmpty()) return
            filterFloatCols.forEach { col ->
                val nonFloatSql = if (nonFloat === MatchAllFilter) null else filters.compile(nonFloat)
                val cond = listOfNotNull(
                    nonFloatSql,
                    PostgresQueryBackend.nonFiniteFloatSql(filters.raw(col)),
                ).joinToString(" AND ")
                add(
                    "(CASE WHEN (count(*) FILTER (WHERE $cond) > 0) " +
                        "THEN ${PostgresQueryBackend.nonFiniteFailSql(message, "count(*)")} ELSE TRUE END)",
                )
            }
        }

        private fun MutableList<String>.addMetricInputFloatGuards(metric: AggregationMetric, message: String) {
            val inputs = metricFloatInputs(metric)
            if (inputs.isEmpty()) return
            inputs.forEach { (col, extraGuard) ->
                val filterSql = if (metric.filter === MatchAllFilter) null else filters.compile(metric.filter)
                val cond = listOfNotNull(
                    filterSql,
                    extraGuard,
                    PostgresQueryBackend.nonFiniteFloatSql(filters.raw(col)),
                ).joinToString(" AND ")
                add(
                    "(CASE WHEN (count(*) FILTER (WHERE $cond) > 0) " +
                        "THEN ${PostgresQueryBackend.nonFiniteFailSql(message, "count(*)")} ELSE TRUE END)",
                )
            }
        }

        private fun metricFloatInputs(metric: AggregationMetric): List<Pair<PostgresDatasetColumn, String?>> =
            when (metric) {
                is AggregationMetric.Numeric -> filters.floatColumnsIn(metric.expression).map { it to null }
                is AggregationMetric.DistinctCount -> filters.floatColumnsIn(metric.expression).map { it to null }
                is AggregationMetric.Percentile -> filters.floatColumnsIn(metric.expression).map { it to null }
                is AggregationMetric.Any -> listOfNotNull(
                    filters.columnOf(metric.field).takeIf { it.family == PostgresDatasetTypeFamily.FLOAT }
                        ?.let { it to null },
                )
                is AggregationMetric.Edge -> buildList {
                    val orderBy = checkNotNull(metric.orderBy) { "Admission names every FIRST / LAST orderBy." }
                    val orderCol = filters.columnOf(orderBy)
                    val valueCol = filters.columnOf(metric.field)
                    if (orderCol.family == PostgresDatasetTypeFamily.FLOAT) {
                        add(orderCol to "${filters.raw(valueCol)} IS NOT NULL")
                    }
                    if (valueCol.family == PostgresDatasetTypeFamily.FLOAT) {
                        add(valueCol to "${filters.raw(orderCol)} IS NOT NULL")
                    }
                }
                is AggregationMetric.Count, is AggregationMetric.Derived -> emptyList()
            }

        override fun filterSql(filter: FilterExpression): String = filters.compile(filter)

        override fun computed(expression: AggregationExpression): String = filters.computed(expression)

        override fun numeric(expression: AggregationExpression): String = filters.numeric(expression)

        override fun termsFieldValue(field: QueryField<*>): String = filters.compared(filters.columnOf(field))

        override fun histogramFieldBucket(
            field: QueryField<*>,
            interval: Double,
            parameters: SqlParameters,
        ): String {
            val column = filters.columnOf(field)
            return if (column.family == PostgresDatasetTypeFamily.FLOAT) {
                PostgresAggregationSql.floatHistogramBucket("(${filters.raw(column)})::float8", interval, parameters)
            } else {
                PostgresAggregationSql.numericHistogramBucket("(${filters.raw(column)})::numeric", interval, parameters)
            }
        }

        override fun dateInstant(field: QueryField<*>, present: MutableList<String>): String =
            filters.instant(field).also(present::add)

        override fun regionDateTrunc(
            unit: String,
            instant: String,
            timeZone: String,
            parameters: SqlParameters,
        ): String {
            val z = { PostgresAggregationCompiler.zone(parameters, timeZone) }
            // date_trunc(unit, ts, tz) keeps ts's current offset on a partial-unit fall-back (e.g. Lord Howe's
            // 30-min shift or pre-1970 LMT shifts), landing mid-unit; when its local wall clock differs from the
            // truncated local unit start, resolve that local start in tz instead.
            return "(CASE WHEN (date_trunc('$unit', $instant, ${z()}) AT TIME ZONE ${z()}) = " +
                "date_trunc('$unit', $instant AT TIME ZONE ${z()}) " +
                "THEN date_trunc('$unit', $instant, ${z()}) " +
                "ELSE (date_trunc('$unit', $instant AT TIME ZONE ${z()}) AT TIME ZONE ${z()}) END)"
        }

        override fun isFloatField(field: QueryField<*>): Boolean =
            filters.columnOf(field).family == PostgresDatasetTypeFamily.FLOAT

        override fun distinctFieldValue(field: QueryField<*>): String = filters.compared(filters.columnOf(field))

        override fun anyMetric(metric: AggregationMetric.Any, andClause: String): String {
            val col = filters.columnOf(metric.field)
            val expr = filters.compared(col)
            val orderClause = tieOrder(direction = " ASC NULLS FIRST")
            return "(array_agg($expr$orderClause) FILTER (WHERE ${filters.raw(col)} IS NOT NULL$andClause))[1]"
        }

        override fun edgeMetric(metric: AggregationMetric.Edge, andClause: String): String {
            val col = filters.columnOf(metric.field)
            val orderCol = filters.columnOf(
                checkNotNull(metric.orderBy) { "Admission names every FIRST / LAST orderBy." },
            )
            val direction = if (metric is AggregationMetric.First) "ASC NULLS FIRST" else "DESC NULLS LAST"
            val tie = tieColumns().joinToString("") { ", $it $direction" }
            return "(array_agg(${filters.compared(col)} ORDER BY ${filters.compared(orderCol)} $direction$tie) " +
                "FILTER (WHERE ${filters.raw(orderCol)} IS NOT NULL AND ${filters.raw(col)} IS NOT NULL$andClause))[1]"
        }

        override fun orderColumn(
            column: String,
            sort: Sort,
            metrics: Map<String, AggregationMetric>,
            groups: Map<String, AggregationGroup>,
        ): String {
            val isTextMetric = when (val metric = metrics[sort.field.path]) {
                is AggregationMetric.Any -> filters.columnOf(metric.field).family == PostgresDatasetTypeFamily.STRING
                is AggregationMetric.Edge -> filters.columnOf(metric.field).family == PostgresDatasetTypeFamily.STRING
                else -> false
            }
            val isTextGroup = (groups[sort.field.path] as? AggregationGroup.Terms)?.let { group ->
                group.expression == null && group.field?.let {
                    filters.columnOf(it).family == PostgresDatasetTypeFamily.STRING
                } == true
            } == true
            return if (isTextMetric || isTextGroup) "($column COLLATE \"C\")" else column
        }

        /** The columns that order an ANY, FIRST or LAST tie: the record's key, none for a dataset without an identity. */
        private fun tieColumns(): List<String> =
            admitted.aggregationTieKey.map { filters.compared(table.column(it.path)) }

        private fun tieOrder(direction: String): String {
            val cols = tieColumns()
            return if (cols.isEmpty()) "" else " ORDER BY " + cols.joinToString(", ") { "$it$direction" }
        }
    }
}
