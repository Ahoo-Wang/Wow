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
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.sink.AccessColumns
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.dataset.DatasetAccessPlan
import me.ahoo.wow.query.dataset.DatasetAccessSql
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.SourceGrant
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
 * - A source the view rolls up has the access records of every row a group adds up in one column ([GroupAccess]): the
 *   same rules apply, its predicate holding only where it holds of each of them.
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
            accessState: StateRead = StateRead.NotNeeded,
            filter: FilterExpression = (admitted.query as? me.ahoo.wow.api.query.FilterCapable<*>)?.filter ?: MatchAllFilter,
            postConditions: (ClickHouseFilterCompiler) -> List<String> = { emptyList() },
            postFloatGuards: (ClickHouseTable, ClickHouseFilterCompiler) -> List<Pair<TypedColumn, String>> = { _, _ ->
                emptyList()
            },
            postPredicateGuards: (ClickHouseTable, ClickHouseFilterCompiler) -> List<Pair<String, String>> = { _, _ ->
                emptyList()
            },
        ): ClickHouseAccessPlan {
            val accessPlan = DatasetAccessPlan.of(dataset, admitted, filter)
            if (accessPlan.isEmpty) {
                val compiler = ClickHouseFilterCompiler(admitted, table, parameters, access, accessState)
                val where = ClickHouseFloatGuards.compileGuarded(
                    compiler,
                    filter,
                    postConditions = postConditions(compiler),
                    postGuards = postFloatGuards(table, compiler),
                    postPredicateGuards = postPredicateGuards(table, compiler),
                )
                return ClickHouseAccessPlan(baseSource, table, where, hasMaskedColumns = false)
            }
            val withGuards = mutableListOf<Pair<String, String>>()
            val guardRefsByAlias = linkedMapOf<String, String>()
            accessPlan.masks.forEach { (source, grant) ->
                compileMaskGuard(source, grant, table, parameters)?.let { expr ->
                    val alias = ClickHouseSql.identifier(table.ownName("_wow_g_${withGuards.size}"))
                    withGuards += alias to expr
                    guardRefsByAlias[source.alias] = alias
                }
            }
            val rowConditions = accessPlan.rows.map { (source, grant) ->
                compileRowCondition(source, grant, table, parameters)
            }
            if (guardRefsByAlias.isEmpty()) {
                val compiler = ClickHouseFilterCompiler(admitted, table, parameters, access, accessState)
                val where = ClickHouseFloatGuards.compileGuarded(
                    compiler,
                    accessPlan.residual,
                    gatePrefix = rowConditions,
                    postConditions = postConditions(compiler),
                    postGuards = postFloatGuards(table, compiler),
                    postPredicateGuards = postPredicateGuards(table, compiler),
                )
                return ClickHouseAccessPlan(baseSource, table, where, hasMaskedColumns = false)
            }
            return buildMaskedPlan(
                dataset = dataset!!,
                admitted = admitted,
                table = table,
                baseSource = baseSource,
                parameters = parameters,
                access = access,
                accessState = accessState,
                sources = accessPlan.masks.map { it.first },
                withGuards = withGuards,
                guardRefsByAlias = guardRefsByAlias,
                rowConditions = rowConditions,
                remainingFilter = accessPlan.residual,
                postConditions = postConditions,
                postFloatGuards = postFloatGuards,
                postPredicateGuards = postPredicateGuards,
            )
        }

        private fun buildMaskedPlan(
            dataset: QueryDataset,
            admitted: AdmittedQuery<*>,
            table: ClickHouseTable,
            baseSource: String,
            parameters: SqlParameters,
            access: ClickHouseDatasetAccess?,
            accessState: StateRead,
            sources: List<QueryDatasetAccessSource>,
            withGuards: List<Pair<String, String>>,
            guardRefsByAlias: Map<String, String>,
            rowConditions: List<String>,
            remainingFilter: FilterExpression,
            postConditions: (ClickHouseFilterCompiler) -> List<String>,
            postFloatGuards: (ClickHouseTable, ClickHouseFilterCompiler) -> List<Pair<TypedColumn, String>>,
            postPredicateGuards: (ClickHouseTable, ClickHouseFilterCompiler) -> List<Pair<String, String>>,
        ): ClickHouseAccessPlan {
            val maskedFields = linkedSetOf<String>()
            val projectedFields = dataset.declaration.fields.keys.map(QueryField<*>::path)
            val projections = projectedFields.map { colName ->
                val activeGuards = sources.mapNotNull { source ->
                    if (colName in source.dependentColumns) guardRefsByAlias[source.alias] else null
                }
                val quoted = ClickHouseSql.identifier(colName)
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
            val effectiveTable = maskedTable(table, projectedFields.toSet(), maskedFields)
            val compiler = ClickHouseFilterCompiler(
                admitted,
                effectiveTable,
                parameters,
                access,
                accessState,
                allowInlinedAccess = false,
            )
            val extraConditions = postConditions(compiler)
            val extraGuards = postFloatGuards(effectiveTable, compiler)
            val extraPredicateGuards = postPredicateGuards(effectiveTable, compiler)
            val hasFloatGuards = extraGuards.isNotEmpty() ||
                extraPredicateGuards.isNotEmpty() ||
                ClickHouseFloatGuards.floatColumnsIn(compiler, remainingFilter).isNotEmpty()
            val innerWhere = DatasetAccessSql.combineAnd(rowConditions, SqlAccessDialect.CLICKHOUSE)
            // When outer float guards are active alongside row-access restrictions, project the row gate so predicate
            // pushdown can never evaluate a throwIf guard on a row the caller is not allowed to see (#10747).
            val rowGateAlias = if (hasFloatGuards && rowConditions.isNotEmpty()) {
                ClickHouseSql.identifier(table.ownName("_wow_row_ok"))
            } else {
                null
            }
            val withEntries = withGuards.map { (alias, expr) -> "ifNull($expr, 0) AS $alias" } +
                listOfNotNull(rowGateAlias?.let { "ifNull($innerWhere, 0) AS $it" })
            val selectEntries = listOfNotNull(rowGateAlias) + projections
            val innerPredicate = rowGateAlias ?: innerWhere
            val fromSource = "(WITH ${withEntries.joinToString(", ")} " +
                "SELECT ${selectEntries.joinToString(", ")} FROM $baseSource WHERE $innerPredicate)"
            val outerWhere = ClickHouseFloatGuards.compileGuarded(
                compiler,
                remainingFilter,
                gatePrefix = listOfNotNull(rowGateAlias),
                postConditions = extraConditions,
                postGuards = extraGuards,
                postPredicateGuards = extraPredicateGuards,
            )
            return ClickHouseAccessPlan(fromSource, effectiveTable, outerWhere, hasMaskedColumns = true)
        }

        private fun compileMaskGuard(
            source: QueryDatasetAccessSource,
            grant: SourceGrant,
            table: ClickHouseTable,
            parameters: SqlParameters,
        ): String? {
            val access = hiddenAccessOf(source, table)
            val compiledPredicate = when (grant) {
                SourceGrant.Trusted, SourceGrant.Denied -> null
                is SourceGrant.Restricted -> access.compile(grant.predicate, parameters)
            }
            return DatasetAccessSql.maskGuardOf(
                grant,
                access.rawNullable,
                access.raw,
                compiledPredicate,
                SqlAccessDialect.CLICKHOUSE,
            )
        }

        private fun compileRowCondition(
            source: QueryDatasetAccessSource,
            grant: SourceGrant,
            table: ClickHouseTable,
            parameters: SqlParameters,
        ): String {
            val access = hiddenAccessOf(source, table)
            val compiledPredicate = when (grant) {
                SourceGrant.Trusted, SourceGrant.Denied -> null
                is SourceGrant.Restricted -> access.compile(grant.predicate, parameters)
            }
            return DatasetAccessSql.rowConditionOf(
                source,
                grant,
                access.rawNullable,
                access.raw,
                compiledPredicate,
                SqlAccessDialect.CLICKHOUSE,
            )
        }

        /**
         * How [table] holds the access of [source]: a row's own, in columns of the names it gives, or that of each row a
         * rollup's group adds up. A view that holds neither is refused, whatever the predicate.
         */
        private fun hiddenAccessOf(source: QueryDatasetAccessSource, table: ClickHouseTable): HiddenAccess {
            val raw = source.rawAccessColumn
            val prefix = source.accessColumnPrefix
            if (raw == null || prefix == null) {
                throw DatasetAccessSql.missingAccessColumn(table.qualifiedName, source.alias, raw ?: "raw/prefix")
            }
            return table.columns[raw]?.let { RowAccess(table, prefix, it) }
                ?: GroupAccess.of(table, prefix)
                ?: throw DatasetAccessSql.missingAccessColumn(table.qualifiedName, source.alias, raw)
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

/** The access of a governed source in a row of a dataset's view, as [DatasetAccessSql] composes it. */
private interface HiddenAccess {
    /** `NULL` where a left join matched nothing, `''` where the source recorded no access, and another text otherwise. */
    val raw: String

    /** Whether [raw] can be `NULL`. */
    val rawNullable: Boolean

    /** Whether [predicate], one that neither grants nor denies every row, holds of the access. */
    fun compile(predicate: FilterExpression, parameters: SqlParameters): String
}

/** The access record of the one row a source brings in, in columns of the view: the raw text and each attribute. */
private class RowAccess(
    private val table: ClickHouseTable,
    private val prefix: String,
    private val column: TypedColumn,
) : HiddenAccess {
    override val raw: String = ClickHouseSql.identifier(column.name)
    override val rawNullable: Boolean = column.nullable

    override fun compile(predicate: FilterExpression, parameters: SqlParameters): String =
        AccessPredicates(parameters, table, prefix, column.name).compile(predicate)
}

/**
 * The access records of the rows a group of a rolled-up source adds up, in the view's one column `<prefix>_records`: an
 * array of tuples, whose parts are the source's own access columns (`access`, `access_<name>`). What the group comes
 * to is a value of all of its rows, so a predicate holds where it holds of every record, each tested as a whole:
 * attribute by attribute, over all of them, one record's department would vouch for another's region. A record of no
 * access makes [raw] empty. The array is empty, never `NULL`, where a left join matched nothing, and [raw] is `NULL`.
 */
private class GroupAccess(
    table: ClickHouseTable,
    private val prefix: String,
    column: String,
    private val parts: List<ClickHouseColumn>,
) : HiddenAccess {
    private val records = ClickHouseSql.identifier(column)

    /** One record as a table's one row; no field of a dataset has its columns' names, so a test of it reads no other. */
    private val record = ClickHouseTable(
        table.database,
        table.name,
        table.engine,
        parts.map { ClickHouseColumn(prefix + it.name, it.type) },
    )

    override val raw: String = "if(empty($records), NULL, if(has(${valuesOf(RAW)}, ''), '', '1'))"
    override val rawNullable: Boolean = true

    override fun compile(predicate: FilterExpression, parameters: SqlParameters): String {
        val holds = AccessPredicates(parameters, record, prefix + AccessColumns.PREFIX, prefix + RAW).compile(predicate)
        val names = record.columns.keys.joinToString(", ") { ClickHouseSql.identifier(it) }
        // A comparison with a NULL holds of no record.
        return "arrayAll(($names) -> ifNull($holds, 0), ${parts.joinToString(", ") { valuesOf(it.name) }})"
    }

    /** The values of [part] in all of the records, in their order. */
    private fun valuesOf(part: String): String = "tupleElement($records, ${ClickHouseSql.literal(part)})"

    companion object {
        private const val RAW = "access"
        private const val RECORDS = "_records"
        private const val ARRAY = "Array(Tuple("
        private const val END = "))"

        /** The records [table] holds under [prefix]; null when it has none, or a column of that name and another type. */
        fun of(table: ClickHouseTable, prefix: String): GroupAccess? {
            val column = table.columns[prefix + RECORDS]?.takeIf { it.type.startsWith(ARRAY) && it.type.endsWith(END) }
                ?: return null
            // No type of an access column (`Nullable(String)`, `Array(Int64)`) holds a comma.
            val parts = column.type.removePrefix(ARRAY).removeSuffix(END).split(", ")
                .map { ClickHouseColumn(it.substringBefore(' '), it.substringAfter(' ')) }
            return GroupAccess(table, prefix, column.name, parts).takeIf { parts.any { part -> part.name == RAW } }
        }
    }
}
