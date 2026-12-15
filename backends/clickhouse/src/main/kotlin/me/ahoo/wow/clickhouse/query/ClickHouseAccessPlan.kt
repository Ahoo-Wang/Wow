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

import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.clickhouse.sink.ClickHouseColumn
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.schema.QueryViolation

/**
 * Compiled access execution plan for a ClickHouse dataset query over a wide-table `VIEW` with inlined hidden
 * `__access_*` columns:
 * - For `PRIMARY`, `INNER`, and `LEFT + RESTRICT` sources, pushes predicates directly against `__access_<a>_*` and
 *   `__access_<a>__raw` on the view with zero outer semi-join.
 * - For `LEFT + MASK_COLUMNS` sources with active masking, retains only row-level policies in the inner `WHERE` (so
 *   main-table metrics stay intact), wraps every column depending on the masked alias in
 *   `if(ifNull(guard, 0), col, NULL)` (or `emptyArrayString()` for arrays), and evaluates the caller's `WHERE`,
 *   `GROUP BY`, `ORDER BY`, and aggregation metrics over the masked projection so unauthorized right-side values
 *   behave indistinguishably from `NULL` (blocking probing).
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
            val sources = dataset?.scope?.accessSources.orEmpty()
            val (predicatesByAlias, remainingFilter) = extractSourceRestrictions(filter)
            if (sources.isEmpty() || predicatesByAlias.isEmpty()) {
                val where = ClickHouseFilterCompiler(admitted, table, parameters, access).compile(filter)
                return ClickHouseAccessPlan(baseSource, table, where, hasMaskedColumns = false)
            }
            val rowConditions = mutableListOf<String>()
            val maskGuards = linkedMapOf<String, String>()
            sources.forEach { source ->
                if (source.mode == DatasetJoinAccessMode.REFERENCE_ONLY) return@forEach
                val predicate = predicatesByAlias[source.alias] ?: return@forEach
                compileSource(source, predicate, table, parameters, rowConditions, maskGuards)
            }
            if (maskGuards.isEmpty()) {
                val outerSql = ClickHouseFilterCompiler(admitted, table, parameters, access).compile(remainingFilter)
                val where = combineAnd(rowConditions + outerSql)
                return ClickHouseAccessPlan(baseSource, table, where, hasMaskedColumns = false)
            }
            val maskedFields = linkedSetOf<String>()
            val projections = dataset!!.declaration.fields.keys.map(QueryField<*>::path).map { colName ->
                val activeGuards = sources.mapNotNull { source ->
                    if (colName in source.dependentColumns) maskGuards[source.alias] else null
                }
                val quoted = quoteIdentifier(colName)
                if (activeGuards.isEmpty()) {
                    quoted
                } else {
                    maskedFields += colName
                    val guard = activeGuards.joinToString(" AND ")
                    val col = table.column(colName)
                    val replacement = if (col.array) "emptyArrayString()" else "NULL"
                    "if(ifNull($guard, 0), $quoted, $replacement) AS $quoted"
                }
            }
            val innerWhere = combineAnd(rowConditions)
            val fromSource = "(SELECT ${projections.joinToString(", ")} FROM $baseSource WHERE $innerWhere)"
            val effectiveTable = maskedTable(table, maskedFields)
            val outerWhere = ClickHouseFilterCompiler(admitted, effectiveTable, parameters, access)
                .compile(remainingFilter)
            return ClickHouseAccessPlan(fromSource, effectiveTable, outerWhere, hasMaskedColumns = true)
        }

        private fun compileSource(
            source: QueryDatasetAccessSource,
            predicate: FilterExpression,
            table: ClickHouseTable,
            parameters: SqlParameters,
            rowConditions: MutableList<String>,
            maskGuards: MutableMap<String, String>,
        ) {
            val (rawName, prefix, rawNullable) = resolveSourceColumns(source, table)
            val quotedRaw = quoteIdentifier(rawName)
            val compiledPredicate = when (predicate) {
                MatchAllFilter, MatchNoneFilter -> null
                else -> AccessPredicates(parameters, table, prefix, rawName).compile(predicate)
            }
            if (source.role == DatasetAccessSourceRole.LEFT && source.mode == DatasetJoinAccessMode.MASK_COLUMNS) {
                maskGuardOf(predicate, rawNullable, quotedRaw, compiledPredicate)?.let { maskGuards[source.alias] = it }
                return
            }
            rowConditions += rowConditionOf(source, predicate, rawNullable, quotedRaw, compiledPredicate)
        }

        private fun resolveSourceColumns(
            source: QueryDatasetAccessSource,
            table: ClickHouseTable,
        ): Triple<String, String, Boolean> {
            val rawName = source.rawAccessColumn
            val prefix = source.accessColumnPrefix
            val rawColumn = rawName?.let { table.columns[it] }
            if (rawName == null || prefix == null || rawColumn == null) {
                throw missingColumn(table, source.alias, rawName ?: "raw/prefix")
            }
            return Triple(rawName, prefix, rawColumn.nullable)
        }

        private fun maskGuardOf(
            predicate: FilterExpression,
            rawNullable: Boolean,
            quotedRaw: String,
            compiledPredicate: String?,
        ): String? = when (predicate) {
            MatchAllFilter -> null
            MatchNoneFilter -> "0"
            else -> "(${presenceOf(rawNullable, quotedRaw)} AND ($compiledPredicate))"
        }

        private fun rowConditionOf(
            source: QueryDatasetAccessSource,
            predicate: FilterExpression,
            rawNullable: Boolean,
            quotedRaw: String,
            compiledPredicate: String?,
        ): String {
            if (source.role == DatasetAccessSourceRole.LEFT && source.allowUnmatched) {
                return when (predicate) {
                    MatchAllFilter -> "1"
                    MatchNoneFilter -> "isNull($quotedRaw)"
                    else -> "(isNull($quotedRaw) OR ($quotedRaw != '' AND ($compiledPredicate)))"
                }
            }
            return when (predicate) {
                MatchAllFilter -> if (source.role == DatasetAccessSourceRole.LEFT) "isNotNull($quotedRaw)" else "1"
                MatchNoneFilter -> "0"
                else -> "(${presenceOf(rawNullable, quotedRaw)} AND ($compiledPredicate))"
            }
        }

        private fun presenceOf(rawNullable: Boolean, quotedRaw: String): String =
            if (rawNullable) "isNotNull($quotedRaw) AND $quotedRaw != ''" else "$quotedRaw != ''"

        private fun extractSourceRestrictions(
            filter: FilterExpression,
        ): Pair<Map<String, FilterExpression>, FilterExpression> {
            val byAlias = linkedMapOf<String, FilterExpression>()
            fun extract(node: FilterExpression): FilterExpression = when (node) {
                is ElementMatchFilter -> {
                    val pair = DatasetAccess.sourcePredicateOf(node)
                    if (pair != null) {
                        val existing = byAlias[pair.first]
                        byAlias[pair.first] = if (existing == null) pair.second else AndFilter(listOf(existing, pair.second))
                        MatchAllFilter
                    } else {
                        node
                    }
                }
                is AndFilter -> {
                    val kept = node.operands.map(::extract).filter { it !== MatchAllFilter }
                    when (kept.size) {
                        0 -> MatchAllFilter
                        1 -> kept.single()
                        else -> AndFilter(kept)
                    }
                }
                else -> node
            }
            val remaining = extract(filter)
            return byAlias to remaining
        }

        private fun maskedTable(table: ClickHouseTable, maskedFields: Set<String>): ClickHouseTable {
            val adjusted = table.columns.values.map { typed ->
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

        private fun combineAnd(parts: List<String>): String {
            if (parts.any { it == "0" }) return "0"
            val meaningful = parts.filter { it != "1" }
            return when (meaningful.size) {
                0 -> "1"
                1 -> meaningful.single()
                else -> meaningful.joinToString(" AND ", "(", ")")
            }
        }

        private fun missingColumn(table: ClickHouseTable, alias: String, name: String) =
            QueryViolation.StorageUnsupported(
                "the hidden access column [$name] for alias [$alias], which ${table.qualifiedName} lacks",
            ).rejection()
    }
}
