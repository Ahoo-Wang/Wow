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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.postgres.PostgresFailures
import me.ahoo.wow.postgres.PostgresTimeouts
import me.ahoo.wow.postgres.cancelQueryInBackground
import me.ahoo.wow.postgres.finishTransaction
import me.ahoo.wow.postgres.jdbcRead
import me.ahoo.wow.postgres.queryExecutorOf
import me.ahoo.wow.postgres.suppressCleanup
import me.ahoo.wow.spi.StorageTimeoutException
import org.postgresql.core.QueryExecutor
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.Semaphore
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds

/**
 * Streams rows of [statement] lazily inside a `REPEATABLE READ, READ ONLY` transaction using a PostgreSQL server-side
 * portal ([fetchSize]), reading one row per emission on [dispatcher] so residual operators (such as
 * `maxResidualGroups`) can stop after at most the probe rows they need and immediately release `ResultSet`,
 * `PreparedStatement`, and `Connection` without materializing unbounded result sets.
 *
 * The transaction bound (`SET TRANSACTION ...; SET LOCAL ...`) is sent on its own before preparing [statement], so
 * pgjdbc executes a single-statement query and honors [fetchSize] with a real server-side cursor. When [onSqlException]
 * returns `null`, the flow completes empty (used for a missing snapshot table that has not been created yet).
 */
@Suppress("LongParameterList")
internal fun <T> streamReadQuery(
    dataSource: DataSource,
    dispatcher: CoroutineDispatcher,
    timeout: Duration?,
    fetchSize: Int,
    statement: SqlStatement,
    onSqlException: (SQLException) -> Exception?,
    map: (ResultSet) -> T,
): Flow<T> = flow {
    if (timeout != null && !timeout.isPositive) throw StorageTimeoutException(timeout)
    val state = StreamState()
    try {
        val resultSet = openStream(state, dataSource, dispatcher, timeout, fetchSize, statement, onSqlException)
        if (resultSet == null) {
            state.completed = true
            return@flow
        }
        while (true) {
            val next = nextStreamRow(state, resultSet, dispatcher, onSqlException, map) ?: break
            emit(next)
        }
        state.completed = true
    } finally {
        state.connection?.let { releaseStreamResources(dispatcher, state, it) }
    }
}

private class StreamState {
    var connection: Connection? = null
    var originalAutoCommit: Boolean = true
    var executor: QueryExecutor? = null
    var prepared: PreparedStatement? = null
    var rows: ResultSet? = null
    var completed: Boolean = false
    var readInterrupted: Boolean = false
}

@Suppress("LongParameterList")
private suspend fun openStream(
    state: StreamState,
    dataSource: DataSource,
    dispatcher: CoroutineDispatcher,
    timeout: Duration?,
    fetchSize: Int,
    statement: SqlStatement,
    onSqlException: (SQLException) -> Exception?,
): ResultSet? = runStreamRead(state, dispatcher) {
    val conn = dataSource.connection
    state.connection = conn
    state.originalAutoCommit = conn.autoCommit
    state.executor = queryExecutorOf(conn)
    conn.autoCommit = false
    executeOnStream(state, onSqlException) {
        val bound = PostgresTimeouts.transactionBound(
            conn,
            timeout?.let(PostgresQueryBackend::statementTimeout),
            readOnly = true,
        )
        conn.createStatement().use { it.execute(bound.alone) }
        val stmt = statement.prepare(conn)
        state.prepared = stmt
        stmt.fetchSize = fetchSize
        stmt.executeQuery().also { state.rows = it }
    }
}

private suspend fun <T> nextStreamRow(
    state: StreamState,
    resultSet: ResultSet,
    dispatcher: CoroutineDispatcher,
    onSqlException: (SQLException) -> Exception?,
    map: (ResultSet) -> T,
): T? = runStreamRead(state, dispatcher) {
    executeOnStream(state, onSqlException) {
        if (resultSet.next()) map(resultSet) else null
    }
}

private suspend fun <T> runStreamRead(
    state: StreamState,
    dispatcher: CoroutineDispatcher,
    block: () -> T,
): T = try {
    dispatcher.jdbcRead(block)
} catch (cancelled: CancellationException) {
    state.readInterrupted = true
    throw cancelled
}

private inline fun <T> executeOnStream(
    state: StreamState,
    onSqlException: (SQLException) -> Exception?,
    block: () -> T?,
): T? = try {
    block()
} catch (error: SQLException) {
    if (Thread.currentThread().isInterrupted) {
        state.executor?.takeIf(QueryExecutor::isClosed)?.let(::cancelQueryInBackground)
        throw error
    }
    onSqlException(error)?.let { throw it }
    null
}

private suspend fun releaseStreamResources(
    dispatcher: CoroutineDispatcher,
    state: StreamState,
    connection: Connection,
) {
    if (state.readInterrupted) {
        closeStreamInBackground(state, connection)
        return
    }
    withContext(NonCancellable) {
        if (state.completed) {
            dispatcher.jdbcRead { closeStreamResources(state, connection, completed = true) }
        } else {
            withTimeoutOrNull(STREAM_CLOSE_TIMEOUT) {
                dispatcher.jdbcRead { closeStreamResources(state, connection, completed = false) }
            }
        }
    }
}

private fun closeStreamResources(
    state: StreamState,
    connection: Connection,
    completed: Boolean,
) {
    var failure: Throwable? = null
    state.rows?.let { failure = suppressCleanup(failure) { it.close() } }
    state.prepared?.let { failure = suppressCleanup(failure) { it.close() } }
    var committed = false
    if (completed && failure == null) {
        failure = suppressCleanup(null) {
            connection.commit()
            committed = true
        }
    }
    failure = suppressCleanup(failure) {
        finishTransaction(connection, committed, state.originalAutoCommit, primary = null)
    }
    failure = suppressCleanup(failure) { connection.close() }
    if (completed && failure != null) {
        throw (failure as? SQLException)?.let(PostgresFailures::translate) ?: failure
    }
}

private fun closeStreamInBackground(state: StreamState, connection: Connection) {
    if (!streamClosePermits.tryAcquire()) {
        streamLog.debug(
            "Skipped background PostgreSQL stream close: {} closes already in flight.",
            STREAM_CLOSE_LIMIT,
        )
        return
    }
    val closer = Thread.ofVirtual().name("wow-pg-stream-close").start {
        try {
            closeStreamResources(state, connection, completed = false)
        } finally {
            streamClosePermits.release()
        }
    }
    Thread.ofVirtual().name("wow-pg-stream-close-timer").start {
        try {
            closer.join(STREAM_CLOSE_TIMEOUT.inWholeMilliseconds)
            if (closer.isAlive) closer.interrupt()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}

private val STREAM_CLOSE_TIMEOUT = 500.milliseconds
private const val STREAM_CLOSE_LIMIT = 16
private val streamClosePermits = Semaphore(STREAM_CLOSE_LIMIT)
private val streamLog = LoggerFactory.getLogger("me.ahoo.wow.postgres.query.PostgresQueryStream")
