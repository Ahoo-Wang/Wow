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

package me.ahoo.wow.runtime.log

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.runtime.InFlightLimit
import me.ahoo.wow.runtime.health.launchWorker
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendConcurrency
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.store.StoreCallMarks
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

/**
 * How a [PartitionAppendQueue] groups appends: the most appends one partition's [EventLog.appendAll] takes
 * ([maxBatch]). The queue is always on, for every backend (measured 2026-10-23): a group is one
 * statement on PostgreSQL and one `insertMany` per collection on MongoDB, which carry more under load than single
 * appends and cost a few per cent at low concurrency. These are the backends' constants, not settings.
 *
 * A log that takes several partitions at once ([EventLog.appendsAcrossPartitions]) gets the partitions' groups merged:
 * [mergers] committers, each taking its share of the streams the partitions handed and no committer took yet (those
 * streams over [mergers], rounded up; the oldest group whatever its size), at most [mergeMax], into one call; while
 * no more than [shareFloor] streams wait, a committer takes them all. A log that does not take several partitions is
 * called per partition.
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
class AppendQueueOptions @InternalWowApi constructor(
    val maxBatch: Int = DEFAULT_MAX_BATCH,
    val mergers: Int = DEFAULT_MERGERS,
    val mergeMax: Int = DEFAULT_MERGE_MAX,
    /** The most streams waiting that a committer still takes all of, rather than its share. */
    @property:InternalWowApi
    val shareFloor: Int = DEFAULT_SHARE_FLOOR,
    /**
     * The most committers merging concurrently under backlog, or `0` to follow the log's own ceiling
     * ([AppendConcurrency.catchUpAppendsInFlight]) when it declares one and stay at [mergers] otherwise.
     */
    @property:InternalWowApi
    val catchUpMergers: Int = DEFAULT_CATCH_UP_MERGERS,
) {
    init {
        require(maxBatch >= 1) { "A batch takes at least one append." }
        require(mergers >= 1) { "Merging takes at least one committer." }
        require(mergeMax >= maxBatch) { "A merged call takes at least one partition's batch." }
        require(shareFloor >= 0) { "The share's floor is never negative." }
        require(catchUpMergers == DEFAULT_CATCH_UP_MERGERS || catchUpMergers >= mergers) {
            "Catch-up committers ($catchUpMergers) cannot be fewer than steady committers ($mergers)."
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is AppendQueueOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "AppendQueueOptions(maxBatch=$maxBatch, mergers=$mergers, mergeMax=$mergeMax, shareFloor=$shareFloor, " +
            "catchUpMergers=$catchUpMergers)"

    private fun valueFields(): List<Any?> = listOf(maxBatch, mergers, mergeMax, shareFloor, catchUpMergers)

    companion object {
        const val DEFAULT_MAX_BATCH: Int = 64

        /**
         * Two committers, measured (2026-10-24): one call in flight while the next merges what the partitions hand
         * meanwhile. With one, every group waited for the call in flight (E3's p50 1.6 times unmerged); with four, the
         * calls carried too little to save much.
         */
        const val DEFAULT_MERGERS: Int = 2

        /** The streams of eight partitions' full groups. */
        const val DEFAULT_MERGE_MAX: Int = 512

        /**
         * The streams waiting at or under which a committer takes them all, as one committer would: measured
         * (2026-11-13), a share of a small backlog at low load cost a one-core MongoDB a tenth at 16 clients, two
         * calls' fixed cost where one carried them; above it the share keeps the lanes out of step.
         */
        @InternalWowApi
        const val DEFAULT_SHARE_FLOOR: Int = 32

        /** Follows the log's [AppendConcurrency.catchUpAppendsInFlight], or stays at [mergers] when it declares none. */
        @InternalWowApi
        const val DEFAULT_CATCH_UP_MERGERS: Int = 0
    }
}

/**
 * The partition owner's append queue: the [EventLog] the kernel
 * appends through on a node. Appends to one partition from any number of aggregates queue on the partition's lane,
 * and one coroutine per lane commits what is queued with one [EventLog.appendAll] (group commit). On MongoDB, whose
 * transactions abort each other when two writers bump one partition's counter, this turns contention into batching
 * (about 100 appends a second with 32 concurrent writers on one partition, about 5.6 thousand queued).
 *
 * Each caller gets its own stream's outcome, as [EventLog.appendAll] returns it: a conflict or a duplicate of one
 * stream does not fail the others. The streams of one aggregate that one call hands over (a kernel's batch)
 * queue as one unit and go into one batch together, so the log commits them as a prefix; a unit of an
 * aggregate already in the batch waits for the next one, so appends of one aggregate keep their order. A batch whose [EventLog.appendAll]
 * throws fails each of its callers with that exception, as a failing [EventLog.append] would; the lane goes on with
 * the next batch. A caller cancelled before its log call starts withdraws its unit, and a unit carrying an
 * [AppendDeadline] that passes before its log call starts is answered [AppendOutcome.Unwritable] with
 * [AppendDeadlineExceededException] without calling the log (#8524). Once its log call starts, the append completes
 * whatever the caller does.
 *
 * When the log takes several partitions a call ([EventLog.appendsAcrossPartitions]), the lanes hand
 * their batches to [AppendQueueOptions.mergers] committers instead of calling the log themselves: a free committer
 * takes the oldest batch handed and those after it, in turn, up to its share of the streams handed and not taken yet
 * (those streams over the committers, rounded up), at most [AppendQueueOptions.mergeMax], and commits them with one
 * call. The store's fixed cost of a call is then shared
 * by the partitions, whose batches are small at moderate load (one or two streams). A lane waits for its batch before
 * it takes the next, so each partition has one batch in flight, as without merging; a merged call that throws fails
 * every caller of its batches.
 *
 * **A share, not all** (measured 2026-11-13, with two committers): each lane has one batch handed or in flight, so a
 * call that took every batch handed held every lane; they then handed their next batches one after another as it
 * completed, and another committer started on the first of them alone: a small call after each large one, a full
 * call's fixed cost each, the lanes moving in step with the calls. A share leaves the other committers a backlog to
 * start from. A lone committer, with no one to leave the rest to, takes it all, and so does any committer while no
 * more than [AppendQueueOptions.shareFloor] streams wait: at low load two calls of a small backlog cost two calls'
 * fixed cost where one would carry it. A batch is never split, so a lone batch at low load is one call at once, as
 * before; the oldest batches go first, a lane's in turn, and what a call leaves stays at the head of the handed
 * batches for the next free committer.
 *
 * The queue only serializes the appends
 * of this node: a partition appended to from two nodes (Local fallback during a hand-off) still
 * contends in the database, and the backend's own retry keeps it correct. The kernel stays unaware of it. The log
 * reads whether an append's command holds the partition's lease from the call's coroutine
 * ([ExecutionLease]): the appends of a batch whose commands run without it go in a call of their own, under
 * [ExecutionLease.NOT_HELD].
 *
 * Each partition's lane holds at most [capacity] appends: the node's in-flight bound
 * ([me.ahoo.wow.runtime.InFlightLimit]), which every append's command is counted in, so the lane never fills on its
 * own; were it full, the caller would wait for room rather than queue without bound.
 *
 * [close] stops taking appends and returns once the queued ones are committed.
 */
@InternalWowApi
class PartitionAppendQueue(
    private val log: EventLog,
    private val options: AppendQueueOptions = AppendQueueOptions(),
    context: CoroutineContext = Dispatchers.Default,
    /** The most appends one partition's lane holds; the node's in-flight bound. */
    capacity: Int = InFlightLimit.DEFAULT_MAX,
) : EventLog by log {
    init {
        require(capacity >= 1) { "A lane holds at least one append." }
    }

    private val root = SupervisorJob()
    private val scope = CoroutineScope(context + root)
    private val lanes = List(log.partitions) { Channel<Pending>(capacity) }

    /** Whether the lanes' groups go to the log merged, several partitions a call. */
    val merging: Boolean get() = log.appendsAcrossPartitions

    /** The ceiling on concurrent mergers under backlog: [AppendQueueOptions.mergers] steady, up to this under burst. */
    internal val maxMergers: Int = if (!merging) {
        0
    } else if (options.catchUpMergers > 0) {
        options.catchUpMergers
    } else {
        maxOf(options.mergers, (log as? AppendConcurrency)?.catchUpAppendsInFlight ?: options.mergers)
    }

    /** Remaining backlog streams needed before waking another burst merger; at least one partition batch. */
    private val wakeFloor: Int = maxOf(options.maxBatch, options.shareFloor)

    /** A burst merger committing fewer streams than this with light remaining backlog retires cleanly. */
    private val retireBelow: Int = maxOf(options.shareFloor, wakeFloor / 2)

    private val handed = Channel<Handed>(Channel.UNLIMITED)

    /** The streams of the batches [handed] that no committer took yet. */
    private val handedStreams = AtomicInteger()

    /** The mergers currently active (steady base mergers plus any woken burst mergers). */
    private val activeMergers = AtomicInteger(if (merging) options.mergers else 0)

    /** The current number of active mergers, for diagnostics and tests. */
    internal val activeMergerCount: Int get() = activeMergers.get()

    /** Wake tokens for parked burst mergers; null when burst scaling is disabled. */
    private val burstWake: Channel<Unit>? =
        if (maxMergers > options.mergers) Channel(maxMergers - options.mergers) else null

    // Before the lanes' workers, which hand their groups to it.
    private val mergers: List<Job> = if (!merging) {
        emptyList()
    } else {
        val base = List(options.mergers) { scope.launchWorker("append merger") { mergeBase() } }
        val wake = burstWake
        if (wake == null) {
            base
        } else {
            base + List(maxMergers - options.mergers) {
                scope.launchWorker("append burst merger") { mergeBurst(wake) }
            }
        }
    }

    private val workers: List<Job> = lanes.mapIndexed { partition, lane ->
        val queued = ArrayDeque<Pending>()
        scope.launchWorker("append lane $partition") { drain(lane, queued) }
    }

    /**
     * A lane's group, handed to the mergers: done once committed. [counted] by the counts that saw it handed, when
     * there were any, so that only those count it taken.
     */
    private class Handed(val batch: List<Pending>, val counted: AppendQueueCounts?) {
        val done = CompletableDeferred<Unit>()
        val streams: Int = batch.sumOf { it.streams.size }
    }

    private val counting = AtomicReference<AppendQueueCounts?>()

    /**
     * What the queue's calls carried and the groups waiting for a committer ([AppendQueueCounts]), counted from the
     * first call of this on. Until then the queue counts nothing: its only cost is reading that no one asked.
     */
    fun counts(): AppendQueueCounts =
        counting.get() ?: AppendQueueCounts().let { fresh -> counting.compareAndExchange(null, fresh) ?: fresh }

    /** Steady-state merger round: blocks on [handed] until closed. */
    private suspend fun mergeBase(): Boolean {
        val first = handed.receiveCatching().getOrNull() ?: return false
        mergeGroup(first)
        return true
    }

    /**
     * Burst merger round: stays parked on [wake] with zero CPU cost until backlog wakes it, commits queued groups
     * while backlog persists, and retires cleanly once [handed] empties or batches shrink below [retireBelow].
     */
    private suspend fun mergeBurst(wake: Channel<Unit>): Boolean {
        wake.receiveCatching().getOrNull() ?: return false
        try {
            var first = handed.tryReceive().getOrNull()
            while (first != null) {
                val streams = mergeGroup(first)
                first = if (streams < retireBelow && handedStreams.get() < wakeFloor) {
                    null
                } else {
                    handed.tryReceive().getOrNull()
                }
            }
            return true
        } finally {
            activeMergers.decrementAndGet()
        }
    }

    /**
     * Commits [first] and any further queued groups up to this committer's share of waiting streams (over active
     * mergers, rounded up, floored at [AppendQueueOptions.shareFloor] and capped at [AppendQueueOptions.mergeMax]).
     * Returns the total streams committed by this call.
     */
    private suspend fun mergeGroup(first: Handed): Int {
        val afterFirst = handedStreams.addAndGet(-first.streams)
        val active = activeMergers.get()
        val limit = shareLimit(first.streams + afterFirst, active)
        var extra: ArrayList<Handed>? = null
        var streams = first.streams
        var remaining = afterFirst
        while (streams < limit) {
            val next = handed.tryReceive().getOrNull() ?: break
            remaining = handedStreams.addAndGet(-next.streams)
            val list = extra ?: ArrayList<Handed>().also {
                it.add(first)
                extra = it
            }
            list.add(next)
            streams += next.streams
        }
        val wake = burstWake
        if (wake != null && active < maxMergers && remaining >= wakeFloor) {
            wakeBurst(wake)
        }
        val batch = prepareBatch(first, extra)
        val call = counting.get()?.let { it.clock.start() }
        val called = commit(batch, call?.marks)
        completeGroup(first, extra)
        if (called) call?.done()
        return streams
    }

    private fun shareLimit(waiting: Int, active: Int): Int = if (waiting <= options.shareFloor) {
        options.mergeMax
    } else {
        minOf(options.mergeMax, maxOf(options.shareFloor, (waiting + active - 1) / active))
    }

    private fun prepareBatch(first: Handed, group: ArrayList<Handed>?): List<Pending> {
        if (group == null) {
            first.counted?.taken(first.streams)
            return first.batch
        }
        var units = 0
        for (i in group.indices) {
            val item = group[i]
            item.counted?.taken(item.streams)
            units += item.batch.size
        }
        return ArrayList<Pending>(units).apply {
            for (i in group.indices) {
                addAll(group[i].batch)
            }
        }
    }

    private fun completeGroup(first: Handed, group: ArrayList<Handed>?) {
        if (group == null) {
            first.done.complete(Unit)
        } else {
            for (i in group.indices) {
                group[i].done.complete(Unit)
            }
        }
    }

    private fun maybeWakeBurst(queuedStreams: Int) {
        val wake = burstWake ?: return
        val active = activeMergers.get()
        if (active < maxMergers && queuedStreams >= wakeFloor.toLong() * active) {
            wakeBurst(wake)
        }
    }

    private fun wakeBurst(wake: Channel<Unit>) {
        if (activeMergers.getAndUpdate { if (it < maxMergers) it + 1 else it } < maxMergers) {
            if (!wake.trySend(Unit).isSuccess) {
                activeMergers.decrementAndGet()
            }
        }
    }

    private val waiting = AtomicInteger()

    @Volatile
    private var closed = false

    /** The appends queued and not taken into a batch yet (the queue depth gauge). */
    val queued: Int get() = waiting.get()

    /**
     * [stream] in a batch with what other callers queued. A stream the log cannot take as it now stands, which the
     * batch answers [AppendOutcome.Unwritable], is thrown with its cause, as an append alone throws it
     * ([EventLog.append]).
     */
    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
        val outcome = awaitSingle(enqueue(listOf(Append.of(stream, transport)))).single()
        if (outcome is AppendOutcome.Unwritable) throw outcome.cause
        return outcome
    }

    /**
     * Queues the streams on their partitions' lanes, each aggregate's as one unit, grouped with what other callers
     * queued, and awaits them all. Once any unit may have committed ([AppendOutcome.Committed] or
     * [AppendOutcome.Unknown]), another unit's failure is answered [AppendOutcome.Unknown] for its streams rather than
     * thrown, upholding [EventLog.appendAll]'s contract (#8109).
     */
    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
        val units = streams.indices.groupBy { streams[it].stream.ref }.values.toList()
        val queued = ArrayList<Pending>(units.size)
        var enqueueFailure: IllegalStateException? = null
        try {
            units.forEach { unit -> queued += enqueue(unit.map { streams[it] }) }
        } catch (failure: IllegalStateException) {
            var anyTaken = false
            queued.forEach { if (!it.withdraw()) anyTaken = true }
            if (!anyTaken) throw failure
            enqueueFailure = failure
        } catch (cancelled: CancellationException) {
            queued.forEach { it.withdraw() }
            throw cancelled
        }
        val unitOutcomes = if (enqueueFailure == null) {
            await(queued)
        } else {
            awaitPartial(units, queued, enqueueFailure)
        }
        val outcomes = arrayOfNulls<AppendOutcome>(streams.size)
        units.zip(unitOutcomes).forEach { (unit, results) ->
            unit.zip(results).forEach { (index, outcome) -> outcomes[index] = outcome }
        }
        return outcomes.map { checkNotNull(it) }
    }

    /** Queues [streams], one aggregate's, as one unit on its partition's lane, waiting for room when it is full. */
    private suspend fun enqueue(streams: List<Append>): Pending {
        check(!closed) { "The append queue is closed." }
        val context = currentCoroutineContext()
        val deadline = context[AppendDeadline]
        if (deadline != null && deadline.hasPassed()) {
            return Pending.expired(streams, waiting)
        }
        val pending = Pending(streams, waiting, context[ExecutionLease] === ExecutionLease.NOT_HELD, deadline)
        val lane = lanes[Partitioner.partitionOf(pending.ref, log.partitions)]
        waiting.incrementAndGet()
        try {
            lane.send(pending)
        } catch (closedLane: ClosedSendChannelException) {
            waiting.decrementAndGet()
            throw IllegalStateException("The append queue is closed.", closedLane)
        } catch (cancelled: CancellationException) {
            // A cancelled send may still have queued it (prompt cancellation): the lane skips it once withdrawn.
            pending.withdraw()
            throw cancelled
        }
        return pending
    }

    private suspend fun awaitSingle(pending: Pending): List<AppendOutcome> = try {
        pending.outcome.await()
    } catch (cancelled: CancellationException) {
        pending.withdraw()
        throw cancelled
    }

    private suspend fun await(queued: List<Pending>): List<List<AppendOutcome>> {
        if (queued.size == 1) {
            return listOf(awaitSingle(queued[0]))
        }
        val settled = ArrayList<Result<List<AppendOutcome>>>(queued.size)
        try {
            queued.forEach { settled += awaitUnit(it) }
        } catch (cancelled: CancellationException) {
            queued.forEach { it.withdraw() }
            throw cancelled
        }
        return settleUnits(queued.map { it.streams.size }, settled)
    }

    /**
     * When [enqueue] threw [failure] after an earlier unit was already taken by its lane: awaits the taken units and
     * returns outcomes if any may have committed, otherwise rethrows [failure].
     */
    private suspend fun awaitPartial(
        units: List<List<Int>>,
        queued: List<Pending>,
        failure: IllegalStateException,
    ): List<List<AppendOutcome>> {
        val settled = ArrayList<Result<List<AppendOutcome>>>(units.size)
        try {
            queued.forEach { pending ->
                settled += if (pending.withdrawn) Result.failure(failure) else awaitUnit(pending)
            }
        } catch (cancelled: CancellationException) {
            queued.forEach { it.withdraw() }
            throw cancelled
        }
        repeat(units.size - queued.size) { settled += Result.failure(failure) }
        return settleUnits(units.map { it.size }, settled)
    }

    private suspend fun awaitUnit(pending: Pending): Result<List<AppendOutcome>> = try {
        Result.success(pending.outcome.await())
    } catch (cancelled: CancellationException) {
        if (!currentCoroutineContext().isActive) throw cancelled
        Result.failure(cancelled)
    } catch (
        @Suppress("TooGenericExceptionCaught") // Rethrown unless another unit may have committed (#8109).
        failure: Throwable,
    ) {
        if (Fatals.isFatal(failure)) throw failure
        Result.failure(failure)
    }

    private fun settleUnits(
        sizes: List<Int>,
        settled: List<Result<List<AppendOutcome>>>,
    ): List<List<AppendOutcome>> {
        val firstFailure = settled.firstNotNullOfOrNull { it.exceptionOrNull() }
            ?: return settled.map { it.getOrThrow() }
        val mayHaveCommitted = settled.any { result ->
            result.getOrNull()?.any { it is AppendOutcome.Committed || it is AppendOutcome.Unknown } == true
        }
        if (!mayHaveCommitted) {
            throw firstFailure
        }
        return sizes.zip(settled) { size, result ->
            result.getOrElse { failure -> List(size) { AppendOutcome.Unknown(failure) } }
        }
    }

    /** Stops taking appends, and returns once the queued ones are committed. */
    suspend fun close() {
        closed = true
        lanes.forEach { it.close() }
        workers.joinAll()
        handed.close()
        burstWake?.close()
        mergers.joinAll()
        root.cancel()
    }

    /** Commits one batch of [lane], [queued] holding what it read and did not take yet; false once the lane closed. */
    private suspend fun drain(lane: Channel<Pending>, queued: ArrayDeque<Pending>): Boolean {
        if (queued.isEmpty()) {
            queued.addLast(lane.receiveCatching().getOrNull() ?: return false)
        }
        while (queued.size < options.maxBatch) {
            queued.addLast(lane.tryReceive().getOrNull() ?: break)
        }
        val batch = take(queued)
        if (batch.isNotEmpty()) {
            if (merging) {
                // One group of the partition in flight: its next waits, so the partition's order holds.
                val handing = Handed(batch, counting.get())
                handing.counted?.handed(handing.streams)
                val queuedStreams = handedStreams.addAndGet(handing.streams)
                handed.send(handing)
                maybeWakeBurst(queuedStreams)
                handing.done.await()
            } else {
                val call = counting.get()?.let { it.clock.start() }
                val called = commit(batch, call?.marks)
                if (called) call?.done()
            }
        }
        return true
    }

    /**
     * Takes units of distinct aggregates, in queue order, up to [AppendQueueOptions.maxBatch] streams; the first unit
     * whatever its size.
     */
    private fun take(queued: ArrayDeque<Pending>): List<Pending> {
        val batch = ArrayList<Pending>(queued.size)
        val refs = HashSet<AggregateRef>()
        var streams = 0
        val iterator = queued.iterator()
        while (iterator.hasNext() && streams < options.maxBatch) {
            val pending = iterator.next()
            if (pending.ref in refs || batch.isNotEmpty() && streams + pending.streams.size > options.maxBatch) {
                continue
            }
            iterator.remove()
            if (pending.take()) {
                if (pending.expired()) {
                    pending.expireTaken()
                    continue
                }
                batch += pending
                refs += pending.ref
                streams += pending.streams.size
            }
        }
        return batch
    }

    /**
     * Commits [batch], its appends without the lease ([Pending.degraded]) in a call of their own under
     * [ExecutionLease.NOT_HELD], after the others: the log reads the lease from the call's coroutine, which is the
     * lane's or a committer's, not the caller's. A batch has them only while a partition changes hands.
     *
     * Committing them apart reorders no aggregate's appends: a batch holds at most one unit of each aggregate ([take]
     * passes over a unit whose aggregate is already in it, and a merged call takes the lanes' batches, whose
     * aggregates are in their own partition each), and a unit is one caller's, under one mark. So an aggregate's later
     * unit, whatever its mark, waits for the next batch.
     */
    private suspend fun commit(batch: List<Pending>, marks: StoreCallMarks?): Boolean {
        if (batch.none { it.degraded }) return commitAll(batch, marks)
        val (degraded, leased) = batch.partition { it.degraded }
        val leasedCalled = leased.isNotEmpty() && commitAll(leased, marks)
        val degradedCalled = withContext(ExecutionLease.NOT_HELD) {
            commitAll(degraded, marks.takeIf { !leasedCalled })
        }
        return leasedCalled || degradedCalled
    }

    /**
     * Not cancellable once the log call starts: units that expired or were withdrawn before starting are skipped, and
     * the rest complete whatever their callers do. [marks], when clocked, go in the log call's context. Returns whether
     * any live unit remained and the log was called.
     */
    private suspend fun commitAll(batch: List<Pending>, marks: StoreCallMarks?): Boolean {
        val live = batch.filter { it.startCommit() }
        if (live.isEmpty()) return false
        withContext(if (marks == null) NonCancellable else NonCancellable + marks) {
            val streams = if (live.size == 1) {
                live[0].streams
            } else {
                var total = 0
                for (i in live.indices) {
                    total += live[i].streams.size
                }
                ArrayList<Append>(total).apply {
                    for (i in live.indices) {
                        addAll(live[i].streams)
                    }
                }
            }
            counting.get()?.called(streams.size, if (merging) options.mergeMax else options.maxBatch)
            val outcomes = try {
                log.appendAll(streams).also {
                    marks?.returned()
                    check(
                        it.size == streams.size
                    ) { "The log returned ${it.size} outcomes for ${streams.size} appends." }
                }
            } catch (
                @Suppress("TooGenericExceptionCaught") // Whatever the log throws, each caller of the batch gets it.
                failure: Throwable,
            ) {
                marks?.returned()
                logger.debug(failure) { "A batch of ${live.size} appends failed." }
                live.forEach { it.outcome.completeExceptionally(failure) }
                return@withContext
            }
            var at = 0
            live.forEach { pending ->
                pending.outcome.complete(outcomes.subList(at, at + pending.streams.size))
                at += pending.streams.size
            }
        }
        return true
    }

    /**
     * One queued unit, the streams of one aggregate in version order: queued in its lane ([QUEUED]), taken into a
     * batch ([TAKEN]), started in a log call ([COMMITTING]), or withdrawn/expired before the call starts ([WITHDRAWN]).
     */
    private class Pending(
        val streams: List<Append>,
        private val waiting: AtomicInteger,
        /** Whether its caller runs without the partition's lease ([ExecutionLease.NOT_HELD]). */
        val degraded: Boolean,
        /** The latest instant at which this unit may start its log call, or null when unbounded. */
        private val deadline: AppendDeadline? = null,
        initialState: Int = QUEUED,
    ) {
        val ref: AggregateRef = streams.first().stream.ref
        val outcome = CompletableDeferred<List<AppendOutcome>>()
        private val state = AtomicInteger(initialState)

        val withdrawn: Boolean get() = state.get() == WITHDRAWN

        fun expired(): Boolean = deadline != null && deadline.hasPassed()

        fun take(): Boolean = state.compareAndSet(QUEUED, TAKEN).also {
            if (it) {
                waiting.decrementAndGet()
            }
        }

        /** Withdraws this unit while it has not started committing; true when it is guaranteed never to call the log. */
        fun withdraw(): Boolean {
            if (state.compareAndSet(QUEUED, WITHDRAWN)) {
                waiting.decrementAndGet()
                return true
            }
            return state.compareAndSet(TAKEN, WITHDRAWN) || state.get() == WITHDRAWN
        }

        /** Marks a [TAKEN] unit expired before handing it to a log call and answers its caller [AppendOutcome.Unwritable]. */
        fun expireTaken(): Boolean = state.compareAndSet(TAKEN, WITHDRAWN).also {
            if (it) {
                failExpired()
            }
        }

        /** Transitions [TAKEN] -> [COMMITTING] unless expired or already withdrawn; true when this unit enters the log call. */
        fun startCommit(): Boolean {
            if (expired()) {
                expireTaken()
                return false
            }
            return state.compareAndSet(TAKEN, COMMITTING)
        }

        private fun failExpired() {
            val cause = AppendDeadlineExceededException(ref)
            outcome.complete(List(streams.size) { AppendOutcome.Unwritable.of(cause) })
        }

        companion object {
            fun expired(streams: List<Append>, waiting: AtomicInteger): Pending =
                Pending(streams, waiting, degraded = false, deadline = null, initialState = WITHDRAWN).apply {
                    failExpired()
                }
        }
    }

    private companion object {
        const val QUEUED = 0
        const val TAKEN = 1
        const val COMMITTING = 2
        const val WITHDRAWN = 3
        val logger = KotlinLogging.logger {}
    }
}
