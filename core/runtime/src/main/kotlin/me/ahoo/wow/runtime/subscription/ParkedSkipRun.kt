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

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.ledger.tokenInPartition

/**
 * The skips of parked aggregates in their lanes for a [worker] ([LaneItem.Skip]), on its [ParkStates] under its
 * monitor.
 *
 * A skip discards what the parking held back by then: the entry it is parked from, any later versions whose rejections
 * it covered ([me.ahoo.wow.spi.ledger.AwaitedReceipts.coveredVersions]), and those of the aggregate held back behind
 * it, here ([ParkStates.heldThrough]) or, before a restart, by whoever told the ledger of them
 * ([ParkedAggregate.heldThrough]); never an entry taken later, nor one that waits in the lane without having been held
 * back. It leaves that range in the ledger in the parking's place ([ParkedAggregates.skipTo]), so a restart below it
 * passes over the same entries (#10763). For a saga of the log it stays there as long as a late receipt may park the
 * aggregate below it ([parkedByReceipts]), however far the checkpoint comes.
 */
internal class ParkedSkipRun(private val worker: SubscriptionWorker) {
    private val entries = ParkedAggregates(worker.ledger)

    /**
     * Ends [ref]'s parking without handling what it held back, and settles its state before [item] answers.
     *
     * A skip that names its parking ([LaneItem.Skip.parkingId]) ends only that one (#7412). An entry parked anew since
     * it was named, by a retry that failed again or by a failure after a retry resolved it, the entry this lane ran
     * before the skip among them, stays parked: the skip answers false, and its caller's ledger write of the request
     * finds the entry stale. So it does before the partition is read up to the entry it is parked from
     * ([ParkedPlaces.hasReadTo]): what the parking holds back is not known here before that, and the request is run
     * once it is.
     *
     * A write that threw may have been applied (#10877). The skip fails and the aggregate stays parked here; whoever
     * finds that the ledger parks it no more, a second skip here among them, reads there what the first discarded
     * ([ParkedPlaces.skipOf]).
     */
    @Suppress("TooGenericExceptionCaught") // The failure goes to the caller of skip; the aggregate stays parked.
    internal suspend fun runSkip(ref: AggregateRef, item: LaneItem.Skip) {
        var done: Done? = null
        val outcome = try {
            done = skip(ref, item.parkingId)
            Result.success(done != null)
        } catch (failure: Exception) {
            Result.failure(failure)
        } finally {
            // Settled before the skip answers: an entry taken once it has is handled, never held back as a parked one.
            worker.queued.dispatch(synchronized(worker) { settleLocked(ref, done) })
        }
        val cancelled = outcome.exceptionOrNull() as? CancellationException
        when {
            // The lane was cancelled by a stop: the skip answers as stopped here, so its caller leaves the request
            // for the partition's next owner (#9783).
            cancelled != null -> item.result.complete(false)
            else -> outcome.fold({ item.result.complete(it) }, { item.result.completeExceptionally(it) })
        }
        cancelled?.let { throw it }
    }

    /** Ends the parking of [ref] in the ledger, the one named [parkingId] when it is; null when it does not. */
    private suspend fun skip(ref: AggregateRef, parkingId: String?): Done? {
        val row = worker.ledger.row(worker.subscription.id, ref) ?: return null
        if (!row.parked) return skippedBefore(ref, parkingId)
        // In this partition and of the named parking (#8949): an entry of another partition or parked anew stays parked.
        if (row.partition != worker.partition || (parkingId != null && row.parkingId != parkingId)) return null
        if (worker.source.ofAnotherIncarnation(row)) {
            // It names entries of the topic's earlier incarnation: none of this one's is discarded with it.
            return entries.resolve(row.tokenInPartition).removedOrNull?.let { Done(null, it) }
        }
        if (!worker.places.hasReadTo(row)) return null
        val from = worker.source.ordinalOf(row)
        val covered = row.awaited?.coveredVersions.orEmpty()
        val sequence = maxOf(worker.places.sequenceOf(row) ?: 0L, coveredThrough(ref, covered))
        val expiresAt = (worker.clock.millis() + ParkWrites.AWAIT_TTL_MS)
            .takeIf { worker.subscription.parkedByReceipts(worker.source) }
        val ended = entries.skipTo(row.tokenInPartition, expiresAt) { read ->
            skipRangeOf(ref, read, from, sequence, covered)
        }
        return when (ended) {
            is Parking.Changed -> Done(ended.after?.skipped, ended.before)
            // Gone since the row was read, as by the write of an earlier skip that lands only now.
            Parking.Absent -> skippedBefore(ref, parkingId)
            is Parking.Refused -> null
        }
    }

    /**
     * The highest log sequence in this partition of [covered], the later versions whose rejections this parking
     * absorbed: skipping the parking discards them too, so the skipped range must reach them.
     */
    private suspend fun coveredThrough(ref: AggregateRef, covered: Set<Int>): Long {
        if (covered.isEmpty() || worker.source.topic != null) return 0L
        for (version in covered.sortedDescending()) {
            val sequence = worker.source.positionOf(ref, version)
                ?.takeIf { it.partition == worker.partition }
                ?.sequence
            if (sequence != null) return sequence
        }
        return 0L
    }

    /** The range [ref]'s skip discards as [read] stands: what it is parked at, what it covered, and what was held back behind it. */
    private fun skipRangeOf(
        ref: AggregateRef,
        read: ParkedAggregate,
        from: Long,
        sequence: Long,
        covered: Set<Int>,
    ): SkippedRange {
        // An owner before, late past its lease, may move the parking on as its retry goes, past what is read here.
        check(worker.source.ordinalOf(read) == from) { "The parking of $ref moved as it was skipped: try again." }
        check(read.awaited?.coveredVersions.orEmpty().all { it in covered }) {
            "The covered versions of $ref changed as it was skipped: try again."
        }
        // Sequences of another partition or incarnation would name other entries here.
        val told = read.heldThrough?.takeIf {
            read.partition == worker.partition && !worker.source.ofAnotherIncarnation(read)
        } ?: 0L
        return SkippedRange.of(from, maxOf(sequence, told, synchronized(worker) { worker.parking.heldThrough(ref) }))
    }

    /**
     * The ledger parks [ref] no more, though it may be held back here: done when a skip took that parking off, whose
     * answer was lost. One resolved otherwise behind this worker is not skipped: what it held back is replayed
     * (#10760).
     */
    private suspend fun skippedBefore(ref: AggregateRef, parkingId: String?): Done? {
        val held = synchronized(worker) { worker.parking.parkingOf(ref) }?.entry ?: return null
        if (parkingId != null && held.parkingId != parkingId) return null
        return worker.places.skipOf(held)?.takeIf { it.rest == null }?.let { Done(it.range, null) }
    }

    /**
     * Called under the monitor: the skip of [ref] came to [done], null when its parking stands. What it did not discard
     * of the entries held back goes to the lane. Returns what [AggregateLanes.dispatch] takes.
     */
    private fun settleLocked(ref: AggregateRef, done: Done?): Any? {
        worker.parking.skipped(ref, done != null, done?.removed)
        if (done == null) return null
        worker.parking.discard(ref, done.range)
        return worker.heldEntries.releaseLocked(ref, done.range?.through)
    }

    /** A parking ended by a skip: the [range] it discarded, if any, and the entry [removed], as the ledger held it. */
    private class Done(val range: SkippedRange?, val removed: ParkedAggregate?)
}
