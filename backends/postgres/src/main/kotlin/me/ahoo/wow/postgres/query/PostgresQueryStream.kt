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
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds

/**
 * Streams rows of [statement] lazily inside a `REPEATABLE READ, READ ONLY` transaction using a PostgreSQL server-side
 * portal ([fetchSize]), reading one row per emission on [dispatcher] so residual operators (such as
 * `maxResidualGroups`) can stop after at most the probe rows they need and immediately release `ResultSet`,
 * `PreparedStatement`, and `Connection` without materializing unbounded result sets.
 *
 * The transaction bound (`SET TRANSACTION ...; SET LOCAL ...`) is sent on its own before preparing [statement], so
 * pgjdbc executes a single-statement query and honors [fetchSize] with a real server-side cursor. Normal completion
 * commits interruptibly before leaving the flow so a stalled commit reply still honors the query deadline. When
 * [onMissingTable] is provided and `42P01` occurs, the aborted transaction is rolled back and its connection returned
 * to the pool before [onMissingTable] runs (so single-connection pools never deadlock and an aborted transaction is
 * never committed).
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
        val resultSet = openStream(
            state = state,
            dataSource = dataSource,
            dispatcher = dispatcher,
            timeout = timeout,
            fetchSize = fetchSize,
            statement = statement,
            handleMissingTable = onMissingTable != null,
            onSqlException = onSqlException,
        )
        if (resultSet != null) {
            while (true) {
                val next = nextStreamRow(state, resultSet, dispatcher, onSqlException, map) ?: break
                emit(next)
            }
            commitAndCloseStream(state, dispatcher)
        }
    } finally {
        if (state.closePhase.get() == ClosePhase.OPEN) {
            state.connection?.let { releaseUncommittedStream(dispatcher, state, it) }
        }
    }
    if (state.missingTable && onMissingTable != null) {
        dispatcher.jdbcRead(onMissingTable)
    }
}

private enum class ClosePhase {
    OPEN,
    CLOSING,
    ABORTED,
}

private class StreamState {
    var connection: Connection? = null
    var originalAutoCommit: Boolean = true
    var executor: QueryExecutor? = null
    var prepared: PreparedStatement? = null
    var rows: ResultSet? = null
    var missingTable: Boolean = false
    var readInterrupted: Boolean = false
    val closePhase = AtomicReference(ClosePhase.OPEN)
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
    onSqlException: (SQLException) -> Exception,
    map: (ResultSet) -> T,
): T? = runStreamRead(state, dispatcher) {
    executeOnStream(state, handleMissingTable = false, onSqlException = onSqlException) {
        if (resultSet.next()) map(resultSet) else null
    }
}

/**
 * Commits and closes a cleanly exhausted stream interruptibly on [dispatcher] so a stalled `COMMIT` reply honors the
 * query timeout and caller cancellation rather than blocking indefinitely inside [NonCancellable].
 */
private suspend fun commitAndCloseStream(state: StreamState, dispatcher: CoroutineDispatcher) {
    val connection = state.connection ?: return
    runStreamRead(state, dispatcher) {
        var failure: Throwable? = null
        state.rows?.let { failure = suppressCleanup(failure) { it.close() } }
        state.prepared?.let { failure = suppressCleanup(failure) { it.close() } }
        var committed = false
        if (failure == null) {
            failure = suppressCleanup(null) {
                connection.commit()
                committed = true
            }
        }
        if (state.closePhase.compareAndSet(ClosePhase.OPEN, ClosePhase.CLOSING)) {
            failure = suppressCleanup(failure) {
                finishTransaction(connection, committed, state.originalAutoCommit, primary = null)
            }
            failure = suppressCleanup(failure) { connection.close() }
        }
        if (failure != null) {
            throw (failure as? SQLException)?.let(PostgresFailures::translate) ?: failure
        }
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

private suspend fun releaseUncommittedStream(
    dispatcher: CoroutineDispatcher,
    state: StreamState,
    connection: Connection,
) {
    if (state.readInterrupted) {
        closeStreamInBackground(state, connection)
        return
    }
    withContext(NonCancellable) {
        val finished = withTimeoutOrNull(STREAM_CLOSE_TIMEOUT) {
            dispatcher.jdbcRead { rollbackAndClose(state, connection) }
            true
        }
        if (finished == null) {
            abortAndClose(state, connection)
        }
    }
}

private fun rollbackAndClose(state: StreamState, connection: Connection) {
    if (state.closePhase.get() != ClosePhase.OPEN) return
    var failure: Throwable? = null
    state.rows?.let { failure = suppressCleanup(failure) { it.close() } }
    state.prepared?.let { failure = suppressCleanup(failure) { it.close() } }
    if (state.closePhase.get() == ClosePhase.OPEN) {
        failure = suppressCleanup(failure) {
            finishTransaction(connection, committed = false, state.originalAutoCommit, primary = null)
        }
    }
    if (state.closePhase.compareAndSet(ClosePhase.OPEN, ClosePhase.CLOSING)) {
        suppressCleanup(failure) { connection.close() }
    }
}

/**
 * Evicts [connection] immediately without waiting for a stalled server so a borrowed pool slot is never leaked when
 * polite cleanup times out or background close capacity is saturated. Coordinated through [StreamState.closePhase]
 * so exactly one thread ever calls `connection.close()`.
 */
private fun abortAndClose(state: StreamState, connection: Connection) {
    if (!state.closePhase.compareAndSet(ClosePhase.OPEN, ClosePhase.ABORTED)) return
    var failure = suppressCleanup(null) { connection.abort(PostgresTimeouts.DIRECT) }
    failure = suppressCleanup(failure) { state.rows?.close() }
    failure = suppressCleanup(failure) { state.prepared?.close() }
    suppressCleanup(failure) { connection.close() }
}

private fun closeStreamInBackground(state: StreamState, connection: Connection) {
    if (!streamClosePermits.tryAcquire()) {
        streamLog.debug(
            "Background PostgreSQL stream close permits saturated ({}); aborting connection immediately.",
            STREAM_CLOSE_LIMIT,
        )
        abortAndClose(state, connection)
        return
    }
    val closer = Thread.ofVirtual().name("wow-pg-stream-close").start {
        try {
            rollbackAndClose(state, connection)
        } finally {
            streamClosePermits.release()
        }
    }
    Thread.ofVirtual().name("wow-pg-stream-close-timer").start {
        try {
            closer.join(STREAM_CLOSE_TIMEOUT.inWholeMilliseconds)
            if (closer.isAlive) {
                closer.interrupt()
                abortAndClose(state, connection)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}

internal const val STREAM_CLOSE_LIMIT = 16
private val STREAM_CLOSE_TIMEOUT = 500.milliseconds
internal val streamClosePermits = Semaphore(STREAM_CLOSE_LIMIT)
private val streamLog = LoggerFactory.getLogger("me.ahoo.wow.postgres.query.PostgresQueryStream")
