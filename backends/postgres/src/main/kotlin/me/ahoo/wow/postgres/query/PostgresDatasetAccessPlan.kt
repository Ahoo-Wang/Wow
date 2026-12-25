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
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.FALSE
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.TRUE
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.escapeLike
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.holdsNul
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.dataset.DatasetAccessPlan
import me.ahoo.wow.query.dataset.DatasetAccessSql
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.SourceGrant
import me.ahoo.wow.query.dataset.SqlAccessDialect
import me.ahoo.wow.query.schema.QueryViolation

internal typealias PostgresPostFloatGuards =
    (PostgresDatasetTable, PostgresDatasetFilterCompiler) -> List<Pair<PostgresDatasetColumn, String>>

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
                .filter(DatasetAccessSql::isMaskSource)
                .flatMapTo(LinkedHashSet()) { it.dependentColumns }
            return if (maskedFields.isEmpty()) table else maskedTable(table, maskedFields)
        }

        @Suppress("LongParameterList")
        fun of(
            dataset: QueryDataset,
            admitted: AdmittedQuery<*>,
            table: PostgresDatasetTable,
            parameters: SqlParameters,
            filter: FilterExpression = (admitted.query as? me.ahoo.wow.api.query.FilterCapable<*>)?.filter
                ?: MatchAllFilter,
            tableAlias: String? = null,
            postConditions: List<String> = emptyList(),
            postFloatGuards: PostgresPostFloatGuards = { _, _ -> emptyList() },
        ): PostgresDatasetAccessPlan {
            val accessPlan = DatasetAccessPlan.of(dataset, admitted, filter)
            if (accessPlan.isEmpty) {
                return plainPlan(
                    dataset, admitted, table, parameters, null, filter, tableAlias, postConditions, postFloatGuards,
                )
            }
            // Bind LATERAL mask guards first, inner WHERE row conditions second, outer WHERE third, matching exact
            // left-to-right SQL parameter order.
            val lateralGuards = ArrayList<Pair<String, String>>()
            val guardColsByAlias = LinkedHashMap<String, String>()
            for ((source, grant) in accessPlan.masks) {
                val guardExpr = compileMaskGuard(source, grant, table, parameters)
                if (guardExpr != null) {
                    val guardCol = "_wow_g_${lateralGuards.size}"
                    lateralGuards += guardCol to guardExpr
                    guardColsByAlias[source.alias] = "_wow_g.$guardCol"
                }
            }
            val compileRows = {
                accessPlan.rows.map { (source, grant) -> compileRowCondition(source, grant, table, parameters) }
            }
            if (guardColsByAlias.isEmpty()) {
                return plainPlan(
                    dataset, admitted, table, parameters, compileRows, accessPlan.residual,
                    tableAlias, postConditions, postFloatGuards,
                )
            }
            val rowConditions = compileRows()
            return buildMaskedPlan(
                dataset = dataset,
                admitted = admitted,
                table = table,
                parameters = parameters,
                maskSources = accessPlan.masks.map { it.first },
                lateralGuards = lateralGuards,
                guardColsByAlias = guardColsByAlias,
                rowConditions = rowConditions,
                remainingFilter = accessPlan.residual,
                tableAlias = tableAlias,
                postConditions = postConditions,
                postFloatGuards = postFloatGuards,
            )
        }

        @Suppress("LongParameterList")
        private fun plainPlan(
            dataset: QueryDataset,
            admitted: AdmittedQuery<*>,
            table: PostgresDatasetTable,
            parameters: SqlParameters,
            compileRowConditions: (() -> List<String>)?,
            remainingFilter: FilterExpression,
            tableAlias: String?,
            postConditions: List<String>,
            postFloatGuards: PostgresPostFloatGuards,
        ): PostgresDatasetAccessPlan {
            val probeCompiler = PostgresDatasetFilterCompiler(admitted, table, parameters, tableAlias)
            val probeGuards = postFloatGuards(table, probeCompiler)
            val (nonFloatFilter, floatFilter) = probeCompiler.splitFloatConjuncts(remainingFilter)
            val hasRaisingGuards = probeGuards.isNotEmpty() || probeCompiler.floatColumnsIn(floatFilter).isNotEmpty()
            if (!table.isView || !hasRaisingGuards) {
                val baseFrom = tableAlias?.let { "${table.qualifiedName} AS $it" } ?: table.qualifiedName
                val where = probeCompiler.compileGuarded(
                    remainingFilter,
                    compileRowConditions = compileRowConditions,
                    postConditions = postConditions,
                    postGuards = probeGuards,
                )
                return PostgresDatasetAccessPlan(
                    fromSource = baseFrom,
                    effectiveTable = table,
                    where = where,
                    hasMaskedColumns = false,
                )
            }
            // OFFSET 0 prevents PostgreSQL from inlining an ordinary view and pushing raising non-finite guards below
            // the view's JOIN / WHERE onto excluded base rows, while keeping row-access and non-float filters inside
            // the view scan so tenant isolation and base indexes still push down (#11163).
            val innerCompiler = PostgresDatasetFilterCompiler(admitted, table, parameters)
            val innerParts = buildList {
                compileRowConditions?.invoke()?.let(::addAll)
                if (nonFloatFilter !== MatchAllFilter) add(innerCompiler.compile(nonFloatFilter))
            }
            val innerWhere = if (innerParts.isEmpty()) {
                ""
            } else {
                " WHERE ${DatasetAccessSql.combineAnd(innerParts, SqlAccessDialect.POSTGRES)}"
            }
            val projections = dataset.declaration.fields.keys.joinToString(", ") { table.column(it.path).quoted }
            val alias = tableAlias ?: "_wow_view"
            val fromSource = "(SELECT $projections FROM ${table.qualifiedName}$innerWhere OFFSET 0) AS $alias"
            val outerCompiler = PostgresDatasetFilterCompiler(admitted, table, parameters, alias)
            val where = outerCompiler.compileGuarded(
                floatFilter,
                compileRowConditions = null,
                postConditions = postConditions,
                postGuards = probeGuards,
            )
            return PostgresDatasetAccessPlan(
                fromSource = fromSource,
                effectiveTable = table,
                where = where,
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
            postConditions: List<String>,
            postFloatGuards: PostgresPostFloatGuards,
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
            val effectiveTable = maskedTable(table, maskedFields)
            val alias = tableAlias ?: "_wow_masked"
            val compiler = PostgresDatasetFilterCompiler(admitted, effectiveTable, parameters, alias)
            val extraGuards = postFloatGuards(effectiveTable, compiler)
            val (nonFloatFilter, floatFilter) = compiler.splitFloatConjuncts(remainingFilter)
            val hasFloatGuards = extraGuards.isNotEmpty() || compiler.floatColumnsIn(floatFilter).isNotEmpty()
            // OFFSET 0 prevents PostgreSQL from flattening the subquery and reordering an outer failing guard ahead of
            // a row-access restriction or ordinary view join/filter (which would leak hidden/excluded rows as 500s).
            val fenced = hasFloatGuards && (rowConditions.isNotEmpty() || table.isView)
            val (innerFilter, outerNonFloat) = if (fenced) {
                splitUnmaskedConjuncts(nonFloatFilter, admitted, maskedFields)
            } else {
                MatchAllFilter to nonFloatFilter
            }
            val innerCompiler = PostgresDatasetFilterCompiler(admitted, table, parameters)
            val innerFilterSql = if (innerFilter === MatchAllFilter) null else innerCompiler.compile(innerFilter)
            val innerWhere = DatasetAccessSql.combineAnd(
                rowConditions + listOfNotNull(innerFilterSql),
                SqlAccessDialect.POSTGRES,
            )
            val lateralSelect = lateralGuards.joinToString(", ") { (col, expr) -> "$expr AS $col" }
            val fence = if (fenced) " OFFSET 0" else ""
            val fromSource = "(SELECT ${projections.joinToString(", ")} FROM ${table.qualifiedName} " +
                "CROSS JOIN LATERAL (SELECT $lateralSelect) AS _wow_g WHERE $innerWhere$fence) AS $alias"
            val outerFilter = combineAnd(listOf(outerNonFloat, floatFilter).filter { it !== MatchAllFilter })
            val outerWhere = compiler.compileGuarded(
                outerFilter,
                postConditions = postConditions,
                postGuards = extraGuards,
            )
            return PostgresDatasetAccessPlan(fromSource, effectiveTable, outerWhere, hasMaskedColumns = true)
        }

        private fun splitUnmaskedConjuncts(
            filter: FilterExpression,
            admitted: AdmittedQuery<*>,
            maskedFields: Set<String>,
        ): Pair<FilterExpression, FilterExpression> {
            val conjuncts = ArrayList<FilterExpression>()
            flattenAnd(filter, conjuncts)
            val (outer, inner) = conjuncts.partition { referencesMasked(it, admitted, maskedFields) }
            return combineAnd(inner) to combineAnd(outer)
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

        private fun referencesMasked(
            filter: FilterExpression,
            admitted: AdmittedQuery<*>,
            maskedFields: Set<String>,
        ): Boolean = when (filter) {
            MatchAllFilter, MatchNoneFilter -> false
            is AndFilter -> filter.operands.any { referencesMasked(it, admitted, maskedFields) }
            is OrFilter -> filter.operands.any { referencesMasked(it, admitted, maskedFields) }
            is NorFilter -> filter.operands.any { referencesMasked(it, admitted, maskedFields) }
            is IdFilter, is IdsFilter, is TenantIdFilter, is OwnerIdFilter, is SpaceIdFilter ->
                admitted.systemPath(filter) in maskedFields
            is ExpressionFilter -> expressionReferencesMasked(filter.expression, admitted, maskedFields)
            is FieldPredicate -> admitted.physicalPath(filter.field) in maskedFields
            else -> true
        }

        private fun expressionReferencesMasked(
            expression: AggregationExpression,
            admitted: AdmittedQuery<*>,
            maskedFields: Set<String>,
        ): Boolean = when (expression) {
            is AggregationExpression.Field -> admitted.physicalPath(expression.field) in maskedFields
            is AggregationExpression.Binary ->
                expressionReferencesMasked(expression.left, admitted, maskedFields) ||
                    expressionReferencesMasked(expression.right, admitted, maskedFields)
            is AggregationExpression.DateDiff ->
                admitted.physicalPath(expression.from) in maskedFields ||
                    admitted.physicalPath(expression.to) in maskedFields
            is AggregationExpression.Constant -> false
        }

        private fun compileMaskGuard(
            source: QueryDatasetAccessSource,
            grant: SourceGrant,
            table: PostgresDatasetTable,
            parameters: SqlParameters,
        ): String? {
            val (_, prefix, rawColumn) = resolveSourceColumns(source, table)
            val compiledPredicate = when (grant) {
                SourceGrant.Trusted, SourceGrant.Denied -> null
                is SourceGrant.Restricted -> PostgresAccessPredicates(parameters, table, prefix, rawColumn)
                    .compile(grant.predicate)
            }
            return DatasetAccessSql.maskGuardOf(
                grant,
                rawColumn.mayHoldNull,
                rawColumn.quoted,
                compiledPredicate,
                SqlAccessDialect.POSTGRES,
            )
        }

        private fun compileRowCondition(
            source: QueryDatasetAccessSource,
            grant: SourceGrant,
            table: PostgresDatasetTable,
            parameters: SqlParameters,
        ): String {
            val (_, prefix, rawColumn) = resolveSourceColumns(source, table)
            val compiledPredicate = when (grant) {
                SourceGrant.Trusted, SourceGrant.Denied -> null
                is SourceGrant.Restricted -> PostgresAccessPredicates(parameters, table, prefix, rawColumn)
                    .compile(grant.predicate)
            }
            return DatasetAccessSql.rowConditionOf(
                source,
                grant,
                rawColumn.mayHoldNull,
                rawColumn.quoted,
                compiledPredicate,
                SqlAccessDialect.POSTGRES,
            )
        }

        private fun resolveSourceColumns(
            source: QueryDatasetAccessSource,
            table: PostgresDatasetTable,
        ): Triple<String, String, PostgresDatasetColumn> {
            val rawName = source.rawAccessColumn
            val prefix = source.accessColumnPrefix
            val rawColumn = rawName?.let { table.columns[it] }
            if (rawName == null || prefix == null || rawColumn == null) {
                throw DatasetAccessSql.missingAccessColumn(table.qualifiedName, source.alias, rawName ?: "raw/prefix")
            }
            return Triple(rawName, prefix, rawColumn)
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
            return PostgresDatasetTable(table.schema, table.name, adjusted, isView = table.isView)
        }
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
        is ExistsFilter -> exists(filter.field)
        else -> throw QueryViolation.StorageUnsupported("access filter [${filter.javaClass.simpleName}]").rejection()
    }

    private fun columnOf(field: QueryField<*>): PostgresDatasetColumn {
        val name = columnPrefix + field.path
        return table.columns[name] ?: throw QueryViolation.StorageUnsupported(
            "the hidden access column [$name] on ${table.qualifiedName} (raw: ${rawColumn.name})",
        ).rejection()
    }

    /**
     * Checks key presence in [rawColumn] (including explicit JSON `null` values, matching ClickHouse `JSONHas`),
     * guarding `::jsonb` casts behind a short-circuiting `CASE WHEN` so empty/NULL raw text never raises a cast error.
     */
    private fun exists(field: QueryField<*>): String {
        columnOf(field)
        if (field.path.holdsNul()) return FALSE
        val key = parameters.bind(SqlParameter.Text(field.path))
        return if (rawColumn.typeName == "jsonb") {
            "jsonb_exists(${rawColumn.quoted}, $key)"
        } else {
            "(CASE WHEN ${rawColumn.quoted} IS NOT NULL AND ${rawColumn.quoted} <> '' " +
                "THEN jsonb_exists(${rawColumn.quoted}::jsonb, $key) ELSE FALSE END)"
        }
    }

    private fun equal(field: QueryField<*>, value: Any?): String {
        val col = columnOf(field)
        if (value == null) return "${col.quoted} IS NULL"
        val bound = bindScalarOrNull(col, value) ?: return FALSE
        return if (col.array) "$bound = ANY(${col.quoted})" else "${col.compared} = $bound"
    }

    private fun within(field: QueryField<*>, values: List<Any?>): String {
        val col = columnOf(field)
        val matched = matchingValues(col, values)
        if (matched.isEmpty()) return FALSE
        val arrayParam = bindArray(col, matched)
        return if (col.array) {
            "(${col.quoted} && $arrayParam)"
        } else {
            "(${col.compared} = ANY($arrayParam))"
        }
    }

    private fun containsAll(field: QueryField<*>, values: List<Any?>): String {
        val col = columnOf(field)
        val matched = matchingValues(col, values)
        if (matched.size < values.size) return FALSE
        return if (col.array) {
            "(${col.quoted} @> ${bindArray(col, matched)})"
        } else {
            matched.joinToString(" AND ", "(", ")") { "${col.compared} = ${bindMatchedScalar(col, it)}" }
        }
    }

    private fun startsWith(field: QueryField<*>, prefix: String): String {
        val col = columnOf(field)
        if (col.family != PostgresDatasetTypeFamily.STRING && col.family != PostgresDatasetTypeFamily.STRING_ARRAY) {
            return FALSE
        }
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

    private fun matchValue(col: PostgresDatasetColumn, value: Any?): Any? = when (col.family) {
        PostgresDatasetTypeFamily.STRING, PostgresDatasetTypeFamily.STRING_ARRAY ->
            (value as? String)?.takeUnless { it.holdsNul() }
        PostgresDatasetTypeFamily.INTEGER -> when (value) {
            is Byte, is Short, is Int, is Long -> value.toLong()
            else -> null
        }
        PostgresDatasetTypeFamily.BOOLEAN -> value as? Boolean
        else -> null
    }

    private fun matchingValues(col: PostgresDatasetColumn, values: List<Any?>): List<Any> =
        values.mapNotNull { matchValue(col, it) }

    private fun bindScalarOrNull(col: PostgresDatasetColumn, value: Any): String? =
        matchValue(col, value)?.let { bindMatchedScalar(col, it) }

    private fun bindMatchedScalar(col: PostgresDatasetColumn, value: Any): String = when (col.family) {
        PostgresDatasetTypeFamily.STRING, PostgresDatasetTypeFamily.STRING_ARRAY ->
            parameters.bind(SqlParameter.Text(value as String))
        PostgresDatasetTypeFamily.INTEGER -> parameters.bind(SqlParameter.Int8(value as Long))
        PostgresDatasetTypeFamily.BOOLEAN -> parameters.bind(SqlParameter.Bool(value as Boolean))
        else -> throw QueryViolation.StorageUnsupported(
            "access column [${col.name}] of type [${col.typeName}]",
        ).rejection()
    }

    private fun bindArray(col: PostgresDatasetColumn, values: List<Any>): String = when (col.family) {
        PostgresDatasetTypeFamily.STRING, PostgresDatasetTypeFamily.STRING_ARRAY ->
            parameters.bind(SqlParameter.Array("text", values))
        PostgresDatasetTypeFamily.INTEGER -> parameters.bind(SqlParameter.Array("int8", values))
        PostgresDatasetTypeFamily.BOOLEAN -> parameters.bind(SqlParameter.Array("bool", values))
        else -> throw QueryViolation.StorageUnsupported(
            "access column [${col.name}] of type [${col.typeName}]",
        ).rejection()
    }
}
