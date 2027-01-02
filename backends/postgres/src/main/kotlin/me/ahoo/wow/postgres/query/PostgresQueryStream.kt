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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds

/**
 * Streams rows of [statement] lazily inside a `REPEATABLE READ, READ ONLY` transaction using a PostgreSQL server-side
 * portal ([fetchSize]) so residual operators (`maxResidualGroups`) stop after at most the probe rows they need.
 *
 * The transaction bound is executed separately so pgjdbc sends a single-statement query and honors [fetchSize].
 * Normal completion commits interruptibly via [onSqlException]; resource cleanup always runs on one exclusive owner
 * thread while a watchdog only aborts stalled sockets. On `42P01`, the transaction is rolled back and released before
 * [onMissingTable] runs interruptibly on [dispatcher].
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
    val state = StreamState()
    try {
        val rs = openStream(
            state,
            dataSource,
            dispatcher,
            timeout,
            fetchSize,
            statement,
            onMissingTable != null,
            onSqlException,
        )
        if (rs != null) {
            while (true) {
                emit(nextStreamRow(state, rs, dispatcher, onSqlException, map) ?: break)
            }
            commitStream(state, dispatcher, onSqlException)
        }
    } finally {
        state.connection?.let { releaseStream(state, it) }
    }
    if (state.missingTable && onMissingTable != null) {
        dispatcher.jdbcRead(onMissingTable)
    }
}

private class StreamState {
    var connection: Connection? = null
    var originalAutoCommit: Boolean = true
    var executor: QueryExecutor? = null
    var prepared: PreparedStatement? = null
    var rows: ResultSet? = null
    var missingTable: Boolean = false
    var committed: Boolean = false
    var readInterrupted: Boolean = false
    val released = AtomicBoolean(false)
}

@Suppress("LongParameterList")
private suspend fun openStream(
    state: StreamState,
    dataSource: DataSource,
    dispatcher: CoroutineDispatcher,
    timeout: Duration?,
    fetchSize: Int,
    statement: SqlStatement,
    handleMissingTable: Boolean,
    onSqlException: (SQLException) -> Exception,
): ResultSet? = runStreamRead(state, dispatcher) {
    val conn = dataSource.connection
    state.connection = conn
    state.originalAutoCommit = conn.autoCommit
    state.executor = queryExecutorOf(conn)
    conn.autoCommit = false
    executeOnStream(state, handleMissingTable, onSqlException) {
        val stmtTimeout = timeout?.let(PostgresQueryBackend::statementTimeout)
        val bound = PostgresTimeouts.transactionBound(conn, stmtTimeout, readOnly = true)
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
    onSqlException: (SQLException) -> Exception,
    map: (ResultSet) -> T,
): T? = runStreamRead(state, dispatcher) {
    executeOnStream(state, handleMissingTable = false, onSqlException = onSqlException) {
        if (resultSet.next()) map(resultSet) else null
    }
}

private suspend fun commitStream(
    state: StreamState,
    dispatcher: CoroutineDispatcher,
    onSqlException: (SQLException) -> Exception,
) {
    val connection = state.connection ?: return
    runStreamRead(state, dispatcher) {
        executeOnStream(state, handleMissingTable = false, onSqlException = onSqlException) {
            connection.commit()
            state.committed = true
        }
    }
}

private suspend fun <T> runStreamRead(state: StreamState, dispatcher: CoroutineDispatcher, block: () -> T): T = try {
    dispatcher.jdbcRead(block)
} catch (cancelled: CancellationException) {
    state.readInterrupted = true
    throw cancelled
}

private inline fun <T> executeOnStream(
    state: StreamState,
    handleMissingTable: Boolean,
    onSqlException: (SQLException) -> Exception,
    block: () -> T?,
): T? = try {
    block()
} catch (error: SQLException) {
    if (Thread.currentThread().isInterrupted) {
        state.executor?.takeIf(QueryExecutor::isClosed)?.let(::cancelQueryInBackground)
        throw error
    }
    if (handleMissingTable && error.sqlState == PostgresQueryBackend.UNDEFINED_TABLE) {
        state.missingTable = true
        null
    } else {
        throw onSqlException(error)
    }
}

private suspend fun releaseStream(state: StreamState, connection: Connection) {
    if (!streamClosePermits.tryAcquire()) {
        streamLog.debug("PostgreSQL stream close permits saturated ({}); aborting connection.", STREAM_CLOSE_LIMIT)
        abortAndCloseDirectly(state, connection)
        return
    }
    val done = CompletableDeferred<Unit>()
    val closer = Thread.ofVirtual().name("wow-pg-stream-close").start {
        try {
            closeStreamResources(state, connection)
        } finally {
            state.released.set(true)
            done.complete(Unit)
            streamClosePermits.release()
        }
    }
    Thread.ofVirtual().name("wow-pg-stream-close-timer").start {
        try {
            closer.join(STREAM_CLOSE_TIMEOUT.inWholeMilliseconds)
            if (closer.isAlive && !state.released.get()) {
                closer.interrupt()
                suppressCleanup(null) { connection.abort(PostgresTimeouts.DIRECT) }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
    if (!state.readInterrupted) {
        withContext(NonCancellable) { withTimeoutOrNull(STREAM_CLOSE_TIMEOUT) { done.await() } }
    }
}

private fun closeStreamResources(state: StreamState, connection: Connection) {
    var failure: Throwable? = null
    state.rows?.let { failure = suppressCleanup(failure) { it.close() } }
    state.prepared?.let { failure = suppressCleanup(failure) { it.close() } }
    failure = suppressCleanup(failure) {
        finishTransaction(connection, state.committed, state.originalAutoCommit, primary = null)
    }
    suppressCleanup(failure) { connection.close() }
}

private fun abortAndCloseDirectly(state: StreamState, connection: Connection) {
    var failure = suppressCleanup(null) { connection.abort(PostgresTimeouts.DIRECT) }
    failure = suppressCleanup(failure) { state.rows?.close() }
    failure = suppressCleanup(failure) { state.prepared?.close() }
    suppressCleanup(failure) { connection.close() }
    state.released.set(true)
}

internal const val STREAM_CLOSE_LIMIT = 16
private val STREAM_CLOSE_TIMEOUT = 500.milliseconds
internal val streamClosePermits = Semaphore(STREAM_CLOSE_LIMIT)
private val streamLog = LoggerFactory.getLogger("me.ahoo.wow.postgres.query.PostgresQueryStream")
