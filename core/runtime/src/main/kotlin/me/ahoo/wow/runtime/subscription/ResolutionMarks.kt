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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId

/**
 * Which parkings the workers of one [SubscriptionRuntime] resolved while a ledger read was open whose entries may park
 * an aggregate in a worker's memory ([SubscriptionWorker.parkedExternally]): the due scan's ([ParkedRetries.scan]),
 * a peer's notice's ([SubscriptionRuntime.parkedExternally]), an adoption's ([FormerMembers]) and the deriving park's
 * ([SubscriptionRuntime.parkedStanding]).
 *
 * Such a read says nothing of what a worker resolved after it: an operator's skip or retry may resolve the entry
 * between the read and the park, which would then hold the aggregate's later entries back by a parking the ledger no
 * longer holds, and complete them unhandled, the checkpoint moving past them (#9781). A read takes a mark first
 * ([begin]); a worker records each parking it resolves while one is open ([resolved]), under its monitor; and a park
 * from the read is dropped, under the same monitor, when its parking, or a later one, was resolved after the read's
 * mark ([resolvedSince]): a parking written after the one resolved is applied. The marks are dropped once no read is
 * open: while reads overlap they are kept, one for each aggregate resolved meanwhile.
 *
 * Only this runtime's own workers' resolutions are marked: one by another node, or by a writer of the ledger alone,
 * is not fenced here. Its park is held by the ledger entry it no longer has, and the due scan replays it
 * ([SubscriptionWorker.replayResolvedElsewhere]).
 *
 * Thread-safe; its lock is taken under a worker's monitor and takes nothing else.
 */
internal class ResolutionMarks {
    private var open = 0
    private var sequence = 0L
    private val marks = HashMap<Pair<SubscriptionId, AggregateRef>, Mark>()

    /** The last resolution of an aggregate: its [sequence], and the latest failure time resolved, null for unknown. */
    private class Mark(val sequence: Long, val failedAt: Long?)

    /** Opens a read: the mark a park from it is compared with ([resolvedSince]). End it with [end]. */
    @Synchronized
    fun begin(): Long {
        open++
        return sequence
    }

    /** Ends a read [begin] opened. */
    @Synchronized
    fun end() {
        open--
        if (open == 0) marks.clear()
    }

    /**
     * [subscription]'s worker resolved [ref]'s parking here, the one that failed at [failedAt]; null when the worker
     * does not know which parking the ledger held (it found none), which fences every parking of [ref].
     */
    @Synchronized
    fun resolved(subscription: SubscriptionId, ref: AggregateRef, failedAt: Long? = null) {
        if (open == 0) return
        val before = marks[subscription to ref]
        val latest = if (before == null) failedAt else failedAt?.let { at -> before.failedAt?.let { maxOf(it, at) } }
        marks[subscription to ref] = Mark(++sequence, latest)
    }

    /**
     * Whether [entry], read under [mark], is a parking [entry]'s subscription's worker resolved after the read began: a
     * resolution recorded since [mark] of that parking or a later one. A parking that failed after the one resolved
     * was written after it, and is not fenced.
     */
    @Synchronized
    fun resolvedSince(entry: ParkedAggregate, mark: Long): Boolean {
        val resolved = marks[entry.subscription to entry.ref] ?: return false
        return resolved.sequence > mark && (resolved.failedAt ?: Long.MAX_VALUE) >= entry.failedAt
    }

    /** [resolved] for [subscription]'s worker, as [ParkStates] tells it. */
    fun of(subscription: SubscriptionId): (AggregateRef, Long?) -> Unit = { ref, at -> resolved(subscription, ref, at) }

    /** Runs [read] with a mark taken before it ([begin]), ending it after. */
    inline fun <T> reading(read: (mark: Long) -> T): T {
        val mark = begin()
        try {
            return read(mark)
        } finally {
            end()
        }
    }
}
