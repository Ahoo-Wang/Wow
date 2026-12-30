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
 * batched [TableMetadataSnapshot] (and, under `ddl=none`, the comments' formats and that the views are there).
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

    /** The tables and views that hold log rows or fill those that do: all but `_state_flat`, which holds none. */
    private val dataNames: List<String>
        get() = schema.expected.map { it.name }.filter { it != schema.stateFlat }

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
        recordClusters: Boolean = true,
    ) {
        if (sinkCheckpoints == null) return
        val expectedNames = dataNames
        val resolved = snapshot ?: statements.snapshot(schema.database, expectedNames)
        if (recordClusters) {
            recordLocalClusters(expectedNames, resolved)
        }
        val missing = LinkedHashSet<String>()
        if (cause != null) {
            missing += ClickHouseMissingObjects.matchCause(cause, schema, expectedNames, resolved)
        }
        val localShards = LocalShards(expectedNames, resolved)
        for (name in expectedNames) {
            missingDestination(name, resolved, localShards::has)?.let { missing += it }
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

    /** Whether this node holds a shard of a cluster, by [snapshot]'s evidence first; each cluster is asked for once. */
    private inner class LocalShards(
        private val expectedNames: List<String>,
        private val snapshot: TableMetadataSnapshot,
    ) {
        private val known = HashMap<String, Boolean>()

        suspend fun has(cluster: String): Boolean = known.getOrPut(cluster) {
            if (hasLocalEvidence(cluster, expectedNames, snapshot)) {
                true
            } else {
                statements.hasLocalShard(cluster) ?: (cluster in observedLocalClusters)
            }
        }
    }

    /**
     * The materialized views [snapshot] found on this node, with their uuids, which fill `_state` and `_events` from
     * each insert into `_state_events`. A coordinator of a cluster has none, its shards do; one hidden by a missing
     * grant is not listed.
     */
    fun visibleViews(snapshot: TableMetadataSnapshot): Map<String, String?> =
        schema.views.filter { it in snapshot.queried && snapshot.comment(it) != null }.associateWith(snapshot::uuid)

    /**
     * Which of the views [watched] with their uuids before an insert it may have missed: those gone since, and those
     * made again, which have another uuid. One read of `system.tables` tells. A view it does not list is looked up once
     * more: a coordinator of the cluster may have answered, which has no views, or a grant may hide it since (497).
     */
    suspend fun lostOf(watched: Map<String, String?>): List<String> {
        if (watched.isEmpty()) return emptyList()
        val listed = statements.visibleUuids(schema.database, watched.keys)
        val (found, unlisted) = watched.keys.partition { it in listed }
        val remade = found.filter { watched[it] != null && listed[it] != watched[it] }
        if (unlisted.isEmpty()) return remade
        val snapshot = statements.snapshot(schema.database, schema.expected.map { it.name })
        val localShards = LocalShards(dataNames, snapshot)
        return remade + unlisted.filter { view ->
            when {
                snapshot.comment(view) != null -> snapshot.uuid(view) != watched[view]
                isShardOnlyView(view, snapshot, localShards::has) -> false
                else -> statements.tableExists(schema.database, view) != ObjectLookup.Hidden
            }
        }
    }

    /**
     * The materialized views this node lacks beside the `_state_events` that would feed them: an insert there succeeds
     * and never reaches the table such a view fills. None without `_state_events`, whose absence fails the insert
     * itself, on a coordinator of a cluster, whose shards have the views, or for a view hidden by a missing grant.
     */
    suspend fun missingViews(snapshot: TableMetadataSnapshot): List<String> {
        if (snapshot.comment(schema.stateEvents) == null) return emptyList()
        val localShards = LocalShards(dataNames, snapshot)
        return schema.views.filter {
            snapshot.comment(it) == null &&
                !isShardOnlyView(it, snapshot, localShards::has) &&
                statements.tableExists(schema.database, it) == ObjectLookup.Absent
        }
    }

    /** The refusal of `ddl=none` for the [missing] views, which names the remedy. */
    fun missingViewsMessage(missing: List<String>): String =
        "The ClickHouse materialized view(s) ${missing.joinToString(", ")} of ${schema.type} do not exist in " +
            "${schema.database} beside ${schema.stateEvents}: what is inserted there would never reach the tables they " +
            "fill. Create them with the Sink's published DDL, or switch to ddl=auto."

    /** The refusal of a write that the materialized views [missed] may not have been there for, from start to end. */
    fun missedViewsRefusal(missed: List<String>): SinkRefusedException = SinkRefusedException(
        "The ClickHouse materialized view(s) ${missed.joinToString(", ")} of ${schema.type} were removed from or " +
            "created in ${schema.database} while the Sink was writing, so the tables they fill may lack the records " +
            "of this write. It is tried again: ddl=auto first creates the view(s) that are missing, in any other " +
            "mode create them with the Sink's published DDL.",
    )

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

    fun hasLocalEvidence(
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
        val snapshot = statements.snapshot(schema.database, schema.expected.map { it.name })
        formatRefusalOf(snapshot)?.let { throw SinkRefusedException(it) }
        return snapshot
    }

    /** Refusal message when any expected table or view in [snapshot] declares another `wow-sink-format`, or null. */
    fun formatRefusalOf(snapshot: TableMetadataSnapshot): String? {
        val expected = ClickHouseSinkSchema.FORMAT.toString()
        val other = schema.expected.mapNotNull { obj ->
            val found = ClickHouseSinkSchema.formatOf(snapshot.comment(obj.name))
            if (found != null && found != expected) "${obj.name} (format $found)" else null
        }
        if (other.isEmpty()) return null
        return "The ClickHouse tables of ${schema.type} in ${schema.database} are of another format " +
            "(${other.joinToString(", ")}), where this version writes format $expected. " +
            "Use the version of Wow that created them."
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
     * Foreign problems across every expected object in [snapshot], including `_state_flat` when occupied by a non-View
     * object or declaring another `wow-sink-format`.
     */
    fun foreignProblemsOf(snapshot: TableMetadataSnapshot): List<String> = schema.expected.mapNotNull { expected ->
        if (expected.name == schema.stateFlat) {
            flatViewForeignProblem(snapshot)
        } else {
            foreignProblemOf(expected, snapshot)
        }
    }

    /**
     * Why an existing `_state_flat` cannot be left as is or replaced by `ddl=auto`: a non-`View` object such as a
     * table, a view declaring another `wow-sink-format`, or a view carrying this version's current [FlatLineage]
     * fingerprint whose actual columns still mismatch (which [createSinkObjects] would skip replacing); null when
     * missing or replaceable.
     */
    fun flatViewForeignProblem(snapshot: TableMetadataSnapshot): String? {
        val comment = snapshot.comment(schema.stateFlat) ?: return null
        flatViewEngineProblem(snapshot)?.let { return it }
        val declaredFormat = ClickHouseSinkSchema.formatOf(comment)
        if (declaredFormat != null && declaredFormat != ClickHouseSinkSchema.FORMAT.toString()) {
            return "${schema.stateFlat} is not of format ${ClickHouseSinkSchema.FORMAT}"
        }
        if (lineage(snapshot).current == schema.flatFingerprint) {
            val expected = schema.expected.single { it.name == schema.stateFlat }
            expected.mismatch(snapshot.columns(schema.stateFlat))?.let { return it }
        }
        return null
    }

    fun flatViewEngineProblem(snapshot: TableMetadataSnapshot): String? {
        val engine = snapshot.engine(schema.stateFlat)?.engine
        return if (engine != null && engine != VIEW_ENGINE) {
            "${schema.stateFlat} is a $engine, where the Sink makes a $VIEW_ENGINE"
        } else {
            null
        }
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

    /** The refusal message of the tables for [problems], which names the remedy. */
    fun refusalMessage(problems: List<String>): String =
        "The ClickHouse tables of ${schema.type} in ${schema.database} are not the Sink's: " +
            "${problems.joinToString("; ")}. They hold nothing the log does not: drop them, and raise the Sink's " +
            "generation (wow.clickhouse.sink.generation, or its store's sink.generation), whose new subscriptions " +
            "fill them again from the log."

    /** The refusal of the tables for [problems], which names the remedy. */
    fun refusal(problems: List<String>): SinkRefusedException = SinkRefusedException(refusalMessage(problems))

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
        if (name == schema.stateFlat) {
            flatViewEngineProblem(snapshot)?.let { return it }
        }
        viewProblemOf(expected, snapshot)?.let { return it }
        if (expected.columns == null || newer && name == schema.stateFlat) {
            return null
        }
        val actual = snapshot.columns(name)
        expected.mismatch(actual)?.let { return it }
        engineProblemOf(expected, snapshot)?.let { return it }
        ttlProblemOf(expected, snapshot)?.let { return it }
        return missingColumnsProblemOf(expected, snapshot)
    }

    fun ttlProblemOf(expected: ClickHouseObject, snapshot: TableMetadataSnapshot): String? =
        ttlStatementOf(expected, snapshot)?.let { statement ->
            "${expected.name} keeps its rows for another time than history.ttl says, which a Sink with ddl=auto " +
                "changes: $statement"
        }

    fun missingColumnsProblemOf(expected: ClickHouseObject, snapshot: TableMetadataSnapshot): String? {
        val actual = snapshot.columns(expected.name)
        val lacking = expected.lacking(actual)
        val missing = expected.missing(actual)
        if (lacking.isEmpty() && missing.isEmpty()) {
            return null
        }
        val adding = schema.addStoredColumns(expected.name, lacking) + schema.addColumns(missing)
        return "${expected.name} lacks ${(lacking.map { it.name } + missing.map { it.name }).joinToString()}, which " +
            "a Sink with ddl=auto adds: ${adding.joinToString("; ")}"
    }

    fun engineProblemOf(expected: ClickHouseObject, snapshot: TableMetadataSnapshot): String? {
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

    fun resolvedTable(name: String, snapshot: TableMetadataSnapshot): String =
        snapshot.engine(name)?.table ?: schema.qualified(name)

    private companion object {
        private const val VIEW_ENGINE: String = "View"
        private val logger = KotlinLogging.logger {}
    }
}
