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
import me.ahoo.wow.spi.ledger.SkippedRange

/**
 * Coordinates parked-aggregate lifecycle on a [SubscriptionWorker]: parking failures, external parkings, operator
 * retries and skips, putting back and replaying parkings resolved elsewhere, and unrecorded-entry holds during retries.
 *
 * All monitor sections synchronize on `worker` to preserve the worker's single-monitor invariant.
 */
internal class WorkerParkCoordinator(private val worker: SubscriptionWorker) {
    /**
     * Whether [retry], just popped from its [lane], went back behind the live entries queued there before the one it
     * is parked from: they are handled first, as everything of the aggregate before a retry is (#10759). None comes
     * later, since the retry was queued once the source was read up to that entry ([SubscriptionWorker.hasReadTo]), or
     * holds it no more: that retry is refused, and handles nothing.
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
        synchronized(worker) {
            worker.parking.retriedInRun(ref, startOrdinal, throughOrdinal)
            drainRetriedLocked(lane, startOrdinal, throughOrdinal)
        }
        if (!worker.holds.holdWhileRunning(ref, entry.position.sequence, worker.running.stop)) {
            worker.running.givenUp(ref)
            awaitCancellation()
        }
    }

    /**
     * Called under `worker`'s monitor: removes and completes any live items already queued in [lane] whose ordinal lies
     * in [fromOrdinal]..[throughOrdinal]. Their wait hops were already signalled by the retry that handled them
     * (#10766). What is held back up to there completes too: a retry that waits for the checkpoint to pass it handled
     * it, or one before it did.
     */
    fun drainRetriedLocked(
        lane: Lane<LaneItem>,
        fromOrdinal: Long,
        throughOrdinal: Long,
    ) {
        worker.heldEntries.handledLocked(lane.ref, throughOrdinal)
        val iterator = lane.items.iterator()
        while (iterator.hasNext()) {
            val queued = iterator.next()
            if (queued is LaneItem.Live && worker.source.ordinalOf(queued.entry) in fromOrdinal..throughOrdinal) {
                iterator.remove()
                queued.observation?.also { queued.observation = null }?.skipped()
                worker.completeLocked(queued.slot)
            }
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
        worker.lanes.launch { worker.notifier.notifyIsolated(notice) }
    }

    /**
     * Parks the aggregate at [sourced]'s version, and at its position in a topic; its later entries are skipped until
     * the ledger entry is resolved. Those that failed with it, as one batch, complete with it, the last of them at the
     * sequence [through].
     */
    suspend fun park(
        sourced: SourcedEntry,
        failure: Throwable,
        fromVersion: Int = sourced.stream.version,
        through: Long = sourced.position.sequence,
    ) {
        val (entry, changed) = worker.writes.park(sourced, failure, fromVersion, through = through)
        if (changed) tellParked(entry)
        // As a restart reads it back from the ledger: an undecodable message parks from the first version.
        synchronized(worker) {
            worker.parking.park(entry.ref, worker.source.ordinalOf(entry), entry)
            worker.parking.discard(entry.ref, entry.skipped)
            // They complete now, and only the parking knows of them: a skip discards them too, parked from earlier.
            worker.parking.heldAt(entry.ref, through, told = true)
        }
        worker.hops.parked(sourced, failure)
    }

    /**
     * Records an [entry] already parked in the ledger by another path (a cross-context rejection receipt, #7456), so
     * later live entries of [entry]'s aggregate are held back until it is retried or skipped. What was skipped of it is
     * passed over, whether or not it is parked ([ParkStates.discard]).
     */
    fun parkedExternally(entry: ParkedAggregate, mark: Long) {
        if (worker.source.ofAnotherIncarnation(entry)) {
            return
        }
        synchronized(worker) {
            if (entry.partition == worker.partition) worker.parking.discard(entry.ref, entry.skipped)
            if (!entry.parked || worker.marks.resolvedSince(entry, mark)) return
            worker.parking.park(entry.ref, worker.source.ordinalOf(entry), entry)
        }
    }

    /** The active retry of [ref] here, or null: an external park waits for it before it writes the ledger (#7456). */
    fun retrying(ref: AggregateRef): Deferred<RetryOutcome>? =
        synchronized(worker) { worker.parking.retryingResult(ref) }

    /**
     * Handles [ref]'s streams again from its parked version and resolves its ledger entry. Before the source was read
     * up to that version ([SubscriptionWorker.hasReadTo]) it starts nothing: what comes before it is still to be
     * handled, and would come after what the retry handled, to be dropped as a copy (#10759). An automatic retry says
     * until when the ledger leases it ([leasedUntil]), and is counted there as its handler starts (#10767).
     */
    suspend fun retry(
        ref: AggregateRef,
        acceptGaps: Boolean,
        parkingId: String? = null,
        leasedUntil: Long? = null,
    ): RetryOutcome {
        // A read that finds no entry acts on the parking held before it alone, never on a park landed after it: that
        // parking was resolved behind this worker, and is retried once it is put back.
        val before = synchronized(worker) { worker.parking.heldOf(ref) }
            ?.takeIf { parkingId == null || it.entry.parkingId == parkingId }
        var entry = worker.ledger.parked(worker.subscription.id, ref)
        var named = parkingId
        if (entry == null && before != null) {
            val again = putBack(before, once = true)
            entry = worker.ledger.parked(worker.subscription.id, ref)
            if (named != null && again != null) named = again.parkingId
        }
        val hasRead = entry == null || worker.hasReadTo(entry)
        return if (hasRead) retry(ref, entry, acceptGaps, named, leasedUntil) else RetryOutcome.NOT_HERE
    }

    /** Retries [ref] from its ledger's [entry]; when it has none, a retry asked for joins the one running, if any. */
    private suspend fun retry(
        ref: AggregateRef,
        entry: ParkedAggregate?,
        acceptGaps: Boolean,
        parkingId: String?,
        leasedUntil: Long?,
    ): RetryOutcome {
        var dispatchAction: Any? = null
        val result = synchronized(worker) {
            if (worker.abandoned) return RetryOutcome.NOT_HERE
            if (parkingId != null && entry != null && entry.parkingId != parkingId) {
                return RetryOutcome.STALE
            }
            worker.parking.running(ref, hasLedgerEntry = entry != null, parkingId = parkingId) ?: run {
                if (entry == null) return RetryOutcome.NOT_PARKED
                if (entry.skipOnly) {
                    return RetryOutcome.PARKED
                }
                val (queuedResult, action) =
                    queueRetryLocked(ref, entry, acceptGaps, parkingId, leasedUntil = leasedUntil)
                dispatchAction = action
                queuedResult
            }
        }
        worker.queued.dispatch(dispatchAction)
        return awaitRetryOutcome(result, parkingId)
    }

    private fun queueRetryLocked(
        ref: AggregateRef,
        entry: ParkedAggregate,
        acceptGaps: Boolean,
        parkingId: String?,
        replay: Boolean = false,
        leasedUntil: Long? = null,
    ): Pair<CompletableDeferred<RetryOutcome>, Any?> {
        val item = LaneItem.Retry(entry, CompletableDeferred(), acceptGaps, replay, parkingId, leasedUntil)
        worker.parking.retrying(ref, item.result, worker.source.ordinalOf(entry), entry.parkingId)
        return item.result to worker.enqueueLocked(ref, item, first = true)
    }

    private suspend fun awaitRetryOutcome(result: Deferred<RetryOutcome>, parkingId: String?): RetryOutcome {
        val outcome = result.await()
        return if (parkingId == null && outcome == RetryOutcome.STALE) RetryOutcome.PARKED else outcome
    }

    /**
     * Replays the aggregates parked here that are due ([ParkStates.heldBack]) and whose ledger entry is gone, removed
     * behind this worker, once it is put back ([putBack]), or was before. These replays share
     * [SubscriptionWorker.retryPermits] with [ParkedRetries] (#8216).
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
            var replay: Deferred<RetryOutcome>? = null
            try {
                replay = replayIfGone(held[index])
            } finally {
                // The permit is its replay's until that ends.
                if (replay == null) worker.retryPermits.release()
            }
            replay?.invokeOnCompletion { worker.retryPermits.release() }
        }
    }

    /** Checks one due aggregate, holding a retry permit: its replay, queued here, or null when there is none. */
    @Suppress("TooGenericExceptionCaught") // Whatever the ledger throws, the other aggregates are checked.
    private suspend fun replayIfGone(aggregate: ParkStates.Held): Deferred<RetryOutcome>? {
        val ref = aggregate.ref
        val held = try {
            if (!aggregate.putBack && worker.ledger.parked(worker.subscription.id, ref) == null) {
                putBack(aggregate, once = true)
            }
            val back = synchronized(worker) { worker.parking.heldOf(ref) }?.takeIf { it.putBack } ?: return null
            back.takeIf { worker.hasReadTo(it.entry) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(RuntimeFailures.DEFAULT.forLog(failure)) {
                "Failed to read the ledger entry of $ref, or to put it back " +
                    "(${RuntimeFailures.DEFAULT.reasonOf(failure)}): checked next scan."
            }
            null
        }
        if (held == null) {
            synchronized(worker) { worker.parking.dueAgain(ref) }
            return null
        }
        val (result, dispatchAction) = synchronized(worker) {
            // Retried or skipped meanwhile, as an operator asked, it is not replayed.
            if (worker.abandoned || worker.parking.heldOf(ref)?.state !== held.state) return null
            queueRetryLocked(ref, held.entry, acceptGaps = false, parkingId = held.entry.parkingId, replay = true)
        }
        worker.queued.dispatch(dispatchAction)
        return result
    }

    /**
     * The ledger parks an aggregate no more, though [holder] holds it back here: its parking was resolved behind this
     * worker. Parks it there again ([ParkWrites.putBack]), so what it holds back stays parked and the checkpoint goes
     * on, however long its retry takes: the one that runs, or else a replay the next check starts
     * ([replayResolvedElsewhere]). It is replayed whether a late retry took the parking off, which handled what the
     * ledger was told of, or a hand that deleted the entry, behind which nobody did: the ledger does not tell the two
     * apart. One that can only be skipped is cleared, and what waits for the ledger is handled as it comes.
     *
     * A skip does say so there ([ParkedPlaces.skipOf]), be it this worker's own, whose answer was lost (#10877), or a
     * late one of an owner before: its parking is cleared, what it discarded completes, and what waits past that is
     * handled as it comes. Where this worker told the ledger of more than that owner held back, the aggregate is parked
     * from the first entry the skip did not discard, and replayed from there. A retry that runs from the parking goes
     * on: it settles the aggregate as it ends.
     *
     * Returns the entry stored, null when it is not: another parking of the aggregate stands in the ledger or here by now,
     * or the partition stops here, whose next owner reads on from the checkpoint.
     *
     * A scan and an operator's retry run outside the partition's lanes, so a hand-off does not cancel them: they write
     * [once] and fail with the ledger, and the scan goes on to its other aggregates. Only a write under way as the
     * partition stops may land after it: the next owner finds that parking at a scan, holds the aggregate back, and
     * retries it as its retry spec says, which handles again what was handled since; one that is not retried by itself
     * waits for an operator.
     */
    suspend fun putBack(holder: ParkStates.Held, once: Boolean = false): ParkedAggregate? {
        val put = CompletableDeferred<ParkedAggregate?>()
        synchronized(worker) {
            if (worker.abandoned || !worker.parking.puttingBack(holder, put)) return null
        }
        var entry: ParkedAggregate? = null
        try {
            val skip = if (holder.retrying) null else skipOf(holder.entry, once)
            val from = if (skip == null) holder.entry else skip.rest
            if (from == null || from.skipOnly) {
                clear(holder, skip?.range)
            } else {
                val held = synchronized(worker) { worker.parking.heldThrough(from.ref) }
                entry = worker.writes.putBack(from, held, once)
                entry?.let {
                    synchronized(worker) {
                        worker.parking.putBack(holder, it)
                        worker.parking.discard(it.ref, it.skipped)
                    }
                }
            }
        } finally {
            // However it ended: a retry that runs from it waits for the answer.
            put.complete(entry)
        }
        return entry
    }

    /**
     * Whether nothing holds [ref] back here, asked of an aggregate the ledger parks no more, before what it keeps of a
     * skip is taken off ([collectRemains]). It alone says that a skip took a parking this worker still holds, the
     * answer lost (#10877): that parking is settled here first ([putBack]), or it would be replayed once nothing says
     * so. One resolved otherwise is left to its replay, and a retry or a skip that runs to its end.
     */
    suspend fun settleSkipped(ref: AggregateRef): Boolean {
        val held = synchronized(worker) {
            if (!worker.parking.tracks(ref)) return true
            worker.parking.heldOf(ref)
        } ?: return false
        if (worker.places.skipOf(held.entry) == null) return false
        putBack(held, once = true)
        return synchronized(worker) { !worker.parking.tracks(ref) }
    }

    /** What the ledger says of a skip that took [parked] off ([ParkedPlaces.skipOf]), asked [once] as [putBack] is. */
    private suspend fun skipOf(parked: ParkedAggregate, once: Boolean): ParkedPlaces.Skipped? {
        if (once) return worker.places.skipOf(parked)
        val what = "read what was skipped of ${parked.ref} for ${worker.subscription.id}"
        return retryForever(worker.options.readRetry, { what }) { worker.places.skipOf(parked) }
    }

    /**
     * Clears [holder]'s parking, gone from the ledger, which can only be skipped, or which a skip took that discarded
     * [skipped], null for none ([putBack]).
     */
    private fun clear(holder: ParkStates.Held, skipped: SkippedRange?) {
        var dispatchAction: Any? = null
        synchronized(worker) {
            if (!worker.parking.cleared(holder)) return
            worker.parking.discard(holder.ref, skipped)
            dispatchAction = worker.heldEntries.releaseLocked(holder.ref, skipped?.through)
        }
        worker.queued.dispatch(dispatchAction)
        val why = if (skipped != null) {
            "a skip took it, whose answer did not come here. It is not replayed"
        } else {
            "resolved elsewhere. It is not replayed, since it can only be skipped"
        }
        logger.warn {
            "Subscription ${worker.subscription.name} in partition ${worker.partition} has no ledger entry of " +
                "${holder.ref} any more, parked from version ${holder.entry.fromVersion}: $why: the entries it held " +
                "back before are not handled."
        }
    }

    /** Ends [ref]'s parking without handling what it held back ([ParkedSkipRun]). */
    suspend fun skip(ref: AggregateRef, parkingId: String? = null): Boolean {
        var dispatchAction: Any? = null
        val result = synchronized(worker) {
            if (worker.abandoned) return false
            if (!worker.parking.skipping(ref)) {
                return false
            }
            val item = LaneItem.Skip(CompletableDeferred(), parkingId)
            dispatchAction = worker.enqueueLocked(ref, item, first = true)
            item.result
        }
        worker.queued.dispatch(dispatchAction)
        return result.await()
    }

    private companion object {
        val logger = KotlinLogging.logger(SubscriptionWorker::class.java.name)
    }
}
