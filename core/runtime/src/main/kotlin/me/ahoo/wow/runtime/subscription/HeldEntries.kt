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

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.ahoo.wow.api.aggregate.AggregateRef

/**
 * The entries a [worker] holds back behind a parking ([ParkStates.holds]), each until the ledger was told of it
 * ([ParkWrites.holds]): only then it completes and the checkpoint may pass it, since whoever takes the parking off
 * reads the entry first, or discards it as an operator asked. The worker's memory alone would not do: a retry of an
 * owner before, late past its lease, resolves the parking behind it, and a stop, a crash or a hand-off forgets what it
 * held (#10760). An entry whose parking is gone by then waits for the replay of that parking to handle it
 * ([WorkerParkCoordinator.handledSinceGone]), or, where nothing can be replayed, is handled as it comes
 * ([releaseLocked]). A stop leaves what waits incomplete, for the partition's next owner.
 *
 * It costs the ledger a read and a write per aggregate at a time, the entries held back meanwhile sharing the next, and
 * nothing for an aggregate that is not parked. While the ledger does not answer, the checkpoint waits.
 */
internal class HeldEntries(private val worker: SubscriptionWorker) {
    /** What waits, per aggregate, in the order held. Guarded by the worker's monitor. */
    private val waiting = HashMap<AggregateRef, ArrayList<LaneItem.Live>>()

    /** Called under the monitor: [item] is held back. It completes once the ledger was told, on a coroutine of its own. */
    fun addLocked(item: LaneItem.Live) {
        val ref = item.entry.stream.ref
        waiting[ref]?.let {
            it += item
            return
        }
        val entries = arrayListOf(item)
        waiting[ref] = entries
        worker.lanes.launch { tell(ref, entries) }
    }

    /** Called under the monitor: a retry that goes on handled [ref]'s entries at [ordinals]: they wait no more. */
    fun handledLocked(ref: AggregateRef, ordinals: LongRange) {
        waiting[ref]?.forEach { if (worker.source.ordinalOf(it.entry) in ordinals) completeLocked(it) }
    }

    /**
     * Called under the monitor, as it stops holding [ref] back though nothing handled what waits: it goes to the
     * aggregate's lane, before what came after it. Returns what [AggregateLanes.dispatch] takes.
     */
    fun releaseLocked(ref: AggregateRef): Any? {
        val entries = waiting.remove(ref)?.filterNot { it.slot.done }.orEmpty()
        if (worker.abandoned) return null
        // Only the first opens the lane, if it has none.
        return entries.sortedByDescending { it.slot.sequence }.mapNotNull {
            worker.enqueueLocked(ref, LaneItem.Live(it.entry, it.slot, it.gap), first = true)
        }.firstOrNull()
    }

    /** Tells the ledger of [entries], what waits for [ref], and completes them, until none waits. */
    private suspend fun tell(ref: AggregateRef, entries: ArrayList<LaneItem.Live>) {
        do {
            // Before the ledger is told: an entry held back later may have come after a retry's last read.
            val held = synchronized(worker) { entries.size }
            val done = retryForever(worker.options.readRetry, { "complete what is held back of $ref" }) {
                worker.writes.holds(ref) || worker.parkCoordinator.handledSinceGone(ref)
            }
            if (!done) delay(worker.options.readRetry.backoff(1))
            val waits = synchronized(worker) {
                val released = waiting[ref] !== entries
                if (done && !released) {
                    entries.subList(0, held).apply { forEach(::completeLocked) }.clear()
                    if (entries.isEmpty()) waiting -= ref
                }
                !released && entries.isNotEmpty()
            }
        } while (waits)
    }

    private fun completeLocked(item: LaneItem.Live) {
        if (!item.slot.done) worker.completeLocked(item.slot)
    }
}
