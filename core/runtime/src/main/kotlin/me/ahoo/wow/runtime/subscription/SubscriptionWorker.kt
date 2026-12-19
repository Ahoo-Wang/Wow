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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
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
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import java.time.Clock
import kotlin.random.Random

/**
 * One subscription in one partition: takes the partition's entries in sequence order, runs them one at a time per
 * aggregate and in parallel across aggregates, and keeps the checkpoint as the contiguous low watermark of what it
 * completed (§2).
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
 * When an entry carries a wait context whose next hop is this subscription, the worker signals the waiting node
 * once the entry is done with: handled, or passed over by the filter, SUCCEEDED; parked, FAILED; a
 * rejection the handler met ([HandledEntry.rejection], [HandlingRejectedException]), REJECTED with its
 * error, whether it handled it or parked. The signal is a side path: it never fails the entry nor holds the
 * checkpoint.
 *
 * A handler that fails is retried, then parks its aggregate; one that fails with a [HandlingRejectedException], a
 * business outcome, or with an unrecoverable failure, parks it at once (the latter marked
 * [Recoverable.UNRECOVERABLE], so the parked retries leave it to an operator). A systemic failure pauses the partition
 * instead ([PartitionPause]): no aggregate is charged or parked until a handling succeeds, and the
 * ledger is not written meanwhile.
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
 * commands or receipts, whose entries commit nothing, their offset. Parking, copies and
 * retries go by it.
 *
 * Each handling of an entry, its retries included, is observed by [observer], in the trace the entry
 * carries ([me.ahoo.wow.spi.log.Transport.trace]): what the handler does goes on in that trace.
 *
 * History migrate-data imported from 9.x is handed over as imported ([SubscribedEntry.imported]): a log entry at or
 * before [importedThrough], or a record a peer published so. A saga or a reactor passes over imported history as it
 * passes over an entry outside its filter, since 9.x's own sagas and reactors already acted on it: a peer's imported
 * record, and an entry of its own log at or before the cut-over, which it reads when it ran before a second import
 * moved the cut-over (a cut-over again after a rollback, #6928; on a first cut-over it starts past them). A projection
 * takes both, and a compensation's parked retry of an imported entry of the log is handled by every subscription: it
 * retries what 9.x failed to handle.
 *
 * A fatal error ([NodeFatals.isFatal]: out of memory, say) is no failure of the handler: it is neither retried nor
 * parked, since the JVM is not to be trusted after one. Its lane records it as its node's fatal error ([fatals]) and
 * stops, its entry incomplete, so the checkpoint stays below it; the node hands the partition off, and its new owner
 * handles the entry again from the checkpoint. The worker's other lanes go on until the hand-off drains them. A
 * [StackOverflowError] is not fatal: it fails the handling like any error, retried and then parked.
 *
 * An entry the handler ended with nothing recorded ([HandledEntry.unrecorded], #7803) completes, and its lane takes
 * its aggregate's next entry once the checkpoint stored is past it ([LaneHolds]).
 */
internal class SubscriptionWorker(
    private val group: me.ahoo.wow.spi.subscription.CheckpointGroup,
    val subscription: Subscription,
    val partition: Int,
    private val source: EntrySource,
    private val ledger: FailureLedger,
    private val options: SubscriptionOptions,
    private val clock: Clock,
    private val lanes: CoroutineScope,
    private val signals: SignalSender,
    checkpoint: Long,
    parked: Map<AggregateRef, ParkedAggregate>,
    private val notifier: ParkedNotifier = ParkedNotifier.NONE,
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
) {
    private val permits = Semaphore(options.maxInFlight)

    /** The parked entries' runs this worker has in hand, apart from its live entries' [permits] ([ParkedRetries]). */
    internal val retryPermits = Semaphore(options.maxInFlight)

    /** The waits whose next hop is this subscription: whether an entry's is, and its signal once done with. */
    private val hops = WaitHops(subscription, signals, clock)

    /** Whether the handler acts on what it reads, so passes over a peer's imported records: a saga's or a reactor's. */
    private val actsOnEntries = subscription.kind == FunctionKind.SAGA || subscription.kind == FunctionKind.REACT

    /** Whether the partition is paused on a systemic failure, and the gate of each attempt. */
    private val pause = PartitionPause(group, subscription.name, partition, options.systemic, clock, observer)

    /** How many handlings run at once while the downstream pushes back. */
    private val throttle = PartitionThrottle(
        group,
        subscription.name,
        partition,
        options.maxInFlight,
        options.backpressure,
        clock,
        observer,
    )

    /** The throttle of the partition now, null while it holds nothing back. */
    val throttled: ThrottledPartition? get() = throttle.state

    /** The pause of the partition now, null while it runs. */
    val paused: PausedPartition? get() = pause.state

    /** How the handler is retried before its aggregate is parked: its subscription's budget. */
    private val retry: RetryPolicy = options.retryOf(subscription)

    /** The handlings running now: what a stop waits for, the work not started abandoned ([abandon]). */
    val running = RunningHandlings()

    /** How one entry is handled: its handler attempted within the budget, behind the pause and the throttle. */
    private val handling = EntryHandling(
        group,
        subscription,
        partition,
        source,
        options,
        retry,
        classification,
        pause,
        throttle,
        observer,
        random,
        importedThrough,
        running,
        startedAt = clock.millis(),
    )

    /** How a lane runs its live entries together, null for a subscription that runs each alone. */
    private val runs = if (subscription.runsTogether) LaneRuns(subscription, source, handling, hops, Ops()) else null
    private val pending = ArrayDeque<LaneSlot>()
    private val outstanding = ZeroAwaitingCounter()
    private val lanesName = "${subscription.name} partition $partition"
    private val queued = AggregateLanes<LaneItem>(
        lanesName,
        this,
        lanes,
        ::handle,
        ::stopped,
        handling.watch,
        ::onPopLocked,
    )

    /** Its lane whose attempt has run longest at [now] ([System.nanoTime]), with how long; null while none runs. */
    fun oldestAttempt(now: Long): Pair<AggregateLanes.Lane<LaneItem>, Long>? = queued.oldestAttempt(now)

    /** What the worker writes to the ledger: a park, and a retry's repark or resolution. */
    private val writes = ParkWrites(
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
    private val parking = ParkStates(parked, source::ordinalOf, checkpoint) { marks.resolved(subscription.id, it) }

    /** Number of retried aggregates still tracked for duplicate skipping; internal for tests (#8426). */
    internal val retriedCount: Int get() = synchronized(this) { parking.retriedCount }

    /** Of a source that [EntrySource.repeats], the last ordinal handled of the aggregates handled most recently. */
    private val handledThrough: LinkedHashMap<AggregateRef, Long>? = if (source.repeats) recentlySeen() else null

    /** Of a source whose aggregates' entries come at every version, the last version seen of each. Under the monitor. */
    private val gaps: VersionGaps? = if (source.contiguous) VersionGaps() else null

    /** The retries of parked aggregates in their lanes, on the park state under this worker's monitor. */
    private val retryRun = ParkedRetryRun(
        subscription,
        source,
        ledger,
        writes,
        handling,
        gaps,
        ::passesOver,
        ::tellParked,
        ::awaitUnrecordedInRetry,
        ::drainRetriedLocked,
        ::signalSkipped,
        ::rememberRetried,
        parking,
        this,
    )

    /** The skips of parked aggregates in their lanes, on the same park state. */
    private val skipRun = ParkedSkipRun(subscription, ledger, partition, parking, this)

    /** Where the worker's watermark is stored, and up to where it was. */
    val saves = CheckpointSaves(subscription, partition, checkpoint, leaderEpoch) {
        synchronized(this) { Checkpoint.of(subscription.name, partition, watermark, watermarkLeaderEpoch) }
    }

    /** The lanes waiting for the checkpoint to be stored past an unrecorded entry. */
    private val holds = LaneHolds(saves, this, { watermark }, saveSoon)

    /** Active retries waiting on a checkpoint that must wake if an earlier live entry arrives in their lane (#8967). */
    private class EarlierWake(val beforeOrdinal: Long, val signal: CompletableDeferred<Unit>)

    private val earlierWakes = HashMap<AggregateRef, EarlierWake>()

    /** Set by [abandon] under the monitor: the work not started is dropped, and the lanes are being cancelled. */
    @Volatile
    var abandoned = false
        private set

    /** The sequence of the last entry taken. */
    @Volatile
    var cursor: Long = checkpoint
        private set

    /** The highest broker leader epoch observed at or before [cursor], or null when none. Guarded by the monitor. */
    private var cursorLeaderEpoch: Int? = leaderEpoch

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
                cursorLeaderEpoch = epoch
            }
            cursor = entry.position.sequence
            val passed = if (fastSkipOnly) {
                val before = watermark
                watermark = cursor
                if (epoch != null) watermarkLeaderEpoch = epoch
                if (watermark > before) parking.advanceWatermark(watermark)
                holds.moved()
                true
            } else {
                val slot = LaneSlot(cursor, epoch)
                pending.addLast(slot)
                outstanding.set(pending.size)
                val gap = gapOf(entry)
                val skipped = gap == null && (!takes || skippedOnAdmit(entry) || passesOverLive(entry))
                if (skipped) {
                    complete(slot)
                } else {
                    dispatchAction = enqueueLocked(entry.stream.ref, LaneItem.Live(entry, slot, gap), false)
                }
                skipped
            }
            if (passed && (waitsHere || hops.toldOfHeld)) {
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

    /** A parked aggregate's entries from its parked one on, and copies of what a retry handled, are skipped. */
    private fun skippedOnAdmit(entry: SourcedEntry): Boolean =
        parkedAt(entry) || parking.retriedCopy(entry.stream.ref, source.ordinalOf(entry))

    /** Called under the monitor: whether [entry]'s aggregate is parked at or before it. */
    private fun parkedAt(entry: SourcedEntry): Boolean = parking.holds(entry.stream.ref, source.ordinalOf(entry))

    /** Called under the monitor: whether [entry], already popped from its lane, is held back by a park or retry. */
    private fun parkedInLane(entry: SourcedEntry): Boolean =
        parking.holdsInLane(entry.stream.ref, source.ordinalOf(entry))

    /** Called under the monitor: queues [item] and returns the dispatch action to run after releasing the monitor. */
    private fun enqueueLocked(ref: AggregateRef, item: LaneItem, first: Boolean): Any? {
        val action = queued.enqueueLocked(ref, item, first)
        holds.queued(ref)
        if (item is LaneItem.Live && earlierWakes.isNotEmpty()) {
            earlierWakes[ref]?.takeIf { source.ordinalOf(item.entry) < it.beforeOrdinal }?.let {
                earlierWakes.remove(ref)
                it.signal.complete(Unit)
            }
        }
        return action
    }

    /** Called under the monitor: rejects an entry whose broker leader epoch regressed below [cursorLeaderEpoch]. */
    private fun requireLeaderEpochLocked(entry: SourcedEntry, entryEpoch: Int) {
        val knownEpoch = cursorLeaderEpoch ?: return
        if (entryEpoch < knownEpoch) {
            throw LeaderEpochRegressionException(
                group = group,
                subscription = subscription.name,
                partition = partition,
                sequence = entry.position.sequence,
                epoch = entryEpoch,
                expected = knownEpoch,
            )
        }
    }

    /** Called under the monitor immediately after [AggregateLanes] pops [item] from [lane]. */
    private fun onPopLocked(lane: Lane<LaneItem>, item: LaneItem) {
        if (item !is LaneItem.Live) return
        if (runs == null) {
            val skipped = skippedInLane(item.entry)
            item.skipped = skipped
            item.parked = if (skipped) parkedInLane(item.entry) else false
            item.prePopped = true
        } else if (subscription.coalesces && item.gap == null) {
            val next = lane.items.firstOrNull() as? LaneItem.Live
            if (next == null || next.gap != null) {
                val skipped = skippedInLane(item.entry)
                item.skipped = skipped
                item.parked = if (skipped) parkedInLane(item.entry) else false
                item.coalescedBatch = null
                item.prePopped = true
            } else {
                item.coalescedBatch = takeBatchLocked(item, lane, Int.MAX_VALUE)
                item.prePopped = true
            }
        }
    }

    /** Called under the monitor: takes [first] and up to [max] live non-gap items queued behind it in [lane]. */
    private fun takeBatchLocked(
        first: LaneItem.Live,
        lane: Lane<LaneItem>,
        max: Int,
    ): List<Taken<LaneItem.Live>> {
        val items = arrayListOf(first)
        // A gap ends the batch: it parks alone ([LaneRuns.live]).
        while (items.size < max && (lane.items.firstOrNull() as? LaneItem.Live)?.let { it.gap == null } == true) {
            items += lane.items.removeFirst() as LaneItem.Live
        }
        // In version order, as skippedInLane expects.
        return items.map {
            val skipped = skippedInLane(it.entry)
            Taken(it, it.entry, skipped, if (skipped) parkedInLane(it.entry) else false)
        }
    }

    /** Called under the monitor. */
    private fun complete(slot: LaneSlot) {
        slot.done = true
        completeAbove++
        val before = watermark
        while (pending.firstOrNull()?.done == true) {
            val finished = pending.removeFirst()
            watermark = finished.sequence
            if (finished.leaderEpoch != null) {
                watermarkLeaderEpoch = finished.leaderEpoch
            }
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
                is LaneItem.Retry -> retryRun.runRetry(ref, item, lane)
                is LaneItem.Skip -> skipRun.runSkip(ref, item).let { null }
            }
        } finally {
            running.ended(ref)
        }
        unrecorded?.let { holds.hold(ref, it) { lane.items.isNotEmpty().takeUnless { abandoned } } }
    }

    /**
     * Waits for the stored checkpoint to pass [entry] after a parked retry ended it unrecorded, before running the
     * next entry (#8967): marks handled copies so live admission skips them, completes any already queued in [lane] so
     * the watermark can advance past [entry], runs any earlier live entry (before [startOrdinal]) that arrived on
     * catch-up behind the retry so it cannot block the watermark, and gives up immediately if the worker stops.
     */
    private suspend fun awaitUnrecordedInRetry(
        ref: AggregateRef,
        lane: Lane<LaneItem>,
        startOrdinal: Long,
        entry: SourcedEntry,
    ) {
        val throughOrdinal = source.ordinalOf(entry)
        var stored = false
        while (!stored) {
            var earlier: LaneItem.Live? = null
            var wake: CompletableDeferred<Unit>? = null
            val signaled = synchronized(this) {
                parking.retriedInRun(ref, startOrdinal, throughOrdinal)
                val drained = drainRetriedLocked(lane, startOrdinal, throughOrdinal)
                earlier = pollEarlierLiveLocked(lane, startOrdinal)
                if (earlier == null && !running.stop.isCompleted) {
                    wake = CompletableDeferred<Unit>().also { earlierWakes[ref] = EarlierWake(startOrdinal, it) }
                }
                drained
            }
            signalSkipped(signaled)
            val earlierLive = earlier
            if (earlierLive != null) {
                runLive(earlierLive, lane)
                continue
            }
            val currentWake = wake
            stored = try {
                holds.holdWhileRunning(ref, entry.position.sequence, running.stop, currentWake)
            } finally {
                if (currentWake != null) {
                    synchronized(this) {
                        if (earlierWakes[ref]?.signal === currentWake) {
                            earlierWakes.remove(ref)
                        }
                    }
                }
            }
            if (!stored && running.stop.isCompleted) {
                running.givenUp(ref)
                awaitCancellation()
            }
        }
    }

    /** Called under the monitor: pops the first live item in [lane] whose ordinal precedes [beforeOrdinal], else null. */
    private fun pollEarlierLiveLocked(lane: Lane<LaneItem>, beforeOrdinal: Long): LaneItem.Live? {
        val iterator = lane.items.iterator()
        while (iterator.hasNext()) {
            val queued = iterator.next()
            if (queued is LaneItem.Live && source.ordinalOf(queued.entry) < beforeOrdinal) {
                iterator.remove()
                return queued
            }
        }
        return null
    }

    /**
     * Called under the monitor: removes and completes any live items already queued in [lane] whose ordinal lies in
     * [fromOrdinal]..[throughOrdinal], returning those whose wait hops must be signaled once the monitor is released.
     */
    private fun drainRetriedLocked(
        lane: Lane<LaneItem>,
        fromOrdinal: Long,
        throughOrdinal: Long,
    ): List<SourcedEntry> {
        val signaled = ArrayList<SourcedEntry>()
        val iterator = lane.items.iterator()
        while (iterator.hasNext()) {
            val queued = iterator.next()
            if (queued is LaneItem.Live && source.ordinalOf(queued.entry) in fromOrdinal..throughOrdinal) {
                iterator.remove()
                queued.observation?.also { queued.observation = null }?.skipped()
                complete(queued.slot)
                if (hops.waitsHere(queued.entry)) {
                    signaled += queued.entry
                }
            }
        }
        return signaled
    }

    private fun signalSkipped(entries: List<SourcedEntry>) {
        if (entries.isEmpty()) return
        lanes.launch {
            entries.forEach { hops.signal(it, Result.success(HandledEntry.NOTHING), parked = false) }
        }
    }

    /** [failure] escaped [item] of [ref]: its lane ends ([AggregateLanes]), a fatal error recorded with its partition. */
    private fun stopped(ref: AggregateRef, item: LaneItem, failure: Throwable) {
        // The lanes' end is logged at ERROR, under their one name: this names the aggregate it stopped at.
        logger.warn { "Subscription ${subscription.name} stopped at $ref in partition $partition: $failure." }
        // An operator's retry or skip fails with it, whatever it is, rather than wait on a lane that stops.
        (item as? LaneItem.Action)?.result?.completeExceptionally(failure)
        if (failure is VirtualMachineError) {
            fatals.record(Component.SUBSCRIPTION, "${group.display}/${subscription.name}", failure, partition)
        }
    }

    /** Populates [item]'s skip/park flags under the monitor when it was not pre-populated by [onPopLocked]. */
    private fun ensureSkipState(item: LaneItem.Live) {
        if (item.prePopped) return
        synchronized(this) {
            val skipped = skippedInLane(item.entry)
            item.skipped = skipped
            item.parked = if (skipped) parkedInLane(item.entry) else false
            item.prePopped = true
        }
    }

    /** Handles [item]: the sequence its lane waits to see stored when it ended unrecorded, else null. */
    private suspend fun runLive(item: LaneItem.Live, lane: AttemptSlot): Long? {
        val entry = item.entry
        ensureSkipState(item)
        val skipped = item.skipped
        val parked = item.parked
        // A run that did not finish it started its observation, which its handling goes on in; a skipped entry,
        // not handled, ends it as skipped before it completes (ObservedOutcome.SKIPPED).
        val held = item.observation?.also { item.observation = null }
        val handled = when {
            skipped -> Result.success(HandledEntry.NOTHING).also { held?.skipped() }
            // Parked at once, at the version missing: a retry of the entry in place cannot bring the record about.
            item.gap != null -> Result.failure(VersionGapException(item.gap))
            else -> handling.handle(entry, lane, held ?: handling.observation(entry))
        }
        handled.exceptionOrNull()?.let { park(entry, it, item.gap ?: entry.stream.version) }
        synchronized(this) {
            if (!skipped && handled.isSuccess) {
                remember(entry)
            }
            complete(item.slot)
        }
        hops.signal(entry, handled, skipped && parked)
        return item.slot.sequence.takeIf { !skipped && handled.getOrNull()?.unrecorded == true }
    }

    /** The worker's side of [runs]: its monitor sections, its path of an entry alone, and its parking. */
    private inner class Ops : LaneOps<LaneItem.Live, Lane<LaneItem>> {
        override fun take(first: LaneItem.Live, lane: Lane<LaneItem>, max: Int): List<Taken<LaneItem.Live>> {
            val preTaken = first.coalescedBatch
            if (preTaken != null) {
                first.coalescedBatch = null
                return preTaken
            }
            return synchronized(this@SubscriptionWorker) { takeBatchLocked(first, lane, max) }
        }

        override fun settle(
            done: List<Taken<LaneItem.Live>>,
            handled: Boolean,
            lane: Lane<LaneItem>,
            rest: List<Taken<LaneItem.Live>>,
        ): Boolean = synchronized(this@SubscriptionWorker) {
            if (handled) {
                for (taken in done) {
                    if (!taken.skipped) {
                        remember(taken.entry)
                    }
                }
            }
            for (taken in done) {
                complete(taken.item.slot)
            }
            // Abandoned, the worker forgot its lanes: the rest would wait in one no stop reaches ([abandon]).
            if (!abandoned && rest.isNotEmpty()) {
                // Actions go first in a lane and live entries last, so the first live entry ends the actions.
                val behindActions = lane.items.indexOfFirst { it is LaneItem.Live }.takeIf { it >= 0 } ?: lane.items.size
                lane.items.addAll(behindActions, rest.map { it.item })
            }
            !abandoned
        }

        override suspend fun handleAlone(item: LaneItem.Live, lane: Lane<LaneItem>) = runLive(item, lane).let { }

        override fun isGap(item: LaneItem.Live): Boolean = item.gap != null

        override suspend fun park(entry: SourcedEntry, failure: Throwable) {
            this@SubscriptionWorker.park(entry, failure)
        }

        override fun held(item: LaneItem.Live): Observation? = item.observation?.also { item.observation = null }

        override fun hold(item: LaneItem.Live, observation: Observation) {
            item.observation = observation
        }
    }

    /**
     * Called under the monitor. Within a lane, entries arrive in their ordinal order ([EntrySource.ordinalOf]), except
     * a copy a source that [EntrySource.repeats] delivers again: an ordinal at or below the last one handled of the
     * aggregate.
     */
    private fun skippedInLane(entry: SourcedEntry): Boolean {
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
    private fun remember(entry: SourcedEntry) = rememberRetried(entry.stream.ref, source.ordinalOf(entry))

    /** Called under the monitor: [ref] was handled through [ordinal], so later copies on a repeating source drop. */
    private fun rememberRetried(ref: AggregateRef, ordinal: Long) {
        handledThrough?.merge(ref, ordinal, ::maxOf)
    }

    /** Tells the [notifier] that [entry] parked, its ledger entry new or changed: a live park's, or a replay's. */
    private fun tellParked(entry: ParkedAggregate) {
        if (notifier === ParkedNotifier.NONE) return
        val notice = ParkedNotice(ParkedNotice.Kind.PARKED, group, entry, options.parked.specOf(entry), entry.failedAt)
        lanes.launch { notifier.notifyQuietly(notice) }
    }

    /**
     * Parks the aggregate at [sourced]'s version, and at its position in a topic; its later entries are skipped until
     * the ledger entry is resolved.
     */
    private suspend fun park(sourced: SourcedEntry, failure: Throwable, fromVersion: Int = sourced.stream.version) {
        val (entry, changed) = writes.park(sourced, failure, fromVersion)
        if (changed) tellParked(entry)
        // As a restart reads it back from the ledger: an undecodable message parks from the first version.
        synchronized(this) { parking.park(entry.ref, source.ordinalOf(entry), entry) }
        hops.parked(sourced, failure)
    }

    /**
     * Records an [entry] already parked in the ledger by another path (a cross-context rejection receipt, #7456), so
     * later live entries of [entry]'s aggregate are held back until it is retried or skipped. An [entry] a ledger read
     * gave, under [mark] ([ResolutionMarks.begin]), is dropped when this worker resolved its aggregate since the read:
     * the ledger no longer holds the parking the read found, and holding the aggregate back by it would complete its
     * later entries unhandled (#9781).
     */
    internal fun parkedExternally(entry: ParkedAggregate, mark: Long? = null) {
        if (source.ofAnotherIncarnation(entry)) {
            return
        }
        synchronized(this) {
            if (mark != null && marks.resolvedSince(subscription.id, entry.ref, mark)) return
            parking.park(entry.ref, source.ordinalOf(entry), entry)
        }
    }

    /** The active retry of [ref] here, or null: an external park waits for it before it writes the ledger (#7456). */
    internal fun retrying(ref: AggregateRef): Deferred<RetryOutcome>? =
        synchronized(this) { parking.retryingResult(ref) }

    /**
     * Handles [ref]'s streams again from its parked version and resolves its ledger entry.
     *
     * The retry runs in the aggregate's lane, ahead of everything queued there, and the aggregate is marked
     * retrying in the same step, so from then on its new entries queue behind the retry instead of being skipped.
     * The retry reads every stream committed by the time it runs; an entry of one of those streams that the tail
     * delivers later is skipped as a copy, and every newer one is handled after the retry, in version order. When
     * [failedAt] is given, only the parking at that time is retried ([RetryOutcome.STALE] when the entry stands at
     * another time, #8996).
     *
     * @return what it came to; [RetryOutcome.NOT_HERE] when the partition stopped here.
     */
    suspend fun retry(ref: AggregateRef, acceptGaps: Boolean, failedAt: Long? = null): RetryOutcome {
        // A read that finds no entry acts on the parking held before it alone, never on a park landed after it: that
        // parking was resolved behind this worker, and is replayed as the check replays it ([replayResolvedElsewhere]).
        val before = synchronized(this) { parking.heldOf(ref) }
        val entry = ledger.parked(subscription.id, ref)
        var replayed: ParkStates.Held? = null
        var dispatchAction: Any? = null
        val result = synchronized(this) {
            if (abandoned) return RetryOutcome.NOT_HERE
            if (failedAt != null && entry != null && entry.failedAt != failedAt) {
                return RetryOutcome.STALE
            }
            parking.running(ref, hasLedgerEntry = entry != null, failedAt = failedAt) ?: run {
                if (entry == null) {
                    val held = before?.takeIf { failedAt == null || it.entry.failedAt == failedAt }
                    val (replay, action) = held?.let { replaying(it) } ?: return RetryOutcome.NOT_PARKED
                    replayed = held
                    dispatchAction = action
                    return@run replay
                }
                if (entry.skipOnly) {
                    return RetryOutcome.PARKED
                }
                val (queuedResult, action) = queueRetry(ref, entry, acceptGaps, failedAt)
                dispatchAction = action
                queuedResult
            }
        }
        queued.dispatch(dispatchAction)
        replayed?.let(::toldReplayed)
        if (replayed?.entry?.skipOnly == true) return RetryOutcome.NOT_PARKED
        return awaitRetryOutcome(result, failedAt)
    }

    private fun queueRetry(
        ref: AggregateRef,
        entry: ParkedAggregate,
        acceptGaps: Boolean,
        failedAt: Long?,
    ): Pair<CompletableDeferred<RetryOutcome>, Any?> {
        val item = LaneItem.Retry(entry, CompletableDeferred(), acceptGaps, failedAt = failedAt)
        parking.retrying(ref, item.result, source.ordinalOf(entry), entry.failedAt)
        return item.result to enqueueLocked(ref, item, first = true)
    }

    private suspend fun awaitRetryOutcome(result: Deferred<RetryOutcome>, failedAt: Long?): RetryOutcome {
        val outcome = result.await()
        return if (failedAt == null && outcome == RetryOutcome.STALE) RetryOutcome.PARKED else outcome
    }

    /**
     * Replays the aggregates parked here that are due ([ParkStates.heldBack]) and whose ledger entry is gone, removed
     * behind this worker: by an old owner that stalled past its lease and finished a skip late (the ledger's resolve
     * is not fenced), or by hand. One ledger read for each, outside the monitor; a read that fails puts off its own
     * aggregate alone, to the next call. Each is replayed or cleared as [replaying] says.
     *
     * Concurrent replays share [retryPermits] with [ParkedRetries]: each check borrows a permit and hands it to the
     * queued replay until it completes (or releases it when nothing is replayed). When no permit is free, the
     * remaining due aggregates are marked due again for the next scan (#8216).
     */
    suspend fun replayResolvedElsewhere() {
        val held = synchronized(this) { if (abandoned) emptyList() else parking.heldBack() }
        for (index in held.indices) {
            if (!retryPermits.tryAcquire()) {
                synchronized(this) {
                    for (rest in index until held.size) {
                        parking.dueAgain(held[rest].ref)
                    }
                }
                return
            }
            replayIfGone(held[index])
        }
    }

    /** Checks one due aggregate holding a [retryPermits] permit, handing the permit to its replay or releasing it. */
    @Suppress("TooGenericExceptionCaught") // Whatever the read throws, the other aggregates are read.
    private suspend fun replayIfGone(aggregate: ParkStates.Held) {
        var handedOff = false
        try {
            val gone = try {
                ledger.parked(subscription.id, aggregate.ref) == null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                synchronized(this) { parking.dueAgain(aggregate.ref) }
                logger.warn(failure) { "Failed to read the ledger entry of ${aggregate.ref}: checked next scan." }
                false
            }
            if (gone) {
                var dispatchAction: Any? = null
                val result = synchronized(this) {
                    if (abandoned) {
                        null
                    } else {
                        replaying(aggregate)?.let { (deferred, action) ->
                            dispatchAction = action
                            deferred
                        }
                    }
                }
                queued.dispatch(dispatchAction)
                if (result != null) {
                    handedOff = true
                    result.invokeOnCompletion { retryPermits.release() }
                    toldReplayed(aggregate)
                }
            }
        } finally {
            if (!handedOff) {
                retryPermits.release()
            }
        }
    }

    /**
     * Called under the monitor: replays [held]'s parking, its entry gone, only while its state is still the one read (a
     * park, a retry or a skip of this worker's since wins), as a retry ([ParkedRetryRun]), marked retrying and queued in
     * one step, so its new entries queue behind it; one that can only be skipped is cleared, its answer false at once.
     */
    private fun replaying(held: ParkStates.Held): Pair<CompletableDeferred<RetryOutcome>, Any?>? {
        if (held.entry.skipOnly) {
            return (CompletableDeferred(RetryOutcome.PARKED) to null).takeIf { parking.cleared(held) }
        }
        val item = LaneItem.Retry(held.entry, CompletableDeferred(), acceptGaps = false, replay = true)
        if (!parking.replaying(held, item.result)) return null
        return item.result to enqueueLocked(held.ref, item, first = true)
    }

    /**
     * Resolves [ref]'s ledger entry without handling what was skipped: its entries taken once it answers are handled.
     *
     * The aggregate is marked skipping in the same step as it is checked: a retry asked for meanwhile starts nothing,
     * so what the skip discards is never handled. The ledger is written in the aggregate's lane, ahead of the entries
     * queued there and after the one it runs now, so a failure of that entry parks before the skip resolves. A skip
     * that names no parking resolves that one too: the ledger and the worker agree whichever came first. One that names
     * the parking at [failedAt] resolves that one alone, and leaves the aggregate parked at any other time
     * ([ParkedSkipRun]). When the write fails, the aggregate is parked as it was.
     *
     * @return true when the aggregate was parked and is resolved; false when it was not, it is parked at another time
     * than [failedAt], a retry or skip of it runs, or it stopped here.
     */
    suspend fun skip(ref: AggregateRef, failedAt: Long? = null): Boolean {
        var dispatchAction: Any? = null
        val result = synchronized(this) {
            if (abandoned) return false
            if (!parking.skipping(ref)) {
                return false
            }
            val item = LaneItem.Skip(CompletableDeferred(), failedAt)
            dispatchAction = enqueueLocked(ref, item, first = true)
            item.result
        }
        queued.dispatch(dispatchAction)
        return result.await()
    }

    /**
     * Answers the retries and skips still queued as stopped here, a retry [RetryOutcome.NOT_HERE] and a skip false, as
     * [retry] and [skip] promise: their lanes were cancelled by a stop, and the caller ([ParkedOps]) leaves the request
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
                is LaneItem.Retry -> it.result.complete(RetryOutcome.NOT_HERE)
                is LaneItem.Skip -> it.result.complete(false)
                is LaneItem.Live -> it.observation?.abandoned()
            }
        }
    }
}

/**
 * An entry in [partition] of [group] arrived at [sequence] with broker leader epoch [epoch], below the epoch
 * [expected] already persisted or observed for [subscription]. A partition's leader epochs never decrease along its
 * offsets, so the topic was recreated or truncated across a leader change.
 */
internal class LeaderEpochRegressionException(
    val group: CheckpointGroup,
    val subscription: String,
    val partition: Int,
    val sequence: Long,
    val epoch: Int,
    val expected: Int,
) : IllegalStateException(
    "Subscription $subscription of group ${group.display} partition $partition received sequence $sequence at leader " +
        "epoch $epoch, below expected epoch $expected: the topic was recreated or truncated across a leader change.",
)

private fun SubscriptionWorker.toldReplayed(held: ParkStates.Held) {
    val entry = held.entry
    val gone = "Subscription ${subscription.name} in partition $partition has no ledger entry of ${held.ref} any " +
        "more, parked from version ${entry.fromVersion}: resolved elsewhere."
    logger.warn {
        if (entry.skipOnly) {
            "$gone It is not replayed, since it can only be skipped: the entries it held back are not handled."
        } else {
            "$gone It is replayed from there, as a retry, with the entries it held back."
        }
    }
}

private val logger = KotlinLogging.logger {}
