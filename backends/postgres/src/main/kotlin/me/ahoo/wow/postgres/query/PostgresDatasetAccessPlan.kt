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

import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.FALSE
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.TRUE
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.escapeLike
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.holdsNul
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.schema.QueryViolation

/**
 * Compiled access execution plan for a PostgreSQL dataset query over a wide-table view or table with inlined hidden
 * `__access_<a>__raw` and `__access_<a>_<attr>` columns:
 * - For `PRIMARY`, `INNER`, and `LEFT + RESTRICT` sources, pushes predicates directly against `__access_<a>_*` and
 *   `__access_<a>__raw` with zero outer semi-join.
 * - For `LEFT + MASK_COLUMNS` sources with active masking, retains only row-level policies in the inner `WHERE` (so
 *   main-table metrics stay intact), wraps every column depending on the masked alias in
 *   `CASE WHEN COALESCE(guard, FALSE) THEN col ELSE NULL END` (or `ARRAY[]::text[]` for `text[]` arrays), and
 *   evaluates outer `WHERE`, `GROUP BY`, `ORDER BY`, and aggregation metrics over the masked projection so
 *   unauthorized right-side values behave indistinguishably from `NULL` (blocking probing).
 */
internal class PostgresDatasetAccessPlan(
    val fromSource: String,
    val effectiveTable: PostgresDatasetTable,
    val where: String,
    val hasMaskedColumns: Boolean,
) {
    companion object {
        /**
         * Returns the effective table metadata seen by outer projections/aggregations (marking any column governed by
         * a `LEFT + MASK_COLUMNS` source as nullable) without binding any SQL parameters.
         */
        fun effectiveTable(dataset: QueryDataset, table: PostgresDatasetTable): PostgresDatasetTable {
            val maskedFields = dataset.scope.accessSources
                .filter { it.role == DatasetAccessSourceRole.LEFT && it.mode == DatasetJoinAccessMode.MASK_COLUMNS }
                .flatMapTo(LinkedHashSet()) { it.dependentColumns }
            return if (maskedFields.isEmpty()) table else maskedTable(table, maskedFields)
        }

        fun of(
            dataset: QueryDataset,
            admitted: AdmittedQuery<*>,
            table: PostgresDatasetTable,
            parameters: SqlParameters,
            filter: FilterExpression = (admitted.query as? me.ahoo.wow.api.query.FilterCapable<*>)?.filter
                ?: MatchAllFilter,
            tableAlias: String? = null,
        ): PostgresDatasetAccessPlan {
            val sources = dataset.scope.accessSources.filter { it.mode != DatasetJoinAccessMode.REFERENCE_ONLY }
            if (sources.isEmpty()) {
                val baseFrom = tableAlias?.let { "${table.qualifiedName} AS $it" } ?: table.qualifiedName
                val compiled = PostgresDatasetFilterCompiler(admitted, table, parameters, tableAlias).compile(filter)
                return PostgresDatasetAccessPlan(baseFrom, table, compiled, hasMaskedColumns = false)
            }
            val (byAlias, remainingFilter) = extractSourceRestrictions(filter)
            // Separate LEFT + MASK_COLUMNS sources from row-filtering sources so SQL parameters are bound in exact
            // left-to-right SQL order: LATERAL mask guards first, inner WHERE row conditions second, outer WHERE third.
            val (maskSources, rowSources) = sources.partition(::isMaskSource)
            val lateralGuards = ArrayList<Pair<String, String>>()
            val guardColsByAlias = LinkedHashMap<String, String>()
            for (source in maskSources) {
                val guardExpr = compileMaskGuard(source, byAlias[source.alias] ?: MatchAllFilter, table, parameters)
                if (guardExpr != null) {
                    val guardCol = "_wow_g_${lateralGuards.size}"
                    lateralGuards += guardCol to guardExpr
                    guardColsByAlias[source.alias] = "_wow_g.$guardCol"
                }
            }
            val rowConditions = rowSources.map { source ->
                compileRowCondition(source, byAlias[source.alias] ?: MatchAllFilter, table, parameters)
            }
            if (guardColsByAlias.isEmpty()) {
                return plainPlan(admitted, table, parameters, rowConditions, remainingFilter, tableAlias)
            }
            return buildMaskedPlan(
                dataset = dataset,
                admitted = admitted,
                table = table,
                parameters = parameters,
                maskSources = maskSources,
                lateralGuards = lateralGuards,
                guardColsByAlias = guardColsByAlias,
                rowConditions = rowConditions,
                remainingFilter = remainingFilter,
                tableAlias = tableAlias,
            )
        }

        private fun isMaskSource(source: QueryDatasetAccessSource): Boolean =
            source.role == DatasetAccessSourceRole.LEFT && source.mode == DatasetJoinAccessMode.MASK_COLUMNS

        private fun plainPlan(
            admitted: AdmittedQuery<*>,
            table: PostgresDatasetTable,
            parameters: SqlParameters,
            rowConditions: List<String>,
            remainingFilter: FilterExpression,
            tableAlias: String?,
        ): PostgresDatasetAccessPlan {
            val baseFrom = tableAlias?.let { "${table.qualifiedName} AS $it" } ?: table.qualifiedName
            val outer = PostgresDatasetFilterCompiler(admitted, table, parameters, tableAlias)
                .compile(remainingFilter)
            return PostgresDatasetAccessPlan(
                fromSource = baseFrom,
                effectiveTable = table,
                where = combineAnd(rowConditions + outer),
                hasMaskedColumns = false,
            )
        }

        @Suppress("LongParameterList")
        private fun buildMaskedPlan(
            dataset: QueryDataset,
            admitted: AdmittedQuery<*>,
            table: PostgresDatasetTable,
            parameters: SqlParameters,
            maskSources: List<QueryDatasetAccessSource>,
            lateralGuards: List<Pair<String, String>>,
            guardColsByAlias: Map<String, String>,
            rowConditions: List<String>,
            remainingFilter: FilterExpression,
            tableAlias: String?,
        ): PostgresDatasetAccessPlan {
            val maskedFields = linkedSetOf<String>()
            val projections = dataset.declaration.fields.keys.map { field ->
                val colName = field.path
                val activeGuards = maskSources.mapNotNull { source ->
                    if (colName in source.dependentColumns) guardColsByAlias[source.alias] else null
                }
                val col = table.column(colName)
                if (activeGuards.isEmpty()) {
                    col.quoted
                } else {
                    maskedFields += colName
                    val guard = activeGuards.joinToString(" AND ")
                    val replacement = if (col.array) "ARRAY[]::text[]" else "NULL"
                    "CASE WHEN COALESCE($guard, FALSE) THEN ${col.quoted} ELSE $replacement END AS ${col.quoted}"
                }
            }
            val lateralSelect = lateralGuards.joinToString(", ") { (col, expr) -> "$expr AS $col" }
            val innerWhere = combineAnd(rowConditions)
            val alias = tableAlias ?: "_wow_masked"
            val fromSource = "(SELECT ${projections.joinToString(", ")} FROM ${table.qualifiedName} " +
                "CROSS JOIN LATERAL (SELECT $lateralSelect) AS _wow_g WHERE $innerWhere) AS $alias"
            val effectiveTable = maskedTable(table, maskedFields)
            val outerWhere = PostgresDatasetFilterCompiler(admitted, effectiveTable, parameters, alias)
                .compile(remainingFilter)
            return PostgresDatasetAccessPlan(fromSource, effectiveTable, outerWhere, hasMaskedColumns = true)
        }

        private fun compileMaskGuard(
            source: QueryDatasetAccessSource,
            predicate: FilterExpression,
            table: PostgresDatasetTable,
            parameters: SqlParameters,
        ): String? {
            val (_, prefix, rawColumn) = resolveSourceColumns(source, table)
            val compiledPredicate = when (predicate) {
                MatchAllFilter, MatchNoneFilter -> null
                else -> PostgresAccessPredicates(parameters, table, prefix, rawColumn).compile(predicate)
            }
            return maskGuardOf(predicate, rawColumn, compiledPredicate)
        }

        private fun compileRowCondition(
            source: QueryDatasetAccessSource,
            predicate: FilterExpression,
            table: PostgresDatasetTable,
            parameters: SqlParameters,
        ): String {
            val (_, prefix, rawColumn) = resolveSourceColumns(source, table)
            val compiledPredicate = when (predicate) {
                MatchAllFilter, MatchNoneFilter -> null
                else -> PostgresAccessPredicates(parameters, table, prefix, rawColumn).compile(predicate)
            }
            return rowConditionOf(source, predicate, rawColumn, compiledPredicate)
        }

        private fun resolveSourceColumns(
            source: QueryDatasetAccessSource,
            table: PostgresDatasetTable,
        ): Triple<String, String, PostgresDatasetColumn> {
            val rawName = source.rawAccessColumn
            val prefix = source.accessColumnPrefix
            val rawColumn = rawName?.let { table.columns[it] }
            if (rawName == null || prefix == null || rawColumn == null) {
                throw missingColumn(table, source.alias, rawName ?: "raw/prefix")
            }
            return Triple(rawName, prefix, rawColumn)
        }

        private fun maskGuardOf(
            predicate: FilterExpression,
            rawColumn: PostgresDatasetColumn,
            compiledPredicate: String?,
        ): String? = when (predicate) {
            MatchAllFilter -> null
            MatchNoneFilter -> FALSE
            else -> "(${presenceOf(rawColumn)} AND ($compiledPredicate))"
        }

        private fun rowConditionOf(
            source: QueryDatasetAccessSource,
            predicate: FilterExpression,
            rawColumn: PostgresDatasetColumn,
            compiledPredicate: String?,
        ): String {
            if (source.role == DatasetAccessSourceRole.LEFT && source.allowUnmatched) {
                return when (predicate) {
                    MatchAllFilter -> TRUE
                    MatchNoneFilter -> "${rawColumn.quoted} IS NULL"
                    else -> "(${rawColumn.quoted} IS NULL OR (${rawColumn.quoted} <> '' AND ($compiledPredicate)))"
                }
            }
            return when (predicate) {
                MatchAllFilter -> if (source.role == DatasetAccessSourceRole.LEFT) "${rawColumn.quoted} IS NOT NULL" else TRUE
                MatchNoneFilter -> FALSE
                else -> "(${presenceOf(rawColumn)} AND ($compiledPredicate))"
            }
        }

        private fun presenceOf(rawColumn: PostgresDatasetColumn): String =
            if (rawColumn.mayHoldNull) "${rawColumn.quoted} IS NOT NULL AND ${rawColumn.quoted} <> ''" else "${rawColumn.quoted} <> ''"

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

        private fun maskedTable(table: PostgresDatasetTable, maskedFields: Set<String>): PostgresDatasetTable {
            // A masked column is one the plan fills with NULL: known to hold NULL, whatever the catalog proves.
            val adjusted = table.columns.values.map { col ->
                if (col.name in maskedFields && !col.array && col.nullability != PostgresDatasetNullability.NULLABLE) {
                    col.copy(nullability = PostgresDatasetNullability.NULLABLE)
                } else {
                    col
                }
            }
            return PostgresDatasetTable(table.schema, table.name, adjusted)
        }

        private fun combineAnd(parts: List<String>): String {
            if (parts.any { it == FALSE }) return FALSE
            val meaningful = parts.filter { it != TRUE }
            return when (meaningful.size) {
                0 -> TRUE
                1 -> meaningful.single()
                else -> meaningful.joinToString(" AND ", "(", ")")
            }
        }

        private fun missingColumn(table: PostgresDatasetTable, alias: String, name: String) =
            QueryViolation.StorageUnsupported(
                "the hidden access column [$name] for alias [$alias], which ${table.qualifiedName} lacks",
            ).rejection()
    }
}

/** Compiles [AccessFilters] predicates directly against PostgreSQL inlined `__access_<a>_<attr>` columns. */
internal class PostgresAccessPredicates(
    private val parameters: SqlParameters,
    private val table: PostgresDatasetTable,
    private val columnPrefix: String,
    private val rawColumn: PostgresDatasetColumn,
) {
    @Suppress("CyclomaticComplexMethod")
    fun compile(filter: FilterExpression): String = when (filter) {
        MatchAllFilter -> TRUE
        MatchNoneFilter -> FALSE
        is AndFilter -> filter.operands.joinToString(" AND ", "(", ")") { compile(it) }
        is OrFilter -> filter.operands.joinToString(" OR ", "(", ")") { compile(it) }
        is NorFilter -> "NOT COALESCE(" + filter.operands.joinToString(" OR ", "(", ")") { compile(it) } + ", FALSE)"
        is EqualFilter -> equal(filter.field, filter.value)
        is InFilter -> within(filter.field, filter.values)
        is ContainsAllFilter -> containsAll(filter.field, filter.values)
        is StartsWithFilter -> startsWith(filter.field, filter.value)
        is IsEmptyFilter -> isEmpty(filter.field)
        is IsNullFilter -> "${columnOf(filter.field).quoted} IS NULL"
        is IsNotNullFilter -> "${columnOf(filter.field).quoted} IS NOT NULL"
        is ExistsFilter -> "${columnOf(filter.field).quoted} IS NOT NULL"
        else -> throw QueryViolation.StorageUnsupported("access filter [${filter.javaClass.simpleName}]").rejection()
    }

    private fun columnOf(field: QueryField<*>): PostgresDatasetColumn {
        val name = columnPrefix + field.path
        return table.columns[name] ?: throw QueryViolation.StorageUnsupported(
            "the hidden access column [$name] on ${table.qualifiedName} (raw: ${rawColumn.name})",
        ).rejection()
    }

    private fun equal(field: QueryField<*>, value: Any?): String {
        val col = columnOf(field)
        if (value == null) return "${col.quoted} IS NULL"
        if (value is String && value.holdsNul()) return FALSE
        val bound = bindScalar(col, value)
        return if (col.array) "$bound = ANY(${col.quoted})" else "${col.compared} = $bound"
    }

    private fun within(field: QueryField<*>, values: List<Any?>): String {
        val col = columnOf(field)
        val nonNull = values.filterNotNull().filterNot { it is String && it.holdsNul() }
        if (nonNull.isEmpty()) return FALSE
        val arrayParam = bindArray(col, nonNull)
        return if (col.array) {
            "(${col.quoted} && $arrayParam)"
        } else {
            "(${col.compared} = ANY($arrayParam))"
        }
    }

    private fun containsAll(field: QueryField<*>, values: List<Any?>): String {
        val col = columnOf(field)
        val nonNull = values.filterNotNull()
        if (nonNull.any { it is String && it.holdsNul() }) return FALSE
        if (nonNull.isEmpty()) return "${col.quoted} IS NOT NULL"
        val arrayParam = bindArray(col, nonNull)
        return if (col.array) "(${col.quoted} @> $arrayParam)" else FALSE
    }

    private fun startsWith(field: QueryField<*>, prefix: String): String {
        val col = columnOf(field)
        if (prefix.holdsNul()) return FALSE
        val pattern = parameters.bind(SqlParameter.Text("${prefix.escapeLike()}%"))
        return if (col.array) {
            "EXISTS (SELECT 1 FROM unnest(${col.quoted}) AS _elem WHERE (_elem COLLATE \"C\") LIKE $pattern ESCAPE '\\')"
        } else {
            "(${col.compared} LIKE $pattern ESCAPE '\\')"
        }
    }

    private fun isEmpty(field: QueryField<*>): String {
        val col = columnOf(field)
        return if (col.array) "(${col.quoted} IS NOT NULL AND cardinality(${col.quoted}) = 0)" else FALSE
    }

    private fun bindScalar(col: PostgresDatasetColumn, value: Any): String = when (col.family) {
        PostgresDatasetTypeFamily.STRING, PostgresDatasetTypeFamily.STRING_ARRAY ->
            parameters.bind(SqlParameter.Text(value.toString()))
        PostgresDatasetTypeFamily.INTEGER -> parameters.bind(SqlParameter.Int8((value as Number).toLong()))
        PostgresDatasetTypeFamily.BOOLEAN -> parameters.bind(SqlParameter.Bool(value as Boolean))
        else -> parameters.bind(SqlParameter.Text(value.toString()))
    }

    private fun bindArray(col: PostgresDatasetColumn, values: List<Any>): String = when (col.family) {
        PostgresDatasetTypeFamily.INTEGER -> {
            val longs = values.map { (it as Number).toLong() }
            parameters.bind(SqlParameter.Array("int8", longs))
        }
        PostgresDatasetTypeFamily.BOOLEAN -> parameters.bind(SqlParameter.Array("bool", values))
        else -> parameters.bind(SqlParameter.Array("text", values.map(Any::toString)))
    }
}
