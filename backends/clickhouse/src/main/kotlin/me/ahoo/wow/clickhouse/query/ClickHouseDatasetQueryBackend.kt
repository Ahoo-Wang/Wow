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

import com.clickhouse.client.api.Client
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ClickHouseServerVersion
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CachedQueryBindings
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.RebuildingAware
import me.ahoo.wow.query.backend.RebuildingTracker
import me.ahoo.wow.query.dataset.AggregateLogPresence
import me.ahoo.wow.query.dataset.DatasetAccessSql
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.sink.SinkCheckpoints
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tracks whether a cold-start Sink [table] is still missing while the [aggregate]'s event log already holds commits.
 *
 * Once the log reports at least one commit, that fact is remembered (logs are append-only) so the log is not queried
 * repeatedly while the Sink catches up; [markPresent] clears [rebuilding] as soon as ClickHouse reports the table.
 */
internal class ColdStartStatus(
    val table: ClickHouseTable,
    val aggregate: AggregateType,
    private val logs: AggregateLogPresence,
) {
    private val committed = AtomicBoolean(false)

    @Volatile
    var rebuilding: Boolean = false
        private set

    fun markPresent() {
        rebuilding = false
    }

    suspend fun checkMissing(): Boolean {
        val has = committed.get() || logs.hasCommits(aggregate).also { if (it) committed.set(true) }
        rebuilding = has
        return has
    }
}

/**
 * The ClickHouse dataset backend: binds each declared dataset to the table
 * or view its storage binding names ([ClickHouseDatasetStorage]), with the facts [ClickHouseQuerySchemaAdapter] reads
 * from `system.columns`. A host builds one over the client-v2 [client] the Sink writes with.
 */
class ClickHouseDatasetBindings @InternalWowApi constructor(
    private val client: Client,
    private val options: ClickHouseDatasetOptions,
    /** What the tables of its datasets hold: the Sink's tables of the node's Manifest; none known by default. */
    private val sources: QueryDatasetSources,
    /** Tells whether an aggregate's log already holds commits when a cold-start Sink table is missing. */
    private val logs: AggregateLogPresence = AggregateLogPresence.NONE,
    /** Host checkpoint lookup, used to refuse queries when a Sink table or backing object was removed. */
    private val sinkCheckpoints: SinkCheckpoints? = null,
) : CachedQueryBindings<QueryDataset>(QueryDataset::name), QueryDatasetSources by sources {
    @JvmOverloads
    constructor(
        client: Client,
        options: ClickHouseDatasetOptions = ClickHouseDatasetOptions(),
        sources: QueryDatasetSources = QueryDatasetSources.NONE,
    ) : this(client, options, sources, AggregateLogPresence.NONE, sinkCheckpoints = null)

    private val executor = ClickHouseExecutor(
        client,
        options.settings,
        killTimeoutMillis = ClickHouseExecutor.killTimeoutMillis(client),
    )
    private val guard = ClickHouseSinkTableGuard(executor, sinkCheckpoints)
    private val versionChecked = AtomicBoolean(false)

    private suspend fun checkServerVersionOnce() {
        ClickHouseServerVersion.checkOnce(versionChecked, executor::serverVersion)
    }

    override fun createBinding(key: QueryDataset): QueryBackendBinding<QueryBackend> {
        val storage = ClickHouseDatasetStorage.of(key, options.database)
        val chSources = sources as? ClickHouseDatasetSources
        val coldStart = chSources?.provisionalTable(storage)
            ?.let { ColdStartStatus(it.table, it.aggregate, logs) }
        val lineage = chSources?.lineage(storage)
        val metadata = ClickHouseTableMetadata(options.metadataTtl) {
            checkServerVersionOnce()
            val table = try {
                executor.table(storage.database, storage.table)
            } catch (missing: ClickHouseTableMissingException) {
                if (lineage != null) {
                    guard.checkMissingSinkTable(key.name, storage.database, storage.table, lineage.type)
                }
                throw missing
            }
            if (lineage != null) {
                guard.checkBackingTables(
                    key.name,
                    storage.database,
                    lineage.type,
                    lineage.alwaysBacking,
                    lineage.historyBacking,
                )
            }
            table
        }
        val access = key.scope.access?.let { bound ->
            val state = ClickHouseSinkSchema.stateOf(bound.aggregate)
            val columns = ClickHouseTableMetadata(options.metadataTtl) {
                val table = try {
                    executor.table(options.database, state)
                } catch (missing: ClickHouseTableMissingException) {
                    guard.checkMissingSinkTable(key.name, options.database, state, bound.aggregate)
                    throw missing
                }
                val historyBacking = listOf(
                    ClickHouseSinkSchema.stateEventsOf(bound.aggregate),
                    ClickHouseSinkSchema.stateViewOf(bound.aggregate),
                )
                guard.checkBackingTables(key.name, options.database, bound.aggregate, emptyList(), historyBacking)
                table
            }
            ClickHouseDatasetAccess(key, options.database, columns, storage)
        }
        return QueryBackendBinding(
            ClickHouseDatasetQueryBackend(key, storage, executor, metadata, access, options.maxOffsetWindow, coldStart),
            ClickHouseQuerySchemaAdapter(key, storage, metadata, options.maxOffsetWindow, coldStart),
        )
    }
}

/**
 * The four query primitives over one dataset's table, compiled to parameterized SQL ([ClickHouseFilterCompiler],
 * [ClickHouseAggregationCompiler]); a dataset that deduplicates reads `FINAL`. A dataset bound to an aggregate reads
 * an access policy's restriction on that aggregate's current access records, the Sink's `_state` in the database the
 * Sink writes to ([ClickHouseDatasetAccess]). Every statement runs under the
 * query's timeout as `max_execution_time`, and a count stops after `limit + 1` matches.
 *
 * A record carries the dataset's declared fields at its root, decimals exact and dates as ISO-8601
 * instants. A list and an offset page end their sort with the record's key, so ties page stably; a keyset page
 * orders by the cursor sort, whose fields are non-`Nullable` scalar columns (the only ones
 * granted cursor sort), and reads each row's position from extra columns: a date as epoch milliseconds, a decimal as
 * its exact text, anything else as its JSON value.
 */
internal class ClickHouseDatasetQueryBackend internal constructor(
    val dataset: QueryDataset,
    private val storage: ClickHouseDatasetStorage,
    private val executor: ClickHouseExecutor,
    private val metadata: ClickHouseTableMetadata,
    /** The current access records of the aggregate the dataset is bound to; null for a dataset bound to none. */
    private val access: ClickHouseDatasetAccess? = null,
    /** The furthest record an offset page may reach (`offset + limit`); `null` removes the storage bound. */
    private val maxOffsetWindow: Int? = ClickHouseDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
    /** Cold-start status shared with [ClickHouseQuerySchemaAdapter] for known Sink tables; null for other tables. */
    private val coldStart: ColdStartStatus? = null,
) : QueryBackend, RebuildingAware {
    override val aggregateType: AggregateType = dataset.name
    override val cursorPositions: CursorPositionCodec = CursorPositionCodec.JSON
    private val fields: List<String> = dataset.declaration.fields.keys.map(QueryField<*>::path)
    private val hasMaskedSources: Boolean = dataset.scope.accessSources.any(DatasetAccessSql::isMaskSource)

    override fun isRebuilding(): Boolean = coldStart?.rebuilding == true

    override suspend fun checkRebuilding(): Boolean {
        val status = coldStart ?: return false
        return try {
            table()
            status.markPresent()
            false
        } catch (_: ClickHouseTableMissingException) {
            status.checkMissing()
        }
    }

    /** The dataset's table, `_state`'s columns read too when the dataset may need a semi-join access check. */
    private suspend fun table(): ClickHouseTable {
        val resolved = metadata.table()
        if (access != null && (!access.hasInlinedAccess(resolved) || hasMaskedSources)) {
            access.load()
        }
        return resolved
    }

    /** The dataset's table, or `null` when a provisional query finds the cold-start Sink table not created yet. */
    private suspend fun tableOrMissing(query: AdmittedQuery<*>): ClickHouseTable? = try {
        table().also {
            coldStart?.markPresent()
            query.markPresent()
        }
    } catch (missing: ClickHouseTableMissingException) {
        if (!query.provisional) throw missing.unavailable()
        if (coldStart?.checkMissing() == true) {
            query.markRebuilding()
            currentCoroutineContext()[RebuildingTracker]?.markRebuilding()
        }
        null
    }

    private fun emptyPage(window: PageWindow): BackendPage = when (window) {
        is PageWindow.Offset -> BackendPage(emptyList(), total = if (window.withTotal) 0L else null)
        is PageWindow.Keyset -> BackendPage(emptyList(), positions = emptyList())
    }

    /**
     * When a query fails with ClickHouse `UNKNOWN_TABLE` (60) while cached metadata was still fresh, invalidates the
     * cache and re-runs [table] so a removed Sink table or backing object answers 409 immediately.
     */
    private suspend fun recheckAfterUnknownTable(error: Exception): Nothing {
        val failure: Throwable = if (ClickHouseFailures.codeOf(error) == ClickHouseFailures.UNKNOWN_TABLE_CODE) {
            metadata.invalidate()
            access?.invalidate()
            try {
                table()
                error
            } catch (unavailable: QueryDatasetUnavailableException) {
                unavailable
            } catch (missing: ClickHouseTableMissingException) {
                missing.unavailable()
            }
        } else {
            error
        }
        throw failure
    }

    private suspend inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // UNKNOWN_TABLE (60) triggers immediate metadata invalidation & recheck.
        error: Exception,
    ) {
        recheckAfterUnknownTable(error)
    }

    override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = flow {
        val table = tableOrMissing(query) ?: return@flow
        val select = Select(query, table)
        guarded {
            emitAll(executor.rows(select.records(query.query.limit, 0), query.timeout).map(select::record))
        }
    }

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage {
        if (window is PageWindow.Offset) requireOffsetWindow(window)
        val table = tableOrMissing(query) ?: return emptyPage(window)
        val select = Select(query, table)
        return guarded {
            when (window) {
                is PageWindow.Offset -> offsetPage(query, window, table, select)
                is PageWindow.Keyset -> {
                    val rows = executor.all(select.keyset(window), query.timeout)
                    val positions = rows.map(select::position)
                    BackendPage(rows.map(select::record), positions = positions)
                }
            }
        }
    }

    /**
     * An offset page in a single scan when [PageWindow.Offset.withTotal] is set: `count() OVER ()` carries the total on
     * each returned row, avoiding a second table scan (and a second `FINAL` merge or access semi-join). An empty page
     * at offset 0 proves the total is 0 without a count query; only an empty page past a positive offset, or a zero
     * limit, falls back to [count].
     */
    private suspend fun offsetPage(
        query: AdmittedQuery<Queryable<*>>,
        window: PageWindow.Offset,
        table: ClickHouseTable,
        select: Select,
    ): BackendPage {
        if (window.limit == 0) {
            val total = if (window.withTotal) count(query, query.query.filter, window.totalLimit, table) else null
            return BackendPage(emptyList(), total)
        }
        val rows = executor.all(select.records(window.limit, window.offset, window.withTotal), query.timeout)
        val total = if (!window.withTotal) {
            null
        } else {
            rows.firstOrNull()?.let(select::total) ?: if (window.offset == 0L) {
                0L
            } else {
                count(query, query.query.filter, window.totalLimit, table)
            }
        }
        return BackendPage(rows.map(select::record), total)
    }

    private fun requireOffsetWindow(window: PageWindow.Offset) {
        val max = maxOffsetWindow?.toLong() ?: return
        val limit = window.limit.toLong()
        if (window.offset > max - limit) {
            val end = if (window.offset <= Long.MAX_VALUE - limit) window.offset + limit else Long.MAX_VALUE
            throw QueryViolation.SizeOutOfRange("Storage", "page window", end, null, max, PAGINATION).rejection()
        }
    }

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long {
        val table = tableOrMissing(query) ?: return 0L
        return guarded { count(query, query.query.filter, query.query.limit, table) }
    }

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> = flow {
        val table = tableOrMissing(query) ?: return@flow
        guarded {
            emitAll(
                executor.rows(
                    ClickHouseAggregationCompiler(query, table, source(table), access, dataset).compile(window),
                    query.timeout
                )
            )
        }
    }

    /** The matches of [filter], counting no more than `limit + 1` of them when [limit] is set. */
    private suspend fun count(
        admitted: AdmittedQuery<*>,
        filter: FilterExpression,
        limit: Int?,
        table: ClickHouseTable
    ): Long {
        val parameters = SqlParameters()
        val plan = ClickHouseAccessPlan.of(dataset, admitted, table, source(table), parameters, access, filter)
        val matches = "SELECT 1 FROM ${plan.fromSource} WHERE ${plan.where}"
        val sql = if (limit == null) {
            "SELECT count() AS total FROM ${plan.fromSource} WHERE ${plan.where}"
        } else {
            "SELECT count() AS total FROM ($matches LIMIT ${limit.toLong() + 1})"
        }
        val row = executor.all(parameters.statement(sql), admitted.timeout).single()
        return row.get("total").longValue()
    }

    private fun source(table: ClickHouseTable): String = when (storage.deduplicate) {
        ClickHouseDatasetStorage.Deduplicate.FINAL -> "${table.qualifiedName} FINAL"
        ClickHouseDatasetStorage.Deduplicate.NONE -> table.qualifiedName
    }

    override fun toString(): String = "ClickHouseDatasetQueryBackend(${dataset.name} on ${storage.database}.${storage.table})"

    /**
     * One record query: its columns, filter and sort, and for a keyset page the position columns. The columns a
     * statement selects for itself are named apart from every column of the table, so none replaces or removes a
     * declared field of its name.
     */
    private inner class Select(private val admitted: AdmittedQuery<Queryable<*>>, private val table: ClickHouseTable) {
        private val query = admitted.query
        private val parameters = SqlParameters()
        private val plan = ClickHouseAccessPlan.of(
            dataset,
            admitted,
            table,
            source(table),
            parameters,
            access,
            query.filter,
            postFloatGuards = { _, compiler ->
                query.sort.map { compiler.columnOf(it.field) }
                    .filter { it.family == ClickHouseTypeFamily.FLOAT }
                    .distinctBy(TypedColumn::name)
                    .map { it to "Query result [${it.name}] must be finite." }
            },
        )
        private val filters = ClickHouseFilterCompiler(
            admitted,
            plan.effectiveTable,
            parameters,
            access,
            allowInlinedAccess = !plan.hasMaskedColumns,
        )
        private val columns = columns(query.projection)
        private val sort: List<Pair<TypedColumn, Sort.Direction>> = query.sort.map {
            filters.columnOf(it.field) to it.direction
        }
        private val positionAliases: List<String> = sort.indices.map { table.ownName("__position$it") }
        private val totalAlias: String = table.ownName("__total")

        /** The selected columns of a float type, a keyset page's positions among them ([ClickHouseStatement.floats]). */
        private val floats: Set<String> = buildSet {
            columns.filterTo(this) { plan.effectiveTable.columns[it]?.family == ClickHouseTypeFamily.FLOAT }
            sort.forEachIndexed { index, (column, _) ->
                if (column.family == ClickHouseTypeFamily.FLOAT) add(positionAliases[index])
            }
        }

        /** The one column a statement selects when the projection keeps none: a `SELECT` lists at least one. */
        private val placeholder: String? = if (columns.isEmpty()) table.ownName("__record") else null

        /**
         * A list or an offset page, its order made total by the record's key ([AdmittedQuery.tieBreakers]): rows that
         * tie on the sort keep one order from page to page.
         */
        fun records(limit: Int?, offset: Long, withTotal: Boolean = false): ClickHouseStatement {
            val ties = admitted.tieBreakers.map { plan.effectiveTable.column(it.field.path) to it.direction }
            return statement(plan.where, limit, offset, withTotal = withTotal, order = sort + ties)
        }

        fun keyset(window: PageWindow.Keyset): ClickHouseStatement {
            val after = window.after?.let { position ->
                if (position.values.size != sort.size) throw QueryExecutionException("Cursor does not match its sort.")
                after(position.values)
            }
            val where = listOfNotNull(plan.where, after).joinToString(" AND ") { "($it)" }
            return statement(where, window.limit, 0, positions = true)
        }

        /**
         * [row] as the dataset returns it: the projected columns, without the columns this statement selected for
         * itself. A keyset page reads its [position] first, and a counted offset page reads its [total] first.
         */
        fun record(row: ObjectNode): ObjectNode {
            placeholder?.let(row::remove)
            row.remove(totalAlias)
            positionAliases.forEach(row::remove)
            return row
        }

        fun total(row: ObjectNode): Long = row.get(totalAlias).longValue()

        fun position(row: ObjectNode): CursorPosition = CursorPosition(
            sort.mapIndexed { index, (column, _) ->
                val value = row.path(positionAliases[index])
                if (value.isDouble && !value.doubleValue().isFinite()) {
                    throw QueryExecutionException("Query result [${column.name}] must be finite.")
                }
                value.positionValue()
            },
        )

        private fun statement(
            where: String,
            limit: Int?,
            offset: Long,
            positions: Boolean = false,
            withTotal: Boolean = false,
            order: List<Pair<TypedColumn, Sort.Direction>> = sort,
        ): ClickHouseStatement {
            val selected = columns.map(::quoteIdentifier) + if (positions) {
                sort.mapIndexed { index, (column, _) ->
                    "${positionExpression(column)} AS ${quoteIdentifier(positionAliases[index])}"
                }
            } else {
                emptyList()
            } + listOfNotNull(
                if (withTotal) "count() OVER () AS ${quoteIdentifier(totalAlias)}" else null,
                placeholder?.let { "1 AS ${quoteIdentifier(it)}" },
            )
            val sql = buildString {
                append("SELECT ").append(selected.joinToString(", "))
                append(" FROM ").append(plan.fromSource)
                append(" WHERE ").append(where)
                if (order.isNotEmpty()) {
                    val terms = order.map { (column, direction) -> ordered(column.compared, direction) }
                    append(" ORDER BY ").append(terms.joinToString(", "))
                }
                limit?.let { append(" LIMIT ").append(it) }
                if (offset > 0) append(" OFFSET ").append(offset)
            }
            return parameters.statement(sql, floats)
        }

        /** Rows strictly after [values] in the sort: the first differing field decides, as a tuple comparison would. */
        private fun after(values: List<Any?>): String = sort.indices.joinToString(" OR ") { index ->
            buildList {
                repeat(index) { equal ->
                    add(position(equal, ComparisonOperator.EQ, values[equal]))
                }
                val (column, direction) = sort[index]
                val operator = if (direction == Sort.Direction.ASC) ComparisonOperator.GT else ComparisonOperator.LT
                add(position(index, operator, values[index]))
            }.joinToString(" AND ", "(", ")")
        }

        /** The column of [index] in the sort [operator] [value], its part of a cursor's position. */
        private fun position(index: Int, operator: ComparisonOperator, value: Any?): String {
            if (value == null) throw QueryExecutionException("Cursor position holds a null value.")
            val column = sort[index].first
            if (!column.temporal) return filters.comparison(column, operator, value)
            // An instant is its exact UTC text ([positionExpression]); anything else is no position of this backend.
            if (value !is String) throw QueryViolation.InvalidCursor.rejection()
            val text = parameters.bind(value, "String")
            val instant = if (column.family == ClickHouseTypeFamily.DATE) {
                "toDate32($text)"
            } else {
                "toDateTime64($text, ${column.scale}, 'UTC')"
            }
            return "${column.compared} ${ClickHouseFilterCompiler.comparison(operator)} $instant"
        }

        /** The included fields, or every declared one when the projection includes none, less the excluded ones. */
        private fun columns(projection: Projection): List<String> {
            val included = if (projection.include.isEmpty()) fields else projection.include.map(admitted::physicalPath)
            return included - projection.exclude.map(admitted::physicalPath).toSet()
        }
    }

    private companion object {
        const val PAGINATION = "pagination"

        fun positionExpression(column: TypedColumn): String {
            val quoted = quoteIdentifier(column.name)
            return when (column.family) {
                // Exact at the column's own precision, a microsecond or a nanosecond included, as the column orders.
                ClickHouseTypeFamily.DATE -> "toString($quoted)"
                ClickHouseTypeFamily.DATE_TIME -> "toString($quoted, 'UTC')"
                // Exact, as the JSON codec keeps no decimals: bound back as the column's Decimal type.
                ClickHouseTypeFamily.DECIMAL -> "toString($quoted)"
                else -> quoted
            }
        }

        /** A position value as the JSON codec keeps it: strings, booleans, longs and finite doubles. */
        fun JsonNode?.positionValue(): Any? = when {
            this == null || isNull -> null
            isString -> stringValue()
            isBoolean -> booleanValue()
            isIntegralNumber && canConvertToLong() -> longValue()
            // A UInt64 beyond a long: its exact text, bound back as the column's type.
            isIntegralNumber -> bigIntegerValue().toString()
            isNumber -> doubleValue()
            else -> throw QueryExecutionException("Cursor position must be a scalar.")
        }
    }
}
