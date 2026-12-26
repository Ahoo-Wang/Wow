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
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import java.util.concurrent.ConcurrentHashMap

/**
 * Validates a [ClickHouseSink]'s tables, views, formats, engines, TTLs and flat-view lineage against [schema] using a
 * batched [TableMetadataSnapshot] (and comment format checks under `ddl=none`).
 */
internal class ClickHouseSinkValidator(
    private val schema: ClickHouseSinkSchema,
    private val statements: ClickHouseStatements,
    private val additiveCatalogColumns: List<ClickHouseColumn>,
) {
    /** Whether the flat view was seen as a newer writer's already, so the benign warning logs once. */
    @Volatile
    private var superseded = false

    /** Last logged missing-column repair `(missingColumns, repairSql)` for a superseded flat view. */
    @Volatile
    private var lastSupersededRepair: Pair<List<String>, String>? = null

    /** Health details for a superseded flat view lacking expected columns; null when none are missing. */
    @Volatile
    private var flatViewIssue: Map<String, Any?>? = null

    /**
     * Clusters where this Sink previously observed local `_local` or MV evidence in `system.tables`, consulted only when
     * the current snapshot has no local evidence and [ClickHouseStatements.hasLocalShard] returns `null` (unavailable).
     */
    private val observedLocalClusters = ConcurrentHashMap.newKeySet<String>()

    fun healthIssues(): Map<String, Any?> = flatViewIssue?.let { mapOf(ClickHouseSink.FLAT_VIEW_ISSUE to it) } ?: emptyMap()

    /**
     * Refuses preparation or writes when any table or materialized view holding log rows (everything in
     * [ClickHouseSinkSchema.expected] except `_state_flat`, which holds no rows of its own), or the concrete local
     * target of a `Distributed` table among them, is missing while a checkpoint of this sink generation ([processor])
     * has already advanced past `0`: the destination was removed under the sink and must not be recreated empty. Reuses
     * [snapshot] when provided so steady-state preparation issues no extra metadata queries; any object absent from
     * [snapshot] (or a `Distributed` table's unresolved local target on an initiator that is itself a local shard of
     * the cluster) is verified via [ClickHouseStatements.tableExists] (`EXISTS TABLE`), where `ACCESS_DENIED` (497)
     * counts as present so a least-privilege account does not treat grant-hidden tables as removed. Shard membership is
     * inferred first from local `system.tables` evidence in [snapshot] (any resolved `_local` target or local
     * `_state_mv`/`_events_mv` view), falling back to [ClickHouseStatements.hasLocalShard] (`system.clusters` /
     * `system.macros`) only when no local evidence exists. On coordinator-only nodes (`is_local = 0`), local absence is
     * not treated as removed; when [cause] carries a ClickHouse `60`, `81`, or all-missing-table `279` error from a
     * remote shard, the missing table/database named in [cause] is matched against expected and `Distributed` local
     * targets.
     */
    suspend fun checkNotRemoved(
        processor: String,
        sinkCheckpoints: SinkCheckpoints?,
        cause: Throwable? = null,
        snapshot: TableMetadataSnapshot? = null,
    ) {
        if (sinkCheckpoints == null) return
        val expectedNames = schema.expected
            .filter { it.name != schema.stateFlat }
            .map { it.name }
        val resolved = snapshot ?: statements.snapshot(schema.database, expectedNames)
        recordLocalClusters(expectedNames, resolved)
        val missing = LinkedHashSet<String>()
        if (cause != null) {
            missing += ClickHouseMissingObjects.matchCause(cause, schema, expectedNames, resolved)
        }
        val localShardCache = HashMap<String, Boolean>()
        suspend fun isLocalShard(cluster: String): Boolean =
            localShardCache.getOrPut(cluster) {
                if (hasLocalEvidence(cluster, expectedNames, resolved)) {
                    true
                } else {
                    statements.hasLocalShard(cluster) ?: (cluster in observedLocalClusters)
                }
            }

        for (name in expectedNames) {
            missingDestination(name, resolved, ::isLocalShard)?.let { missing += it }
        }
        if (missing.isEmpty()) return
        if (sinkCheckpoints.hasAdvanced(schema.type, processor)) {
            throw SinkDestinationRemovedException(
                "The ClickHouse sink destination(s) of ${schema.type} in ${schema.database} were removed " +
                    "(${missing.joinToString(", ")}) after checkpoints of $processor advanced past 0, and are not " +
                    "recreated empty. Raise the sink generation (wow.clickhouse.sink.generation) and restart the " +
                    "nodes to fill the warehouse again from the log.",
                cause,
            )
        }
    }

    private suspend fun missingDestination(
        name: String,
        snapshot: TableMetadataSnapshot,
        isLocalShard: suspend (String) -> Boolean,
    ): String? {
        val presentInSnapshot = name in snapshot.queried && snapshot.comment(name) != null
        if (!presentInSnapshot) {
            if (isShardOnlyView(name, snapshot, isLocalShard)) return null
            return if (statements.tableExists(schema.database, name) == ObjectLookup.Absent) name else null
        }
        val target = snapshot.distributedTarget(name) ?: return null
        if (isLocalPresentInSnapshot(name, target, snapshot) || !isLocalShard(target.cluster)) return null
        return if (statements.tableExists(target.database, target.table) == ObjectLookup.Absent) {
            "$name -> ${target.database}.${target.table}"
        } else {
            null
        }
    }

    private fun isLocalPresentInSnapshot(
        name: String,
        target: DistributedTarget,
        snapshot: TableMetadataSnapshot,
    ): Boolean = snapshot.engine(name)?.table != null ||
        (
            target.database == schema.database &&
                target.table in snapshot.queried &&
                snapshot.comment(target.table) != null
            )

    private fun recordLocalClusters(expectedNames: List<String>, snapshot: TableMetadataSnapshot) {
        val clusters = expectedNames.mapNotNullTo(LinkedHashSet()) { snapshot.distributedTarget(it)?.cluster }
        for (cluster in clusters) {
            if (hasLocalEvidence(cluster, expectedNames, snapshot)) {
                observedLocalClusters += cluster
            }
        }
    }

    private fun hasLocalEvidence(
        cluster: String,
        expectedNames: List<String>,
        snapshot: TableMetadataSnapshot,
    ): Boolean {
        val anyResolvedLocal = expectedNames.any { name ->
            val target = snapshot.distributedTarget(name)
            target?.cluster == cluster && isLocalPresentInSnapshot(name, target, snapshot)
        }
        if (anyResolvedLocal) return true
        val baseCluster = snapshot.distributedTarget(schema.stateEvents)?.cluster
        if (baseCluster != cluster) return false
        return listOf(schema.stateView, schema.eventsView).any { view ->
            view in snapshot.queried && snapshot.comment(view) != null
        }
    }

    private suspend fun isShardOnlyView(
        name: String,
        snapshot: TableMetadataSnapshot,
        isLocalShard: suspend (String) -> Boolean,
    ): Boolean {
        if (name != schema.stateView && name != schema.eventsView) return false
        val baseTarget = snapshot.distributedTarget(schema.stateEvents) ?: return false
        return !isLocalShard(baseTarget.cluster)
    }

    /** The lineage of the flat view as its comment keeps it; empty when there is no view. */
    fun lineage(snapshot: TableMetadataSnapshot): FlatLineage =
        FlatLineage.of(snapshot.comment(schema.stateFlat))

    /** Refuses any expected table or view whose comment declares a format other than [ClickHouseSinkSchema.FORMAT]. */
    suspend fun checkFormats(): TableMetadataSnapshot {
        val expected = ClickHouseSinkSchema.FORMAT.toString()
        val names = schema.expected.map { it.name }
        val snapshot = statements.snapshot(schema.database, names)
        val other = names.mapNotNull { name ->
            val found = ClickHouseSinkSchema.formatOf(snapshot.comment(name))
            if (found != null && found != expected) "$name (format $found)" else null
        }
        if (other.isNotEmpty()) {
            throw SinkRefusedException(
                "The ClickHouse tables of ${schema.type} in ${schema.database} are of another format " +
                    "(${other.joinToString(", ")}), where this version writes format $expected. " +
                    "Use the version of Wow that created them.",
            )
        }
        return snapshot
    }

    /**
     * Whether [initial] proves `wow_catalog`, every expected table/view/MV, its columns, engine, TTL and flat view
     * lineage already match without executing any DDL.
     */
    fun isSteadyState(initial: TableMetadataSnapshot, lineage: FlatLineage): Boolean {
        if (initial.comment(ClickHouseCatalog.TABLE) == null) {
            return false
        }
        val catalogColumns = initial.columns(ClickHouseCatalog.TABLE)
        val catalogManaged =
            catalogColumns.any { it.name == "format" } && catalogColumns.any { it.name == "fingerprint" }
        if (catalogManaged && ClickHouseCatalog.lacking(catalogColumns, additiveCatalogColumns).isNotEmpty()) {
            return false
        }
        val fingerprint = schema.flatFingerprint
        val newer = lineage.supersedes(fingerprint)
        if (lineage.current != fingerprint && !newer) {
            return false
        }
        return schema.expected.all { problemOf(it, newer, initial) == null }
    }

    suspend fun validate(lineage: FlatLineage, snapshot: TableMetadataSnapshot) {
        val newer = lineage.supersedes(schema.flatFingerprint)
        val hidden = mutableListOf<String>()
        val problems = mutableListOf<String>()
        for (expected in schema.expected) {
            if (snapshot.comment(expected.name) == null &&
                statements.tableExists(schema.database, expected.name) == ObjectLookup.Hidden
            ) {
                hidden += expected.name
            } else {
                problemOf(expected, newer, snapshot)?.let { problems += it }
            }
        }
        if (hidden.isNotEmpty()) {
            throw hiddenRefusal(hidden, problems)
        }
        if (problems.isNotEmpty()) {
            throw refusal(problems)
        }
        checkSupersededFlatView(lineage, newer, snapshot)
    }

    private fun hiddenRefusal(hidden: List<String>, problems: List<String>): SinkRefusedException {
        val hiddenList = hidden.joinToString(", ")
        val extra = if (problems.isEmpty()) "" else "; other issues: ${problems.joinToString("; ")}"
        return SinkRefusedException(
            "The ClickHouse tables of ${schema.type} in ${schema.database} are not visible to this Sink account " +
                "($hiddenList)$extra. Grant SHOW TABLES and SHOW COLUMNS (or SELECT) on them (and SHOW TABLES on " +
                "local tables on a cluster) so ddl=validate can inspect them, or switch to ddl=none.",
        )
    }

    /** The statement that gives the table [expected] its TTL, or null when it has it or does not exist. */
    fun ttlStatementOf(expected: ClickHouseObject, snapshot: TableMetadataSnapshot): String? {
        val engine = expected.engine ?: return null
        val actual = snapshot.engine(expected.name) ?: return null
        return schema.ttlStatement(expected.name, engine, actual).takeIf { engine.ttlDiffers(actual) }
    }

    /**
     * Why the table or view [expected], which exists, is of another format or layout ([ClickHouseObject.mismatch]),
     * keeps its rows by another engine, order or partition ([ClickHouseEngine.mismatch]), or is a materialized view of
     * another engine, target or query ([ClickHouseMaterializedView.mismatch]), or null when it does not exist or is the
     * Sink's, what it lacks of the format and its TTL being `auto`'s to add and change.
     */
    fun foreignProblemOf(expected: ClickHouseObject, snapshot: TableMetadataSnapshot): String? {
        val comment = snapshot.comment(expected.name) ?: return null
        if (!ClickHouseSinkSchema.hasFormat(comment)) {
            return "${expected.name} is not of format ${ClickHouseSinkSchema.FORMAT}"
        }
        expected.columns?.let { expected.mismatch(snapshot.columns(expected.name)) }?.let { return it }
        engineProblemOf(expected, snapshot)?.let { return it }
        return viewProblemOf(expected, snapshot)
    }

    /** The refusal of the tables for [problems], which names the remedy. */
    fun refusal(problems: List<String>): SinkRefusedException = SinkRefusedException(
        "The ClickHouse tables of ${schema.type} in ${schema.database} are not the Sink's: " +
            "${problems.joinToString("; ")}. They hold nothing the log does not: drop them, and raise the Sink's " +
            "generation (wow.clickhouse.sink.generation, or its store's sink.generation), whose new subscriptions " +
            "fill them again from the log.",
    )

    fun checkSupersededFlatView(lineage: FlatLineage, newer: Boolean, snapshot: TableMetadataSnapshot) {
        if (!newer) {
            superseded = false
            lastSupersededRepair = null
            flatViewIssue = null
            return
        }
        val flat = schema.expected.single { it.name == schema.stateFlat }
        val present = snapshot.columns(schema.stateFlat).mapTo(HashSet()) { it.name }
        val missing = flat.columns.orEmpty().map { it.name }.filter { it !in present }
        if (missing.isEmpty()) {
            flatViewIssue = null
            lastSupersededRepair = null
            if (!superseded) {
                superseded = true
                logger.warn {
                    "The flat view ${schema.database}.${schema.stateFlat} is a newer writer's (definitions " +
                        "${lineage.fingerprints}, this one's ${schema.flatFingerprint}): left as it is."
                }
            }
            return
        }
        superseded = true
        flatViewIssue = linkedMapOf(
            "view" to "${schema.database}.${schema.stateFlat}",
            "missingColumns" to missing,
        )
        val repair = schema.flatView(lineage.then(schema.flatFingerprint))
        val key = missing to repair
        if (key != lastSupersededRepair) {
            lastSupersededRepair = key
            logger.warn {
                "The flat view ${schema.database}.${schema.stateFlat} is a newer writer's (definitions " +
                    "${lineage.fingerprints}, this one's ${schema.flatFingerprint}) and lacks " +
                    "${missing.joinToString()}: left as it is. Once no node of the other version runs, run:\n$repair"
            }
        }
    }

    /**
     * Why the table or view [expected] is not the Sink's, or null when it is: it does not exist, its comment does not
     * say the Sink's format, it is a materialized view of another engine, target or query
     * ([ClickHouseMaterializedView.mismatch]), it keeps its rows by another engine, order or partition
     * ([ClickHouseEngine.mismatch]) or for another time than `history.ttl` says, which `auto` changes and `validate`
     * names with the statement that changes it, its columns are not the Sink's ([ClickHouseObject.mismatch]), or it
     * lacks a stored column Wow added within the format or a computed column, which `auto` adds and `validate` names
     * with the statement that adds it. A flat view a [newer] writer replaced is checked by its comment alone.
     */
    fun problemOf(expected: ClickHouseObject, newer: Boolean, snapshot: TableMetadataSnapshot): String? {
        val name = expected.name
        val comment = snapshot.comment(name) ?: return "$name does not exist"
        if (!ClickHouseSinkSchema.hasFormat(comment)) {
            return "$name is not of format ${ClickHouseSinkSchema.FORMAT}"
        }
        viewProblemOf(expected, snapshot)?.let { return it }
        if (expected.columns == null || newer && name == schema.stateFlat) {
            return null
        }
        val actual = snapshot.columns(name)
        expected.mismatch(actual)?.let { return it }
        engineProblemOf(expected, snapshot)?.let { return it }
        ttlStatementOf(expected, snapshot)?.let { statement ->
            return "$name keeps its rows for another time than history.ttl says, which a Sink with ddl=auto " +
                "changes: $statement"
        }
        val lacking = expected.lacking(actual)
        val missing = expected.missing(actual)
        if (lacking.isEmpty() && missing.isEmpty()) {
            return null
        }
        val adding = schema.addStoredColumns(name, lacking) + schema.addColumns(missing)
        return "$name lacks ${(lacking.map { it.name } + missing.map { it.name }).joinToString()}, which a Sink " +
            "with ddl=auto adds: ${adding.joinToString("; ")}"
    }

    private fun engineProblemOf(expected: ClickHouseObject, snapshot: TableMetadataSnapshot): String? {
        val engine = expected.engine ?: return null
        val actual = snapshot.engine(expected.name) ?: return null
        return engine.mismatch(actual)?.let { "${expected.name} $it" }
    }

    private fun viewProblemOf(expected: ClickHouseObject, snapshot: TableMetadataSnapshot): String? {
        if (expected.view == null) return null
        val actual = snapshot.view(expected.name) ?: return "${expected.name} does not exist"
        val source = resolvedTable(schema.stateEvents, snapshot)
        val target = resolvedTable(if (expected.name == schema.stateView) schema.state else schema.events, snapshot)
        val expectedView = checkNotNull(schema.expectedView(expected.name, source, target))
        return expectedView.mismatch(actual)?.let { "${expected.name} $it" }
    }

    private fun resolvedTable(name: String, snapshot: TableMetadataSnapshot): String =
        snapshot.engine(name)?.table ?: schema.qualified(name)

    private companion object {
        private val logger = KotlinLogging.logger {}
    }
}
