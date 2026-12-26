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

import kotlinx.coroutines.flow.firstOrNull
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.SkippedRange

/**
 * Where the parkings of [worker]'s partition lie in its source, so what is done from one waits until the worker read up
 * to it ([hasReadTo]), and what a skip that took one off left in the ledger ([skipOf]).
 */
internal class ParkedPlaces(private val worker: SubscriptionWorker) {
    /** Of the log, the sequence found for the version each aggregate is parked from: it never changes. */
    private val known = if (worker.source.topic == null) recentlySeen<Pair<Int, Long>>() else null

    /**
     * The sequence of the entry [parked] is parked from ([EntrySource.sequenceOf]); null when the source holds none, or
     * it lies in a partition its key left or in another incarnation of the topic, where it names none of this worker's.
     */
    suspend fun sequenceOf(parked: ParkedAggregate): Long? {
        if (parked.partition != worker.partition || worker.source.ofAnotherIncarnation(parked)) return null
        val from = parked.fromVersion
        synchronized(worker) { known?.get(parked.ref) }?.takeIf { it.first == from }?.let { return it.second }
        val sequence = worker.source.sequenceOf(parked, worker.cursor) ?: return null
        synchronized(worker) { known?.put(parked.ref, from to sequence) }
        return sequence
    }

    /**
     * Whether everything of [parked]'s aggregate before the entry it is parked from was taken by the worker: it read
     * the source up to that entry, or the source holds none ([sequenceOf]). A skip waits for it, also of a parking that
     * can only be skipped: what the parking holds back is known here only once it is read.
     */
    suspend fun hasReadTo(parked: ParkedAggregate): Boolean {
        val sequence = sequenceOf(parked) ?: return true
        return worker.cursor >= sequence
    }

    /**
     * The skip that took [parked] off the ledger, which parks its aggregate no more, or null when none did: a retry or
     * a deletion by hand took it, or it still stands. A skip says so by what it leaves in the ledger, a range that
     * covers the entry it was asked of: its own answer may be lost (#10877), and it may have been another owner's, late
     * past its lease. A range that does not cover it was skipped before, and outlived this parking's retry.
     *
     * Another owner's skip discarded what that owner held back. What this worker held back past it, and told the ledger
     * of, completed here and was discarded by nobody: [Skipped.rest] then parks the aggregate from the first of it.
     */
    suspend fun skipOf(parked: ParkedAggregate): Skipped? {
        val row = worker.ledger.row(worker.subscription.id, parked.ref) ?: return null
        val range = row.skipped
        if (range == null || row.parked || row.partition != worker.partition) return null
        if (worker.source.ofAnotherIncarnation(row)) return null
        if (!range.covers(worker.source.ordinalOf(parked), sequenceOf(parked) ?: 0L)) return null
        val told = synchronized(worker) { worker.parking.toldThrough(parked.ref) }
        val rest = if (told > range.through && !parked.skipOnly) restOf(parked, range) else null
        return Skipped(range, rest)
    }

    /**
     * [parked] moved to the first entry after it that [range] does not cover; null when there is none. Where the source
     * does not hold them any more it is [parked] itself, whose retry then says so ([ParkWrites.unrecoverable]).
     */
    private suspend fun restOf(parked: ParkedAggregate, range: SkippedRange): ParkedAggregate? {
        val source = worker.source
        val first = try {
            source.retryEntries(parked).firstOrNull { !range.covers(source.ordinalOf(it), it.position.sequence) }
        } catch (_: UnrecoverableException) {
            return parked
        }
        return first?.let {
            parked.copyWith(fromVersion = it.stream.version, fromPosition = source.sourcePosition(it))
        }
    }

    /** A skip that took a parking off: the [range] it discarded, and the parking of the [rest] it did not, if any. */
    class Skipped(val range: SkippedRange, val rest: ParkedAggregate?)
}
