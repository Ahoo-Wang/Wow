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
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The access walks of one bounded context, on every node, every [AccessStampOptions.interval]: each aggregate type's
 * history stamped with the attributes of its aggregates' current states, where no commit stamped it with the type's
 * current access schema ([AccessSchema]): a log an earlier version wrote, an import, an attribute the model declares
 * since, an access revision it raised since (a changed derivation of the same attributes).
 *
 * - **Claims**: the type's log records one walk of the type ([AccessWalks.walk]), of an access schema, with the log's
 *   frontiers when it was claimed as its heads ([EventLog.frontier], #8429). A node claims its own schema's when
 *   none is recorded, and in place of another schema's once no node of that one is left (each node is a member of
 *   `<context>#access`, serving `<aggregate>@<schema hash>` for its schema of each type, heartbeated on a timer of its
 *   own from [enter] until [stop] whatever a run takes, [AccessMembership]): a rolling deployment that changes the
 *   schema starts the walk once the last node of the old one stopped, so the walk reaches what that node wrote. A walk
 *   of this node's schema, once completed, is read again for [AccessStampOptions.memberTtl] from the node's first run
 *   ([unsettled]), then no more. A type whose log holds no store of its history yet ([AccessWalks.holds]) is not
 *   claimed, and its store is not created. The step that creates it records the walk completed for this node's schema,
 *   which the node's assembly tells each log ([serve]), since every stream it then holds was committed with its
 *   attributes; a store another writer created (an import, a tool) records none, and the first run after its first
 *   append claims its walk.
 * - **The walk**: the node that holds the type's walk lease (`<group>#access-walk/<aggregate>`) pages its aggregates
 *   ([AccessWalks.aggregates], at most [AccessStampOptions.walkBatch] a page) and stamps each one's whole history with
 *   its current attributes ([stampCurrent]), one aggregate after another, each in statements of its own. After a
 *   page's stamps it reads whether a commit came to each of its aggregates meanwhile, one seek each, and stamps those
 *   once more ([walkPage]). Then it records its cursor and count, so another node or a restart resumes it there; past
 *   the last page it is completed.
 * - **Its pace**: the walk is background work on the store the commands write to, so it takes a bounded share of it
 *   by construction ([WalkPace]): after each aggregate it waits so that its stamping took at most
 *   [AccessStampOptions.walkShare] of the time, and so that it stamps at most [AccessStampOptions.walkRate] a second.
 *   Its own statements slow down as the store's load rises, from any node, and the pace with them. Each second it
 *   reads whether the log store's writes pressed ([ReplayGate.pressed]): the share halves while they do, down to an
 *   eighth, and comes back an eighth a second while they do not. Its history reads run under the log store's query
 *   bulkhead ([ReplayGate.replay]); one the bulkhead refuses is a press too, and the aggregate is read again. A page
 *   holds as many aggregates as the last pace stamps in an interval, so the walk records its cursor about every
 *   interval, and it renews its lease within a page and while its pace waits ([WalkLease]). A renewal that answers
 *   nothing stops the run, which records nothing more: another node may walk the type now.
 * - **After the heads**: the walk reaches every stream up to its heads. A stream after them that carries no attributes
 *   (a node of an earlier version still running, an import) is the follower's: [AccessStamping] stamps its aggregate
 *   when it reads it ([covers]).
 * - **Behind a parking**: what a parking of `wow.access` or of a stamping Sink holds back does not hold the walk
 *   ([AccessWalkWriters]); its retry stamps the copy that subscription writes once more ([stampRetried]).
 * - **An aggregate it cannot read**: one whose history does not replay, or whose read or stamps fail in a way no retry
 *   changes, is parked under `wow.access.walk` ([skips]) and the walk goes on; any other failure stops the run, which
 *   resumes at the cursor. A skipped aggregate's history keeps the attributes it was stamped with before, or none, and
 *   an operator retries it ([retry]) or skips it. Without [skips], every failure stops the run.
 *
 * The walks are observable in the registry of each log (the walk's schema, heads, cursor, count and completion), in
 * the observer's [ObservedEvent.AccessWalked], [ObservedEvent.AccessStamped] and [ObservedEvent.MaintenanceSkipped],
 * and in the log.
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
    private val snapshots: AccessSnapshots = AccessSnapshots.NONE,
    private val address: () -> String = { node },
    private val observer: Observer = Observer.NONE,
    /** Where the walk's history reads run, and whether the log store's writes are pressed. */
    private val gate: ReplayGate = ReplayGate.OPEN,
    private val time: TimeSource = TimeSource.Monotonic,
    /** Where the walks park the aggregates they cannot read; none: a failure of one stops the run. */
    val skips: MaintenanceSkips? = null,
    /** Where each type's log group keeps its subscriptions' checkpoints; none: the walk stamps without waiting. */
    progressOf: (AggregateType) -> LogProgress? = { null },
) {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }

    /** This node's access schema of each type whose log keeps walks. */
    private val schemas: Map<AggregateType, String> =
        this.models.filterKeys { walksOf(it) != null }.mapValues { (_, model) -> AccessSchema.of(model) }

    /** This node's membership in the context's walks, serving its schema of each type. */
    private val membership = AccessMembership(group, node, schemas, leases, options.memberTtl, address, time)

    /** The claims and cached walks of each type, tracking schema crossings and absent stores. */
    private val claims = AccessWalkClaims(
        schemas,
        logOf,
        membership,
        onChanged = ::walkChanged,
        onClaimed = { writers.forget(it) },
        settling = options.memberTtl,
        time,
    )

    /** The other stores of each type's history ([target]): the indices of its streams. */
    private val targets = AccessWalkTargets(options.stampBatch, isolates = skips != null, ::attemptPart)

    /** Listeners notified when a type's walk state changes or an aggregate's history is stamped. */
    private val onTypeChanged = CopyOnWriteArrayList<(AggregateType) -> Unit>()
    private val onRefStamped = CopyOnWriteArrayList<(AggregateRef) -> Unit>()

    /** The writer-subscription checkpoint barrier each walk waits on before stamping. */
    private val writers = AccessWalkWriters(progressOf)

    /** The pace of each type's walk on this node. */
    private val paces = ConcurrentHashMap<AggregateType, WalkPace>()

    @Volatile
    private var loop: Job? = null

    /** The walk of each type, as this node last read or claimed it. */
    fun walks(): Map<AggregateType, AccessWalk> = claims.walks()

    /**
     * The walk of [type] of this node's access schema, as this node last read or claimed it; null while the log records
     * none, or another schema's, which stays while a node of that schema is left ([AccessWalkClaims]): a rolling
     * deployment's that changes the schema, completed or not, says nothing of this node's, which has not started.
     */
    fun ownWalk(type: AggregateType): AccessWalk? = claims.ownWalk(type)

    /**
     * Whether the walk of [type] of this node's access schema is still to complete ([ownWalk]): claimed and not
     * completed, or not started while the log records another schema's.
     */
    fun pending(type: AggregateType): Boolean = claims.pending(type)

    /**
     * Whether what a follower remembers of the attributes of [type]'s streams may not be what its store holds, so it
     * compares a commit with the stream before it as the store holds it: a walk of [type] is [pending], or, when the
     * type declares attributes, this node started less than [AccessStampOptions.memberTtl] ago, and another may claim
     * the walk again without this one knowing yet.
     *
     * A type that declares none has the owner and the space alone, which are each stream's own scope whatever model
     * reads it: what a follower remembers of them stays right while another node walks, so a commit costs no read.
     */
    fun unsettled(type: AggregateType): Boolean =
        pending(type) || models[type]?.accessNames.orEmpty().isNotEmpty() && claims.unsettled(type)

    /** The share of the time the walk of [type] takes now on this node ([WalkPace.share]); null before it walked here. */
    fun share(type: AggregateType): Double? = paces[type]?.share

    /**
     * Adds [stamps], another store of [type]'s history (an index of its streams, which a sink writes and follows the
     * changes of itself), to what [stampCurrent] stamps: a walk reaches what it wrote before, and waits for its
     * [subscription] to pass the walk's heads when named.
     */
    fun target(type: AggregateType, stamps: AccessStamps, subscription: String? = null) {
        if (type in models) {
            targets.add(type, stamps)
            stamps.observeWalk { unsettled(type) }
            subscription?.let { writers.register(type, it) }
        }
    }

    /**
     * Registers listeners notified when a type's walk changes ([onType]: claimed, crossed, advancing, or completed) or
     * when [stampCurrent] re-stamps an aggregate's history ([onRef]), so followers evict stale attribute memory.
     */
    internal fun onInvalidated(onType: (AggregateType) -> Unit, onRef: (AggregateRef) -> Unit) {
        onTypeChanged += onType
        onRefStamped += onRef
    }

    private fun walkChanged(type: AggregateType) {
        onTypeChanged.forEach { it(type) }
        targets.of(type).forEach { it.forget(type) }
    }

    /**
     * Whether a store besides the log stamps [type]'s history ([target]): a Sink that indexes its streams, excluding
     * targets that stamp only the current state ([AccessStamps.stampsHistory]).
     */
    fun targeted(type: AggregateType): Boolean = targets.of(type).any { it.stampsHistory }

    /** [type]'s log as its store gives it, before the hand-over wraps it: what stamps and walks its history. */
    fun logOf(type: AggregateType): EventLog? = logOf.invoke(type)

    /**
     * Runs [maintain] in [scope], at once and again at once while it leaves a walk of this node, else after an
     * interval. Until the first run claims them, the follower leaves the streams without attributes to the walks
     * ([covers]).
     */
    fun start(scope: CoroutineScope) {
        loop = scope.launchLoop("access walks of $context") {
            val walking = try {
                maintain()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // A run that fails is logged; the next one tries again.
                failure: Exception,
            ) {
                logFailure(failure)
                false
            }
            if (!walking) {
                delay(options.interval)
            }
        }
    }

    /**
     * Logs a run that failed, once a run: a store that was down, busy or slow ([StorageUnavailableException],
     * [StorageTimeoutException]) as a warning; any other failure, which the next run meets again (a store that refuses
     * the walk's writes, its grant taken away under a running node), as an error with its message: the walk does not
     * complete while it lasts, and `wow.access.walk.pending` reads 1 for its type.
     */
    private fun logFailure(failure: Exception) {
        if (failure is StorageUnavailableException || failure is StorageTimeoutException) {
            logger.warn(failure) { "The access walks of $context failed; they run again." }
        } else {
            logger.error(failure) { "The access walks of $context failed; they run again: ${failure.message}" }
        }
    }

    /**
     * Stops the runs and the membership's heartbeats, releases the walk leases this node holds and leaves its schema
     * memberships. A stop cut short before it leaves heartbeats no more, so the membership expires.
     */
    suspend fun stop() {
        loop?.cancelAndJoin()
        loop = null
        membership.endHeartbeats()
        schemas.keys.forEach { leases.release(walkGroup(it), 0, node) }
        membership.leave()
    }

    /**
     * One run: claims, then the walks this node leads, for at most an interval; whether one of them is left for this
     * node to walk on at once, so that its next run comes without waiting an interval. A log store that fails ends the
     * claims and walks of its own types alone, though one that fails slowly takes time from the others; the first
     * failure is thrown at the end.
     */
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

    /**
     * Whether the walk of [type] stamps the stream at [position]: the recorded walk's heads reach it, or no walk is
     * recorded yet, whose claim reads heads that will. A stream it does not reach is the follower's to stamp.
     */
    suspend fun covers(type: AggregateType, position: LogPosition?): Boolean = claims.covers(type, position)

    /**
     * Stamps the whole history of [ref], of [model], with the attributes of its current state, as of its last version,
     * in its log and its other stores ([target]), and rewrites its snapshot; null when its log keeps no stamps or
     * holds none of it.
     *
     * Its history is read under the replay gate, as the walk's is (RT-10): a stamping subscription's catch-up, one
     * whole history per aggregate an import's tail or an older node left unstamped, takes the log store's query
     * bulkhead, not the appends' connections. A refusal of the gate is thrown, the follower's to classify: the
     * store's [StorageBusyException][me.ahoo.wow.spi.StorageBusyException] as its cause is backpressure, retried.
     */
    suspend fun stampCurrent(
        model: AggregateModel<*>,
        ref: AggregateRef,
        cause: Cause,
    ): Stamped? = stampCurrent(model, ref, cause, skipped = false, snapshots)

    /**
     * [stampCurrent], streaming [ref]'s whole history from its log under [gate], its snapshot rewritten through
     * [rewrites]; a failure of its replay is the caller's to skip when it is [skipped] ([replaying]), else thrown as it
     * is, the follower's to classify. When [targetStamps] is given (a walk page), stamps for [targets] are appended
     * there so the page flushes them together through [AccessStamps.stampAllIn] (#8916). When [copy] is given (a retry),
     * it alone is stamped, the log only when one of its streams holds others: no pace bounds those writes.
     */
    private suspend fun stampCurrent(
        model: AggregateModel<*>,
        ref: AggregateRef,
        cause: Cause,
        skipped: Boolean,
        rewrites: AccessSnapshots,
        targetStamps: MutableList<AccessStamp>? = null,
        copy: AccessStamps? = null,
    ): Stamped? {
        val log = logOf(ref.type) ?: return null
        val stamps = log as? AccessStamps ?: return null
        val started = time.markNow()
        val fold: (() -> CachedState) -> CachedState = if (skipped) ({ replaying(ref, it) }) else ({ it() })
        // What the log's streams hold, when it is the copy of a retry.
        val held = if (copy === log) HashSet<Map<String, Any?>?>() else null
        val streams = log.read(ref).onEach { held?.add(it.access) }
        val replayed = gate.replay(ref) { kernel.replay(model, ref, streams, fold) } ?: return null
        val deriveAccess = {
            AccessValues.ofStream(kernel.accessOf(model, replayed.state.state), replayed.state.scope)
        }
        val access = if (skipped) replaying(ref, deriveAccess) else deriveAccess()
        val head = replayed.last.version
        onRefStamped.forEach { it(ref) }
        val stamp = AccessStamp(ref, access, head, 1, head + 1)
        val written = when {
            copy != null && copy !== log -> copy.stampAllIn(listOf(stamp), options.stampBatch)
            held?.singleOrNull() == access -> 0
            else -> stamps.stampIn(stamp, options.stampBatch)
        }
        when {
            targetStamps != null -> targetStamps += stamp
            copy == null -> targets.stamp(stamp)
        }
        rewrites.rewrite(ref, replayed)
        val millis = started.elapsedNow().inWholeMilliseconds
        observer.observed(ObservedEvent.AccessStamped(ref.type, cause, written, millis))
        return Stamped(head, access)
    }

    /**
     * Stamps the history of [ref] as [stampCurrent] does, in [copy] alone, the one a subscription that stamps writes (the
     * log for `wow.access`, its own index for a Sink): what that does once a retry handled the entries a parking held
     * back ([Subscription.afterRetry][me.ahoo.wow.runtime.subscription.Subscription.afterRetry]). Its checkpoint passed
     * them ([AccessWalkWriters]), so a walk may have stamped [copy] since the retry read them. A commit that comes
     * meanwhile waits in the aggregate's lane, and is then compared with what this left. An aggregate whose own data
     * fails it (a history that no longer replays, a stamp the store refuses) is parked as the walk parks it ([skips]).
     */
    internal suspend fun stampRetried(ref: AggregateRef, copy: AccessStamps? = logOf(ref.type) as? AccessStamps) {
        val model = models[ref.type] ?: return
        val stamp = suspend {
            stampCurrent(model, ref, Cause.CATCH_UP, skipped = true, AccessSnapshots.NONE, copy = copy)
            Unit
        }
        attemptPart(ref, stamp)
    }

    /**
     * Tells each type's log the access schema this node serves for it ([AccessWalks.serve]), before the log creates
     * any of their stores: a store it creates then records its walk completed. The node's assembly calls it.
     */
    fun serve() {
        schemas.keys.groupBy { checkNotNull(walksOf(it)) }.forEach { (walks, types) ->
            walks.serve(types.associateWith { schemas.getValue(it) })
        }
    }

    /**
     * Makes this node a member of the context's walks before it accepts commands, so a node of another schema reads
     * it among them ([claim]) before it appends, and keeps it one from now until [stop], heartbeated in [scope] at once
     * and then every third of [AccessStampOptions.memberTtl], whatever a run takes: the node's assembly calls it once
     * the node is ready to join, at its start or at its activation from standby.
     */
    suspend fun enter(scope: CoroutineScope) {
        membership.heartbeat()
        membership.keep(scope, "access walk membership of $context")
    }

    /**
     * Walks [type] from [start] under its walk lease, a page at a time, until [deadline] or its last page; whether this
     * node walks on at once in its next run: true when its deadline passed with the walk unfinished; false when the walk
     * is completed, or another node holds the lease, or this node lost it. The lease is renewed within a page and while
     * the pace waits ([WalkLease]): a renewal that answers nothing stops the run, which records nothing more, since
     * another node may walk the type now; the walk's record, which [pending] and its gauge read, stays unfinished.
     */
    private suspend fun walk(type: AggregateType, start: AccessWalk, deadline: TimeMark): Boolean {
        val lease = walkGroup(type)
        val asked = time.markNow()
        leases.acquire(lease, 0, node, options.leaseTtl) ?: return false
        val walks = checkNotNull(walksOf(type))
        var walk = currentWalk(type, start, walks, lease) ?: return false
        val model = models.getValue(type)
        val pace = paces.computeIfAbsent(type) { WalkPace(options.walkShare, options.walkRate, time) }
        val held = WalkLease(leases, node, lease, options.leaseTtl, time, asked)
        val run = PacedWalk(type, pace, held, gate, time)
        while (!deadline.hasPassedNow()) {
            val page = walks.aggregates(type, walk.cursor, pace.pageOf(options.walkBatch, options.interval))
            val stamped = walkPage(type, model, page.refs, run) ?: return leaseLost(type)
            val next = walk.copy(
                cursor = page.next ?: walk.cursor,
                walked = walk.walked + stamped,
                completed = page.next == null,
            )
            if (!walks.advance(type, walk, next.cursor, next.walked, next.completed)) {
                // Another schema was claimed or another node took the walk over and moved it on.
                walks.walk(type)?.let { claims.recorded(type, it) }
                leases.release(lease, 0, node)
                return false
            }
            walk = next
            claims.recorded(type, walk)
            observer.observed(ObservedEvent.AccessWalked(type, stamped, walk.completed))
            if (walk.completed) {
                leases.release(lease, 0, node)
                logger.info { "The access walk of $type is completed: ${walk.walked} aggregates stamped." }
                return false
            }
            if (!held.renew()) {
                return leaseLost(type)
            }
        }
        return true
    }

    /**
     * The walk of [type] recorded now, to walk under [lease]; null, the lease given back, when it is completed, another
     * schema's or absent, or claimed again since the run took up [start] and its heads not passed by the writers yet.
     */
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

    /** Stops the walk of [type] on this node, whose lease was lost: the node that holds it goes on from the record. */
    private fun leaseLost(type: AggregateType): Boolean {
        logger.info { "The access walk of $type stops here: its lease was lost, and the node that holds it walks on." }
        return false
    }

    /**
     * Stamps one page of [refs], then once more, as of its version by then, each aggregate a commit came to meanwhile
     * ([movedOn]): every copy of an event ends with the attributes of the latest version, also when a commit comes while
     * they are stamped. Returns how many it stamped, null when the [run] lost its lease.
     *
     * The walk stamps over what a copy's own follower (`wow.access`, a stamping Sink) compares a commit with, so the
     * look comes after the page's last stamp. Once is enough, by two things together: the walk was claimed after the
     * last commit of another schema, so a follower that compares a later commit with what its copy holds
     * ([unsettled]) finds the current schema's attributes before it; and one that lags, which reads a stream when the
     * log already has a later version's attributes on it, stamps those over the streams before it that hold an earlier
     * version's, whether they differ or not ([AccessStamps]).
     */
    private suspend fun walkPage(
        type: AggregateType,
        model: AggregateModel<*>,
        refs: List<AggregateRef>,
        run: PacedWalk,
    ): Int? {
        val stamps = ArrayList<AccessStamp>(refs.size)
        val stamped = stampPage(type, model, refs, run, stamps) ?: return null
        val moved = ArrayList<AggregateRef>()
        for (stamp in stamps) {
            if (run.other { movedOn(stamp.ref, stamp.asOf) }) {
                moved += stamp.ref
            }
            if (!run.held.keep()) return null
        }
        if (moved.isNotEmpty()) {
            stampPage(type, model, moved, run) ?: return null
        }
        return stamped
    }

    /** Stamps [refs] and flushes their batched target [stamps]; returns null when the [run] lost its lease. */
    private suspend fun stampPage(
        type: AggregateType,
        model: AggregateModel<*>,
        refs: List<AggregateRef>,
        run: PacedWalk,
        stamps: MutableList<AccessStamp> = ArrayList(refs.size),
    ): Int? {
        var stamped = 0
        snapshots.page(type) { rewrites ->
            for (ref in refs) {
                if (stampPaced(model, ref, run, rewrites, stamps)) {
                    stamped++
                }
                // A slow pace may hold a page longer than a share of the lease: it is renewed within the page.
                if (!run.held.keep()) break
            }
        }
        if (run.held.lost) {
            return null
        }
        if (targets.flush(type, stamps) && !run.held.keep()) {
            return null
        }
        return stamped
    }

    /** Whether a commit came to [ref] after [version]: one seek of a key, no replay the gate would hold. */
    private suspend fun movedOn(ref: AggregateRef, version: Int): Boolean =
        logOf(ref.type)?.positionOf(ref, version + 1) != null

    /**
     * Stamps [ref] as the walk does, its history read under the log store's query bulkhead, then waits as the pace of
     * [run] says. True when it is stamped, false when it is skipped ([skips]) or the lease was lost waiting to try
     * again.
     */
    private suspend fun stampPaced(
        model: AggregateModel<*>,
        ref: AggregateRef,
        run: PacedWalk,
        rewrites: AccessSnapshots,
        targetStamps: MutableList<AccessStamp>,
    ): Boolean = run.stamping { attempt(ref) { stampWalked(model, ref, rewrites, targetStamps) } }

    /**
     * Stamps [ref] as the walk does, its history read under the log store's query bulkhead, its snapshot rewritten
     * through [rewrites]: its page's, or a page of its own.
     */
    private suspend fun stampWalked(
        model: AggregateModel<*>,
        ref: AggregateRef,
        rewrites: AccessSnapshots = snapshots,
        targetStamps: MutableList<AccessStamp>? = null,
    ): Stamped? = stampCurrent(model, ref, Cause.WALK, skipped = true, rewrites, targetStamps)

    /** Runs [work] on [ref], skipped as [skips] says; true when it ran. */
    private suspend fun attempt(ref: AggregateRef, work: suspend () -> Unit): Boolean =
        skips?.attempt(ref, work = work) ?: run {
            work()
            true
        }

    /** Runs [work] on [ref], one part of its stamps, as [attempt] does, save that an entry parking [ref] stays. */
    private suspend fun attemptPart(ref: AggregateRef, work: suspend () -> Unit): Boolean =
        skips?.attemptPart(ref, work) ?: run {
            work()
            true
        }

    /**
     * An operator's retry of [ref], which the walk skipped: its history stamped with its current attributes, as the
     * walk does, once more when a commit came meanwhile ([walkPage]); true when it is, and its entry resolved. A failure
     * that skips it leaves the entry as it is.
     */
    suspend fun retry(ref: AggregateRef): Boolean = retry(ref, failedAt = null) == RetryOutcome.RESOLVED

    internal suspend fun retry(ref: AggregateRef, failedAt: Long?): RetryOutcome {
        val model = models[ref.type] ?: return RetryOutcome.PARKED
        val skips = skips ?: return RetryOutcome.PARKED
        return skips.retry(ref, failedAt) {
            stampedLast(ref) { stampWalked(model, ref) }
            true
        }
    }

    /** Runs [stamp], which stamps [ref], and again when a commit came meanwhile ([walkPage]). */
    private suspend fun stampedLast(ref: AggregateRef, stamp: suspend () -> Stamped?) {
        val stamped = stamp() ?: return
        if (movedOn(ref, stamped.version)) {
            stamp()
        }
    }

    private fun walksOf(type: AggregateType): AccessWalks? = logOf(type) as? AccessWalks

    private fun walkGroup(type: AggregateType): LeaseGroup =
        LeaseGroup.of(group.service, "${group.name}#access-walk/${type.name}")

    override fun toString(): String = "AccessWalking($context)"

    @InternalWowApi
    companion object {
        private val logger = KotlinLogging.logger {}
    }
}
