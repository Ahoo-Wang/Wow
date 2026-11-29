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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.replaying
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildRequested
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps the snapshot targets of one bounded context in step with the log and the code, on every node,
 * every [SnapshotOptions.maintenanceInterval]:
 *
 * - **State revision claims**: each node is a member of its state revision of each snapshotted type (in the lease
 *   group `<group>#snapshot/<aggregate>@<revision>`), and claims each target's table ([SnapshotRebuildStore.claim]) at its
 *   revision: a higher revision at once (a new deployment, the start of a rolling upgrade), a lower one only once no
 *   member of the claimed revision is left (a rollback). Its snapshot subscriptions write at its revision whatever the
 *   claim; the store keeps a node of a lower revision from overwriting the higher one and marks those snapshots stale.
 * - **In-place rebuild**: a node whose revision a table is claimed at, and which holds the table's rebuild lease (the
 *   lease group `<group>#snapshot-rebuild/<store>/<aggregate>`, so one node rebuilds), rewrites its pending snapshots ([SnapshotRebuildStore.pending])
 *   from the log, page by page, at their latest version, each run going on from where the last one stopped, and marks
 *   the table rebuilt once a scan from its first snapshot finds none left, or parks every one it finds. A snapshot it
 *   cannot rewrite, whose history does not replay, whose read or rewrite fails in a way no retry changes, or whose log
 *   holds no stream of it, is parked under `wow.snapshot.rewrite` ([skips]) and left as it is stored, still pending, for
 *   an operator to retry ([retry]) or skip; any other failure stops the run, which resumes where it stopped. A
 *   snapshot marked stale behind a scan that parked every one is the next rebuild's: the node that marks it marks the
 *   table rebuilding again. A node of
 *   another revision marks the table rebuilding on each run, so the stale marks its refused saves leave are rewritten.
 * - **Backfill**: a target that has not caught up with the log since it was first claimed is filled from the beginning
 *   of the log by the subscription its table's record names ([SnapshotTable.fill]), decided once by the claim that
 *   first records it ([claim]), so every node reads the same: the subscription that writes the store when that one had
 *   no checkpoint then ([SnapshotFill.SUBSCRIPTION]: it starts at the beginning), else a subscription of the table's
 *   own ([SnapshotFill.BACKFILL], [prepare], `<subscription>#<aggregate>`) on every node for the partitions it runs, a
 *   node joining meanwhile included, whatever the store and its subscription's name: a store that replaced a type's
 *   own, even the default one, is filled from the log too. A target caught up once the subscription the record names
 *   has its checkpoint in every partition at the log's head of the previous run; the table is then marked
 *   backfilled, and every node's backfill of it stops writing on that mark, whichever node wrote it.
 * - **The first claim's reading**: the checkpoints are read before the claim that records the table. SUBSCRIPTION is
 *   recorded only when no checkpoint was seen: a checkpoint saved after that read is of a subscription starting at the
 *   beginning, which fills the table too. Two first claims leave one record, BACKFILL at worst redundant.
 * - **Nothing to backfill**: a table its own subscription fills, met while the log holds no entry (a cluster started
 *   on fresh stores), is marked backfilled at once: that subscription starts at a beginning that holds nothing.
 * - **Rebuild requests**: the built-in subscription [REBUILD_SUBSCRIPTION] rewrites, from the log, the snapshots each
 *   `wow.snapshot.SnapshotRebuildRequested` of the rebuild aggregate names ([SnapshotRebuildModel]), in each target: in place on
 *   a node of the claimed revision, else marked stale (or written at its own revision when missing) for the rebuild.
 *
 * It answers [rebuilding] for a type while the table of the store its queries read (its copy when it has one, else
 * its own store) is rebuilding or not backfilled, and [removedFrom] once that table's record says it was removed.
 *
 * - **A removed table**: a table whose record says its structure was removed under it ([SnapshotTable.removed]) holds
 *   nothing the log committed before, and its store serves it no more. The maintenance neither rebuilds it nor checks
 *   or marks its backfill, so no revision's rebuild reports it rebuilt; it logs an error once a node meets it, naming
 *   the type, the store and what restores it, and queries of it are refused.
 * - **A table's generation** ([SnapshotGenerations]): a claim whose configured generation is above the record's renews
 *   the table, which a backfill named after the record's generation then fills from the log's beginning; a lowered one
 *   leaves the record's. A node that first sees a table's generation in round n (its [prepare] is round 0) checks its
 *   backfill only against heads read in round n + 1 or later, so it marks it no earlier than round n + 2: every node,
 *   on one maintenance interval, has seen the renewal by then, and no entry one passed over before it is marked
 *   caught up.
 *
 * The claims, rebuilds and backfill checks need a target store's rebuild control plane ([SnapshotStore.rebuilds]): a
 * store without one is left out of them, with a warning when the node prepares and a count of the fallback (the
 * observer's `storeFellBack`), and so is its share of a rebuild request.
 */
@InternalWowApi
class SnapshotMaintenance(
    val context: String,
    private val group: String,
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
    private val observer: Observer = Observer.NONE,
    /** How a backfill's rebuilds replay the log, as the subscriptions' do ([SharedStates.rebuild]). */
    private val gate: ReplayGate = ReplayGate.OPEN,
    /** Where the rebuilds park the snapshots they cannot rewrite; none: a failure of one stops the run. */
    val skips: MaintenanceSkips? = null,
) : SnapshotStatus {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }

    /** The snapshotted aggregate types of the context. */
    val types: Set<AggregateType> get() = models.keys
    private val stored: Map<String, Set<AggregateType>> = targets.storesOf(this.models.keys)

    /** The target stores that have a rebuild control plane, and their types: the stores this maintenance keeps. */
    private val placed: Map<String, Set<AggregateType>> = stored.filterKeys { storeOf(it).rebuilds != null }
    private val tables = ConcurrentHashMap<Pair<String, AggregateType>, SnapshotTable>()
    private val backfills =
        SnapshotBackfills(context, this.models, targets, kernel, codec, log, progress, options, gate)

    /** The tables' generations: renewed as configured, and told of. */
    private val generations = SnapshotGenerations(targets)

    /** Where each table's rebuild stopped, by store and aggregate type. */
    private val cursors = ConcurrentHashMap<Pair<String, AggregateType>, RebuildCursor>()

    /** This node's maintenance rounds so far: [prepare] is round 0, each [maintain] the next. */
    @Volatile
    private var round = 0L

    /** The heads the last round read, with that round; null when it read none. */
    @Volatile
    private var previousHeads: Pair<Long, Map<Pair<String, Int>, Long>>? = null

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

    override fun rebuilding(type: AggregateType): Boolean {
        if (type !in models) {
            return false
        }
        // The store the type's queries read, its copy when it has one: what a query of it is told is being filled.
        val queried = targets.placementOf(type).query
        // A store without a rebuild control plane records no table: it never answers as catching up.
        return tables[queried to type]?.catchingUp ?: (queried in placed)
    }

    override fun removedFrom(type: AggregateType): String? {
        if (type !in models) return null
        val queried = targets.placementOf(type).query
        return queried.takeIf { tables[it to type]?.removed == true }
    }

    /**
     * Claims every target's table at this node's revisions, and gives the subscriptions that backfill the targets
     * whose store subscription is already past the beginning of the log: register them before the node starts.
     */
    suspend fun prepare(): List<SnapshotSubscription> {
        heartbeat()
        (stored - placed.keys).forEach { (store, types) ->
            logger.warn {
                "The snapshot store $store cannot rebuild its snapshots in place: the snapshots of ${types.joinToString()} " +
                    "it holds of another state revision stay until a commit replaces them, and a target added later " +
                    "is not backfilled from the log."
            }
            types.forEach { fellBack() }
        }
        return placed.flatMap { (store, types) -> types.mapNotNull { type -> backfillToStart(store, type) } }
    }

    /**
     * Claims [type]'s table in [store], and gives the subscription that backfills it when its record says a backfill
     * fills it ([SnapshotBackfills.prepared]); else its store subscription fills it, marked at once on an empty log.
     */
    private suspend fun backfillToStart(store: String, type: AggregateType): SnapshotSubscription? {
        val table = claim(store, type)
        if (table.backfilled || table.removed) {
            return null
        }
        return backfills.prepared(store, type, table, empty = { heads().isEmpty() }) { marked(store, type, table) }
    }

    /** Runs [maintain] every interval in [scope], the first one an interval after [prepare], until [stop]. */
    fun start(scope: CoroutineScope) {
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

    /**
     * Stops the runs and leaves this node's revision memberships, so a rollback need not wait for them to expire. Call
     * it once the node's subscriptions stopped: a table claimed at another revision than this node's is marked
     * rebuilding once more, for the stale marks its last refused saves left; a removed one is left as its record says.
     */
    suspend fun stop() {
        loop?.cancel()
        loop = null
        tables.forEach { (key, table) ->
            val (store, type) = key
            if (table.revision != revisionOf(type) && !table.removed) {
                rebuildsOf(store).mark(type, table.revision, rebuilding = true)
            }
        }
        models.values.forEach { leases.leave(memberGroup(it.type, it.stateRevision), node) }
    }

    /** One run: claims, rebuilds, backfill checks; see the class. */
    suspend fun maintain() {
        round++
        heartbeat()
        skips?.refresh()
        // The heads serve the backfill checks alone: read while a target has not caught up, or before its table is known
        // (Once every target caught up, a run reads no partition counter.)
        val catchingUp = placed.any { (store, types) ->
            types.any { type -> tables[store to type]?.let { it.backfilled || it.removed } != true }
        }
        val heads = if (catchingUp) heads() else null
        placed.forEach { (store, types) ->
            types.forEach { type ->
                val table = claim(store, type)
                if (table.removed) {
                    return@forEach
                }
                val revision = revisionOf(type)
                if (table.revision == revision) {
                    if (table.rebuilding) {
                        rebuild(store, type, revision)
                    }
                } else if (!table.rebuilding) {
                    // This node's refused saves may mark snapshots stale: the node of the claimed revision rewrites them.
                    rebuildsOf(store).mark(type, table.revision, rebuilding = true)?.let { tables[store to type] = it }
                }
                if (!table.backfilled) checkBackfill(store, type, table) else backfills.marked(store, type)
            }
        }
        previousHeads = heads?.let { round to it }
    }

    /** Checks [type]'s backfill in [store] against the last round's heads, read after every node saw its generation. */
    private suspend fun checkBackfill(store: String, type: AggregateType, table: SnapshotTable) {
        val (read, heads) = previousHeads ?: return
        if (generations.checkable(store, type, read)) {
            backfills.check(store, type, table, heads) { marked(store, type, table) }
        }
    }

    /**
     * Rebuilds the snapshot of [ref] from the log in each target of its type (a rebuild request): in
     * place where the table is claimed at this node's revision; elsewhere marked stale, or written at this node's
     * revision when there is none, for the node of the claimed revision to rewrite.
     */
    suspend fun rebuild(ref: AggregateRef) {
        val model = models[ref.type] ?: return
        rebuild(model, ref) { recordOf(model, ref) }
    }

    /**
     * Rebuilds the snapshot of [ref] as [rebuild] does, from [streams], its whole log, already replayed as [state]: the
     * access walk's, which read them to stamp them.
     */
    suspend fun rebuild(ref: AggregateRef, streams: List<EventStreamRecord>, state: CachedState) {
        val model = models[ref.type] ?: return
        rebuild(model, ref) { recordOf(model, ref, streams, state) }
    }

    /**
     * An operator's retry of [ref], whose rewrite a rebuild skipped: rebuilt as [rebuild] does; true when every target
     * was rewritten here, and its entry resolved. A target whose table is claimed at another revision is marked stale
     * for the node of that revision, whose rebuild resolves the entry once it rewrites it; a failure that skips it
     * leaves the entry as it is.
     */
    suspend fun retry(ref: AggregateRef): Boolean {
        val model = models[ref.type] ?: return false
        val skips = skips ?: return false
        return skips.retry(ref) { rebuild(model, ref) { recordOf(model, ref) } }
    }

    /**
     * Whether every target of [ref] was rewritten in place, none left for the node of another revision. The snapshot is
     * read and replayed once, by the first target that writes it, and that one record is written to every target. Each
     * target's record is the one this node's last round read (a store is asked only for a table no round read yet), so
     * a request or a walk over many aggregates asks a store nothing per aggregate; a removed table is left as it is.
     */
    private suspend fun rebuild(
        model: AggregateModel<*>,
        ref: AggregateRef,
        recordOf: suspend () -> SnapshotRecord?,
    ): Boolean {
        var read = false
        var record: SnapshotRecord? = null
        val once: suspend () -> SnapshotRecord? = {
            if (!read) {
                record = recordOf()
                read = true
            }
            record
        }
        var here = true
        targets.placementOf(ref.type).targets.forEach { name ->
            val store = storeOf(name)
            val rebuilds = store.rebuilds
            if (rebuilds == null) {
                logger.debug { "The snapshot store $name cannot rebuild the snapshot of $ref: it is left as it is." }
                fellBack()
                return@forEach
            }
            val table = tables[name to ref.type] ?: rebuilds.table(ref.type)
            if (table?.removed == true) {
                return@forEach
            }
            if (table == null || table.revision == model.stateRevision) {
                once()?.let { rebuilds.rewrite(it) }
            } else {
                here = false
                if (!rebuilds.markStale(ref)) {
                    once()?.let { store.save(it) }
                }
                rebuilds.mark(ref.type, table.revision, rebuilding = true)?.let { tables[name to ref.type] = it }
            }
        }
        return here
    }

    /**
     * Rebuilds the snapshot of each aggregate an operator's request names, as [rebuild] does; one whose history does not
     * replay is skipped as the in-place rebuild skips it ([MaintenanceSkips.attempt], parked under
     * `wow.snapshot.rewrite`), so the request's other ids are rebuilt, and the request is done with. Without [skips], it
     * stops the request as before.
     */
    private suspend fun rebuildRequested(entry: SubscribedEntry) {
        val stream = entry.stream
        val type = AggregateType(context, stream.ref.id)
        stream.events.filter { it.name == SnapshotRebuilds.SNAPSHOT_REBUILD_REQUESTED }
            .flatMap { json.readValue(it.payload, SnapshotRebuildRequested::class.java).ids }
            .distinct()
            .forEach { id ->
                val ref = type.ref(stream.ref.tenantId, id)
                val skipping = skips
                if (skipping == null) rebuild(ref) else skipping.attempt(ref) { rebuild(ref) }
            }
    }

    /** Keeps this node a member of its revision of each type. */
    private suspend fun heartbeat() {
        models.values.forEach {
            leases.heartbeat(
                memberGroup(it.type, it.stateRevision),
                node,
                address(),
                options.memberTtl
            )
        }
    }

    /** Claims [type]'s table in [store] at this node's revision, as the class says; the record after. */
    private suspend fun claim(store: String, type: AggregateType): SnapshotTable {
        val revision = revisionOf(type)
        val snapshots = rebuildsOf(store)
        val table = snapshots.table(type)
        val recorded = when {
            table == null -> snapshots.claim(type, revision, backfills.firstFill(store))
            revision > table.revision -> snapshots.claim(type, revision, table.fill)
            revision < table.revision && leases.members(memberGroup(type, table.revision)).isEmpty() -> {
                logger.info { "No node of state revision ${table.revision} of $type is left: rolling back to $revision." }
                snapshots.claim(type, revision, table.fill, lower = true)
            }

            else -> table
        }
        val claimed = generations.claimed(store, type, snapshots, recorded)
        tables[store to type] = claimed
        generations.seen(store, type, claimed, round)
        if (claimed.removed) {
            generations.removed(store, type, claimed)
        }
        return claimed
    }

    /**
     * Rewrites a run's pages of the pending snapshots of [type] in [store], under the table's rebuild lease, from where
     * the last run stopped while this node has held the lease since: the snapshots before it are rewritten, so each run
     * reads on instead of scanning them again. A lease taken again may follow another node's rewrites, so the scan then
     * starts from the first. After each page the run goes on only while its renewal still answers the lease and the
     * table is still claimed at [revision]: else another node may rebuild it now, maybe at a revision whose snapshots
     * this node's model would rewrite back, since a rewrite writes whatever the stored revision.
     * At the end of the table the scan starts over, for the snapshots marked stale behind it meanwhile; the table is
     * rebuilt once a scan from the first finds none, or parks every one it finds (those left are the ones that cannot
     * be rewritten: see the class), unless it was claimed at another revision meanwhile.
     */
    private suspend fun rebuild(store: String, type: AggregateType, revision: Int) {
        val key = store to type
        val lease = rebuildGroup(store, type)
        val held = leases.acquire(lease, 0, node, options.leaseTtl)
        if (held == null) {
            cursors.remove(key)
            return
        }
        val snapshots = rebuildsOf(store)
        val model = models.getValue(type)
        val cursor = cursors[key]?.takeIf { it.epoch == held.epoch }
        var after = cursor?.after
        // Whether the scan under way, from the first, parked every snapshot it found: then only those are left.
        var parkedOnly = cursor?.parkedOnly ?: true
        repeat(options.rebuildMaxPages) {
            val pending = snapshots.pending(type, revision, after, options.rebuildPageSize)
            if (pending.isEmpty()) {
                if (after == null || parkedOnly) {
                    cursors.remove(key)
                    val marked = snapshots.mark(type, revision, rebuilding = false)
                    leases.release(lease, 0, node)
                    if (marked == null) {
                        // Claimed at another revision meanwhile: the next run acts on that claim.
                        logger.info { "The table of $type in $store was claimed at another revision than $revision." }
                    } else {
                        tables[key] = marked
                        logger.info { "The snapshots of $type in $store are rebuilt at state revision $revision." }
                    }
                    return
                }
                after = null
                parkedOnly = true
                return@repeat
            }
            pending.forEach { ref ->
                if (!parkedInstead(snapshots, store, model, ref)) {
                    parkedOnly = false
                }
            }
            after = pending.last()
            if (leases.renew(lease, listOf(0), node, options.leaseTtl).isEmpty() ||
                snapshots.table(type)?.revision != revision
            ) {
                cursors.remove(key)
                // Its own, the node of the claimed revision may take it at once; another node's stays.
                leases.release(lease, 0, node)
                logger.info { "The rebuild of $type in $store stops: its lease was lost, or its table claimed at another revision." }
                return
            }
        }
        cursors[key] = RebuildCursor(held.epoch, after, parkedOnly)
    }

    /**
     * Rewrites the snapshot of [ref] in [store] from the log, skipped as [skips] says; whether it is parked instead: its
     * history does not replay, its read or rewrite failed in a way no retry changes, or its log holds no stream of it.
     * False when it was rewritten, or left pending unparked: no stream of it, and no ledger takes it.
     */
    private suspend fun parkedInstead(
        snapshots: SnapshotRebuildStore,
        store: String,
        model: AggregateModel<*>,
        ref: AggregateRef,
    ): Boolean {
        var absent = false
        val work: suspend () -> Unit = {
            val record = recordOf(model, ref)
            if (record == null) {
                absent = true
            } else {
                snapshots.rewrite(record)
            }
        }
        val done = skips?.attempt(ref, work) ?: run {
            work()
            true
        }
        if (!done) {
            return true
        }
        if (absent && skips?.absent(ref) != true) {
            logger.warn { "The log holds no stream of $ref: its snapshot in $store is left as it is." }
            return false
        }
        return absent
    }

    /**
     * Marks [type]'s [table] in [store] backfilled at the revision and generation checked, and keeps the record after;
     * null when it is claimed elsewhere or renewed since.
     */
    private suspend fun marked(store: String, type: AggregateType, table: SnapshotTable): SnapshotTable? =
        rebuildsOf(store).markBackfilled(type, table.revision, table.generation)?.also { tables[store to type] = it }

    /** The head of each partition of each log group, the empty ones left out: one read of each group's log. */
    private suspend fun heads(): Map<Pair<String, Int>, Long> = buildMap {
        progress.forEach { group ->
            group.log.heads((0 until group.log.partitions).toList()).forEach { (partition, head) ->
                head?.let { put(group.group to partition, it) }
            }
        }
    }

    /** The snapshot of [ref] rebuilt from its whole log, at [model]'s state revision; null when the log holds none. */
    private suspend fun recordOf(model: AggregateModel<*>, ref: AggregateRef): SnapshotRecord? {
        val streams = log.read(ref).toList()
        val state = replaying(ref) { kernel.replayed(model, ref, streams) } ?: return null
        return recordOf(model, ref, streams, state)
    }

    /** The snapshot of [ref] from [streams], its whole log, replayed as [state]; with no store, so a [replaying]. */
    private fun recordOf(
        model: AggregateModel<*>,
        ref: AggregateRef,
        streams: List<EventStreamRecord>,
        state: CachedState,
    ): SnapshotRecord = replaying(ref) {
        val first = streams.first()
        val last = streams.last()
        codec.snapshotOf(
            model,
            ref,
            codec.stateText(state.state),
            last.version,
            state.scope,
            first.commitTime,
            last.commitTime,
            state.deleted,
            last.operator,
            first.operator,
            state.schedules,
            codec.accessOf(model, state.state),
        )
    }

    private fun storeOf(name: String): SnapshotStore = targets.stores.getValue(name)

    /** The rebuild control plane of [name], one of the stores this maintenance keeps ([placed]). */
    private fun rebuildsOf(name: String): SnapshotRebuildStore = checkNotNull(storeOf(name).rebuilds)

    private fun fellBack() =
        observer.observed(
            ObservedEvent.StoreFellBack(
                context,
                ObservedEvent.StoreFellBack.Capability.SNAPSHOT_REBUILD,
                ObservedEvent.StoreFellBack.Reason.UNSUPPORTED
            )
        )

    private fun revisionOf(type: AggregateType): Int = models.getValue(type).stateRevision

    private fun memberGroup(type: AggregateType, revision: Int): String = "$group#snapshot/${type.name}@$revision"

    private fun rebuildGroup(store: String, type: AggregateType): String = "$group#snapshot-rebuild/$store/${type.name}"

    /**
     * Where a rebuild of a table stopped: under the rebuild lease of [epoch], after the snapshot [after] (null to start
     * from the first), and whether the scan under way parked every snapshot it found ([parkedOnly]). The epoch alone
     * keys it: a node rebuilds at its own revision for its life.
     */
    private class RebuildCursor(val epoch: Long, val after: AggregateRef?, val parkedOnly: Boolean)

    @InternalWowApi
    companion object {
        /** The built-in subscription of the rebuild requests. */
        const val REBUILD_SUBSCRIPTION: String = "wow.snapshot.rebuild"

        private val json = WowJson.mapper
        private val logger = KotlinLogging.logger {}
    }
}
