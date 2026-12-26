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

package me.ahoo.wow.runtime.subscription

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.AttemptSlot
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.runtime.ZeroAwaitingCounter
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.subscription.AggregateLanes.Lane
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.transport.ReadPosition
import java.time.Clock
import kotlin.random.Random

/**
 * One subscription in one partition: takes the partition's entries in sequence order, runs them one at a time per
 * aggregate and in parallel across aggregates, and keeps as checkpoint the contiguous low watermark of the completed.
 *
 * Entries are fed by one reader at a time (the shared tail or this worker's catch-up read, never both), so
 * [cursor] only moves forward and an entry at or below it is a duplicate and dropped. Every taken entry holds a slot
 * in `pending` until it and everything before it are complete; [watermark] is the last slot popped. The slots
 * hold one permit each of `permits`, which bounds the entries between the watermark and the cursor.
 *
 * Each aggregate with entries in flight has a lane: a queue a coroutine drains in order, created when the first
 * entry arrives and removed when it runs empty.
 *
 * State touched from several coroutines is guarded by this object's monitor; the sections under it never suspend.
 *
 * When an entry carries a wait context whose next hop is this subscription, whoever handles, passes over, or holds it
 * — live or in a parked retry — signals the waiting node once done ([WaitHops.signal]). A skipped copy not held behind
 * a park or active retry signals nothing, so it never answers with an empty success (#10766). The signal is a side
 * path: it never fails the entry nor holds the checkpoint.
 *
 * A handler that fails is retried, then parks its aggregate; one that fails with a [HandlingRejectedException], a
 * business outcome, or with an unrecoverable failure, parks it at once (the latter marked
 * [Recoverable.UNRECOVERABLE], so the parked retries leave it to an operator). A systemic failure pauses the partition
 * instead ([PartitionPause]): no aggregate is charged or parked until a handling succeeds, and the ledger is told
 * nothing meanwhile but of what a parked aggregate holds back ([ParkWrites.holds], [ParkWrites.putBack]).
 *
 * The [source] is the context's log or another context's topic. A park records where the entry lies
 * in a topic ([EntrySource.sourcePosition]), since a topic is not read by aggregate: a retry re-scans from there,
 * and one whose position the topic no longer retains marks the entry skip-only ([ParkedAggregate.skipOnly]): it is
 * never retried, by hand either, whatever an operator marked it, only skipped. A topic may deliver a record twice ([EntrySource.repeats]): the worker drops a copy of
 * an aggregate's version it handled already, as long as it remembers the aggregate ([REMEMBERED] of them, the most
 * recently handled). On a state topic, whose aggregates' records come at every version ([EntrySource.contiguous]), an
 * entry above the version after the last one seen parks its aggregate at the missing version ([VersionGaps]).
 *
 * An aggregate's entries are compared by their ordinal ([EntrySource.ordinalOf]): their version, or, in a topic of
 * commands or receipts, whose entries commit nothing, their offset. Parking, copies and retries go by it.
 *
 * Each handling of an entry, its retries included, is observed by `observer`, in the trace the entry
 * carries ([me.ahoo.wow.spi.log.Transport.trace]): what the handler does goes on in that trace.
 *
 * History migrate-data imported from 9.x is handed over as imported ([SubscribedEntry.imported]): a log entry at or
 * before `importedThrough`, or a record a peer published so. A saga or a reactor passes over imported history as it
 * passes over an entry outside its filter, since 9.x's own sagas and reactors already acted on it: a peer's imported
 * record, and an entry of its own log at or before the cut-over, which it reads when it ran before a second import
 * moved the cut-over (a cut-over again after a rollback, #6928; on a first cut-over it starts past them). A projection
 * takes both, and a compensation's parked retry of an imported entry of the log is handled by every subscription: it
 * retries what 9.x failed to handle.
 *
 * A fatal error ([NodeFatals.isFatal]: out of memory, say) is no failure of the handler: it is neither retried nor
 * parked, since the JVM is not to be trusted after one. Its lane records it as its node's fatal error (`fatals`) and
 * stops, its entry incomplete, so the checkpoint stays below it; the node hands the partition off, and its new owner
 * handles the entry again from the checkpoint. The worker's other lanes go on until the hand-off drains them. A
 * [StackOverflowError] is not fatal: it fails the handling like any error, retried and then parked.
 *
 * An entry the handler ended with nothing recorded ([HandledEntry.unrecorded], #7803) completes, and its lane takes
 * its aggregate's next entry once the checkpoint stored is past it ([LaneHolds]).
 */
internal class SubscriptionWorker(
    internal val group: CheckpointGroup,
    val subscription: Subscription,
    val partition: Int,
    internal val source: EntrySource,
    internal val ledger: FailureLedger,
    internal val options: SubscriptionOptions,
    private val clock: Clock,
    internal val lanes: CoroutineScope,
    private val signals: SignalSender,
    checkpoint: Long,
    parked: Map<AggregateRef, ParkedAggregate>,
    internal val notifier: ParkedNotifier = ParkedNotifier.NONE,
    private val observer: Observer = Observer.NONE,
    /** How the handler's failures are classified. */
    private val classification: FailureClassification = RuntimeFailures.DEFAULT,
    /** The jitter of the backpressure backoff. */
    private val random: Random = Random.Default,
    /** The sequence up to which the partition of the log holds imported history; 0 for none, and for a topic. */
    private val importedThrough: Long = 0L,
    /** Where a lane records the fatal error that stops it: its node's. */
    private val fatals: NodeFatals = NodeFatals.NONE,
    /** Asks the runtime to save the checkpoints now: a held lane has an entry waiting. */
    private val saveSoon: () -> Unit = {},
    /** The broker leader epoch persisted with [checkpoint], or null when none was recorded. */
    leaderEpoch: Int? = null,
    /** The runtime's marks of the parkings its workers resolve while a ledger read is open (#9781). */
    internal val marks: ResolutionMarks = ResolutionMarks(),
    /** The store's crash-life its partition started in ([PartitionRun.life]): its checkpoints are saved in it alone. */
    val life: String? = null,
    /** Whether [checkpoint] was freshly placed by this start and has not read any entry yet. */
    firstRead: Boolean = false,
) {
    private val permits = Semaphore(options.maxInFlight)

    /** The parked entries' runs this worker has in hand, apart from its live entries' `permits` ([ParkedRetries]). */
    internal val retryPermits = Semaphore(options.maxInFlight)

    /** The waits whose next hop is this subscription: whether an entry's is, and its signal once done with. */
    internal val hops = WaitHops(subscription, signals, clock)

    /** Whether the handler acts on what it reads, so passes over a peer's imported records: a saga's or a reactor's. */
    private val actsOnEntries = subscription.kind == FunctionKind.SAGA || subscription.kind == FunctionKind.REACT

    /** Whether the partition is paused on a systemic failure, and the gate of each attempt. */
    internal val pause = PartitionPause(group, subscription.name, partition, options.systemic, clock, observer)

    /** How many handlings run at once while the downstream pushes back: live and parked retries apart (#10337). */
    private val throttles = PartitionThrottles(
        group,
        subscription.name,
        partition,
        options.maxInFlight,
        options.backpressure,
        clock,
        observer,
    )

    /** The throttle of the partition's live handlings now, null while it holds nothing back. */
    val throttled: ThrottledPartition? get() = throttles.live.state

    /** The pause of the partition now, null while it runs. */
    val paused: PausedPartition? get() = pause.state

    /** How the handler is retried before its aggregate is parked: its subscription's budget. */
    private val retry: RetryPolicy = options.retryOf(subscription)

    /** The handlings running now: what a stop waits for, the work not started abandoned ([abandon]). */
    val running = RunningHandlings()

    /** How one entry is handled: its handler attempted within the budget, behind the pause and the throttle. */
    internal val handling = EntryHandling(
        group,
        subscription,
        partition,
        source,
        options,
        retry,
        classification,
        pause,
        throttles,
        observer,
        random,
        importedThrough,
        running,
        startedAt = clock.millis(),
    )

    private val laneOps = WorkerLaneOps(this)

    /** How a lane runs its live entries together, null for a subscription that runs each alone. */
    private val runs = if (subscription.runsTogether) LaneRuns(subscription, source, handling, hops, laneOps) else null

    internal val hasRuns: Boolean get() = runs != null

    private val pending = ArrayDeque<LaneSlot>()
    private val outstanding = ZeroAwaitingCounter()
    private val lanesName = "${subscription.name} partition $partition"
    internal val queued = AggregateLanes<LaneItem>(
        lanesName,
        this,
        lanes,
        ::handle,
        ::stopped,
        handling.watch,
        laneOps::onPopLocked,
    )

    /** Its lane whose attempt has run longest at [now] ([System.nanoTime]), with how long; null while none runs. */
    fun oldestAttempt(now: Long): Pair<AggregateLanes.Lane<LaneItem>, Long>? = queued.oldestAttempt(now)

    /** What the worker writes to the ledger: a park, a retry's repark or resolution, and that it holds entries back. */
    internal val writes = ParkWrites(
        subscription.id,
        partition,
        source,
        ledger,
        pause,
        options.readRetry,
        clock,
        classification,
        subscription.retry,
        retry,
        options.backpressure,
        subscription.rejectionsUnrecoverable,
    )

    /** The aggregates parked here, and the retry or skip running on each. Guarded by the monitor. */
    internal val parking = ParkStates(parked, source::ordinalOf, checkpoint, marks.of(subscription.id))

    /** Number of retried aggregates still tracked for duplicate skipping; internal for tests (#8426). */
    internal val retriedCount: Int get() = synchronized(this) { parking.retriedCount }

    /** Of a source that [EntrySource.repeats], the last ordinal handled of the aggregates handled most recently. */
    private val handledThrough: LinkedHashMap<AggregateRef, Long>? = if (source.repeats) recentlySeen() else null

    /** Of a source whose aggregates' entries come at every version, the last version seen of each. Under the monitor. */
    private val gaps: VersionGaps? = if (source.contiguous) VersionGaps() else null

    /** Of the log, the sequence [hasReadTo] found for the version each aggregate is parked from: it never changes. */
    private val parkedAt = if (source.topic == null) recentlySeen<Pair<Int, Long>>() else null

    /** Parked recovery, retries, skips, and resolved-elsewhere replays under this worker's monitor. */
    internal val parkCoordinator = WorkerParkCoordinator(this)

    /** The entries held back behind a parking, until the ledger was told of them. */
    internal val heldEntries = HeldEntries(this)

    /** The retries of parked aggregates in their lanes, on the park state under this worker's monitor. */
    private val retryRun = ParkedRetryRun(
        subscription,
        source,
        ledger,
        writes,
        handling,
        gaps,
        ::passesOver,
        parkCoordinator::tellParked,
        parkCoordinator::awaitUnrecordedInRetry,
        parkCoordinator::drainRetriedLocked,
        hops,
        ::rememberRetried,
        heldEntries,
        parking,
        this,
    )

    /** The skips of parked aggregates in their lanes, on the same park state. */
    private val skipRun = ParkedSkipRun(subscription, ledger, partition, parking, this) { cursor }

    /** Where the worker's watermark is stored, and up to where it was. */
    val saves = CheckpointSaves(subscription, partition, checkpoint, leaderEpoch) {
        synchronized(this) { Checkpoint.of(subscription.name, partition, watermark, watermarkLeaderEpoch) }
    }

    /** The lanes waiting for the checkpoint to be stored past an unrecorded entry. */
    internal val holds = LaneHolds(saves, this, { watermark }, saveSoon)

    /** Set by [abandon] under the monitor: the work not started is dropped, and the lanes are being cancelled. */
    @Volatile
    var abandoned = false
        private set

    /** The worker's current offset, leader epoch, and first-read state. Guarded by the monitor. */
    private val readCursor = ReadCursor(checkpoint, leaderEpoch, firstRead)

    /** The sequence of the last entry taken. */
    val cursor: Long get() = readCursor.position

    /** The [ReadPosition] this worker reads from next. */
    fun readPosition(): ReadPosition = synchronized(this) { readCursor.readPosition() }

    /** Adopts [position], [leaderEpoch], and [firstRead] under the monitor (including same-offset epoch updates). */
    fun adoptCheckpoint(position: Long, leaderEpoch: Int?, firstRead: Boolean) = synchronized(this) {
        readCursor.adopt(position, leaderEpoch, firstRead)
        if (position >= watermark && leaderEpoch != null) watermarkLeaderEpoch = leaderEpoch
    }

    /** The highest sequence such that every entry at or below it is complete. */
    @Volatile
    var watermark: Long = checkpoint
        private set

    /** The broker leader epoch at [watermark], or null when none. Guarded by the monitor. */
    private var watermarkLeaderEpoch: Int? = leaderEpoch

    /**
     * The entries taken and not yet below the [watermark]: the window [SubscriptionOptions.maxInFlight] bounds, whose
     * room comes back only as the watermark moves. Read without the monitor.
     */
    val inFlight: Int get() = outstanding.value

    /** The entries complete above the [watermark], each waiting for an earlier one. Guarded by the monitor. */
    private var completeAbove = 0L

    /**
     * How far the worker has come, every complete entry counted at once: the [watermark] plus the entries complete
     * above it. It grows with each entry completed, out of order too (an entry popped with the watermark adds at
     * least what it counted above it), and is never below the watermark.
     */
    val progress: Long
        get() = synchronized(this) { watermark + completeAbove }

    /**
     * Refuses [entry] when it lies past [cursor] and carries a broker leader epoch lower than the epoch already
     * persisted or observed by this worker.
     */
    fun requireLeaderEpoch(entry: SourcedEntry) {
        val entryEpoch = entry.leaderEpoch ?: return
        if (entry.position.sequence <= cursor) {
            return
        }
        synchronized(this) {
            if (entry.position.sequence > cursor) {
                requireLeaderEpochLocked(entry, entryEpoch)
            }
        }
    }

    /**
     * Whether everything of [parked]'s aggregate before the entry it is parked from was taken here, so that a retry
     * may start ([WorkerParkCoordinator.retry]): the source was read up to that entry, or holds none
     * ([EntrySource.sequenceOf]). One that can only be skipped, or lies in another partition than this worker's or in
     * another incarnation of the topic, waits for nothing: its retry is refused at once.
     */
    suspend fun hasReadTo(parked: ParkedAggregate): Boolean {
        if (parked.skipOnly || parked.partition != partition || source.ofAnotherIncarnation(parked)) return true
        val from = parked.fromVersion
        val known = synchronized(this) { parkedAt?.get(parked.ref) }?.takeIf { it.first == from }?.second
        val sequence = known ?: source.sequenceOf(parked, cursor) ?: return true
        synchronized(this) { parkedAt?.put(parked.ref, from to sequence) }
        return cursor >= sequence
    }

    /**
     * Whether everything of [parked]'s aggregate before the entry it is parked from is done with: read ([hasReadTo]),
     * and none of it left in its lane. What a scan leases then runs ([ParkedRetries]); never once it stopped here.
     */
    suspend fun hasHandledTo(parked: ParkedAggregate): Boolean =
        hasReadTo(parked) && synchronized(this) { !abandoned && !queued.busyLocked(parked.ref) }

    /** Takes [entry] if there is room, without waiting; false when the in-flight bound is reached. */
    fun tryAccept(entry: SourcedEntry): Boolean {
        if (entry.position.sequence <= cursor) return true
        val takes = subscription.takes(entry.stream)
        val waitsHere = hops.waitsHere(entry)
        if (!takes && gaps == null && admitOrSkip(entry, false, waitsHere, true)) return true
        requireLeaderEpoch(entry)
        if (!permits.tryAcquire()) return false
        admitOrSkip(entry, takes, waitsHere, false)
        return true
    }

    /** Takes [entry], waiting for room. */
    suspend fun accept(entry: SourcedEntry) {
        if (entry.position.sequence <= cursor) return
        val takes = subscription.takes(entry.stream)
        val waitsHere = hops.waitsHere(entry)
        if (!takes && gaps == null && admitOrSkip(entry, false, waitsHere, true)) return
        requireLeaderEpoch(entry)
        permits.acquire()
        admitOrSkip(entry, takes, waitsHere, false)
    }

    @Suppress("CyclomaticComplexMethod")
    private fun admitOrSkip(entry: SourcedEntry, takes: Boolean, waitsHere: Boolean, fastSkipOnly: Boolean): Boolean {
        var dispatchAction: Any? = null
        var signalParked = false
        var shouldSignal = false
        synchronized(this) {
            if (fastSkipOnly && (entry.position.sequence <= cursor || pending.isNotEmpty())) {
                return entry.position.sequence <= cursor
            }
            val epoch = entry.leaderEpoch
            if (epoch != null) {
                requireLeaderEpochLocked(entry, epoch)
            }
            readCursor.advance(entry.position.sequence, epoch, entry.clearLeaderEpoch)
            val answers = if (fastSkipOnly) {
                val before = watermark
                watermark = cursor
                watermarkLeaderEpoch = nextWatermarkEpoch(epoch, entry.clearLeaderEpoch)
                if (watermark > before) parking.advanceWatermark(watermark)
                holds.moved()
                true
            } else {
                val slot = LaneSlot(cursor, epoch, entry.clearLeaderEpoch)
                pending.addLast(slot)
                outstanding.set(pending.size)
                val gap = gapOf(entry)
                val passes = !takes || passesOverLive(entry)
                // A copy of what a retry handled is never held back: that retry may wait for it to complete (#8967).
                val copy = !passes && parking.retriedCopy(entry.stream.ref, source.ordinalOf(entry))
                val held = gap == null && !passes && !copy && parkedAt(entry)
                val skipped = gap == null && (passes || copy || held)
                when {
                    held -> heldEntries.addLocked(LaneItem.Live(entry, slot))
                    skipped -> completeLocked(slot)
                    else -> dispatchAction = enqueueLocked(entry.stream.ref, LaneItem.Live(entry, slot, gap), false)
                }
                skipped && !copy
            }
            if (answers && (waitsHere || hops.toldOfHeld)) {
                signalParked = parkedAt(entry)
                shouldSignal = waitsHere || signalParked
            }
        }
        if (shouldSignal) lanes.launch { hops.signal(entry, Result.success(HandledEntry.NOTHING), signalParked) }
        queued.dispatch(dispatchAction)
        return true
    }

    /** Called under the monitor: the version missing before [entry], which its aggregate parks at; null for none. */
    private fun gapOf(entry: SourcedEntry): Int? = gaps?.takeUnless { UndecodableMessage.isUndecodable(entry) }
        ?.admit(entry.stream.ref, entry.stream.version, parkedAt(entry))

    /** Whether [entry] is a record a peer published as imported, which a saga or a reactor passes over. */
    private fun passesOver(entry: SourcedEntry): Boolean = actsOnEntries && entry.published?.imported == true

    /** Whether [entry], read live, is imported history a saga or a reactor passes over: a peer's, or its log's. */
    private fun passesOverLive(entry: SourcedEntry): Boolean =
        passesOver(entry) || actsOnEntries && entry.position.sequence <= importedThrough

    /** Called under the monitor: whether [entry]'s aggregate is parked at or before it. */
    private fun parkedAt(entry: SourcedEntry): Boolean = parking.holds(entry.stream.ref, source.ordinalOf(entry))

    /** Called under the monitor: whether [entry], already popped from its lane, is held back by a park or retry. */
    internal fun parkedInLaneLocked(entry: SourcedEntry): Boolean =
        parking.holdsInLane(entry.stream.ref, source.ordinalOf(entry))

    /** Called under the monitor: queues [item] and returns the dispatch action to run after releasing the monitor. */
    internal fun enqueueLocked(ref: AggregateRef, item: LaneItem, first: Boolean): Any? {
        val action = queued.enqueueLocked(ref, item, first)
        holds.queued(ref)
        return action
    }

    /** Called under the monitor: rejects an entry whose broker leader epoch regressed below `readCursor.leaderEpoch`. */
    private fun requireLeaderEpochLocked(entry: SourcedEntry, entryEpoch: Int) =
        readCursor.requireNotRegressed(group, subscription.name, partition, entry.position.sequence, entryEpoch)

    private fun nextWatermarkEpoch(epoch: Int?, clear: Boolean): Int? =
        if (clear) null else epoch ?: watermarkLeaderEpoch

    /** Called under the monitor. */
    internal fun completeLocked(slot: LaneSlot) {
        slot.done = true
        completeAbove++
        val before = watermark
        while (pending.firstOrNull()?.done == true) {
            val finished = pending.removeFirst()
            watermark = finished.sequence
            watermarkLeaderEpoch = nextWatermarkEpoch(finished.leaderEpoch, finished.clearLeaderEpoch)
            completeAbove--
            permits.release()
        }
        if (watermark > before) {
            parking.advanceWatermark(watermark)
        }
        holds.moved()
        outstanding.set(pending.size)
    }

    /** Runs [item], the next of [ref]'s [lane] ([queued]), then holds the lane after an unrecorded entry ([LaneHolds]). */
    private suspend fun handle(ref: AggregateRef, lane: Lane<LaneItem>, item: LaneItem) {
        running.started()
        val unrecorded = try {
            when (item) {
                is LaneItem.Live -> when {
                    runs == null -> runLive(item, lane)
                    item.prePopped && item.coalescedBatch == null -> {
                        runLive(item, lane)
                        null
                    }
                    else -> {
                        runs.live(item, lane)
                        null
                    }
                }
                is LaneItem.Retry ->
                    if (parkCoordinator.wentBehindEarlier(item, lane)) null else retryRun.runRetry(ref, item, lane)
                is LaneItem.Skip -> skipRun.runSkip(ref, item).let { null }
            }
        } finally {
            running.ended(ref)
        }
        unrecorded?.let { holds.hold(ref, it) { lane.items.isNotEmpty().takeUnless { abandoned } } }
    }

    /** [failure] escaped [item] of [ref]: its lane ends ([AggregateLanes]), a fatal error recorded with its partition. */
    private fun stopped(ref: AggregateRef, item: LaneItem, failure: Throwable) {
        // The lanes' end is logged at ERROR, under their one name: this names the aggregate it stopped at.
        logger.warn { "Subscription ${subscription.name} stopped at $ref in partition $partition: $failure." }
        // An operator's retry or skip fails with it, whatever it is, rather than wait on a lane that stops.
        (item as? LaneItem.Action)?.result?.completeExceptionally(failure)
        (me.ahoo.wow.spi.Fatals.fatalIn(failure) as? VirtualMachineError)?.let {
            fatals.record(Component.SUBSCRIPTION, "${group.display}/${subscription.name}", it, partition)
        }
    }

    /** Handles [item]: the sequence its lane waits to see stored when it ended unrecorded, else null. */
    internal suspend fun runLive(item: LaneItem.Live, lane: AttemptSlot): Long? = laneOps.runLive(item, lane)

    /**
     * Called under the monitor. Within a lane, entries arrive in their ordinal order ([EntrySource.ordinalOf]), except
     * a copy a source that [EntrySource.repeats] delivers again: an ordinal at or below the last one handled of the
     * aggregate.
     */
    internal fun skippedInLaneLocked(entry: SourcedEntry): Boolean {
        val ref = entry.stream.ref
        val ordinal = source.ordinalOf(entry)
        if (parking.holdsInLane(ref, ordinal)) {
            return true
        }
        val handled = handledThrough?.get(ref)
        if (handled != null && ordinal <= handled) {
            return true
        }
        return parking.retriedCopyInLane(ref, ordinal)
    }

    /** Called under the monitor: [entry] is handled, so a copy of it, or of an earlier one, is dropped. */
    internal fun rememberLocked(entry: SourcedEntry) = rememberRetried(entry.stream.ref, source.ordinalOf(entry))

    /** Called under the monitor: [ref] was handled through [ordinal], so later copies on a repeating source drop. */
    private fun rememberRetried(ref: AggregateRef, ordinal: Long) {
        handledThrough?.merge(ref, ordinal, ::maxOf)
    }

    internal suspend fun park(sourced: SourcedEntry, failure: Throwable, fromVersion: Int = sourced.stream.version) =
        parkCoordinator.park(sourced, failure, fromVersion)

    /**
     * Records an [entry] already parked in the ledger by another path (a cross-context rejection receipt, #7456), so
     * later live entries of [entry]'s aggregate are held back until it is retried or skipped (#9781).
     */
    internal fun parkedExternally(entry: ParkedAggregate, mark: Long) = parkCoordinator.parkedExternally(entry, mark)

    /** The active retry of [ref] here, or null: an external park waits for it before it writes the ledger (#7456). */
    internal fun retrying(ref: AggregateRef): Deferred<RetryOutcome>? = parkCoordinator.retrying(ref)

    /**
     * Handles [ref]'s streams again from its parked version and resolves its ledger entry.
     *
     * @return what it came to; [RetryOutcome.NOT_HERE] when the partition stopped here, is not read up to the parked
     * version yet ([hasReadTo]), or lost the lease [until] of an automatic retry before it started.
     */
    suspend fun retry(ref: AggregateRef, acceptGaps: Boolean, parkingId: String? = null, until: Long? = null) =
        parkCoordinator.retry(ref, acceptGaps, parkingId, until)

    /** Replays the aggregates parked here that are due and whose ledger entry was removed behind this worker (#8216). */
    suspend fun replayResolvedElsewhere() = parkCoordinator.replayResolvedElsewhere()

    /**
     * Resolves [ref]'s ledger entry without handling what was skipped: its entries taken once it answers are handled.
     *
     * @return true when the aggregate was parked and is resolved; false when it was not, it is parked under another
     * `parkingId` than [parkingId], a retry or skip of it runs, or it stopped here.
     */
    suspend fun skip(ref: AggregateRef, parkingId: String? = null): Boolean = parkCoordinator.skip(ref, parkingId)

    /**
     * Answers the retries and skips still queued as stopped here, a retry [RetryOutcome.NOT_HERE] and a skip false, as
     * [retry] and [skip] promise: their lanes were cancelled by a stop, and the caller ([me.ahoo.wow.runtime.node.ParkedOps]) leaves the request
     * for the partition's next owner (#9783). The observation a run started for an entry still queued, which it did
     * not finish, ends with the stop's cancellation, as the run's own do.
     */
    fun abandon() {
        val cleared = synchronized(this) {
            abandoned = true
            running.stop()
            queued.clear()
        }
        cleared.forEach {
            when (it) {
                is LaneItem.Action -> it.answerStopped()
                is LaneItem.Live -> it.observation?.abandoned()
            }
        }
    }
}

private val logger = KotlinLogging.logger {}
