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

package me.ahoo.wow.runtime.access

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.replay
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.replaying
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The epoch-fenced access walks of one bounded context, on every node, every [AccessStampOptions.interval]: stamps
 * each aggregate type's history (in its log and registered target indices) with the attributes of its aggregates'
 * current states under the claim's epoch. Snapshots are rebuilt independently by [me.ahoo.wow.runtime.snapshot.SnapshotMaintenance].
 *
 * An aggregate whose state this node computes without a field of its events ([CachedState.whole]) is not stamped here,
 * in no store, when its type declares access attributes: a node that knows the field may derive others. Its history
 * keeps what it has, and what is bare stays bare, until a node that computes the whole state stamps it, and nothing
 * passes it for stamped meanwhile: a catch-up on an entry of it fails, and `wow.access` parks it for a node that can
 * ([PartialStateAccessException]); a walk's stored cursor stays before it, uncompleted. This node leaves such a walk to
 * a node that can for a while, then stamps the rest, over as many runs as it takes, and is done with it ([PartialScans]).
 *
 * Whatever stamps a history here, a walk, a catch-up or a retry, raises a stream of the log to a claim epoch only once
 * every Sink that writes another store of the history checkpointed past that stream ([AccessRestamps]).
 */
@InternalWowApi
class AccessWalking(
    val context: String,
    private val group: LeaseGroup,
    private val node: String,
    models: Collection<AggregateModel<*>>,
    private val kernel: Kernel,
    /** The log of each type's history, its log group's own; none for a type of another context. */
    private val logOf: (AggregateType) -> EventLog?,
    private val leases: LeaseStore,
    private val options: AccessStampOptions = AccessStampOptions(),
    private val address: () -> String = { node },
    private val observer: Observer = Observer.NONE,
    /** Where the walk's history reads run, and whether the log store's writes are pressed. */
    private val gate: ReplayGate = ReplayGate.OPEN,
    private val time: TimeSource = TimeSource.Monotonic,
    /** Where the walks park the aggregates they cannot read; none: a failure of one stops the run. */
    val skips: MaintenanceSkips? = null,
    /** Where each type's log group keeps its subscriptions' checkpoints; none: the walk stamps without waiting. */
    progressOf: (AggregateType) -> LogProgress? = { null },
    /** Shared per-context model membership; defaults to one owned by this walking for standalone tests. */
    internal val membership: ModelMembership = ModelMembership(
        group,
        node,
        models,
        leases,
        options.memberTtl,
        address,
        time,
    ),
    /** Shared monotonic claim epoch cache per aggregate type. */
    internal val epochs: ClaimEpochs<AggregateType> = ClaimEpochs { membership.held },
    private val ownsMembership: Boolean = true,
) {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }

    /** This node's access schema of each type whose log keeps walks. */
    private val schemas: Map<AggregateType, String> =
        this.models.filterKeys { walksOf(it) != null }.mapValues { (_, model) -> AccessSchema.of(model) }

    /** The walks this node cannot complete, an aggregate of theirs being one it computes only a part of. */
    private val partials = PartialScans(time)

    /** The claims and cached walks of each type, tracking epochs, schema crossings, and absent stores. */
    private val claims = AccessWalkClaims(schemas, logOf, membership, epochs, partials::done)

    init {
        if (ownsMembership) {
            membership.onReenter {
                epochs.clear()
                bumpForeign(throwOnFailure = true)
            }
        }
    }

    /** The other stores of each type's history ([target]): the indices of its streams. */
    private val targets = AccessWalkTargets(options.stampBatch, skips)

    /** The writer-subscription checkpoint barrier each walk waits on before stamping. */
    private val writers = AccessWalkWriters(progressOf)

    /** How far a stamp may go: through the streams each target's own subscription passed. */
    private val restamps = AccessRestamps(targets, progressOf)

    /** The pace of each type's walk on this node. */
    private val paces = ConcurrentHashMap<AggregateType, WalkPace>()

    /** The types of the aggregates this node did not stamp, computing only a part of their states: warned of once each. */
    private val partly = ConcurrentHashMap.newKeySet<AggregateType>()

    @Volatile
    private var loop: Job? = null

    /** The walk of each type, as this node last read or claimed it. */
    fun walks(): Map<AggregateType, AccessWalk> = claims.walks()

    /** The walk of [type] of this node's access schema, as this node last read or claimed it; null otherwise. */
    fun ownWalk(type: AggregateType): AccessWalk? = claims.ownWalk(type)

    /** Whether the walk of [type] of this node's access schema is still to complete cleanly. */
    fun pending(type: AggregateType): Boolean = claims.pending(type)

    /** The share of the time the walk of [type] takes now on this node ([WalkPace.share]); null before it walked here. */
    fun share(type: AggregateType): Double? = paces[type]?.share

    /** This node's access schema of [type]; null if [type]'s log does not keep walks. */
    internal fun schemaOf(type: AggregateType): String? = schemas[type]

    /** Linearizably reads [type]'s walk from its store, updating the cache and [epochs]. */
    internal suspend fun readWalk(type: AggregateType): AccessWalk? = claims.readWalk(type)

    /** Idempotently marks a foreign-schema [walk] crossed when `walk.crossings == 0`. */
    internal suspend fun markCrossed(type: AggregateType, walk: AccessWalk) = claims.markCrossed(type, walk)

    /** Bumps `crossings` once on every existing foreign-schema walk at startup and learns initial claim epochs. */
    internal suspend fun bumpForeign(throwOnFailure: Boolean = false) = claims.bumpForeign(throwOnFailure)

    /**
     * Adds [stamps], another store of [type]'s history (an index of its streams, which a sink writes and follows the
     * changes of itself), to what [stampCurrent] stamps: a walk waits for its [subscription] to pass the walk's heads,
     * a catch-up for it to pass the entry, and no stamp of the log goes past what it passed.
     */
    fun target(type: AggregateType, stamps: AccessStamps, subscription: String? = null) {
        if (type in models) {
            targets.add(type, stamps, subscription)
            subscription?.let { writers.register(type, it) }
        }
    }

    /** Whether a store besides the log stamps [type]'s history ([target]). */
    fun targeted(type: AggregateType): Boolean = targets.of(type).any { it.store.stampsHistory }

    /** Whether a stamp of [type] waits for the subscription of another store of its history ([AccessRestamps]). */
    internal fun waitsForTargets(type: AggregateType): Boolean = restamps.waitsFor(type)

    /** [type]'s log as its store gives it, before the hand-over wraps it: what stamps and walks its history. */
    fun logOf(type: AggregateType): EventLog? = logOf.invoke(type)

    /** Runs [maintain] in [scope], at once and again immediately while a walk remains on this node, else after interval. */
    fun start(scope: CoroutineScope) {
        loop = scope.launchLoop("access walks of $context") {
            val walking = reportRound("advance the access walks") { maintain() }
            if (walking != true) {
                delay(options.interval)
            }
        }
    }

    /** Stops the runs, releases walk leases, and leaves membership when owned by this instance. */
    suspend fun stop() {
        loop?.cancelAndJoin()
        loop = null
        partials.clear()
        if (ownsMembership) {
            membership.endHeartbeats()
        }
        schemas.keys.forEach { leases.release(walkGroup(it), 0, node) }
        if (ownsMembership) {
            membership.leave()
        }
    }

    /**
     * One run: refreshes claims, then advances the walks this node leads, up to one interval, but those it leaves to a
     * node that computes whole states ([partials]). Whether there is more to do at once: a walk goes on.
     */
    suspend fun maintain(): Boolean {
        val failures = claims.refresh()
        skips?.refresh()
        val deadline = time.markNow() + options.interval
        var walking = false
        for (type in schemas.keys) {
            val walk = claims.ownWalk(type)?.takeIf { !it.completed && !partials.leaves(type, it) } ?: continue
            if (deadline.hasPassedNow()) {
                break
            }
            failures.attempt(type) {
                walking = (writers.ready(type, walk) && walk(type, walk, deadline)) || walking
            }
        }
        failures.throwFirst()
        return walking
    }

    /** Whether the walk of [type] stamps the stream at [position]. */
    suspend fun covers(type: AggregateType, position: LogPosition?): Boolean = claims.covers(type, position)

    /**
     * Stamps the history of [ref], of [model], with the attributes of its current state, as of its last version and
     * [epoch], in its other stores ([target]) and then its log, through the last stream every target's own subscription
     * passed ([AccessRestamps]), which is the version answered: the last one of all without such a target. Null when its
     * log keeps no stamps or holds none of it. Where this node computes only a part of its state, nothing is stamped: a
     * [PartialStateAccessException].
     *
     * With [position], the log entry a subscription catches up on, nothing is stamped either until each of them passed
     * that entry: a [TargetCatchUpPendingException] until then.
     */
    suspend fun stampCurrent(
        model: AggregateModel<*>,
        ref: AggregateRef,
        cause: Cause,
        epoch: Int = epochs.get(ref.type),
        position: LogPosition? = null,
    ): Stamped? = stampAfterClaim(model, ref, cause, epoch, position, skipped = false)

    /**
     * [stampCurrent] for an entry a retry of `wow.access` handles: an aggregate whose history does not replay, or whose
     * stamps a store refuses, is parked for the walks instead ([skips]) and answered with null, so that it holds none of
     * its later entries back.
     */
    internal suspend fun stampCurrentRetried(
        model: AggregateModel<*>,
        ref: AggregateRef,
        epoch: Int,
        position: LogPosition?,
    ): Stamped? {
        var stamped: Stamped? = null
        attemptPart(ref) { stamped = stampAfterClaim(model, ref, Cause.CATCH_UP, epoch, position, skipped = true) }
        return stamped
    }

    private suspend fun stampAfterClaim(
        model: AggregateModel<*>,
        ref: AggregateRef,
        cause: Cause,
        epoch: Int,
        position: LogPosition?,
        skipped: Boolean,
    ): Stamped? = afterClaim(ref.type) { walks, claimed ->
        val resolvedEpoch = if (epoch > 0) epoch else claimed.walk?.takeIf { it.schema == schemas[ref.type] }?.epoch ?: 0
        val stores = Stores.Every(position)
        stampCurrentInClaim(claimed, walks, model, ref, cause, resolvedEpoch, skipped, stores).madeOf(ref)
    }

    /** The stores of a history a stamp goes to, and in what order: how it keeps the rule of [AccessRestamps]. */
    private sealed interface Stores {
        /** The targets, then the log. [entry]: the log entry caught up on; null for a retry, which waits for none. */
        class Every(val entry: LogPosition? = null) : Stores

        /** A walk's: the log now, through what is [passed], and the targets with the page's other [stamps]. */
        class Page(val stamps: MutableList<AccessStamp>, val passed: PassedPositions?) : Stores

        /** A Sink's own [store] alone, once its retry wrote what a parking held back: the log is not touched. */
        class Copy(val store: AccessStamps) : Stores
    }

    private sealed interface StampResult {
        /** Stamped through the version of [stamped], 0 for nothing yet, as of [head], the last version read. */
        data class Done(val stamped: Stamped, val head: Int) : StampResult
        data object Empty : StampResult

        /** Nothing is stamped: this node computes the state without the fields [leftOut] of its events. */
        data class Partial(val leftOut: Set<String>) : StampResult
        data object ClaimLost : StampResult
    }

    /** What a stamp of [ref] outside a walk came to; one this node could not make fails, and never passes for made. */
    private fun StampResult.madeOf(ref: AggregateRef): Stamped? = when (this) {
        is StampResult.Done -> stamped
        StampResult.Empty -> null
        is StampResult.Partial -> throw PartialStateAccessException(ref, leftOut)
        StampResult.ClaimLost -> claimLost(ref)
    }

    private fun claimLost(ref: AggregateRef): Nothing =
        throw StorageUnavailableException("Model membership or access walk claim lost while stamping $ref.")

    private suspend fun <T> afterClaim(type: AggregateType, block: suspend (AccessWalks, ClaimedLog) -> T): T? {
        val walks = walksOf(type) ?: return null
        return walks.afterClaim(type) { claimed ->
            claimed.walk?.let { claims.recorded(type, it) }
            block(walks, claimed)
        }
    }

    private suspend fun stampCurrentInClaim(
        claimed: ClaimedLog,
        stamps: AccessStamps,
        model: AggregateModel<*>,
        ref: AggregateRef,
        cause: Cause,
        epoch: Int,
        skipped: Boolean,
        stores: Stores,
    ): StampResult {
        if (membershipLapsed()) return StampResult.ClaimLost
        val started = time.markNow()
        val fold: (() -> CachedState) -> CachedState = if (skipped) ({ replaying(ref, it) }) else ({ it() })
        val seen = HistoryStampState()
        var lastUnstamped = 0
        val streams = claimed.read(ref).onEach { stream ->
            seen.observe(stream)
            if (stream.needsStamp(model, epoch)) lastUnstamped = stream.version
        }
        val replayed = gate.replay(ref) { kernel.replay(model, ref, streams, fold) } ?: return StampResult.Empty
        if (model.accessAttributes.isNotEmpty() && !replayed.state.whole) {
            leftUnstamped(ref, replayed.state.leftOut)
            return StampResult.Partial(replayed.state.leftOut)
        }
        val deriveAccess = {
            AccessValues.ofStream(kernel.accessOf(model, replayed.state.state), replayed.state.scope)
        }
        val access = if (skipped) replaying(ref, deriveAccess) else deriveAccess()
        val head = replayed.last.version
        val reach = when (stores) {
            is Stores.Every -> restamps.reach(claimed, ref, head, lastUnstamped, restamps.passed(ref, stores.entry))
            is Stores.Page -> restamps.reach(claimed, ref, head, lastUnstamped, stores.passed)
            is Stores.Copy -> head
        }
        if (claimLapsed(ref.type, epoch)) return StampResult.ClaimLost
        if (reach > 0) {
            val written = write(AccessStamp(ref, access, head, epoch, 1, reach + 1), stamps, stores, seen)
            val millis = started.elapsedNow().inWholeMilliseconds
            observer.observed(ObservedEvent.AccessStamped(ref.type, cause, written, millis))
        }
        return StampResult.Done(Stamped(reach, access, epoch), head)
    }

    /** Writes [stamp] to [stores], [log] being the history's own; the streams it wrote there, or in the one copy. */
    private suspend fun write(stamp: AccessStamp, log: AccessStamps, stores: Stores, seen: HistoryStampState): Int {
        if (stores is Stores.Copy) return stores.store.stampAllIn(listOf(stamp), options.stampBatch)
        // The log last: its epoch tells an entry caught up on, whichever node reads it next.
        if (stores is Stores.Every) restamps.stampTargets(stamp)
        val written = if (seen.alreadyCurrent(stamp)) 0 else log.stampIn(stamp, options.stampBatch)
        if (stores is Stores.Page) stores.stamps += stamp
        return written
    }

    private fun membershipLapsed(): Boolean = (!ownsMembership || membership.hasEntered) && !membership.held

    private fun me.ahoo.wow.spi.log.EventStreamRecord.needsStamp(model: AggregateModel<*>, epoch: Int): Boolean {
        val held = access
        return held == null || !AccessValues.hasDeclaredNames(held, model.accessNames) ||
            (epoch > 0 && accessEpoch != epoch)
    }

    /** Whether this node may not stamp [type] at [epoch] any more: its membership, or the claim, is another's by now. */
    private suspend fun claimLapsed(type: AggregateType, epoch: Int): Boolean =
        membershipLapsed() || (epoch > 0 && !claimStillHeld(type, epoch))

    private suspend fun claimStillHeld(type: AggregateType, epoch: Int): Boolean {
        val verified = walksOf(type)?.walk(type)
        if (verified == null || verified.epoch != epoch) {
            verified?.let { claims.recorded(type, it) }
            return false
        }
        return true
    }

    private fun leftUnstamped(ref: AggregateRef, leftOut: Set<String>) {
        val message = {
            "The history of $ref keeps its access attributes: this node computes its state without the fields " +
                "${leftOut.sorted().take(MAX_FIELDS)} of its events. A node that knows them stamps it; name a field no " +
                "release is to read in @JsonIgnoreProperties."
        }
        if (partly.add(ref.type)) logger.warn(message) else logger.debug(message)
    }

    /**
     * Stamps the history of [ref] once a retry handled the entries a parking held back: in [copy] alone, the store a
     * Sink's subscription writes; without one, for `wow.access`, in every store as a catch-up does, through what the
     * targets' subscriptions passed, a later stream left to its own entry. Where this node computes only a part of its
     * state, the retry fails and the parking stays ([PartialStateAccessException]).
     */
    internal suspend fun stampRetried(ref: AggregateRef, copy: AccessStamps? = null) {
        val model = models[ref.type] ?: return
        val stores = if (copy == null) Stores.Every() else Stores.Copy(copy)
        attemptPart(ref) {
            afterClaim(ref.type) { walks, claimed ->
                val epoch = epochOf(claimed, ref.type)
                stampCurrentInClaim(claimed, walks, model, ref, Cause.CATCH_UP, epoch, skipped = true, stores)
                    .madeOf(ref)
            }
        }
    }

    /** The claim epoch a retry stamps [type] at: its walk's, of this node's access schema, else the one known here. */
    private fun epochOf(claimed: ClaimedLog, type: AggregateType): Int =
        claimed.walk?.takeIf { it.schema == schemas[type] }?.epoch ?: epochs.get(type)

    /** Runs [stamp] of [ref], which is parked for the walks when its history or a store will not have it ([skips]). */
    private suspend fun attemptPart(ref: AggregateRef, stamp: suspend () -> Unit) {
        skips?.attemptPart(ref, stamp) ?: stamp()
    }

    /** Tells each type's log the access schema this node serves for it before stores are created. */
    fun serve() {
        schemas.keys.groupBy { checkNotNull(walksOf(it)) }.forEach { (walks, types) ->
            walks.serve(types.associateWith { schemas.getValue(it) })
        }
    }

    /** Enters model membership and bumps any existing foreign-schema walks (for standalone usage/tests). */
    suspend fun enter(scope: CoroutineScope) {
        if (ownsMembership) {
            membership.enter(scope)
        }
        bumpForeign()
    }

    /** Walks [type] from [start] under its walk lease via [ClaimedRun], scoped by [AccessWalks.afterClaim]. */
    private suspend fun walk(type: AggregateType, start: AccessWalk, deadline: TimeMark): Boolean {
        val lease = walkGroup(type)
        val asked = time.markNow()
        leases.acquire(lease, 0, node, options.leaseTtl) ?: return false
        val walks = checkNotNull(walksOf(type))
        val model = models.getValue(type)
        val pace = paces.computeIfAbsent(type) { WalkPace(options.walkShare, options.walkRate, time) }
        val held = WalkLease(leases, node, lease, options.leaseTtl, time, asked)
        val paced = PacedWalk(type, pace, held, gate, time)
        var passed: PassedPositions? = null
        val work = AccessWalkWork(
            type = type,
            walks = walks,
            options = options,
            claims = claims,
            targets = targets,
            membership = membership,
            observer = observer,
            pace = pace,
            held = held,
            paced = paced,
            partials = partials,
            currentWalk = {
                currentWalk(type, start, walks, lease)?.also { passed = writers.passed(type, it) }
            },
            stampOne = { claimed, ref, epoch, stamps ->
                stampPaced(claimed, walks, model, ref, epoch, paced, Stores.Page(stamps, passed))
            },
        )
        val end = ClaimedRun(held, work).run { !deadline.hasPassedNow() }
        work.left?.let { partials.leave(type, it, progressed = work.advanced || !it.done) }
        return when (end) {
            ClaimedRun.End.DEADLINE -> true
            ClaimedRun.End.LEASE_LOST -> leaseLost(type)
            ClaimedRun.End.DONE, ClaimedRun.End.MOVED -> {
                leases.release(lease, 0, node)
                false
            }
        }
    }

    private suspend fun currentWalk(
        type: AggregateType,
        start: AccessWalk,
        walks: AccessWalks,
        lease: LeaseGroup,
    ): AccessWalk? {
        val current = walks.walk(type)?.also { claims.recorded(type, it) }
            ?.takeIf { it.schema == start.schema && !it.completed && writers.ready(type, it) }
        if (current == null) leases.release(lease, 0, node)
        return current
    }

    private fun leaseLost(type: AggregateType): Boolean {
        logger.info { "The access walk of $type stops here: its lease was lost, and the node that holds it walks on." }
        return false
    }

    private suspend fun movedOn(claimed: ClaimedLog, ref: AggregateRef, version: Int): Boolean =
        claimed.positionOf(ref, version + 1) != null

    private suspend fun stampPaced(
        claimed: ClaimedLog,
        stamps: AccessStamps,
        model: AggregateModel<*>,
        ref: AggregateRef,
        epoch: Int,
        run: PacedWalk,
        page: Stores.Page,
    ): WalkStampOutcome {
        var outcome: WalkStampOutcome = WalkStampOutcome.STAMPED
        val done = run.stamping {
            attempt(ref, resolves = { outcome == WalkStampOutcome.STAMPED }) {
                val result = stampCurrentInClaim(claimed, stamps, model, ref, Cause.WALK, epoch, skipped = true, page)
                outcome = when (result) {
                    StampResult.ClaimLost -> WalkStampOutcome.ABORTED
                    // Neither stamped nor failed: the walk's record stays before it, and an entry that parks it stays.
                    is StampResult.Partial -> WalkStampOutcome.Partial(result.leftOut)
                    is StampResult.Done, StampResult.Empty -> WalkStampOutcome.STAMPED
                }
            }
        }
        return if (done) outcome else WalkStampOutcome.SKIPPED
    }

    private suspend fun attempt(ref: AggregateRef, resolves: () -> Boolean = { true }, work: suspend () -> Unit): Boolean =
        skips?.attempt(ref, resolves = resolves, work = work) ?: run {
            work()
            true
        }

    /**
     * An operator's retry of [ref], which the walk skipped: stamped as a catch-up stamps it, through what the targets'
     * subscriptions passed, a later stream left to its own entry. It stays parked where this node computes only a part of
     * its state, for a node that computes all of it.
     */
    suspend fun retry(ref: AggregateRef): Boolean = retry(ref, parkingId = null) == RetryOutcome.RESOLVED

    internal suspend fun retry(ref: AggregateRef, parkingId: String?): RetryOutcome {
        val model = models[ref.type] ?: return RetryOutcome.PARKED
        val skips = skips ?: return RetryOutcome.PARKED
        return skips.retry(ref, parkingId) {
            afterClaim(ref.type) { walks, claimed ->
                val epoch = epochOf(claimed, ref.type)
                stampedLast(claimed, ref) {
                    stampCurrentInClaim(claimed, walks, model, ref, Cause.WALK, epoch, skipped = true, Stores.Every())
                }
            } ?: true
        }
    }

    /**
     * Runs [stamp] of [ref], and once more when it committed again meanwhile; false when this node does not stamp it,
     * computing only a part of its state.
     */
    private suspend fun stampedLast(claimed: ClaimedLog, ref: AggregateRef, stamp: suspend () -> StampResult): Boolean {
        val first = stamp()
        val last = if (first is StampResult.Done && movedOn(claimed, ref, first.head)) stamp() else first
        if (last === StampResult.ClaimLost) claimLost(ref)
        return last !is StampResult.Partial
    }

    private fun walksOf(type: AggregateType): AccessWalks? = logOf(type)?.accessWalks

    private fun walkGroup(type: AggregateType): LeaseGroup =
        LeaseGroup.of(group.service, "${group.name}#access-walk/${type.name}")

    override fun toString(): String = "AccessWalking($context)"

    @InternalWowApi
    companion object {
        private val logger = KotlinLogging.logger {}

        /** The left-out fields a line names at most. */
        private const val MAX_FIELDS = 5
    }
}
