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
import me.ahoo.wow.spi.StorageUnavailableException
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * Runs [block] with a connection of this data source in autocommit mode, pinned to `READ COMMITTED` when
 * [readCommitted] is true (#8446), and returns the connection with the autocommit mode and isolation level it was
 * borrowed in. When [durable] is true too, a connection whose commits do not wait for the disk is refused, as the data
 * source's store says ([CommitCheck], #10377).
 *
 * Every PostgreSQL store writes with single statements that must be durable once they return: an append reported
 * committed, a lease acquired, a checkpoint saved. A pool configured with `auto-commit=false` (a common Hibernate
 * setting a host may share with Wow) would open an implicit transaction for them that the pool rolls back when the
 * connection is returned, after the store reported success. Likewise, a database, role or pool configured with
 * `default_transaction_isolation` of `repeatable read` or `serializable` would fail contended writes (such as the
 * counter-row bump on appends) with SQLSTATE `40001`, and one configured with `synchronous_commit` of `off` would lose
 * reported commits in a crash. So the stores do not rely on the pool's defaults: they turn autocommit on, pin
 * `READ COMMITTED` and refuse asynchronous commits for what they borrow, asking each underlying physical connection
 * once (so a connection that needs nothing pays no round trip per borrow), and put the first two back as they found
 * them, so the pool and the next borrower see the connection unchanged.
 *
 * The few operations that need a transaction open one on the connection this gives them and restore autocommit
 * after it ([inTransaction]); read-only queries pass `readCommitted = false` since they immediately set
 * `REPEATABLE READ, READ ONLY` inside [inTransaction], and what only reads the catalog or builds an index passes
 * `durable = false`: a crash loses no fact of theirs.
 */
internal inline fun <T> DataSource.autoCommitted(
    readCommitted: Boolean = true,
    durable: Boolean = readCommitted,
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
            originalIsolation = pinReadCommitted(connection, if (durable) commits else null)
        }
        block(connection)
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        restoreConnection(connection, originalAutoCommit, originalIsolation, primary)
    }
}

/** Borrows a connection as the stores do, for the Wow modules that write to a store's database beside it. */
@InternalWowApi
object PostgresConnections {
    /**
     * Runs [block] with a connection of [source] in autocommit mode at `READ COMMITTED`, given back as it was borrowed;
     * fails on one whose `synchronous_commit` is `off`, as a store outside development does.
     */
    fun <T> use(source: DataSource, block: (Connection) -> T): T = source.autoCommitted(block = block)
}

/**
 * A connection refused because its commits do not wait for the disk (`synchronous_commit` is `off`). It is refused as
 * it is borrowed, before any statement of its borrower: an append answers it as `Unwritable`, any other call throws.
 */
@InternalWowApi
class AsynchronousCommitException(message: String) : StorageUnavailableException(message)

/**
 * What a store does about a connection whose `synchronous_commit` is `off`: PostgreSQL then answers a commit before its
 * WAL is on disk, and a crash of the server loses what the store has answered as committed (#10377). Outside
 * [development] the connection is refused, the message naming [store] and who set it; a store in development warns once.
 * Any other value waits for the server's own disk: `local` and `remote_write` give up a standby's guarantee only.
 *
 * [holdsFacts] is false while the store has opened snapshots alone: their log builds them again, so nothing is asked.
 * Opening any other port calls [requireDurable], moving it one way to true.
 */
internal class CommitCheck(
    private val store: String?,
    private val development: Boolean,
    @Volatile private var holdsFacts: Boolean = true,
) {
    private val warned = AtomicBoolean()

    /** Marks this store as holding facts that no log rebuilds: connections must commit durably from here on. */
    fun requireDurable() {
        holdsFacts = true
    }

    /** Whether there is nothing to ask a connection: its answer would change nothing. */
    val exempt: Boolean get() = !holdsFacts || warned.get()

    /**
     * Refuses [connection], whose `synchronous_commit` is `off` by [source] (`pg_settings.source`), or lets it pass in
     * development. A refused connection is ended: the setting is read when a connection opens, so the pool must not lend
     * this one again once it is corrected.
     */
    fun off(connection: Connection, source: String?) {
        val whose = if (store == null) "Wow's commits" else "the commits of the store $store (wow.stores.$store)"
        val found = "synchronous_commit is off for $whose: PostgreSQL answers a commit before it is on disk, so a crash " +
            "loses what was answered as committed. Set by ${setBy(source)}."
        if (development) {
            if (warned.compareAndSet(false, true)) {
                log.warn("$found Outside development the store refuses it.")
            }
            return
        }
        val message = if (store == null) found else "$found Or run the node for development."
        val refused = AsynchronousCommitException(message)
        suppressCleanup(refused) { connection.abort(PostgresTimeouts.DIRECT) }
        throw refused
    }

    /** Who set it, and how to undo it, by [source]: the names PostgreSQL gives them (`GucSource_Names`). */
    private fun setBy(source: String?): String = when (source) {
        "default", "environment variable", "configuration file", "command line", "override" ->
            "the server ($source); set it to on in postgresql.conf, with ALTER SYSTEM or on its command line"
        "global" -> "the server, for every role; undo it with ALTER ROLE ALL RESET synchronous_commit"
        "database" -> "the database; undo it with ALTER DATABASE ... RESET synchronous_commit"
        "user" -> "the role; undo it with ALTER ROLE ... RESET synchronous_commit"
        "database user" ->
            "the role in this database; undo it with ALTER ROLE ... IN DATABASE ... RESET synchronous_commit"
        "client" -> "the connection's start; take it out of the JDBC URL's options"
        "session" -> "a SET on the connection; take it out of the pool's init SQL or of the code that shares the pool"
        else -> "$source (pg_settings.source); set it to on there"
    }

    companion object {
        /** Of a data source no store set another for: every `off` is refused. */
        val REFUSING = CommitCheck(store = null, development = false)

        private val log = LoggerFactory.getLogger(CommitCheck::class.java)
    }
}

/**
 * Pins [connection] to [Connection.TRANSACTION_READ_COMMITTED] when its current isolation level is another concrete
 * level, returning the level to restore on release, or `null` when no change was needed (#8446); and, unless [commits]
 * is null or [CommitCheck.exempt], has it judge a connection whose `synchronous_commit` is `off` (#10377).
 *
 * Both are read in one round trip ([SESSION_PROBE]), and once: a physical connection that borrows at `READ COMMITTED`
 * and waits for its commits is remembered weakly by identity, so later borrows ask nothing. One whose commits were not
 * asked about, or were let pass, is remembered apart, as another store may still have to ask. A connection that borrows
 * at another level is never remembered: it is asked, pinned and restored every time.
 *
 * Without the commits to ask about, the level is the driver's `SHOW TRANSACTION ISOLATION LEVEL`: a `SELECT` takes a
 * snapshot, which a hot standby whose default is `serializable` refuses.
 */
internal fun pinReadCommitted(connection: Connection, commits: CommitCheck?): Int? {
    val identity = physicalConnection(connection)
    if (verified.contains(identity)) {
        return null
    }
    val asked = commits?.takeUnless { it.exempt }
    if (asked == null && isolated.contains(identity)) {
        return null
    }
    var known = isolated
    val current = if (asked == null) {
        connection.transactionIsolation
    } else {
        val session = sessionOf(connection)
        if (session.synchronousCommit == "off") {
            asked.off(connection, session.source)
        } else {
            known = verified
        }
        session.isolation
    }
    if (current == Connection.TRANSACTION_READ_COMMITTED || current == Connection.TRANSACTION_NONE) {
        known.add(identity)
        return null
    }
    connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
    return current
}

/** A connection's isolation level and `synchronous_commit`, with the [source] that set the latter when it is `off`. */
private class SessionSettings(val isolation: Int, val synchronousCommit: String, val source: String?)

/**
 * Reads [SessionSettings] in one round trip. `CASE` reads `pg_settings`, which lists every setting, only for an `off`:
 * a connection that is asked at every borrow does not pay for it.
 */
internal const val SESSION_PROBE: String =
    "SELECT current_setting('transaction_isolation'), current_setting('synchronous_commit'), " +
        "CASE WHEN current_setting('synchronous_commit') = 'off' " +
        "THEN (SELECT source FROM pg_settings WHERE name = 'synchronous_commit') END"

private fun sessionOf(connection: Connection): SessionSettings = connection.createStatement().use { statement ->
    statement.executeQuery(SESSION_PROBE).use { row ->
        check(row.next()) { "PostgreSQL answers no row to [$SESSION_PROBE]." }
        SessionSettings(
            isolation = isolationOf(row.getString(1)),
            synchronousCommit = checkNotNull(row.getString(2)) { "PostgreSQL answers no synchronous_commit." },
            source = row.getString(3),
        )
    }
}

private fun isolationOf(level: String?): Int = when (level) {
    "read committed" -> Connection.TRANSACTION_READ_COMMITTED
    "read uncommitted" -> Connection.TRANSACTION_READ_UNCOMMITTED
    "repeatable read" -> Connection.TRANSACTION_REPEATABLE_READ
    "serializable" -> Connection.TRANSACTION_SERIALIZABLE
    else -> error("PostgreSQL answers an isolation level Wow does not know: $level.")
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

/** The physical connections at `READ COMMITTED` whose commits wait for the disk: never asked again. */
private val verified = WeakIdentitySet()

/** The physical connections at `READ COMMITTED` whose commits were not asked about, or were let pass. */
private val isolated = WeakIdentitySet()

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
 * trip of its own when [block] starts with a prepared statement: it gets the connection as a [BoundConnection], whose
 * first prepared statement carries it.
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
