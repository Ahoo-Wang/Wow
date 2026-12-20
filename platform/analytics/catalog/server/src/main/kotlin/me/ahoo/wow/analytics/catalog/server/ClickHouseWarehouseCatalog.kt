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
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resumeWithException

/**
 * The [WarehouseCatalog] of a ClickHouse server, over the host's client-v2 [client]:
 *
 * - the sources are the tables and views of [databases] that `system.tables` lists, but for the materialized views
 *   (their data is in the tables they write `TO`), ClickHouse's dot-prefixed internal or temporary tables (such as
 *   `.inner.*`, `.inner_id.*`, `.tmp.inner_id.*`), and `wow_catalog` itself;
 * - a table's columns are `system.columns`', in order;
 * - the `wow_catalog` rows of a table are those of format 1 in its database's `wow_catalog`, the last each account
 *   wrote of one content ([lastRows]): a row written again is one row, and no account's row hides another's. A database
 *   without `wow_catalog` has none.
 *   Its rows are read only from a table whose `writer` is `MATERIALIZED currentUser()` on a `ReplacingMergeTree`,
 *   as the ClickHouse sink creates it: the column is what makes a row say who inserted it, which the trust rules
 *   read. A `wow_catalog` of another shape is refused, naming it ([catalogRows]).
 *
 * Each statement's result is read as `JSONEachRow` on [Dispatchers.IO], under settings that keep the ClickHouse user's
 * profile from leaving rows out, answering earlier ones or writing them otherwise ([READ]): a row left out may be the one
 * that says an access policy decides a table's rows.
 */
class ClickHouseWarehouseCatalog(
    private val client: Client,
    override val connection: String,
    override val databases: List<String>,
    private val metadataTtl: Duration = DEFAULT_METADATA_TTL,
    private val clock: () -> Long = System::nanoTime,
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
            get() = state == CatalogState.TRUSTWORTHY && OPTIONAL_ACCESS_COLUMNS.all { it in columns }
    }

    private data class TrustworthyCatalog(
        val columns: Set<String>,
        val fromCache: Boolean,
        val policyChecked: Boolean,
    )

    private val catalogStates = ConcurrentHashMap<String, CachedCatalogState>()
    private val observedChanges = ConcurrentHashMap<String, Map<String, String>>()
    private val observedMaxWrittenAt = ConcurrentHashMap<String, String>()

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
            "WHERE database = {database:String} AND $SOURCE_TABLES ORDER BY name",
        mapOf("database" to database),
    ).map {
        WarehouseTableInfo(it.text("name"), it.text("uuid"), it.text("engine"), it.text("modified"), it.text("columns"))
    }

    override suspend fun table(database: String, table: String): WarehouseTable? {
        val parameters = mapOf("database" to database, "table" to table)
        val info = rows(
            "SELECT toString(uuid) AS uuid, engine FROM system.tables " +
                "WHERE database = {database:String} AND name = {table:String} AND $SOURCE_TABLES",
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
        if (OPTIONAL_ACCESS_COLUMNS.all { it in check.columns }) {
            observedMaxWrittenAt.remove(database)
            return initial
        }
        val maxWrittenAt = initial.asSequence().map(CatalogRow::writtenAt).filter(String::isNotBlank).maxOrNull()
        val sawNewerWrite = recordNewerWrittenAt(database, maxWrittenAt)
        val hasPolicyRow = initial.any { it.access == POLICY_ACCESS }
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
        if (OPTIONAL_ACCESS_COLUMNS.all { it in refreshed.columns }) {
            observedMaxWrittenAt.remove(database)
        } else if (hasPolicyRow) {
            markPolicyChecked(database)
        }
        return if (optionalColumnsOf(refreshed.columns) != optionalColumnsOf(previousColumns)) {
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

    private suspend fun spreads(): List<Spread> = rows(
        "SELECT database, name, engine_full FROM system.tables " +
            "WHERE engine = 'Distributed' AND database IN {databases:Array(String)} ORDER BY database, name",
        mapOf("databases" to databases),
    ).mapNotNull { row ->
        val whole = WarehouseTableName(row.text("database"), row.text("name"))
        val local = DistributedTable.localOf(whole.database, row.text("engine_full"))
        if (local == null && unreadDefinitions.add("${whole.database}.${whole.table}")) {
            logger.warn {
                "The catalog cannot tell which table ${whole.database}.${whole.table} is over: what a wow_catalog row says " +
                    "of either holds for that one alone. Its reviewer has to look."
            }
        }
        local?.let { Spread(whole, it) }
    }

    /**
     * The rows of [database]'s `wow_catalog` with their [columns], the last written of each table, content and writer.
     * Not `FINAL`, which keeps one of each sorting key: a table the sink created before its key held the writer answers
     * with one account's row in place of another's. Of rows written at the same time, one that says a policy comes first,
     * and one that says the default rule last;
     * the rest of the order only makes the answer the same each time.
     */
    private fun lastRows(database: String, columns: String): String =
        "(SELECT $columns, $WRITER FROM ${identifier(database)}.$CATALOG WHERE `database` = {database:String} " +
            "ORDER BY written_at DESC, access = 'default', access = '', table_uuid, columns_hash " +
            "LIMIT 1 BY `table`, fingerprint, $WRITER)"

    private suspend fun queryCatalogRows(
        database: String,
        table: String,
        columns: Set<String>,
    ): List<CatalogRow> {
        val plain = (
            listOf(
                "`database`", "`table`", "role", "service", "context", "aggregate", "ownership", "tenant_column",
                "owner_column", "space_column", "sensitive", "`references`", "event_revisions", "fingerprint",
                "columns_hash", "access", DECLARED_PATHS,
            ) + optionalColumnsOf(columns)
            ).joinToString()
        return try {
            rows(
                "SELECT $plain, $WRITER, toString(c.table_uuid) AS table_uuid, toString(c.written_at) AS written_at " +
                    "FROM ${lastRows(database, "$plain, format, table_uuid, written_at")} AS c " +
                    // A table renamed since has its row under its old name, by the uuid it kept.
                    "WHERE format = $FORMAT AND (`table` = {table:String} OR " +
                    "c.table_uuid != toUUID('$NO_UUID') AND c.table_uuid IN (SELECT uuid FROM system.tables " +
                    "WHERE database = {database:String} AND name = {table:String}))",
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
    }

    override suspend fun catalogChanges(database: String): Map<String, String> {
        if (!hasCatalog(database)) {
            return emptyMap()
        }
        return try {
            val read = rows(
                // Every row counts, not the last alone: what one writer says of a table stands beside another's.
                "SELECT `table`, toString(max(written_at)) AS written_at, " +
                    "toString(sum(cityHash64(c.writer, c.fingerprint, c.access, c.written_at))) AS `rows` " +
                    "FROM ${lastRows(database, "`table`, fingerprint, access, written_at")} AS c GROUP BY `table`",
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
                "SELECT engine FROM system.tables WHERE database = {database:String} AND name = '$CATALOG'",
                mapOf("database" to database),
            ).firstOrNull()
            if (engineRow == null) {
                cacheState(database, CatalogState.ABSENT)
                return null
            }
            val engine = engineRow.text("engine")
            val columnRows = rows(
                "SELECT name, default_kind, default_expression FROM system.columns " +
                    "WHERE database = {database:String} AND table = '$CATALOG'",
                mapOf("database" to database),
            )
            val writer = columnRows.singleOrNull { it.text("name") == WRITER }
                ?: columnRows.singleOrNull { it.text("name").isEmpty() }
            val kind = writer?.text("default_kind").orEmpty()
            val expression = writer?.text("default_expression").orEmpty()
            check(engine.endsWith(REPLACING_ENGINE) && kind == MATERIALIZED && expression == WRITER_EXPRESSION) {
                val found = when {
                    writer == null -> "no `$WRITER` column"
                    kind.isEmpty() -> "a plain `$WRITER` column"
                    else -> "`$WRITER` $kind $expression"
                }
                "${identifier(database)}.$CATALOG is not read: the analytics catalog reads one whose `$WRITER` is " +
                    "`$MATERIALIZED $WRITER_EXPRESSION` on a $REPLACING_ENGINE, as the ClickHouse sink creates it, and " +
                    "this one has $found on $engine."
            }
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
                "SELECT name FROM system.tables WHERE database = {database:String} AND name = '$CATALOG'",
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

    private fun optionalColumnsOf(columns: Set<String>): List<String> =
        OPTIONAL_ACCESS_COLUMNS.filter { it in columns }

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
        const val CATALOG: String = "wow_catalog"
        const val FORMAT: Int = 1

        /** The uuid of every table of a database that gives its tables none. */
        private const val NO_UUID = "00000000-0000-0000-0000-000000000000"

        /** How long a database's `wow_catalog` existence and trustworthiness check stays cached. */
        val DEFAULT_METADATA_TTL: Duration = Duration.ofMinutes(5)
        private const val WRITER = "writer"
        private const val DECLARED_PATHS = "declared_paths"
        private const val ACCESS_ATTRIBUTES = "access_attributes"
        private const val ACCESS_POLICY_MODE = "access_policy_mode"
        private const val ACCESS_POLICY_DIGEST = "access_policy_digest"
        private const val ACCESS_POLICY_RULE = "access_policy_rule"
        private const val POLICY_ACCESS = "policy"
        private val OPTIONAL_ACCESS_COLUMNS: List<String> = listOf(
            ACCESS_ATTRIBUTES,
            ACCESS_POLICY_MODE,
            ACCESS_POLICY_DIGEST,
            ACCESS_POLICY_RULE,
        )

        /**
         * What every read sends, whatever the profile says: a read over a limit fails rather than answer part of the
         * rows, none is answered from the query cache, `FINAL` is asked for by no setting, no limit or filter is added,
         * and a tuple is written with its names, by which [catalogRowOf] reads it.
         */
        internal val READ: Map<String, String> = listOf(
            "read_overflow_mode",
            "read_overflow_mode_leaf",
            "group_by_overflow_mode",
            "sort_overflow_mode",
            "distinct_overflow_mode",
            "set_overflow_mode",
            "join_overflow_mode",
            "transfer_overflow_mode",
            "result_overflow_mode",
            "timeout_overflow_mode",
            "timeout_overflow_mode_leaf",
        ).associateWith { "throw" } + mapOf(
            "use_query_cache" to "0",
            "final" to "0",
            "limit" to "0",
            "offset" to "0",
            "additional_table_filters" to "{}",
            "additional_result_filter" to "",
            "output_format_json_named_tuples_as_objects" to "1",
        )
        private const val MATERIALIZED = "MATERIALIZED"
        private const val WRITER_EXPRESSION = "currentUser()"
        private const val REPLACING_ENGINE = "ReplacingMergeTree"
        private const val SOURCE_TABLES =
            "engine != 'MaterializedView' AND name != '$CATALOG' AND NOT startsWith(name, '.')"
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

        fun identifier(name: String): String = "`" + name.replace("\\", "\\\\").replace("`", "\\`") + "`"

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
            writer = row.text("writer"),
            access = row.text("access"),
            declaredPaths = row.required(DECLARED_PATHS).values().map { it.asString() },
            accessAttributes = row[ACCESS_ATTRIBUTES]?.values()?.map {
                SourceAccessAttribute(
                    name = it.text("name"),
                    type = it.text("type"),
                    multiple = it["multiple"]?.booleanValue() == true,
                )
            }.orEmpty(),
            accessPolicyMode = row.text(ACCESS_POLICY_MODE),
            accessPolicyDigest = row.text(ACCESS_POLICY_DIGEST),
            accessPolicyRule = row.text(ACCESS_POLICY_RULE),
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
