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

package me.ahoo.wow.clickhouse.sink

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration

/**
 * Unsettled `wow_catalog` description state for a sink: the [database] and [tables] that currently lack an up-to-date
 * row, and why — [missingColumns] of `wow_catalog`, the failure's exception class [error], or a symbolic [reason]
 * (never a raw failure message).
 */
internal data class CatalogIssue(
    val database: String,
    val tables: List<String>,
    val missingColumns: List<String> = emptyList(),
    val error: String? = null,
    val reason: String? = null,
) {
    fun detail(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "database" to database,
        "tables" to tables,
    ).apply {
        if (missingColumns.isNotEmpty()) put("missingColumns", missingColumns)
        if (error != null) put("error", error)
        if (reason != null) put("reason", reason)
    }
}

/**
 * Appends one [ClickHouseSink]'s `wow_catalog` rows and tracks any tables whose rows could not be written so node
 * health and background retries observe unsettled catalog metadata without failing the Sink's data writes.
 *
 * A database without any `wow_catalog` table (`UNKNOWN_TABLE`, code 60) clears the issue and reports settled, since
 * deployments that do not run the analytics catalog may omit `wow_catalog`.
 */
internal class ClickHouseCatalogWriter(
    private val schema: ClickHouseSinkSchema,
    private val statements: ClickHouseStatements,
    catalogProvider: () -> List<CatalogEntry>,
    private val instanceId: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val catalogRefreshEvery: Duration = ClickHouseSink.DEFAULT_CATALOG_REFRESH,
    private val additiveCatalogColumns: List<ClickHouseColumn>,
) {
    private val catalog by lazy(catalogProvider)
    private val catalogSeq = AtomicLong(0L)

    /** The `wow_catalog` rows last confirmed present (appended or seeded on startup); null before first settled. */
    @Volatile
    private var described: String? = null

    /**
     * When [described] was last written to `wow_catalog`, by [clock] (or `clock() - maxAge` when seeded on startup);
     * null before first settled.
     */
    @Volatile
    private var describedAt: Long? = null

    /** When a periodic `wow_catalog` refresh was last attempted after a prior success, to back off failed refreshes. */
    @Volatile
    private var catalogAttemptedAt: Long? = null

    /** Whether a periodic refresh insert failed and is still pending background retry. */
    @Volatile
    private var refreshPending = false

    /** Current unsettled catalog write issue, or null when settled. */
    @Volatile
    var issue: CatalogIssue? = null
        private set

    /**
     * Why `wow_catalog` still lacks columns [addMissingColumns] adds, or null when it lacks none. It is kept apart from
     * [issue]: a table that lacks one may still take rows, so a description that succeeds does not settle it.
     */
    @Volatile
    var migrationIssue: CatalogIssue? = null
        private set

    /** Key of the last warning logged while unsettled, cleared on recovery so retries do not flood logs. */
    @Volatile
    private var lastWarningKey: Any? = null

    /** Keys of `ALTER TABLE` warnings already logged during `addMissingColumns()`, cleared on success. */
    private val loggedAlters = HashSet<Triple<String, String, Int?>>()

    /** Whether a previously appended catalog row is due for periodic `written_at` refresh. */
    fun refreshDue(): Boolean {
        val last = describedAt ?: return false
        val latest = maxOf(last, catalogAttemptedAt ?: last)
        return clock() - latest >= catalogRefreshEvery.inWholeMilliseconds
    }

    /**
     * Appends the [catalog] entries of the tables, with their uuids, when they differ from the ones appended last (a
     * view replaced has another uuid) or once [catalogRefreshEvery] has passed since the last append so running nodes
     * refresh their `written_at`. On first description, probes `wow_catalog` for fresh matching rows already written by
     * `currentUser()` and skips the startup insert when every table is already up to date, scheduling the next refresh
     * for when the oldest row reaches [catalogRefreshEvery]. A failure is logged and recorded in [issue] without
     * failing the Sink's writes.
     *
     * Returns `true` when every table is described (or `wow_catalog` does not exist in the database), `false` when at
     * least one table's row could not be written and background retries should continue.
     */
    suspend fun describe(retryRefresh: Boolean = false, snapshot: TableMetadataSnapshot? = null): Boolean {
        if (catalog.isEmpty()) {
            clearIssues()
            return true
        }
        return try {
            val (entries, missingUuids) = collectEntries(snapshot)
            insertIfNeeded(entries, missingUuids.isEmpty(), retryRefresh)
            if (missingUuids.isNotEmpty()) {
                recordMissingUuids(missingUuids)
                return false
            }
            clearIssues()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // The catalog never fails the Sink's writes.
            failure: Exception,
        ) {
            handleDescribeFailure(failure)
        }
    }

    private fun clearIssues() {
        issue = null
        refreshPending = false
        lastWarningKey = null
        // While a migration is unsettled, each background retry fails and describes again: it is logged once, not each time.
        if (migrationIssue == null) {
            loggedAlters.clear()
        }
    }

    private suspend fun collectEntries(
        snapshot: TableMetadataSnapshot?,
    ): Pair<List<Pair<CatalogEntry, String>>, List<String>> {
        val resolved = if (snapshot != null && catalog.all { it.table in snapshot.queried }) {
            snapshot
        } else {
            statements.snapshot(schema.database, catalog.map { it.table })
        }
        val entries = ArrayList<Pair<CatalogEntry, String>>(catalog.size)
        val missingUuids = ArrayList<String>()
        for (entry in catalog) {
            val uuid = resolved.uuid(entry.table)
            if (uuid == null) {
                missingUuids += entry.table
            } else {
                entries += entry to uuid
            }
        }
        return entries to missingUuids
    }

    private suspend fun insertIfNeeded(
        entries: List<Pair<CatalogEntry, String>>,
        complete: Boolean,
        retryRefresh: Boolean,
    ) {
        if (entries.isEmpty()) {
            return
        }
        val text = entries.joinToString(separator = "\n", postfix = "\n") { (entry, uuid) ->
            ClickHouseCatalog.rowOf(schema.database, entry, uuid)
        }
        if (described == null && complete && seedIfFresh(entries, text)) {
            return
        }
        val shouldInsert = text != described || refreshDue() || (retryRefresh && refreshPending)
        if (!shouldInsert) {
            return
        }
        val seq = catalogSeq.incrementAndGet()
        statements.insert(
            schema.qualified(ClickHouseCatalog.TABLE),
            text.toByteArray(Charsets.UTF_8),
            // Per-instance and per-refresh: a replicated table drops a repeated token's rows whichever account sends them.
            "catalog:$instanceId:$seq:" + ClickHouseCatalog.sha256(text),
        )
        described = text
        describedAt = clock()
        catalogAttemptedAt = describedAt
        refreshPending = false
    }

    private suspend fun seedIfFresh(entries: List<Pair<CatalogEntry, String>>, text: String): Boolean {
        val existing = probeFreshness(entries.map { it.first.table }) ?: return false
        val byTable = existing.groupBy { it.table }
        val refreshMs = catalogRefreshEvery.inWholeMilliseconds
        var maxAge = 0L
        for ((entry, uuid) in entries) {
            val tableRows = byTable[entry.table] ?: return false
            val minAge = tableRows.minOf { it.ageMs }
            if (minAge !in 0L until refreshMs) {
                return false
            }
            val latest = tableRows.filter { it.ageMs == minAge }
            val unambiguousMatch = latest.all { row ->
                row.format == ClickHouseCatalog.FORMAT.toLong() &&
                    row.tableUuid == uuid &&
                    row.fingerprint == entry.fingerprint
            }
            if (!unambiguousMatch) {
                return false
            }
            if (minAge > maxAge) {
                maxAge = minAge
            }
        }
        val seededAt = clock() - maxAge
        described = text
        describedAt = seededAt
        catalogAttemptedAt = seededAt
        refreshPending = false
        return true
    }

    private suspend fun probeFreshness(tables: List<String>): List<CatalogRowFreshness>? = try {
        statements.catalogFreshness(schema.database, tables)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unavailable: StorageUnavailableException) {
        throw unavailable
    } catch (
        @Suppress("TooGenericExceptionCaught") // Probe failures fall back to insert unless the table is absent.
        failure: Exception,
    ) {
        if (ClickHouseFailures.codeOf(failure) == ClickHouseFailures.UNKNOWN_TABLE_CODE ||
            ClickHouseFailures.isUnavailable(failure)
        ) {
            throw failure
        }
        logger.debug(failure) {
            "Freshness probe of ${schema.database}.${ClickHouseCatalog.TABLE} failed for ${schema.type}; " +
                "falling back to insert."
        }
        null
    }

    private suspend fun handleDescribeFailure(failure: Exception): Boolean {
        if (ClickHouseFailures.codeOf(failure) == ClickHouseFailures.UNKNOWN_TABLE_CODE) {
            warnOnce(UNKNOWN_TABLE_WARNING) {
                logger.warn(failure) {
                    "The wow_catalog rows of ${schema.type} in ${schema.database} were not written: " +
                        "${schema.database}.${ClickHouseCatalog.TABLE} does not exist."
                }
            }
            if (describedAt != null) {
                catalogAttemptedAt = clock()
            }
            refreshPending = false
            issue = null
            return true
        }
        if (describedAt != null) {
            catalogAttemptedAt = clock()
            refreshPending = true
        }
        recordFailure(failure)
        return false
    }

    /** Health details for [issue] and [migrationIssue], each under its own key, or empty when both are settled. */
    fun issues(): Map<String, Any?> = buildMap {
        issue?.let { put(CATALOG, it.detail()) }
        migrationIssue?.let { put(CATALOG_MIGRATION, it.detail()) }
    }

    /**
     * Clears [migrationIssue] when [snapshot] shows `wow_catalog` is already migrated (for example after an operator
     * or peer node added the missing columns between periodic rechecks).
     */
    fun settleMigration(snapshot: TableMetadataSnapshot) {
        if (migrationIssue == null || ClickHouseCatalog.TABLE !in snapshot.queried) return
        val actual = snapshot.columns(ClickHouseCatalog.TABLE)
        val noCatalog = actual.none { it.name == "format" } || actual.none { it.name == "fingerprint" }
        if (noCatalog || ClickHouseCatalog.lacking(actual, additiveCatalogColumns).isEmpty()) {
            migrationIssue = null
            loggedAlters.clear()
        }
    }

    /**
     * Adds the columns Wow added within the format ([additiveCatalogColumns]) that an existing `wow_catalog` lacks,
     * leaving existing and operator-defined columns untouched. A failure is logged once per `(sql, exception class,
     * ClickHouse code)`, recorded in [migrationIssue] until the columns are there, and never fails the Sink's writes.
     */
    suspend fun addMissingColumns(snapshot: TableMetadataSnapshot? = null) {
        val resolved = snapshot?.takeIf { ClickHouseCatalog.TABLE in it.queried }
            ?: statements.snapshot(schema.database, listOf(ClickHouseCatalog.TABLE))
        val actual = resolved.columns(ClickHouseCatalog.TABLE)
        if (actual.none { it.name == "format" } || actual.none { it.name == "fingerprint" }) {
            migrationIssue = null
            return
        }
        val lacking = ClickHouseCatalog.lacking(actual, additiveCatalogColumns)
        if (lacking.isEmpty()) {
            loggedAlters.clear()
            migrationIssue = null
            return
        }
        val engine = resolved.engine(ClickHouseCatalog.TABLE)
        var firstFailure: Exception? = null
        for (sql in ClickHouseCatalog.addColumns(schema.database, lacking, engine)) {
            try {
                statements.execute(sql)
                loggedAlters.removeIf { it.first == sql }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // Migrating wow_catalog never fails the Sink's writes.
                failure: Exception,
            ) {
                Fatals.fatalIn(failure)?.let { throw it }
                firstFailure = firstFailure ?: failure
                val key = Triple(sql, failure.javaClass.name, ClickHouseFailures.codeOf(failure))
                if (loggedAlters.add(key)) {
                    logger.warn(failure) { "Failed to migrate ${schema.database}.${ClickHouseCatalog.TABLE}: $sql" }
                }
            }
        }
        migrationIssue = firstFailure?.let { failure ->
            CatalogIssue(
                schema.database,
                listOf(ClickHouseCatalog.TABLE),
                missingColumns = lacking.map { it.name },
                error = failure.javaClass.name,
            )
        }
    }

    private fun recordMissingUuids(missingUuids: List<String>) {
        warnOnce(UUID_UNREADABLE to missingUuids) {
            logger.warn {
                "No uuid of ${missingUuids.joinToString { "${schema.database}.$it" }} is readable: " +
                    "wow_catalog gets no row of it."
            }
        }
        issue = CatalogIssue(schema.database, missingUuids, reason = UUID_UNREADABLE)
    }

    private suspend fun recordFailure(failure: Exception) {
        val tables = catalog.map { it.table }
        val catalogMeta = catalogSnapshotOrNull()
        val actual = catalogMeta?.columns(ClickHouseCatalog.TABLE).orEmpty()
        val missing = if (actual.isEmpty()) emptyList() else ClickHouseCatalog.missingColumns(actual)
        if (missing.isNotEmpty()) {
            val missingNames = missing.map { it.name }
            warnOnce(MISSING_COLUMNS_WARNING to missingNames) {
                val engine = catalogMeta?.engine(ClickHouseCatalog.TABLE)
                val alters = ClickHouseCatalog.addColumns(schema.database, missing, engine)
                logger.warn(failure) {
                    "The wow_catalog rows of ${schema.type} in ${schema.database} were not written because " +
                        "${schema.database}.${ClickHouseCatalog.TABLE} lacks ${missingNames.joinToString()}. " +
                        "Run: ${alters.joinToString("; ")}"
                }
            }
            issue = CatalogIssue(schema.database, tables, missingColumns = missingNames)
        } else {
            warnOnce(ERROR_WARNING to (failure.javaClass.name to ClickHouseFailures.codeOf(failure))) {
                logger.warn(failure) {
                    "The wow_catalog rows of ${schema.type} in ${schema.database} were not written."
                }
            }
            issue = CatalogIssue(schema.database, tables, error = failure.javaClass.name)
        }
    }

    private inline fun warnOnce(key: Any, log: () -> Unit) {
        if (lastWarningKey != key) {
            lastWarningKey = key
            log()
        }
    }

    private suspend fun catalogSnapshotOrNull(): TableMetadataSnapshot? = try {
        statements.snapshot(schema.database, listOf(ClickHouseCatalog.TABLE))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress(
            "TooGenericExceptionCaught"
        ) // Snapshot inspection is best-effort diagnostics on catalog write failure.
        _: Exception,
    ) {
        null
    }

    internal companion object {
        const val CATALOG: String = "catalog"
        const val CATALOG_MIGRATION: String = "catalogMigration"
        const val UUID_UNREADABLE: String = "uuid-unreadable"
        private const val UNKNOWN_TABLE_WARNING: String = "unknown-table"
        private const val MISSING_COLUMNS_WARNING: String = "missing-columns"
        private const val ERROR_WARNING: String = "error"
        private val logger = KotlinLogging.logger {}
    }
}
