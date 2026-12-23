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

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.QuerySettings
import com.clickhouse.data.ClickHouseFormat
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableInfo
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

/**
 * The [WarehouseCatalog] of a ClickHouse server, over the host's client-v2 `client`:
 *
 * - the sources are the tables and views of [databases] that `system.tables` lists, but for the materialized views
 *   (their data is in the tables they write `TO`), ClickHouse's dot-prefixed internal or temporary tables (such as
 *   `.inner.*`, `.inner_id.*`, `.tmp.inner_id.*`), and `wow_catalog` itself;
 * - a table's columns are `system.columns`', in order;
 * - the `wow_catalog` rows of a table are those of format 1 in its database's `wow_catalog`, the last each account
 *   wrote of one content ([ClickHouseCatalogProtocol.lastRowsSql]): a row written again is one row, and no account's
 *   row hides another's. A database without `wow_catalog` has none. Its rows are read only from a table whose `writer`
 *   is `MATERIALIZED currentUser()` on a `ReplacingMergeTree`, as the ClickHouse sink creates it: the column is what
 *   makes a row say who inserted it, which the trust rules read. A `wow_catalog` of another shape is refused, naming
 *   it ([catalogRows]).
 *
 * Each statement's result is read as `JSONEachRow` on [Dispatchers.IO], under settings that keep the ClickHouse user's
 * profile from leaving rows out, answering earlier ones or writing them otherwise ([READ]): a row left out may be the
 * one that says an access policy decides a table's rows.
 */
@OptIn(InternalWowApi::class)
class ClickHouseWarehouseCatalog(
    private val client: Client,
    override val connection: String,
    override val databases: List<String>,
    private val metadataTtl: Duration = DEFAULT_METADATA_TTL,
    private val clock: () -> Long = System::nanoTime,
    private val columnReconcileInterval: Duration = DEFAULT_COLUMN_RECONCILE_INTERVAL,
) : WarehouseCatalog {
    private enum class CatalogState {
        ABSENT,
        PRESENT,
        TRUSTWORTHY,
    }

    private data class CachedCatalogState(
        val state: CatalogState,
        val checkedAtNanos: Long,
        val columns: Set<String> = emptySet(),
        val policyChecked: Boolean = false,
    ) {
        val hasAllOptionalColumns: Boolean
            get() = state == CatalogState.TRUSTWORTHY && ClickHouseCatalogProtocol.hasAllOptionalColumns(columns)
    }

    private data class TrustworthyCatalog(
        val columns: Set<String>,
        val fromCache: Boolean,
        val policyChecked: Boolean,
    )

    private data class CachedSpreads(
        val spreads: List<Spread>,
        val checkedAtNanos: Long,
    )

    private data class CachedTableRow(
        val name: String,
        val uuid: String,
        val engine: String,
        val modified: String,
        val columns: String,
    )

    private data class CachedDatabaseTables(
        val tables: Map<String, CachedTableRow>,
        val lastFullReconcileNanos: Long,
        val lastPollServerTime: String,
    )

    private val catalogStates = ConcurrentHashMap<String, CachedCatalogState>()
    private val observedChanges = ConcurrentHashMap<String, Map<String, String>>()
    private val observedMaxWrittenAt = ConcurrentHashMap<String, String>()
    private val cachedTables = ConcurrentHashMap<String, CachedDatabaseTables>()

    @Volatile
    private var cachedSpreads: CachedSpreads? = null

    /** The `Distributed` tables whose definition names no table this reads, each warned of once. */
    private val unreadDefinitions: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        require(!metadataTtl.isNegative) { "The catalog metadata TTL is never negative." }
        require(!columnReconcileInterval.isNegative) { "The catalog column reconcile interval is never negative." }
    }

    override val engine: String = ENGINE

    override suspend fun tables(database: String): List<WarehouseTableInfo> {
        val tableRows = rows(
            "SELECT name, toString(uuid) AS uuid, engine, toString(metadata_modification_time) AS modified, " +
                "toString(now()) AS server_now FROM system.tables " +
                "WHERE database = {database:String} AND ${ClickHouseCatalogProtocol.SOURCE_TABLES_FILTER} ORDER BY name",
            mapOf("database" to database),
        )
        val serverNow = tableRows.firstOrNull()?.text("server_now").orEmpty()
        val nowNanos = clock()
        val previous = if (metadataTtl.isZero) null else cachedTables[database]

        if (distributedChanged(previous, tableRows)) {
            cachedSpreads = null
        }

        val fullReconcile = shouldFullReconcile(previous, nowNanos)
        val fingerprints = resolveFingerprints(database, tableRows, previous, fullReconcile)

        val nextCached = LinkedHashMap<String, CachedTableRow>(tableRows.size)
        val result = tableRows.map { row ->
            val name = row.text("name")
            val uuid = row.text("uuid")
            val tableEngine = row.text("engine")
            val modified = row.text("modified")
            val columns = fingerprints[name].orEmpty()
            nextCached[name] = CachedTableRow(name, uuid, tableEngine, modified, columns)
            WarehouseTableInfo(name, uuid, tableEngine, modified, columns)
        }

        if (!metadataTtl.isZero) {
            val reconcileAt = if (fullReconcile) nowNanos else checkNotNull(previous).lastFullReconcileNanos
            cachedTables[database] = CachedDatabaseTables(nextCached, reconcileAt, serverNow)
        }
        return result
    }

    private fun shouldFullReconcile(previous: CachedDatabaseTables?, nowNanos: Long): Boolean =
        metadataTtl.isZero ||
            previous == null ||
            columnReconcileInterval.isZero ||
            nowNanos - previous.lastFullReconcileNanos >= columnReconcileInterval.toNanos()

    private suspend fun resolveFingerprints(
        database: String,
        tableRows: List<JsonNode>,
        previous: CachedDatabaseTables?,
        fullReconcile: Boolean,
    ): Map<String, String> {
        if (tableRows.isEmpty()) {
            return emptyMap()
        }
        if (fullReconcile || previous == null) {
            return fetchColumnFingerprints(database, null)
        }
        val candidates = tableRows.mapNotNull { row ->
            val name = row.text("name")
            name.takeIf { needsColumnRefresh(row, previous.tables[name], previous.lastPollServerTime) }
        }
        val reused = previous.tables.mapValues { it.value.columns }
        return if (candidates.isEmpty()) reused else reused + fetchColumnFingerprints(database, candidates)
    }

    private fun needsColumnRefresh(row: JsonNode, prev: CachedTableRow?, lastPollServerTime: String): Boolean =
        prev == null ||
            row.text("uuid") != prev.uuid ||
            row.text("engine") != prev.engine ||
            row.text("modified") != prev.modified ||
            withinModificationGranularity(row.text("modified"), lastPollServerTime)

    private fun distributedChanged(previous: CachedDatabaseTables?, current: List<JsonNode>): Boolean {
        if (previous == null) return false
        val prevDist = previous.tables.values.filter { it.engine == DISTRIBUTED }
            .associate { it.name to "${it.uuid}|${it.modified}" }
        val curDist = current.filter { it.text("engine") == DISTRIBUTED }
            .associate { it.text("name") to "${it.text("uuid")}|${it.text("modified")}" }
        return prevDist != curDist
    }

    private suspend fun fetchColumnFingerprints(database: String, tables: List<String>?): Map<String, String> {
        val (sql, params) = if (tables == null) {
            "SELECT table, toString(cityHash64(arraySort(groupArray((position, name, type))))) AS fingerprint " +
                "FROM system.columns WHERE database = {database:String} GROUP BY table" to
                mapOf<String, Any>("database" to database)
        } else {
            "SELECT table, toString(cityHash64(arraySort(groupArray((position, name, type))))) AS fingerprint " +
                "FROM system.columns WHERE database = {database:String} AND table IN {tables:Array(String)} " +
                "GROUP BY table" to
                mapOf<String, Any>("database" to database, "tables" to tables)
        }
        return rows(sql, params).associate { it.text("table") to it.text("fingerprint") }
    }

    override suspend fun table(database: String, table: String): WarehouseTable? {
        val parameters = mapOf("database" to database, "table" to table)
        val info = rows(
            "SELECT toString(uuid) AS uuid, engine FROM system.tables " +
                "WHERE database = {database:String} AND name = {table:String} " +
                "AND ${ClickHouseCatalogProtocol.SOURCE_TABLES_FILTER}",
            parameters,
        ).firstOrNull() ?: return null
        val columns = rows(
            "SELECT name, type FROM system.columns WHERE database = {database:String} AND table = {table:String} " +
                "ORDER BY position",
            parameters,
        ).map { SourceColumn(it.text("name"), it.text("type")) }
        return WarehouseTable(database, table, info.text("uuid"), info.text("engine"), columns)
    }

    override suspend fun catalogRows(database: String, table: String): List<CatalogRow> {
        val check = ensureTrustworthyCatalog(database) ?: return emptyList()
        val initial = queryCatalogRows(database, table, check.columns)
        if (ClickHouseCatalogProtocol.hasAllOptionalColumns(check.columns)) {
            observedMaxWrittenAt.remove(database)
            return initial
        }
        val maxWrittenAt = initial.asSequence().map(CatalogRow::writtenAt).filter(String::isNotBlank).maxOrNull()
        val sawNewerWrite = recordNewerWrittenAt(database, maxWrittenAt)
        val hasPolicyRow = initial.any { it.access == ClickHouseCatalog.ACCESS_POLICY }
        if (!check.fromCache) {
            if (hasPolicyRow) {
                markPolicyChecked(database)
            }
            return initial
        }
        if (!sawNewerWrite && !(hasPolicyRow && !check.policyChecked)) {
            return initial
        }
        return refreshCatalogRows(database, table, check.columns, initial, hasPolicyRow)
    }

    private suspend fun refreshCatalogRows(
        database: String,
        table: String,
        previousColumns: Set<String>,
        initial: List<CatalogRow>,
        hasPolicyRow: Boolean,
    ): List<CatalogRow> {
        catalogStates.remove(database)
        val refreshed = ensureTrustworthyCatalog(database) ?: return emptyList()
        if (ClickHouseCatalogProtocol.hasAllOptionalColumns(refreshed.columns)) {
            observedMaxWrittenAt.remove(database)
        } else if (hasPolicyRow) {
            markPolicyChecked(database)
        }
        return if (
            ClickHouseCatalogProtocol.optionalColumnsOf(refreshed.columns) !=
            ClickHouseCatalogProtocol.optionalColumnsOf(previousColumns)
        ) {
            queryCatalogRows(database, table, refreshed.columns)
        } else {
            initial
        }
    }

    override suspend fun sameRows(database: String, table: String): List<WarehouseTableName> =
        sameRows(WarehouseTableName(database, table), spreads())

    /** The tables [spreads] links to [table], over it or under it, through any number of them; not itself. */
    private fun sameRows(table: WarehouseTableName, spreads: List<Spread>): List<WarehouseTableName> {
        val found = linkedSetOf(table)
        val next = ArrayDeque(listOf(table))
        while (next.isNotEmpty()) {
            val at = next.removeFirst()
            spreads.forEach { (whole, local) ->
                val other = if (whole == at) local else whole.takeIf { local == at }
                if (other != null && found.add(other)) next += other
            }
        }
        return found.filter { it != table && it.database in databases }
    }

    /**
     * A `Distributed` table of [databases], and the table of this server it reads. Of which cluster's nodes is not asked:
     * one over another cluster's table of the same name counts as over this server's, the side that protects more.
     */
    private data class Spread(val whole: WarehouseTableName, val local: WarehouseTableName)

    private suspend fun spreads(): List<Spread> {
        if (!metadataTtl.isZero) {
            cachedSpreads?.takeIf { clock() - it.checkedAtNanos < metadataTtl.toNanos() }?.let { return it.spreads }
        }
        return try {
            val loaded = rows(
                "SELECT database, name, engine_full FROM system.tables " +
                    "WHERE engine = 'Distributed' AND database IN {databases:Array(String)} ORDER BY database, name",
                mapOf("databases" to databases),
            ).mapNotNull { row ->
                val whole = WarehouseTableName(row.text("database"), row.text("name"))
                val local = DistributedTable.localOf(whole.database, row.text("engine_full"))
                if (local == null && unreadDefinitions.add("${whole.database}.${whole.table}")) {
                    logger.warn {
                        "The catalog cannot tell which table ${whole.database}.${whole.table} is over: what a " +
                            "wow_catalog row says of either holds for that one alone. Its reviewer has to look."
                    }
                }
                local?.let { Spread(whole, it) }
            }
            if (!metadataTtl.isZero) {
                cachedSpreads = CachedSpreads(loaded, clock())
            }
            loaded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Any warehouse error clears cached Distributed spreads.
            failure: Exception,
        ) {
            cachedSpreads = null
            throw failure
        }
    }

    private suspend fun queryCatalogRows(
        database: String,
        table: String,
        columns: Set<String>,
    ): List<CatalogRow> = try {
        rows(
            ClickHouseCatalogProtocol.catalogRowsSql(database, columns),
            mapOf("database" to database, "table" to table),
        ).map(::catalogRowOf)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Any warehouse error invalidates cached catalog metadata.
        failure: Exception,
    ) {
        catalogStates.remove(database)
        throw failure
    }

    override suspend fun catalogChanges(database: String): Map<String, String> {
        if (!hasCatalog(database)) {
            return emptyMap()
        }
        return try {
            val read = rows(
                ClickHouseCatalogProtocol.catalogChangesSql(database),
                mapOf("database" to database),
            )
            val changes = read.associate { it.text("table") to it.text("written_at") }
            val previous = observedChanges.put(database, changes)
            val seenMax = observedMaxWrittenAt[database]
            val advanced = (previous != null && changes != previous) ||
                (previous == null && seenMax != null && changes.values.any { it > seenMax })
            if (advanced) {
                invalidateIfMissingOptionalColumns(database)
            }
            val listing = read.associate { row ->
                row.text("table") to listOf(row.text("written_at"), row.text("rows")).filter(String::isNotEmpty).joinToString("|")
            }
            // What changes of the rows of a table changes what is said of each one that has the same rows.
            val spreads = spreads()
            val linked = spreads.flatMap { listOf(it.whole, it.local) }.filter { it.database == database }.distinct()
            val said = linked.associate { table ->
                table.table to sameRows(table, spreads).filter { it.database == database && it.table in listing }
                    .map { "${it.table}=${listing.getValue(it.table)}" }.sorted()
            }.filterValues { it.isNotEmpty() }
            listing + said.mapValues { (table, others) -> (listOfNotNull(listing[table]) + others).joinToString("|") }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Any warehouse error invalidates cached catalog metadata.
            failure: Exception,
        ) {
            catalogStates.remove(database)
            throw failure
        }
    }

    /**
     * Checks whether [database] has a trustworthy `wow_catalog`, caching absence and verified trustworthiness for
     * [metadataTtl]: refuses one whose `writer` is not `MATERIALIZED currentUser()` on a `ReplacingMergeTree` (a
     * replicated or shared one included), as the ClickHouse sink creates it, and never caches an untrustworthy one.
     */
    private suspend fun ensureTrustworthyCatalog(database: String): TrustworthyCatalog? {
        val cached = freshEntry(database)
        when (cached?.state) {
            CatalogState.ABSENT -> return null
            CatalogState.TRUSTWORTHY -> return TrustworthyCatalog(
                columns = cached.columns,
                fromCache = true,
                policyChecked = cached.policyChecked,
            )
            CatalogState.PRESENT, null -> Unit
        }
        return try {
            val engineRow = rows(
                ClickHouseCatalogProtocol.ENGINE_PROBE_SQL,
                mapOf("database" to database),
            ).firstOrNull()
            if (engineRow == null) {
                cacheState(database, CatalogState.ABSENT)
                return null
            }
            val engine = engineRow.text("engine")
            val columnRows = rows(
                ClickHouseCatalogProtocol.COLUMNS_PROBE_SQL,
                mapOf("database" to database),
            )
            val writer = columnRows.singleOrNull { it.text("name") == ClickHouseCatalog.WRITER }
                ?: columnRows.singleOrNull { it.text("name").isEmpty() }
            ClickHouseCatalogProtocol.verifyTrustworthy(
                database = database,
                engine = engine,
                hasWriterColumn = writer != null,
                writerKind = writer?.text("default_kind").orEmpty(),
                writerExpression = writer?.text("default_expression").orEmpty(),
            )
            val columns = columnRows.mapTo(linkedSetOf()) { it.text("name") }
            cacheState(database, CatalogState.TRUSTWORTHY, columns)
            TrustworthyCatalog(columns = columns, fromCache = false, policyChecked = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Any probe failure or refusal clears cached catalog metadata.
            failure: Exception,
        ) {
            catalogStates.remove(database)
            throw failure
        }
    }

    private suspend fun hasCatalog(database: String): Boolean {
        freshEntry(database)?.let { return it.state != CatalogState.ABSENT }
        return try {
            val present = rows(
                ClickHouseCatalogProtocol.EXISTS_PROBE_SQL,
                mapOf("database" to database),
            ).isNotEmpty()
            cacheState(database, if (present) CatalogState.PRESENT else CatalogState.ABSENT)
            present
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Any metadata probe error clears cached catalog metadata.
            failure: Exception,
        ) {
            catalogStates.remove(database)
            throw failure
        }
    }

    private fun freshEntry(database: String): CachedCatalogState? {
        if (metadataTtl.isZero) {
            return null
        }
        val entry = catalogStates[database] ?: return null
        return if (clock() - entry.checkedAtNanos < metadataTtl.toNanos()) entry else null
    }

    private fun cacheState(database: String, state: CatalogState, columns: Set<String> = emptySet()) {
        if (!metadataTtl.isZero) {
            catalogStates[database] = CachedCatalogState(state, clock(), columns)
        }
    }

    private fun recordNewerWrittenAt(database: String, writtenAt: String?): Boolean {
        if (writtenAt == null) {
            return false
        }
        var newer = false
        observedMaxWrittenAt.compute(database) { _, current ->
            when {
                current == null -> writtenAt
                writtenAt > current -> {
                    newer = true
                    writtenAt
                }
                else -> current
            }
        }
        return newer
    }

    private fun markPolicyChecked(database: String) {
        catalogStates.computeIfPresent(database) { _, cached ->
            if (cached.state == CatalogState.TRUSTWORTHY && !cached.policyChecked) {
                cached.copy(policyChecked = true)
            } else {
                cached
            }
        }
    }

    private fun invalidateIfMissingOptionalColumns(database: String) {
        catalogStates.computeIfPresent(database) { _, cached ->
            if (cached.state == CatalogState.TRUSTWORTHY && !cached.hasAllOptionalColumns) null else cached
        }
    }

    private suspend fun rows(sql: String, parameters: Map<String, Any>): List<JsonNode> = withContext(Dispatchers.IO) {
        val settings = QuerySettings().setFormat(ClickHouseFormat.JSONEachRow)
        READ.forEach { (name, value) -> settings.serverSetting(name, value) }
        client.query(sql, parameters, settings).awaitResponse().use { response ->
            response.inputStream.bufferedReader().lineSequence().filter(String::isNotBlank).map(json::readTree).toList()
        }
    }

    override fun toString(): String = "ClickHouseWarehouseCatalog($connection, $databases)"

    internal companion object {
        /** The engine type of a ClickHouse connection. */
        const val ENGINE: String = "clickhouse"
        const val CATALOG: String = ClickHouseCatalog.TABLE
        const val FORMAT: Int = ClickHouseCatalog.FORMAT

        /** How long a database's `wow_catalog` existence and trustworthiness check stays cached. */
        val DEFAULT_METADATA_TTL: Duration = Duration.ofMinutes(5)

        /** How often a database performs a full `system.columns` fingerprint reconcile as defense-in-depth. */
        val DEFAULT_COLUMN_RECONCILE_INTERVAL: Duration = Duration.ofMinutes(10)

        private const val DISTRIBUTED = "Distributed"
        private const val TIMESTAMP_SECONDS_LENGTH = 19
        private val CLICKHOUSE_SECOND: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        /**
         * `system.tables.metadata_modification_time` has 1-second granularity: an `ALTER` occurring in the same second
         * as the previous poll leaves `modified` unchanged. Re-check columns whenever [modified] lies within 1 second
         * of [lastPollServerTime] (or when timestamps cannot be compared cleanly).
         */
        internal fun withinModificationGranularity(modified: String, lastPollServerTime: String): Boolean {
            if (lastPollServerTime.isBlank()) {
                return true
            }
            val modifiedSec = parseEpochSecond(modified)
            val pollSec = parseEpochSecond(lastPollServerTime)
            if (modifiedSec == null || pollSec == null) {
                return modified == lastPollServerTime
            }
            return abs(modifiedSec - pollSec) <= 1L
        }

        private fun parseEpochSecond(timestamp: String): Long? {
            if (timestamp.length < TIMESTAMP_SECONDS_LENGTH) {
                return null
            }
            return runCatching {
                LocalDateTime.parse(timestamp.substring(0, TIMESTAMP_SECONDS_LENGTH), CLICKHOUSE_SECOND)
                    .toEpochSecond(ZoneOffset.UTC)
            }.getOrNull()
        }

        /** Profile-hardening settings applied to every metadata and `wow_catalog` read. */
        internal val READ: Map<String, String> = ClickHouseCatalogProtocol.READ_SETTINGS
        private val json: JsonMapper = JsonMapper.builder().build()
        private val logger = KotlinLogging.logger {}

        /** The levels this JVM's catalogs read that this version does not know, each warned of once. */
        internal val unknownLevels: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** The level [path] is marked at, by its wire name; one this version does not know as confidential. */
        fun levelOf(path: String, level: String): SensitivityLevel =
            WireNames.entryOf<SensitivityLevel>(level) ?: SensitivityLevel.CONFIDENTIAL.also {
                if (unknownLevels.add(level)) {
                    logger.warn {
                        "The sensitivity level $level of $path is not one this version of Wow knows: read as " +
                            "confidential, the strongest it enforces, masked and never compared."
                    }
                }
            }

        fun identifier(name: String): String = ClickHouseCatalogProtocol.identifier(name)

        private fun JsonNode.text(name: String): String = get(name)?.asString().orEmpty()

        fun catalogRowOf(row: JsonNode): CatalogRow = CatalogRow(
            database = row.text("database"),
            table = row.text("table"),
            tableUuid = row.text("table_uuid"),
            role = row.text("role"),
            service = row.text("service"),
            context = row.text("context"),
            aggregate = row.text("aggregate"),
            ownership = row.text("ownership"),
            tenantColumn = row.text("tenant_column"),
            ownerColumn = row.text("owner_column"),
            spaceColumn = row.text("space_column"),
            sensitive = row["sensitive"]?.values()?.map(::sensitivityOf).orEmpty(),
            references = row["references"]?.values()?.map {
                SourceReference(it.text("path"), it.text("context"), it.text("aggregate"))
            }.orEmpty(),
            eventRevisions = row["event_revisions"]?.properties()?.associate { (name, revision) ->
                name to revision.asString().toInt()
            }.orEmpty(),
            fingerprint = row.text("fingerprint"),
            columnsHash = row.text("columns_hash"),
            writtenAt = row.text("written_at"),
            writer = row.text(ClickHouseCatalog.WRITER),
            access = row.text("access"),
            declaredPaths = row.required(ClickHouseCatalog.DECLARED_PATHS).values().map { it.asString() },
            accessAttributes = row[ClickHouseCatalog.ACCESS_ATTRIBUTES]?.values()?.map {
                SourceAccessAttribute(
                    name = it.text("name"),
                    type = it.text("type"),
                    multiple = it["multiple"]?.booleanValue() == true,
                )
            }.orEmpty(),
            accessPolicyMode = row.text(ClickHouseCatalog.ACCESS_POLICY_MODE),
            accessPolicyDigest = row.text(ClickHouseCatalog.ACCESS_POLICY_DIGEST),
            accessPolicyRule = row.text(ClickHouseCatalog.ACCESS_POLICY_RULE),
        )

        /**
         * One `sensitive` entry: its level as the Sink wrote it, by its wire name, and its `x-wow-mask`
         * (`{"keepPrefix", "keepSuffix"}` or `{"strategy"}`) as the mask. A level this version does not know is read
         * as [SensitivityLevel.CONFIDENTIAL], the strongest it enforces, masked and never compared: a level added
         * within 10.x protects no more ([SensitivityLevel]). Warned of once per value.
         */
        private fun sensitivityOf(entry: JsonNode): FieldSensitivity {
            val mask = entry.text("mask").takeIf { it.isNotBlank() }?.let(json::readTree)
            return FieldSensitivity(
                path = entry.text("path"),
                level = levelOf(entry.text("path"), entry.text("level")),
                keepPrefix = mask?.get("keepPrefix")?.asInt() ?: 0,
                keepSuffix = mask?.get("keepSuffix")?.asInt() ?: 0,
                strategy = mask?.get("strategy")?.asString(),
                event = entry.text("event"),
                revision = entry["revision"]?.asString()?.toIntOrNull() ?: 0,
            )
        }
    }
}

/**
 * Waits for the client's response, which the caller closes; one that arrives after the wait was cancelled is closed
 * here, since nothing else holds it, which releases its HTTP connection to the client's pool (#5796, #9303).
 *
 * The client's future is not cancelled: cancelled, it would drop the response its request still returns. A client
 * with synchronous operations (client-v2's default) answers with a future already completed, so the response is the
 * caller's at once.
 */
internal suspend fun <R : AutoCloseable> CompletableFuture<R>.awaitResponse(): R =
    suspendCancellableCoroutine { continuation ->
        whenComplete { response, failure ->
            if (failure == null) {
                // Nobody waits for a late response: closing it is cleanup, never a failure of its own.
                continuation.resume(response) { _, late, _ -> runCatching { late.close() } }
            } else {
                continuation.resumeWithException((failure as? CompletionException)?.cause ?: failure)
            }
        }
    }
