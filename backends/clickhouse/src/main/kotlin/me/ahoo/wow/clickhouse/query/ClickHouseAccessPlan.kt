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

import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.clickhouse.sink.ClickHouseColumn
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.dataset.DatasetAccessSql
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.SqlAccessDialect

/**
 * Compiled access execution plan for a ClickHouse dataset query over a wide-table `VIEW` with inlined hidden
 * `__access_*` columns:
 * - For `PRIMARY`, `INNER`, and `LEFT + RESTRICT` sources, pushes predicates directly against `__access_<a>_*` and
 *   `__access_<a>__raw` on the view with zero outer semi-join. A `LEFT` source with `allowUnmatched = true` relies on
 *   a `Nullable(String)` raw access column (e.g. via `SETTINGS join_use_nulls = 1`): over a non-`Nullable` column
 *   ClickHouse fills `''` on unmatched rows, which stays fail-closed because `''` is indistinguishable from a matched
 *   row missing an access stamp.
 * - For `LEFT + MASK_COLUMNS` sources with active masking, retains only row-level policies in the inner `WHERE` (so
 *   main-table metrics stay intact), computes each guard once in a `WITH` clause (`ifNull(guard, 0) AS _wow_g_i`),
 *   wraps every column depending on the masked alias in `if(_wow_g_i, col, NULL)` (or `emptyArrayString()` for
 *   arrays), and evaluates the caller's `WHERE`, `GROUP BY`, `ORDER BY`, and aggregation metrics over the masked
 *   projection so unauthorized right-side values behave indistinguishably from `NULL` (blocking probing).
 */
internal class ClickHouseAccessPlan(
    val fromSource: String,
    val effectiveTable: ClickHouseTable,
    val where: String,
    val hasMaskedColumns: Boolean,
) {
    companion object {
        fun of(
            dataset: QueryDataset?,
            admitted: AdmittedQuery<*>,
            table: ClickHouseTable,
            baseSource: String,
            parameters: SqlParameters,
            access: ClickHouseDatasetAccess?,
            filter: FilterExpression = (admitted.query as? me.ahoo.wow.api.query.FilterCapable<*>)?.filter ?: MatchAllFilter,
        ): ClickHouseAccessPlan {
            val sources = dataset?.scope?.accessSources
                ?.filter { it.mode != DatasetJoinAccessMode.REFERENCE_ONLY }
                .orEmpty()
            if (sources.isEmpty()) {
                val where = ClickHouseFilterCompiler(admitted, table, parameters, access).compile(filter)
                return ClickHouseAccessPlan(baseSource, table, where, hasMaskedColumns = false)
            }
            val (predicatesByAlias, remainingFilter) = DatasetAccessSql.extractSourceRestrictions(filter)
            val rowConditions = mutableListOf<String>()
            val withGuards = mutableListOf<Pair<String, String>>()
            val guardRefsByAlias = linkedMapOf<String, String>()
            sources.forEach { source ->
                val predicate = predicatesByAlias[source.alias] ?: MatchAllFilter
                compileSource(source, predicate, table, parameters, rowConditions, withGuards, guardRefsByAlias)
            }
            if (guardRefsByAlias.isEmpty()) {
                val outerSql = ClickHouseFilterCompiler(admitted, table, parameters, access).compile(remainingFilter)
                val where = DatasetAccessSql.combineAnd(rowConditions + outerSql, SqlAccessDialect.CLICKHOUSE)
                return ClickHouseAccessPlan(baseSource, table, where, hasMaskedColumns = false)
            }
            return buildMaskedPlan(
                dataset = dataset!!,
                admitted = admitted,
                table = table,
                baseSource = baseSource,
                parameters = parameters,
                access = access,
                sources = sources,
                withGuards = withGuards,
                guardRefsByAlias = guardRefsByAlias,
                rowConditions = rowConditions,
                remainingFilter = remainingFilter,
            )
        }

        private fun buildMaskedPlan(
            dataset: QueryDataset,
            admitted: AdmittedQuery<*>,
            table: ClickHouseTable,
            baseSource: String,
            parameters: SqlParameters,
            access: ClickHouseDatasetAccess?,
            sources: List<QueryDatasetAccessSource>,
            withGuards: List<Pair<String, String>>,
            guardRefsByAlias: Map<String, String>,
            rowConditions: List<String>,
            remainingFilter: FilterExpression,
        ): ClickHouseAccessPlan {
            val maskedFields = linkedSetOf<String>()
            val projectedFields = dataset.declaration.fields.keys.map(QueryField<*>::path)
            val projections = projectedFields.map { colName ->
                val activeGuards = sources.mapNotNull { source ->
                    if (colName in source.dependentColumns) guardRefsByAlias[source.alias] else null
                }
                val quoted = quoteIdentifier(colName)
                if (activeGuards.isEmpty()) {
                    quoted
                } else {
                    maskedFields += colName
                    val guard = if (activeGuards.size == 1) {
                        activeGuards.single()
                    } else {
                        activeGuards.joinToString(" AND ", "(", ")")
                    }
                    val col = table.column(colName)
                    val replacement = if (col.array) "emptyArrayString()" else "NULL"
                    "if($guard, $quoted, $replacement) AS $quoted"
                }
            }
            val withClause = withGuards.joinToString(", ") { (alias, expr) -> "ifNull($expr, 0) AS $alias" }
            val innerWhere = DatasetAccessSql.combineAnd(rowConditions, SqlAccessDialect.CLICKHOUSE)
            val fromSource =
                "(WITH $withClause SELECT ${projections.joinToString(", ")} FROM $baseSource WHERE $innerWhere)"
            val effectiveTable = maskedTable(table, projectedFields.toSet(), maskedFields)
            val outerWhere = ClickHouseFilterCompiler(
                admitted,
                effectiveTable,
                parameters,
                access,
                allowInlinedAccess = false,
            ).compile(remainingFilter)
            return ClickHouseAccessPlan(fromSource, effectiveTable, outerWhere, hasMaskedColumns = true)
        }

        private fun compileSource(
            source: QueryDatasetAccessSource,
            predicate: FilterExpression,
            table: ClickHouseTable,
            parameters: SqlParameters,
            rowConditions: MutableList<String>,
            withGuards: MutableList<Pair<String, String>>,
            guardRefsByAlias: MutableMap<String, String>,
        ) {
            val (rawName, prefix, rawNullable) = resolveSourceColumns(source, table)
            val quotedRaw = quoteIdentifier(rawName)
            val compiledPredicate = when (predicate) {
                MatchAllFilter, MatchNoneFilter -> null
                else -> AccessPredicates(parameters, table, prefix, rawName).compile(predicate)
            }
            if (DatasetAccessSql.isMaskSource(source)) {
                DatasetAccessSql.maskGuardOf(
                    predicate,
                    rawNullable,
                    quotedRaw,
                    compiledPredicate,
                    SqlAccessDialect.CLICKHOUSE,
                )?.let { expr ->
                    val alias = quoteIdentifier(table.ownName("_wow_g_${withGuards.size}"))
                    withGuards += alias to expr
                    guardRefsByAlias[source.alias] = alias
                }
                return
            }
            rowConditions += DatasetAccessSql.rowConditionOf(
                source,
                predicate,
                rawNullable,
                quotedRaw,
                compiledPredicate,
                SqlAccessDialect.CLICKHOUSE,
            )
        }

        private fun resolveSourceColumns(
            source: QueryDatasetAccessSource,
            table: ClickHouseTable,
        ): Triple<String, String, Boolean> {
            val rawName = source.rawAccessColumn
            val prefix = source.accessColumnPrefix
            val rawColumn = rawName?.let { table.columns[it] }
            if (rawName == null || prefix == null || rawColumn == null) {
                throw DatasetAccessSql.missingAccessColumn(table.qualifiedName, source.alias, rawName ?: "raw/prefix")
            }
            return Triple(rawName, prefix, rawColumn.nullable)
        }

        private fun maskedTable(
            table: ClickHouseTable,
            projectedFields: Set<String>,
            maskedFields: Set<String>,
        ): ClickHouseTable {
            val adjusted = table.columns.values.filter { it.name in projectedFields }.map { typed ->
                if (typed.name in maskedFields && !typed.array && !typed.nullable) {
                    val wrapped = if (typed.type.startsWith("LowCardinality(")) {
                        "LowCardinality(Nullable(${typed.baseType}))"
                    } else {
                        "Nullable(${typed.type})"
                    }
                    ClickHouseColumn(typed.name, wrapped)
                } else {
                    typed.column
                }
            }
            return ClickHouseTable(
                table.database,
                table.name,
                table.engine,
                adjusted,
                table.engineFull,
                table.localEngine
            )
        }
    }
}
