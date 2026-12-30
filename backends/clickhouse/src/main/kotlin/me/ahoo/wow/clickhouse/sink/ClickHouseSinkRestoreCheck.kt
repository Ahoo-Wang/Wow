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
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.FinalReads
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.SinkCheckpoints
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/**
 * Thrown by [ClickHouseSinkRestoreCheck.requireAligned] when an existing ClickHouse sink table (`_state_events` or
 * `_state`) holds a stream the event log does not hold (the log was restored to an earlier backup while ClickHouse
 * kept later or diverged commits).
 *
 * Subclasses [StorageUnavailableException] so sink writes classify it as systemic (pausing without parking aggregates),
 * while keeping a distinct class name so `SinkPreparationLifecycle` records it in health and logs the refusal even
 * after a preceding ClickHouse outage recorded [StorageUnavailableException].
 */
internal class ClickHouseStateAheadException(message: String) : StorageUnavailableException(message)

/** Sampled newest row from a ClickHouse sink table (`_state_events` or `_state`). */
internal data class SampledStateRow(
    val tenantId: String,
    val aggregateId: String,
    val version: Int,
    val commandId: String,
    val commitTime: Long,
)

/**
 * Startup and preparation check proving existing ClickHouse sink tables (`_state_events` when history is enabled, plus
 * `_state`) are not ahead of a restored event log (#10329): runs a two-step read-only probe (`count()` +
 * `max(commit_time)` — plain aggregates so ClickHouse answers `_state_events` from `_minmax_count_projection`, whereas
 * `maxOrNull` would scan the column — then the newest row at/above that timestamp ordered by
 * `commit_time DESC, version DESC LIMIT 1`) and verifies the log holds that exact stream
 * (`ref`, `version`, `commandId`, `commitTime`) via [SinkCheckpoints.holds].
 *
 * Once a table is confirmed empty or aligned, it is remembered so [requireAligned] avoids re-probing it; if startup
 * could not decide (ClickHouse or log unreachable, table missing, startup execution timeout, or `SELECT` denied), it
 * stays unverified so [requireAligned] checks inside [ClickHouseSink.prepare] before writes land. Under `ddl=none`,
 * missing tables throttle re-probing to [ClickHouseSink.DEFAULT_RECHECK], and undecidable tables (`497 ACCESS_DENIED`,
 * a profile's limit on what a statement reads, or incompatible operator-managed columns) are logged once, surfaced via
 * [healthIssues], and settled so healthy writes proceed. A limit on time or memory settles nothing: [requireAligned]
 * fails the write, and the next one probes again.
 */
internal class ClickHouseSinkRestoreCheck(
    private val schema: ClickHouseSinkSchema,
    private val statements: ClickHouseStatements,
    private val ddl: Ddl,
    private val sinkCheckpoints: SinkCheckpoints?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Tables to probe in order: partition-pruned `_state_events` first when history is enabled, then `_state`. */
    val probeTables: List<String> =
        if (schema.aggregate.history) listOf(schema.stateEvents, schema.state) else listOf(schema.state)

    private val verifiedTables = ConcurrentHashMap.newKeySet<String>()
    private val settledUncheckable = ConcurrentHashMap<String, String>()
    private val healthReasons = ConcurrentHashMap<String, String>()
    private val loggedWarnings = ConcurrentHashMap.newKeySet<Pair<String, String>>()

    @Volatile
    private var loggedRefusal = false

    @Volatile
    private var missingCheckedAt: Long? = null

    /** Whether every probe table is already verified or settled as uncheckable (or no host checkpoints exist). */
    val isSettled: Boolean
        get() = sinkCheckpoints == null ||
            probeTables.all { it in verifiedTables || settledUncheckable.containsKey(it) }

    /** Whether `ddl=none` should run [requireAligned] now (throttled when tables were recently observed missing). */
    fun isDue(recheckEvery: Duration, force: Boolean = false): Boolean {
        if (isSettled) return false
        if (force) return true
        val checkedAt = missingCheckedAt ?: return true
        return clock() - checkedAt >= recheckEvery.inWholeMilliseconds
    }

    /** Non-readiness health details when one or more probe tables could not be checked; empty when healthy. */
    fun healthIssues(): Map<String, Any?> {
        if (healthReasons.isEmpty()) return emptyMap()
        val snapshot = healthReasons.toSortedMap()
        val uniqueReasons = snapshot.values.distinct()
        return mapOf(
            RESTORE_CHECK_ISSUE to linkedMapOf<String, Any?>(
                "database" to schema.database,
                "tables" to snapshot.keys.toList(),
                "reason" to if (uniqueReasons.size == 1) uniqueReasons.single() else snapshot,
            ),
        )
    }

    suspend fun refusal(snapshot: TableMetadataSnapshot? = null): String? {
        if (sinkCheckpoints == null || probeTables.all { it in verifiedTables }) {
            return null
        }
        val pending = probeTables.filter { it !in verifiedTables }
        val resolved = snapshot?.takeIf { s -> pending.all { it in s.queried } }
            ?: loadSnapshot(pending, settle = false)
            ?: return null
        for (table in pending) {
            val outcome = checkTable(
                table = table,
                snapshot = resolved,
                settleUncheckable = false,
                maxExecutionTimeSeconds = STARTUP_MAX_EXECUTION_TIME_SECONDS,
            )
            if (outcome is TableOutcome.Refused) {
                return outcome.reason
            }
        }
        return null
    }

    suspend fun requireAligned(
        snapshot: TableMetadataSnapshot? = null,
        onlyTables: Set<String>? = null,
    ) {
        if (sinkCheckpoints == null) return
        val pending = pendingTables(onlyTables)
        if (pending.isEmpty()) return
        // The throttle is for tables this check finds missing. One that fails or refuses leaves none: the next write
        // checks again, also where an earlier check had found tables missing that exist by now.
        missingCheckedAt = null
        val resolved = snapshot?.takeIf { s -> pending.all { it in s.queried } }
            ?: loadSnapshot(pending, settle = true)
            ?: return
        var anyMissing = false
        for (table in pending) {
            when (val outcome = checkTable(table, resolved, settleUncheckable = true, maxExecutionTimeSeconds = null)) {
                TableOutcome.Verified, TableOutcome.Uncheckable -> Unit
                TableOutcome.Missing -> anyMissing = true
                is TableOutcome.Refused -> failAhead(outcome.reason)
            }
        }
        if (anyMissing && !isSettled) missingCheckedAt = clock()
    }

    private fun pendingTables(onlyTables: Set<String>?): List<String> = probeTables.filter { table ->
        (onlyTables == null || table in onlyTables) &&
            table !in verifiedTables &&
            !settledUncheckable.containsKey(table)
    }

    private fun failAhead(reason: String): Nothing {
        if (!loggedRefusal) {
            loggedRefusal = true
            log.error { reason }
        }
        throw ClickHouseStateAheadException(reason)
    }

    private suspend fun loadSnapshot(tables: List<String>, settle: Boolean): TableMetadataSnapshot? = try {
        statements.snapshot(schema.database, tables)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Only ACCESS_DENIED (497) degrades to select-denied.
        failure: Exception,
    ) {
        if (ClickHouseFailures.codeOf(failure) == ClickHouseFailures.ACCESS_DENIED_CODE) {
            tables.forEach { recordUncheckable(it, REASON_SELECT_DENIED, settle, failure) }
            return null
        }
        throw failure
    }

    private suspend fun checkTable(
        table: String,
        snapshot: TableMetadataSnapshot,
        settleUncheckable: Boolean,
        maxExecutionTimeSeconds: Int?,
    ): TableOutcome {
        val checkpoints = sinkCheckpoints ?: return TableOutcome.Verified
        if (snapshot.comment(table) == null) {
            return when (statements.tableExists(schema.database, table)) {
                ObjectLookup.Absent -> TableOutcome.Missing
                ObjectLookup.Hidden -> {
                    recordUncheckable(table, REASON_SELECT_DENIED, settleUncheckable, null)
                    TableOutcome.Uncheckable
                }
                is ObjectLookup.Present -> probeTable(table, checkpoints, settleUncheckable, maxExecutionTimeSeconds)
            }
        }
        val columns = snapshot.columns(table)
        if (columns.isNotEmpty() && !hasCompatibleProbeColumns(columns)) {
            if (!ddl.checks) {
                recordUncheckable(table, REASON_SCHEMA_UNCHECKABLE, settleUncheckable, null)
            }
            return TableOutcome.Uncheckable
        }
        return probeTable(table, checkpoints, settleUncheckable, maxExecutionTimeSeconds)
    }

    private suspend fun probeTable(
        table: String,
        checkpoints: SinkCheckpoints,
        settleUncheckable: Boolean,
        maxExecutionTimeSeconds: Int?,
    ): TableOutcome {
        val newest = try {
            statements.newestStateRow(schema.database, table, maxExecutionTimeSeconds)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Classify tolerated ClickHouse codes; rethrow all others.
            failure: Exception,
        ) {
            return handleProbeFailure(table, failure, settleUncheckable)
        }
        if (newest == null) {
            markVerified(table)
            return TableOutcome.Verified
        }
        val ref = schema.type.ref(newest.tenantId, newest.aggregateId)
        val held = checkpoints.holds(ref, newest.version, newest.commandId, newest.commitTime)
        if (held != false) {
            markVerified(table)
            return TableOutcome.Verified
        }
        verifiedTables.remove(table)
        val fullTable = "${schema.database}.$table"
        return TableOutcome.Refused(
            "The ClickHouse sink table [$fullTable] of ${schema.type} holds stream $ref@${newest.version} " +
                "(commitTime=${newest.commitTime}), which the event log does not hold: the log was restored to an " +
                "earlier backup while ClickHouse kept later or diverged commits. They hold nothing the log cannot " +
                "rebuild: drop the aggregate's ClickHouse tables and views, and raise the Sink's generation " +
                "(wow.clickhouse.sink.generation, or its store's sink.generation), then restart the nodes to fill " +
                "them again from the log.",
        )
    }

    private fun handleProbeFailure(table: String, failure: Exception, settleUncheckable: Boolean): TableOutcome {
        val code = ClickHouseFailures.codeOf(failure)
        if (code == ClickHouseFailures.ACCESS_DENIED_CODE) {
            recordUncheckable(table, REASON_SELECT_DENIED, settleUncheckable, failure)
            return TableOutcome.Uncheckable
        }
        if (code != null && failure !is StorageUnavailableException && code in RESOURCE_LIMIT_CODES) {
            if (settleUncheckable) {
                settleResourceLimit(table, code, failure)
            } else {
                val startupKey = if (code == TIMEOUT_EXCEEDED_CODE) {
                    WARNING_STARTUP_TIMEOUT
                } else {
                    WARNING_STARTUP_RESOURCE_LIMIT
                }
                warnOnce(table, startupKey, failure)
            }
            return TableOutcome.Uncheckable
        }
        if (!ddl.checks && code in SCHEMA_MISMATCH_CODES) {
            recordUncheckable(table, REASON_SCHEMA_UNCHECKABLE, settleUncheckable, failure)
            return TableOutcome.Uncheckable
        }
        throw failure
    }

    /**
     * Settles [table] as uncheckable when the probe passed a limit on what a statement may read ([SIZE_LIMIT_CODES]),
     * which it passes again however often it runs. A limit on its time or memory ([TRANSIENT_LIMIT_CODES]) says how busy
     * ClickHouse was, not what the table holds: settled, one slow moment would let every later write into a table that
     * is ahead of a restored log, so the write fails instead and the next one probes again.
     */
    private fun settleResourceLimit(table: String, code: Int, failure: Exception) {
        if (code in SIZE_LIMIT_CODES) {
            recordUncheckable(table, REASON_RESOURCE_LIMIT, settle = true, failure)
            return
        }
        throw StorageUnavailableException(
            "The ClickHouse restored-log check on [${schema.database}.$table] of ${schema.type} hit a time or memory " +
                "limit (code $code) before it could tell whether the table is ahead of the event log; nothing is " +
                "written until it can, and the next write checks again. If it keeps failing, raise " +
                "max_execution_time, max_memory_usage and max_memory_usage_for_user of the Sink's account.",
            failure,
        )
    }

    private fun markVerified(table: String) {
        verifiedTables.add(table)
        settledUncheckable.remove(table)
        healthReasons.remove("${schema.database}.$table")
    }

    private fun recordUncheckable(table: String, reason: String, settle: Boolean, failure: Exception?) {
        healthReasons["${schema.database}.$table"] = reason
        if (settle) {
            settledUncheckable[table] = reason
        }
        warnOnce(table, reason, failure)
    }

    private fun warnOnce(table: String, reason: String, failure: Exception?) {
        if (loggedWarnings.add(table to reason)) {
            val message = when (reason) {
                WARNING_STARTUP_TIMEOUT ->
                    "The ClickHouse restored-log check on ${schema.database}.$table could not finish within " +
                        "${STARTUP_MAX_EXECUTION_TIME_SECONDS}s at startup; it will be checked again before the " +
                        "first write for ${schema.type}."
                WARNING_STARTUP_RESOURCE_LIMIT ->
                    "The ClickHouse restored-log check on ${schema.database}.$table hit a ClickHouse resource limit " +
                        "at startup; it will be checked again before the first write for ${schema.type}."
                else -> {
                    val detail = when (reason) {
                        REASON_SELECT_DENIED -> "lacks SELECT privilege on"
                        REASON_RESOURCE_LIMIT -> "hit a ClickHouse resource limit probing"
                        else -> "found incompatible probe columns on"
                    }
                    "The ClickHouse restored-log check $detail ${schema.database}.$table; " +
                        "skipping restore verification for ${schema.type}."
                }
            }
            val cause = failure?.let { err ->
                val code = ClickHouseFailures.codeOf(err)?.let { ", code=$it" }.orEmpty()
                " (cause=${err::class.simpleName}$code)"
            }.orEmpty()
            log.warn { "$message$cause" }
        }
    }

    private sealed interface TableOutcome {
        data object Verified : TableOutcome
        data object Missing : TableOutcome
        data object Uncheckable : TableOutcome
        data class Refused(val reason: String) : TableOutcome
    }

    internal companion object {
        const val RESTORE_CHECK_ISSUE: String = "restoreCheck"
        const val REASON_SELECT_DENIED: String = "select-denied"
        const val REASON_RESOURCE_LIMIT: String = "resource-limit"
        const val REASON_SCHEMA_UNCHECKABLE: String = "schema-uncheckable"
        const val STARTUP_MAX_EXECUTION_TIME_SECONDS: Int = 5
        private const val WARNING_STARTUP_TIMEOUT: String = "startup-timeout"
        private const val WARNING_STARTUP_RESOURCE_LIMIT: String = "startup-resource-limit"
        private const val TIMEOUT_EXCEEDED_CODE: Int = 159

        /** Exact column names and ClickHouse types required for the two-step restore probe. */
        val PROBE_COLUMNS: Map<String, String> = mapOf(
            "tenant_id" to "String",
            "aggregate_id" to "String",
            "version" to "UInt32",
            "command_id" to "String",
            "commit_time" to "DateTime64(3, 'UTC')",
        )

        /** Limits on what a statement may read, which the probe of the same table passes every time. */
        val SIZE_LIMIT_CODES: Set<Int> = setOf(
            158, // TOO_MANY_ROWS
            307, // TOO_MANY_BYTES
            396, // TOO_MANY_ROWS_OR_BYTES
        )

        /** Limits on a statement's time and memory, which it passes or keeps by what else ClickHouse runs. */
        val TRANSIENT_LIMIT_CODES: Set<Int> = setOf(
            TIMEOUT_EXCEEDED_CODE, // TIMEOUT_EXCEEDED
            160, // TOO_SLOW
            241, // MEMORY_LIMIT_EXCEEDED (server total-memory 241 is already translated to StorageUnavailableException)
        )

        /** Per-query / per-user ClickHouse resource-limit codes tolerated on the restore probes of a startup. */
        val RESOURCE_LIMIT_CODES: Set<Int> = SIZE_LIMIT_CODES + TRANSIENT_LIMIT_CODES

        /** ClickHouse error codes indicating an operator-managed `ddl=none` table lacks expected probe columns/types. */
        val SCHEMA_MISMATCH_CODES: Set<Int> = setOf(
            43, // ILLEGAL_TYPE_OF_ARGUMENT
            47, // UNKNOWN_IDENTIFIER
        )

        /**
         * Settings of the restore probes, from no stale replica ([FinalReads.FRESH_REPLICA_SETTINGS]): one that lags may
         * lack the newest row, the one a restored event log no longer holds.
         */
        val RESTORE_CHECK_SETTINGS: Map<String, String> = FinalReads.BASE + FinalReads.FRESH_REPLICA_SETTINGS + mapOf(
            "final" to "0",
            "skip_unavailable_shards" to "0",
            "additional_result_filter" to "",
            "force_primary_key" to "0",
            "force_index_by_date" to "0",
            "force_optimize_skip_unused_shards" to "0",
            "output_format_json_quote_64bit_integers" to "0",
            "cancel_http_readonly_queries_on_client_close" to "1",
        )

        private val log = KotlinLogging.logger {}

        fun settingsOf(maxExecutionTimeSeconds: Int?): Map<String, String> =
            if (maxExecutionTimeSeconds == null) {
                RESTORE_CHECK_SETTINGS
            } else {
                RESTORE_CHECK_SETTINGS + ("max_execution_time" to maxExecutionTimeSeconds.toString())
            }

        fun hasCompatibleProbeColumns(columns: List<ClickHouseColumn>): Boolean {
            val byName = columns.associateBy { it.name }
            return PROBE_COLUMNS.all { (name, type) -> byName[name]?.type == type }
        }

        fun maxCommitTimeSql(database: String, name: String): String {
            val qualified = ClickHouseSql.qualified(database, name)
            return "SELECT count() AS `row_count`, toUnixTimestamp64Milli(max(`commit_time`)) AS `max_commit_time_ms` " +
                "FROM $qualified"
        }

        fun newestRowAtSql(database: String, name: String): String {
            val qualified = ClickHouseSql.qualified(database, name)
            return "SELECT `tenant_id`, `aggregate_id`, `version`, `command_id`, " +
                "toUnixTimestamp64Milli(`commit_time`) AS `commit_time_ms` " +
                "FROM $qualified WHERE `commit_time` >= fromUnixTimestamp64Milli({maxMs:Int64}, 'UTC') " +
                "ORDER BY `commit_time` DESC, `version` DESC LIMIT 1"
        }

        fun parseMaxCommitTime(row: ObjectNode, table: String): Long? {
            val countNode = row.get("row_count")
            check(countNode != null && countNode.isIntegralNumber) {
                "The max commit_time probe in [$table] lacks integer row_count."
            }
            if (countNode.longValue() <= 0L) return null
            val maxNode = row.get("max_commit_time_ms")
            check(maxNode != null && maxNode.isIntegralNumber) {
                "The max commit_time probe in [$table] lacks integer max_commit_time_ms."
            }
            return maxNode.longValue()
        }

        fun parseNewestStateRow(row: ObjectNode, table: String): SampledStateRow {
            val tenantId = requireText(row, "tenant_id", table)
            val aggregateId = requireText(row, "aggregate_id", table)
            val commandId = requireText(row, "command_id", table)
            val versionNode = row.get("version")
            check(versionNode != null && versionNode.isIntegralNumber && versionNode.canConvertToInt()) {
                "The newest state row in [$table] lacks integer version."
            }
            val commitTimeNode = row.get("commit_time_ms")
            check(commitTimeNode != null && commitTimeNode.isIntegralNumber) {
                "The newest state row in [$table] lacks integer commit_time_ms."
            }
            return SampledStateRow(
                tenantId = tenantId,
                aggregateId = aggregateId,
                version = versionNode.intValue(),
                commandId = commandId,
                commitTime = commitTimeNode.longValue(),
            )
        }

        private fun requireText(row: ObjectNode, field: String, table: String): String {
            val node = row.get(field)
            check(node != null && node.isString) {
                "The newest state row in [$table] lacks string $field."
            }
            return node.stringValue()
        }
    }
}
