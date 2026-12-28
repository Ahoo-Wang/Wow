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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.spi.Fatals
import org.springframework.context.SmartLifecycle
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The change detection of the catalog: every [interval], it lists each database's tables and
 * views (their uuid, metadata modification time and a fingerprint of their columns, `system.tables` and
 * `system.columns`: the time is in seconds, so an `ALTER` in the second of the last look shows only in the columns)
 * and when each last got a `wow_catalog` row, and
 * sends `SyncSource` for each table whose listing changed since it last looked, or that is gone: the source's
 * aggregate reads the table again and applies the trust rules. Its first look of a database, at startup, syncs every
 * table but those whose source the catalog holds as the warehouse lists them ([HeldCatalogSource]), which a sync would
 * leave as they are, and every table the catalog holds a source of there ([sources]) that the warehouse no longer
 * lists: one dropped while the catalog was down is marked missing too.
 *
 * Of the nodes of the service one watches, the one [isLeader] says. The others ask neither the warehouse nor [sources],
 * and forget what they saw: one that takes over looks as at its start, so nothing that changed in between is missed.
 *
 * It sends through the node's [CommandClient] as [CALLER], a catalog administrator (`SyncSource` reads only what the warehouse says, so whoever sends
 * it changes nothing the warehouse does not). A failed look is logged and tried again at the next one.
 */
class CatalogWatcher(
    private val catalog: WarehouseCatalog,
    private val commands: () -> CommandClient,
    private val interval: Duration,
    private val sources: CatalogSources,
    private val launch: (loop: String, round: suspend () -> Boolean) -> Job,
    private val maxBackoff: Duration = DEFAULT_MAX_BACKOFF,
    private val clock: () -> Long = System::nanoTime,
    private val wallClock: Clock = Clock.systemUTC(),
    /** Whether this node is the one that watches, asked at each look. */
    private val isLeader: suspend () -> Boolean = { true },
    /** Releases this node's watch lease on graceful stop so another node takes over promptly. */
    private val releaseLeader: suspend () -> Unit = {},
    /** Whom the catalog trusts now: a source adopted from a writer it trusts no more is synced at the first look. */
    private val trustedWriters: TrustedWriters = TrustedWriters.NONE,
    /**
     * How many held tables skipped at start or takeover are re-verified per subsequent look, so catalog rule upgrades
     * and manual restarts still re-evaluate every table without causing a startup burst; `0` disables paced recheck.
     */
    private val recheckPerLook: Int = DEFAULT_RECHECK_PER_LOOK,
    /**
     * How often a long look re-acquires the watch lease between tables so leadership does not flap while syncing slow
     * or failing tables; [Duration.ZERO] disables mid-look renewal.
     */
    private val leaseRenewEvery: Duration = Duration.ZERO,
) : SmartLifecycle {

    /** Health state of the warehouse watcher, read concurrently by Actuator without touching the warehouse. */
    data class HealthSnapshot(
        /** Wall-clock time of the last look at which every configured database answered, or null before one has. */
        val lastAllSucceededAt: Instant? = null,
        /** Configured databases that failed at the latest look, mapped to problem code or exception class name. */
        val failingDatabases: Map<String, String> = emptyMap(),
        /** Tables (`<database>.<table>`) currently failing to sync, mapped to problem code or exception class name. */
        val failingTables: Map<String, String> = emptyMap(),
        /** Whether this node currently holds the watch lease; false while standing by for another node. */
        val watching: Boolean = true,
    )

    private data class FailureBackoff(
        val listing: String?,
        val attempts: Int,
        val nextAttemptAtNanos: Long,
        val error: String,
    )

    private data class SyncFailure(
        val error: String,
        val logDetail: String,
        val cause: Throwable? = null,
    )

    private class LeaseState(
        var renewedAtNanos: Long,
        var lost: Boolean = false,
    )

    /** Each table's listing as of its last successful sync, by `<database>\u0000<table>`. */
    private val seen = HashMap<String, String>()

    /** Per-table failure backoff while a failing table's listing stays unchanged, by `<database>\u0000<table>`. */
    private val backoffs = HashMap<String, FailureBackoff>()

    /** Failing databases from the latest look, by database name to problem code or exception class name. */
    private val databaseFailures = LinkedHashMap<String, String>()

    /** The databases whose sources the catalog holds were read into [seen]: once each, at their first look. */
    private val reconciled = HashSet<String>()

    /** Held tables skipped at start or takeover, drained at [recheckPerLook] per subsequent look. */
    private val pendingRecheck = LinkedHashSet<String>()
    private var lastAllSucceededAt: Instant? = null
    private var watching: Boolean = true

    @Volatile
    private var health: HealthSnapshot = HealthSnapshot()

    @Volatile
    private var job: Job? = null

    init {
        require(!interval.isNegative) { "The catalog watch interval is never negative." }
        require(!maxBackoff.isNegative) { "The catalog watch max backoff is never negative." }
        require(recheckPerLook >= 0) { "The catalog watch recheckPerLook is never negative." }
        require(!leaseRenewEvery.isNegative) { "The catalog watch leaseRenewEvery is never negative." }
    }

    /** Returns the latest immutable health snapshot of this watcher. */
    fun healthSnapshot(): HealthSnapshot = health

    /**
     * Looks at the warehouse once: the tables whose listing changed since the last look are synced. A node that does not
     * watch ([isLeader]) looks at nothing.
     */
    suspend fun look(): Int {
        if (!leads()) {
            standBy()
            return 0
        }
        val leaseState = LeaseState(clock())
        watching = true
        if (catalog.databases.isEmpty()) {
            lastAllSucceededAt = wallClock.instant()
            publishHealth()
            return 0
        }
        val snapshots = readSnapshots()
        val (synced, firstFailure) = try {
            lookDatabases(snapshots, leaseState)
        } finally {
            publishHealth()
        }
        if (!leaseState.lost) {
            firstFailure?.let { throw it }
        }
        return synced
    }

    private suspend fun lookDatabases(
        snapshots: Map<String, DatabaseWatchSnapshot>,
        leaseState: LeaseState,
    ): Pair<Int, Exception?> {
        var synced = 0
        var recheckBudget = recheckPerLook
        var firstFailure: Exception? = null
        for (database in catalog.databases) {
            if (!renewLeaseIfDue(leaseState)) break
            val snapshot = snapshots[database] ?: DatabaseWatchSnapshot(emptyList(), emptyMap())
            val (count, usedRecheck, failure) = lookDatabase(database, snapshot, recheckBudget, leaseState)
            synced += count
            recheckBudget -= usedRecheck
            if (failure != null) {
                firstFailure = collectFailure(firstFailure, failure)
            }
            publishHealth()
            if (leaseState.lost) break
        }
        if (!leaseState.lost && renewLeaseIfDue(leaseState) && firstFailure == null) {
            lastAllSucceededAt = wallClock.instant()
        }
        return synced to firstFailure
    }

    private suspend fun renewLeaseIfDue(leaseState: LeaseState): Boolean {
        if (leaseState.lost) return false
        if (!leaseRenewEvery.isPositive || clock() - leaseState.renewedAtNanos < leaseRenewEvery.toNanos()) {
            return true
        }
        if (leads()) {
            leaseState.renewedAtNanos = clock()
            return true
        }
        leaseState.lost = true
        standBy()
        return false
    }

    private suspend fun leads(): Boolean = forEveryDatabase { isLeader() }

    /** Forgets what was seen: another node watches, and what changes meanwhile is found at a first look again. */
    private fun standBy() {
        watching = false
        seen.clear()
        reconciled.clear()
        pendingRecheck.clear()
        backoffs.clear()
        databaseFailures.clear()
        publishHealth()
    }

    private suspend fun readSnapshots(): Map<String, DatabaseWatchSnapshot> =
        forEveryDatabase { catalog.watchSnapshot() }

    /** Runs [read], on which the look of every database rests: its failure marks each of them failing. */
    private suspend fun <T> forEveryDatabase(read: suspend () -> T): T = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // A whole-pass failure marks every database failing.
        failure: Exception,
    ) {
        rethrowIfFatal(failure)
        recordAllDatabasesFailure(errorOf(failure))
        throw failure
    }

    private fun recordAllDatabasesFailure(error: String) {
        watching = true
        catalog.databases.forEach { database -> databaseFailures[database] = error }
        publishHealth()
    }

    private suspend fun lookDatabase(
        database: String,
        snapshot: DatabaseWatchSnapshot,
        recheckBudget: Int,
        leaseState: LeaseState,
    ): Triple<Int, Int, Exception?> {
        val snapshotFailure = snapshot.failure
        if (snapshotFailure != null) {
            if (snapshotFailure is CancellationException) {
                throw snapshotFailure
            }
            rethrowIfFatal(snapshotFailure)
            databaseFailures[database] = errorOf(snapshotFailure)
            return Triple(0, 0, snapshotFailure)
        }
        return try {
            val (count, usedRecheck) = syncDatabase(database, snapshot, recheckBudget, leaseState)
            if (!leaseState.lost) {
                databaseFailures.remove(database)
            }
            Triple(count, usedRecheck, null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // One failing database never stops the remaining ones.
            failure: Exception,
        ) {
            rethrowIfFatal(failure)
            databaseFailures[database] = errorOf(failure)
            Triple(0, 0, failure)
        }
    }

    private fun collectFailure(first: Exception?, next: Exception): Exception {
        if (first == null) {
            return next
        }
        if (next !== first) {
            first.addSuppressed(next)
        }
        return first
    }

    private fun publishHealth() {
        health = if (watching) {
            HealthSnapshot(
                lastAllSucceededAt = lastAllSucceededAt,
                failingDatabases = databaseFailures.toSortedMap().toMap(),
                failingTables = backoffs.entries
                    .associate { (key, backoff) -> key.replace('\u0000', '.') to backoff.error }
                    .toSortedMap()
                    .toMap(),
                watching = true,
            )
        } else {
            HealthSnapshot(watching = false)
        }
    }

    private suspend fun syncDatabase(
        database: String,
        snapshot: DatabaseWatchSnapshot,
        recheckBudget: Int,
        leaseState: LeaseState,
    ): Pair<Int, Int> {
        val prefix = "$database\u0000"
        val changes = snapshot.changes
        val now = snapshot.tables.associate { table ->
            keyOf(database, table.name) to
                "${table.uuid}|${table.modifiedAt}|${table.columns}|${table.readState}|${changes[table.name].orEmpty()}"
        }
        val justReconciled = database !in reconciled
        if (justReconciled) {
            reconcile(database, snapshot, now)
            reconciled += database
        }
        pendingRecheck.removeIf { it.startsWith(prefix) && it !in now }
        if (backoffs.keys.removeIf { it.startsWith(prefix) && it !in now && it !in seen }) {
            publishHealth()
        }
        val gone = seen.keys.filter { it.startsWith(prefix) && it !in now }
        val changed = now.filter { (key, listing) -> seen[key] != listing || key in backoffs }.keys + gone
        var changedCount = 0
        for (key in changed) {
            if (!renewLeaseIfDue(leaseState)) return changedCount to 0
            if (syncIfDue(database, key, now[key])) changedCount++
            pendingRecheck.remove(key)
        }
        if (justReconciled || recheckBudget <= 0) {
            return changedCount to 0
        }
        val (recheckedCount, usedBudget) = syncDueRechecks(database, prefix, now, recheckBudget, leaseState)
        return (changedCount + recheckedCount) to usedBudget
    }

    private suspend fun syncDueRechecks(
        database: String,
        prefix: String,
        now: Map<String, String>,
        recheckBudget: Int,
        leaseState: LeaseState,
    ): Pair<Int, Int> {
        val dueRechecks = pendingRecheck.filter { it.startsWith(prefix) }.take(recheckBudget)
        var recheckedCount = 0
        var usedBudget = 0
        for (key in dueRechecks) {
            if (!renewLeaseIfDue(leaseState)) break
            usedBudget++
            if (syncIfDue(database, key, now[key])) recheckedCount++
            pendingRecheck.remove(key)
        }
        return recheckedCount to usedBudget
    }

    /**
     * Puts the sources the catalog holds of [database] into [seen], so one whose table is gone is synced; one that is as
     * [snapshot] lists its table is put as synced, with the table's listing of [now], and queued for paced
     * re-verification on subsequent looks.
     */
    private suspend fun reconcile(database: String, snapshot: DatabaseWatchSnapshot, now: Map<String, String>) {
        val held = sources.held(catalog.connection, database)
        held.keys.forEach { seen.putIfAbsent(keyOf(database, it), HELD) }
        snapshot.tables.forEach { table ->
            val source = held[table.name] ?: return@forEach
            if (matchesHeld(source, table, snapshot.changes[table.name], trustedWriters)) {
                val key = keyOf(database, table.name)
                seen[key] = now.getValue(key)
                if (recheckPerLook > 0) {
                    pendingRecheck.add(key)
                }
            }
        }
    }

    private suspend fun syncIfDue(database: String, key: String, listing: String?): Boolean {
        val backoff = backoffs[key]
        val listingChanged = backoff != null && backoff.listing != listing
        if (backoff != null && !listingChanged && clock() - backoff.nextAttemptAtNanos < 0) {
            return false
        }
        val table = key.substringAfter('\u0000')
        val failure = sync(database, table)
        if (failure == null) {
            listing?.let { seen[key] = it } ?: seen.remove(key)
            backoffs.remove(key)?.let { previous ->
                publishHealth()
                if (!listingChanged) {
                    logger.info {
                        "SyncSource of $database.$table recovered after ${previous.attempts} failed attempt(s)."
                    }
                }
            }
            return true
        }
        recordFailure(database, table, key, listing, failure)
        return false
    }

    private fun recordFailure(database: String, table: String, key: String, listing: String?, failure: SyncFailure) {
        val existing = backoffs[key]
        val attempts = if (existing != null && existing.listing == listing) existing.attempts + 1 else 1
        val delay = backoffDelay(attempts)
        backoffs[key] = FailureBackoff(listing, attempts, clock() + delay.toNanos(), failure.error)
        publishHealth()
        if (attempts == 1) {
            logger.warn(failure.cause) {
                "SyncSource of $database.$table ${failure.logDetail}; backing off for $delay " +
                    "(retries immediately if the table changes)."
            }
        } else {
            logger.debug(failure.cause) {
                "SyncSource of $database.$table ${failure.logDetail} (attempt $attempts); backing off for $delay."
            }
        }
    }

    private fun backoffDelay(attempts: Int): Duration {
        val baseNanos = interval.toNanos()
        val maxNanos = maxOf(maxBackoff.toNanos(), baseNanos)
        val shift = (attempts - 1).coerceAtMost(MAX_BACKOFF_SHIFT)
        val factor = 1L shl shift
        val scaled = if (baseNanos > 0 && baseNanos > maxNanos / factor) {
            maxNanos
        } else {
            minOf(baseNanos * factor, maxNanos)
        }
        return Duration.ofNanos(scaled)
    }

    private fun keyOf(database: String, table: String): String = "$database\u0000$table"

    private fun rethrowIfFatal(failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
    }

    private fun errorOf(failure: Exception): String = when (failure) {
        is CommandRejectedException -> failure.code
        is WowProblemException -> failure.code
        else -> failure.javaClass.name
    }

    /** Sends `SyncSource` of [database]'s [table]; null when it succeeded, else why it was rejected or failed. */
    private suspend fun sync(database: String, table: String): SyncFailure? {
        val id = AnalyticsCatalogContext.sourceIdOf(catalog.connection, database, table)
        return try {
            commands().of(CALLER).wait(SyncSource(database, table), id)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: CommandRejectedException) {
            SyncFailure(rejected.code, "was rejected: ${rejected.code} ${rejected.error.message}")
        } catch (failed: WowProblemException) {
            SyncFailure(failed.code, "did not succeed: ${failed.code} ${failed.message}")
        } catch (
            @Suppress("TooGenericExceptionCaught") // Any per-table failure backs off without stopping later tables.
            failure: Exception,
        ) {
            rethrowIfFatal(failure)
            SyncFailure(
                error = failure.javaClass.name,
                logDetail = "failed: ${failure.javaClass.name} ${failure.message.orEmpty()}".trimEnd(),
                cause = failure,
            )
        }
    }

    @Synchronized
    override fun start() {
        if (isRunning) return
        job = launch(WORKER) {
            try {
                withContext(Dispatchers.IO) {
                    try {
                        look()
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        recordAllDatabasesFailure(cancelled.javaClass.name)
                        logger.warn {
                            "The catalog watch was cancelled before finishing " +
                                "(${cancelled.javaClass.simpleName}); it tries again in $interval."
                        }
                    } catch (
                        @Suppress("TooGenericExceptionCaught") // Any failure of a look is tried again at the next.
                        failure: Exception,
                    ) {
                        currentCoroutineContext().ensureActive()
                        rethrowIfFatal(failure)
                        logger.warn(failure) {
                            "The catalog could not look at the warehouse; it tries again in $interval."
                        }
                    }
                }
                delay(interval.toMillis())
                true
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) {
                    releaseOnStop()
                }
                throw cancelled
            }
        }
    }

    private suspend fun releaseOnStop() {
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                releaseLeader()
            } catch (
                @Suppress("TooGenericExceptionCaught") // Shutdown release is best-effort; lease expires on TTL.
                failure: Exception,
            ) {
                rethrowIfFatal(failure)
                logger.warn {
                    "Could not release the catalog watch lease on stop (${failure.javaClass.simpleName}); " +
                        "it expires on its TTL."
                }
            }
        }
    }

    @Synchronized
    override fun stop() {
        job?.cancel()
        job = null
    }

    override fun isRunning(): Boolean = job?.isActive == true

    /** After the node and its public server started: the node takes commands by then. */
    override fun getPhase(): Int = SmartLifecycle.DEFAULT_PHASE

    companion object {
        const val WORKER: String = "catalog watch"

        /** Default number of startup-skipped tables re-verified per subsequent look. */
        const val DEFAULT_RECHECK_PER_LOOK: Int = 5

        /** The listing of a table the catalog holds a source of and the watcher has not synced: no table's listing. */
        private const val HELD = ""

        /** The longest a failing table waits before its next retry while its warehouse listing is unchanged. */
        @JvmField
        val DEFAULT_MAX_BACKOFF: Duration = Duration.ofMinutes(30)
        private const val MAX_BACKOFF_SHIFT = 62

        /** The catalog administrator the watcher sends as. */
        @JvmField
        val CALLER: Caller = Caller.of(
            tenantId = AnalyticsCatalogContext.TENANT_ID,
            scope = Scope.NONE,
            subject = "analytics-catalog-watcher",
            roles = listOf(AnalyticsCatalogRoles.ADMIN),
        )

        private val logger = KotlinLogging.logger {}
    }
}
