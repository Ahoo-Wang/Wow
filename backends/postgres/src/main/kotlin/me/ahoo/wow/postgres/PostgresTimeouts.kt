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

import me.ahoo.wow.api.annotation.InternalWowApi
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReferenceArray
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How long a store's calls to PostgreSQL may wait for a reply (JDBC's network timeout, the socket's read timeout in
 * pgjdbc) on PostgreSQL: without one, a reply lost on the way blocks its caller forever, pgjdbc's
 * socket reads having no timeout by default. Every connection a store borrows has [OPERATION] unless its store sets
 * another (`wow.postgres.operation-timeout`) or the application's pool sets a shorter one; the schema's statements (format records, tables, indexes) have [DDL],
 * as an index built over a large table may take minutes. A call that times out loses its connection (pgjdbc closes
 * it, the pool replaces it) and fails as an I/O error: a transient failure, a write's outcome unknown. The queries
 * keep their own budget (`statement_timeout`) on the connections of their own data source, and their reads run
 * interruptibly ([jdbcRead]) so a lost reply or a caller that leaves ends the read and its connection at the budget
 * instead of waiting forever; their schema reads take the store's `operation-timeout`.
 *
 * Each transaction a store opens tells the server the same bound with `SET LOCAL` ([boundTransaction]):
 * its statements and lock waits stop a margin before the client gives up ([serverMillis]), and it may sit idle at most
 * twice as long, so a crashed node's open transaction is ended by the server. `SET LOCAL` ends with the transaction:
 * nothing stays on a connection the application's own pool lends again. An autocommitted statement carries no server
 * bound, except the log's append, which sends its own with the insert ([PostgresAppendDeadline]): a client-side query
 * timeout would have pgjdbc open a connection to cancel it, which, against a database that stopped answering, holds
 * the caller past its own timeout.
 */
@InternalWowApi
object PostgresTimeouts {
    /** The default timeout of a store's calls besides the schema's. */
    val OPERATION: Duration = 30.seconds

    /** The timeout of the schema's statements. */
    val DDL: Duration = 5.minutes

    /**
     * [dataSource], each connection it lends bounded by [timeout]: one instance for one data source and timeout, so
     * stores of one database still find each other by their data source.
     */
    @JvmStatic
    fun timed(dataSource: DataSource, timeout: Duration = OPERATION): DataSource =
        timedSources.computeIfAbsent(dataSource to timeout) { TimedDataSource(dataSource, timeout) }

    /** One store's own [timed], whose connections [commits] judges ([autoCommitted]): not shared with another store. */
    internal fun timed(dataSource: DataSource, timeout: Duration, commits: CommitCheck): DataSource =
        TimedDataSource(dataSource, timeout, commits)

    /** The underlying [DataSource] behind any [timed] wrapper, or [dataSource] itself. */
    internal fun unwrap(dataSource: DataSource): DataSource {
        var current = dataSource
        while (current is TimedDataSource) {
            current = current.delegate
        }
        return current
    }

    private val timedSources = ConcurrentHashMap<Pair<DataSource, Duration>, DataSource>()

    /** Runs [block] with [connection] bounded by [DDL], then gives it back the timeout it had. */
    internal inline fun <T> ddl(connection: Connection, block: () -> T): T {
        val original = connection.networkTimeout
        connection.setNetworkTimeout(DIRECT, DDL.inWholeMilliseconds.toInt())
        var primary: Throwable? = null
        try {
            return block()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            runCleanup(primary) { connection.setNetworkTimeout(DIRECT, original) }
        }
    }

    /** pgjdbc applies a network timeout to its socket; the executor, for drivers that abort with one, runs inline. */
    internal val DIRECT = Executor { it.run() }

    /** How much earlier than its client the server gives up a statement, so that it cancels it first. */
    private const val MARGIN_MILLIS: Int = 1_000

    /**
     * The server's bound of a statement on a connection whose client waits [networkMillis]: [MARGIN_MILLIS] less, at
     * least a second; 0 (none) on a connection without a network timeout.
     */
    fun serverMillis(networkMillis: Int): Int =
        if (networkMillis <= 0) 0 else maxOf(networkMillis - MARGIN_MILLIS, MARGIN_MILLIS)

    /**
     * Bounds the transaction [connection] has just opened by its network timeout: its statements and its
     * lock waits by [serverMillis], its idle time, between two statements, by twice the network timeout. A query's
     * transaction gives its own budget instead ([statementMillis]) and is [readOnly], of one snapshot
     * ([TransactionBound]). One round trip, before the transaction's first statement (`SET TRANSACTION ISOLATION
     * LEVEL` fails after a query); nothing on a connection without a network timeout that is given neither. A store's
     * own transaction sends them with its first statement instead ([inTransaction]).
     */
    fun boundTransaction(connection: Connection, statementMillis: Long? = null, readOnly: Boolean = false) {
        val bound = transactionBound(connection, statementMillis, readOnly)
        connection.createStatement().use { it.execute(bound.alone) }
    }

    /**
     * The bound of a transaction of [connection], as [boundTransaction] sends it. One instance for each network
     * timeout, statement budget, read-only and asynchronous flag seen lately: a store's transactions take theirs without
     * building it again. An [asynchronous] transaction commits without waiting for its WAL flush
     * (`synchronous_commit = off`), for writes another durable commit covers.
     */
    internal fun transactionBound(
        connection: Connection,
        statementMillis: Long?,
        readOnly: Boolean,
        asynchronous: Boolean = false,
    ): TransactionBound {
        val network = connection.networkTimeout
        val millis = statementMillis ?: NO_BUDGET
        val slot = (31 * (31 * (31 * network + millis.hashCode()) + readOnly.hashCode()) + asynchronous.hashCode())
            .mod(BOUNDS)
        val known = bounds.get(slot)
        return if (known != null && known.isFor(network, millis, readOnly, asynchronous)) {
            known
        } else {
            TransactionBound(network, millis, readOnly, asynchronous).also { bounds.set(slot, it) }
        }
    }

    /** No statement budget of its own: the transaction's statements are bounded by the network timeout. */
    private const val NO_BUDGET = -1L

    /** How many bounds [transactionBound] keeps: a few data sources' stores and their queries' budgets. */
    private const val BOUNDS = 16

    private val bounds = AtomicReferenceArray<TransactionBound>(BOUNDS)

    /**
     * The statements that bound a transaction on a connection whose client waits [network] milliseconds: its
     * statements by [statementMillis] (or [NO_BUDGET]: the server's bound), [readOnly], and [asynchronous] (its commit
     * does not wait for its WAL flush); [count] of them, as a statement's [prefix] or [alone].
     *
     * A [readOnly] transaction is a query's, and reads one snapshot: `REPEATABLE READ`, so a read of two statements (a
     * keyset window's two parts, an offset page's rows and total) answers as of one moment, never with a row a commit
     * between them moved from one to the other. A write transaction pins `READ COMMITTED` (#8446), so a database or
     * role configured with `default_transaction_isolation` of `repeatable read` or `serializable` cannot turn contended
     * writes into `40001` serialization failures. A transaction that only reads pays nothing for `REPEATABLE READ`: its
     * snapshot is taken at its first query, as `READ COMMITTED` takes one at each, and at this level a primary fails it
     * for no serialization, which only a write or a row lock can meet. (A standby may still cancel a query that
     * conflicts with its recovery, at any level; one snapshot held over two statements is exposed to that a little
     * longer.)
     */
    internal class TransactionBound(
        private val network: Int,
        private val statementMillis: Long,
        private val readOnly: Boolean,
        private val asynchronous: Boolean = false,
    ) {
        private val statements: List<String> = buildList {
            val server = serverMillis(network)
            add(
                if (readOnly) {
                    "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"
                } else {
                    "SET TRANSACTION ISOLATION LEVEL READ COMMITTED"
                },
            )
            if (asynchronous) add("SET LOCAL synchronous_commit = off")
            val budget = if (statementMillis == NO_BUDGET) server.toLong() else statementMillis
            if (budget > 0) add("SET LOCAL statement_timeout = $budget")
            if (server > 0) {
                add("SET LOCAL lock_timeout = $server")
                add("SET LOCAL idle_in_transaction_session_timeout = ${2L * network}")
            }
        }

        /** How many statements, each answering one result before the statement they prefix. */
        val count: Int = statements.size

        /** The statements on their own. */
        val alone: String = statements.joinToString("; ")

        /** The statements as the start of another statement's text. */
        val prefix: String = statements.joinToString("") { "$it; " }

        fun isFor(network: Int, statementMillis: Long, readOnly: Boolean, asynchronous: Boolean): Boolean =
            this.network == network && this.statementMillis == statementMillis && this.readOnly == readOnly &&
                this.asynchronous == asynchronous
    }
}

/**
 * A [DataSource] whose connections are bounded by [timeout] when they are lent, unless the application's pool bounds
 * them tighter already (pgjdbc's `socketTimeout`): Wow's default never loosens a timeout the application chose. A
 * pool such as HikariCP gives a connection its own default back when it is returned, so the next borrower of the pool
 * sees it unchanged. It carries what its store does about asynchronous [commits], which whoever borrows from it asks.
 */
private class TimedDataSource(
    val delegate: DataSource,
    timeout: Duration,
    val commits: CommitCheck = CommitCheck.REFUSING,
) : DataSource by delegate {
    private val millis = timeout.inWholeMilliseconds.toInt()

    override fun getConnection(): Connection = delegate.connection.bounded()

    override fun getConnection(username: String?, password: String?): Connection =
        delegate.getConnection(username, password).bounded()

    /** Bounded by [millis], unless the pool's driver already bounds it tighter (its own `socketTimeout`). */
    private fun Connection.bounded(): Connection = try {
        val current = networkTimeout
        if (current == 0 || current > millis) setNetworkTimeout(PostgresTimeouts.DIRECT, millis)
        this
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
        suppressCleanup(failure) { close() }
        throw failure
    }

    override fun <T : Any?> unwrap(iface: Class<T>): T =
        if (iface.isInstance(this)) iface.cast(this) else delegate.unwrap(iface)

    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isInstance(this) || delegate.isWrapperFor(iface)
}

/** What is done about asynchronous commits on this data source's connections: as its store says, else refused. */
internal val DataSource.commits: CommitCheck get() = (this as? TimedDataSource)?.commits ?: CommitCheck.REFUSING
