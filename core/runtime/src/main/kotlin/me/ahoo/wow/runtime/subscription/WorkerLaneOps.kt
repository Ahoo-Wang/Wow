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

import me.ahoo.wow.kernel.AttemptSlot
import me.ahoo.wow.runtime.subscription.AggregateLanes.Lane
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.subscription.CheckpointGroup
import kotlin.time.Duration

/**
 * [SubscriptionWorker]'s side of [LaneRuns]: its monitor sections, batch popping, single-entry handling, and parking.
 * Every monitor section synchronizes on `worker`.
 */
internal class WorkerLaneOps(private val worker: SubscriptionWorker) : LaneOps<LaneItem.Live, Lane<LaneItem>> {
    /** Populates [item]'s skip/park flags under the monitor when it was not pre-populated by [onPopLocked]. */
    private fun ensureSkipState(item: LaneItem.Live) {
        if (item.prePopped) return
        synchronized(worker) {
            val skipped = worker.skippedInLaneLocked(item.entry)
            item.skipped = skipped
            item.parked = if (skipped) worker.parkedInLaneLocked(item.entry) else false
            item.prePopped = true
        }
    }

    /** Handles [item]: the sequence its lane waits to see stored when it ended unrecorded, else null. */
    suspend fun runLive(item: LaneItem.Live, lane: AttemptSlot, priorSpent: Duration = Duration.ZERO): Long? {
        val entry = item.entry
        ensureSkipState(item)
        val skipped = item.skipped
        val parked = item.parked
        // A run that did not finish it started its observation, which its handling goes on in; a skipped entry,
        // not handled, ends it as skipped before it completes (ObservedOutcome.SKIPPED).
        val held = item.observation?.also { item.observation = null }
        val handled = when {
            skipped -> Result.success(HandledEntry.NOTHING).also { held?.skipped() }
            // Parked at once, at the version missing: a retry of the entry in place cannot bring the record about.
            item.gap != null -> Result.failure(VersionGapException(item.gap))
            else -> worker.handling.handle(
                entry,
                lane,
                held ?: worker.handling.observation(entry),
                initialSpent = priorSpent,
            )
        }
        handled.exceptionOrNull()?.let { worker.park(entry, it, item.gap ?: entry.stream.version) }
        synchronized(worker) {
            if (!skipped && handled.isSuccess) {
                worker.rememberLocked(entry)
            }
            endLocked(item, parked)
        }
        if (!item.copy) {
            worker.hops.signal(entry, handled, parked)
        }
        return item.slot.sequence.takeIf { !skipped && handled.getOrNull()?.unrecorded == true }
    }

    /** Called under `worker`'s monitor: [item] is done with, or held back behind a parking ([HeldEntries]). */
    private fun endLocked(item: LaneItem.Live, held: Boolean) {
        if (held) worker.heldEntries.addLocked(item) else worker.completeLocked(item.slot)
    }

    /** Called under `worker`'s monitor immediately after [AggregateLanes] pops [item] from [lane]. */
    fun onPopLocked(lane: Lane<LaneItem>, item: LaneItem) {
        if (item !is LaneItem.Live) return
        if (!worker.hasRuns) {
            val skipped = worker.skippedInLaneLocked(item.entry)
            item.skipped = skipped
            item.parked = if (skipped) worker.parkedInLaneLocked(item.entry) else false
            item.prePopped = true
        } else if (worker.subscription.coalesces && item.gap == null) {
            val next = lane.items.firstOrNull() as? LaneItem.Live
            if (next == null || next.gap != null) {
                val skipped = worker.skippedInLaneLocked(item.entry)
                item.skipped = skipped
                item.parked = if (skipped) worker.parkedInLaneLocked(item.entry) else false
                item.coalescedBatch = null
                item.prePopped = true
            } else {
                item.coalescedBatch = takeBatchLocked(item, lane, Int.MAX_VALUE)
                item.prePopped = true
            }
        }
    }

    /** Called under `worker`'s monitor: takes [first] and up to [max] live non-gap items queued behind it in [lane]. */
    private fun takeBatchLocked(
        first: LaneItem.Live,
        lane: Lane<LaneItem>,
        max: Int,
    ): List<Taken<LaneItem.Live>> {
        val items = arrayListOf(first)
        // A gap ends the batch: it parks alone ([LaneRuns.live]).
        while (items.size < max && (lane.items.firstOrNull() as? LaneItem.Live)?.let { it.gap == null } == true) {
            items += lane.items.removeFirst() as LaneItem.Live
        }
        // In version order, as skippedInLaneLocked expects.
        return items.map {
            val skipped = worker.skippedInLaneLocked(it.entry)
            Taken(it, it.entry, skipped, if (skipped) worker.parkedInLaneLocked(it.entry) else false)
        }
    }

    override fun take(first: LaneItem.Live, lane: Lane<LaneItem>, max: Int): List<Taken<LaneItem.Live>> {
        val preTaken = first.coalescedBatch
        if (preTaken != null) {
            first.coalescedBatch = null
            return preTaken
        }
        return synchronized(worker) { takeBatchLocked(first, lane, max) }
    }

    override fun settle(
        done: List<Taken<LaneItem.Live>>,
        handled: Boolean,
        lane: Lane<LaneItem>,
        rest: List<Taken<LaneItem.Live>>,
    ): Boolean = synchronized(worker) {
        for (taken in done) {
            when {
                taken.skipped -> Unit
                handled -> worker.rememberLocked(taken.entry)
                // They completed behind the parking of the first of them: a skip of it discards them all (#10763).
                else -> worker.parking.heldAt(lane.ref, taken.item.slot.sequence, told = true)
            }
        }
        for (taken in done) {
            endLocked(taken.item, taken.skipped && taken.parked)
        }
        // Abandoned, the worker forgot its lanes: the rest would wait in one no stop reaches ([SubscriptionWorker.abandon]).
        if (!worker.abandoned && rest.isNotEmpty()) {
            // Actions go first in a lane and live entries last, so the first live entry ends the actions.
            val behindActions = lane.items.indexOfFirst { it is LaneItem.Live }.takeIf { it >= 0 } ?: lane.items.size
            lane.items.addAll(behindActions, rest.map { it.item })
        }
        !worker.abandoned
    }

    override suspend fun handleAlone(item: LaneItem.Live, lane: Lane<LaneItem>, priorSpent: Duration) =
        runLive(item, lane, priorSpent).let { }

    override fun isGap(item: LaneItem.Live): Boolean = item.gap != null

    override suspend fun park(entry: SourcedEntry, failure: Throwable, through: Long) {
        worker.parkCoordinator.park(entry, failure, through = through)
    }

    override fun held(item: LaneItem.Live): Observation? = item.observation?.also { item.observation = null }

    override fun hold(item: LaneItem.Live, observation: Observation) {
        item.observation = observation
    }
}

/**
 * An entry in [partition] of [group] arrived at [sequence] with broker leader epoch [epoch], below the epoch
 * [expected] already persisted or observed for [subscription]. A partition's leader epochs never decrease along its
 * offsets, so the topic was recreated or truncated across a leader change.
 */
internal class LeaderEpochRegressionException(
    val group: CheckpointGroup,
    val subscription: String,
    val partition: Int,
    val sequence: Long,
    val epoch: Int,
    val expected: Int,
) : IllegalStateException(
    "Subscription $subscription of group ${group.display} partition $partition received sequence $sequence at leader " +
        "epoch $epoch, below expected epoch $expected: the topic was recreated or truncated across a leader change.",
)
