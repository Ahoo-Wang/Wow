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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.clickhouse.ClickHouseClients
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
import me.ahoo.wow.query.backend.tieBreakerDirection
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryViolation
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * The ClickHouse dataset backend: binds each declared dataset to the table
 * or view its storage binding names ([ClickHouseDatasetStorage]), with the facts [ClickHouseQuerySchemaAdapter] reads
 * from `system.columns`. A host builds one over the client-v2 [client] the Sink writes with.
 */
@ExperimentalWowApi
class ClickHouseDatasetBindings @JvmOverloads constructor(
    private val client: Client,
    private val options: ClickHouseDatasetOptions = ClickHouseDatasetOptions(),
    /** What the tables of its datasets hold: the Sink's tables of the node's Manifest; none known by default. */
    private val sources: QueryDatasetSources = QueryDatasetSources.NONE,
) : CachedQueryBindings<QueryDataset>(QueryDataset::name), QueryDatasetSources by sources {
    private val executor = ClickHouseExecutor(
        client,
        options.settings,
        killTimeoutMillis = ClickHouseClients.socketTimeoutMillis(client)
            ?.let { minOf(it, ClickHouseExecutor.KILL_TIMEOUT_MILLIS) }
            ?: ClickHouseExecutor.KILL_TIMEOUT_MILLIS,
    )

    override fun createBinding(key: QueryDataset): QueryBackendBinding<QueryBackend> {
        val storage = ClickHouseDatasetStorage.of(key, options.database)
        val metadata = ClickHouseTableMetadata(options.metadataTtl) { executor.table(storage.database, storage.table) }
        val access = key.scope.access?.let { bound ->
            val state = ClickHouseSinkSchema.stateOf(bound.aggregate)
            val columns = ClickHouseTableMetadata(options.metadataTtl) { executor.table(options.database, state) }
            ClickHouseDatasetAccess(key, options.database, columns)
        }
        return QueryBackendBinding(
            ClickHouseDatasetQueryBackend(key, storage, executor, metadata, access),
            ClickHouseQuerySchemaAdapter(key, storage, metadata),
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
 * instants. A list and an offset page end their sort with the dataset's identity, so ties page stably; a keyset page
 * orders by the cursor sort, whose fields are non-`Nullable` scalar columns (the only ones
 * granted cursor sort), and reads each row's position from extra columns: a date as epoch milliseconds, a decimal as
 * its exact text, anything else as its JSON value.
 */
@ExperimentalWowApi
internal class ClickHouseDatasetQueryBackend internal constructor(
    val dataset: QueryDataset,
    private val storage: ClickHouseDatasetStorage,
    private val executor: ClickHouseExecutor,
    private val metadata: ClickHouseTableMetadata,
    /** The current access records of the aggregate the dataset is bound to; null for a dataset bound to none. */
    private val access: ClickHouseDatasetAccess? = null,
) : QueryBackend {
    override val aggregateType: AggregateType = dataset.name
    override val cursorPositions: CursorPositionCodec = CursorPositionCodec.JSON
    private val fields: List<String> = dataset.declaration.fields.keys.map(QueryField<*>::path)

    /** The dataset's table, `_state`'s columns read too when the dataset is bound to an aggregate. */
    private suspend fun table(): ClickHouseTable {
        access?.load()
        return metadata.table()
    }

    override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = flow {
        val select = Select(query, table())
        emitAll(executor.rows(select.records(query.query.limit, 0), query.timeout).map(select::record))
    }

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage {
        val table = table()
        val select = Select(query, table)
        return when (window) {
            is PageWindow.Offset -> coroutineScope {
                val total = if (window.withTotal) {
                    async { count(query, query.query.filter, window.totalLimit, table) }
                } else {
                    null
                }
                val rows = executor.all(select.records(window.limit, window.offset), query.timeout)
                BackendPage(rows.map(select::record), total?.await())
            }
            is PageWindow.Keyset -> {
                val rows = executor.all(select.keyset(window), query.timeout)
                val positions = rows.map(select::position)
                BackendPage(rows.map(select::record), positions = positions)
            }
        }
    }

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long =
        count(query, query.query.filter, query.query.limit, table())

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> = flow {
        val table = table()
        emitAll(
            executor.rows(
                ClickHouseAggregationCompiler(query, table, source(table), access).compile(window),
                query.timeout
            )
        )
    }

    /** The matches of [filter], counting no more than `limit + 1` of them when [limit] is set. */
    private suspend fun count(
        admitted: AdmittedQuery<*>,
        filter: FilterExpression,
        limit: Int?,
        table: ClickHouseTable
    ): Long {
        val parameters = SqlParameters()
        val where = ClickHouseFilterCompiler(admitted, table, parameters, access).compile(filter)
        val matches = "SELECT 1 FROM ${source(table)} WHERE $where"
        val sql = if (limit == null) {
            "SELECT count() AS total FROM ${source(table)} WHERE $where"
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
        private val filters = ClickHouseFilterCompiler(admitted, table, parameters, access)
        private val columns = columns(query.projection)
        private val sort: List<Pair<TypedColumn, Sort.Direction>> = query.sort.map {
            filters.columnOf(it.field) to it.direction
        }
        private val positionAliases: List<String> = sort.indices.map { table.ownName("__position$it") }

        /** The one column a statement selects when the projection keeps none: a `SELECT` lists at least one. */
        private val placeholder: String? = if (columns.isEmpty()) table.ownName("__record") else null

        /**
         * A list or an offset page, its sort ended by the dataset's identity when the sort lacks it:
         * rows that tie on the sort keep one order from page to page. A dataset without an identity has no unique
         * key to end it with.
         */
        fun records(limit: Int?, offset: Long): ClickHouseStatement =
            statement(filters.compile(query.filter), limit, offset, order = sort + tieBreaker())

        private fun tieBreaker(): List<Pair<TypedColumn, Sort.Direction>> {
            val identity = dataset.identity?.let { table.column(it.path) } ?: return emptyList()
            return if (sort.any { (column, _) -> column.name == identity.name }) {
                emptyList()
            } else {
                listOf(identity to query.sort.tieBreakerDirection())
            }
        }

        fun keyset(window: PageWindow.Keyset): ClickHouseStatement {
            val after = window.after?.let { position ->
                if (position.values.size != sort.size) throw QueryExecutionException("Cursor does not match its sort.")
                after(position.values)
            }
            val where = listOfNotNull(filters.compile(query.filter), after).joinToString(" AND ") { "($it)" }
            return statement(where, window.limit, 0, positions = true)
        }

        /**
         * [row] as the dataset returns it: the projected columns, without the columns this statement selected for
         * itself. A keyset page reads its [position] first.
         */
        fun record(row: ObjectNode): ObjectNode {
            placeholder?.let(row::remove)
            positionAliases.forEach(row::remove)
            return row
        }

        fun position(row: ObjectNode): CursorPosition =
            CursorPosition(positionAliases.map { alias -> row.get(alias).positionValue() })

        private fun statement(
            where: String,
            limit: Int?,
            offset: Long,
            positions: Boolean = false,
            order: List<Pair<TypedColumn, Sort.Direction>> = sort,
        ): ClickHouseStatement {
            val selected = columns.map(::quoteIdentifier) + if (positions) {
                sort.mapIndexed { index, (column, _) ->
                    "${positionExpression(column)} AS ${quoteIdentifier(positionAliases[index])}"
                }
            } else {
                emptyList()
            } + listOfNotNull(placeholder?.let { "1 AS ${quoteIdentifier(it)}" })
            val sql = buildString {
                append("SELECT ").append(selected.joinToString(", "))
                append(" FROM ").append(source(table))
                append(" WHERE ").append(where)
                if (order.isNotEmpty()) {
                    val terms = order.map { (column, direction) -> ordered(column.compared, direction) }
                    append(" ORDER BY ").append(terms.joinToString(", "))
                }
                limit?.let { append(" LIMIT ").append(it) }
                if (offset > 0) append(" OFFSET ").append(offset)
            }
            return parameters.statement(sql)
        }

        /** Rows strictly after [values] in the sort: the first differing field decides, as a tuple comparison would. */
        private fun after(values: List<Any?>): String = sort.indices.joinToString(" OR ") { index ->
            buildList {
                repeat(index) { equal ->
                    add("${sort[equal].first.compared} = ${bound(equal, values[equal])}")
                }
                val (column, direction) = sort[index]
                val operator = if (direction == Sort.Direction.ASC) ">" else "<"
                add("${column.compared} $operator ${bound(index, values[index])}")
            }.joinToString(" AND ", "(", ")")
        }

        private fun bound(index: Int, value: Any?): String {
            if (value == null) throw QueryExecutionException("Cursor position holds a null value.")
            val column = sort[index].first
            if (!column.temporal) return filters.bind(column, value)
            // An instant is its exact UTC text ([positionExpression]); anything else is no position of this backend.
            if (value !is String) throw QueryViolation.InvalidCursor.rejection()
            val text = parameters.bind(value, "String")
            return if (column.family == ClickHouseTypeFamily.DATE) {
                "toDate32($text)"
            } else {
                "toDateTime64($text, ${column.scale}, 'UTC')"
            }
        }

        /** The included fields, or every declared one when the projection includes none, less the excluded ones. */
        private fun columns(projection: Projection): List<String> {
            val included = if (projection.include.isEmpty()) fields else projection.include.map(admitted::physicalPath)
            return included - projection.exclude.map(admitted::physicalPath).toSet()
        }
    }

    private companion object {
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
