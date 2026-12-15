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

import org.postgresql.PGConnection
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * Runs [block] with a connection of this data source in autocommit mode, pinned to `READ COMMITTED` when
 * [readCommitted] is true (#8446), and returns the connection with the autocommit mode and isolation level it was
 * borrowed in.
 *
 * Every PostgreSQL store writes with single statements that must be durable once they return: an append reported
 * committed, a lease acquired, a checkpoint saved. A pool configured with `auto-commit=false` (a common Hibernate
 * setting a host may share with Wow) would open an implicit transaction for them that the pool rolls back when the
 * connection is returned, after the store reported success. Likewise, a database, role or pool configured with
 * `default_transaction_isolation` of `repeatable read` or `serializable` would fail contended writes (such as the
 * counter-row bump on appends) with SQLSTATE `40001`. So the stores do not rely on the pool's defaults: they turn
 * autocommit on and pin `READ COMMITTED` for what they borrow, probing each underlying physical connection once (so
 * connections already at `READ COMMITTED` pay no per-borrow `SHOW TRANSACTION ISOLATION LEVEL` round-trip) and putting
 * both back as they found them, so the pool and the next borrower see the connection unchanged.
 *
 * The few operations that need a transaction open one on the connection this gives them and restore autocommit
 * after it ([inTransaction]); read-only queries pass `readCommitted = false` since they immediately set
 * `REPEATABLE READ, READ ONLY` inside [inTransaction].
 */
internal inline fun <T> DataSource.autoCommitted(block: (Connection) -> T): T =
    autoCommitted(readCommitted = true, block = block)

internal inline fun <T> DataSource.autoCommitted(
    readCommitted: Boolean,
    block: (Connection) -> T,
): T = connection.use { connection ->
    val originalAutoCommit = connection.autoCommit
    if (!originalAutoCommit) {
        connection.autoCommit = true
    }
    var originalIsolation: Int? = null
    var primary: Throwable? = null
    try {
        if (readCommitted) {
            originalIsolation = pinReadCommitted(connection)
        }
        block(connection)
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        restoreConnection(connection, originalAutoCommit, originalIsolation, primary)
    }
}

/**
 * Pins [connection] to [Connection.TRANSACTION_READ_COMMITTED] when its current isolation level is another concrete
 * level, returning the level to restore on release, or `null` when no change was needed (#8446).
 *
 * `PgConnection.getTransactionIsolation()` issues a `SHOW TRANSACTION ISOLATION LEVEL` network round-trip on every
 * call even through HikariCP's proxy. Once an underlying physical connection is confirmed to borrow at
 * `TRANSACTION_READ_COMMITTED` or `TRANSACTION_NONE`, it is remembered weakly by identity so subsequent borrows skip
 * the query; connections that borrow at another level are never cached and are always pinned and restored.
 */
internal fun pinReadCommitted(connection: Connection): Int? {
    val identity = physicalConnection(connection)
    if (verifiedReadCommitted.contains(identity)) {
        return null
    }
    val current = connection.transactionIsolation
    if (current == Connection.TRANSACTION_READ_COMMITTED || current == Connection.TRANSACTION_NONE) {
        verifiedReadCommitted.add(identity)
        return null
    }
    connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
    return current
}

private fun physicalConnection(connection: Connection): Any {
    if (connection is PGConnection) {
        return connection
    }
    return try {
        if (connection.isWrapperFor(PGConnection::class.java)) {
            connection.unwrap(PGConnection::class.java) ?: connection
        } else {
            connection
        }
    } catch (_: SQLException) {
        connection
    }
}

private val verifiedReadCommitted = WeakIdentitySet()

/**
 * Lock-free-read weak identity set: holds weak references keyed by object identity (`===`) so retired physical JDBC
 * connections are collected without leaking and hot-path lookups take no locks.
 */
internal class WeakIdentitySet {
    private val entries = ConcurrentHashMap<Key, Boolean>()
    private val queue = ReferenceQueue<Any>()

    fun contains(target: Any): Boolean = entries.containsKey(Lookup(target))

    fun add(target: Any) {
        expunge()
        entries[Entry(target, queue)] = java.lang.Boolean.TRUE
    }

    internal fun expunge() {
        while (true) {
            val stale = queue.poll() as? Key ?: return
            entries.remove(stale)
        }
    }

    private sealed interface Key {
        val hash: Int
        fun referent(): Any?
    }

    private class Lookup(private val target: Any) : Key {
        override val hash: Int = System.identityHashCode(target)
        override fun referent(): Any = target
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = other is Key && target === other.referent()
    }

    private class Entry(target: Any, queue: ReferenceQueue<Any>) : WeakReference<Any>(target, queue), Key {
        override val hash: Int = System.identityHashCode(target)
        override fun referent(): Any? = get()
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Key) return false
            val mine = get() ?: return false
            return mine === other.referent()
        }
    }
}

/** Restores [originalIsolation] and [originalAutoCommit] on [connection], suppressing secondary failures on [primary]. */
internal fun restoreConnection(
    connection: Connection,
    originalAutoCommit: Boolean,
    originalIsolation: Int?,
    primary: Throwable?,
) {
    var failure = primary
    if (originalIsolation != null) {
        failure = suppressCleanup(failure) { connection.transactionIsolation = originalIsolation }
    }
    if (!originalAutoCommit) {
        failure = suppressCleanup(failure) { connection.autoCommit = false }
    }
    if (primary == null && failure != null) {
        throw failure
    }
}

/**
 * Runs [block] in one transaction of [connection]: commits when it returns, rolls back whatever it did when it
 * throws, and leaves the connection in the autocommit mode it found it in. The transaction is bounded on the server
 * by the connection's network timeout first, or by [statementMillis] for its statements, is [readOnly] when asked
 * (and then reads one snapshot, `REPEATABLE READ`), and commits [asynchronous]ly, without waiting for its WAL flush,
 * when asked ([PostgresTimeouts.transactionBound]), and only it: `SET LOCAL` ends with it. The bound costs no round
 * trip of its own: [block] gets the connection as a [BoundConnection], whose first statement carries it.
 */
internal inline fun <T> inTransaction(
    connection: Connection,
    statementMillis: Long? = null,
    readOnly: Boolean = false,
    asynchronous: Boolean = false,
    block: (Connection) -> T,
): T {
    val original = connection.autoCommit
    connection.autoCommit = false
    var committed = false
    var primary: Throwable? = null
    try {
        val bound = PostgresTimeouts.transactionBound(connection, statementMillis, readOnly, asynchronous)
        return block(BoundConnection(connection, bound)).also {
            connection.commit()
            committed = true
        }
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        finishTransaction(connection, committed, original, primary)
    }
}

/** Rolls back when uncommitted and restores [original] autocommit, suppressing secondary failures on [primary]. */
internal fun finishTransaction(connection: Connection, committed: Boolean, original: Boolean, primary: Throwable?) {
    var failure = primary
    if (!committed) {
        failure = suppressCleanup(failure) { connection.rollback() }
    }
    failure = suppressCleanup(failure) { connection.autoCommit = original }
    if (primary == null && failure != null) {
        throw failure
    }
}

/** Runs cleanup [action], attaching any thrown failure to [primary] as suppressed or rethrowing when none exists. */
internal fun runCleanup(primary: Throwable?, action: () -> Unit) {
    val failure = suppressCleanup(primary, action)
    if (primary == null && failure != null) {
        throw failure
    }
}

/** Runs cleanup [action], attaching any thrown failure to [current] as suppressed or returning it when none exists. */
internal fun suppressCleanup(current: Throwable?, action: () -> Unit): Throwable? = try {
    action()
    current
} catch (@Suppress("TooGenericExceptionCaught") secondary: Throwable) {
    if (current != null) {
        current.addSuppressed(secondary)
        current
    } else {
        secondary
    }
}
