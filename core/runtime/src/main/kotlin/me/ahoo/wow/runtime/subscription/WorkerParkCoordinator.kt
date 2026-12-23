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
    /**
     * Whether [retry], just popped from its [lane], went back behind the live entries queued there before the one it
     * is parked from: they are handled first, as everything of the aggregate before a retry is (#10759). None comes
     * later, since the retry was queued once the source was read up to that entry ([SubscriptionWorker.hasReadTo]).
     * Asked at each pop, since a run may put its entries back in the lane behind the retry ([LaneOps.settle]). On a
     * worker abandoned meanwhile, whose lanes were emptied, the retry is answered as stopped.
     */
    fun wentBehindEarlier(retry: LaneItem.Retry, lane: Lane<LaneItem>): Boolean {
        val from = worker.source.ordinalOf(retry.parked)
        return synchronized(worker) {
            val earlier = lane.items.indexOfLast { it is LaneItem.Live && worker.source.ordinalOf(it.entry) < from }
            when {
                worker.abandoned -> retry.answerStopped()
                earlier >= 0 -> lane.items.add(earlier + 1, retry)
                else -> return false
            }
            true
        }
    }

    /**
     * Waits for the stored checkpoint to pass [entry] after a parked retry ended it unrecorded, before running the
     * next entry (#8967): marks handled copies so live admission skips them, completes any already queued in [lane] so
     * the watermark can advance past [entry], and gives up immediately if the worker stops.
     */
    suspend fun awaitUnrecordedInRetry(
        ref: AggregateRef,
        lane: Lane<LaneItem>,
        startOrdinal: Long,
        entry: SourcedEntry,
    ) {
        val throughOrdinal = worker.source.ordinalOf(entry)
        val signaled = synchronized(worker) {
            worker.parking.retriedInRun(ref, startOrdinal, throughOrdinal)
            drainRetriedLocked(lane, startOrdinal, throughOrdinal)
        }
        signalSkipped(signaled)
        if (!worker.holds.holdWhileRunning(ref, entry.position.sequence, worker.running.stop)) {
            worker.running.givenUp(ref)
            awaitCancellation()
        }
    }

    /**
     * Called under `worker`'s monitor: removes and completes any live items already queued in [lane] whose ordinal lies
     * in [fromOrdinal]..[throughOrdinal], returning those whose wait hops must be signaled once the monitor is released.
     * What is held back there completes too: a retry that waits for the checkpoint to pass it handled it.
     */
    fun drainRetriedLocked(
        lane: Lane<LaneItem>,
        fromOrdinal: Long,
        throughOrdinal: Long,
    ): List<SourcedEntry> {
        worker.heldEntries.handledLocked(lane.ref, fromOrdinal..throughOrdinal)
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

    /**
     * Handles [ref]'s streams again from its parked version and resolves its ledger entry. Before the source was read
     * up to that version ([SubscriptionWorker.hasReadTo]) it starts nothing: what comes before it is still to be
     * handled, and would come after what the retry handled, to be dropped as a copy (#10759).
     */
    suspend fun retry(ref: AggregateRef, acceptGaps: Boolean, failedAt: Long? = null): RetryOutcome {
        // A read that finds no entry acts on the parking held before it alone, never on a park landed after it: that
        // parking was resolved behind this worker, and is replayed as the check replays it ([replayResolvedElsewhere]).
        val before = synchronized(worker) { worker.parking.heldOf(ref) }
        val entry = worker.ledger.parked(worker.subscription.id, ref)
        val parked = entry ?: before?.entry
        return when {
            parked == null || worker.hasReadTo(parked) -> retry(ref, entry, before, acceptGaps, failedAt)
            entry == null -> RetryOutcome.NOT_PARKED
            else -> RetryOutcome.NOT_HERE
        }
    }

    /** Retries [ref] from its ledger's [entry], or, when it has none, from the parking held [before] it was read. */
    private suspend fun retry(
        ref: AggregateRef,
        entry: ParkedAggregate?,
        before: ParkStates.Held?,
        acceptGaps: Boolean,
        failedAt: Long?,
    ): RetryOutcome {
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
        val held = worker.parking.heldOf(ref) != null
        val item = LaneItem.Retry(entry, CompletableDeferred(), acceptGaps, failedAt = failedAt, held = held)
        worker.parking.retrying(ref, item.result, worker.source.ordinalOf(entry), entry.failedAt)
        return item.result to worker.enqueueLocked(ref, item, first = true)
    }

    private suspend fun awaitRetryOutcome(result: Deferred<RetryOutcome>, failedAt: Long?): RetryOutcome {
        val outcome = result.await()
        return if (failedAt == null && outcome == RetryOutcome.STALE) RetryOutcome.PARKED else outcome
    }

    /**
     * Replays the aggregates parked here that are due ([ParkStates.heldBack]) and whose ledger entry is gone, removed
     * behind this worker. These replays share [SubscriptionWorker.retryPermits] with [ParkedRetries] (#8216).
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

    /**
     * The ledger parks [ref] no more, its parking resolved behind this worker or by it: true once what was held back
     * behind it is done with. A retry handled it: the one that runs here, or else the replay of the parking this
     * worker still holds, started now. Or the worker holds none any more: its own retry handled it, its own skip
     * discarded it. False when the retry left the aggregate parked, or a skip still runs.
     *
     * It takes no retry permit: a retry that holds one may wait for the checkpoint to pass what waits here (#8967), and
     * the window it waits in bounds the replays. It replays whoever took the parking off, since the ledger does not
     * say: a late retry handled what the ledger was told of, and a late skip was asked to discard it, but nobody did
     * either behind an entry deleted by hand.
     */
    suspend fun handledSinceGone(ref: AggregateRef): Boolean {
        var replayed: ParkStates.Held? = null
        var dispatchAction: Any? = null
        val result = synchronized(worker) {
            worker.parking.running(ref) ?: run {
                val held = worker.parking.heldOf(ref) ?: return true
                // A worker that stops starts nothing: what waits is the next owner's.
                val replaying = if (worker.abandoned) null else replayingLocked(held)
                val (replay, action) = replaying ?: return false
                replayed = held
                dispatchAction = action
                replay
            }
        }
        worker.queued.dispatch(dispatchAction)
        replayed?.let(::toldReplayed)
        return result.await() == RetryOutcome.RESOLVED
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
            if (!worker.parking.cleared(held)) return null
            return CompletableDeferred(RetryOutcome.PARKED) to worker.heldEntries.releaseLocked(held.ref)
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
                "$gone It is not replayed, since it can only be skipped: the entries it held back before are not handled."
            } else {
                "$gone It is replayed from there, as a retry, with the entries it held back."
            }
        }
    }

    private companion object {
        val logger = KotlinLogging.logger(SubscriptionWorker::class.java.name)
    }
}
