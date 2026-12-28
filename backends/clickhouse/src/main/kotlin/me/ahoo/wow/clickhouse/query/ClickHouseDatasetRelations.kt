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

package me.ahoo.wow.clickhouse.query

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.query.dataset.ExpiringSingleFlight
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import java.time.Duration

/**
 * Resolution of an aggregate's `_state` table associated with a dataset: either not applicable ([NotNeeded]),
 * readable with verified `FINAL` support ([Readable]), or unreadable at column level ([Hidden] — either hidden behind
 * `497 ACCESS_DENIED` with [Hidden.confirmedPresent] = false, or listed via `GRANT SHOW TABLES` alone with 0 visible
 * columns and [Hidden.confirmedPresent] = true).
 */
internal sealed interface StateRead {
    data object NotNeeded : StateRead

    class Readable(val table: ClickHouseTable) : StateRead

    data class Hidden(
        val database: String,
        val name: String,
        val confirmedPresent: Boolean = false,
    ) : StateRead
}

/**
 * Immutable snapshot of a dataset's resolved ClickHouse [table] together with its bound [access] `_state` and view
 * [backing] `_state` read states.
 */
internal class ClickHouseDatasetRelation(
    val table: ClickHouseTable,
    val access: StateRead = StateRead.NotNeeded,
    val backing: StateRead = StateRead.NotNeeded,
) {
    /** Any hidden backing or access `_state` recorded in this snapshot, preferring the view's direct [backing]. */
    val hidden: StateRead.Hidden?
        get() = backing as? StateRead.Hidden ?: access as? StateRead.Hidden
}

/**
 * Single-flight TTL cache of a dataset's immutable [ClickHouseDatasetRelation] shared by the schema adapter and query
 * backend, plus query-time ClickHouse error classification ([classify]).
 *
 * Caching the whole relation (including [StateRead.Hidden]) ensures a restricted reader querying a `DEFINER` view
 * probes the hidden `_state` at most once per [ttl]. A new grant takes effect within [ttl].
 *
 * A table that does not exist ([ClickHouseTableMissingException]) is remembered for `missingTtl` only: the queries of a
 * dataset whose table is not there yet fail closed without probing ClickHouse each time, and a table created since is
 * seen within `missingTtl`. No other failure is remembered, and a zero `missingTtl` remembers none.
 */
internal class ClickHouseDatasetRelations(
    private val dataset: DatasetName,
    ttl: Duration,
    private val clock: () -> Long = System::nanoTime,
    private val isSinkRemoved: suspend () -> Boolean = { false },
    private val missingTtl: Duration,
    private val load: suspend () -> ClickHouseDatasetRelation,
) {
    /** Remembers a missing table for [DEFAULT_MISSING_TTL], or for [ttl] when that is shorter. */
    constructor(
        dataset: DatasetName,
        ttl: Duration,
        clock: () -> Long = System::nanoTime,
        isSinkRemoved: suspend () -> Boolean = { false },
        load: suspend () -> ClickHouseDatasetRelation,
    ) : this(dataset, ttl, clock, isSinkRemoved, minOf(ttl, DEFAULT_MISSING_TTL), load)

    /** What a load found: the relation, or that the dataset's table does not exist. */
    private sealed interface CachedOutcome {
        class Present(val relation: ClickHouseDatasetRelation) : CachedOutcome

        class Missing(val database: String, val table: String, val readAtNanos: Long) : CachedOutcome
    }

    init {
        require(!missingTtl.isNegative) { "The TTL of a missing table is never negative." }
    }

    private val cache = ExpiringSingleFlight(ttl, clock, ::loadOutcome)

    /** The expired outcome last invalidated, by which the callers that found the same one share one reload. */
    private var invalidatedMissing: CachedOutcome.Missing? = null

    /**
     * Returns a fresh cached relation, coalescing concurrent loads via [ExpiringSingleFlight], or throws
     * [ClickHouseTableMissingException] while the table is remembered as missing.
     */
    suspend fun get(): ClickHouseDatasetRelation {
        var reloaded = false
        while (true) {
            when (val outcome = cache.get()) {
                is CachedOutcome.Present -> return outcome.relation
                is CachedOutcome.Missing -> {
                    // What the reload finds is this call's answer, however short the TTL is.
                    if (reloaded || clock() - outcome.readAtNanos < missingTtl.toNanos()) {
                        throw ClickHouseTableMissingException(outcome.database, outcome.table)
                    }
                    invalidateExpired(outcome)
                    reloaded = true
                }
            }
        }
    }

    private suspend fun loadOutcome(): CachedOutcome = try {
        CachedOutcome.Present(load())
    } catch (missing: ClickHouseTableMissingException) {
        if (!missingTtl.isPositive) throw missing
        CachedOutcome.Missing(missing.database, missing.table, clock())
    }

    private fun invalidateExpired(outcome: CachedOutcome.Missing) {
        synchronized(this) {
            if (invalidatedMissing !== outcome) {
                invalidatedMissing = outcome
                cache.invalidate()
            }
        }
    }

    /**
     * Classifies a ClickHouse query failure [error] against the [used] relation:
     * - [CancellationException]: always rethrown immediately.
     * - `497` (`ACCESS_DENIED`): returns 409 `sinkTableUnreadable` without re-reading; logs the denied object parsed
     *   from ClickHouse's message, else [used.hidden], else [used.table] (attaching [error] as the server log cause
     *   when the target could not be parsed).
     * - `60` (`UNKNOWN_TABLE`) or `81` (`UNKNOWN_DATABASE`): invalidates and re-reads; a missing/removed dataset table
     *   surfaces its own 409 or unavailable error, a missing backing `_state` or `Distributed` local target returns
     *   409 `sourceTableMissing`, an unconfirmed hidden `_state` returns 409 `sinkTableRemoved` if the Sink has
     *   advanced else `sinkTableUnreadable`, an intact `View`/`MaterializedView`/`Distributed` returns 409
     *   `sourceTableMissing`, and an intact plain table returns [error].
     * - Any other failure: returns [error] unchanged.
     */
    suspend fun classify(error: Throwable, used: ClickHouseDatasetRelation): Throwable {
        if (error is CancellationException) throw error
        return when {
            ClickHouseFailures.codeOf(error) == ClickHouseFailures.ACCESS_DENIED_CODE ->
                classifyAccessDenied(error, used)
            ClickHouseFailures.isMissingObject(error) -> classifyUnknownObject(error)
            else -> error
        }
    }

    private fun classifyAccessDenied(error: Throwable, used: ClickHouseDatasetRelation): Throwable {
        val parsed = parseAccessDeniedTarget(error)
        val (database, table) = parsed
            ?: used.hidden?.let { it.database to it.name }
            ?: (used.table.database to used.table.name)
        return QueryDatasetUnavailableException.sinkTableUnreadable(
            dataset,
            database,
            table,
            cause = if (parsed == null) error else null,
            requiredGrant = if (parsed == null) parseWildcardGrant(error) else null,
        )
    }

    private suspend fun classifyUnknownObject(error: Throwable): Throwable {
        cache.invalidate()
        val refreshed = try {
            get()
        } catch (unavailable: QueryDatasetUnavailableException) {
            return unavailable
        } catch (missing: ClickHouseTableMissingException) {
            return missing.unavailable()
        } catch (validation: QuerySchemaValidationException) {
            return validation
        }
        refreshed.hidden?.takeIf { !it.confirmedPresent }?.let { hidden ->
            return if (isSinkRemoved()) {
                QueryDatasetUnavailableException.sinkTableRemoved(
                    dataset,
                    hidden.database,
                    listOf(hidden.name),
                )
            } else {
                QueryDatasetUnavailableException.sinkTableUnreadable(
                    dataset,
                    hidden.database,
                    hidden.name,
                )
            }
        }
        val table = refreshed.table
        if (table.engine in INDIRECT_ENGINES) {
            return QueryDatasetUnavailableException.sourceTableMissing(
                dataset,
                table.database,
                table.name,
            )
        }
        return error
    }

    companion object {
        /** The longest a missing table is remembered, unless a caller says otherwise. */
        internal val DEFAULT_MISSING_TTL: Duration = Duration.ofSeconds(5)
        private const val HAVE_THE_GRANT = "have the grant"
        private const val MATERIALIZED_VIEW_ENGINE = "MaterializedView"
        private val WILDCARD_GRANT = Regex(
            """([A-Z][A-Z0-9_]*(?:\s+[A-Z][A-Z0-9_]*)*)\s+ON\s+(\*\.\*|[A-Za-z_][A-Za-z0-9_]*\.\*)""",
        )
        private val INDIRECT_ENGINES: Set<String> = setOf(
            ClickHouseQuerySchemaAdapter.VIEW_ENGINE,
            MATERIALIZED_VIEW_ENGINE,
            DistributedFinal.DISTRIBUTED,
        )

        /**
         * Extracts a wildcard privilege clause (`REMOTE ON *.*`, `SELECT ON db.*`) after `have the grant` in a
         * ClickHouse `ACCESS_DENIED` (497) message so server logs surface the missing privilege without logging raw
         * server error text.
         */
        internal fun parseWildcardGrant(error: Throwable): String? {
            val message = ClickHouseFailures.messageOf(error) ?: return null
            val start = message.indexOf(HAVE_THE_GRANT).takeIf { it >= 0 }?.plus(HAVE_THE_GRANT.length) ?: return null
            val match = WILDCARD_GRANT.find(message, start) ?: return null
            return "${match.groupValues[1]} ON ${match.groupValues[2]}"
        }

        /**
         * Extracts the `(database, table)` named after `ON` in a ClickHouse `ACCESS_DENIED` (497) message (supporting
         * bare, backtick-quoted, and double-quoted identifiers), or `null` when absent or wildcarded.
         */
        internal fun parseAccessDeniedTarget(error: Throwable): Pair<String, String>? =
            ClickHouseFailures.messageOf(error)?.let(::parseAccessDeniedTarget)

        internal fun parseAccessDeniedTarget(message: String): Pair<String, String>? {
            var search = message.indexOf(HAVE_THE_GRANT).let { if (it >= 0) it + HAVE_THE_GRANT.length else 0 }
            while (search < message.length) {
                val onIndex = message.indexOf("ON", search)
                if (onIndex < 0) return null
                search = onIndex + 2
                if (!isStandaloneOn(message, onIndex)) continue
                parseQualifiedTarget(message, skipWhitespace(message, search))?.let { return it }
            }
            return null
        }

        private fun isStandaloneOn(message: String, index: Int): Boolean =
            index > 0 && message[index - 1].isWhitespace() &&
                index + 2 < message.length && message[index + 2].isWhitespace()

        private fun skipWhitespace(text: String, start: Int): Int {
            var pos = start
            while (pos < text.length && text[pos].isWhitespace()) pos++
            return pos
        }

        private fun parseQualifiedTarget(text: String, start: Int): Pair<String, String>? {
            val (database, afterDb) = parseIdentifier(text, start) ?: return null
            if (afterDb >= text.length || text[afterDb] != '.') return null
            val (table, afterTable) = parseIdentifier(text, afterDb + 1) ?: return null
            if (afterTable < text.length && !isTargetBoundary(text[afterTable])) return null
            return (database to table).takeIf { database.isNotEmpty() && table.isNotEmpty() }
        }

        private fun parseIdentifier(text: String, start: Int): Pair<String, Int>? {
            if (start >= text.length) return null
            val ch = text[start]
            if (ch == '`' || ch == '"') {
                val out = StringBuilder()
                val end = ClickHouseSql.scanQuoted(text, start, out) ?: return null
                return out.toString() to (end + 1)
            }
            if (!isIdentStart(ch)) return null
            var pos = start + 1
            while (pos < text.length && isIdentPart(text[pos])) pos++
            return text.substring(start, pos) to pos
        }

        private fun isIdentStart(ch: Char): Boolean = ch == '_' || ch in 'a'..'z' || ch in 'A'..'Z'

        private fun isIdentPart(ch: Char): Boolean = isIdentStart(ch) || ch in '0'..'9'

        private fun isTargetBoundary(ch: Char): Boolean =
            ch.isWhitespace() || ch == '.' || ch == ',' || ch == ';' || ch == ')'
    }
}

/**
 * Reads a dataset's ClickHouse table, bound access `_state`, and `_state_flat` backing `_state` through
 * [ClickHouseExecutor.lookupTable], applying the three-valued [ObjectLookup] visibility rules once per load.
 */
internal class ClickHouseRelationReader(
    private val dataset: QueryDataset,
    private val storage: ClickHouseDatasetStorage,
    private val executor: ClickHouseExecutor,
    private val guard: ClickHouseSinkTableGuard,
    private val lineage: ClickHouseDatasetSources.SinkTableLineage? = null,
    private val access: ClickHouseDatasetAccess? = null,
    private val onBeforeRead: suspend () -> Unit = {},
) {
    suspend fun read(): ClickHouseDatasetRelation {
        onBeforeRead()
        val table = readDatasetTable()
        val accessState = readAccessState(table)
        val backingState = readBackingState(table)
        return ClickHouseDatasetRelation(table, accessState, backingState)
    }

    private suspend fun readDatasetTable(): ClickHouseTable {
        val table = lookupTableOrHidden(storage.database, storage.table, lineage?.type)
            ?.takeIf { it.columns.isNotEmpty() }
            // Hidden or GRANT SHOW TABLES alone (listed in system.tables with 0 columns in system.columns).
            ?: throw unreadableFailure(storage.database, storage.table)
        if (lineage != null) {
            guard.checkBackingTables(
                dataset.name,
                storage.database,
                lineage.type,
                lineage.alwaysBacking,
                lineage.historyBacking,
            )
        }
        return table
    }

    private suspend fun readAccessState(datasetTable: ClickHouseTable): StateRead {
        val binding = access ?: return StateRead.NotNeeded
        val db = binding.stateDatabase
        val stateName = binding.stateTableName
        val stateTable = if (binding.targetsState(storage.database, storage.table)) {
            datasetTable
        } else {
            lookupTableOrHidden(db, stateName, binding.aggregate)
                ?: return hiddenAccessState(binding, datasetTable, confirmedPresent = false)
        }
        stateTable.finalProblem()?.let { reason ->
            throw finalFailure(
                stateTable,
                "Dataset [${dataset.name}] cannot read access state table ${stateTable.qualifiedName} with FINAL: $reason.",
            )
        }
        checkAccessHistoryBacking(binding)
        return if (stateTable.columns.isEmpty()) {
            hiddenAccessState(binding, datasetTable, confirmedPresent = true)
        } else {
            StateRead.Readable(stateTable)
        }
    }

    private suspend fun checkAccessHistoryBacking(binding: ClickHouseDatasetAccess) {
        val db = binding.stateDatabase
        val historyBacking = listOf(
            ClickHouseSinkSchema.stateEventsOf(binding.aggregate),
            ClickHouseSinkSchema.stateViewOf(binding.aggregate),
        )
        val alreadyCheckedHistory = lineage != null &&
            lineage.type == binding.aggregate &&
            storage.database == db &&
            lineage.historyBacking.containsAll(historyBacking)
        if (!alreadyCheckedHistory) {
            guard.checkBackingTables(dataset.name, db, binding.aggregate, emptyList(), historyBacking)
        }
    }

    /**
     * Looks up [database].[table], returning `null` when [ObjectLookup.Hidden] (grant-denied). When the initial lookup
     * returns [ObjectLookup.Absent] and [ClickHouseSinkTableGuard.isSinkRemoved] is `true` for [aggregate], re-probes
     * ClickHouse once so a cold-start `prepare()` + checkpoint commit racing the initial probe heals instead of
     * raising a spurious `409` `sinkTableRemoved`.
     */
    private suspend fun lookupTableOrHidden(
        database: String,
        table: String,
        aggregate: AggregateType?,
    ): ClickHouseTable? {
        val resolved = when (val initial = executor.lookupTable(database, table)) {
            ObjectLookup.Absent -> {
                if (aggregate == null || !guard.isSinkRemoved(aggregate)) {
                    throw ClickHouseTableMissingException(database, table)
                }
                executor.lookupTable(database, table)
            }
            else -> initial
        }
        return when (resolved) {
            is ObjectLookup.Present -> resolved.value
            ObjectLookup.Hidden -> null
            ObjectLookup.Absent ->
                throw QueryDatasetUnavailableException.sinkTableRemoved(dataset.name, database, listOf(table))
        }
    }

    private fun unreadableFailure(database: String, table: String): QueryDatasetUnavailableException =
        QueryDatasetUnavailableException.sinkTableUnreadable(dataset.name, database, table)

    private fun hiddenAccessState(
        binding: ClickHouseDatasetAccess,
        datasetTable: ClickHouseTable,
        confirmedPresent: Boolean,
    ): StateRead.Hidden {
        if (!binding.hasInlinedAccess(datasetTable)) {
            throw QueryDatasetUnavailableException.sinkTableUnreadable(
                dataset.name,
                binding.stateDatabase,
                binding.stateTableName,
            )
        }
        if (!confirmedPresent) {
            ClickHouseDatasetAccess.warnDeferredFinalCheck(binding.stateDatabase, binding.stateTableName)
        }
        return StateRead.Hidden(binding.stateDatabase, binding.stateTableName, confirmedPresent)
    }

    private suspend fun readBackingState(datasetTable: ClickHouseTable): StateRead {
        if (datasetTable.engine != ClickHouseQuerySchemaAdapter.VIEW_ENGINE) return StateRead.NotNeeded
        val stateName = ClickHouseSinkSchema.backingStateOf(datasetTable.name) ?: return StateRead.NotNeeded
        if (access?.targetsState(storage.database, stateName) == true) return StateRead.NotNeeded
        val stateTable = when (val lookup = executor.lookupTable(storage.database, stateName)) {
            is ObjectLookup.Present -> lookup.value
            ObjectLookup.Absent -> throw QueryDatasetUnavailableException.sourceTableMissing(
                dataset.name,
                storage.database,
                datasetTable.name,
                missingSource = "${storage.database}.$stateName",
            )
            ObjectLookup.Hidden -> {
                ClickHouseDatasetAccess.warnDeferredFinalCheck(storage.database, stateName)
                return StateRead.Hidden(storage.database, stateName)
            }
        }
        stateTable.finalProblem()?.let { reason ->
            throw finalFailure(
                stateTable,
                "Dataset [${dataset.name}] reads view [${datasetTable.name}] whose backing $reason.",
            )
        }
        return StateRead.Readable(stateTable)
    }

    private fun finalFailure(
        stateTable: ClickHouseTable,
        message: String,
    ): Exception = stateTable.absentLocalTarget?.let { (localDb, localTable) ->
        QueryDatasetUnavailableException.sourceTableMissing(
            dataset.name,
            stateTable.database,
            stateTable.name,
            missingSource = "$localDb.$localTable",
        )
    } ?: QuerySchemaValidationException(message)
}
