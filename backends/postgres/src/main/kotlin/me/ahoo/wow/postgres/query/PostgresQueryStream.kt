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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import me.ahoo.wow.postgres.PostgresTimeouts
import me.ahoo.wow.postgres.cancelQueryInBackground
import me.ahoo.wow.postgres.finishTransaction
import me.ahoo.wow.postgres.jdbcRead
import me.ahoo.wow.postgres.queryExecutorOf
import me.ahoo.wow.postgres.suppressCleanup
import me.ahoo.wow.spi.StorageTimeoutException
import org.postgresql.core.QueryExecutor
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Duration
import javax.sql.DataSource

/**
 * Streams rows of [statement] lazily inside a `REPEATABLE READ, READ ONLY` transaction using a PostgreSQL server-side
 * portal ([fetchSize]) so residual operators (`maxResidualGroups`) stop after at most the probe rows they need.
 *
 * The transaction bound is sent on its own so pgjdbc executes a single-statement query and honors [fetchSize]. Normal
 * completion commits interruptibly through [onSqlException]; resource cleanup runs once on [dispatcher] under
 * [NonCancellable] with a short socket read timeout ([CLOSE_TIMEOUT_MILLIS]) and aborts the connection whenever any
 * cleanup or `close()` step fails. On `42P01`, [onMissingTable] runs interruptibly on [dispatcher] strictly after
 * cleanup has completed and returned the connection.
 */
@Suppress("LongParameterList")
internal fun <T> streamReadQuery(
    dataSource: DataSource,
    dispatcher: CoroutineDispatcher,
    timeout: Duration?,
    fetchSize: Int,
    statement: SqlStatement,
    onMissingTable: (() -> Unit)? = null,
    onSqlException: (SQLException) -> Exception,
    map: (ResultSet) -> T,
): Flow<T> = flow {
    if (timeout != null && !timeout.isPositive) throw StorageTimeoutException(timeout)
    val cursor = StreamCursor(onSqlException)
    val found = try {
        val opened = dispatcher.jdbcRead {
            cursor.open(dataSource, timeout, fetchSize, statement, handleMissingTable = onMissingTable != null)
        }
        if (opened) {
            while (true) {
                emit(dispatcher.jdbcRead { cursor.next(map) } ?: break)
            }
            dispatcher.jdbcRead(cursor::commit)
        }
        opened
    } finally {
        withContext(NonCancellable + dispatcher) { cursor.release() }
    }
    if (!found && onMissingTable != null) {
        dispatcher.jdbcRead(onMissingTable)
    }
}

private class StreamCursor(private val onSqlException: (SQLException) -> Exception) {
    private var connection: Connection? = null
    private var originalAutoCommit: Boolean = true
    private var executor: QueryExecutor? = null
    private var prepared: PreparedStatement? = null
    private var rows: ResultSet? = null
    private var committed: Boolean = false

    fun open(
        dataSource: DataSource,
        timeout: Duration?,
        fetchSize: Int,
        statement: SqlStatement,
        handleMissingTable: Boolean,
    ): Boolean {
        val conn = dataSource.connection
        connection = conn
        originalAutoCommit = conn.autoCommit
        executor = queryExecutorOf(conn)
        conn.autoCommit = false
        return runSql(handleMissingTable) {
            val stmtTimeout = timeout?.let(PostgresQueryBackend::statementTimeout)
            val bound = PostgresTimeouts.transactionBound(conn, stmtTimeout, readOnly = true)
            conn.createStatement().use { it.execute(bound.alone) }
            val stmt = statement.prepare(conn)
            prepared = stmt
            stmt.fetchSize = fetchSize
            rows = stmt.executeQuery()
            true
        } ?: false
    }

    fun <T> next(map: (ResultSet) -> T): T? = runSql(handleMissingTable = false) {
        val rs = checkNotNull(rows)
        if (rs.next()) map(rs) else null
    }

    fun commit() {
        val conn = connection ?: return
        runSql(handleMissingTable = false) {
            conn.commit()
            committed = true
        }
    }

    fun release() {
        val conn = connection ?: return
        var network = 0
        var failure = suppressCleanup(null) {
            network = conn.networkTimeout
            conn.setNetworkTimeout(PostgresTimeouts.DIRECT, CLOSE_TIMEOUT_MILLIS)
        }
        failure = suppressCleanup(failure) { rows?.close() }
        failure = suppressCleanup(failure) { prepared?.close() }
        failure = suppressCleanup(failure) {
            finishTransaction(conn, committed, originalAutoCommit, primary = null)
        }
        if (failure == null) {
            failure = suppressCleanup(null) { conn.setNetworkTimeout(PostgresTimeouts.DIRECT, network) }
        }
        if (failure != null) {
            suppressCleanup(failure) { conn.abort(PostgresTimeouts.DIRECT) }
        }
        suppressCleanup(null) { conn.close() }
            ?.let { suppressCleanup(it) { conn.abort(PostgresTimeouts.DIRECT) } }
    }

    private inline fun <T> runSql(handleMissingTable: Boolean, block: () -> T?): T? = try {
        block()
    } catch (error: SQLException) {
        if (Thread.currentThread().isInterrupted) {
            executor?.takeIf(QueryExecutor::isClosed)?.let(::cancelQueryInBackground)
            throw error
        }
        if (handleMissingTable && error.sqlState == PostgresQueryBackend.UNDEFINED_TABLE) {
            null
        } else {
            throw onSqlException(error)
        }
    }
}

private const val CLOSE_TIMEOUT_MILLIS = 500
