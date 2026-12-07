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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.replaying
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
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
 *   heads when it was claimed. A node claims its own schema's when none is recorded, and in place of another schema's
 *   once no node of that one is left (each node is a member of `<group>#access`, serving `<aggregate>@<schema hash>`
 *   for its schema of each type, heartbeated on a timer of its own from [enter] until [stop] whatever a run takes,
 *   [AccessMembership]): a rolling deployment that changes the schema starts the walk once the last node of
 *   the old one stopped, so the walk reaches what that node wrote. A walk of this node's schema, once completed, is
 *   not read again. A type whose log holds no store of its history yet ([AccessWalks.holds]) is not claimed, and its
 *   store is not created. The step that creates it records the walk completed for this node's schema, which the
 *   node's assembly tells each log ([serve]), since every stream it then holds was committed with its attributes; a
 *   store another writer created (an import, a tool) records none, and the first run after its first append claims
 *   its walk.
 * - **The walk**: the node that holds the type's walk lease (`<group>#access-walk/<aggregate>`) pages its aggregates
 *   ([AccessWalks.aggregates], at most [AccessStampOptions.walkBatch] a page) and stamps each one's whole history with
 *   its current attributes ([stampCurrent]), one aggregate after another, each in statements of its own. After each
 *   page it records its cursor and count, so another node or a restart resumes it there; past the last page it is
 *   completed.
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
 *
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
    private val group: String,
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
    private val membership = AccessMembership(group, node, schemas, leases, options.memberTtl, address)

    /** The walk of each type as last read or claimed. */
    private val walked = ConcurrentHashMap<AggregateType, AccessWalk>()

    /** The other stores of each type's history ([target]): the indices of its streams. */
    private val targets = ConcurrentHashMap<AggregateType, MutableList<AccessStamps>>()

    /** The writer-subscription checkpoint barrier each walk waits on before stamping. */
    private val writers = AccessWalkWriters(progressOf)

    /** While no walk of a type is recorded: the head of a partition read before the last read found none. */
    private val unclaimed = ConcurrentHashMap<Pair<AggregateType, Int>, Long>()

    /** The pace of each type's walk on this node. */
    private val paces = ConcurrentHashMap<AggregateType, WalkPace>()

    /** The types this node found without a store, read again after fewer runs each time. */
    private val absent = AbsentTypes()

    /**
     * The types whose walk of this node's schema is completed with nothing walked, that a run saw a member of another
     * schema serve: the first run that sees none re-claims their walk ([claims]).
     */
    private val crossed = ConcurrentHashMap.newKeySet<AggregateType>()

    @Volatile
    private var loop: Job? = null

    /** The walk of each type, as this node last read or claimed it. */
    fun walks(): Map<AggregateType, AccessWalk> = walked.toMap()

    /**
     * The walk of [type] of this node's access schema, as this node last read or claimed it; null while the log records
     * none, or another schema's, which stays while a node of that schema is left ([claim]): a rolling deployment's that
     * changes the schema, completed or not, says nothing of this node's, which has not started.
     */
    fun ownWalk(type: AggregateType): AccessWalk? = walked[type]?.takeIf { it.schema == schemas[type] }

    /**
     * Whether the walk of [type] of this node's access schema is still to complete ([ownWalk]): claimed and not
     * completed, or not started while the log records another schema's.
     */
    fun pending(type: AggregateType): Boolean = ownWalk(type)?.completed != true

    /** The share of the time the walk of [type] takes now on this node ([WalkPace.share]); null before it walked here. */
    fun share(type: AggregateType): Double? = paces[type]?.share

    /**
     * Adds [stamps], another store of [type]'s history (an index of its streams, which a sink writes and follows the
     * changes of itself), to what [stampCurrent] stamps: a walk reaches what it wrote before, and waits for its
     * [subscription] to pass the walk's heads when named.
     */
    fun target(type: AggregateType, stamps: AccessStamps, subscription: String? = null) {
        if (type in models) {
            targets.computeIfAbsent(type) { CopyOnWriteArrayList() } += stamps
            subscription?.let { writers.register(type, it) }
        }
    }

    /** Whether a store besides the log stamps [type]'s history ([target]): a Sink that indexes its streams. */
    fun targeted(type: AggregateType): Boolean = !targets[type].isNullOrEmpty()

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
        loop?.cancel()
        loop = null
        membership.endHeartbeats()
        schemas.keys.forEach { leases.release(walkGroup(it), 0, node) }
        membership.leave()
    }

    /**
     * One run: claims, then the walks this node leads, for at most an interval; whether one of them is left for this
     * node to walk on at once, so that its next run comes without waiting an interval.
     */
    suspend fun maintain(): Boolean {
        claims()
        skips?.refresh()
        val deadline = time.markNow() + options.interval
        var walking = false
        for ((type, schema) in schemas) {
            val walk = walked[type]?.takeIf { it.schema == schema && !it.completed } ?: continue
            if (deadline.hasPassedNow()) {
                break
            }
            if (!writers.ready(type, walk)) {
                continue
            }
            walking = walk(type, walk, deadline) || walking
        }
        return walking
    }

    /**
     * Whether the walk of [type] stamps the stream at [position]: the recorded walk's heads reach it, or no walk is
     * recorded yet, whose claim reads heads that will. A stream it does not reach is the follower's to stamp.
     */
    suspend fun covers(type: AggregateType, position: LogPosition?): Boolean {
        val walks = walksOf(type) ?: return false
        position ?: return false
        walked[type]?.let { return position.sequence <= (it.heads[position.partition] ?: 0) }
        val key = type to position.partition
        if (position.sequence <= (unclaimed[key] ?: 0)) {
            return true
        }
        // The head first: a claim after the read of no walk reads the heads after it.
        val head = logOf(type)?.head(position.partition) ?: 0
        val walk = walks.walk(type)
        if (walk != null) {
            walked[type] = walk
            return position.sequence <= (walk.heads[position.partition] ?: 0)
        }
        unclaimed[key] = head
        return position.sequence <= head
    }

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
        cause: ObservedEvent.AccessStamped.Cause,
    ): Stamped? = stampCurrent(model, ref, cause, walked = false, snapshots) { log ->
        gate.replay(ref) { log.read(ref).toList() }
    }

    /**
     * [stampCurrent], reading [ref]'s whole history from its log with [history], its snapshot rewritten through
     * [rewrites]; a failure of its replay [walked] is the walk's to skip ([replaying]), else thrown as it is, the
     * follower's to classify.
     */
    private suspend fun stampCurrent(
        model: AggregateModel<*>,
        ref: AggregateRef,
        cause: ObservedEvent.AccessStamped.Cause,
        walked: Boolean,
        rewrites: AccessSnapshots,
        history: suspend (EventLog) -> List<EventStreamRecord>,
    ): Stamped? {
        val log = logOf(ref.type) ?: return null
        val stamps = log as? AccessStamps ?: return null
        val started = time.markNow()
        val streams = history(log)
        val replay = {
            kernel.replayed(model, ref, streams)?.let {
                AccessValues.ofStream(kernel.accessOf(model, it.state), it.scope) to it
            }
        }
        val (access, state) = (if (walked) replaying(ref, replay) else replay()) ?: return null
        val head = streams.last().version
        val written = stamps.stampIn(ref, access, head, 1, head + 1, options.stampBatch)
        targets[ref.type]?.forEach { it.stampIn(ref, access, head, 1, head + 1, options.stampBatch) }
        rewrites.rewrite(ref, streams, state)
        val millis = started.elapsedNow().inWholeMilliseconds
        observer.observed(ObservedEvent.AccessStamped(ref.type, cause, written, millis))
        return Stamped(head, access)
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
     * Reads the walk of each type, claiming it for this node's schema as the class says. A walk of this node's schema
     * completed with nothing walked, such as the one a store's creation records, is not final while a member of another
     * schema serves the type: that node may append streams of its schema's attributes. Once a run has seen one, the
     * first run that sees none re-claims the walk over the log's heads, so it reaches them. It rests on a node of this
     * schema that saw the other and is still up once it is gone, which a rolling deployment gives.
     */
    private suspend fun claims() {
        var served: Set<String>? = null

        // Whether a member of the walks serves a type under another schema: the members read once a run, if at all.
        suspend fun mixed(type: AggregateType, schema: String): Boolean {
            val groups = served ?: membership.served().also { served = it }
            return groups.any { it.startsWith("${type.name}@") && it != membership.servedOf(type, schema) }
        }
        schemas.forEach { (type, schema) ->
            val walk = walked[type]
            when {
                walk == null || walk.schema != schema || !walk.completed -> claim(type, schema)
                walk.walked != 0L -> Unit
                mixed(type, schema) -> crossed += type
                crossed.remove(type) -> reclaim(type, schema)
            }
        }
    }

    /**
     * Claims the walk of [type] for [schema] again over the log's heads, while the log still records it completed with
     * nothing walked; else takes the one recorded, which another node of [schema] claimed again already.
     */
    private suspend fun reclaim(type: AggregateType, schema: String) {
        val walks = checkNotNull(walksOf(type))
        val recorded = walks.walk(type)
        if (recorded != null && recorded.stampedNothing(schema)) {
            record(type, walks, schema, expected = schema)
        } else {
            recorded?.let { walked[type] = it }
        }
    }

    /** Whether this walk is [schema]'s, completed with nothing walked, as a store's creation records it. */
    private fun AccessWalk.stampedNothing(schema: String): Boolean = this.schema == schema && completed && walked == 0L

    /** Reads the walk of [type], claiming it for [schema] as the class says. */
    private suspend fun claim(type: AggregateType, schema: String) {
        val walks = checkNotNull(walksOf(type))
        // A type without a store of its history has nothing to walk, and its store is its first append's to create:
        // the first run due after it claims the walk, with heads that reach it, unless the creation recorded it.
        if (!absent.due(type)) {
            return
        }
        if (!walks.holds(type)) {
            absent.absent(type)
            return
        }
        absent.found(type)
        val recorded = walks.walk(type)
        // Another schema's walk stays while a node of it is left.
        if (recorded != null && (recorded.schema == schema || membership.has(type, recorded.schema))) {
            walked[type] = recorded
            return
        }
        record(type, walks, schema, recorded?.schema)
    }

    /** Claims the walk of [type] for [schema] in place of [expected]'s, up to the log's heads: completed when empty. */
    private suspend fun record(type: AggregateType, walks: AccessWalks, schema: String, expected: String?) {
        val heads = headsOf(type)
        val walk = AccessWalk(schema, heads, completed = heads.values.all { it == 0L })
        if (!walks.claim(type, walk, expected)) {
            walks.walk(type)?.let { walked[type] = it }
            return
        }
        walked[type] = walk
        logger.info { "The access walk of $type is claimed for the schema [$schema], up to the heads $heads." }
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
        leases.acquire(lease, 0, node, options.leaseTtl) ?: return false
        val walks = checkNotNull(walksOf(type))
        val model = models.getValue(type)
        val pace = paces.computeIfAbsent(type) { WalkPace(options.walkShare, options.walkRate, time) }
        var walk = start
        val held = WalkLease(leases, node, lease, options.leaseTtl, time)
        while (!deadline.hasPassedNow()) {
            val page = walks.aggregates(type, walk.cursor, pace.pageOf(options.walkBatch, options.interval))
            var stamped = 0
            snapshots.page(type) { rewrites ->
                for (ref in page.refs) {
                    if (stampPaced(model, ref, pace, rewrites, held)) {
                        stamped++
                    }
                    // A slow pace may hold a page longer than a share of the lease: it is renewed within the page.
                    if (!held.keep()) break
                }
            }
            if (held.lost) {
                return leaseLost(type)
            }
            val next = walk.copy(
                cursor = page.next ?: walk.cursor,
                walked = walk.walked + stamped,
                completed = page.next == null,
            )
            if (!walks.advance(type, walk.schema, next.cursor, next.walked, next.completed)) {
                // Another schema was claimed meanwhile: its walk starts over.
                walks.walk(type)?.let { walked[type] = it }
                leases.release(lease, 0, node)
                return false
            }
            walk = next
            walked[type] = walk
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

    /** Stops the walk of [type] on this node, whose lease was lost: the node that holds it goes on from the record. */
    private fun leaseLost(type: AggregateType): Boolean {
        logger.info { "The access walk of $type stops here: its lease was lost, and the node that holds it walks on." }
        return false
    }

    /**
     * Stamps [ref] as the walk does, its history read under the log store's query bulkhead, then waits as [pace] says,
     * [held] renewed meanwhile; a read the bulkhead refuses presses the pace, and is tried again a period later. True
     * when it is stamped, false when it is skipped ([skips]) or the lease was lost waiting to try again.
     */
    @Suppress("TooGenericExceptionCaught") // Only a refusal is the walk's to wait out; the rest is rethrown.
    private suspend fun stampPaced(
        model: AggregateModel<*>,
        ref: AggregateRef,
        pace: WalkPace,
        rewrites: AccessSnapshots,
        held: WalkLease,
    ): Boolean {
        while (true) {
            pace.sense { gate.pressed(ref.type) }
            val began = time.markNow()
            val stamped = try {
                attempt(ref) { stampWalked(model, ref, rewrites) }
            } catch (failure: Exception) {
                if (!refused(failure)) throw failure
                logger.debug(failure) { "The log store refused the access walk's read of $ref." }
                pace.press()
                if (!held.paused(WalkPace.PERIOD)) return false
                continue
            }
            held.paused(pace.pause(began.elapsedNow()))
            return stamped
        }
    }

    /**
     * Stamps [ref] as the walk does, its history read under the log store's query bulkhead, its snapshot rewritten
     * through [rewrites]: its page's, or a page of its own.
     */
    private suspend fun stampWalked(
        model: AggregateModel<*>,
        ref: AggregateRef,
        rewrites: AccessSnapshots = snapshots,
    ) {
        stampCurrent(model, ref, ObservedEvent.AccessStamped.Cause.WALK, walked = true, rewrites) { log ->
            gate.replay(ref) { log.read(ref).toList() }
        }
    }

    /** Runs [work] on [ref], skipped as [skips] says; true when it ran. */
    private suspend fun attempt(ref: AggregateRef, work: suspend () -> Unit): Boolean =
        skips?.attempt(ref, work) ?: run {
            work()
            true
        }

    /**
     * An operator's retry of [ref], which the walk skipped: its history stamped with its current attributes, as the
     * walk does; true when it is, and its entry resolved. A failure that skips it leaves the entry as it is.
     */
    suspend fun retry(ref: AggregateRef): Boolean {
        val model = models[ref.type] ?: return false
        val skips = skips ?: return false
        return skips.retry(ref) {
            stampWalked(model, ref)
            true
        }
    }

    /** Whether the store did not admit the call: a bound throws [StorageBusyException] as the cause of its own error. */
    private fun refused(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSES)
            .any { it is StorageBusyException }

    private suspend fun headsOf(type: AggregateType): Map<Int, Long> {
        val log = checkNotNull(logOf(type))
        return log.heads((0 until log.partitions).toList()).mapValues { (_, head) -> head ?: 0L }
    }

    private fun walksOf(type: AggregateType): AccessWalks? = logOf(type) as? AccessWalks

    private fun walkGroup(type: AggregateType): String = "$group#access-walk/${type.name}"

    override fun toString(): String = "AccessWalking($context)"

    @InternalWowApi
    companion object {
        /** How deep a failure's causes are searched for a refusal. */
        private const val MAX_CAUSES = 8
        private val logger = KotlinLogging.logger {}
    }
}
