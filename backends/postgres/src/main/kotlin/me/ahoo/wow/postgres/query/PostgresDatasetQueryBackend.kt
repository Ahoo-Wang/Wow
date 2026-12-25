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

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.postgres.CommitCheck
import me.ahoo.wow.postgres.PostgresServerVersion
import me.ahoo.wow.postgres.PostgresTimeouts
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.postgres.inReadTransaction
import me.ahoo.wow.postgres.jdbcRead
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.FALSE
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CachedQueryBindings
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.parseIsoInstantOrNull
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.VirtualThreads
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import java.sql.Array as SqlArray
import java.sql.Date as SqlDate

/**
 * The read-only PostgreSQL dataset backend: binds each declared [QueryDataset] to the table, view, or materialized
 * view its storage binding names ([PostgresDatasetStorage]), resolving columns from `pg_catalog` via
 * [PostgresDatasetSchemaAdapter]. Every query executes in a `REPEATABLE READ, READ ONLY` transaction bounded by the
 * query's timeout and cancelled on coroutine cancellation.
 */
class PostgresDatasetBindings @JvmOverloads constructor(
    private val dataSource: DataSource,
    private val options: PostgresDatasetOptions = PostgresDatasetOptions(),
    private val sources: QueryDatasetSources = QueryDatasetSources.NONE,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
) : CachedQueryBindings<QueryDataset>(QueryDataset::name), QueryDatasetSources by sources {
    @Volatile
    internal var operationTimeout: kotlin.time.Duration = PostgresTimeouts.OPERATION
        private set

    internal fun withOperationTimeout(timeout: kotlin.time.Duration): PostgresDatasetBindings = apply {
        operationTimeout = timeout
    }

    private val versionChecked = AtomicBoolean(false)
    private val metadataSource: DataSource by lazy {
        PostgresTimeouts.timed(dataSource, operationTimeout, CommitCheck.REFUSING)
    }

    private fun checkServerVersionOnce() {
        PostgresServerVersion.checkOnce(versionChecked, metadataSource, "postgres-dataset")
    }

    override fun createBinding(key: QueryDataset): QueryBackendBinding<QueryBackend> {
        val storage = PostgresDatasetStorage.of(key, options.schema)
        val metadata = PostgresDatasetTableMetadata(options.metadataTtl) {
            withTimeoutOrNull(operationTimeout) {
                dispatcher.jdbcRead {
                    // Load metadata first: checkServerVersionOnce swallows errors, so running it first would wait twice on a dead server.
                    loadTable(storage).also { checkServerVersionOnce() }
                }
            } ?: throw StorageUnavailableException(
                "Timed out reading PostgreSQL dataset [${key.name}] metadata after $operationTimeout.",
            )
        }
        return QueryBackendBinding(
            PostgresDatasetQueryBackend(key, storage, dataSource, options, metadata, dispatcher),
            PostgresDatasetSchemaAdapter(key, metadata, options.maxOffsetWindow),
        )
    }

    private fun loadTable(storage: PostgresDatasetStorage): PostgresDatasetTable =
        metadataSource.autoCommitted(readCommitted = false) { connection ->
            inReadTransaction(connection, statementMillis = null) { bound ->
                bound.prepareStatement(CATALOG_SQL).use { statement ->
                    statement.setString(1, storage.schema)
                    statement.setString(2, storage.table)
                    statement.executeQuery().use { rows ->
                        val columns = ArrayList<PostgresDatasetColumn>()
                        while (rows.next()) {
                            val relkind = rows.getString(1).single()
                            val name = rows.getString(2)
                            val typeName = rows.getString(3)
                            val isEnum = rows.getString(4) == "e"
                            val nullability = PostgresDatasetNullability.of(
                                relkind,
                                rows.getBoolean(5),
                                rows.getBoolean(6)
                            )
                            columns += PostgresDatasetColumn(name, typeName, nullability, isEnum)
                        }
                        if (columns.isEmpty()) throw PostgresTableMissingException(storage.schema, storage.table)
                        PostgresDatasetTable(storage.schema, storage.table, columns)
                    }
                }
            }
        }

    private companion object {
        /**
         * The sixth column says whether a column's `attnotnull` holds for every row a read of the relation returns: it
         * does not when the relation or a descendant of it (a partition, an inheritance child, at any depth, read with
         * it) is a foreign table, which PostgreSQL does not enforce, lacks the column's `NOT NULL` (an inheritance
         * child that dropped it before PostgreSQL 18, a parent's `NO INHERIT` one from 18), or holds it as an
         * unvalidated not-null constraint (`NOT VALID`, from 18) (#9993).
         */
        const val CATALOG_SQL =
            "SELECT c.relkind, a.attname, t.typname, t.typtype, a.attnotnull, a.attnotnull AND EXISTS (" +
                "WITH RECURSIVE tree(relid) AS (SELECT c.oid UNION " +
                "SELECT i.inhrelid FROM pg_inherits i JOIN tree ON i.inhparent = tree.relid) " +
                "SELECT 1 FROM tree JOIN pg_class d ON d.oid = tree.relid " +
                "LEFT JOIN pg_attribute da ON da.attrelid = d.oid AND da.attname = a.attname AND NOT da.attisdropped " +
                "WHERE d.relkind = 'f' OR da.attnotnull IS NOT TRUE OR EXISTS (SELECT 1 FROM pg_constraint k " +
                "WHERE k.conrelid = d.oid AND k.contype = 'n' AND k.conkey[1] = da.attnum AND NOT k.convalidated)) " +
                "FROM pg_class c " +
                "JOIN pg_namespace n ON n.oid = c.relnamespace " +
                "JOIN pg_attribute a ON a.attrelid = c.oid " +
                "JOIN pg_type t ON t.oid = a.atttypid " +
                "WHERE n.nspname = ? AND c.relname = ? " +
                "AND c.relkind IN ('r', 'p', 'v', 'm', 'f') " +
                "AND a.attnum > 0 AND NOT a.attisdropped " +
                "ORDER BY a.attnum"
    }
}

/**
 * The four query primitives over one PostgreSQL dataset table or view, compiled to parameterized SQL
 * ([PostgresDatasetFilterCompiler], [PostgresDatasetAggregationCompiler]).
 */
internal class PostgresDatasetQueryBackend(
    val dataset: QueryDataset,
    private val storage: PostgresDatasetStorage,
    private val dataSource: DataSource,
    private val options: PostgresDatasetOptions,
    private val metadata: PostgresDatasetTableMetadata,
    private val dispatcher: CoroutineDispatcher,
) : QueryBackend {
    override val aggregateType: AggregateType = dataset.name
    override val cursorPositions: CursorPositionCodec = CursorPositionCodec.EXACT
    private val fields: List<String> = dataset.declaration.fields.keys.map(QueryField<*>::path)

    private suspend fun table(): PostgresDatasetTable = try {
        metadata.table()
    } catch (missing: PostgresTableMissingException) {
        throw missing.unavailable()
    }

    override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = flow {
        val table = table()
        val select = Select(query, table)
        val statement = select.records(query.query.limit, 0)
        val rows = readTransaction(query.timeout) { connection ->
            executeList(connection, statement, options.fetchSize) { select.record(it) }
        }
        rows.forEach { emit(it) }
    }

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage {
        if (window is PageWindow.Offset) requireOffsetWindow(window)
        val table = table()
        val select = Select(query, table)
        return when (window) {
            is PageWindow.Offset -> offsetPage(query, window, table, select)
            is PageWindow.Keyset -> keysetPage(query, window, select)
        }
    }

    private suspend fun offsetPage(
        query: AdmittedQuery<Queryable<*>>,
        window: PageWindow.Offset,
        table: PostgresDatasetTable,
        select: Select,
    ): BackendPage {
        val countStatement = if (window.withTotal) {
            countStatement(query, query.query.filter, window.totalLimit?.let { it + 1L }, table)
        } else {
            null
        }
        if (window.limit == 0) {
            val total = countStatement?.let { stmt ->
                readTransaction(query.timeout) { connection -> executeCount(connection, stmt) }
            }
            return BackendPage(emptyList(), total)
        }
        val rowsStatement = select.records(window.limit, window.offset)
        return readTransaction(query.timeout) { connection ->
            val rows = executeList(connection, rowsStatement, options.fetchSize) { select.record(it) }
            val total = countStatement?.let { executeCount(connection, it) }
            BackendPage(rows, total)
        }
    }

    private suspend fun keysetPage(
        query: AdmittedQuery<Queryable<*>>,
        window: PageWindow.Keyset,
        select: Select,
    ): BackendPage {
        val statement = select.keyset(window)
        return readTransaction(query.timeout) { connection ->
            val positions = ArrayList<CursorPosition>()
            val rows = executeList(connection, statement, options.fetchSize) { row ->
                positions += select.position(row)
                select.record(row)
            }
            BackendPage(rows, positions = positions)
        }
    }

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long {
        val table = table()
        val statement = countStatement(query, query.query.filter, query.query.limit?.let { it + 1L }, table)
        return readTransaction(query.timeout) { connection -> executeCount(connection, statement) }
    }

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> = flow {
        val table = table()
        val statement = PostgresDatasetAggregationCompiler(dataset, table).compile(query, window)
        val groups = query.query.groupBy.map { it.alias }
        val metrics = query.query.metrics.map { it.alias }
        val rows = readTransaction(query.timeout) { connection ->
            executeList(connection, statement, options.fetchSize) { row ->
                nodes.objectNode().apply {
                    groups.forEachIndexed { index, alias ->
                        set(alias, row.getObject(PostgresAggregationCompiler.group(index)).toJsonNode())
                    }
                    metrics.forEachIndexed { index, alias ->
                        set(alias, row.getObject(PostgresAggregationCompiler.metric(index)).toJsonNode())
                    }
                }
            }
        }
        rows.forEach { emit(it) }
    }

    private fun countStatement(
        admitted: AdmittedQuery<*>,
        filter: FilterExpression,
        limit: Long?,
        table: PostgresDatasetTable,
    ): SqlStatement {
        val parameters = SqlParameters()
        val plan = PostgresDatasetAccessPlan.of(dataset, admitted, table, parameters, filter)
        if (limit == null) {
            return parameters.statement("SELECT count(*) FROM ${plan.fromSource} WHERE ${plan.where}")
        }
        val bound = parameters.bind(SqlParameter.Int8(limit))
        return parameters.statement(
            "SELECT count(*) FROM (SELECT 1 FROM ${plan.fromSource} WHERE ${plan.where} LIMIT $bound) AS bounded",
        )
    }

    private fun requireOffsetWindow(window: PageWindow.Offset) {
        val max = options.maxOffsetWindow?.toLong() ?: return
        val limit = window.limit.toLong()
        if (window.offset > max - limit) {
            val end = if (window.offset <= Long.MAX_VALUE - limit) window.offset + limit else Long.MAX_VALUE
            throw QueryViolation.SizeOutOfRange("Storage", "page window", end, null, max, PAGINATION).rejection()
        }
    }

    private suspend fun <T> readTransaction(
        timeout: Duration?,
        block: (Connection) -> T,
    ): T {
        if (timeout != null && !timeout.isPositive) throw StorageTimeoutException(timeout)
        return dispatcher.jdbcRead {
            try {
                dataSource.autoCommitted(readCommitted = false) { connection ->
                    inReadTransaction(connection, timeout?.let(PostgresQueryBackend::statementTimeout)) { bound ->
                        block(bound)
                    }
                }
            } catch (error: SQLException) {
                throw if (error.sqlState == PostgresQueryBackend.UNDEFINED_TABLE) {
                    PostgresTableMissingException(storage.schema, storage.table).unavailable()
                } else {
                    PostgresQueryBackend.queryFailure(error, timeout)
                }
            }
        }
    }

    private fun <T> executeList(
        connection: Connection,
        statement: SqlStatement,
        fetchSize: Int,
        map: (ResultSet) -> T,
    ): List<T> = statement.prepare(connection).use { prepared ->
        prepared.fetchSize = fetchSize
        prepared.executeQuery().use { rows ->
            val result = ArrayList<T>()
            while (rows.next()) result += map(rows)
            result
        }
    }

    private fun executeCount(connection: Connection, statement: SqlStatement): Long =
        statement.prepare(connection).use { prepared ->
            prepared.executeQuery().use { rows ->
                rows.next()
                rows.getLong(1)
            }
        }

    override fun toString(): String = "PostgresDatasetQueryBackend(${dataset.name} on ${storage.schema}.${storage.table})"

    private inner class Select(
        private val admitted: AdmittedQuery<Queryable<*>>,
        table: PostgresDatasetTable,
    ) {
        private val query = admitted.query
        private val parameters = SqlParameters()
        private val plan = PostgresDatasetAccessPlan.of(
            dataset,
            admitted,
            table,
            parameters,
            query.filter,
            postFloatGuards = { _, compiler ->
                query.sort.map { compiler.columnOf(it.field) }
                    .filter { it.family == PostgresDatasetTypeFamily.FLOAT }
                    .distinctBy(PostgresDatasetColumn::name)
                    .map { it to "Query result [${it.name}] must be finite." }
            },
        )
        private val effectiveTable = plan.effectiveTable
        private val filters = PostgresDatasetFilterCompiler(admitted, effectiveTable, parameters)
        private val columns: List<PostgresDatasetColumn> = selectedColumns(query.projection).map(effectiveTable::column)
        private val sort: List<Pair<PostgresDatasetColumn, Sort.Direction>> = query.sort.map {
            filters.columnOf(it.field) to it.direction
        }
        private val positionAliases: List<String> = sort.indices.map { effectiveTable.ownName("__pos$it") }
        private val placeholder: String? = if (columns.isEmpty()) effectiveTable.ownName("__rec") else null

        /** A list or an offset page, its order made total by the record's key ([AdmittedQuery.tieBreakers]). */
        fun records(limit: Int?, offset: Long): SqlStatement {
            val ties = admitted.tieBreakers.map { effectiveTable.column(it.field.path) to it.direction }
            return statement(plan.where, limit, offset, positions = false, order = sort + ties)
        }

        fun keyset(window: PageWindow.Keyset): SqlStatement {
            val after = window.after?.let { position ->
                if (position.values.size != sort.size) throw QueryExecutionException("Cursor does not match its sort.")
                after(position.values)
            }
            val where = listOfNotNull(plan.where, after).joinToString(" AND ") { "($it)" }
            return statement(where, window.limit, 0, positions = true, order = sort)
        }

        fun record(row: ResultSet): ObjectNode = nodes.objectNode().apply {
            columns.forEach { column ->
                set(column.name, readColumn(row, column))
            }
        }

        fun position(row: ResultSet): CursorPosition = CursorPosition(
            sort.mapIndexed { index, (column, _) ->
                readPosition(row, positionAliases[index], column)
            },
        )

        private fun statement(
            where: String,
            limit: Int?,
            offset: Long,
            positions: Boolean,
            order: List<Pair<PostgresDatasetColumn, Sort.Direction>>,
        ): SqlStatement {
            val selected = columns.map { it.quoted } + if (positions) {
                sort.mapIndexed { index, (column, _) ->
                    "${filters.compared(column)} AS ${quotePostgresIdentifier(positionAliases[index])}"
                }
            } else {
                emptyList()
            } + listOfNotNull(placeholder?.let { "1 AS ${quotePostgresIdentifier(it)}" })

            val sql = buildString {
                append("SELECT ").append(selected.joinToString(", "))
                append(" FROM ").append(plan.fromSource)
                append(" WHERE ").append(where)
                if (order.isNotEmpty()) {
                    val terms = order.map { (column, direction) ->
                        PostgresSnapshotSqlCompiler.direction(filters.compared(column), direction, !column.mayHoldNull)
                    }
                    append(" ORDER BY ").append(terms.joinToString(", "))
                }
                limit?.let { append(" LIMIT ").append(parameters.bind(SqlParameter.Int8(it.toLong()))) }
                if (offset > 0) append(" OFFSET ").append(parameters.bind(SqlParameter.Int8(offset)))
            }
            return parameters.statement(sql)
        }

        /**
         * The rows after [values] in [sort], each field honoring its direction and the protocol's null order (a NULL
         * sorts first ascending and last descending), as the snapshot compiler's keyset does.
         */
        private fun after(values: List<Any?>): String {
            sort.forEachIndexed { index, (column, _) ->
                // A column that holds no NULL has no row at a NULL position.
                if (values[index] == null && !column.mayHoldNull) {
                    throw QueryExecutionException("Cursor position holds a null value.")
                }
            }
            // Nothing sorts after a NULL descending, so that field contributes no term.
            val terms = sort.indices.filterNot { sort[it].second == Sort.Direction.DESC && values[it] == null }
                .map { index ->
                    buildList {
                        repeat(index) { tie -> add(tied(sort[tie].first, values[tie])) }
                        val (column, direction) = sort[index]
                        add(later(column, direction, values[index]))
                    }.joinToString(" AND ", "(", ")")
                }
            return if (terms.isEmpty()) FALSE else terms.joinToString(" OR ")
        }

        private fun tied(column: PostgresDatasetColumn, value: Any?): String =
            value?.let { "${filters.compared(column)} = ${bindPosition(column, it)}" }
                ?: "${filters.compared(column)} IS NULL"

        /** The values of [column] after [position] in [direction]; a NULL sorts first ascending, last descending. */
        private fun later(column: PostgresDatasetColumn, direction: Sort.Direction, position: Any?): String {
            val compared = filters.compared(column)
            return when {
                position == null -> "$compared IS NOT NULL"
                direction == Sort.Direction.ASC -> "$compared > ${bindPosition(column, position)}"
                !column.mayHoldNull -> "$compared < ${bindPosition(column, position)}"
                else -> "($compared < ${bindPosition(column, position)} OR $compared IS NULL)"
            }
        }

        private fun bindPosition(column: PostgresDatasetColumn, value: Any): String {
            if (!column.temporal) return filters.bindScalar(column, value)
            return when (value) {
                INFINITY -> parameters.bind(SqlParameter.TimestampTz(OffsetDateTime.MAX))
                NEGATIVE_INFINITY -> parameters.bind(SqlParameter.TimestampTz(OffsetDateTime.MIN))
                is String -> {
                    val instant = parseIsoInstantOrNull(value)?.truncatedTo(ChronoUnit.MICROS)
                        ?.takeIf { it in MIN_FINITE_POSITION..MAX_FINITE_POSITION }
                        ?: throw QueryViolation.InvalidCursor.rejection()
                    parameters.bind(SqlParameter.TimestampTz(OffsetDateTime.ofInstant(instant, ZoneOffset.UTC)))
                }
                else -> throw QueryViolation.InvalidCursor.rejection()
            }
        }

        private fun selectedColumns(projection: Projection): List<String> {
            val included = if (projection.include.isEmpty()) fields else projection.include.map(admitted::physicalPath)
            return included - projection.exclude.map(admitted::physicalPath).toSet()
        }
    }

    internal companion object {
        const val PAGINATION = "pagination"
        const val INFINITY = "infinity"
        const val NEGATIVE_INFINITY = "-infinity"

        // pgjdbc sends any finite OffsetDateTime before 4713-01-01 BC (ISO -4712-01-01) as "-infinity", and
        // PostgreSQL timestamptz ends at 294276-12-31 23:59:59.999999 UTC.
        val MIN_FINITE_POSITION: Instant = OffsetDateTime.of(-4712, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC).toInstant()
        val MAX_FINITE_POSITION: Instant =
            OffsetDateTime.of(294_276, 12, 31, 23, 59, 59, 999_999_000, ZoneOffset.UTC).toInstant()
        val nodes: JsonNodeFactory = JsonNodeFactory.instance

        fun readColumn(row: ResultSet, column: PostgresDatasetColumn): JsonNode = when (column.family) {
            PostgresDatasetTypeFamily.DATE -> row.getObject(column.name, LocalDate::class.java)
                ?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toString()?.let(nodes::stringNode) ?: nodes.nullNode()
            PostgresDatasetTypeFamily.TIMESTAMP -> if (column.typeName == "timestamptz") {
                row.getObject(column.name, OffsetDateTime::class.java)
                    ?.toInstant()?.toString()?.let(nodes::stringNode) ?: nodes.nullNode()
            } else {
                row.getObject(column.name, LocalDateTime::class.java)
                    ?.toInstant(ZoneOffset.UTC)?.toString()?.let(nodes::stringNode) ?: nodes.nullNode()
            }
            else -> row.getObject(column.name).toJsonNode()
        }

        fun readPosition(row: ResultSet, alias: String, column: PostgresDatasetColumn): Any? {
            if (column.temporal) {
                return row.getObject(alias, OffsetDateTime::class.java)?.let { timePosition(column, it) }
            }
            return when (val value = row.getObject(alias)) {
                null, is String, is Boolean, is BigDecimal -> value
                is UUID -> value.toString()
                is Int, is Long, is Short, is Byte -> BigDecimal.valueOf((value as Number).toLong())
                // The double PostgreSQL compares a `real` as: its own shorter text is another number (#10638).
                is Double, is Float -> (value as Number).toDouble().takeIf(Double::isFinite)?.let(BigDecimal::valueOf)
                    ?: throw QueryExecutionException("Query result [${column.name}] must be finite.")
                else -> throw QueryExecutionException(
                    "A sort value of type [${value.javaClass.simpleName}] has no cursor position.",
                )
            }
        }

        private fun timePosition(column: PostgresDatasetColumn, time: OffsetDateTime): String = when (time) {
            OffsetDateTime.MAX -> INFINITY
            OffsetDateTime.MIN -> NEGATIVE_INFINITY
            else -> time.toInstant().also { instant ->
                if (instant < MIN_FINITE_POSITION) {
                    throw QueryExecutionException(
                        "Query result [${column.name}] is before the earliest timestamp the driver can bind.",
                    )
                }
            }.toString()
        }

        @Suppress("CyclomaticComplexMethod")
        fun Any?.toJsonNode(): JsonNode = when (this) {
            null -> nodes.nullNode()
            is String -> nodes.stringNode(this)
            is UUID -> nodes.stringNode(toString())
            is Boolean -> nodes.booleanNode(this)
            is BigDecimal -> nodes.numberNode(this)
            is Int, is Long, is Short, is Byte -> nodes.numberNode((this as Number).toLong())
            is Double -> nodes.numberNode(this)
            is Float -> nodes.numberNode(toDouble())
            is OffsetDateTime -> nodes.stringNode(toInstant().toString())
            is Instant -> nodes.stringNode(toString())
            is Timestamp -> nodes.stringNode(toInstant().toString())
            is SqlDate -> nodes.stringNode(toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toString())
            is LocalDate -> nodes.stringNode(atStartOfDay(ZoneOffset.UTC).toInstant().toString())
            is LocalDateTime -> nodes.stringNode(toInstant(ZoneOffset.UTC).toString())
            is SqlArray -> nodes.arrayNode().apply {
                try {
                    val elements = array as? Array<*> ?: emptyArray<Any?>()
                    elements.forEach { element -> add(element.toJsonNode()) }
                } finally {
                    runCatching { free() }
                }
            }
            else -> throw QueryExecutionException("A column of type [${javaClass.simpleName}] has no JSON value.")
        }
    }
}
