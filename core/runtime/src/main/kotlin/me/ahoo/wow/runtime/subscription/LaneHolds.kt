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

import kotlinx.coroutines.Deferred
import me.ahoo.wow.api.aggregate.AggregateRef

/**
 * The lanes of a [SubscriptionWorker] that wait, after an entry its handler ended with nothing recorded
 * ([HandledEntry.unrecorded]: a command the intake rejected, or that changed nothing, #7803), until the checkpoint
 * stored ([saves]) is at or past that entry, before they take their aggregate's next entry. A handling of the
 * partition again from the checkpoint, by this node after a restart or by the partition's next owner, then never meets
 * the entry behind a later one of its aggregate. It orders this partition's entries alone: a commit of the aggregate
 * that does not come through them (for the intake, one that is not on its command topic) is not held.
 *
 * - The entry is complete, so the watermark passes it as soon as the entries before it are. One of them may hold the
 *   watermark for long (a retry with backoff, a scheduled command waiting to be due, a partition paused), and the lane
 *   waits as long; never one of the same lane, whose earlier entries are complete, nor one queued behind another such
 *   wait, which lies past the entry that wait is for: the lowest entry waited for waits only for entries below it.
 * - A save of the checkpoint that fails (its store down) leaves the lane waiting, until one succeeds.
 * - A lane with an entry queued asks the runtime to save at once ([saveSoon]) rather than at its next tick, as soon
 *   as the watermark has passed the entry it waits for ([queued], [moved]): the next command of an aggregate just
 *   rejected waits one save, not an interval. A lane with nothing queued asks for nothing, and waits for the tick.
 * - The wait is no handling: a stop does not wait for it, and its lane's cancellation ends it; the entries queued
 *   behind it were abandoned with the lane, and are handled by the next owner after the checkpoint the stop saved.
 */
internal class LaneHolds(
    private val saves: CheckpointSaves,
    /** The worker's monitor, which guards its lanes. */
    private val monitor: Any,
    /** The worker's watermark now. */
    private val watermark: () -> Long,
    /** Asks the runtime to save the checkpoints now. */
    private val saveSoon: () -> Unit,
) {
    /** The aggregates whose lane waits, with the sequence each waits to see stored. Guarded by [monitor]. */
    private val holding = HashMap<AggregateRef, Long>()

    /** The aggregates of [holding] whose lane has an entry queued. Guarded by [monitor]. */
    private val waiting = HashSet<AggregateRef>()

    /** Called under [monitor]: an item was queued in [ref]'s lane, which asks for the save it waits for. */
    fun queued(ref: AggregateRef) {
        if (holding.isEmpty()) return
        val sequence = holding[ref] ?: return
        waiting += ref
        if (sequence <= watermark()) saveSoon()
    }

    /** Called under [monitor] as an entry completes: the watermark may now be past what a waiting lane waits for. */
    fun moved() {
        if (waiting.isEmpty()) return
        val at = watermark()
        if (waiting.any { holding.getValue(it) <= at }) saveSoon()
    }

    /**
     * Holds [ref]'s lane until the checkpoint stored is at or past [sequence]. [queued], called under [monitor], says
     * whether the lane has an entry queued, null when the worker stopped: nothing is held then.
     */
    suspend fun hold(ref: AggregateRef, sequence: Long, queued: () -> Boolean?) {
        synchronized(monitor) {
            val any = queued() ?: return
            holding[ref] = sequence
            if (any) queued(ref)
        }
        try {
            saves.awaitStored(sequence)
        } finally {
            synchronized(monitor) {
                holding -= ref
                waiting -= ref
            }
        }
    }

    /**
     * Holds [ref]'s lane while an active retry waits to see [sequence] stored before running the next entry (#8967):
     * asks for a save once the watermark reaches [sequence], and returns false when [stop] or [wake] completes first
     * so a stopping worker does not wait for the checkpoint store and an earlier live entry can run first.
     */
    suspend fun holdWhileRunning(
        ref: AggregateRef,
        sequence: Long,
        stop: Deferred<Unit>,
        wake: Deferred<Unit>? = null,
    ): Boolean {
        synchronized(monitor) {
            if (stop.isCompleted || wake?.isCompleted == true) return false
            holding[ref] = sequence
            waiting += ref
            if (sequence <= watermark()) saveSoon()
        }
        return try {
            saves.awaitStored(sequence, stop, wake)
        } finally {
            synchronized(monitor) {
                holding -= ref
                waiting -= ref
            }
        }
    }
}
