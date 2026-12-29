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
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.health.RoundFailures
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildRequested
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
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
 * - serves operator rebuild requests ([REBUILD_SUBSCRIPTION]), retries, and single-aggregate [SnapshotRefreshes];
 * - checks, once started, the tables of which the start could not tell whether they go with the log ([SnapshotAudit]).
 */
@InternalWowApi
class SnapshotMaintenance(
    val context: String,
    private val group: LeaseGroup,
    private val node: String,
    models: Collection<AggregateModel<*>>,
    val targets: SnapshotTargets,
    internal val kernel: Kernel,
    private val codec: EventCodec,
    private val log: EventLog,
    private val leases: LeaseStore,
    private val progress: List<LogProgress>,
    private val options: SnapshotOptions = SnapshotOptions(),
    private val address: () -> String = { node },
    private val gate: ReplayGate = ReplayGate.OPEN,
    /** Per-store skip ledgers keyed by store name (`wow.snapshot.rewrite` / `wow.snapshot.rewrite:<store>`). */
    val skips: Map<String, MaintenanceSkips> = emptyMap(),
    private val time: TimeSource = TimeSource.Monotonic,
    internal val refreshes: SnapshotRefreshes = SnapshotRefreshes(context),
    /** Shared per-context model membership; defaults to one owned by this maintenance for standalone tests. */
    internal val membership: ModelMembership = ModelMembership(
        group,
        node,
        models,
        leases,
        options.memberTtl,
        address,
        time,
        extra = SnapshotWriter.tagsOf(models, targets),
    ),
    /** Shared monotonic claim epoch cache per `(store, type)`. */
    internal val epochs: ClaimEpochs<Pair<String, AggregateType>> = ClaimEpochs { membership.held },
    private val ownsMembership: Boolean = true,
    internal val backfillThrottle: BackfillThrottle? = BackfillThrottle.of(options, time),
    private val subscriptionBackfilling: MutableSet<Pair<String, AggregateType>> = ConcurrentHashMap.newKeySet(),
    /** What the backfills of a store tell of the snapshots there that they give up ([SnapshotBackfills]). */
    private val rejectedIn: (String) -> ((AggregateRef, SnapshotRejected.Reason?) -> Unit)? = { null },
    /** Counts the snapshots the audit rejects ([SnapshotRejected]). */
    observer: Observer = Observer.NONE,
) : SnapshotStatus {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }
    private val accessSchemas: Map<AggregateType, String> = this.models.mapValues { AccessSchema.of(it.value) }

    /** The snapshotted aggregate types of the context. */
    val types: Set<AggregateType> get() = models.keys

    private val stored: Map<String, Set<AggregateType>> = targets.storesOf(this.models.keys)
    private val tables = ConcurrentHashMap<Pair<String, AggregateType>, SnapshotTable>()
    private val backfills = SnapshotBackfills(
        context, this.models, targets, kernel, codec, log, progress, options, gate,
        epochOf = { store, type -> epochs.get(store to type) },
        membershipHeld = { membership.held },
        time = time,
        throttle = backfillThrottle,
        subscriptionBackfilling = subscriptionBackfilling,
        rejectedIn = rejectedIn,
    )
    private val generations = SnapshotGenerations(targets, backfills::freeGeneration)

    /** Which subscription writes which table, in the checkpoints of the default log group, the first one. */
    private val writers = progress.first().let { SnapshotWriters(it.group, it.checkpoints) }
    private val refills = SnapshotRefills(targets, progress, writers, backfills)

    /** The snapshots the rebuilds write, each from an aggregate's whole log. */
    internal val records = RebuiltSnapshots(kernel, codec, log)

    /** Whether this node's model membership is currently live. */
    internal val membershipHeld: Boolean get() = membership.held

    /** The in-place rebuild of the tables claimed at this node's model, one table at a time. */
    private val rebuilds = SnapshotRebuildLoop(
        node, leases, options, skips, kernel, membership, time, targets::isApart, records::recordOf,
    )

    private val targetRebuilder =
        SnapshotTargetRebuild(targets, records, membership, epochs, ::recorded, ::matchesModel)

    /** The check of the tables of which the start could not tell whether they go with the log. */
    internal val audit = SnapshotAudit(context, targets, kernel, options, skips, observer, ::recorded)

    init {
        if (ownsMembership) {
            membership.onReenter {
                epochs.clear()
                bumpForeign(throwOnFailure = true)
            }
        }
    }

    /** This node's maintenance rounds so far: [prepare] is round 0, each [maintain] the next. */
    @Volatile
    private var round = 0L

    /**
     * The heads a round read, and the `(store, type)` tables whose writer another live member of the context lacked
     * just before: its subscriptions pass over what such a table's type commits after those heads, too.
     */
    private class ReadHeads(
        val round: Long,
        val heads: Map<Pair<LogProgress, Int>, Long>,
        val lacking: Set<Pair<String, AggregateType>>,
    )

    /** The heads the last round read; null when it needed none. */
    @Volatile
    private var previousHeads: ReadHeads? = null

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
    fun tables(): Map<Pair<String, AggregateType>, SnapshotTable> = HashMap(tables)

    /** The tables whose incomplete snapshots this node leaves to a node of a newer release. */
    fun leftAlone(): List<LeftAloneTable> = rebuilds.leftAlone()

    /** The snapshot store names managed by this maintenance. */
    internal fun stores(): Set<String> = stored.keys

    /** The aggregate types whose snapshot queries read from [store]. */
    internal fun queryTypesOf(store: String): Set<AggregateType> =
        stored.getValue(store).filterTo(LinkedHashSet()) { targets.placementOf(it).query == store }

    /** Whether [store] holds any snapshot of [type] in an older state schema shape than this node's model. */
    internal suspend fun outdatedShape(store: String, type: AggregateType): Boolean =
        storeOf(store).rebuilds.outdated(type, codec.stateSchemaFingerprint(models.getValue(type)))

    /**
     * Refreshes the cached table records of [store] for standby freshness sampling without claiming or acquiring
     * leases (a table read may still record the store's guarded `removed` mark as allowed by SPI).
     */
    internal suspend fun refreshTables(store: String) {
        val types = stored.getValue(store)
        val rebuilds = storeOf(store).rebuilds
        types.forEach { type ->
            val current = rebuilds.table(type)
            if (current != null) {
                tables[store to type] = current
            } else {
                tables.remove(store to type)
            }
        }
    }

    /** Whether [store] may keep [type]'s snapshots of another point in time than its log ([SnapshotTargets.isApart]). */
    internal fun isApart(store: String, type: AggregateType): Boolean = targets.isApart(store, type)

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
     * Heartbeats this node's model membership once (when owned by this maintenance), claims every target's table at
     * this node's model, and returns backfill subscriptions for targets whose store subscription is already past the
     * log's beginning.
     *
     * A node about to join also records which tables its subscriptions write ([SnapshotWriters]), and has those filled
     * again that no subscription, or another one, wrote until now ([SnapshotRefills]). One on [standby] writes no
     * snapshot, so records nothing: it prepares again as it is activated.
     */
    suspend fun prepare(standby: Boolean = false): List<SnapshotSubscription> {
        if (ownsMembership) {
            membership.heartbeat()
        }
        val members = membership.members()
        stored.forEach { (store, types) -> types.forEach { type -> claim(store, type) } }
        if (!standby) {
            settleWriters(members)
        }
        return stored.flatMap { (store, types) ->
            types.mapNotNull { type -> backfillToStart(store, type, members) }
        }
    }

    /** Records the tables this node's subscriptions write, each that was not written by them filled again first. */
    private suspend fun settleWriters(members: List<Member>) {
        val active = stored.flatMap { (store, types) -> types.map { writerOf(store, it) } }
        val running = members.map { it.node }.filter { it != node }.distinct()
        writers.settle(active, lacked = { membership.lacks(it.memberTag, members) }) { writer, otherWrites, adopting ->
            val table = tables.getValue(writer.store to writer.type)
            val lacked = membership.lacks(writer.memberTag, members)
            val refilled = refills.refilled(writer, otherWrites, table, running, lacked, adopting)
            if (refilled != table) {
                recorded(writer.store, writer.type, refilled)
                generations.seen(writer.store, writer.type, refilled, round)
            }
        }
    }

    private fun writerOf(store: String, type: AggregateType): SnapshotWriter =
        SnapshotWriter(type, store, store == targets.default)

    private suspend fun backfillToStart(
        store: String,
        type: AggregateType,
        members: List<Member>,
    ): SnapshotSubscription? {
        val table = tables.getValue(store to type)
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
    suspend fun bumpForeign(throwOnFailure: Boolean = false) {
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
                            ?.let { recorded(store, type, it) }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (
                    @Suppress("TooGenericExceptionCaught") // Best-effort startup bump; required on re-entry.
                    failure: Exception,
                ) {
                    if (throwOnFailure) throw failure
                    logger.warn(FailureReasons.DEFAULT.forLog(failure)) {
                        "Could not check foreign snapshot claim of $type in $store on startup " +
                            "(${FailureReasons.DEFAULT.reasonOf(failure)}); maintenance retries."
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
            reportRound("maintain the snapshot tables") { maintain() }
        }
        audit.start(scope)
    }

    /** Stops the refreshes, audit and maintenance loop, releases rebuild leases, and leaves [membership] if owned. */
    suspend fun stop() {
        refreshes.stop()
        audit.stop()
        loop?.cancelAndJoin()
        loop = null
        rebuilds.clear()
        if (ownsMembership) membership.endHeartbeats()
        stored.forEach { (store, types) ->
            types.forEach { type -> leases.release(rebuildGroup(store, type), 0, node) }
        }
        if (ownsMembership) membership.leave()
    }

    /**
     * One run: claims, rebuilds, backfill checks, table by table. A table that fails, of a store that is down say, ends
     * its own part of the run and no other table's; the run then fails at its end, naming every table that did.
     */
    suspend fun maintain() {
        round++
        skips.values.forEach { it.refresh() }
        val failures = RoundFailures()
        val catchingUp = catchingUp()
        // Before the heads: a member that lacks a table's writer and leaves only after they are read passes later
        // entries over.
        val lacking = if (catchingUp) failures.attempt("the members of its models") { lackedTables() } else null
        val read = if (catchingUp) failures.attempt("the log's heads") { heads() } else null
        stored.forEach { (store, types) ->
            types.forEach { type -> failures.attempt("$type in $store") { maintainTable(store, type, lacking) } }
        }
        // Heads this run could not read leave the last ones: a table is still checked against those.
        if (!catchingUp) {
            previousHeads = null
        } else if (read != null && lacking != null) {
            previousHeads = ReadHeads(round, read, lacking)
        }
        failures.throwAll()
    }

    /** The `(store, type)` tables whose writer another live member of the context lacks. */
    private suspend fun lackedTables(): Set<Pair<String, AggregateType>> {
        val members = membership.members()
        return buildSet {
            stored.forEach { (store, types) ->
                types.forEach { type ->
                    if (membership.lacks(writerOf(store, type).memberTag, members)) {
                        add(store to type)
                    }
                }
            }
        }
    }

    /** Whether a table is still to be filled, as this node last saw them: only then are the log's heads read. */
    private fun catchingUp(): Boolean = stored.any { (store, types) ->
        types.any { type -> tables[store to type]?.let { it.backfilled || it.removed } != true }
    }

    private suspend fun maintainTable(
        store: String,
        type: AggregateType,
        lacking: Set<Pair<String, AggregateType>>?,
    ) {
        val table = claim(store, type)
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
        if (!now.backfilled) checkBackfill(store, type, now, lacking) else backfills.marked(store, type)
    }

    /**
     * Marks [table] backfilled once its filler reached the heads read before, but not while another live member lacks
     * its writer, nor by heads read while one did: the entries it passed over after them only the backfill writes,
     * which the mark ends. [lacking] is null when this run could not read the members.
     */
    private suspend fun checkBackfill(
        store: String,
        type: AggregateType,
        table: SnapshotTable,
        lacking: Set<Pair<String, AggregateType>>?,
    ) {
        val read = previousHeads ?: return
        val key = store to type
        if (lacking == null || key in lacking || key in read.lacking) return
        if (generations.checkable(store, type, read.round)) {
            backfills.check(store, type, table, read.heads) { markedBackfilled(store, type, table.generation) }
        }
    }

    /** An operator's retry of [ref] in [store], fenced to [parkingId] when given (#8996). */
    internal suspend fun retry(store: String, ref: AggregateRef, parkingId: String?): RetryOutcome {
        val model = models[ref.type] ?: return RetryOutcome.PARKED
        val storeSkips = skips[store] ?: return RetryOutcome.PARKED
        return targetRebuilder.retry(storeSkips, store, model, ref, parkingId)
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
            val once = targetRebuilder.replayOnce(model, ref)
            targets.placementOf(model.type).targets.forEach { store ->
                var here = true
                val work: suspend () -> Unit = { here = targetRebuilder.rebuildTarget(store, ref, once) }
                skips[store]?.attempt(ref, { here }, work) ?: work()
            }
        }
    }

    /** Claims [type]'s table in [store] at this node's `(stateRevision, accessSchema)` using prepare + replace CAS. */
    private suspend fun claim(store: String, type: AggregateType): SnapshotTable {
        val revision = revisionOf(type)
        val schema = accessSchemas.getValue(type)
        val storeRebuilds = rebuildsOf(store)
        val table = claimLoop(store, type, revision, schema, storeRebuilds)
        val claimed = generations.claimed(store, type, storeRebuilds, table)
        recorded(store, type, claimed)
        generations.seen(store, type, claimed, round)
        return claimed
    }

    private suspend fun claimLoop(
        store: String,
        type: AggregateType,
        revision: Int,
        schema: String,
        storeRebuilds: SnapshotRebuildStore,
    ): SnapshotTable {
        repeat(MAX_CAS_ATTEMPTS) {
            val table = storeRebuilds.table(type)
            if (table == null) {
                tables.remove(store to type)
                rebuilds.settled(store, type)
                storeRebuilds.prepare(type)
                val fill = firstFill(store, type)
                val first = SnapshotTable(
                    revision = revision,
                    accessSchema = schema,
                    epoch = 1,
                    rebuilding = true,
                    backfilled = false,
                    fill = fill,
                    generation = if (fill == SnapshotFill.BACKFILL) backfills.freeGeneration(store, type, 1) else 1,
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

    /** Who fills [type]'s first table in [store]: a backfill, too, while another live member lacks its writer. */
    private suspend fun firstFill(store: String, type: AggregateType): SnapshotFill =
        if (membership.lacks(writerOf(store, type).memberTag, membership.members())) {
            SnapshotFill.BACKFILL
        } else {
            backfills.firstFill(store)
        }

    /** Notes [type]'s [table] in [store], left alone no more once sealed, nor waited for once its claim moved. */
    private fun recorded(store: String, type: AggregateType, table: SnapshotTable) {
        val key = store to type
        val previous = tables[key]
        val own = matchesModel(type, table)
        epochs.learn(key, table.epoch, own)
        tables.see(key, table)
        val advanced = previous != null && (table.epoch > previous.epoch || table.generation > previous.generation)
        when {
            !own || table.removed || advanced -> rebuilds.settled(store, type)
            !table.rebuilding -> rebuilds.sealed(store, type)
        }
        if (table.removed) generations.removed(store, type, table)
    }

    /** Marks [type]'s table in [store] backfilled at [generation]; null when removed or renewed. */
    private suspend fun markedBackfilled(store: String, type: AggregateType, generation: Int): SnapshotTable? =
        SnapshotTableMarks.markBackfilled(rebuildsOf(store), type, generation)?.also { recorded(store, type, it) }

    /**
     * Called on [prepare] when the log is empty and the table is filled by its subscription: marks backfilled, but not
     * beside a member that lacks [type], and also seals rebuilding when no pending rows exist and no foreign member is
     * alive.
     */
    private suspend fun markedEmptyOrBackfilled(
        store: String,
        type: AggregateType,
        table: SnapshotTable,
        members: List<Member>,
    ): SnapshotTable? {
        if (membership.lacks(writerOf(store, type).memberTag, members)) return null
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
            recorded(store, type, sealed)
            return sealed
        }
        return filled
    }

    /** The heads of each log group's partitions, by its [LogProgress]: the groups share one [LogProgress.group]. */
    private suspend fun heads(): Map<Pair<LogProgress, Int>, Long> = buildMap {
        progress.forEach { group ->
            group.log.heads((0 until group.log.partitions).toList()).forEach { (partition, head) ->
                head?.let { put(group to partition, it) }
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
