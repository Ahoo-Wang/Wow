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
import kotlinx.coroutines.CancellationException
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
import me.ahoo.wow.spi.StorageTimeoutException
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
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The epoch-fenced access walks of one bounded context, on every node, every [AccessStampOptions.interval]: stamps
 * each aggregate type's history (in its log and registered target indices) with the attributes of its aggregates'
 * current states under the claim's epoch. Snapshots are rebuilt independently by [me.ahoo.wow.runtime.snapshot.SnapshotMaintenance].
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

    /** The claims and cached walks of each type, tracking epochs, schema crossings, and absent stores. */
    private val claims = AccessWalkClaims(schemas, logOf, membership, epochs)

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

    /** The pace of each type's walk on this node. */
    private val paces = ConcurrentHashMap<AggregateType, WalkPace>()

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
     * changes of itself), to what [stampCurrent] stamps, and waits for its [subscription] to pass the walk's heads.
     */
    fun target(type: AggregateType, stamps: AccessStamps, subscription: String? = null) {
        if (type in models) {
            targets.add(type, stamps)
            subscription?.let { writers.register(type, it) }
        }
    }

    /** Whether a store besides the log stamps [type]'s history ([target]). */
    fun targeted(type: AggregateType): Boolean = targets.of(type).any { it.stampsHistory }

    /** [type]'s log as its store gives it, before the hand-over wraps it: what stamps and walks its history. */
    fun logOf(type: AggregateType): EventLog? = logOf.invoke(type)

    /** Runs [maintain] in [scope], at once and again immediately while a walk remains on this node, else after interval. */
    fun start(scope: CoroutineScope) {
        loop = scope.launchLoop("access walks of $context") {
            val walking = reportRound("advance the access walks") { maintained() }
            if (walking != true) {
                delay(options.interval)
            }
        }
    }

    /** [maintain], a failure but an outage told at once and each time: only an operator mends a refusing store. */
    private suspend fun maintained(): Boolean = try {
        maintain()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        tellRefusal(failure)
        throw failure
    }

    private fun tellRefusal(failure: Exception) {
        if (failure !is StorageUnavailableException && failure !is StorageTimeoutException) {
            logger.error(failure.redacted()) {
                "The access walks of $context failed; they run again: ${failure.message}"
            }
        }
    }

    /** Stops the runs, releases walk leases, and leaves membership when owned by this instance. */
    suspend fun stop() {
        loop?.cancelAndJoin()
        loop = null
        if (ownsMembership) {
            membership.endHeartbeats()
        }
        schemas.keys.forEach { leases.release(walkGroup(it), 0, node) }
        if (ownsMembership) {
            membership.leave()
        }
    }

    /** One run: refreshes claims, then advances walks this node leads, up to one interval. */
    suspend fun maintain(): Boolean {
        val failures = claims.refresh()
        skips?.refresh()
        val deadline = time.markNow() + options.interval
        var walking = false
        for (type in schemas.keys) {
            val walk = claims.ownWalk(type)?.takeIf { !it.completed } ?: continue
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
     * Stamps the whole history of [ref], of [model], with the attributes of its current state, as of its last version
     * and [epoch], in its log and its other stores ([target]); null when its log keeps no stamps or holds none of it.
     */
    suspend fun stampCurrent(
        model: AggregateModel<*>,
        ref: AggregateRef,
        cause: Cause,
        epoch: Int = epochs.get(ref.type),
    ): Stamped? = afterClaim(ref.type) { walks, claimed ->
        val resolvedEpoch = if (epoch > 0) epoch else claimed.walk?.takeIf { it.schema == schemas[ref.type] }?.epoch ?: 0
        when (val result = stampCurrentInClaim(claimed, walks, model, ref, cause, resolvedEpoch, skipped = false)) {
            is StampResult.Done -> result.stamped
            StampResult.Empty -> null
            StampResult.ClaimLost -> claimLost(ref)
        }
    }

    private sealed interface StampResult {
        data class Done(val stamped: Stamped) : StampResult
        data object Empty : StampResult
        data object ClaimLost : StampResult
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
        targetStamps: MutableList<AccessStamp>? = null,
        copy: AccessStamps? = null,
    ): StampResult {
        if (membershipLapsed()) return StampResult.ClaimLost
        val started = time.markNow()
        val fold: (() -> CachedState) -> CachedState = if (skipped) ({ replaying(ref, it) }) else ({ it() })
        val seen = if (copy === stamps) HistoryStampState() else null
        val streams = claimed.read(ref).onEach { seen?.observe(it) }
        val replayed = gate.replay(ref) { kernel.replay(model, ref, streams, fold) } ?: return StampResult.Empty
        val deriveAccess = {
            AccessValues.ofStream(kernel.accessOf(model, replayed.state.state), replayed.state.scope)
        }
        val access = if (skipped) replaying(ref, deriveAccess) else deriveAccess()
        val head = replayed.last.version
        if (membershipLapsed() || (epoch > 0 && !claimStillHeld(ref.type, epoch))) return StampResult.ClaimLost
        val stamp = AccessStamp(ref, access, head, epoch, 1, head + 1)
        val written = applyStamp(stamps, copy, seen, stamp)
        recordTargets(targetStamps, copy, stamp)
        val millis = started.elapsedNow().inWholeMilliseconds
        observer.observed(ObservedEvent.AccessStamped(ref.type, cause, written, millis))
        return StampResult.Done(Stamped(head, access, epoch))
    }

    private fun membershipLapsed(): Boolean = (!ownsMembership || membership.hasEntered) && !membership.held

    private suspend fun claimStillHeld(type: AggregateType, epoch: Int): Boolean {
        val verified = walksOf(type)?.walk(type)
        if (verified == null || verified.epoch != epoch) {
            verified?.let { claims.recorded(type, it) }
            return false
        }
        return true
    }

    private suspend fun applyStamp(
        stamps: AccessStamps,
        copy: AccessStamps?,
        seen: HistoryStampState?,
        stamp: AccessStamp,
    ): Int = when {
        copy != null && copy !== stamps -> copy.stampAllIn(listOf(stamp), options.stampBatch)
        seen?.alreadyCurrent(stamp) == true -> 0
        else -> stamps.stampIn(stamp, options.stampBatch)
    }

    private suspend fun recordTargets(
        targetStamps: MutableList<AccessStamp>?,
        copy: AccessStamps?,
        stamp: AccessStamp,
    ) {
        when {
            targetStamps != null -> targetStamps += stamp
            copy == null -> targets.stamp(stamp)
        }
    }

    /**
     * Stamps the history of [ref] in [copy] alone once a retry handled the entries a parking held back.
     */
    internal suspend fun stampRetried(ref: AggregateRef, copy: AccessStamps? = logOf(ref.type)?.accessWalks) {
        val model = models[ref.type] ?: return
        val stamp: suspend () -> Unit = {
            afterClaim(ref.type) { walks, claimed ->
                val epoch = claimed.walk?.takeIf { it.schema == schemas[ref.type] }?.epoch ?: epochs.get(ref.type)
                if (stampCurrentInClaim(claimed, walks, model, ref, Cause.CATCH_UP, epoch, skipped = true, copy = copy) ===
                    StampResult.ClaimLost
                ) {
                    claimLost(ref)
                }
            }
        }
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
        val work = WalkWork(type, start, walks, model, pace, held, paced, lease)
        return when (ClaimedRun(held, work).run { !deadline.hasPassedNow() }) {
            ClaimedRun.End.DEADLINE -> true
            ClaimedRun.End.LEASE_LOST -> leaseLost(type)
            ClaimedRun.End.DONE, ClaimedRun.End.MOVED -> {
                leases.release(lease, 0, node)
                false
            }
        }
    }

    private inner class WalkWork(
        private val type: AggregateType,
        private val start: AccessWalk,
        private val walks: AccessWalks,
        private val model: AggregateModel<*>,
        private val pace: WalkPace,
        private val held: WalkLease,
        private val paced: PacedWalk,
        private val lease: LeaseGroup,
    ) : ClaimedRun.Work<AccessWalk, AggregateRef> {
        private var pageNext: String? = null
        private var claimMoved = false
        private var claimed: ClaimedLog? = null
        private val pageStamps = ArrayList<AccessStamp>()
        private var pageStamped = 0

        override suspend fun claim(): AccessWalk? = currentWalk(type, start, walks, lease)

        override suspend fun <T> reading(claim: AccessWalk, block: suspend () -> T): T =
            walks.afterClaim(type) { current ->
                current.walk?.let { claims.recorded(type, it) }
                claimMoved = current.walk == null || current.walk?.epoch != claim.epoch
                claimed = current
                try {
                    block()
                } finally {
                    claimed = null
                }
            }

        override suspend fun page(claim: AccessWalk): List<AggregateRef> {
            if (claimMoved) return emptyList()
            pageStamps.clear()
            pageStamped = 0
            val page = checkNotNull(claimed).aggregates(claim.cursor, pace.pageOf(options.walkBatch, options.interval))
            pageNext = page.next
            return page.refs
        }

        override suspend fun visit(claim: AccessWalk, row: AggregateRef): Boolean {
            when (stampPaced(checkNotNull(claimed), walks, model, row, claim.epoch, paced, pageStamps)) {
                StampOutcome.STAMPED -> pageStamped++
                StampOutcome.SKIPPED -> Unit
                StampOutcome.ABORTED -> {
                    claimMoved = true
                    return false
                }
            }
            return true
        }

        override suspend fun turned(claim: AccessWalk, page: List<AggregateRef>): AccessWalk? {
            if (targets.flush(type, pageStamps) && !held.keep()) return null
            if (!restampMoved(claim)) return null
            return advance(claim, pageNext, pageStamped, completed = pageNext == null)
        }

        override suspend fun ended(claim: AccessWalk): AccessWalk? {
            if (claimMoved) return null
            advance(claim, cursor = null, stamped = 0, completed = true)
            return null
        }

        private suspend fun restampMoved(claim: AccessWalk): Boolean {
            val current = checkNotNull(claimed)
            val moved = ArrayList<AggregateRef>()
            for (stamp in pageStamps) {
                if (paced.other { movedOn(current, stamp.ref, stamp.asOf) }) {
                    moved += stamp.ref
                }
                if (!held.keep()) return false
            }
            if (moved.isEmpty()) return true
            val restamps = ArrayList<AccessStamp>(moved.size)
            for (ref in moved) {
                if (stampPaced(current, walks, model, ref, claim.epoch, paced, restamps) == StampOutcome.ABORTED) {
                    claimMoved = true
                    return false
                }
                if (!held.keep()) return false
            }
            if (targets.flush(type, restamps) && !held.keep()) return false
            return true
        }

        private suspend fun advance(
            claim: AccessWalk,
            cursor: String?,
            stamped: Int,
            completed: Boolean,
        ): AccessWalk? {
            if (completed && claim.crossings == 0 && membership.foreignAccess(type)) {
                val crossed = claim.joined()
                if (walks.replace(type, claim, crossed)) {
                    claims.recorded(type, crossed)
                } else {
                    walks.walk(type)?.let { claims.recorded(type, it) }
                }
                return null
            }
            val next = claim.copy(
                cursor = cursor ?: claim.cursor,
                walked = claim.walked + stamped,
                completed = completed,
            )
            if (!walks.replace(type, claim, next)) {
                walks.walk(type)?.let { claims.recorded(type, it) }
                return null
            }
            claims.recorded(type, next)
            observer.observed(ObservedEvent.AccessWalked(type, stamped, next.completed))
            if (next.completed) {
                logger.info { "The access walk of $type is completed: ${next.walked} aggregates stamped." }
                return null
            }
            if (!held.renew()) {
                return null
            }
            return next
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

    private enum class StampOutcome { STAMPED, SKIPPED, ABORTED }

    private suspend fun stampPaced(
        claimed: ClaimedLog,
        stamps: AccessStamps,
        model: AggregateModel<*>,
        ref: AggregateRef,
        epoch: Int,
        run: PacedWalk,
        targetStamps: MutableList<AccessStamp>,
    ): StampOutcome {
        var aborted = false
        val done = run.stamping {
            attempt(ref, resolves = { !aborted }) {
                if (stampCurrentInClaim(claimed, stamps, model, ref, Cause.WALK, epoch, skipped = true, targetStamps) ===
                    StampResult.ClaimLost
                ) {
                    aborted = true
                }
            }
        }
        return when {
            aborted -> StampOutcome.ABORTED
            done -> StampOutcome.STAMPED
            else -> StampOutcome.SKIPPED
        }
    }

    private suspend fun attempt(ref: AggregateRef, resolves: () -> Boolean = { true }, work: suspend () -> Unit): Boolean =
        skips?.attempt(ref, resolves = resolves, work = work) ?: run {
            work()
            true
        }

    /** An operator's retry of [ref], which the walk skipped. */
    suspend fun retry(ref: AggregateRef): Boolean = retry(ref, parkingId = null) == RetryOutcome.RESOLVED

    internal suspend fun retry(ref: AggregateRef, parkingId: String?): RetryOutcome {
        val model = models[ref.type] ?: return RetryOutcome.PARKED
        val skips = skips ?: return RetryOutcome.PARKED
        return skips.retry(ref, parkingId) {
            afterClaim(ref.type) { walks, claimed ->
                val epoch = claimed.walk?.takeIf { it.schema == schemas[ref.type] }?.epoch ?: epochs.get(ref.type)
                stampedLast(claimed, ref) {
                    stampCurrentInClaim(claimed, walks, model, ref, Cause.WALK, epoch, skipped = true)
                }
            }
            true
        }
    }

    private suspend fun stampedLast(claimed: ClaimedLog, ref: AggregateRef, stamp: suspend () -> StampResult) {
        when (val first = stamp()) {
            StampResult.Empty -> return
            StampResult.ClaimLost -> claimLost(ref)
            is StampResult.Done -> if (movedOn(claimed, ref, first.stamped.version) && stamp() === StampResult.ClaimLost) {
                claimLost(ref)
            }
        }
    }

    private fun walksOf(type: AggregateType): AccessWalks? = logOf(type)?.accessWalks

    private fun walkGroup(type: AggregateType): LeaseGroup =
        LeaseGroup.of(group.service, "${group.name}#access-walk/${type.name}")

    override fun toString(): String = "AccessWalking($context)"

    @InternalWowApi
    companion object {
        private val logger = KotlinLogging.logger {}
    }
}
