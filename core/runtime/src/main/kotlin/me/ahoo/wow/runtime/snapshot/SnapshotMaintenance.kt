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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.ReplayedHistory
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.ObservedEvent.StoreFellBack
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildRequested
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource

/**
 * Keeps the snapshot targets of one bounded context in step with the log and the code, on every node,
 * every [SnapshotOptions.maintenanceInterval]:
 *
 * - **State revision claims**: each node is a member of its state revision of each snapshotted type (the membership
 *   `<context>#snapshot/<aggregate>@<revision>`), heartbeated on a timer of its own from [enter] until [stop],
 *   whatever a round takes ([SnapshotMembership]), and claims each target's table ([SnapshotRebuildStore.claim]) at its
 *   revision: a higher revision at once (a new deployment, the start of a rolling upgrade), a lower one only once no
 *   member of the claimed revision is left (a rollback). Its snapshot subscriptions write at its revision whatever the
 *   claim; the store keeps a node of a lower revision from overwriting the higher one and marks those snapshots stale.
 * - **In-place rebuild**: a node whose revision a table is claimed at, and which holds the table's rebuild lease (the
 *   lease group `<group>#snapshot-rebuild/<store>/<aggregate>`, so one node rebuilds), rewrites its pending snapshots
 *   ([SnapshotRebuildStore.pending]) from the log, page by page, at their latest version, and marks the table rebuilt
 *   once a scan from its first snapshot finds none left, or parks every one it finds ([SnapshotRebuildLoop]). A
 *   snapshot it cannot rewrite, whose history does not replay, whose read or rewrite fails in a way no retry changes,
 *   or whose log holds no stream of it, is parked under `wow.snapshot.rewrite` ([skips]) and left as it is stored,
 *   still pending, for an operator to retry ([retry]) or skip; any other failure stops the run, which resumes where
 *   it stopped. An incomplete one ([SnapshotRecord.incomplete]) is left to a node of a newer release, its table
 *   rebuilding until then. A node of another revision marks the table rebuilding on each run, so the stale marks its
 *   refused saves leave are rewritten.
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
 *   The claim is read from the store before the rewrite and again after it, once for a request's ids and once for a
 *   page of the access walk ([RebuildPage]): a table claimed at another revision in between is marked rebuilding at it.
 * - **Refreshes**: a snapshot a load replayed the log past is written again, one at a time ([SnapshotRefreshes]).
 *
 * It answers [rebuilding] for a type while the table of the store its queries read (its copy when it has one, else
 * its own store) is rebuilding or not backfilled, and [removedFrom] once that table's record says it was removed.
 *
 * - **A removed table**: a table whose record says its structure was removed under it ([SnapshotTable.removed]) holds
 *   nothing the log committed before, and its store serves it no more. The maintenance neither rebuilds it nor checks
 *   or marks its backfill, so no revision's rebuild reports it rebuilt: a run that finds it removed after a page or
 *   before its last mark stops, marking nothing, and the round checks no backfill on that record. It logs an error once
 *   a node meets it, naming the type, the store and what restores it, and queries of it are refused.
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
    private val observer: Observer = Observer.NONE,
    /** How a backfill's rebuilds replay the log, as the subscriptions' do ([SharedStates.rebuild]). */
    private val gate: ReplayGate = ReplayGate.OPEN,
    /** Where the rebuilds park the snapshots they cannot rewrite; none: a failure of one stops the run. */
    val skips: MaintenanceSkips? = null,
    private val time: TimeSource = TimeSource.Monotonic,
    /** The aggregates the context's kernel offers, their snapshots written again from [start] until [stop]. */
    private val refreshes: SnapshotRefreshes = SnapshotRefreshes(context),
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

    /** This node's membership in its revision of each type. */
    private val membership = SnapshotMembership(
        group,
        node,
        this.models.mapValues { it.value.stateRevision },
        leases,
        options.memberTtl,
        address,
        time,
    )

    /** The snapshots the rebuilds write, each from an aggregate's whole log. */
    internal val records = RebuiltSnapshots(kernel, codec, log)

    /** The in-place rebuild of the tables claimed at this node's revision, a run of a table at a time. */
    private val rebuilds = SnapshotRebuildLoop(node, leases, options, skips, time) { model, ref ->
        records.recordOf(model, ref)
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

    override fun rebuilding(type: AggregateType): Boolean {
        if (type !in models) return false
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
     * Makes this node a member of its revision of each type, with one heartbeat; claims every target's table at this
     * node's revisions, and gives the subscriptions that backfill the targets whose store subscription is already past
     * the beginning of the log: register them before the node starts. A node that waits on standby keeps no more than
     * that heartbeat until [enter]: it rebuilds nothing meanwhile, so after [SnapshotOptions.memberTtl] the nodes of a
     * lower revision roll its claim back, and its activation raises it again.
     */
    suspend fun prepare(): List<SnapshotSubscription> {
        membership.heartbeat()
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

    /**
     * Keeps this node a member of its revision of each type from now until [stop], heartbeated in [scope] at once and
     * then every third of [SnapshotOptions.memberTtl], whatever a round takes: call it once the node is ready to join,
     * at its start or at its activation from standby, so the join is covered.
     */
    suspend fun enter(scope: CoroutineScope) {
        membership.heartbeat()
        membership.keep(scope, "snapshot state revision memberships of $context")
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

    /**
     * Stops the runs and the memberships' heartbeats, and leaves this node's revision memberships, so a rollback need
     * not wait for them to expire. Call it once the node's subscriptions stopped: a table claimed at another revision
     * than this node's is marked rebuilding once more, for the stale marks its last refused saves left; a removed one is
     * left as its record says. A stop cut short before it leaves heartbeats no more, so the memberships expire.
     */
    suspend fun stop() {
        refreshes.stop()
        loop?.cancelAndJoin()
        loop = null
        membership.endHeartbeats()
        tables.forEach { (key, table) ->
            val (store, type) = key
            if (table.revision != revisionOf(type) && !table.removed) {
                rebuildsOf(store).mark(type, table.revision, rebuilding = true)
            }
        }
        placed.forEach { (store, types) ->
            types.forEach { type -> leases.release(rebuildGroup(store, type), 0, node) }
        }
        rebuilds.clear()
        membership.leave()
    }

    /** One run: claims, rebuilds, backfill checks; see the class. */
    suspend fun maintain() {
        round++
        skips?.refresh()
        // The heads serve the backfill checks alone: read while a target has not caught up, or before its table is known
        // (Once every target caught up, a run reads no partition counter.)
        val catchingUp = placed.any { (store, types) ->
            types.any { type -> tables[store to type]?.let { it.backfilled || it.removed } != true }
        }
        val heads = if (catchingUp) heads() else null
        placed.forEach { (store, types) -> types.forEach { type -> maintainTable(store, type) } }
        previousHeads = heads?.let { round to it }
    }

    /** A round's work on [type]'s table in [store]: its claim, its rebuild or its mark, its backfill check. */
    private suspend fun maintainTable(store: String, type: AggregateType) {
        val table = claim(store, type)
        if (table.removed) {
            return
        }
        val revision = revisionOf(type)
        if (table.revision == revision) {
            if (table.rebuilding) {
                val lease = rebuildGroup(store, type)
                rebuilds.run(store, type, revision, lease, storeOf(store), models.getValue(type)) {
                    recorded(store, type, it)
                }
            }
        } else if (!table.rebuilding) {
            // This node's refused saves may mark snapshots stale: the node of the claimed revision rewrites them.
            rebuildsOf(store).mark(type, table.revision, rebuilding = true)?.let { recorded(store, type, it) }
        }
        // The record as the round left it: a table found removed meanwhile is not checked or marked.
        val now = tables.getValue(store to type)
        if (now.removed) return
        if (!now.backfilled) checkBackfill(store, type, now) else backfills.marked(store, type)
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
     * revision when there is none, for the node of the claimed revision to rewrite. A page of one ([RebuildPage]): two
     * reads of each target's table.
     */
    suspend fun rebuild(ref: AggregateRef) {
        val model = models[ref.type] ?: return
        page(model) { it.rebuild(ref) { records.recordOf(model, ref) } }
    }

    /**
     * Rebuilds the snapshot of [ref] as [rebuild] does, from [history], its whole log already streamed and replayed:
     * the stamping of one aggregate, which read it to stamp it.
     */
    suspend fun rebuild(ref: AggregateRef, history: ReplayedHistory) {
        val model = models[ref.type] ?: return
        page(model) { it.rebuild(ref) { records.recordOf(model, ref, history) } }
    }

    /**
     * Runs [rewrites], a page of the access walk over [type]'s aggregates, with the rebuild of each one's snapshot as
     * [rebuild] does from its whole log, already replayed: one page ([RebuildPage]), so two reads of each target's
     * table for the page, not for each aggregate. A type without snapshots rewrites none.
     */
    suspend fun page(
        type: AggregateType,
        rewrites: suspend (suspend (AggregateRef, ReplayedHistory) -> Unit) -> Unit,
    ) {
        val model = models[type] ?: return rewrites { _, _ -> }
        page(model) { page ->
            rewrites { ref, history -> page.rebuild(ref) { records.recordOf(model, ref, history) } }
            true
        }
    }

    /**
     * An operator's retry of [ref], whose rewrite a rebuild skipped: rebuilt as [rebuild] does; true when every target
     * was rewritten here, and its entry resolved. A target whose table is claimed at another revision, before the
     * rewrite or after it, is left to the node of that revision, whose rebuild resolves the entry once it rewrites it;
     * a failure that skips it, or an incomplete snapshot of it, leaves the entry as it is.
     */
    suspend fun retry(ref: AggregateRef): Boolean = retry(ref, failedAt = null) == RetryOutcome.RESOLVED

    internal suspend fun retry(ref: AggregateRef, failedAt: Long?): RetryOutcome {
        val model = models[ref.type] ?: return RetryOutcome.PARKED
        val skips = skips ?: return RetryOutcome.PARKED
        return skips.retry(ref, failedAt) { page(model) { it.rebuild(ref) { records.recordOf(model, ref) } } }
    }

    /** Writes [record], which a refresh replayed, to [stores], targets of its type, in their order ([RebuildPage]). */
    internal suspend fun rewrite(model: AggregateModel<*>, record: SnapshotRecord, stores: List<String>) {
        page(model, stores) { it.rebuild(record.ref) { record } }
    }

    /** Runs [rebuilds] in a page of [model]'s rebuilds ([RebuildPage]); whether they and the page kept every target. */
    private suspend fun page(
        model: AggregateModel<*>,
        stores: List<String> = targets.placementOf(model.type).targets,
        rebuilds: suspend (RebuildPage) -> Boolean,
    ): Boolean {
        val page = RebuildPage(model, stores)
        val here = try {
            rebuilds(page)
        } finally {
            // A stop does not cut it short: the claim is read again after every write that may have been made.
            withContext(NonCancellable) { page.settle() }
        }
        return here && page.kept
    }

    /**
     * A page of rebuilds of [model]'s snapshots in [stores], against one read of each target's table from its store,
     * before the page's first write there, and a second once the page is done ([settle]); not this node's last round's
     * record, which a claim since, up to an interval, would not show. A rewrite writes whatever the stored state
     * revision, so a table claimed at another revision between the two reads may have this node's rewrites over that
     * revision's snapshots. The repair: the table is marked rebuilding at the revision it is claimed at; nothing is
     * marked per snapshot. A snapshot this page rewrote is of this node's revision, so pending for the claimed one by
     * its revision ([SnapshotRebuildStore.pending]), stale mark or not; what may be missing is that revision's rebuild,
     * which may have marked the table rebuilt meanwhile, and the mark runs it again. A mark that matches nothing, the
     * table claimed at yet another revision since the second read, needs nothing more: that claim marked the table
     * rebuilding at its revision itself, and its rebuild scans after it; claimed back at this node's revision, the
     * snapshots are that revision's replay.
     *
     * The second read comes after the page's writes have returned, so a claim after it finds them stored: a raising
     * claim marks the table rebuilding, and its rebuild marks it rebuilt only once a scan from the first, after the
     * claim, finds nothing pending, which these are.
     */
    private inner class RebuildPage(private val model: AggregateModel<*>, private val stores: List<String>) {
        private val claims = mutableMapOf<String, SnapshotTable?>()
        private val rewritten = mutableMapOf<String, Boolean>() // By store; whether one of them is incomplete.

        /** Whether no table this page rewrote was claimed at another revision by its end. */
        var kept = true
            private set

        /**
         * Whether every target of [ref] was rewritten in place, none left for a node of another revision or, the
         * snapshot being incomplete, of a newer release. The snapshot is read and replayed once, by the first target
         * that writes it, and that one record is written to every target; a removed table is left as it is.
         */
        suspend fun rebuild(ref: AggregateRef, recordOf: suspend () -> SnapshotRecord?): Boolean {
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
            stores.forEach { name ->
                val store = storeOf(name)
                val rebuilds = store.rebuilds
                if (rebuilds == null) {
                    logger.debug { "The snapshot store $name cannot rebuild the snapshot of $ref: it is left as it is." }
                    fellBack()
                    return@forEach
                }
                if (name !in claims) {
                    claims[name] = rebuilds.table(ref.type)
                }
                val table = claims[name]
                if (table?.removed == true) {
                    return@forEach
                }
                if (table == null || table.revision == model.stateRevision) {
                    once()?.let {
                        rewritten.merge(name, it.incomplete, Boolean::or)
                        rebuilds.rewrite(it)
                        here = here && !it.incomplete
                    }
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
         * Reads each table this page rewrote again: one claimed at another revision is marked rebuilding at the revision
         * it is claimed at, nothing marked per snapshot (see the class); so is one with an incomplete snapshot in it.
         */
        suspend fun settle() {
            rewritten.forEach { (name, incomplete) ->
                val rebuilds = rebuildsOf(name)
                val claimed = rebuilds.table(model.type) ?: return@forEach
                if (claimed.revision == model.stateRevision && !incomplete) return@forEach
                if (claimed.revision != model.stateRevision) {
                    kept = false
                    logger.info {
                        "The table of ${model.type} in $name was claimed at state revision ${claimed.revision} while " +
                            "snapshots were rewritten at ${model.stateRevision}: it is marked rebuilding, for that revision."
                    }
                }
                rebuilds.mark(model.type, claimed.revision, rebuilding = true)?.let { tables[name to model.type] = it }
            }
        }
    }

    /**
     * Rebuilds the snapshot of each aggregate an operator's request names, as [rebuild] does, in one page
     * ([RebuildPage]); one whose history does not replay is skipped as the in-place rebuild skips it
     * ([MaintenanceSkips.attempt], parked under `wow.snapshot.rewrite`), so the request's other ids are rebuilt, and the
     * request is done with. Without [skips], it stops the request as before.
     */
    private suspend fun rebuildRequested(entry: SubscribedEntry) {
        val stream = entry.stream
        val type = AggregateType(context, stream.ref.id)
        val model = models[type] ?: return
        val ids = stream.events.filter { it.name == SnapshotRebuilds.SNAPSHOT_REBUILD_REQUESTED }
            .flatMap { json.readValue(it.body, SnapshotRebuildRequested::class.java).ids }
            .distinct()
        page(model) { page ->
            ids.forEach { id ->
                val ref = type.ref(stream.ref.tenantId, id)
                var here = true
                val rebuild: suspend () -> Unit = { here = page.rebuild(ref) { records.recordOf(model, ref) } }
                skips?.attempt(ref, { here }, rebuild) ?: rebuild()
            }
            true
        }
    }

    /** Claims [type]'s table in [store] at this node's revision, as the class says; the record after. */
    private suspend fun claim(store: String, type: AggregateType): SnapshotTable {
        val revision = revisionOf(type)
        val snapshots = rebuildsOf(store)
        val table = snapshots.table(type)
        if (table?.revision != revision) rebuilds.startOver(store, type)
        val recorded = when {
            table == null -> snapshots.claim(type, revision, backfills.firstFill(store))
            revision > table.revision -> snapshots.claim(type, revision, table.fill)
            revision < table.revision && membership.noneLeft(type, table.revision) -> {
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

    /** Keeps [table], [type]'s record in [store] after a write or a read of a round, telling once of a removed one. */
    private fun recorded(store: String, type: AggregateType, table: SnapshotTable) {
        tables[store to type] = table
        if (table.removed) {
            generations.removed(store, type, table)
        }
    }

    /**
     * Marks [type]'s [table] in [store] backfilled at the revision and generation checked, and keeps the record after;
     * null when it is claimed elsewhere or renewed since.
     */
    private suspend fun marked(store: String, type: AggregateType, table: SnapshotTable): SnapshotTable? =
        rebuildsOf(store).markBackfilled(type, table.revision, table.generation)?.also { tables[store to type] = it }

    /** The head of each partition of each log group, the empty ones left out: one read of each group's log. */
    private suspend fun heads(): Map<Pair<LeaseGroup, Int>, Long> = buildMap {
        progress.forEach { group ->
            group.log.heads((0 until group.log.partitions).toList()).forEach { (partition, head) ->
                head?.let { put(group.group to partition, it) }
            }
        }
    }

    private fun storeOf(name: String): SnapshotStore = targets.stores.getValue(name)

    /** The rebuild control plane of [name], one of the stores this maintenance keeps ([placed]). */
    private fun rebuildsOf(name: String): SnapshotRebuildStore = checkNotNull(storeOf(name).rebuilds)

    private fun fellBack() =
        observer.observed(
            StoreFellBack(context, StoreFellBack.Capability.SNAPSHOT_REBUILD, StoreFellBack.Reason.UNSUPPORTED),
        )

    private fun revisionOf(type: AggregateType): Int = models.getValue(type).stateRevision

    private fun rebuildGroup(store: String, type: AggregateType): LeaseGroup =
        LeaseGroup.of(group.service, "${group.name}#snapshot-rebuild/$store/${type.name}")

    @InternalWowApi
    companion object {
        /** The built-in subscription of the rebuild requests. */
        const val REBUILD_SUBSCRIPTION: String = "wow.snapshot.rebuild"

        private val json = WowJson.mapper
        private val logger = KotlinLogging.logger {}
    }
}
