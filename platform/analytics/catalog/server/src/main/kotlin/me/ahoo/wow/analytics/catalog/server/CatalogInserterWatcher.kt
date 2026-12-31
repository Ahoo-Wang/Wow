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

import com.clickhouse.client.api.Client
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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import me.ahoo.wow.spi.Fatals
import org.springframework.context.SmartLifecycle
import tools.jackson.databind.JsonNode
import java.time.Duration

/**
 * Warns of each of [databases] where an account that is none of the [trusted] writers may insert into `wow_catalog`.
 *
 * A row's `writer` is whom the server takes the inserting account for, so who may insert into the table at all is what
 * the trust in its rows rests on: `INSERT` on it belongs to the accounts of the Sinks alone. Every [interval] it checks
 * which configured databases have a `wow_catalog` table and, once at least one does, reads the server's grants
 * (`system.grants`, `system.role_grants`) and warns once of each set of accounts, not refusing the database. Without
 * `SELECT` on those two tables it checks nothing, and says so once (once a `wow_catalog` table exists). It reads the
 * server the catalog is connected to, not a cluster's others; with no trusted writer no row is adopted, and there is
 * nothing to check.
 *
 * Of the nodes of the service one checks, the one [isLeader] says; the others ask the server nothing. A database without
 * `wow_catalog` is asked about again after `metadataTtl` ([DEFAULT_METADATA_TTL]), or once `system.tables` lists the
 * table.
 */
@OptIn(InternalWowApi::class)
class CatalogInserterWatcher internal constructor(
    private val databases: List<String>,
    private val trusted: Set<String>,
    private val launch: (loop: String, round: suspend () -> Boolean) -> Job,
    private val interval: Duration,
    /** Whether this node is the one that checks, asked at each look. */
    private val isLeader: suspend () -> Boolean = { true },
    /** Releases this node's watch lease on graceful stop so another node takes over promptly. */
    private val releaseLeader: suspend () -> Unit = {},
    private val metadataTtl: Duration = DEFAULT_METADATA_TTL,
    private val clock: () -> Long = System::nanoTime,
    private val readRows: suspend (sql: String, parameters: Map<String, Any>) -> List<JsonNode>,
) : SmartLifecycle {
    constructor(
        client: Client,
        databases: List<String>,
        trusted: Set<String>,
        launch: (loop: String, round: suspend () -> Boolean) -> Job,
        interval: Duration = DEFAULT_INTERVAL,
        isLeader: suspend () -> Boolean = { true },
        releaseLeader: suspend () -> Unit = {},
    ) : this(
        databases = databases,
        trusted = trusted,
        launch = launch,
        interval = interval,
        isLeader = isLeader,
        releaseLeader = releaseLeader,
        metadataTtl = DEFAULT_METADATA_TTL,
        clock = System::nanoTime,
        readRows = { sql, params -> ClickHouseDatasetWarehouse.readJsonRows(client, sql, params) },
    )

    init {
        require(!metadataTtl.isNegative) { "The catalog metadata TTL is never negative." }
    }

    /** Health state of the insert-grants watcher, read concurrently by Actuator without querying ClickHouse. */
    data class HealthSnapshot(
        /** Whether `system.grants` and `system.role_grants` could be read, or null when grants were not read yet. */
        val grantsReadable: Boolean? = null,
        /** Error code or exception class name when [grantsReadable] is false, never a raw exception message. */
        val grantsError: String? = null,
        /** Configured databases whose `wow_catalog` has untrusted accounts with INSERT access, sorted. */
        val warnedDatabases: List<String> = emptyList(),
        /** Configured databases whose `wow_catalog` visibility is denied to this account, sorted. */
        val hiddenCatalogDatabases: List<String> = emptyList(),
        /** Configured databases whose `wow_catalog` existence probe failed with an error, sorted. */
        val failingCatalogDatabases: List<String> = emptyList(),
    )

    private val presence = ClickHouseCatalogPresence { sql, params -> rows(sql, params) }

    /** When each database was last found to have no `wow_catalog`. */
    private val absentSince = HashMap<String, Long>()

    /** What was last warned of each database, and why the grants could not be read at the last look, if they were not. */
    private val warned = HashMap<String, Map<String, InsertGrants.Access>>()
    private val warnedHidden = HashSet<String>()
    private val warnedProbeErrors = HashMap<String, String>()
    private var activeWarnedDatabases: List<String> = emptyList()
    private var activeHiddenDatabases: List<String> = emptyList()
    private var activeFailingDatabases: List<String> = emptyList()
    private var unread: Unread? = null

    private data class CatalogDatabaseClassification(
        val present: List<String>,
        val hidden: List<String>,
        val failed: Map<String, Exception>,
    )

    @Volatile
    private var health: HealthSnapshot = HealthSnapshot()

    private enum class Unread { DENIED, FAILED }

    @Volatile
    private var job: Job? = null

    /** Returns the latest immutable health snapshot of this watcher. */
    fun healthSnapshot(): HealthSnapshot = health

    /**
     * Looks at the grants once, and answers what it warned of: nothing that it warned of before. A node that does not
     * check ([isLeader]) looks at nothing.
     */
    suspend fun look(): List<String> {
        if (trusted.isEmpty()) return emptyList()
        var prefixWarnings: List<String> = emptyList()
        val said = try {
            if (!isLeader()) {
                standBy()
                return emptyList()
            }
            val classification = classifyCatalogDatabases()
            prefixWarnings = collectVisibilityWarnings(classification)
            auditPresentDatabases(classification, prefixWarnings)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // The client raises the server's refusal as any exception.
            failure: Exception,
        ) {
            Fatals.fatalIn(failure)?.let { throw it }
            prefixWarnings + recordUnreadFailure(failure)
        }
        said.forEach { logger.warn { it } }
        return said
    }

    /** Forgets what was found: another node checks and says it, and this one says it again if it takes over. */
    private fun standBy() {
        absentSince.clear()
        warned.clear()
        warnedHidden.clear()
        warnedProbeErrors.clear()
        activeWarnedDatabases = emptyList()
        activeHiddenDatabases = emptyList()
        activeFailingDatabases = emptyList()
        unread = null
        publishHealth(grantsReadable = null, grantsError = null)
    }

    private fun collectVisibilityWarnings(classification: CatalogDatabaseClassification): List<String> {
        activeHiddenDatabases = classification.hidden.sorted()
        warnedHidden.retainAll(activeHiddenDatabases.toSet())
        val hiddenWarnings = activeHiddenDatabases.mapNotNull { database ->
            if (warnedHidden.add(database)) ClickHouseCatalogPresence.hiddenMessage(database) else null
        }
        activeFailingDatabases = classification.failed.keys.sorted()
        warnedProbeErrors.keys.retainAll(classification.failed.keys)
        val probeWarnings = classification.failed.entries.sortedBy { it.key }.mapNotNull { (database, failure) ->
            val key = failure.javaClass.name
            if (warnedProbeErrors.put(database, key) == key) {
                null
            } else {
                "The analytics catalog cannot check whether $database.$TABLE exists: ${failure.message}."
            }
        }
        return hiddenWarnings + probeWarnings
    }

    private suspend fun auditPresentDatabases(
        classification: CatalogDatabaseClassification,
        prefixWarnings: List<String>,
    ): List<String> {
        if (classification.present.isEmpty()) {
            unread = null
            activeWarnedDatabases = emptyList()
            publishHealth(grantsReadable = null, grantsError = null)
            return prefixWarnings
        }
        val found = others(classification.present)
        activeWarnedDatabases = found.filterValues { it.isNotEmpty() }.keys.sorted()
        val grantWarnings = found.mapNotNull { (database, accounts) ->
            val before = warned.put(database, accounts) ?: emptyMap()
            if (accounts.isEmpty() || accounts == before) null else warning(database, accounts)
        }
        unread = null
        publishHealth(grantsReadable = true, grantsError = null)
        return prefixWarnings + grantWarnings
    }

    private fun recordUnreadFailure(failure: Exception): List<String> {
        val why = if (denied(failure)) Unread.DENIED else Unread.FAILED
        val error = if (why == Unread.DENIED) ACCESS_DENIED_CODE else failure.javaClass.name
        publishHealth(grantsReadable = false, grantsError = error)
        if (unread == why) return emptyList()
        unread = why
        val needs = "its ClickHouse account needs SELECT on system.grants and system.role_grants"
        val reason = if (why == Unread.DENIED) {
            needs
        } else {
            "the server did not answer, and it looks again in $interval"
        }
        return listOf(
            "The analytics catalog cannot check who may insert into $TABLE, and checks nothing: $reason " +
                "(${failure.message}).",
        )
    }

    private fun publishHealth(grantsReadable: Boolean?, grantsError: String?) {
        health = HealthSnapshot(
            grantsReadable = grantsReadable,
            grantsError = grantsError,
            warnedDatabases = activeWarnedDatabases,
            hiddenCatalogDatabases = activeHiddenDatabases,
            failingCatalogDatabases = activeFailingDatabases,
        )
    }

    /** Partitions [databases] into visible, grant-hidden, and failed `wow_catalog` observations. */
    private suspend fun classifyCatalogDatabases(): CatalogDatabaseClassification {
        if (databases.isEmpty()) return CatalogDatabaseClassification(emptyList(), emptyList(), emptyMap())
        val listed = rows(
            ClickHouseCatalogProtocol.CATALOG_DATABASES_SQL,
            mapOf("databases" to databases),
        ).mapNotNull { it.name("database") }.toSet()
        val present = mutableListOf<String>()
        val hidden = mutableListOf<String>()
        val failed = LinkedHashMap<String, Exception>()
        for (database in databases) {
            try {
                if (hasCatalog(database, database in listed)) {
                    present += database
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ClickHouseCatalogHiddenException) {
                hidden += database
            } catch (
                @Suppress("TooGenericExceptionCaught") // One failing database probe never skips healthy ones.
                failure: Exception,
            ) {
                Fatals.fatalIn(failure)?.let { throw it }
                failed[database] = failure
            }
        }
        return CatalogDatabaseClassification(present, hidden, failed)
    }

    /**
     * Whether [database] has a `wow_catalog`. One found to have none is not asked about again for [metadataTtl], unless
     * it is [listed] by then; a hidden one and a failed probe are asked about at each look.
     */
    private suspend fun hasCatalog(database: String, listed: Boolean): Boolean {
        val since = absentSince[database]
        if (!listed && since != null && clock() - since < metadataTtl.toNanos()) return false
        absentSince.remove(database)
        val present = presence.observe(database, listed)
        if (!present) absentSince[database] = clock()
        return present
    }

    /** By database that has a visible `wow_catalog`, the accounts that may insert into it and are no trusted writers. */
    private suspend fun others(catalogDatabases: List<String>): Map<String, Map<String, InsertGrants.Access>> {
        val grants = InsertGrants(
            rows(ClickHouseCatalogProtocol.INSERT_GRANTS_SQL).map {
                InsertGrants.Grant(
                    user = it.name("user_name"),
                    role = it.name("role_name"),
                    database = it.name("database"),
                    table = it.name("table"),
                    column = it.name("column"),
                    revoked = it["is_partial_revoke"].asInt() != 0,
                )
            },
            rows(ClickHouseCatalogProtocol.ROLE_GRANTS_SQL).map {
                InsertGrants.RoleGrant(
                    it.name("user_name"),
                    it.name("role_name"),
                    it.name("granted_role_name").orEmpty(),
                )
            },
        )
        return catalogDatabases.associateWith { grants.accounts(it, TABLE) - trusted }
    }

    /** Whether the server refused [failure]'s read for want of a privilege. */
    private fun denied(failure: Throwable): Boolean =
        ClickHouseFailures.codeOf(failure) == ClickHouseFailures.ACCESS_DENIED_CODE

    private fun warning(database: String, accounts: Map<String, InsertGrants.Access>): String {
        fun of(access: InsertGrants.Access) = accounts.filterValues { it == access }.keys
        val says = listOfNotNull(
            of(InsertGrants.Access.YES).takeIf { it.isNotEmpty() }?.let { "$it may insert into it" },
            of(InsertGrants.Access.MAYBE).takeIf { it.isNotEmpty() }
                ?.let { "$it perhaps, which a grant or a revoke on a shorter name decides if it is a wildcard" },
        ).joinToString(", and ")
        return "$database.$TABLE is open to accounts outside wow.analytics.catalog.trusted-writers: $says. The catalog " +
            "trusts a row by the account that wrote it, so each of them is as trusted as a writer. Revoke INSERT on the " +
            "table from every account that is no Sink's, an administrator's included; a Sink's own belongs in " +
            "trusted-writers."
    }

    private suspend fun rows(sql: String, parameters: Map<String, Any> = emptyMap()): List<JsonNode> =
        // A profile that cut the list short would leave an account out.
        readRows(sql, parameters)

    /** The text of [field], null when the row has none. */
    private fun JsonNode.name(field: String): String? = get(field)?.takeUnless { it.isNull }?.asString()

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
                        // Not this loop's own cancellation: the grants were not read.
                        unread = Unread.FAILED
                        publishHealth(grantsReadable = false, grantsError = cancelled.javaClass.name)
                        logger.warn {
                            "The catalog inserter check was cancelled before finishing " +
                                "(${cancelled.javaClass.simpleName}); it looks again in $interval."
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
                Fatals.fatalIn(failure)?.let { throw it }
                logger.warn {
                    "Could not release the catalog inserters lease on stop (${failure.javaClass.simpleName}); " +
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

    companion object {
        const val WORKER: String = "catalog inserters"

        /** How often the grants are read. */
        @JvmField
        val DEFAULT_INTERVAL: Duration = Duration.ofMinutes(5)

        /**
         * How long a database is known to have no `wow_catalog` before the server is asked again. One that
         * `system.tables` lists is seen at the next look whatever this is; a grant-hidden one created since is found
         * within this window.
         */
        @JvmField
        val DEFAULT_METADATA_TTL: Duration = Duration.ofMinutes(10)
        private const val ACCESS_DENIED_CODE = "ACCESS_DENIED"
        private const val TABLE = ClickHouseCatalog.TABLE
        private val logger = KotlinLogging.logger {}
    }
}
