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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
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
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.sink.AccessColumns
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.SourceGrant
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import java.util.concurrent.ConcurrentHashMap

/**
 * The access restriction of a dataset bound to an aggregate ([DatasetAccess]) on ClickHouse: one semi-join of the
 * dataset's rows on the current access records of their aggregate, which the Sink keeps in that aggregate's
 * `<ctx>__<agg>__state` in [database] (`wow.clickhouse.database`). That table holds one row per commit, replaced by
 * version, so after `FINAL` each aggregate's row is its newest commit's: its `access` column holds the attributes after
 * it as JSON text ([me.ahoo.wow.spi.access.AccessValues]), empty when it recorded none, and the Sink computes a typed
 * column of each declared attribute from it, `access_<name>` (`Nullable(T)`, or `Array(T)` for a multiple one):
 *
 * ```sql
 * (<tenant column>, <id column>) GLOBAL IN (
 *   SELECT tenant_id, aggregate_id FROM <database>.<ctx>__<agg>__state FINAL
 *   WHERE tenant_id IN (<the query's tenants>) AND access != '' AND <predicate>)
 * ```
 *
 * - The pair is the aggregate's key: an id is unique within its tenant. A tenantless dataset's rows are of the
 *   aggregates of its tenant ([Caller.DEFAULT_TENANT]), so it joins on the id alone. The tenants the query
 *   restricts its rows to at its root (the caller's scope) also restrict the records read, which the table's key
 *   orders by; a query restricted to none reads every tenant's.
 * - The predicate is read on the newest record only: `FINAL` applies the `WHERE` after it merges the rows, so an
 *   older record never grants. An aggregate without a record, or with one of no attributes, is never read.
 * - `GLOBAL IN` is always emitted together with `allow_push_predicate_ast_for_distributed_subqueries = 0` so queries
 *   against `Distributed` tables and views over `Distributed` tables never fail with 288 and never resolve `_state`
 *   against a remote shard's local table. On a view over a `Distributed` table, disabling AST pushdown keeps outer
 *   filters on the initiator (reading all shard rows before filtering); direct `Distributed` tables and local tables
 *   are unaffected. This workaround is needed through at least ClickHouse 26.8 LTS (where lazily connected shards
 *   still call `addFilters(nullptr, ...)` so pushed `GLOBAL IN` behaves as local `IN`) and may go only once the lazy
 *   shard path also ships the initiator's external table and `ClickHouseShardedAccessTest` B5 passes without it.
 * - Each comparison reads its attribute's column ([state], `_state`'s columns): `EQ` and `IN` hold of a value, or of
 *   an element of a multiple one, `CONTAINS_ALL` of all of them, `STARTS_WITH` of a string, each only of an operand of
 *   the column's type; `IS_NULL` of an attribute holding no value. The built-in `owner` and `space` have their
 *   columns too, strings read from `access` as any single attribute's. A multiple attribute's `IS_NULL`, `IS_NOT_NULL` and `IS_EMPTY` read the type of
 *   its JSON value, since an empty array column cannot tell a missing attribute (a record written before it was
 *   declared) from an empty one. A `NULL` comparison holds of no row, under `NOR` too ([ClickHouseFilterCompiler.nor]).
 * - An attribute `_state` has no column of yet (the Sink has not added one a later version declared) is refused.
 */
internal class ClickHouseDatasetAccess(
    private val dataset: QueryDataset,
    private val database: String,
    /** The columns of the aggregate's `_state`, read as the dataset's table's are, and [load]ed before a query. */
    private val state: ClickHouseTableMetadata,
    /** The dataset's own storage binding, used to detect direct pushdown onto `_state` / `_state_flat`. */
    private val storage: ClickHouseDatasetStorage? = null,
) {
    private val bound = requireNotNull(dataset.scope.access) { "Dataset [${dataset.name}] is bound to no aggregate." }
    internal val stateDatabase: String get() = database
    internal val stateTableName: String = ClickHouseSinkSchema.stateOf(bound.aggregate)
    private val source = "${ClickHouseSql.identifier(database)}.${ClickHouseSql.identifier(stateTableName)} FINAL"

    /**
     * Whether the last [load] saw `ACCESS_DENIED` (497) on `_state` while the dataset's own view carries inlined
     * access columns: queries whose predicates inline onto the view still execute, while any fallback to a
     * `_state FINAL` semi-join refuses cleanly in [compile] with 409 ([QueryDatasetUnavailableException.sinkTableUnreadable]).
     */
    @Volatile
    private var stateDenied: Boolean = false

    internal val isStateDenied: Boolean get() = stateDenied

    /**
     * Reads `_state`'s metadata and requires it to support `FINAL` before a query uses it.
     *
     * When [resolved] carries inlined access columns ([hasInlinedAccess]) and `_state` is hidden by `ACCESS_DENIED`
     * (497) — for example, a restricted account granted only `SELECT` on a `SQL SECURITY DEFINER` `_state_flat` view —
     * defers refusal to [compile] so queries whose access predicates inline onto [resolved] still succeed.
     */
    suspend fun load(
        resolved: ClickHouseTable? = null,
        isStateAccessDenied: suspend (database: String, table: String) -> Boolean = { _, _ -> false },
    ) {
        try {
            requireFinalSupport(state.table())
            stateDenied = false
        } catch (_: ClickHouseTableAccessDeniedException) {
            handleStateAccessDenied(resolved)
        } catch (missing: ClickHouseTableMissingException) {
            if (isStateAccessDenied(database, stateTableName)) {
                handleStateAccessDenied(resolved)
            } else {
                throw missing
            }
        }
    }

    private fun handleStateAccessDenied(resolved: ClickHouseTable?) {
        stateDenied = true
        if (resolved != null && hasInlinedAccess(resolved)) {
            warnDeferredFinalCheck(database, stateTableName)
            return
        }
        throw QueryDatasetUnavailableException.sinkTableUnreadable(dataset.name, database, stateTableName)
    }

    private fun requireFinalSupport(stateTable: ClickHouseTable) {
        stateTable.finalProblem()?.let { reason ->
            throw QuerySchemaValidationException(
                "Dataset [${dataset.name}] cannot read access state table ${stateTable.qualifiedName} with FINAL: $reason.",
            )
        }
    }

    /** Discards cached `_state` metadata so the next [load] checks ClickHouse immediately. */
    fun invalidate() {
        state.invalidate()
    }

    /** Whether this access binding already loads and validates [database].[table] in [load]. */
    fun targetsState(database: String, table: String): Boolean =
        this.database == database && stateTableName == table

    /**
     * Whether [table] is the bound aggregate's own current `_state` (`FINAL`) or `_state_flat` view carrying an
     * inlined `access` column and `access_*` columns directly (allowing direct pushdown without a semi-join).
     */
    fun hasInlinedAccess(table: ClickHouseTable): Boolean {
        val binding = storage ?: return false
        if (binding.database != database) return false
        val isCurrentState = binding.table == ClickHouseSinkSchema.stateFlatOf(bound.aggregate) ||
            (
                binding.table == stateTableName &&
                    binding.deduplicate == ClickHouseDatasetStorage.Deduplicate.FINAL
                )
        return isCurrentState &&
            table.columns.containsKey(RAW_COLUMN) &&
            table.columns.keys.any { it.startsWith(AccessColumns.PREFIX) }
    }

    /**
     * The restriction of [grant] on [table]: direct pushdown when [allowInlinedAccess] and [hasInlinedAccess],
     * else one semi-join against `_state FINAL`.
     */
    fun compile(
        grant: SourceGrant,
        admitted: AdmittedQuery<*>,
        table: ClickHouseTable,
        parameters: SqlParameters,
        allowInlinedAccess: Boolean = true,
    ): String {
        val predicate = when (grant) {
            SourceGrant.Trusted -> MatchAllFilter
            SourceGrant.Denied -> MatchNoneFilter
            is SourceGrant.Restricted -> grant.predicate
        }
        if (allowInlinedAccess &&
            hasInlinedAccess(table) &&
            AccessPredicates.hasColumns(predicate, table, AccessColumns.PREFIX)
        ) {
            val compiled = AccessPredicates(parameters, table, AccessColumns.PREFIX, RAW_COLUMN).compile(predicate)
            return "(`${RAW_COLUMN}` != '' AND ($compiled))"
        }
        if (stateDenied) {
            throw QueryDatasetUnavailableException.sinkTableUnreadable(dataset.name, database, stateTableName)
        }
        // A String column, as the adapter checks: compared with `aggregate_id` as it is.
        val key = ClickHouseSql.identifier(table.column(bound.id.path).name)
        val tenant = dataset.scope.tenant
        val stateTable = state.current()
        val conditions = buildList {
            if (tenant == null) {
                add("tenant_id = ${parameters.bind(Caller.DEFAULT_TENANT, STRING)}")
            } else {
                admitted.requiredTenants?.let { tenants ->
                    if (tenants.isEmpty()) {
                        return "0"
                    }
                    add(tenants.joinToString(", ", "tenant_id IN (", ")") { parameters.bind(it, STRING) })
                }
            }
            add("access != ''")
            add(AccessPredicates(parameters, stateTable, AccessColumns.PREFIX, RAW_COLUMN).compile(predicate))
        }
        // ClickHouse through at least 26.8 LTS pushes outer filters over a View-on-Distributed into ReadFromRemote as
        // raw SQL text (`HAVING ... GLOBAL IN (SELECT ...)` — even after 26.1's `arguments[1]` rewrite, lazily
        // connected shards still call `addFilters(nullptr, ...)` where `GLOBAL IN` evaluates as local `IN`), resolving
        // `_state` on each remote shard and losing rows whenever a shard holds a local table of the same name.
        // Disabling AST pushdown keeps `_state` on the initiator without affecting direct `Distributed` or local-table
        // pruning; views over `Distributed` stream unfiltered shard rows to the initiator (measured 1 -> 100 shard
        // `read_rows` on a 100-row filtered shard). Retire only once lazy shards also ship the initiator's set and B5
        // passes without this setting.
        parameters.setting(PUSH_PREDICATE_AST_SETTING, "0")
        val where = conditions.joinToString(" AND ")
        return if (tenant == null) {
            "$key GLOBAL IN (SELECT aggregate_id FROM $source WHERE $where)"
        } else {
            val tenantColumn = ClickHouseSql.identifier(table.column(tenant.path).name)
            "($tenantColumn, $key) GLOBAL IN (SELECT tenant_id, aggregate_id FROM $source WHERE $where)"
        }
    }

    internal companion object {
        private const val STRING = "String"
        private const val RAW_COLUMN = "access"
        internal const val PUSH_PREDICATE_AST_SETTING = "allow_push_predicate_ast_for_distributed_subqueries"
        private val log = KotlinLogging.logger { }
        private val deferredFinalLogged: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

        /**
         * Logs a one-time warning when backing `_state` `FINAL` verification is skipped because the account lacks
         * metadata grants (`ACCESS_DENIED` 497) on [database].[stateTable].
         */
        fun warnDeferredFinalCheck(database: String, stateTable: String) {
            if (deferredFinalLogged.add(database to stateTable)) {
                log.warn {
                    "ClickHouse account lacks metadata grants on [$database.$stateTable] (ACCESS_DENIED 497); " +
                        "skipping backing _state FINAL verification and relying on Sink DDL validation or operator DDL."
                }
            }
        }
    }
}

/**
 * Compiles an access restriction predicate (`DatasetAccess` vocabulary) against a ClickHouse table's access columns:
 * either `_state` / `_state_flat` (`access_<attr>` + `access`) or an inlined wide-table view's hidden columns
 * (`__access_<a>_<attr>` + `__access_<a>__raw`).
 */
internal class AccessPredicates(
    private val parameters: SqlParameters,
    private val table: ClickHouseTable,
    private val columnPrefix: String,
    private val rawColumn: String,
) {
    private val rawExpr: String by lazy {
        val raw = table.columns[rawColumn] ?: throw QueryViolation.StorageUnsupported(
            "the raw access column [$rawColumn], which ${table.qualifiedName} lacks",
        ).rejection()
        val quoted = if (rawColumn == "access") rawColumn else ClickHouseSql.identifier(rawColumn)
        if (raw.nullable) "ifNull($quoted, '')" else quoted
    }

    private class Attribute(val column: String, val element: TypeOf, val multiple: Boolean, val key: String)

    @Suppress("CyclomaticComplexMethod") // One branch per node of the restriction's vocabulary.
    fun compile(filter: FilterExpression): String = when (filter) {
        MatchAllFilter -> "1"
        MatchNoneFilter -> "0"
        is AndFilter -> filter.operands.joinToString(" AND ", "(", ")") { compile(it) }
        is OrFilter -> filter.operands.joinToString(" OR ", "(", ")") { compile(it) }
        is NorFilter -> ClickHouseFilterCompiler.nor(filter.operands.map(::compile))
        is EqualFilter -> holds(attributeOf(filter.field), listOf(filter.value))
        is InFilter -> holds(attributeOf(filter.field), filter.values)
        is ContainsAllFilter -> holdsAll(attributeOf(filter.field), filter.values)
        is StartsWithFilter -> startsWith(attributeOf(filter.field), filter.value)
        is IsEmptyFilter -> attributeOf(filter.field).let { attribute ->
            if (attribute.multiple) "(${jsonType(attribute)} = 'Array' AND empty(${attribute.column}))" else "0"
        }
        is IsNullFilter -> isNull(attributeOf(filter.field), true)
        is IsNotNullFilter -> isNull(attributeOf(filter.field), false)
        // Whether the row's stamp holds the attribute, a null included: its key in `access` (#7370).
        is ExistsFilter -> "JSONHas($rawExpr, ${attributeOf(filter.field).key})"
        else -> throw QueryViolation.StorageUnsupported("an access restriction's [${filter.operator}]").rejection()
    }

    /** Whether [attribute] holds one of [values], an element of it for a multiple one; of its type only. */
    private fun holds(attribute: Attribute, values: List<Any?>): String {
        val bound = operands(attribute, values).ifEmpty { return "0" }
        return if (attribute.multiple) {
            "hasAny(${attribute.column}, [${bound.joinToString(", ")}])"
        } else {
            "${attribute.column} IN (${bound.joinToString(", ")})"
        }
    }

    /** Whether [attribute] holds every one of [values]; a single-valued attribute matches only if every value equals it. */
    private fun holdsAll(attribute: Attribute, values: List<Any?>): String {
        val bound = operands(attribute, values)
        return when {
            bound.size < values.size -> "0"
            attribute.multiple -> "hasAll(${attribute.column}, [${bound.joinToString(", ")}])"
            else -> bound.joinToString(" AND ", "(", ")") { "${attribute.column} = $it" }
        }
    }

    private fun startsWith(attribute: Attribute, prefix: String): String {
        if (attribute.element != TypeOf.STRING) {
            return "0"
        }
        val bound = parameters.bind(prefix, STRING)
        return if (attribute.multiple) {
            "arrayExists(x -> startsWith(x, $bound), ${attribute.column})"
        } else {
            "startsWith(${attribute.column}, $bound)"
        }
    }

    private fun isNull(attribute: Attribute, none: Boolean): String = if (attribute.multiple) {
        "${jsonType(attribute)} ${if (none) "=" else "!="} 'Null'"
    } else {
        "${attribute.column} ${if (none) "IS NULL" else "IS NOT NULL"}"
    }

    /** [values] of [attribute]'s type, bound; a value of another valid access type holds of no value of it. */
    private fun operands(attribute: Attribute, values: List<Any?>): List<String> = values.mapNotNull { value ->
        val (type, serialized) = classifyOperand(value)
        if (type != attribute.element) return@mapNotNull null
        parameters.bind(serialized, attribute.element.parameter)
    }

    private fun classifyOperand(value: Any?): Pair<TypeOf, String> = when (value) {
        is String -> TypeOf.STRING to value
        is Byte, is Short, is Int, is Long -> TypeOf.INTEGER to value.toLong().toString()
        is Boolean -> TypeOf.BOOLEAN to value.toString()
        else -> {
            val typeName = value?.javaClass?.simpleName ?: "null"
            throw QueryViolation.StorageUnsupported("an access restriction operand of type [$typeName]").rejection()
        }
    }

    private fun jsonType(attribute: Attribute): String = "JSONType($rawExpr, ${attribute.key})"

    private fun attributeOf(field: QueryField<*>): Attribute {
        val name = columnPrefix + field.path
        val column = table.columns[name] ?: throw QueryViolation.StorageUnsupported(
            "the access attribute [${field.path}], which ${table.qualifiedName} has no column $name of yet",
        ).rejection()
        val multiple = column.type.startsWith(ARRAY)
        val element = if (multiple) column.type.removePrefix(ARRAY).removeSuffix(")") else column.baseType
        return Attribute(
            ClickHouseSql.identifier(name),
            TypeOf.ofColumn(element, column.type),
            multiple,
            parameters.bind(field.path, STRING),
        )
    }

    private enum class TypeOf(val parameter: String) {
        STRING("String"),
        INTEGER("Int64"),
        BOOLEAN("Bool"),
        ;

        companion object {
            fun ofColumn(element: String, type: String): TypeOf = entries.firstOrNull { it.parameter == element }
                ?: throw QueryViolation.StorageUnsupported("an access column of type [$type]").rejection()
        }
    }

    companion object {
        private const val STRING = "String"
        private const val ARRAY = "Array("

        /** Whether [table] has a column `[columnPrefix]<attr>` for every attribute referenced in [filter]. */
        fun hasColumns(
            filter: FilterExpression,
            table: ClickHouseTable,
            columnPrefix: String
        ): Boolean = when (filter) {
            MatchAllFilter, MatchNoneFilter -> true
            is AndFilter -> filter.operands.all { hasColumns(it, table, columnPrefix) }
            is OrFilter -> filter.operands.all { hasColumns(it, table, columnPrefix) }
            is NorFilter -> filter.operands.all { hasColumns(it, table, columnPrefix) }
            is EqualFilter -> (columnPrefix + filter.field.path) in table.columns
            is InFilter -> (columnPrefix + filter.field.path) in table.columns
            is ContainsAllFilter -> (columnPrefix + filter.field.path) in table.columns
            is StartsWithFilter -> (columnPrefix + filter.field.path) in table.columns
            is IsEmptyFilter -> (columnPrefix + filter.field.path) in table.columns
            is IsNullFilter -> (columnPrefix + filter.field.path) in table.columns
            is IsNotNullFilter -> (columnPrefix + filter.field.path) in table.columns
            is ExistsFilter -> (columnPrefix + filter.field.path) in table.columns
            else -> false
        }
    }
}
