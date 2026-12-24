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

package me.ahoo.wow.analytics.catalog.server

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.watchSnapshot
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.problem.WowProblemException
import org.springframework.context.SmartLifecycle
import java.time.Duration

/**
 * The change detection of the catalog: every [interval], it lists each database's tables and
 * views (their uuid, metadata modification time and a fingerprint of their columns, `system.tables` and
 * `system.columns`: the time is in seconds, so an `ALTER` in the second of the last look shows only in the columns)
 * and when each last got a `wow_catalog` row, and
 * sends `SyncSource` for each table whose listing changed since it last looked, or that is gone: the source's
 * aggregate reads the table again and applies the trust rules. Its first look of a database, at startup, syncs every
 * table, which changes nothing where nothing changed, and every table the catalog holds a source of there ([sources])
 * that the warehouse no longer lists: one dropped while the catalog was down is marked missing too.
 *
 * It sends through the node's [CommandClient] as [CALLER], a catalog administrator (`SyncSource` reads only what the warehouse says, so whoever sends
 * it changes nothing the warehouse does not). A failed look is logged and tried again at the next one.
 */
class CatalogWatcher(
    private val catalog: WarehouseCatalog,
    private val commands: () -> CommandClient,
    private val interval: Duration,
    private val sources: CatalogSources,
    private val maxBackoff: Duration = DEFAULT_MAX_BACKOFF,
    private val clock: () -> Long = System::nanoTime,
) : SmartLifecycle {
    constructor(
        catalog: WarehouseCatalog,
        commands: () -> CommandClient,
        interval: Duration,
        sources: CatalogSources,
    ) : this(catalog, commands, interval, sources, DEFAULT_MAX_BACKOFF, System::nanoTime)

    private data class FailureBackoff(
        val listing: String?,
        val attempts: Int,
        val nextAttemptAtNanos: Long,
    )

    /** Each table's listing as of its last successful sync, by `<database>\u0000<table>`. */
    private val seen = HashMap<String, String>()

    /** Per-table failure backoff while a failing table's listing stays unchanged, by `<database>\u0000<table>`. */
    private val backoffs = HashMap<String, FailureBackoff>()

    /** The databases whose sources the catalog holds were read into [seen]: once each, at their first look. */
    private val reconciled = HashSet<String>()
    private var scope: CoroutineScope? = null
    private var job: Job? = null

    init {
        require(!interval.isNegative) { "The catalog watch interval is never negative." }
        require(!maxBackoff.isNegative) { "The catalog watch max backoff is never negative." }
    }

    /** Looks at the warehouse once: the tables whose listing changed since the last look are synced. */
    suspend fun look(): Int {
        if (catalog.databases.isEmpty()) {
            return 0
        }
        val snapshots = catalog.watchSnapshot()
        var synced = 0
        var firstFailure: Exception? = null
        catalog.databases.forEach { database ->
            val snapshot = snapshots[database] ?: DatabaseWatchSnapshot(emptyList(), emptyMap())
            val failure = snapshot.failure
            if (failure != null) {
                if (firstFailure == null) {
                    firstFailure = failure
                } else if (failure !== firstFailure) {
                    firstFailure.addSuppressed(failure)
                }
                return@forEach
            }
            synced += syncDatabase(database, snapshot)
        }
        firstFailure?.let { throw it }
        return synced
    }

    private suspend fun syncDatabase(database: String, snapshot: DatabaseWatchSnapshot): Int {
        if (database !in reconciled) {
            sources.present(catalog.connection, database).forEach { seen.putIfAbsent(keyOf(database, it), HELD) }
            reconciled += database
        }
        val prefix = "$database\u0000"
        val changes = snapshot.changes
        val now = snapshot.tables.associate { table ->
            keyOf(database, table.name) to
                "${table.uuid}|${table.modifiedAt}|${table.columns}|${table.readState}|${changes[table.name].orEmpty()}"
        }
        backoffs.keys.removeIf { it.startsWith(prefix) && it !in now && it !in seen }
        val gone = seen.keys.filter { it.startsWith(prefix) && it !in now }
        val changed = now.filter { (key, listing) -> seen[key] != listing }.keys + gone
        return changed.count { key -> syncIfDue(database, key, now[key]) }
    }

    private suspend fun syncIfDue(database: String, key: String, listing: String?): Boolean {
        val backoff = backoffs[key]
        if (backoff != null && backoff.listing != listing) {
            backoffs.remove(key)
        } else if (backoff != null && clock() - backoff.nextAttemptAtNanos < 0) {
            return false
        }
        val table = key.substringAfter('\u0000')
        val failure = sync(database, table)
        if (failure == null) {
            listing?.let { seen[key] = it } ?: seen.remove(key)
            backoffs.remove(key)?.let { previous ->
                logger.info {
                    "SyncSource of $database.$table recovered after ${previous.attempts} failed attempt(s)."
                }
            }
            return true
        }
        recordFailure(database, table, key, listing, failure)
        return false
    }

    private fun recordFailure(database: String, table: String, key: String, listing: String?, failure: String) {
        val attempts = (backoffs[key]?.attempts ?: 0) + 1
        val delay = backoffDelay(attempts)
        backoffs[key] = FailureBackoff(listing, attempts, clock() + delay.toNanos())
        if (attempts == 1) {
            logger.warn {
                "SyncSource of $database.$table $failure; backing off for $delay " +
                    "(retries immediately if the table changes)."
            }
        } else {
            logger.debug {
                "SyncSource of $database.$table $failure (attempt $attempts); backing off for $delay."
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

    /** Sends `SyncSource` of [database]'s [table]; null when it succeeded, else why it was rejected or failed. */
    private suspend fun sync(database: String, table: String): String? {
        val id = AnalyticsCatalogContext.sourceIdOf(catalog.connection, database, table)
        return try {
            commands().of(CALLER).wait(SyncSource(database, table), id)
            null
        } catch (rejected: CommandRejectedException) {
            "was rejected: ${rejected.code} ${rejected.error.message}"
        } catch (failed: WowProblemException) {
            "did not succeed: ${failed.code} ${failed.message}"
        }
    }

    override fun start() {
        val started = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = started
        job = started.launch {
            while (isActive) {
                try {
                    look()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (
                    @Suppress("TooGenericExceptionCaught") // Any failure of a look is tried again at the next.
                    failure: Exception,
                ) {
                    logger.warn(failure) { "The catalog could not look at the warehouse; it tries again in $interval." }
                }
                delay(interval.toMillis())
            }
        }
    }

    override fun stop() {
        scope?.cancel()
        scope = null
        job = null
    }

    override fun isRunning(): Boolean = job?.isActive == true

    /** After the node and its public server started: the node takes commands by then. */
    override fun getPhase(): Int = SmartLifecycle.DEFAULT_PHASE

    companion object {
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

/**
 * The sources the catalog holds: the tables of [connection]'s [database] it holds a source of that it has not marked
 * missing, which the watcher compares with what the warehouse lists when it starts.
 */
fun interface CatalogSources {
    suspend fun present(connection: String, database: String): Set<String>
}
