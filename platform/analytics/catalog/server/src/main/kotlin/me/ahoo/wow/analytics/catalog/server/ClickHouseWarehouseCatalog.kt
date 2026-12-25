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
import com.clickhouse.data.ClickHouseFormat
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.warehouse.BatchedWarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableInfo
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.clickhouse.ClickHouseMetadata
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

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
 * profile from leaving rows out, answering earlier ones or writing them otherwise
 * ([ClickHouseCatalogProtocol.READ_SETTINGS]): a row left out may be the
 * one that says an access policy decides a table's rows.
 */
@OptIn(InternalWowApi::class)
class ClickHouseWarehouseCatalog(
    private val client: Client,
    override val connection: String,
    override val databases: List<String>,
    private val metadataTtl: Duration = DEFAULT_METADATA_TTL,
    private val clock: () -> Long = System::nanoTime,
) : BatchedWarehouseCatalog {
    private enum class CatalogState {
        ABSENT,
        PRESENT,
        TRUSTWORTHY,
    }

    private data class CachedCatalogState(
        val state: CatalogState,
        val checkedAtNanos: Long,
    )

    private val catalogStates = ConcurrentHashMap<String, CachedCatalogState>()

    /** The `Distributed` tables whose definition names no table this reads, each warned of once. */
    private val unreadDefinitions: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        require(!metadataTtl.isNegative) { "The catalog metadata TTL is never negative." }
    }

    override val engine: String = ENGINE

    override suspend fun tables(database: String): List<WarehouseTableInfo> {
        val listed = rows(
            "SELECT name, toString(uuid) AS uuid, engine, engine_full, comment, sorting_key, " +
                "toString(metadata_modification_time) AS modified, " +
                "toString(fingerprint) AS columns FROM system.tables " +
                "LEFT JOIN (SELECT table, cityHash64(arraySort(groupArray((position, name, type)))) AS fingerprint " +
                "FROM system.columns WHERE database = {database:String} GROUP BY table) AS columns " +
                "ON columns.table = system.tables.name " +
                "WHERE database = {database:String} AND ${ClickHouseCatalogProtocol.SOURCE_TABLES_FILTER} ORDER BY name",
            mapOf("database" to database),
        )
        val scanned = listed.associate { row ->
            (database to row.text("name")) to
                ScannedTableMeta(row.text("engine"), row.text("engine_full"), row.text("sorting_key"))
        }
        return listed.map { row -> tableInfoOf(database, row, scanned) }
    }

    private suspend fun tableInfoOf(
        database: String,
        row: JsonNode,
        scanned: Map<Pair<String, String>, ScannedTableMeta>,
    ): WarehouseTableInfo {
        val name = row.text("name")
        val engine = row.text("engine")
        val (mode, problem) = readModeOf(
            database,
            name,
            engine,
            row.text("engine_full"),
            row.text("comment"),
            scanned,
        )
        return WarehouseTableInfo(
            name = name,
            uuid = row.text("uuid"),
            tableEngine = engine,
            modifiedAt = row.text("modified"),
            columns = row.text("columns"),
            readState = readStateOf(mode, problem),
        )
    }

    override suspend fun table(database: String, table: String): WarehouseTable? {
        val parameters = mapOf("database" to database, "table" to table)
        val info = rows(
            "SELECT toString(uuid) AS uuid, engine, engine_full, comment FROM system.tables " +
                "WHERE database = {database:String} AND name = {table:String} " +
                "AND ${ClickHouseCatalogProtocol.SOURCE_TABLES_FILTER}",
            parameters,
        ).firstOrNull() ?: return null
        val engine = info.text("engine")
        val engineFull = info.text("engine_full")
        val comment = info.text("comment")
        val (readMode, readProblem) = readModeOf(database, table, engine, engineFull, comment)
        val columns = rows(ClickHouseMetadata.COLUMNS_SQL, parameters)
            .map { SourceColumn(it.text("name"), it.text("type")) }
        return WarehouseTable(database, table, info.text("uuid"), engine, columns, readMode, readProblem)
    }

    private suspend fun readModeOf(
        database: String,
        table: String,
        engine: String,
        engineFull: String,
        comment: String = "",
        scanned: Map<Pair<String, String>, ScannedTableMeta>? = null,
    ): Pair<TableReadMode, String?> {
        if (engine == VIEW_ENGINE && table.endsWith(STATE_FLAT_SUFFIX)) {
            return stateFlatReadModeOf(database, table, comment, scanned)
        }
        return evaluateTableReadMode(database, engine, engineFull, scanned)
    }

    private suspend fun stateFlatReadModeOf(
        database: String,
        table: String,
        comment: String,
        scanned: Map<Pair<String, String>, ScannedTableMeta>?,
    ): Pair<TableReadMode, String?> {
        val backing = table.removeSuffix(STATE_FLAT_SUFFIX) + STATE_SUFFIX
        val backingMeta = if (scanned != null) {
            scanned[database to backing]?.let { it.engine to it.engineFull }
        } else {
            rows(ClickHouseMetadata.TABLE_ENGINE_SQL, ClickHouseMetadata.tableParams(database, backing))
                .firstOrNull()?.let { it.text("engine") to it.text("engine_full") }
        }
        val sinkFormat = ClickHouseSinkSchema.hasFormat(comment)
        if (backingMeta == null) {
            return if (sinkFormat) {
                TableReadMode.UNSUPPORTED to "reads backing table [$backing], which does not exist"
            } else {
                TableReadMode.DIRECT to null
            }
        }
        val (backingMode, backingProblem) = evaluateTableReadMode(
            database,
            backingMeta.first,
            backingMeta.second,
            scanned,
        )
        return when (backingMode) {
            TableReadMode.FINAL -> TableReadMode.DIRECT to null
            TableReadMode.UNSUPPORTED -> TableReadMode.UNSUPPORTED to "reads backing table [$backing] which $backingProblem"
            TableReadMode.DIRECT -> if (sinkFormat) {
                TableReadMode.UNSUPPORTED to
                    "reads backing table [$backing] with engine [${backingMeta.first}], which does not support FINAL"
            } else {
                TableReadMode.DIRECT to null
            }
        }
    }

    private suspend fun evaluateTableReadMode(
        database: String,
        engine: String,
        engineFull: String,
        scanned: Map<Pair<String, String>, ScannedTableMeta>?,
    ): Pair<TableReadMode, String?> {
        val verdict = ClickHouseMetadata.resolveReadVerdict(database, engine, engineFull) { localDb, localTable ->
            scanned?.get(localDb to localTable)?.let { ClickHouseMetadata.LocalTableMeta(it.engine, it.sortingKey) }
                ?: rows(ClickHouseMetadata.LOCAL_ENGINE_SQL, ClickHouseMetadata.tableParams(localDb, localTable))
                    .firstOrNull()?.let(ClickHouseMetadata::decodeLocalMeta)
        }
        return when (verdict) {
            DistributedFinal.Verdict.Direct -> TableReadMode.DIRECT to null
            DistributedFinal.Verdict.Final -> TableReadMode.FINAL to null
            is DistributedFinal.Verdict.Unsupported -> TableReadMode.UNSUPPORTED to verdict.reason
        }
    }

    private fun readStateOf(mode: TableReadMode, problem: String?): String =
        if (problem == null) mode.name else "${mode.name}:$problem"

    override suspend fun catalogRows(database: String, table: String): List<CatalogRow> =
        catalogRows(database, table, tableUuid = null)

    override suspend fun catalogRows(database: String, table: String, tableUuid: String?): List<CatalogRow> {
        if (!ensureTrustworthyCatalog(database)) {
            return emptyList()
        }
        return queryCatalogRows(database, table, tableUuid)
    }

    override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> {
        if (databases.isEmpty()) {
            return emptyMap()
        }
        val failuresByDb = HashMap<String, Exception>()
        val scanned = scanWatchTables(failuresByDb)
        val scannedMeta = HashMap<Pair<String, String>, ScannedTableMeta>(scanned.size)
        scanned.forEach { row ->
            scannedMeta[row.text("database") to row.text("name")] =
                ScannedTableMeta(row.text("engine"), row.text("engine_full"), row.text("sorting_key"))
        }
        val tablesByDb = databases.associateWith { mutableListOf<WarehouseTableInfo>() }
        val catalogDatabases = linkedSetOf<String>()
        val spreads = mutableListOf<WarehouseSpread>()
        for (row in scanned) {
            val database = row.text("database")
            if (database in failuresByDb) {
                continue
            }
            val name = row.text("name")
            val engine = row.text("engine")
            if (name == CATALOG) {
                catalogDatabases += database
            } else if (isSourceTable(name, engine)) {
                val info = tableInfoOrRecordFailure(database, row, scannedMeta, failuresByDb) ?: continue
                tablesByDb[database]?.add(info)
            }
            if (engine == DISTRIBUTED_ENGINE) {
                spreadOf(database, name, row.text("engine_full"))?.let(spreads::add)
            }
        }
        databases.filterNot { it in failuresByDb }.forEach { database ->
            updateCatalogPresence(database, database in catalogDatabases)
        }
        val listingsByDb = readCatalogListings(catalogDatabases.filterNot { it in failuresByDb }, failuresByDb)
        return buildWatchSnapshots(tablesByDb, listingsByDb, spreads, failuresByDb)
    }

    private suspend fun scanWatchTables(failuresByDb: MutableMap<String, Exception>): List<JsonNode> = try {
        rows(WATCH_TABLES_SQL, mapOf("databases" to databases))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Fall back per database so one broken db never stalls healthy ones.
        failure: Exception,
    ) {
        logger.warn(failure) {
            "Batched warehouse watch scan failed for $databases; falling back per database."
        }
        databases.flatMap { database ->
            try {
                rows(WATCH_TABLES_SQL, mapOf("databases" to listOf(database)))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // One unreadable database never stalls healthy ones.
                dbFailure: Exception,
            ) {
                failuresByDb[database] = dbFailure
                emptyList()
            }
        }
    }

    private fun buildWatchSnapshots(
        tablesByDb: Map<String, List<WarehouseTableInfo>>,
        listingsByDb: Map<String, Map<String, String>>,
        spreads: List<WarehouseSpread>,
        failuresByDb: Map<String, Exception>,
    ): Map<String, DatabaseWatchSnapshot> = databases.associateWith { database ->
        val failure = failuresByDb[database]
        if (failure != null) {
            DatabaseWatchSnapshot(emptyList(), emptyMap(), failure)
        } else {
            DatabaseWatchSnapshot(
                tables = tablesByDb[database].orEmpty(),
                changes = ClickHouseWarehouseSpreads.changesFor(database, listingsByDb, spreads, databases),
            )
        }
    }

    private suspend fun tableInfoOrRecordFailure(
        database: String,
        row: JsonNode,
        scannedMeta: Map<Pair<String, String>, ScannedTableMeta>,
        failuresByDb: MutableMap<String, Exception>,
    ): WarehouseTableInfo? = try {
        tableInfoOf(database, row, scannedMeta)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // One failing table inspection never stalls healthy databases.
        failure: Exception,
    ) {
        failuresByDb[database] = failure
        null
    }

    private suspend fun readCatalogListings(
        catalogDatabases: Collection<String>,
        failuresByDb: MutableMap<String, Exception>,
    ): Map<String, Map<String, String>> {
        val listingsByDb = HashMap<String, Map<String, String>>(catalogDatabases.size)
        catalogDatabases.forEach { database ->
            try {
                listingsByDb[database] = queryCatalogListing(database)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // One unreadable wow_catalog never stalls healthy databases.
                failure: Exception,
            ) {
                failuresByDb[database] = failure
            }
        }
        return listingsByDb
    }

    override suspend fun sameRows(database: String, table: String): List<WarehouseTableName> =
        ClickHouseWarehouseSpreads.sameRows(WarehouseTableName(database, table), spreads(), databases)

    private suspend fun spreads(): List<WarehouseSpread> = rows(
        ClickHouseMetadata.DISTRIBUTED_TABLES_SQL,
        mapOf("databases" to databases),
    ).mapNotNull { row ->
        spreadOf(row.text("database"), row.text("name"), row.text("engine_full"))
    }

    private fun spreadOf(database: String, name: String, engineFull: String): WarehouseSpread? {
        val local = DistributedFinal.localTarget(
            database = database,
            engineFull = engineFull,
            emptyDatabase = database,
            allowMacroChars = true,
        )?.let { (localDb, localTable) -> WarehouseTableName(localDb, localTable) }
        return ClickHouseWarehouseSpreads.spreadOf(WarehouseTableName(database, name), local, unreadDefinitions)
    }

    private suspend fun queryCatalogRows(
        database: String,
        table: String,
        tableUuid: String?,
    ): List<CatalogRow> = try {
        val normalizedUuid = tableUuid?.takeIf(UUID_PATTERN::matches)
        val (sql, params) = if (normalizedUuid != null) {
            ClickHouseCatalogProtocol.catalogRowsByUuidSql(database) to
                mapOf("database" to database, "table" to table, "table_uuid" to normalizedUuid)
        } else {
            ClickHouseCatalogProtocol.catalogRowsSql(database) to
                mapOf("database" to database, "table" to table)
        }
        rows(sql, params).map(::catalogRowOf)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Any warehouse error invalidates cached catalog metadata.
        failure: Exception,
    ) {
        catalogStates.remove(database)
        throw failure
    }

    private suspend fun queryCatalogListing(database: String): Map<String, String> = try {
        rows(
            ClickHouseCatalogProtocol.catalogChangesSql(database),
            mapOf("database" to database),
        ).associate { row ->
            row.text("table") to
                listOf(row.text("written_at"), row.text("rows")).filter(String::isNotEmpty).joinToString("|")
        }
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
        val listing = queryCatalogListing(database)
        return try {
            ClickHouseWarehouseSpreads.changesFor(database, mapOf(database to listing), spreads(), databases)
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

    private fun updateCatalogPresence(database: String, present: Boolean) {
        if (!present) {
            cacheState(database, CatalogState.ABSENT)
        } else if (freshEntry(database)?.state != CatalogState.TRUSTWORTHY) {
            cacheState(database, CatalogState.PRESENT)
        }
    }

    private fun isSourceTable(name: String, engine: String): Boolean =
        engine != MATERIALIZED_VIEW_ENGINE && name != CATALOG && !name.startsWith('.')

    /**
     * Checks whether [database] has a trustworthy `wow_catalog`, caching absence and verified trustworthiness for
     * [metadataTtl]: refuses one whose `writer` is not `MATERIALIZED currentUser()` on a `ReplacingMergeTree` (a
     * replicated or shared one included), as the ClickHouse sink creates it, and never caches an untrustworthy one.
     */
    private suspend fun ensureTrustworthyCatalog(database: String): Boolean {
        val cached = freshEntry(database)
        when (cached?.state) {
            CatalogState.ABSENT -> return false
            CatalogState.TRUSTWORTHY -> return true
            CatalogState.PRESENT, null -> Unit
        }
        return try {
            val engineRow = rows(
                ClickHouseCatalogProtocol.ENGINE_PROBE_SQL,
                mapOf("database" to database),
            ).firstOrNull()
            if (engineRow == null) {
                cacheState(database, CatalogState.ABSENT)
                return false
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
            cacheState(database, CatalogState.TRUSTWORTHY)
            true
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

    private fun cacheState(database: String, state: CatalogState) {
        if (!metadataTtl.isZero) {
            catalogStates[database] = CachedCatalogState(state, clock())
        }
    }

    private suspend fun rows(sql: String, parameters: Map<String, Any>): List<JsonNode> = withContext(Dispatchers.IO) {
        val settings = ClickHouseCatalogProtocol.querySettings(ClickHouseFormat.JSONEachRow)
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
        private const val DISTRIBUTED_ENGINE: String = "Distributed"
        private const val MATERIALIZED_VIEW_ENGINE: String = "MaterializedView"
        private const val VIEW_ENGINE: String = "View"
        private const val STATE_FLAT_SUFFIX: String = "__state_flat"
        private const val STATE_SUFFIX: String = "__state"
        private val UUID_PATTERN: Regex =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        private const val WATCH_TABLES_SQL: String =
            "SELECT database, name, toString(uuid) AS uuid, engine, " +
                "toString(metadata_modification_time) AS modified, toString(fingerprint) AS columns, " +
                "if(engine = '$DISTRIBUTED_ENGINE', engine_full, '') AS engine_full, comment, sorting_key " +
                "FROM system.tables " +
                "LEFT JOIN (SELECT database AS col_database, table AS col_table, " +
                "cityHash64(arraySort(groupArray((position, name, type)))) AS fingerprint " +
                "FROM system.columns WHERE database IN {databases:Array(String)} GROUP BY database, table) AS columns " +
                "ON columns.col_database = system.tables.database AND columns.col_table = system.tables.name " +
                "WHERE database IN {databases:Array(String)} " +
                "AND ((${ClickHouseCatalogProtocol.SOURCE_TABLES_FILTER}) OR name = '${ClickHouseCatalog.TABLE}' " +
                "OR engine = '$DISTRIBUTED_ENGINE') " +
                "ORDER BY database, name"

        /** How long a database's `wow_catalog` existence and trustworthiness check stays cached. */
        val DEFAULT_METADATA_TTL: Duration = Duration.ofMinutes(5)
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

        fun catalogRowOf(row: JsonNode): CatalogRow = ClickHouseCatalogRowParser.parse(row, json)
    }
}
