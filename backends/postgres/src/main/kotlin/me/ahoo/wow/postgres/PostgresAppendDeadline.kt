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

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.util.concurrent.TimeUnit

/**
 * The bound of one append, [millis] (`append-timeout`) in all, from the call's start (#8522), as MongoDB's
 * `AppendDeadline` bounds its round trips: its wait for a dispatcher thread and for a connection, its statements and the
 * locks they wait for, alone or in a group. A store's first use of a type, its table made sure of under the schema's
 * bound, counts too.
 *
 * - **Nothing left once a connection is lent:** the append is not sent ([within] throws), so it is surely not appended.
 * - **The client** waits what is left for each reply (the connection's network timeout), at least the server's bound and
 *   [PostgresTimeouts]' margin, so that the server gives up first. It never loosens the timeout the connection was lent
 *   with: an `operation-timeout`, or a pool's `socketTimeout`, below that ends the wait first, the append unknown.
 * - **The server** is told what is left with each insert, in the same message ([prefixed]): one
 *   `SELECT set_config('statement_timeout', …, true), set_config('lock_timeout', …, true)`, local to the implicit
 *   transaction of the autocommitted statement, so they end with it. Not `SET LOCAL`: outside a transaction block the
 *   server answers each with a warning, which it also writes to its own log, two lines an insert (#8735). A statement
 *   the server cancels at the bound (`57014`, `55P03`) rolled back and committed nothing ([cancelledFirst]). The bound
 *   is whole seconds, rounded down, at least one: a few statement texts, which pgjdbc keeps prepared, rather than one
 *   for each millisecond left, and each text is kept ([prefixedText]) rather than built for every insert.
 *
 * Not covered: a commit's wait for its WAL flush or a synchronous standby, which no `statement_timeout` ends; the
 * client's network timeout ends it, and the append is answered unknown.
 */
internal class PostgresAppendDeadline(
    val millis: Long,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** When the call started, by [nanoTime]. */
    private val started = nanoTime()

    /** How many inserts this append sent with the server's bound. */
    private var inserts = 0

    /** Whether the server answered an insert of this append with its result: that one stands, whatever fails after. */
    private var answered = false

    /** What is left of [millis], in milliseconds; zero or less once it passed. */
    fun left(): Long = millis - TimeUnit.NANOSECONDS.toMillis(nanoTime() - started)

    /**
     * Runs [block] on [connection], just lent, with its network timeout what is left, at least the server's bound and
     * the margin, and never above the one it was lent with, then gives it back the timeout it had. Throws a [SQLTimeoutException] and sends nothing when nothing
     * is left.
     */
    inline fun <T> within(connection: Connection, block: () -> T): T {
        val left = left()
        if (left <= 0) {
            throw SQLTimeoutException("The append-timeout of ${millis}ms passed before the append was sent.")
        }
        val original = connection.networkTimeout
        val wanted = maxOf(left, serverMillis(left) + MARGIN_MILLIS).coerceAtMost(Int.MAX_VALUE.toLong())
        val network = if (original > 0) minOf(original.toLong(), wanted) else wanted
        connection.setNetworkTimeout(PostgresTimeouts.DIRECT, network.toInt())
        var primary: Throwable? = null
        try {
            return block()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if (!connection.isClosed) {
                runCleanup(primary) { connection.setNetworkTimeout(PostgresTimeouts.DIRECT, original) }
            }
        }
    }

    /** [sql], an insert of the append, after the server's bound of what is left now ([PREFIX_STATEMENTS] statements). */
    fun prefixed(sql: String): String {
        inserts++
        return prefixedText(sql, serverMillis(left()))
    }

    /**
     * Whether [failure] is the server's cancel of this append's first insert at its bound: that statement rolled back,
     * and no other of the append's inserts ran before it, so nothing of the append committed. Not once the insert's
     * result was read ([query]): it committed, and a later statement was cancelled, one that gives the connection back
     * as it was lent among them.
     */
    fun cancelledFirst(failure: SQLException): Boolean = inserts == 1 && !answered && isCancelled(failure)

    /**
     * [cancel], the server's of the append at its bound, as the transient failure it is: nothing was appended, and the
     * same request may be sent again ([PostgresFailures.translate]'s retryable storage error).
     */
    fun expired(cancel: SQLException): SQLTimeoutException = SQLTimeoutException(
        "The append-timeout of ${millis}ms passed: the server cancelled the append, which committed nothing.",
        cancel.sqlState,
        cancel,
    )

    /**
     * The rows of [statement], prepared from [prefixed] SQL: its execution's results past the bound's, the insert's
     * own result set. The insert ran in autocommit, so once it answers, it has committed.
     */
    fun query(statement: PreparedStatement): ResultSet {
        var isResultSet = statement.execute()
        answered = true
        repeat(PREFIX_STATEMENTS) { isResultSet = statement.moreResults }
        if (!isResultSet) throw SQLException("The append's insert returned no rows.")
        return statement.resultSet
    }

    internal companion object {
        /** How many statements [prefixed] puts before the insert: each answers a result of its own first. */
        const val PREFIX_STATEMENTS = 1

        /** How many insert texts [prefixedText] keeps, the most recently used: a group's text varies with its shape. */
        internal const val KEPT = 256

        /** An insert text after one bound, [server] milliseconds. */
        private class Prefixed(val server: Long, val text: String)

        /** The prefixed texts kept, the last bound of each insert text, by access order, at most [KEPT]. */
        private val kept = object : LinkedHashMap<String, Prefixed>(KEPT, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Prefixed>): Boolean =
                size > KEPT
        }

        private const val LOAD_FACTOR = 0.75f

        /**
         * [sql] after the server's bound of [server] milliseconds: the text kept for the same [sql] and bound, built and
         * kept otherwise. Both settings are local (`set_config`'s `is_local`), so they end with the statement's implicit
         * transaction, and a `SELECT` draws no warning where a `SET LOCAL` outside a transaction block does.
         */
        fun prefixedText(sql: String, server: Long): String = synchronized(kept) {
            kept[sql]?.takeIf { it.server == server }?.text
                ?: (
                    "SELECT set_config('statement_timeout', '$server', true), " +
                        "set_config('lock_timeout', '$server', true); $sql"
                    ).also { kept[sql] = Prefixed(server, it) }
        }

        /** How much earlier than the client the server gives up, as [PostgresTimeouts.serverMillis] has it. */
        private const val MARGIN_MILLIS = 1_000L

        /** The server's bound of a statement sent with [left] milliseconds left: whole seconds, at least one. */
        fun serverMillis(left: Long): Long =
            maxOf(MARGIN_MILLIS, (left - MARGIN_MILLIS) / MARGIN_MILLIS * MARGIN_MILLIS)

        /** `57014` (a statement cancelled, by `statement_timeout` among others) or `55P03` (a lock not available). */
        fun isCancelled(failure: SQLException): Boolean =
            failure.sqlState == QUERY_CANCELED || failure.sqlState == LOCK_NOT_AVAILABLE

        private const val QUERY_CANCELED = "57014"
        private const val LOCK_NOT_AVAILABLE = "55P03"
    }
}
