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

package me.ahoo.wow.runtime.snapshot

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.lacksLessThan
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.snapshot.SnapshotRebuildRequested
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource

/**
 * Keeps the snapshot targets of one bounded context in step with the log and the code, on every node, every
 * [SnapshotOptions.maintenanceInterval]:
 * - claims each target table at this node's `(stateRevision, accessSchema)` using [SnapshotRebuildStore.prepare] and
 *   whole-record CAS [SnapshotRebuildStore.replace] (a higher state revision claims immediately; a lower revision or
 *   different access schema claims once no live member serves the recorded one);
 * - runs in-place epoch-fenced rebuilds via [SnapshotRebuildLoop] under a [me.ahoo.wow.runtime.access.WalkLease];
 * - backfills new or renewed tables ([SnapshotBackfills], [SnapshotGenerations]);
 * - serves operator rebuild requests ([REBUILD_SUBSCRIPTION]), retries, and single-aggregate [SnapshotRefreshes].
 */
@InternalWowApi
class SnapshotMaintenance(
    val context: String,
    private val group: LeaseGroup,
    private val node: String,
    models: Collection<AggregateModel<*>>,
    val targets: SnapshotTargets,
    private val kernel: Kernel,
    private val codec: EventCodec,
    private val log: EventLog,
    private val leases: LeaseStore,
    private val progress: List<LogProgress>,
    private val options: SnapshotOptions = SnapshotOptions(),
    private val address: () -> String = { node },
    private val gate: ReplayGate = ReplayGate.OPEN,
    val skips: MaintenanceSkips? = null,
    private val time: TimeSource = TimeSource.Monotonic,
    private val refreshes: SnapshotRefreshes = SnapshotRefreshes(context),
    /** Shared per-context model membership; defaults to one owned by this maintenance for standalone tests. */
    internal val membership: ModelMembership = ModelMembership(
        group,
        node,
        models,
        leases,
        options.memberTtl,
        address,
        time,
    ),
    /** Shared monotonic claim epoch cache per `(store, type)`. */
    internal val epochs: ClaimEpochs<Pair<String, AggregateType>> = ClaimEpochs { membership.held },
    private val ownsMembership: Boolean = true,
) : SnapshotStatus {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }
    private val accessSchemas: Map<AggregateType, String> = this.models.mapValues { AccessSchema.of(it.value) }

    /** The snapshotted aggregate types of the context. */
    val types: Set<AggregateType> get() = models.keys

    private val stored: Map<String, Set<AggregateType>> = targets.storesOf(this.models.keys)
    private val tables = ConcurrentHashMap<Pair<String, AggregateType>, SnapshotTable>()
    private val backfills = SnapshotBackfills(
        context,
        this.models,
        targets,
        kernel,
        codec,
        log,
        progress,
        options,
        gate,
        epochOf = { store, type -> epochs.get(store to type) },
        membershipHeld = { membership.held },
    )
    private val generations = SnapshotGenerations(targets)

    /** The snapshots the rebuilds write, each from an aggregate's whole log. */
    internal val records = RebuiltSnapshots(kernel, codec, log)

    /** Whether this node's model membership is currently live. */
    internal val membershipHeld: Boolean get() = membership.held

    /** The in-place rebuild of the tables claimed at this node's model, one table at a time. */
    private val rebuilds = SnapshotRebuildLoop(node, leases, options, skips, kernel, membership, time) { model, ref ->
        records.recordOf(model, ref)
    }

    init {
        if (ownsMembership) {
            membership.onReenter {
                epochs.clear()
                bumpForeign()
            }
        }
    }

    /** This node's maintenance rounds so far: [prepare] is round 0, each [maintain] the next. */
    @Volatile
    private var round = 0L

    /** The heads the last round read, with that round; null when it read none. */
    @Volatile
    private var previousHeads: Pair<Long, Map<Pair<LeaseGroup, Int>, Long>>? = null

    @Volatile
    private var loop: Job? = null

    /** The built-in subscription that carries out the rebuild requests of the context. */
    val rebuildSubscription: Subscription = Subscription.builtIn(
        REBUILD_SUBSCRIPTION,
        SubscriptionFilter(context, setOf(SnapshotRebuilds.AGGREGATE)),
        FunctionKind.SYSTEM,
        ::rebuildRequested,
    )

    /** The table records last seen, by store and aggregate type. */
    fun tables(): Map<Pair<String, AggregateType>, SnapshotTable> = tables.toMap()

    /** Whether [table] is claimed for this node's `(stateRevision, accessSchema)` of [type]. */
    internal fun matchesModel(type: AggregateType, table: SnapshotTable): Boolean =
        table.revision == revisionOf(type) && table.accessSchema == accessSchemas.getValue(type)

    override fun rebuilding(type: AggregateType): Boolean {
        if (type !in models) return false
        val queried = targets.placementOf(type).query
        return tables[queried to type]?.catchingUp ?: true
    }

    override fun removedFrom(type: AggregateType): String? {
        if (type !in models) return null
        val queried = targets.placementOf(type).query
        return queried.takeIf { tables[it to type]?.removed == true }
    }

    /**
     * Heartbeats this node's model membership once, claims every target's table at this node's model, and returns
     * backfill subscriptions for targets whose store subscription is already past the log's beginning.
     */
    suspend fun prepare(): List<SnapshotSubscription> {
        if (ownsMembership) {
            membership.heartbeat()
        }
        val members = membership.members()
        return stored.flatMap { (store, types) ->
            types.mapNotNull { type -> backfillToStart(store, type, members) }
        }
    }

    private suspend fun backfillToStart(
        store: String,
        type: AggregateType,
        members: List<Member>,
    ): SnapshotSubscription? {
        val table = claim(store, type, members)
        if (table.backfilled || table.removed) {
            return null
        }
        return backfills.prepared(store, type, table, empty = { heads().isEmpty() }) {
            markedEmptyOrBackfilled(store, type, table, members)
        }
    }

    /**
     * Called on startup or standby activation right after [ModelMembership.enter] and before the gateway admits:
     * bumps `marks` on any target table claimed by a foreign model so an in-flight seal on another node is broken
     * before this node's first write, and learns own/foreign epochs.
     */
    suspend fun bumpForeign() {
        stored.forEach { (store, types) ->
            val storeRebuilds = rebuildsOf(store)
            types.forEach { type ->
                try {
                    val table = storeRebuilds.table(type) ?: return@forEach
                    if (table.removed) return@forEach
                    val own = matchesModel(type, table)
                    epochs.learn(store to type, table.epoch, own)
                    if (!own) {
                        SnapshotTableMarks.markTable(storeRebuilds, type, table) { !matchesModel(type, it) }
                            ?.let { tables[store to type] = it }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (
                    @Suppress("TooGenericExceptionCaught") // Best-effort startup bump; maintenance retries.
                    failure: Exception,
                ) {
                    logger.warn(failure) {
                        "Could not check foreign snapshot claim of $type in $store on startup; maintenance retries."
                    }
                }
            }
        }
    }

    /** Enters [membership] when owned by this maintenance (standalone tests). */
    suspend fun enter(scope: CoroutineScope) {
        if (ownsMembership) {
            membership.enter(scope)
        }
        bumpForeign()
    }

    /** Runs [maintain] every interval in [scope], the first one an interval after [prepare], until [stop]. */
    fun start(scope: CoroutineScope) {
        refreshes.start(scope) { ref -> models[ref.type]?.let { refresh(it, ref, codec, gate) } == true }
        loop = scope.launchLoop("snapshot maintenance of $context") {
            delay(options.maintenanceInterval)
            try {
                maintain()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // A run that fails is logged; the next one tries again.
                failure: Exception,
            ) {
                logger.warn(failure) { "The snapshot maintenance of $context failed; it runs again." }
            }
        }
    }

    /** Stops the refreshes and maintenance loop, releases rebuild leases, and leaves [membership] if owned. */
    suspend fun stop() {
        refreshes.stop()
        loop?.cancelAndJoin()
        loop = null
        if (ownsMembership) {
            membership.endHeartbeats()
        }
        stored.forEach { (store, types) ->
            types.forEach { type -> leases.release(rebuildGroup(store, type), 0, node) }
        }
        rebuilds.clear()
        if (ownsMembership) {
            membership.leave()
        }
    }

    /** One run: claims, rebuilds, backfill checks. */
    suspend fun maintain() {
        round++
        skips?.refresh()
        val catchingUp = stored.any { (store, types) ->
            types.any { type -> tables[store to type]?.let { it.backfilled || it.removed } != true }
        }
        val heads = if (catchingUp) heads() else null
        val members = membership.members()
        stored.forEach { (store, types) -> types.forEach { type -> maintainTable(store, type, members) } }
        previousHeads = heads?.let { round to it }
    }

    private suspend fun maintainTable(store: String, type: AggregateType, members: List<Member>) {
        val table = claim(store, type, members)
        if (table.removed) {
            return
        }
        if (matchesModel(type, table) && table.rebuilding) {
            val lease = rebuildGroup(store, type)
            rebuilds.run(store, type, lease, storeOf(store), models.getValue(type)) {
                recorded(store, type, it)
            }
        }
        val now = tables.getValue(store to type)
        if (now.removed) return
        if (!now.backfilled) checkBackfill(store, type, now) else backfills.marked(store, type)
    }

    private suspend fun checkBackfill(store: String, type: AggregateType, table: SnapshotTable) {
        val (read, heads) = previousHeads ?: return
        if (generations.checkable(store, type, read)) {
            backfills.check(store, type, table, heads) { markedBackfilled(store, type, table.generation) }
        }
    }

    /**
     * Rebuilds the snapshot of [ref] from the log in each target of its type (an operator rebuild request).
     * Gated on [ModelMembership.held], re-reads each store's table claim before rewriting via tag CAS.
     */
    suspend fun rebuild(ref: AggregateRef) {
        val model = models[ref.type] ?: return
        rebuildInTargets(model, ref)
    }

    /** An operator's retry of [ref], whose rewrite a rebuild skipped; true when every target was rewritten here. */
    suspend fun retry(ref: AggregateRef): Boolean = retry(ref, failedAt = null) == RetryOutcome.RESOLVED

    internal suspend fun retry(ref: AggregateRef, failedAt: Long?): RetryOutcome {
        val model = models[ref.type] ?: return RetryOutcome.PARKED
        val skips = skips ?: return RetryOutcome.PARKED
        return skips.retry(ref, failedAt) { rebuildInTargets(model, ref) }
    }

    private suspend fun rebuildInTargets(model: AggregateModel<*>, ref: AggregateRef): Boolean {
        if (!membership.held) {
            throw StorageUnavailableException("Model membership is not held; cannot rebuild $ref.")
        }
        var read = false
        var replayed: SnapshotRecord? = null
        val once: suspend () -> SnapshotRecord? = {
            if (!read) {
                replayed = records.recordOf(model, ref)
                read = true
            }
            replayed
        }
        var here = true
        targets.placementOf(model.type).targets.forEach { name ->
            here = rebuildOneTarget(name, ref, once) && here
        }
        return here
    }

    private suspend fun rebuildOneTarget(
        name: String,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
    ): Boolean {
        val store = storeOf(name)
        val storeRebuilds = store.rebuilds
        val table = storeRebuilds.table(ref.type) ?: return rewriteBeforeClaim(store, storeRebuilds, ref, once)
        if (table.removed) return true
        val ownClaim = matchesModel(ref.type, table)
        epochs.learn(name to ref.type, table.epoch, ownClaim)
        if (!ownClaim) {
            markForeignTarget(name, store, storeRebuilds, table, ref, once)
            return false
        }
        return rewriteOwnTarget(name, store, storeRebuilds, table, ref, once)
    }

    private suspend fun markForeignTarget(
        name: String,
        store: SnapshotStore,
        storeRebuilds: SnapshotRebuildStore,
        table: SnapshotTable,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
    ) {
        if (!storeRebuilds.markStale(ref)) {
            once()?.copyWith(epoch = 0)?.let { store.save(it) }
        }
        SnapshotTableMarks.markTable(storeRebuilds, ref.type, table)?.let { tables[name to ref.type] = it }
    }

    private suspend fun rewriteOwnTarget(
        name: String,
        store: SnapshotStore,
        storeRebuilds: SnapshotRebuildStore,
        table: SnapshotTable,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
    ): Boolean {
        val stored = store.load(ref)
        val record = once()?.copyWith(epoch = table.epoch) ?: return true
        if (stored == null) {
            val outcome = store.save(record)
            if (outcome === SnapshotSaveOutcome.WrittenPending || outcome === SnapshotSaveOutcome.RefusedPending) {
                SnapshotTableMarks.markTable(storeRebuilds, ref.type, table)?.let { tables[name to ref.type] = it }
            }
            return !record.incomplete
        }
        if (record.incomplete && keepsFrom(stored, record) && stored.access == record.access) return false
        if (stored.tag.epoch > table.epoch) return false
        val rewritten = storeRebuilds.rewrite(record, stored.tag)
        if (record.incomplete) {
            SnapshotTableMarks.markTable(storeRebuilds, ref.type, table)?.let { tables[name to ref.type] = it }
        }
        return rewritten && !record.incomplete
    }

    private fun keepsFrom(stored: SnapshotRecord, candidate: SnapshotRecord): Boolean =
        stored.lacksLessThan(candidate) && stored.version >= candidate.version &&
            stored.stateRevision >= candidate.stateRevision

    private suspend fun rewriteBeforeClaim(
        store: SnapshotStore,
        storeRebuilds: SnapshotRebuildStore,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
    ): Boolean {
        val stored = store.load(ref)
        val record = once()?.copyWith(epoch = 0) ?: return true
        if (stored == null) {
            store.save(record)
            return !record.incomplete
        }
        if (record.incomplete && keepsFrom(stored, record) && stored.access == record.access) return false
        if (stored.tag.epoch > 0) {
            storeRebuilds.markStale(ref)
            return false
        }
        val rewritten = storeRebuilds.rewrite(record, stored.tag)
        return rewritten && !record.incomplete
    }

    private suspend fun rebuildRequested(entry: SubscribedEntry) {
        val stream = entry.stream
        val type = AggregateType(context, stream.ref.id)
        val model = models[type] ?: return
        val ids = stream.events.filter { it.name == SnapshotRebuilds.SNAPSHOT_REBUILD_REQUESTED }
            .flatMap { json.readValue(it.body, SnapshotRebuildRequested::class.java).ids }
            .distinct()
        ids.forEach { id ->
            val ref = type.ref(stream.ref.tenantId, id)
            var here = true
            val rebuild: suspend () -> Unit = { here = rebuildInTargets(model, ref) }
            skips?.attempt(ref, { here }, rebuild) ?: rebuild()
        }
    }

    /** Claims [type]'s table in [store] at this node's `(stateRevision, accessSchema)` using prepare + replace CAS. */
    private suspend fun claim(store: String, type: AggregateType, members: List<Member>): SnapshotTable {
        val revision = revisionOf(type)
        val schema = accessSchemas.getValue(type)
        val storeRebuilds = rebuildsOf(store)
        val recorded = claimLoop(store, type, revision, schema, storeRebuilds, members)
        val claimed = generations.claimed(store, type, storeRebuilds, recorded)
        epochs.learn(store to type, claimed.epoch, matchesModel(type, claimed))
        tables[store to type] = claimed
        generations.seen(store, type, claimed, round)
        if (claimed.removed) {
            generations.removed(store, type, claimed)
        }
        return claimed
    }

    private suspend fun claimLoop(
        store: String,
        type: AggregateType,
        revision: Int,
        schema: String,
        storeRebuilds: SnapshotRebuildStore,
        members: List<Member>,
    ): SnapshotTable {
        repeat(MAX_CAS_ATTEMPTS) {
            val table = storeRebuilds.table(type)
            if (table == null) {
                storeRebuilds.prepare(type)
                val first = SnapshotTable(
                    revision = revision,
                    accessSchema = schema,
                    epoch = 1,
                    rebuilding = true,
                    backfilled = false,
                    fill = backfills.firstFill(store),
                )
                if (storeRebuilds.replace(type, null, first)) return first
                return@repeat
            }
            if (table.removed || matchesModel(type, table)) return table
            rebuilds.startOver(store, type)
            val canClaim = revision > table.revision ||
                !membership.serves(type, table.revision, table.accessSchema, membership.members())
            if (!canClaim) return table
            if (revision < table.revision) {
                logger.info { "No node of state revision ${table.revision} of $type is left: rolling back to $revision." }
            }
            val next = table.claimed(revision, schema)
            if (storeRebuilds.replace(type, table, next)) return next
        }
        return checkNotNull(storeRebuilds.table(type)) { "Snapshot table of $type in $store disappeared during claim." }
    }

    private fun recorded(store: String, type: AggregateType, table: SnapshotTable) {
        epochs.learn(store to type, table.epoch, matchesModel(type, table))
        tables[store to type] = table
        if (table.removed) {
            generations.removed(store, type, table)
        }
    }

    /**
     * Marks [type]'s table in [store] backfilled at [generation] via whole-record CAS; null when removed or renewed.
     */
    private suspend fun markedBackfilled(store: String, type: AggregateType, generation: Int): SnapshotTable? {
        val storeRebuilds = rebuildsOf(store)
        repeat(MAX_CAS_ATTEMPTS) {
            val current = storeRebuilds.table(type) ?: return null
            if (current.removed || current.generation != generation) return null
            if (current.backfilled) {
                tables[store to type] = current
                return current
            }
            val filled = current.filled()
            if (storeRebuilds.replace(type, current, filled)) {
                tables[store to type] = filled
                return filled
            }
        }
        return null
    }

    /**
     * Called on [prepare] when the log is empty and the table is filled by its subscription: marks backfilled, and also
     * seals rebuilding when no pending rows exist and no foreign member is alive.
     */
    private suspend fun markedEmptyOrBackfilled(
        store: String,
        type: AggregateType,
        table: SnapshotTable,
        members: List<Member>,
    ): SnapshotTable? {
        val filled = markedBackfilled(store, type, table.generation) ?: return null
        if (!filled.rebuilding || !matchesModel(type, filled) || membership.foreign(type, members)) {
            return filled
        }
        val storeRebuilds = rebuildsOf(store)
        if (storeRebuilds.pending(type, filled.epoch, limit = 1).isNotEmpty()) {
            return filled
        }
        val sealed = filled.finished()
        if (storeRebuilds.replace(type, filled, sealed)) {
            tables[store to type] = sealed
            return sealed
        }
        return filled
    }

    private suspend fun heads(): Map<Pair<LeaseGroup, Int>, Long> = buildMap {
        progress.forEach { group ->
            group.log.heads((0 until group.log.partitions).toList()).forEach { (partition, head) ->
                head?.let { put(group.group to partition, it) }
            }
        }
    }

    private fun storeOf(name: String): SnapshotStore = targets.stores.getValue(name)

    private fun rebuildsOf(name: String): SnapshotRebuildStore = storeOf(name).rebuilds

    private fun revisionOf(type: AggregateType): Int = models.getValue(type).stateRevision

    private fun rebuildGroup(store: String, type: AggregateType): LeaseGroup =
        LeaseGroup.of(group.service, "${group.name}#snapshot-rebuild/$store/${type.name}")

    @InternalWowApi
    companion object {
        /** The built-in subscription of the rebuild requests. */
        const val REBUILD_SUBSCRIPTION: String = "wow.snapshot.rebuild"

        private const val MAX_CAS_ATTEMPTS = 64
        private val json = WowJson.mapper
        private val logger = KotlinLogging.logger {}
    }
}
