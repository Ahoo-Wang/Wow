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

package me.ahoo.wow.postgres.subscription

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.postgres.PostgresFailures
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.PostgresTimeouts
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.postgres.jdbc
import me.ahoo.wow.postgres.pinReadCommitted
import me.ahoo.wow.postgres.suppressCleanup
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.subscription.ExpiredMembers
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.spi.subscription.WowVersion
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.time.Clock
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The [LeaseStore] on PostgreSQL: one row per (service, group, partition) in `wow_lease`, the group's service and name
 * each a column of its own, and one per (service, membership, node), with the node's internal address and the names of
 * the lease groups it serves (`groups`), in `wow_lease_member`, `membership` `''` for the service's own.
 *
 * Every operation is one autocommitted statement, on a connection the store borrows once and keeps:
 * the store's operations run one at a time on it, so a renewal never waits behind the commands for a connection of
 * the pool they share. A connection that fails as a connection ([PostgresFailures.isTransient]) is given back and the
 * failure thrown; the next operation borrows another. The pool lends the commands one connection less, and a pool
 * that detects leaks reports this one once. An acquisition is an upsert whose update applies only when the
 * stored lease has expired or belongs to the acquiring node; PostgreSQL re-checks that condition against the latest
 * row after waiting for a concurrent writer, so concurrent acquisitions have exactly one winner. A release keeps the
 * row with expiry 0, so the next acquisition continues its epoch.
 *
 * Times come from [clock], so they are the calling node's: keep the TTL well above the nodes' clock skew. JDBC calls
 * run on [dispatcher], virtual threads by default.
 *
 * An acquisition, a renewal and a heartbeat take at most the TTL they are given, never more than the connection's own
 * network timeout (`wow.postgres.operation-timeout`) ([LeaseStore]'s time bound), the wait for the operation ahead of
 * them on the connection included: since the store's operations run one at a time, a renewal would otherwise wait
 * behind an acquisition held by a row lock, or a read whose reply was lost, past its TTL (#9796). No call waits for
 * its reply longer than the shortest TTL this store has been given, once it has been given one (a release, a leave
 * and a read of the owners or members have no TTL of their own), so none holds the connection longer than a renewal
 * may wait. Borrowing a new connection, after one was lost, waits as the pool does. A call that runs out of its time waiting for the
 * connection fails as transient ([SQLTimeoutException]) and leaves it to the operation ahead; one that runs out
 * waiting for its reply loses its connection (pgjdbc closes it) and fails as transient; the next operation borrows
 * another. The server may still apply its write: an autocommitted statement carries no server bound
 * ([PostgresTimeouts]).
 *
 * A heartbeat also deletes the member records of its membership long expired ([LeaseStore.heartbeat],
 * [ExpiredMembers]): one statement on the key's service and membership, at most once per TTL.
 *
 * Closing it gives the connection back to the pool, once the operation that holds it, if any, is done, waiting for it
 * at most [closeTimeout]; an operation after that fails. Its store closes it when it is closed
 * ([me.ahoo.wow.spi.store.Store.close]).
 */
@InternalWowApi
class PostgresLeaseStore(
    private val dataSource: DataSource,
    private val clock: Clock = Clock.systemUTC(),
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the tables are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
    /** How long [close] waits for the operation holding the connection: [CLOSE_TIMEOUT]; a test's own. */
    private val closeTimeout: Duration = CLOSE_TIMEOUT,
    /** The version of Wow the member records carry: this node's ([WowVersion.CURRENT]); a test's own. */
    private val wowVersion: String? = WowVersion.CURRENT,
) : LeaseStore, AutoCloseable {
    /** Claims the tables' format ([PostgresFormat]) and creates them when missing. */
    fun createSchema() {
        dataSource.autoCommitted { connection ->
            PostgresFormat.schema(connection, ddl, listOf(LEASES to FORMAT, MEMBERS_TABLE to FORMAT), DDL)
        }
    }

    override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
        val now = clock.millis()
        return single(ACQUIRE, ::leaseOf, within = given(ttl)) {
            setString(1, group.service)
            setString(2, group.name)
            setInt(3, partition)
            setString(4, owner)
            setLong(5, now + ttl.inWholeMilliseconds)
            setLong(6, now)
            setLong(7, now)
        }
    }

    /** One statement for every partition. */
    override suspend fun renew(
        group: LeaseGroup,
        partitions: Collection<Int>,
        owner: String,
        ttl: Duration
    ): List<Lease> {
        if (partitions.isEmpty()) {
            return emptyList()
        }
        val now = clock.millis()
        return execute(RENEW, within = given(ttl)) {
            setLong(1, now + ttl.inWholeMilliseconds)
            setString(2, group.service)
            setString(3, group.name)
            setString(4, owner)
            setArray(5, connection.createArrayOf("integer", partitions.toTypedArray()))
            setLong(6, now)
            executeQuery().use { rows -> rows.map(::leaseOf) }
        }
    }

    override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean = execute(
        RELEASE,
        within = shortest(),
    ) {
        setString(1, group.service)
        setString(2, group.name)
        setInt(3, partition)
        setString(4, owner)
        setLong(5, clock.millis())
        executeUpdate() == 1
    }

    override suspend fun owners(group: LeaseGroup): List<Lease> = execute(OWNERS, within = shortest()) {
        setString(1, group.service)
        setString(2, group.name)
        setLong(3, clock.millis())
        executeQuery().use { rows -> rows.map(::leaseOf) }
    }

    override suspend fun heartbeat(
        service: String,
        node: String,
        address: String,
        ttl: Duration,
        groups: Set<String>,
        membership: String,
    ): Member {
        val started = TimeSource.Monotonic.markNow()
        val expiresAt = clock.millis() + ttl.inWholeMilliseconds
        val sorted = groups.toSortedSet()
        val member = execute(HEARTBEAT, within = given(ttl)) {
            setString(1, service)
            setString(2, membership)
            setString(3, node)
            setString(4, address)
            setLong(5, expiresAt)
            setArray(6, connection.createArrayOf("text", sorted.toTypedArray()))
            setString(7, wowVersion)
            executeUpdate()
            Member(service, node, address, expiresAt, sorted, wowVersion, membership)
        }
        expired.due(service, membership, ttl)?.let { before ->
            val left = minOf(ttl - started.elapsedNow(), expired.deleteBound(ttl))
            deleteExpired(service, membership, before, left.coerceAtLeast(1.milliseconds))
        }
        return member
    }

    /**
     * Deletes the member records of [membership] of [service] that expired before [before] ([LeaseStore.heartbeat]),
     * its reply waited for at most [within]: what is left of the heartbeat's bound, at most a quarter of its TTL. A
     * delete that fails or times out (which loses the pinned connection, as any timeout does) is given up, logged at
     * DEBUG: the heartbeat has written its record, and the next due heartbeat deletes them.
     */
    private suspend fun deleteExpired(service: String, membership: String, before: Long, within: Duration) {
        try {
            execute(DELETE_EXPIRED, within) {
                setString(1, service)
                setString(2, membership)
                setLong(3, before)
                executeUpdate()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            log.debug(
                "Deleting the member records of {} [{}] expired before {} failed; a later heartbeat will.",
                service,
                membership,
                before,
                failure,
            )
        }
    }

    override suspend fun members(service: String, membership: String): List<Member> = execute(
        MEMBERS,
        within = shortest(),
    ) {
        setString(1, service)
        setString(2, membership)
        setLong(3, clock.millis())
        executeQuery().use { rows -> rows.map(::memberOf) }
    }

    override suspend fun leave(service: String, node: String, membership: String) {
        execute(LEAVE, within = shortest()) {
            setString(1, service)
            setString(2, membership)
            setString(3, node)
            executeUpdate()
        }
    }

    /**
     * The connection the operations run on, one at a time ([pinning]); null until the first and after a failure. Written
     * under [pinning], or by a [close] that stopped waiting for it, which takes it to give it back ([borrow]).
     */
    private val expired = ExpiredMembers(clock)

    private class Pinned(
        val connection: Connection,
        val restoreAutoCommit: Boolean,
        val originalIsolation: Int?,
    )

    @Volatile
    private var pinned: Pinned? = null
    private val pinning = Mutex()

    /** The shortest TTL a call has given this store ([given]), in milliseconds: [Long.MAX_VALUE] until one has. */
    private val shortestTtl = AtomicLong(Long.MAX_VALUE)

    /** [ttl], recorded as the shortest given this store when it is ([shortest]). */
    private fun given(ttl: Duration): Duration {
        shortestTtl.accumulateAndGet(ttl.inWholeMilliseconds.coerceAtLeast(1), ::minOf)
        return ttl
    }

    /** The shortest TTL a call has given this store ([given]), or null before any has: what bounds the other calls. */
    private fun shortest(): Duration? = shortestTtl.get().takeIf { it != Long.MAX_VALUE }?.milliseconds

    /**
     * How long a call may hold the connection waiting for its reply: what is [left] of its own bound, and never more
     * than the [shortest] TTL, so that a call with a long TTL (a snapshot or access lease) does not hold the
     * connection longer than a renewal with a short one may wait for it.
     */
    private fun holding(left: Duration?): Duration? {
        val shortest = shortest() ?: return left
        return if (left == null || left > shortest) shortest else left
    }

    /** Whether it was closed ([close]): written under [pinning], or by a [close] that stopped waiting for it. */
    @Volatile
    private var closed = false

    /**
     * Gives the pinned connection back, once the operation holding it is done: an operation after that fails. It waits
     * for that operation at most [closeTimeout]. An operation still running then has its connection aborted
     * ([Connection.abort]) and given back, so its statement fails; one still borrowing a connection gives it back
     * unused and fails as closed ([borrow]). Both steps are best effort there, logged when they fail: neither throws
     * out of the close.
     */
    override fun close(): Unit = runBlocking { closeWithin() }

    /**
     * [close]'s suspending body: records `pinning`'s acquisition inside `withTimeoutOrNull` so a handover as
     * [closeTimeout] runs out is unlocked cleanly rather than left held forever (#7620), and a handover on cancellation
     * unlocks `pinning` before propagating.
     */
    internal suspend fun closeWithin() {
        var locked = false
        try {
            withTimeoutOrNull(closeTimeout) {
                pinning.lock()
                locked = true
            }
        } catch (cancelled: CancellationException) {
            if (locked) {
                pinning.unlock()
            }
            throw cancelled
        }
        if (!locked) {
            closed = true
            log.warn(
                "A lease operation was still running {} into the store's close: it is ended, and fails.",
                closeTimeout,
            )
            pinned?.let { held ->
                pinned = null
                runCatching { held.connection.abort(Runnable::run) }
                    .onFailure { log.warn("Aborting the lease store's connection failed; giving it back.", it) }
                runCatching { held.connection.close() }
                    .onFailure { log.warn("Giving the lease store's aborted connection back failed.", it) }
            }
            return
        }
        try {
            closed = true
            pinned?.let { held ->
                pinned = null
                release(held)
            }
        } finally {
            pinning.unlock()
        }
    }

    /**
     * Runs [sql] on the pinned connection, the whole call taking at most [within] when given: the wait for the
     * operation ahead of it ([lockWithin]), then for its reply, with what is left and at most the [shortest] TTL
     * ([holding], [bounded]). A call with nothing left once it has the connection fails ([busy]), its statement
     * never sent. Borrowing a connection after one was lost waits as the pool does, outside the bound.
     */
    private suspend fun <T> execute(
        sql: String,
        within: Duration? = null,
        block: PreparedStatement.() -> T,
    ): T {
        val started = TimeSource.Monotonic.markNow()
        return dispatcher.jdbc {
            lockWithin(within, started)
            try {
                check(!closed) { CLOSED }
                val held = pinned ?: borrow()
                val left = within?.let { it - started.elapsedNow() }
                if (left != null && !left.isPositive()) {
                    throw busy(within)
                }
                try {
                    bounded(held.connection, holding(left)) {
                        held.connection.prepareStatement(sql).use { it.block() }
                    }
                } catch (failure: SQLException) {
                    if (PostgresFailures.isTransient(failure) || held.connection.isClosed) {
                        pinned = null
                        runCatching { release(held) }
                    }
                    throw failure
                }
            } finally {
                pinning.unlock()
            }
        }
    }

    /**
     * Takes [pinning], waiting for it at most what is left of [within] since [started] when given: a call whose time
     * runs out first fails as transient ([busy]) without it. As in [closeWithin], a lock handed over as the time runs
     * out, or as the call is cancelled, is not left held (#7620).
     */
    private suspend fun lockWithin(within: Duration?, started: TimeSource.Monotonic.ValueTimeMark) {
        if (within == null) {
            pinning.lock()
            return
        }
        var locked = false
        try {
            // A time already run out returns null at once.
            withTimeoutOrNull(within - started.elapsedNow()) {
                pinning.lock()
                locked = true
            }
        } catch (cancelled: CancellationException) {
            if (locked) {
                pinning.unlock()
            }
            throw cancelled
        }
        if (!locked) {
            throw busy(within)
        }
    }

    /** The failure of a call whose time ran out before the operation ahead of it gave the connection up. */
    private fun busy(within: Duration): SQLTimeoutException =
        SQLTimeoutException(
            "The lease store's connection stayed busy with an earlier operation past this call's $within."
        )

    /**
     * Runs [block] with [connection] waiting at most [within] for a reply, when that is shorter than its own network
     * timeout, and gives it its own back after; a connection the timeout closed keeps none.
     */
    private inline fun <T> bounded(connection: Connection, within: Duration?, block: () -> T): T {
        val own = connection.networkTimeout
        val millis = within?.inWholeMilliseconds?.coerceIn(1, Int.MAX_VALUE.toLong())?.toInt()
        if (millis == null || own in 1..millis) {
            return block()
        }
        connection.setNetworkTimeout(PostgresTimeouts.DIRECT, millis)
        try {
            return block()
        } finally {
            // A connection whose timeout cannot be given back is closed: the next operation fails on it, gives it up.
            if (!connection.isClosed) {
                runCatching { connection.setNetworkTimeout(PostgresTimeouts.DIRECT, own) }
                    .onFailure { runCatching { connection.close() } }
            }
        }
    }

    /**
     * A connection of the pool, pinned. It is pinned before [closed] is read again, so a close that stopped waiting
     * while the pool lent it either finds it pinned and aborts it, or is seen here: then the connection goes back to
     * the pool unused, with its original autocommit flag restored, and the operation fails as closed, its statement
     * never prepared.
     */
    private fun borrow(): Pinned {
        val connection = dataSource.connection
        var restoreAutoCommit = false
        var originalIsolation: Int? = null
        try {
            if (!connection.autoCommit) {
                connection.autoCommit = true
                restoreAutoCommit = true
            }
            originalIsolation = pinReadCommitted(connection)
            val held = Pinned(connection, restoreAutoCommit, originalIsolation)
            pinned = held
            if (closed) {
                pinned = null
                throw IllegalStateException(CLOSED)
            }
            return held
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            if (!connection.isClosed) {
                if (originalIsolation != null) {
                    suppressCleanup(failure) { connection.transactionIsolation = originalIsolation }
                }
                if (restoreAutoCommit) {
                    suppressCleanup(failure) { connection.autoCommit = false }
                }
            }
            suppressCleanup(failure) { connection.close() }
            throw failure
        }
    }

    /** Restores the borrowed connection's isolation and autocommit (when still open) before returning it to the pool. */
    private fun release(held: Pinned) {
        var primary: Throwable? = null
        if (!held.connection.isClosed) {
            if (held.originalIsolation != null) {
                primary = suppressCleanup(primary) {
                    held.connection.transactionIsolation = held.originalIsolation
                }
            }
            if (held.restoreAutoCommit) {
                primary = suppressCleanup(primary) { held.connection.autoCommit = false }
            }
        }
        primary = suppressCleanup(primary) { held.connection.close() }
        if (primary != null) {
            throw primary
        }
    }

    private suspend fun <T> single(
        sql: String,
        row: (ResultSet) -> T,
        within: Duration?,
        bind: PreparedStatement.() -> Unit,
    ): T? =
        execute(sql, within) {
            bind()
            executeQuery().use { rows -> if (rows.next()) row(rows) else null }
        }

    private fun leaseOf(row: ResultSet) = Lease(
        group = LeaseGroup(row.getString("service"), row.getString("lease_group")),
        partition = row.getInt("partition"),
        owner = row.getString("owner"),
        epoch = row.getLong("epoch"),
        expiresAt = row.getLong("expires_at"),
    )

    private fun memberOf(row: ResultSet) = Member(
        service = row.getString("service"),
        node = row.getString("node"),
        address = row.getString("address"),
        expiresAt = row.getLong("expires_at"),
        groups = (row.getArray("groups").array as Array<*>).mapTo(sortedSetOf()) { it as String },
        wowVersion = row.getString("wow_version"),
        membership = row.getString("membership"),
    )

    private fun <T> ResultSet.map(row: (ResultSet) -> T): List<T> {
        val values = ArrayList<T>()
        while (next()) {
            values += row(this)
        }
        return values
    }

    internal companion object {
        private val log = LoggerFactory.getLogger(PostgresLeaseStore::class.java)

        private const val CLOSED = "The lease store is closed."

        /**
         * How long a close waits for the operation holding the connection. A lease operation is one indexed statement,
         * done in milliseconds, and the node stops its subscriptions, which run them, before its stores close; so an
         * operation still running at close is one whose connection hangs. Its statement is bounded only by the store's
         * `operation-timeout` (five minutes by default), and the close runs in Spring's destroy phase, which
         * `spring.lifecycle.timeout-per-shutdown-phase` does not bound: five seconds keeps a hung connection from
         * holding the context's close for longer.
         */
        val CLOSE_TIMEOUT: Duration = 5.seconds

        const val LEASES = "wow_lease"
        const val MEMBERS_TABLE = "wow_lease_member"

        /** The layout version of both tables: their keys compare by code point (`COLLATE "C"`). */
        const val FORMAT = 1
        const val LEASE_COLUMNS = "service, lease_group, partition, owner, epoch, expires_at"

        val DDL = listOf(
            """
            CREATE TABLE IF NOT EXISTS $LEASES (
                service text COLLATE "C" NOT NULL,
                lease_group text COLLATE "C" NOT NULL,
                partition integer NOT NULL,
                owner text NOT NULL,
                epoch bigint NOT NULL,
                expires_at bigint NOT NULL,
                CONSTRAINT "${LEASES}__pkey" PRIMARY KEY (service, lease_group, partition)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS $MEMBERS_TABLE (
                service text COLLATE "C" NOT NULL,
                membership text COLLATE "C" NOT NULL,
                node text COLLATE "C" NOT NULL,
                address text NOT NULL,
                expires_at bigint NOT NULL,
                groups text[] NOT NULL DEFAULT '{}',
                wow_version text,
                CONSTRAINT "${MEMBERS_TABLE}__pkey" PRIMARY KEY (service, membership, node)
            )
            """.trimIndent(),
        )

        /**
         * Inserts a first lease at epoch 1, or takes over a stored one that has expired (parameter 7) or is the
         * acquirer's. The epoch stays when the acquirer still holds it live (parameter 6) and is one more otherwise.
         */
        val ACQUIRE = """
            INSERT INTO $LEASES AS l ($LEASE_COLUMNS) VALUES (?, ?, ?, ?, 1, ?)
            ON CONFLICT (service, lease_group, partition) DO UPDATE SET
                owner = excluded.owner,
                epoch = CASE WHEN l.owner = excluded.owner AND l.expires_at > ? THEN l.epoch ELSE l.epoch + 1 END,
                expires_at = excluded.expires_at
            WHERE l.expires_at <= ? OR l.owner = excluded.owner
            RETURNING $LEASE_COLUMNS
        """.trimIndent()

        /** Renews the live leases of every partition in the array (parameter 5) the owner holds. */
        val RENEW = """
            UPDATE $LEASES SET expires_at = ?
            WHERE service = ? AND lease_group = ? AND owner = ? AND partition = ANY(?) AND expires_at > ?
            RETURNING $LEASE_COLUMNS
        """.trimIndent()

        const val RELEASE = "UPDATE $LEASES SET expires_at = 0 " +
            "WHERE service = ? AND lease_group = ? AND partition = ? AND owner = ? AND expires_at > ?"

        const val OWNERS = "SELECT $LEASE_COLUMNS FROM $LEASES " +
            "WHERE service = ? AND lease_group = ? AND expires_at > ? ORDER BY partition"

        const val MEMBER_COLUMNS = "service, membership, node, address, expires_at, groups, wow_version"

        const val HEARTBEAT = "INSERT INTO $MEMBERS_TABLE ($MEMBER_COLUMNS) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (service, membership, node) " +
            "DO UPDATE SET address = excluded.address, expires_at = excluded.expires_at, groups = excluded.groups, " +
            "wow_version = excluded.wow_version"

        const val MEMBERS = "SELECT $MEMBER_COLUMNS FROM $MEMBERS_TABLE " +
            "WHERE service = ? AND membership = ? AND expires_at > ? ORDER BY node"

        const val LEAVE = "DELETE FROM $MEMBERS_TABLE WHERE service = ? AND membership = ? AND node = ?"
        const val DELETE_EXPIRED = "DELETE FROM $MEMBERS_TABLE WHERE service = ? AND membership = ? AND expires_at < ?"
    }
}
