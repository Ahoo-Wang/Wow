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
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableInfo
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ClickHouseMetadata
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.spi.Fatals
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
 * - a plain view has the rows of the tables its definition selects from ([sameRows]), and one whose definition does not
 *   lead to tables of [databases] alone is read by no dataset ([ClickHouseViewTargets]);
 * - the `wow_catalog` rows of a table are those of its database's `wow_catalog`, of any format, the last each account
 *   wrote of one content ([ClickHouseCatalogProtocol.lastRowsSql]): a row written again is one row, and no account's
 *   row hides another's. A database without `wow_catalog` has none. Its rows are read only from a table whose `writer`
 *   is `MATERIALIZED currentUser()` on a `ReplacingMergeTree`, as the ClickHouse sink creates it: the column is what
 *   makes a row say who inserted it, which the trust rules read. A `wow_catalog` of another shape is refused, naming
 *   it ([catalogRows]).
 *
 * Each statement's result is read as `JSONEachRow` through [ClickHouseJsonRows.list], under settings that keep the
 * ClickHouse user's profile from leaving rows out, answering earlier ones or writing them otherwise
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
) : WarehouseCatalog {
    private val catalogPresence = ClickHouseCatalogPresence(metadataTtl, clock, ::rows)

    /** Backing `_state` tables whose hidden-visibility warning was already logged by this catalog. */
    private val hiddenBackingLogged: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

    /** The `Distributed` tables whose definition names no table this can tell, each warned of once. */
    private val unreadDefinitions: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private class ReadEvaluation(
        val mode: TableReadMode,
        val problem: String? = null,
        val hiddenBackingState: String? = null,
    )

    init {
        require(!metadataTtl.isNegative) { "The catalog metadata TTL is never negative." }
    }

    override val engine: String = ENGINE

    private suspend fun tableInfoOf(
        database: String,
        row: JsonNode,
        scanned: Map<Pair<String, String>, ScannedTableMeta>,
        spreads: ClickHouseWarehouseSpreads,
    ): WarehouseTableInfo {
        val name = row.text("name")
        val engine = row.text("engine")
        val evaluation = readModeOf(database, name, row, scanned, spreads)
        return WarehouseTableInfo(
            name = name,
            uuid = row.text("uuid"),
            tableEngine = engine,
            modifiedAt = row.text("modified"),
            columns = row.text("columns"),
            readState = readStateOf(evaluation),
        )
    }

    override suspend fun table(database: String, table: String): WarehouseTable? {
        val parameters = mapOf("database" to database, "table" to table)
        val info = rows(
            "SELECT toString(uuid) AS uuid, engine, engine_full, comment, ${ClickHouseMetadata.VIEW_DEFINITION_COLUMNS} " +
                "FROM system.tables WHERE database = {database:String} AND name = {table:String} " +
                "AND ${ClickHouseCatalogProtocol.SOURCE_TABLES_FILTER}",
            parameters,
        ).firstOrNull() ?: return null
        val evaluation = readModeOf(database, table, info)
        val columns = rows(ClickHouseMetadata.COLUMNS_SQL, parameters)
            .map { SourceColumn(it.text("name"), it.text("type")) }
        return WarehouseTable(
            database = database,
            name = table,
            uuid = info.text("uuid"),
            tableEngine = info.text("engine"),
            columns = columns,
            readMode = evaluation.mode,
            readProblem = evaluation.problem,
            hiddenBackingState = evaluation.hiddenBackingState,
        )
    }

    private suspend fun readModeOf(
        database: String,
        table: String,
        row: JsonNode,
        scanned: Map<Pair<String, String>, ScannedTableMeta>? = null,
        spreads: ClickHouseWarehouseSpreads? = null,
    ): ReadEvaluation {
        val engine = row.text("engine")
        if (engine != WarehouseDefinition.VIEW_ENGINE) {
            val engineFull = row.text("engine_full")
            val (mode, problem) = evaluateTableReadMode(database, engine, engineFull, scanned)
            if (mode != TableReadMode.UNSUPPORTED && engine == DISTRIBUTED_ENGINE) {
                distributedOutsideProblem(database, engineFull)
                    ?.let { return ReadEvaluation(TableReadMode.UNSUPPORTED, it) }
            }
            return ReadEvaluation(mode, problem)
        }
        val asSelect = row.text("as_select")
        val targets = ClickHouseViewTargets.ofView(database, asSelect)
        if (targets.problem != null) return ReadEvaluation(TableReadMode.UNSUPPORTED, targets.problem)
        val backing = ClickHouseSinkSchema.backingStateOf(table)
        val sinkFormat = ClickHouseSinkSchema.hasFormat(row.text("comment"))
        if (backing != null) {
            val backingCheck = checkBackingState(database, backing, sinkFormat, targets.tables, scanned)
            if (backingCheck != null) return backingCheck
        }
        val problem = if (targets.tables.isEmpty()) null else (spreads ?: spreads()).problemOf(targets.tables)
        return if (problem == null) {
            ReadEvaluation(TableReadMode.DIRECT)
        } else {
            ReadEvaluation(TableReadMode.UNSUPPORTED, problem)
        }
    }

    private fun distributedOutsideProblem(database: String, engineFull: String): String? {
        val (localDb, localTable) = DistributedFinal.localTarget(
            database = database,
            engineFull = engineFull,
            emptyDatabase = database,
            allowMacroChars = true,
        ) ?: return null
        return "reads [$localDb.$localTable], a table of a database the catalog does not read"
            .takeIf { localDb !in databases }
    }

    /**
     * Checks a flat view's named [backing] `_state` table. Returns a [ReadEvaluation] when the backing lookup settles
     * the view (refusal, or a Sink-format `SQL SECURITY DEFINER` view whose only target is its hidden backing `_state`,
     * which stays `DIRECT` with one warning and [ReadEvaluation.hiddenBackingState] set so analyst sources still refuse
     * it); returns null to continue checking the view's definition targets.
     */
    private suspend fun checkBackingState(
        database: String,
        backing: String,
        sinkFormat: Boolean,
        targets: Set<WarehouseTableName>,
        scanned: Map<Pair<String, String>, ScannedTableMeta>?,
    ): ReadEvaluation? {
        val backingMeta = when (
            val lookup = catalogPresence.lookupTable(
                database = database,
                table = backing,
                prescanned = scanned?.get(database to backing),
                queryOnMiss = scanned == null,
                read = ::readBackingMeta,
            )
        ) {
            is ObjectLookup.Present -> lookup.value
            ObjectLookup.Absent -> return ReadEvaluation(
                TableReadMode.UNSUPPORTED,
                "reads backing table [$backing], which does not exist",
            ).takeIf { sinkFormat }
            ObjectLookup.Hidden -> return if (sinkFormat && targets == setOf(WarehouseTableName(database, backing))) {
                warnHiddenBackingState(database, backing)
                ReadEvaluation(TableReadMode.DIRECT, hiddenBackingState = "$database.$backing")
            } else {
                null
            }
        }
        return evaluateBackingState(database, backing, backingMeta, sinkFormat, scanned)
            ?.let { ReadEvaluation(TableReadMode.UNSUPPORTED, it) }
    }

    private fun warnHiddenBackingState(database: String, table: String) {
        if (hiddenBackingLogged.add(database to table)) {
            logger.warn {
                "ClickHouse account lacks metadata visibility on [$database.$table]; skipping backing _state " +
                    "FINAL verification and relying on Sink DDL validation or operator DDL. Run " +
                    "`GRANT SHOW TABLES ON ${ClickHouseSql.qualified(database, table)} TO <account>` (and, if " +
                    "Distributed, on its local table) to let the catalog verify it."
            }
        }
    }

    private suspend fun evaluateBackingState(
        database: String,
        backing: String,
        backingMeta: ScannedTableMeta,
        sinkFormat: Boolean,
        scanned: Map<Pair<String, String>, ScannedTableMeta>?,
    ): String? {
        val verdict = if (backingMeta.engine == DISTRIBUTED_ENGINE) {
            val resolved = ClickHouseMetadata.resolveLocalLookup(database, backingMeta.engine, backingMeta.engineFull) {
                    localDb,
                    localTable,
                ->
                when (
                    val local = catalogPresence.lookupTable(
                        localDb,
                        localTable,
                        scanned?.get(localDb to localTable),
                        true,
                        ::readBackingMeta,
                    )
                ) {
                    is ObjectLookup.Present -> ObjectLookup.Present(
                        ClickHouseMetadata.LocalTableMeta(local.value.engine, local.value.sortingKey),
                    )
                    ObjectLookup.Absent -> ObjectLookup.Absent
                    ObjectLookup.Hidden -> ObjectLookup.Hidden
                }
            }
            when (val lookup = resolved?.lookup) {
                ObjectLookup.Hidden ->
                    return "reads Distributed table [$backing] whose local table " +
                        "[${resolved.database}.${resolved.table}] is not visible; " +
                        "grant SHOW TABLES on [${resolved.database}.${resolved.table}]"
                ObjectLookup.Absent ->
                    return "reads Distributed table [$backing] whose local table " +
                        "[${resolved.database}.${resolved.table}] does not exist"
                is ObjectLookup.Present -> DistributedFinal.evaluate(
                    backingMeta.engine,
                    backingMeta.engineFull,
                    lookup.value.engine,
                    lookup.value.sortingKey,
                )
                null -> DistributedFinal.evaluate(backingMeta.engine, backingMeta.engineFull, null, null)
            }
        } else {
            DistributedFinal.evaluate(backingMeta.engine, backingMeta.engineFull)
        }
        return when (verdict) {
            DistributedFinal.Verdict.Final -> null
            is DistributedFinal.Verdict.Unsupported -> "reads backing table [$backing] which ${verdict.reason}"
            DistributedFinal.Verdict.Direct ->
                "reads backing table [$backing] with engine [${backingMeta.engine}], which does not support FINAL"
                    .takeIf { sinkFormat }
        }
    }

    private suspend fun readBackingMeta(database: String, table: String): ScannedTableMeta? =
        rows(BACKING_META_SQL, ClickHouseMetadata.tableParams(database, table))
            .firstOrNull()?.let { ScannedTableMeta(it.text("engine"), it.text("engine_full"), it.text("sorting_key")) }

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

    private fun readStateOf(evaluation: ReadEvaluation): String = when {
        evaluation.problem != null -> "${evaluation.mode.name}:${evaluation.problem}"
        evaluation.hiddenBackingState != null -> "${evaluation.mode.name}:hidden=${evaluation.hiddenBackingState}"
        else -> evaluation.mode.name
    }

    override suspend fun catalogRows(database: String, table: String, tableUuid: String?): List<CatalogRow> {
        if (!catalogPresence.requireTrustworthy(database)) {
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
        val spreads = spreadsOf(scanned)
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
                val info = tableInfoOrRecordFailure(database, row, scannedMeta, spreads, failuresByDb) ?: continue
                tablesByDb[database]?.add(info)
            }
        }
        val presentCatalogDatabases = observeCatalogDatabases(catalogDatabases, failuresByDb)
        val listingsByDb = readCatalogListings(presentCatalogDatabases, failuresByDb)
        return buildWatchSnapshots(tablesByDb, listingsByDb, spreads, failuresByDb)
    }

    private suspend fun observeCatalogDatabases(
        listedCatalogDatabases: Set<String>,
        failuresByDb: MutableMap<String, Exception>,
    ): Set<String> {
        val present = linkedSetOf<String>()
        for (database in databases) {
            if (database in failuresByDb) continue
            try {
                if (catalogPresence.observe(database, database in listedCatalogDatabases)) {
                    present += database
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // One unreadable wow_catalog never stalls healthy databases.
                failure: Exception,
            ) {
                rethrowIfFatal(failure)
                failuresByDb[database] = failure
            }
        }
        return present
    }

    private suspend fun scanWatchTables(failuresByDb: MutableMap<String, Exception>): List<JsonNode> = try {
        rows(WATCH_TABLES_SQL, mapOf("databases" to databases))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Fall back per database so one broken db never stalls healthy ones.
        failure: Exception,
    ) {
        rethrowIfFatal(failure)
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
                rethrowIfFatal(dbFailure)
                failuresByDb[database] = dbFailure
                emptyList()
            }
        }
    }

    private fun buildWatchSnapshots(
        tablesByDb: Map<String, List<WarehouseTableInfo>>,
        listingsByDb: Map<String, Map<String, String>>,
        spreads: ClickHouseWarehouseSpreads,
        failuresByDb: Map<String, Exception>,
    ): Map<String, DatabaseWatchSnapshot> = databases.associateWith { database ->
        val failure = failuresByDb[database]
        if (failure != null) {
            DatabaseWatchSnapshot(emptyList(), emptyMap(), failure)
        } else {
            DatabaseWatchSnapshot(
                tables = tablesByDb[database].orEmpty(),
                changes = spreads.changesFor(database, listingsByDb),
            )
        }
    }

    private suspend fun tableInfoOrRecordFailure(
        database: String,
        row: JsonNode,
        scannedMeta: Map<Pair<String, String>, ScannedTableMeta>,
        spreads: ClickHouseWarehouseSpreads,
        failuresByDb: MutableMap<String, Exception>,
    ): WarehouseTableInfo? = try {
        tableInfoOf(database, row, scannedMeta, spreads)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // One failing table inspection never stalls healthy databases.
        failure: Exception,
    ) {
        rethrowIfFatal(failure)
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
                rethrowIfFatal(failure)
                failuresByDb[database] = failure
            }
        }
        return listingsByDb
    }

    override suspend fun sameRows(database: String, table: String): List<WarehouseTableName> =
        spreads().sameRows(WarehouseTableName(database, table))

    private suspend fun spreads(): ClickHouseWarehouseSpreads =
        spreadsOf(rows(ClickHouseMetadata.SPREAD_TABLES_SQL, mapOf("databases" to databases)))

    /** How the tables of [listed] have the rows of others, as `system.tables` shows them. */
    private fun spreadsOf(listed: List<JsonNode>): ClickHouseWarehouseSpreads = ClickHouseWarehouseSpreads(
        definitions = listed.mapNotNull(::definitionOf),
        databases = databases,
        knownTables = listed.map { WarehouseTableName(it.text("database"), it.text("name")) }.toSet(),
    )

    private fun definitionOf(row: JsonNode): WarehouseDefinition? {
        val table = WarehouseTableName(row.text("database"), row.text("name"))
        val engineFull = row.text("engine_full")
        return when (val engine = row.text("engine")) {
            DISTRIBUTED_ENGINE -> {
                val local = DistributedFinal.localTarget(table.database, engineFull, table.database, true)
                    ?.let { (localDb, localTable) -> WarehouseTableName(localDb, localTable) }
                WarehouseDefinition.ofDistributed(table, local, unreadDefinitions)
            }
            WarehouseDefinition.VIEW_ENGINE -> WarehouseDefinition.ofView(table, row.text("as_select"))
            WarehouseDefinition.MATERIALIZED_VIEW_ENGINE ->
                WarehouseDefinition.ofMaterializedView(table, row.text("create_table_query"), row.text("as_select"))
            else -> (DistributedFinal.evaluate(engine, engineFull) as? DistributedFinal.Verdict.Unsupported)
                ?.let { WarehouseDefinition(table, WarehouseDefinition.Kind.FORWARDING, emptySet(), it.reason) }
        }
    }

    private suspend fun queryCatalogRows(
        database: String,
        table: String,
        tableUuid: String?,
    ): List<CatalogRow> = withCatalogQuery(database) {
        val normalizedUuid = tableUuid?.takeIf(UUID_PATTERN::matches)
        val (sql, params) = if (normalizedUuid != null) {
            ClickHouseCatalogProtocol.catalogRowsByUuidSql(database) to
                mapOf("database" to database, "table" to table, "table_uuid" to normalizedUuid)
        } else {
            ClickHouseCatalogProtocol.catalogRowsSql(database) to
                mapOf("database" to database, "table" to table)
        }
        rows(sql, params).map(::catalogRowOf)
    }

    private suspend fun queryCatalogListing(database: String): Map<String, String> = withCatalogQuery(database) {
        rows(
            ClickHouseCatalogProtocol.catalogChangesSql(database),
            mapOf("database" to database),
        ).associate { row ->
            row.text("table") to
                listOf(row.text("written_at"), row.text("rows")).filter(String::isNotEmpty).joinToString("|")
        }
    }

    private suspend inline fun <T> withCatalogQuery(database: String, query: () -> T): T = try {
        query()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Any warehouse error invalidates cached catalog metadata.
        failure: Exception,
    ) {
        catalogPresence.invalidate(database)
        if (ClickHouseFailures.codeOf(failure) == ClickHouseFailures.ACCESS_DENIED_CODE) {
            throw ClickHouseCatalogPresence.hidden(database, failure)
        }
        throw failure
    }

    private fun isSourceTable(name: String, engine: String): Boolean =
        engine != WarehouseDefinition.MATERIALIZED_VIEW_ENGINE && name != CATALOG && !name.startsWith('.')

    private suspend fun rows(sql: String, parameters: Map<String, Any>): List<JsonNode> =
        ClickHouseDatasetWarehouse.readJsonRows(client, sql, parameters)

    private fun rethrowIfFatal(failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
    }

    override fun toString(): String = "ClickHouseWarehouseCatalog($connection, $databases)"

    internal companion object {
        /** The engine type of a ClickHouse connection. */
        const val ENGINE: String = "clickhouse"
        const val CATALOG: String = ClickHouseCatalog.TABLE
        const val FORMAT: Int = ClickHouseCatalog.FORMAT
        private const val DISTRIBUTED_ENGINE: String = "Distributed"
        private const val BACKING_META_SQL: String =
            "SELECT engine, engine_full, sorting_key FROM system.tables " +
                "WHERE database = {database:String} AND name = {table:String}"
        private val UUID_PATTERN: Regex =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        /** Lists every table the account may see, a source or not: what a view reads is traced through any of them. */
        private const val WATCH_TABLES_SQL: String =
            "SELECT database, name, toString(uuid) AS uuid, engine, " +
                "toString(metadata_modification_time) AS modified, toString(fingerprint) AS columns, " +
                "if(engine = '$DISTRIBUTED_ENGINE', engine_full, '') AS engine_full, comment, sorting_key, " +
                "${ClickHouseMetadata.VIEW_DEFINITION_COLUMNS} " +
                "FROM system.tables " +
                "LEFT JOIN (SELECT database AS col_database, table AS col_table, " +
                "cityHash64(arraySort(groupArray((position, name, type)))) AS fingerprint " +
                "FROM system.columns WHERE database IN {databases:Array(String)} GROUP BY database, table) AS columns " +
                "ON columns.col_database = system.tables.database AND columns.col_table = system.tables.name " +
                "WHERE database IN {databases:Array(String)} " +
                "ORDER BY database, name"

        /** How long a database's `wow_catalog` existence and trustworthiness check stays cached. */
        val DEFAULT_METADATA_TTL: Duration = Duration.ofMinutes(5)
        private val json: JsonMapper = JsonMapper.builder().build()
        private val logger = KotlinLogging.logger {}

        internal const val MAX_UNKNOWN_LEVELS: Int = 256

        /** The catalog sources whose unrecognized sensitivity level has already been warned of (bounded). */
        internal val unknownLevels: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** The sensitivity level for wire name [level]; any unrecognized level is read fail-closed as confidential. */
        fun levelOf(level: String, source: String = CATALOG): SensitivityLevel =
            WireNames.entryOf<SensitivityLevel>(level) ?: SensitivityLevel.CONFIDENTIAL.also {
                if (unknownLevels.size < MAX_UNKNOWN_LEVELS && unknownLevels.add(source)) {
                    logger.warn {
                        "An unrecognized sensitivity level in $CATALOG ($source) is not one this version of Wow " +
                            "knows: read as confidential, the strongest it enforces, masked and never compared."
                    }
                }
            }

        private fun JsonNode.text(name: String): String = get(name)?.asString().orEmpty()

        fun catalogRowOf(row: JsonNode): CatalogRow = ClickHouseCatalogRowParser.parse(row, json)
    }
}
