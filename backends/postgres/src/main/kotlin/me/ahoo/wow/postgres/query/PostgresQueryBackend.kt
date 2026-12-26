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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.postgres.PostgresFailures
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.postgres.inReadTransaction
import me.ahoo.wow.postgres.jdbcRead
import me.ahoo.wow.postgres.snapshot.PostgresOperators
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.RecordProjection
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryOutOfRangeException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.postgresql.util.PGobject
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Duration
import javax.sql.DataSource

/**
 * A query backend of one aggregate type on PostgreSQL: the four primitives over one of the aggregate type's own tables,
 * read as [layout] says, compiled to parameterized SQL ([PostgresSnapshotSqlCompiler], [PostgresAggregationCompiler]):
 * its snapshot table (on the bindings of [PostgresSnapshotStorageAdapter]; records of the shape
 * of `SnapshotRecord.toQueryRecord()`, a row without any kept state field not reading the state at all) or its log
 * table (on the bindings of [PostgresEventStorageAdapter]; one record per stream, as stored). A
 * projection is applied to each record as it is read.
 *
 * Every read runs in a read-only transaction of its own under `SET LOCAL statement_timeout` of the admitted timeout;
 * PostgreSQL cancelling it there is a [StorageTimeoutException], and the read runs interruptibly ([jdbcRead]) on
 * [dispatcher], virtual threads by default, so a lost reply or a caller that leaves ends the read and its connection
 * at once. The transaction reads one snapshot (`REPEATABLE READ`), so a read of two statements, a keyset window in two
 * parts or an offset page with its total, answers as of one moment. A table not created yet (no snapshot of the
 * aggregate type was saved, no stream appended) holds no records: every primitive answers as over an empty table, as
 * the provisional facts of [PostgresQuerySchemaAdapter] describe it.
 */
@InternalWowApi
class PostgresQueryBackend internal constructor(
    override val aggregateType: AggregateType,
    private val dataSource: DataSource,
    table: String,
    private val options: PostgresQueryOptions,
    private val dispatcher: CoroutineDispatcher,
    private val layout: PostgresQueryLayout = PostgresQueryLayout.SNAPSHOT,
    /**
     * Asked when a read finds the table missing, before it is answered as empty: it throws the refusal of a table that
     * was removed, or that the store holds where the read did not see it, and returns for one that does not exist yet.
     */
    private val missed: () -> Unit = {},
) : QueryBackend {
    override val cursorPositions: CursorPositionCodec = CursorPositionCodec.EXACT

    private val records = PostgresSnapshotSqlCompiler(table, layout)
    private val aggregations = PostgresAggregationCompiler(table, layout)

    /**
     * The records of [query], read in full in their transaction, which then ends and gives its connection back, and
     * only then emitted: a consumer as slow as an SSE client's never holds a connection of the pool the
     * log appends through. The admission bounds the list (`maxListSize`); a budget without that bound
     * (`maxListSize = 0`) holds a whole unbounded list in memory.
     */
    override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = flow {
        val statement = records.list(query)
        val projection = query.query.projection
        val read = transaction(query.timeout, { emptyList() }) { connection ->
            statement.prepare(connection).use { prepared ->
                prepared.fetchSize = options.fetchSize
                prepared.executeQuery().use { rows ->
                    val result = ArrayList<ObjectNode>()
                    while (rows.next()) result += project(query, layout.record(rows, projection))
                    result
                }
            }
        }
        read.forEach { emit(it) }
    }

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
        when (window) {
            is PageWindow.Offset -> offset(query, window)
            is PageWindow.Keyset -> keyset(query, window)
        }

    /**
     * An offset page and, when asked, its total, of the transaction's one snapshot: the total counts the rows the page
     * was read from, whatever commits between the two statements.
     */
    private suspend fun offset(query: AdmittedQuery<Queryable<*>>, window: PageWindow.Offset): BackendPage {
        val statement = records.page(query, window)
        val count = if (window.withTotal) {
            records.count(
                query,
                query.query.filter,
                window.totalLimit?.let { it + 1L }
            )
        } else {
            null
        }
        val projection = query.query.projection
        return transaction(query.timeout, { BackendPage(emptyList(), count?.let { 0L }) }) { connection ->
            val rows = read(connection, statement) { project(query, layout.record(it, projection)) }
            BackendPage(rows, count?.let { count(connection, it) })
        }
    }

    /**
     * A keyset window, in one statement or two parts ([PostgresSnapshotSqlCompiler.KeysetWindow]): the second, the rows
     * whose first key is `NULL`, only runs when the first does not fill the window, for the rows left. Both read the
     * transaction's one snapshot, so no row is in both, whatever commits between them (#7589).
     */
    private suspend fun keyset(query: AdmittedQuery<Queryable<*>>, window: PageWindow.Keyset): BackendPage {
        val statements = records.keyset(query, window)
        val projection = query.query.projection
        val keys = query.query.sort.size
        return transaction(query.timeout, { BackendPage(emptyList(), positions = emptyList()) }) { connection ->
            val positions = ArrayList<CursorPosition>()
            fun rows(statement: SqlStatement) = read(connection, statement) { row ->
                positions += CursorPosition((0 until keys).map { position(row.getObject(PostgresSnapshotSqlCompiler.key(it))) })
                project(query, layout.record(row, projection))
            }
            val first = rows(statements.first)
            val left = window.limit - first.size
            val rest = statements.rest?.takeIf { left > 0 }?.invoke(left)?.let(::rows).orEmpty()
            BackendPage(first + rest, positions = positions)
        }
    }

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long {
        val statement = records.count(query, query.query.filter, query.query.limit?.let { it + 1L })
        return transaction(query.timeout, { 0L }) { connection -> count(connection, statement) }
    }

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> = flow {
        val statement = aggregations.compile(query, window)
        val groups = query.query.groupBy.map { it.alias }
        val metrics = query.query.metrics.map { it.alias }
        // Read in full before any is emitted, as stream reads: the groups are bounded by the window.
        val read = transaction(query.timeout, { emptyList() }) { connection ->
            read(connection, statement) { group(it, groups, metrics) }
        }
        read.forEach { emit(it) }
    }

    /** One group's row: its keys under their aliases, then each metric, in the query's order. */
    private fun group(
        row: ResultSet,
        groups: List<String>,
        metrics: List<String>
    ): ObjectNode = nodes.objectNode().apply {
        groups.forEachIndexed { index, alias ->
            set(
                alias,
                row.getObject(PostgresAggregationCompiler.group(index)).node()
            )
        }
        metrics.forEachIndexed { index, alias ->
            set(
                alias,
                row.getObject(PostgresAggregationCompiler.metric(index)).node()
            )
        }
    }

    /**
     * Runs [block] in a read-only transaction of its own under [timeout], of one snapshot for every statement [block]
     * runs, set with the transaction's other bounds in one round trip ([inTransaction]): a failure is the query's
     * ([queryFailure]). It commits when [block] returns and rolls back when it throws. A table that does not exist yet
     * is empty: the answer is [missing]'s, unless [missed] refuses it.
     */
    private suspend fun <T> transaction(timeout: Duration?, missing: () -> T, block: (Connection) -> T): T =
        dispatcher.jdbcRead {
            try {
                dataSource.autoCommitted(readCommitted = false) { connection ->
                    inReadTransaction(connection, timeout?.let(::statementTimeout)) { bound ->
                        block(bound)
                    }
                }
            } catch (error: SQLException) {
                if (error.sqlState != UNDEFINED_TABLE) throw queryFailure(error, timeout)
                missed()
                missing()
            }
        }

    private fun <T> read(connection: Connection, statement: SqlStatement, map: (ResultSet) -> T): List<T> =
        statement.prepare(connection).use { prepared ->
            prepared.executeQuery().use { rows ->
                val result = ArrayList<T>()
                while (rows.next()) result += map(rows)
                result
            }
        }

    private fun count(connection: Connection, statement: SqlStatement): Long =
        statement.prepare(connection).use { prepared ->
            prepared.executeQuery().use { rows ->
                rows.next()
                rows.getLong(1)
            }
        }

    internal companion object {
        /** PostgreSQL's SQLSTATE of a statement cancelled, by `statement_timeout` among others. */
        const val QUERY_CANCELED = "57014"

        /** PostgreSQL's SQLSTATE of a table that does not exist. */
        const val UNDEFINED_TABLE = "42P01"

        /** PostgreSQL's SQLSTATE of a value out of its type's range: a `float8` that overflows or underflows. */
        const val NUMERIC_VALUE_OUT_OF_RANGE = "22003"

        /** PostgreSQL's SQLSTATE of invalid input syntax for a type (raised by our guarded non-finite check). */
        const val INVALID_TEXT_REPRESENTATION = "22P02"

        private const val NON_FINITE_PREFIX = "<<WOW_NON_FINITE:"
        private const val NON_FINITE_SUFFIX = ":WOW_NON_FINITE>>"
        private val NON_FINITE_MESSAGE = Regex(
            "${Regex.escape(NON_FINITE_PREFIX)}(.+?)${Regex.escape(NON_FINITE_SUFFIX)}",
        )

        /** Whether [expression] (a float4/float8 SQL expression) holds `NaN`, `+Infinity`, or `-Infinity`. */
        fun nonFiniteFloatSql(expression: String): String =
            "(($expression)::float8 IN ('NaN'::float8, 'Infinity'::float8, '-Infinity'::float8))"

        /**
         * Whether [expression] (a `numeric` SQL expression) holds `NaN`, `+Infinity`, or `-Infinity`.
         * Uses `(x - x = 'NaN'::numeric)` so it works from PostgreSQL 12 (`'Infinity'::numeric` was added in 14)
         * without overflowing large finite decimals like `1e400` through `float8` and keeping `NULL` as `NULL`.
         */
        fun nonFiniteNumericSql(expression: String): String = "(($expression) - ($expression) = 'NaN'::numeric)"

        /**
         * A SQL boolean expression that raises SQLSTATE `22P02` carrying [message] when evaluated; [runtimeToken] must
         * be a non-constant SQL expression (such as a column or `count(*)`) so PostgreSQL never constant-folds the cast.
         */
        fun nonFiniteFailSql(message: String, runtimeToken: String): String {
            val literal = "'${"$NON_FINITE_PREFIX$message$NON_FINITE_SUFFIX".replace("'", "''")}'"
            return "(($literal || ($runtimeToken)::text)::integer = 0)"
        }

        /** Extracts the named non-finite refusal from a `22P02` failure, or null when [error] is another failure. */
        fun nonFiniteMessageOf(error: SQLException): String? {
            if (error.sqlState != INVALID_TEXT_REPRESENTATION) return null
            return error.message?.let { NON_FINITE_MESSAGE.find(it)?.groupValues?.get(1) }
        }

        /**
         * [error] of a query's statement as the query fails: cancelled at its [timeout], the core's
         * [StorageTimeoutException]; a computed value out of a double's range (a `float8` overflow or underflow, which
         * PostgreSQL raises where the other backends answer no value, or 0), a [QueryOutOfRangeException]; a guarded
         * non-finite float refusal, its named [QueryExecutionException]; anything else as every statement's
         * ([PostgresFailures.translate]). A write's out-of-range value stays the store's refusal.
         */
        fun queryFailure(error: SQLException, timeout: Duration?): Exception = when {
            timeout != null && error.sqlState == QUERY_CANCELED -> StorageTimeoutException(timeout, error)
            error.sqlState == NUMERIC_VALUE_OUT_OF_RANGE -> QueryOutOfRangeException(error)
            else -> nonFiniteMessageOf(error)?.let { QueryExecutionException(it, error) }
                ?: PostgresFailures.translate(error)
        }
        private val nodes: JsonNodeFactory = JsonNodeFactory.instance

        /** [timeout] in whole milliseconds, rounded up and at least 1, since `0` would disable the limit. */
        fun statementTimeout(timeout: Duration): Long {
            val millis = timeout.toMillis()
            val rounded = if (timeout > Duration.ofMillis(millis)) millis + 1 else millis
            return rounded.coerceIn(1, Int.MAX_VALUE.toLong())
        }

        /** The snapshot record of [row], the shape of `SnapshotRecord.toQueryRecord()`; the state only when read. */
        fun record(row: ResultSet, state: Boolean): ObjectNode = nodes.objectNode().apply {
            put(SnapshotFields.TENANT_ID, row.getString("tenant_id"))
            put(SnapshotFields.AGGREGATE_ID, row.getString("aggregate_id"))
            put(SnapshotFields.VERSION, row.getInt("version"))
            put(SnapshotFields.OWNER_ID, row.getString("owner_id"))
            put(SnapshotFields.SPACE_ID, row.getString("space_id"))
            put(SnapshotFields.DELETED, row.getBoolean("deleted"))
            set(SnapshotFields.ACCESS, WowJson.mapper.readTree(row.getString("access")))
            put(SnapshotFields.FIRST_EVENT_TIME, row.getLong("first_event_time"))
            put(SnapshotFields.LAST_EVENT_TIME, row.getLong("last_event_time"))
            set(SnapshotFields.OPERATOR, PostgresOperators.record(row.getString("operator")))
            set(SnapshotFields.FIRST_OPERATOR, PostgresOperators.record(row.getString("first_operator")))
            // An aggregate without schedules keeps none: the column is null, the record's object empty.
            set(
                SnapshotFields.SCHEDULES,
                row.getString("schedules")?.let(WowJson.mapper::readTree) ?: nodes.objectNode(),
            )
            if (state) set(SnapshotFields.STATE, WowJson.mapper.readTree(row.getString("state")))
        }

        /** A sort value as a position value: a JSON scalar, a number as a [BigDecimal]. */
        fun position(value: Any?): Any? = when (value) {
            null, is String, is Boolean, is BigDecimal -> value
            is Int, is Long, is Short -> BigDecimal.valueOf((value as Number).toLong())
            else -> throw QueryExecutionException(
                "A sort value of type [${value.javaClass.simpleName}] has no position."
            )
        }

        /** A column value as JSON: `jsonb` as its tree, a number exactly. */
        fun Any?.node(): JsonNode = when (this) {
            null -> nodes.nullNode()
            is String -> nodes.stringNode(this)
            is Boolean -> nodes.booleanNode(this)
            is BigDecimal -> nodes.numberNode(this)
            is Int, is Long, is Short -> nodes.numberNode((this as Number).toLong())
            is Double -> nodes.numberNode(this)
            is PGobject -> json(this)
            else -> throw QueryExecutionException("A column of type [${javaClass.simpleName}] has no JSON value.")
        }

        private fun json(value: PGobject): JsonNode {
            val text: String = value.value ?: return nodes.nullNode()
            return WowJson.mapper.readTree(text)
        }

        /** [record] with only what [query]'s projection keeps: its includes (all when none), less its excludes. */
        fun project(query: AdmittedQuery<Queryable<*>>, record: ObjectNode): ObjectNode {
            val projection = query.query.projection
            fun paths(fields: List<QueryField<*>>) = fields.map { query.field(it).logicalField.path.split('.') }
            return RecordProjection.project(record, paths(projection.include), paths(projection.exclude))
        }
    }
}
