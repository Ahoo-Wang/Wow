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
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resumeWithException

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

    override suspend fun tables(database: String): List<WarehouseTableInfo> = rows(
        "SELECT name, toString(uuid) AS uuid, engine, toString(metadata_modification_time) AS modified, " +
            "toString(fingerprint) AS columns FROM system.tables " +
            "LEFT JOIN (SELECT table, cityHash64(arraySort(groupArray((position, name, type)))) AS fingerprint " +
            "FROM system.columns WHERE database = {database:String} GROUP BY table) AS columns " +
            "ON columns.table = system.tables.name " +
            "WHERE database = {database:String} AND ${ClickHouseCatalogProtocol.SOURCE_TABLES_FILTER} ORDER BY name",
        mapOf("database" to database),
    ).map {
        WarehouseTableInfo(it.text("name"), it.text("uuid"), it.text("engine"), it.text("modified"), it.text("columns"))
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
        val scanned = rows(WATCH_TABLES_SQL, mapOf("databases" to databases))
        val tablesByDb = databases.associateWith { mutableListOf<WarehouseTableInfo>() }
        val catalogDatabases = linkedSetOf<String>()
        val spreads = mutableListOf<Spread>()
        scanned.forEach { row ->
            val database = row.text("database")
            val name = row.text("name")
            val engine = row.text("engine")
            if (name == CATALOG) {
                catalogDatabases += database
            } else if (isSourceTable(name, engine)) {
                tablesByDb[database]?.add(
                    WarehouseTableInfo(name, row.text("uuid"), engine, row.text("modified"), row.text("columns")),
                )
            }
            if (engine == DISTRIBUTED_ENGINE) {
                spreadOf(database, name, row.text("engine_full"))?.let(spreads::add)
            }
        }
        databases.forEach { database -> updateCatalogPresence(database, database in catalogDatabases) }
        val listingsByDb = HashMap<String, Map<String, String>>(catalogDatabases.size)
        val failuresByDb = HashMap<String, Exception>()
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
        return databases.associateWith { database ->
            val failure = failuresByDb[database]
            DatabaseWatchSnapshot(
                tables = tablesByDb[database].orEmpty(),
                changes = if (failure == null) changesFor(database, listingsByDb, spreads) else emptyMap(),
                failure = failure,
            )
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

    private suspend fun spreads(): List<Spread> = rows(
        "SELECT database, name, engine_full FROM system.tables " +
            "WHERE engine = '$DISTRIBUTED_ENGINE' AND database IN {databases:Array(String)} ORDER BY database, name",
        mapOf("databases" to databases),
    ).mapNotNull { row -> spreadOf(row.text("database"), row.text("name"), row.text("engine_full")) }

    private fun spreadOf(database: String, name: String, engineFull: String): Spread? {
        val whole = WarehouseTableName(database, name)
        val local = DistributedTable.localOf(whole.database, engineFull)
        if (local == null && unreadDefinitions.add("${whole.database}.${whole.table}")) {
            logger.warn {
                "The catalog cannot tell which table ${whole.database}.${whole.table} is over: what a wow_catalog row says " +
                    "of either holds for that one alone. Its reviewer has to look."
            }
        }
        return local?.let { Spread(whole, it) }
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
            changesFor(database, mapOf(database to listing), spreads())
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

    private fun changesFor(
        database: String,
        listingsByDb: Map<String, Map<String, String>>,
        spreads: List<Spread>,
    ): Map<String, String> {
        val listing = listingsByDb[database].orEmpty()
        // What changes of the rows of a table changes what is said of each one that has the same rows.
        val linked = spreads.flatMap { listOf(it.whole, it.local) }.filter { it.database == database }.distinct()
        val said = linked.associate { table ->
            table.table to sameRows(table, spreads).mapNotNull { other ->
                val token = listingsByDb[other.database]?.get(other.table) ?: return@mapNotNull null
                if (other.database == database) "${other.table}=$token" else "${other.database}.${other.table}=$token"
            }.sorted()
        }.filterValues { it.isNotEmpty() }
        return listing + said.mapValues { (table, others) -> (listOfNotNull(listing[table]) + others).joinToString("|") }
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
        private const val DISTRIBUTED_ENGINE: String = "Distributed"
        private const val MATERIALIZED_VIEW_ENGINE: String = "MaterializedView"
        private val UUID_PATTERN: Regex =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        private const val WATCH_TABLES_SQL: String =
            "SELECT database, name, toString(uuid) AS uuid, engine, " +
                "toString(metadata_modification_time) AS modified, toString(fingerprint) AS columns, " +
                "if(engine = '$DISTRIBUTED_ENGINE', engine_full, '') AS engine_full " +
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
            columns = row[ClickHouseCatalog.TABLE_COLUMNS]?.values()?.map {
                SourceColumn(it.text("name"), it.text("type"))
            }.orEmpty(),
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
