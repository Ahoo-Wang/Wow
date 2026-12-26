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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.runtime.health.launchWorker

/**
 * The entries a [worker] holds back behind a parking ([ParkStates.holds]), each until the ledger was told of it
 * ([ParkWrites.holds]): only then it completes and the checkpoint may pass it, since whoever takes the parking off
 * reads the entry first, or discards it as an operator asked. The worker's memory alone would not do: a retry of an
 * owner before, late past its lease, resolves the parking behind it, and a stop, a crash or a hand-off forgets what it
 * held (#10760). When the ledger parks the aggregate no more, the worker parks it there again
 * ([WorkerParkCoordinator.putBack]), or, where that parking could only be skipped, or a skip took it (#10877), handles
 * the entry as it comes, unless the skip discarded it ([releaseLocked]). An entry waits here for the ledger alone,
 * never for a retry to handle it, which would stop the partition's other aggregates as long (#9782). A stop leaves what
 * waits incomplete, for the partition's next owner.
 *
 * It costs the ledger one write per aggregate at a time, the entries held back meanwhile sharing the next, and nothing
 * for an aggregate that is not parked. While the ledger does not answer, the checkpoint waits.
 */
internal class HeldEntries(private val worker: SubscriptionWorker) {
    /** What waits, per aggregate, in the order held. Guarded by the worker's monitor. */
    private val waiting = HashMap<AggregateRef, ArrayList<LaneItem.Live>>()

    private val loop = "entries held back by ${worker.subscription.name} in partition ${worker.partition}"

    /** Called under the monitor: [item] is held back. It completes once the ledger was told, on a coroutine of its own. */
    fun addLocked(item: LaneItem.Live) {
        val ref = item.entry.stream.ref
        worker.parking.heldAt(ref, item.slot.sequence)
        waiting[ref]?.let {
            it += item
            return
        }
        val entries = arrayListOf(item)
        waiting[ref] = entries
        worker.lanes.launchWorker(loop) { tell(ref, entries) }
    }

    /** Called under the monitor: a retry that goes on handled [ref]'s entries through [ordinal]: they wait no more. */
    fun handledLocked(ref: AggregateRef, ordinal: Long) {
        waiting[ref]?.forEach { if (worker.source.ordinalOf(it.entry) <= ordinal) completeLocked(it) }
    }

    /**
     * Called under the monitor, as it stops holding [ref] back though nothing handled what waits: it goes to the
     * aggregate's lane, in the partition's order with what is queued there. What a skip discarded, taken through the
     * sequence [skipped], completes instead (null for none). Returns what [AggregateLanes.dispatch] takes.
     */
    fun releaseLocked(ref: AggregateRef, skipped: Long?): Any? {
        val waited = waiting.remove(ref).orEmpty()
        if (worker.abandoned) return null
        skipped?.let { through -> waited.forEach { if (it.slot.sequence <= through) completeLocked(it) } }
        // Only the first opens the lane, if it has none.
        return waited.filterNot { it.slot.done }.sortedBy { it.slot.sequence }.mapNotNull {
            queueLocked(ref, LaneItem.Live(it.entry, it.slot, it.gap))
        }.firstOrNull()
    }

    /** Called under the monitor: queues [item] in [ref]'s lane before the first live entry that comes after it. */
    private fun queueLocked(ref: AggregateRef, item: LaneItem.Live): Any? {
        val queued = worker.queued.itemsLocked(ref) ?: return worker.enqueueLocked(ref, item, first = false)
        val later = queued.indexOfFirst { it is LaneItem.Live && it.slot.sequence > item.slot.sequence }
        queued.add(if (later < 0) queued.size else later, item)
        worker.holds.queued(ref)
        return null
    }

    /** Tells the ledger of [entries], what waits for [ref], and completes them. Returns whether others wait by then. */
    private suspend fun tell(ref: AggregateRef, entries: ArrayList<LaneItem.Live>): Boolean {
        val parking = worker.parking
        // Before the ledger is told: an entry held back later may have come after a retry's last read, and what the
        // ledger answers is about the parking held by now, not about one that lands after it.
        val count: Int
        val through: Long
        val tracked: Boolean
        val holder: ParkStates.Held?
        synchronized(worker) {
            count = entries.size
            through = entries.maxOfOrNull { it.slot.sequence } ?: 0L
            tracked = parking.tracks(ref)
            holder = parking.holderOf(ref)
        }
        // Not parked here any more: its own retry handled what waits.
        val done = !tracked || worker.writes.holds(ref, through) ||
            holder?.let { worker.parkCoordinator.putBack(it) } != null
        val waits = synchronized(worker) {
            val released = waiting[ref] !== entries
            if (done && !released) {
                if (tracked) parking.heldAt(ref, through, told = true)
                entries.subList(0, count).apply { forEach(::completeLocked) }.clear()
                if (entries.isEmpty()) waiting -= ref
            }
            !released && entries.isNotEmpty()
        }
        // A retry or a skip of the worker's own starts or ends, or another writer parked the aggregate: told again.
        if (waits && !done) delay(worker.options.readRetry.backoff(1))
        return waits
    }

    private fun completeLocked(item: LaneItem.Live) {
        if (!item.slot.done) worker.completeLocked(item.slot)
    }
}
