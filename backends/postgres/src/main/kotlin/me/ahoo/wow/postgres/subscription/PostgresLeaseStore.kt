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
import me.ahoo.wow.postgres.commits
import me.ahoo.wow.postgres.jdbc
import me.ahoo.wow.postgres.pinReadCommitted
import me.ahoo.wow.postgres.subscription.PostgresLeaseStatements.ACQUIRE
import me.ahoo.wow.postgres.subscription.PostgresLeaseStatements.DELETE_EXPIRED
import me.ahoo.wow.postgres.subscription.PostgresLeaseStatements.HEARTBEAT
import me.ahoo.wow.postgres.subscription.PostgresLeaseStatements.LEAVE
import me.ahoo.wow.postgres.subscription.PostgresLeaseStatements.MEMBERS
import me.ahoo.wow.postgres.subscription.PostgresLeaseStatements.OWNERS
import me.ahoo.wow.postgres.subscription.PostgresLeaseStatements.RELEASE
import me.ahoo.wow.postgres.subscription.PostgresLeaseStatements.RENEW
import me.ahoo.wow.postgres.suppressCleanup
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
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
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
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
 * the pool they share. A connection that fails as a connection ([PostgresFailures.breaksConnection]) is given back and
 * the failure thrown; the next operation borrows another. A statement the server cancelled fails its operation alone:
 * the connection is kept. The pool lends the commands one connection less, and a pool that detects leaks reports this
 * one once. An acquisition is an upsert whose update applies only when the
 * stored lease has expired or belongs to the acquiring node; PostgreSQL re-checks that condition against the latest
 * row after waiting for a concurrent writer, so concurrent acquisitions have exactly one winner. A release keeps the
 * row with expiry 0, so the next acquisition continues its epoch.
 *
 * Times come from [clock], so they are the calling node's: keep the TTL well above the nodes' clock skew. JDBC calls
 * run on [dispatcher], virtual threads by default; the pool's lending on a virtual thread of its own ([borrow]).
 *
 * An acquisition, a renewal and a heartbeat take at most the TTL they are given, and no call more than the store's
 * [operationTimeout] (`wow.postgres.operation-timeout`) ([LeaseStore]'s time bound), the wait for the operation ahead
 * of them on the connection included: since the store's operations run one at a time, a renewal would otherwise wait
 * behind an acquisition held by a row lock, or a read whose reply was lost, past its TTL (#9796). No call waits for its
 * reply longer than the shortest TTL this store has been given, once it has been given one (a release, a leave and a
 * read of the owners or members have no TTL of their own), so none holds the connection longer than a renewal may wait.
 * Borrowing a new connection, after one was lost, waits for the pool at most what is left of the call's bound, one
 * lending at a time: a connection the pool lends later is the next call's, or goes back unused at the close. A call
 * that runs out of its time waiting for the connection fails as transient ([SQLTimeoutException]) and leaves it to the
 * operation ahead; one that runs out waiting for its reply loses its connection (pgjdbc closes it) and fails as
 * transient; the next operation borrows another. The server may still apply its write: an autocommitted statement
 * carries no server bound ([PostgresTimeouts]).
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
    /**
     * How long any call may take, all of it: its store's `operation-timeout`, the network timeout of the connections
     * [dataSource] lends ([PostgresTimeouts.timed]).
     */
    private val operationTimeout: Duration = PostgresTimeouts.OPERATION,
    /** The node's observer, told when the member records long expired cannot be deleted. */
    private val observer: Observer = Observer.NONE,
) : LeaseStore, AutoCloseable {
    init {
        require(operationTimeout.isPositive()) {
            "A lease store's operation timeout must be positive: $operationTimeout."
        }
    }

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
            val left = minOf(minOf(ttl, operationTimeout) - started.elapsedNow(), expired.deleteBound(ttl))
            deleteExpired(service, membership, before, left.coerceAtLeast(1.milliseconds))
        }
        return member
    }

    /**
     * Deletes the member records of [membership] of [service] that expired before [before] ([LeaseStore.heartbeat]),
     * its reply waited for at most [within]: what is left of the heartbeat's bound, at most a quarter of its TTL. A
     * delete that fails or times out (which loses the pinned connection, as any timeout does) is given up, told to
     * [observer] and logged at DEBUG: the heartbeat has written its record, and the next due heartbeat deletes them.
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
            Fatals.fatalIn(failure)?.let { throw it }
            val target = if (membership.isEmpty()) service else "$service/$membership"
            observer.observed(NodeStepFailed.of(NodeStepFailed.Step.LEASE_CLEANUP, target, failure))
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
     * The connection the operations run on, one at a time ([pinning]); null until the first and after a failure.
     * Written under [pinning], or by a [close] that stopped waiting for it, which takes it to give it back ([borrow]).
     */
    private val expired = ExpiredMembers(clock)

    @Volatile
    private var pinned: PinnedLeaseConnection? = null

    /** The pool's lending of a connection no call has taken yet ([borrow]): written under [pinning]. */
    @Volatile
    private var lending: LeaseLending? = null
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
     * ([Connection.abort]) and given back, so its statement fails; a connection the pool still lends goes back unused
     * as it arrives, and an operation waiting for it fails as closed ([borrow]). Both steps are best effort there,
     * logged when they fail: neither throws out of the close.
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
            lending?.giveBack()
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
            lending?.let { pending ->
                lending = null
                pending.giveBack()
            }
            pinned?.let { held ->
                pinned = null
                held.release()
            }
        } finally {
            pinning.unlock()
        }
    }

    /**
     * Runs [sql] on the pinned connection, the whole call taking at most [within] when given, and never more than
     * [operationTimeout]: the wait for the operation ahead of it ([lockWithin]), then for its reply, with what is left
     * and at most the [shortest] TTL ([holding], [bounded]). A call with nothing left once it has the connection fails
     * ([busy]), its statement never sent. Borrowing a connection after one was lost is inside the bound ([borrow]).
     */
    private suspend fun <T> execute(
        sql: String,
        within: Duration? = null,
        block: PreparedStatement.() -> T,
    ): T {
        val started = TimeSource.Monotonic.markNow()
        val bound = if (within == null || within > operationTimeout) operationTimeout else within
        return dispatcher.jdbc {
            lockWithin(bound, started)
            try {
                check(!closed) { CLOSED }
                val held = pinned ?: borrow(bound, started)
                val left = bound - started.elapsedNow()
                if (!left.isPositive()) {
                    throw busy(bound)
                }
                try {
                    bounded(held.connection, holding(left)) {
                        held.connection.prepareStatement(sql).use { it.block() }
                    }
                } catch (failure: SQLException) {
                    if (PostgresFailures.breaksConnection(failure) || held.connection.isClosed) {
                        pinned = null
                        runCatching { held.release() }
                    }
                    throw failure
                }
            } finally {
                pinning.unlock()
            }
        }
    }

    /**
     * Takes [pinning], waiting for it at most what is left of [within] since [started]: a call whose time
     * runs out first fails as transient ([busy]) without it. As in [closeWithin], a lock handed over as the time runs
     * out, or as the call is cancelled, is not left held (#7620).
     */
    private suspend fun lockWithin(within: Duration, started: TimeSource.Monotonic.ValueTimeMark) {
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
     * A connection of the pool, pinned, waiting for the pool at most what is left of [within] since [started]. The pool
     * lends it on a thread of its own ([LeaseLending]), one lending at a time: a call whose time runs out first fails
     * as transient ([SQLTimeoutException]), holding nothing, and leaves the lending to the next call, which takes the
     * connection without asking the pool again; a close gives it back unused. It is pinned before [closed] is read
     * again, so a close that stopped waiting while the pool lent it either finds it pinned and aborts it, or is seen
     * here: then the connection goes back to the pool unused and the operation fails as closed, its statement never
     * prepared.
     */
    private fun borrow(within: Duration, started: TimeSource.Monotonic.ValueTimeMark): PinnedLeaseConnection {
        // A lending that failed with no call waiting for it is passed over: this call asks the pool again.
        val pending = lending?.takeUnless { it.future.isCompletedExceptionally }
            ?: LeaseLending(::lent).also { lending = it }
        val held = try {
            awaited(pending, within, started)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            // A store closed meanwhile gives back what the pool still lends; the next call takes it otherwise.
            if (closed) {
                pending.giveBack()
            }
            throw failure
        }
        lending = null
        check(pending.take()) { CLOSED }
        pinned = held
        if (closed) {
            pinned = null
            val closing = IllegalStateException(CLOSED)
            runCatching { held.release() }.onFailure(closing::addSuppressed)
            throw closing
        }
        return held
    }

    /** What [pending] lends, waited for at most what is left of [within] since [started] (see [borrow]). */
    private fun awaited(pending: LeaseLending, within: Duration, started: TimeSource.Monotonic.ValueTimeMark) = try {
        val left = (within - started.elapsedNow()).inWholeMilliseconds.coerceAtLeast(0)
        pending.future.get(left, TimeUnit.MILLISECONDS)
    } catch (timeout: TimeoutException) {
        throw SQLTimeoutException("The pool lent the lease store no connection within this call's $within.", timeout)
    } catch (failure: ExecutionException) {
        // A lending that failed closed its own connection.
        lending = null
        throw failure.cause ?: failure
    }

    /**
     * A connection of the pool in autocommit at `READ COMMITTED` whose commits wait for the disk, with what to restore
     * when it goes back ([PinnedLeaseConnection.release]); one that fails on the way goes back as it was.
     */
    private fun lent(): PinnedLeaseConnection {
        val connection = dataSource.connection
        var restoreAutoCommit = false
        var originalIsolation: Int? = null
        try {
            if (!connection.autoCommit) {
                connection.autoCommit = true
                restoreAutoCommit = true
            }
            originalIsolation = pinReadCommitted(connection, dataSource.commits)
            return PinnedLeaseConnection(connection, restoreAutoCommit, originalIsolation)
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
         * `operation-timeout` (30 seconds by default), and the close runs in Spring's destroy phase, which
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
    }
}
