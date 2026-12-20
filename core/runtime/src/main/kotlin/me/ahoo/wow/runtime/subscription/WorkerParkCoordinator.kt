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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.runtime.subscription.AggregateLanes.Lane
import me.ahoo.wow.spi.ledger.ParkedAggregate

/**
 * Coordinates parked-aggregate lifecycle on a [SubscriptionWorker]: parking failures, external parkings, operator
 * retries and skips, replaying entries resolved elsewhere, and unrecorded-entry holds during retries.
 *
 * All monitor sections synchronize on `worker` to preserve the worker's single-monitor invariant.
 */
internal class WorkerParkCoordinator(private val worker: SubscriptionWorker) {
    /** Active retries waiting on a checkpoint that must wake if an earlier live entry arrives in their lane (#8967). */
    private class EarlierWake(val beforeOrdinal: Long, val signal: CompletableDeferred<Unit>)

    private val earlierWakes = HashMap<AggregateRef, EarlierWake>()

    /** Called under `worker`'s monitor when a live item is enqueued on [ref]. */
    fun wakeEarlierLocked(ref: AggregateRef, entry: SourcedEntry) {
        if (earlierWakes.isEmpty()) return
        earlierWakes[ref]?.takeIf { worker.source.ordinalOf(entry) < it.beforeOrdinal }?.let {
            earlierWakes.remove(ref)
            it.signal.complete(Unit)
        }
    }

    /**
     * Waits for the stored checkpoint to pass [entry] after a parked retry ended it unrecorded, before running the
     * next entry (#8967): marks handled copies so live admission skips them, completes any already queued in [lane] so
     * the watermark can advance past [entry], runs any earlier live entry (before [startOrdinal]) that arrived on
     * catch-up behind the retry so it cannot block the watermark, and gives up immediately if the worker stops.
     */
    suspend fun awaitUnrecordedInRetry(
        ref: AggregateRef,
        lane: Lane<LaneItem>,
        startOrdinal: Long,
        entry: SourcedEntry,
    ) {
        val throughOrdinal = worker.source.ordinalOf(entry)
        var stored = false
        while (!stored) {
            var earlier: LaneItem.Live? = null
            var wake: CompletableDeferred<Unit>? = null
            val signaled = synchronized(worker) {
                worker.parking.retriedInRun(ref, startOrdinal, throughOrdinal)
                val drained = drainRetriedLocked(lane, startOrdinal, throughOrdinal)
                earlier = pollEarlierLiveLocked(lane, startOrdinal)
                if (earlier == null && !worker.running.stop.isCompleted) {
                    wake = CompletableDeferred<Unit>().also { earlierWakes[ref] = EarlierWake(startOrdinal, it) }
                }
                drained
            }
            signalSkipped(signaled)
            val earlierLive = earlier
            if (earlierLive != null) {
                worker.runLive(earlierLive, lane)
                continue
            }
            val currentWake = wake
            stored = try {
                worker.holds.holdWhileRunning(ref, entry.position.sequence, worker.running.stop, currentWake)
            } finally {
                if (currentWake != null) {
                    synchronized(worker) {
                        if (earlierWakes[ref]?.signal === currentWake) {
                            earlierWakes.remove(ref)
                        }
                    }
                }
            }
            if (!stored && worker.running.stop.isCompleted) {
                worker.running.givenUp(ref)
                awaitCancellation()
            }
        }
    }

    /** Called under `worker`'s monitor: pops the first live item in [lane] whose ordinal precedes [beforeOrdinal]. */
    private fun pollEarlierLiveLocked(lane: Lane<LaneItem>, beforeOrdinal: Long): LaneItem.Live? {
        val iterator = lane.items.iterator()
        while (iterator.hasNext()) {
            val queued = iterator.next()
            if (queued is LaneItem.Live && worker.source.ordinalOf(queued.entry) < beforeOrdinal) {
                iterator.remove()
                return queued
            }
        }
        return null
    }

    /**
     * Called under `worker`'s monitor: removes and completes any live items already queued in [lane] whose ordinal lies
     * in [fromOrdinal]..[throughOrdinal], returning those whose wait hops must be signaled once the monitor is released.
     */
    fun drainRetriedLocked(
        lane: Lane<LaneItem>,
        fromOrdinal: Long,
        throughOrdinal: Long,
    ): List<SourcedEntry> {
        val signaled = ArrayList<SourcedEntry>()
        val iterator = lane.items.iterator()
        while (iterator.hasNext()) {
            val queued = iterator.next()
            if (queued is LaneItem.Live && worker.source.ordinalOf(queued.entry) in fromOrdinal..throughOrdinal) {
                iterator.remove()
                queued.observation?.also { queued.observation = null }?.skipped()
                worker.completeLocked(queued.slot)
                if (worker.hops.waitsHere(queued.entry)) {
                    signaled += queued.entry
                }
            }
        }
        return signaled
    }

    fun signalSkipped(entries: List<SourcedEntry>) {
        if (entries.isEmpty()) return
        worker.lanes.launch {
            entries.forEach { worker.hops.signal(it, Result.success(HandledEntry.NOTHING), parked = false) }
        }
    }

    /** Tells the worker's notifier that [entry] parked, its ledger entry new or changed: a live park's, or a replay's. */
    fun tellParked(entry: ParkedAggregate) {
        if (worker.notifier === ParkedNotifier.NONE) return
        val notice = ParkedNotice(
            ParkedNotice.Kind.PARKED,
            worker.group,
            entry,
            worker.options.parked.specOf(entry),
            entry.failedAt,
        )
        worker.lanes.launch { worker.notifier.notifyQuietly(notice) }
    }

    /**
     * Parks the aggregate at [sourced]'s version, and at its position in a topic; its later entries are skipped until
     * the ledger entry is resolved.
     */
    suspend fun park(sourced: SourcedEntry, failure: Throwable, fromVersion: Int = sourced.stream.version) {
        val (entry, changed) = worker.writes.park(sourced, failure, fromVersion)
        if (changed) tellParked(entry)
        // As a restart reads it back from the ledger: an undecodable message parks from the first version.
        synchronized(worker) { worker.parking.park(entry.ref, worker.source.ordinalOf(entry), entry) }
        worker.hops.parked(sourced, failure)
    }

    /**
     * Records an [entry] already parked in the ledger by another path (a cross-context rejection receipt, #7456), so
     * later live entries of [entry]'s aggregate are held back until it is retried or skipped.
     */
    fun parkedExternally(entry: ParkedAggregate, mark: Long) {
        if (worker.source.ofAnotherIncarnation(entry)) {
            return
        }
        synchronized(worker) {
            if (worker.marks.resolvedSince(entry, mark)) return
            worker.parking.park(entry.ref, worker.source.ordinalOf(entry), entry)
        }
    }

    /** The active retry of [ref] here, or null: an external park waits for it before it writes the ledger (#7456). */
    fun retrying(ref: AggregateRef): Deferred<RetryOutcome>? =
        synchronized(worker) { worker.parking.retryingResult(ref) }

    /** Handles [ref]'s streams again from its parked version and resolves its ledger entry. */
    suspend fun retry(ref: AggregateRef, acceptGaps: Boolean, failedAt: Long? = null): RetryOutcome {
        // A read that finds no entry acts on the parking held before it alone, never on a park landed after it: that
        // parking was resolved behind this worker, and is replayed as the check replays it ([replayResolvedElsewhere]).
        val before = synchronized(worker) { worker.parking.heldOf(ref) }
        val entry = worker.ledger.parked(worker.subscription.id, ref)
        var replayed: ParkStates.Held? = null
        var dispatchAction: Any? = null
        val result = synchronized(worker) {
            if (worker.abandoned) return RetryOutcome.NOT_HERE
            if (failedAt != null && entry != null && entry.failedAt != failedAt) {
                return RetryOutcome.STALE
            }
            worker.parking.running(ref, hasLedgerEntry = entry != null, failedAt = failedAt) ?: run {
                if (entry == null) {
                    val held = before?.takeIf { failedAt == null || it.entry.failedAt == failedAt }
                    val (replay, action) = held?.let { replayingLocked(it) } ?: return RetryOutcome.NOT_PARKED
                    replayed = held
                    dispatchAction = action
                    return@run replay
                }
                if (entry.skipOnly) {
                    return RetryOutcome.PARKED
                }
                val (queuedResult, action) = queueRetryLocked(ref, entry, acceptGaps, failedAt)
                dispatchAction = action
                queuedResult
            }
        }
        worker.queued.dispatch(dispatchAction)
        replayed?.let(::toldReplayed)
        if (replayed?.entry?.skipOnly == true) return RetryOutcome.NOT_PARKED
        return awaitRetryOutcome(result, failedAt)
    }

    private fun queueRetryLocked(
        ref: AggregateRef,
        entry: ParkedAggregate,
        acceptGaps: Boolean,
        failedAt: Long?,
    ): Pair<CompletableDeferred<RetryOutcome>, Any?> {
        val item = LaneItem.Retry(entry, CompletableDeferred(), acceptGaps, failedAt = failedAt)
        worker.parking.retrying(ref, item.result, worker.source.ordinalOf(entry), entry.failedAt)
        return item.result to worker.enqueueLocked(ref, item, first = true)
    }

    private suspend fun awaitRetryOutcome(result: Deferred<RetryOutcome>, failedAt: Long?): RetryOutcome {
        val outcome = result.await()
        return if (failedAt == null && outcome == RetryOutcome.STALE) RetryOutcome.PARKED else outcome
    }

    /**
     * Replays the aggregates parked here that are due ([ParkStates.heldBack]) and whose ledger entry is gone, removed
     * behind this worker. Concurrent replays share [SubscriptionWorker.retryPermits] with [ParkedRetries] (#8216).
     */
    suspend fun replayResolvedElsewhere() {
        val held = synchronized(worker) { if (worker.abandoned) emptyList() else worker.parking.heldBack() }
        for (index in held.indices) {
            if (!worker.retryPermits.tryAcquire()) {
                synchronized(worker) {
                    for (rest in index until held.size) {
                        worker.parking.dueAgain(held[rest].ref)
                    }
                }
                return
            }
            replayIfGone(held[index])
        }
    }

    /** Checks one due aggregate holding a retry permit, handing the permit to its replay or releasing it. */
    @Suppress("TooGenericExceptionCaught") // Whatever the read throws, the other aggregates are read.
    private suspend fun replayIfGone(aggregate: ParkStates.Held) {
        var handedOff = false
        try {
            val gone = try {
                worker.ledger.parked(worker.subscription.id, aggregate.ref) == null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                synchronized(worker) { worker.parking.dueAgain(aggregate.ref) }
                logger.warn(failure) { "Failed to read the ledger entry of ${aggregate.ref}: checked next scan." }
                false
            }
            if (gone) {
                var dispatchAction: Any? = null
                val result = synchronized(worker) {
                    if (worker.abandoned) {
                        null
                    } else {
                        replayingLocked(aggregate)?.let { (deferred, action) ->
                            dispatchAction = action
                            deferred
                        }
                    }
                }
                worker.queued.dispatch(dispatchAction)
                if (result != null) {
                    handedOff = true
                    result.invokeOnCompletion { worker.retryPermits.release() }
                    toldReplayed(aggregate)
                }
            }
        } finally {
            if (!handedOff) {
                worker.retryPermits.release()
            }
        }
    }

    /**
     * Called under `worker`'s monitor: replays [held]'s parking, its entry gone, only while its state is still the one
     * read, as a retry ([ParkedRetryRun]), marked retrying and queued in one step; one that can only be skipped is
     * cleared, its answer false at once.
     */
    private fun replayingLocked(held: ParkStates.Held): Pair<CompletableDeferred<RetryOutcome>, Any?>? {
        if (held.entry.skipOnly) {
            return (CompletableDeferred(RetryOutcome.PARKED) to null).takeIf { worker.parking.cleared(held) }
        }
        val item = LaneItem.Retry(held.entry, CompletableDeferred(), acceptGaps = false, replay = true)
        if (!worker.parking.replaying(held, item.result)) return null
        return item.result to worker.enqueueLocked(held.ref, item, first = true)
    }

    /** Resolves [ref]'s ledger entry without handling what was skipped. */
    suspend fun skip(ref: AggregateRef, failedAt: Long? = null): Boolean {
        var dispatchAction: Any? = null
        val result = synchronized(worker) {
            if (worker.abandoned) return false
            if (!worker.parking.skipping(ref)) {
                return false
            }
            val item = LaneItem.Skip(CompletableDeferred(), failedAt)
            dispatchAction = worker.enqueueLocked(ref, item, first = true)
            item.result
        }
        worker.queued.dispatch(dispatchAction)
        return result.await()
    }

    private fun toldReplayed(held: ParkStates.Held) {
        val entry = held.entry
        val gone = "Subscription ${worker.subscription.name} in partition ${worker.partition} has no ledger entry of " +
            "${held.ref} any more, parked from version ${entry.fromVersion}: resolved elsewhere."
        logger.warn {
            if (entry.skipOnly) {
                "$gone It is not replayed, since it can only be skipped: the entries it held back are not handled."
            } else {
                "$gone It is replayed from there, as a retry, with the entries it held back."
            }
        }
    }

    private companion object {
        val logger = KotlinLogging.logger(SubscriptionWorker::class.java.name)
    }
}
