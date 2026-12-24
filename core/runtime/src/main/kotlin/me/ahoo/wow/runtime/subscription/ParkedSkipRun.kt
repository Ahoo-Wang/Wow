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
) {
    /**
     * Resolves [ref]'s ledger entry without handling what was skipped, and settles its state before [item] answers.
     *
     * A skip that names its parking ([LaneItem.Skip.failedAt]) resolves only that one (#7412). An entry parked at
     * another time since it was named, by a retry that failed again or by a failure after a retry resolved it, the
     * entry this lane ran before the skip among them, stays parked: the skip answers false, and its caller's ledger
     * write of the request finds the entry stale.
     */
    @Suppress("TooGenericExceptionCaught") // The failure goes to the caller of skip; the aggregate stays parked.
    internal suspend fun runSkip(ref: AggregateRef, item: LaneItem.Skip) {
        var resolved = false
        var removed: ParkedAggregate? = null
        val outcome = try {
            removed = ledger.resolve(subscription.id, ref, partition, item.failedAt)
            // In this partition and of the named parking (#8949): an entry re-homed or parked anew stays parked. So does
            // one found gone, resolved behind this worker: what it held back is not discarded, but replayed (#10760).
            resolved = removed != null
            Result.success(removed != null)
        } catch (failure: Exception) {
            Result.failure(failure)
        } finally {
            // Settled before the skip answers: an entry taken once it has is handled, never held back as a parked one.
            synchronized(lock) { parking.skipped(ref, resolved, removed) }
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
