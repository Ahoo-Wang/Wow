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
 * between the read and the park, which would then hold the aggregate's next entry back by a parking the ledger no
 * longer holds, and put it back ([WorkerParkCoordinator.putBack]): what the skip discarded would be handled after all,
 * and what the retry handled again (#9781). A read takes a mark first ([begin]); a worker records each parking it
 * resolves while one is open ([resolved]), under its monitor; and a park from the read is dropped, under the same
 * monitor, when that parking was resolved after the read's mark ([resolvedSince]): a parking written after the one
 * resolved is applied. The marks are dropped once no read is open: while reads overlap they are kept, one for each
 * resolution made meanwhile.
 *
 * Only this runtime's own workers' resolutions are marked: one by another node, or by a writer of the ledger alone,
 * is not fenced here. Its park is put back so, and replayed ([SubscriptionWorker.replayResolvedElsewhere]).
 *
 * Thread-safe; its lock is taken under a worker's monitor and takes nothing else.
 */
internal class ResolutionMarks {
    private var open = 0
    private var sequence = 0L
    private val marks = HashMap<Pair<SubscriptionId, AggregateRef>, MutableList<Resolution>>()

    /** A resolution recorded at [sequence], of [parking]: null when the worker did not know which parking it was. */
    private class Resolution(val sequence: Long, val parking: ParkedAggregate?)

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
     * [subscription]'s worker resolved [ref]'s [parking] here, as the ledger held it; null when the worker does not know
     * which parking the ledger held (it found none), which fences every parking of [ref].
     */
    @Synchronized
    fun resolved(subscription: SubscriptionId, ref: AggregateRef, parking: ParkedAggregate? = null) {
        if (open == 0) return
        marks.getOrPut(subscription to ref) { ArrayList(1) } += Resolution(++sequence, parking)
    }

    /**
     * Whether [entry], read under [mark], is a parking its subscription's worker resolved after the read began: a
     * resolution recorded since [mark] of an unknown parking, or of [entry] itself as the retry it ran left it. That is
     * the parking of [entry]'s failure time, at [entry]'s position or a later one (a retry moves its parking's position
     * past an unrecorded entry, #7816). Parkings are told apart by identity, never by the order of their failure times,
     * which are the wall clocks of the nodes that parked: a parking written after the resolution is applied, whatever
     * its clock says, unless it failed in the same millisecond at a position not after the one resolved.
     */
    @Synchronized
    fun resolvedSince(entry: ParkedAggregate, mark: Long): Boolean =
        marks[entry.subscription to entry.ref].orEmpty().any { it.sequence > mark && it.fences(entry) }

    private fun Resolution.fences(entry: ParkedAggregate): Boolean {
        val resolved = parking ?: return true
        return resolved.failedAt == entry.failedAt && entry.fromVersion <= resolved.fromVersion &&
            (entry.fromPosition ?: Long.MIN_VALUE) <= (resolved.fromPosition ?: Long.MIN_VALUE)
    }

    /** [resolved] for [subscription]'s worker, as [ParkStates] tells it. */
    fun of(subscription: SubscriptionId): (AggregateRef, ParkedAggregate?) -> Unit =
        { ref, parking -> resolved(subscription, ref, parking) }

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
