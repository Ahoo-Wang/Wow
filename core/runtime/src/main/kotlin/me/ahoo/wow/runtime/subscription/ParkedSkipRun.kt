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
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.ledger.ParkingToken
import me.ahoo.wow.spi.ledger.token

/**
 * The skips of parked aggregates in their lanes for a [SubscriptionWorker] of [subscription] in [partition]
 * ([LaneItem.Skip]), on the worker's [parking] under its monitor, [lock].
 */
internal class ParkedSkipRun(
    private val subscription: Subscription,
    private val ledger: FailureLedger,
    private val partition: Int,
    private val parking: ParkStates,
    private val lock: Any,
    /** The sequence of the last entry the worker took, read under [lock]. */
    private val taken: () -> Long,
) {
    /**
     * Resolves [ref]'s ledger entry without handling what was skipped, and settles its state before [item] answers.
     *
     * A skip that names its parking ([LaneItem.Skip.parkingId]) resolves only that one (#7412). An entry parked anew
     * since it was named, by a retry that failed again or by a failure after a retry resolved it, the entry this lane
     * ran before the skip among them, stays parked: the skip answers false, and its caller's ledger write of the
     * request finds the entry stale.
     *
     * A resolve that threw may have been applied (#10877), and reading the entry back does not tell: its removal may be
     * seen only later. The skip fails and the aggregate stays parked, the skip remembered ([ParkStates.skipped]): whoever
     * finds the entry gone, a second skip here among them, takes it for skipped and replays nothing.
     */
    @Suppress("TooGenericExceptionCaught") // The failure goes to the caller of skip; the aggregate stays parked.
    internal suspend fun runSkip(ref: AggregateRef, item: LaneItem.Skip) {
        var resolved = false
        var removed: ParkedAggregate? = null
        var unanswered = false
        val outcome = try {
            val entries = ParkedAggregates(ledger)
            val token = item.parkingId?.let { ParkingToken(subscription.id, ref, it, partition = partition) }
                ?: ledger.parked(subscription.id, ref)?.token?.inPartition(partition)
            val result = if (token != null) entries.resolve(token) else Parking.Absent
            removed = result.removedOrNull
            // In this partition and of the named parking (#8949): an entry re-homed or parked anew stays parked. So does
            // one found gone, resolved behind this worker: what it held back is not discarded, but replayed (#10760).
            // Unless an earlier skip of it went unanswered (#10877): that one took it off.
            resolved = removed != null ||
                (result is Parking.Absent && synchronized(lock) { parking.parkingOf(ref) }?.skippedThrough != null)
            Result.success(resolved)
        } catch (failure: Exception) {
            unanswered = true
            Result.failure(failure)
        } finally {
            // Settled before the skip answers: an entry taken once it has is handled, never held back as a parked one.
            synchronized(lock) { parking.skipped(ref, resolved, removed, if (unanswered) taken() else null) }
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
}
