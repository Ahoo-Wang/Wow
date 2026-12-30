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

package me.ahoo.wow.postgres

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.causesOf
import org.postgresql.core.BaseConnection
import org.postgresql.core.QueryExecutor
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLRecoverableException
import java.sql.SQLTransientException
import java.util.concurrent.Semaphore

/**
 * Tells a transient failure of PostgreSQL from a defect: the first is a [StorageUnavailableException], so the runtime
 * answers it as a retryable error, the second stays the driver's exception.
 *
 * Transient are the JDBC transient and recoverable exceptions (a pool that timed out handing out a connection
 * included), the SQL states of a connection that failed or that the server ended, and those of a statement the server
 * cancelled:
 *
 * - class `08`, connection exception (refused, reset, closed);
 * - `57P01` admin shutdown, `57P02` crash shutdown, `57P03` cannot connect now (a server restarting);
 * - `53300` too many connections, a server at its capacity: a [StorageBusyException];
 * - `57014` query canceled (by `statement_timeout` among others), `55P03` lock not available (by `lock_timeout`): the
 *   server rolled the statement back, and its connection is still sound ([breaksConnection]).
 */
internal object PostgresFailures {
    private const val CONNECTION_EXCEPTION_CLASS = "08"
    private const val TOO_MANY_CONNECTIONS = "53300"

    /** The SQLSTATE of a statement cancelled, by `statement_timeout` among others. */
    const val QUERY_CANCELED = "57014"
    private val CANCELLED_STATES = setOf(QUERY_CANCELED, PostgresSchema.LOCK_NOT_AVAILABLE)
    private val TRANSIENT_STATES = setOf("57P01", "57P02", "57P03", TOO_MANY_CONNECTIONS) + CANCELLED_STATES
    private val REFUSED_CLASSES = listOf("22", "54")

    /** Whether [failure], or an exception it was caused by, is a transient failure of the server or the connection. */
    fun isTransient(failure: SQLException): Boolean =
        causesOf(failure).filterIsInstance<SQLException>().any { it.transient }

    /**
     * Whether [failure] is a transient one ([isTransient]) of the connection itself, which is not used again: not a
     * statement the server cancelled ([isCancelled]), whose connection serves the next.
     */
    fun breaksConnection(failure: SQLException): Boolean =
        causesOf(failure).filterIsInstance<SQLException>().any { it.transient && !isCancelled(it) }

    /** Whether the server cancelled the statement: `57014` ([QUERY_CANCELED]), or `55P03`, a lock not available. */
    fun isCancelled(failure: SQLException): Boolean = failure.sqlState in CANCELLED_STATES

    private val SQLException.transient: Boolean
        get() = this is SQLTransientException ||
            this is SQLRecoverableException ||
            sqlState?.startsWith(CONNECTION_EXCEPTION_CLASS) == true ||
            sqlState in TRANSIENT_STATES

    /**
     * Whether PostgreSQL refused a value as it is, for good: class `22`, data exception (a
     * `\u0000` its `jsonb` and `text` do not take, `22P05`; a value out of range), and class `54`, program limit
     * exceeded (an index row too large, `54000`). Writing it again fails the same way.
     */
    fun isRefused(failure: SQLException): Boolean =
        failure.sqlState?.let { state -> REFUSED_CLASSES.any { state.startsWith(it) } } == true

    /** [failure], a refusal ([isRefused]), as the [StorageRefusedException] every backend refuses a value with. */
    fun refusal(failure: SQLException): StorageRefusedException =
        StorageRefusedException(
            "PostgreSQL refuses the value (SQLSTATE ${failure.sqlState}): ${failure.message}",
            failure
        )

    /** [failure] as a refusal ([refusal]) when PostgreSQL refused a value ([isRefused]); else [failure] is thrown. */
    fun refusedOrThrow(failure: SQLException): StorageRefusedException =
        if (isRefused(failure)) refusal(failure) else throw failure

    /**
     * [failure] as a [StorageUnavailableException] when it [isTransient], as a [StorageRefusedException] when
     * PostgreSQL refused the value ([isRefused]), else as it is.
     */
    fun translate(failure: SQLException): Exception = when {
        failure.sqlState == TOO_MANY_CONNECTIONS ->
            StorageBusyException("PostgreSQL has no connection to spare; retry later.", failure)
        isTransient(failure) -> StorageUnavailableException("PostgreSQL is unavailable; retry later.", failure)
        isRefused(failure) -> refusal(failure)
        else -> failure
    }
}

/** Runs [block] on this dispatcher, a transient [SQLException] thrown as a [StorageUnavailableException]. */
internal suspend fun <T> CoroutineDispatcher.jdbc(block: suspend CoroutineScope.() -> T): T = withContext(this) {
    try {
        block()
    } catch (failure: SQLException) {
        throw PostgresFailures.translate(failure)
    }
}

/**
 * [jdbc] for a read its caller may give up on: cancelling the caller interrupts the thread blocked in the driver, which
 * closes the connection's socket, so the read ends at once and the pool replaces its broken connection instead of
 * waiting out the store's operation timeout. Only for reads in autocommit, read-only query transactions, or repeatable
 * missing-table registry checks (which may record a removed snapshot table, safe to repeat as snapshot loads already
 * do): a write interrupted half-way has an unknown outcome.
 */
internal suspend fun <T> CoroutineDispatcher.jdbcRead(block: () -> T): T = runInterruptible(this) {
    try {
        block()
    } catch (failure: InterruptedException) {
        throw failure
    } catch (failure: SQLException) {
        rethrowIfInterrupted(failure)
        throw PostgresFailures.translate(failure)
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        // The driver reports its interruption as an I/O failure, which block may have translated: it is the caller's
        // cancellation.
        rethrowIfInterrupted(failure)
        throw failure
    }
}

/** Converts [failure] into an [InterruptedException] when the read thread was interrupted by caller cancellation. */
private fun rethrowIfInterrupted(failure: Exception) {
    if (Thread.currentThread().isInterrupted) {
        throw InterruptedException(failure.message).apply { initCause(failure) }
    }
}

/**
 * Runs [block] in a read-only PostgreSQL transaction ([inTransaction]) with [statementMillis], sending a bounded
 * fire-and-forget `CancelRequest` if [jdbcRead] interrupts the socket so a healthy server stops the statement at once.
 */
internal inline fun <T> inReadTransaction(
    connection: Connection,
    statementMillis: Long?,
    block: (Connection) -> T,
): T {
    // Capture before inTransaction so an interrupt closing the Hikari proxy still reaches pgjdbc's QueryExecutor.
    val executor = queryExecutorOf(connection)
    return try {
        inTransaction(connection, statementMillis, readOnly = true, block = block)
    } catch (error: SQLException) {
        // Only cancel when pgjdbc actually closed the connection on interrupt: an open connection stays in the pool
        // and cancelling it after return could kill the next borrower's statement (#10642).
        if (Thread.currentThread().isInterrupted && executor != null && executor.isClosed) {
            cancelQueryInBackground(executor)
        }
        throw error
    }
}

internal fun queryExecutorOf(connection: Connection): QueryExecutor? = runCatching {
    if (connection.isWrapperFor(BaseConnection::class.java)) {
        connection.unwrap(BaseConnection::class.java).queryExecutor
    } else {
        null
    }
}.getOrNull()

/**
 * Sends a fire-and-forget PostgreSQL `CancelRequest` on a bounded virtual thread after [jdbcRead] interrupted its
 * socket, so a running statement on a healthy server stops instead of outliving the caller and holding a backend slot,
 * while a paused server never delays returning to the caller.
 */
internal fun cancelQueryInBackground(executor: QueryExecutor) {
    if (!pgCancelPermits.tryAcquire()) {
        pgCancelLog.debug(
            "Skipped background PostgreSQL query cancel: {} cancel requests already in flight.",
            PG_CANCEL_LIMIT,
        )
        return
    }
    Thread.ofVirtual().name("wow-pg-cancel").start {
        try {
            executor.sendQueryCancel()
        } catch (@Suppress("TooGenericExceptionCaught") ignored: Exception) {
            // Best-effort server cancel; the caller has already returned.
        } finally {
            pgCancelPermits.release()
        }
    }
}

private const val PG_CANCEL_LIMIT = 16

/** Bounds concurrent fire-and-forget PostgreSQL cancel requests so a paused server cannot stack threads. */
private val pgCancelPermits = Semaphore(PG_CANCEL_LIMIT)
private val pgCancelLog = LoggerFactory.getLogger(PostgresFailures::class.java)
