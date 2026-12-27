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

package me.ahoo.wow.runtime.access

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.LogPosition

/** The positions the subscription of every target of a type has checkpointed past: [through] each partition's sequence. */
internal class PassedPositions(private val through: Map<Int, Long>) {
    fun holds(at: LogPosition): Boolean = at.sequence <= (through[at.partition] ?: 0L)
}

/**
 * The one rule every stamp of a history follows ([AccessWalking]): it raises a stream of the log to a claim epoch only
 * once every target's own subscription checkpointed past that stream.
 *
 * A target is written by its subscription, a Sink's, which may have read a stream with its former attributes and not
 * have written it yet: a stamp of the target made meanwhile misses that stream, which lands there with what it was read
 * with. Were the log raised all the same, its epoch would tell the entry caught up on, and nothing would stamp the target
 * again. So a stamp ends at the last stream that is passed ([reach]); each stream after it keeps its earlier epoch, which
 * has `wow.access` catch up on it at its own entry. A stream committed at the claim's epoch needs no stamp and holds
 * none back.
 *
 * What a target is owed is kept by something that outlives the node until it is stamped:
 *
 * - A catch-up, a retry and an operator's retry stamp the targets first ([stampTargets]) and the log last: the entry or
 *   the parking stands until both are stamped.
 * - A walk stamps the log first and the targets a page at a time, before it records the page: its stored cursor stands.
 * - `wow.access` stamps what a commit changed over the streams before it, in the log alone ([AccessStamping]). It caught
 *   up on each of those past the walk's heads at its own entry; one the heads reach may not be passed yet, and then the
 *   walk, open until every target passed its heads, still stamps the targets.
 *
 * A node that ends at any point leaves it to the next, which stamps the targets again, to the same effect.
 */
internal class AccessRestamps(
    private val targets: AccessWalkTargets,
    /** Where each type's log group keeps its subscriptions' checkpoints; none: nothing tells where a writer is. */
    private val progressOf: (AggregateType) -> LogProgress?,
) {
    /** Whether a stamp of [type] waits for the subscription of a target. */
    fun waitsFor(type: AggregateType): Boolean =
        progressOf(type) != null && targets.of(type).any { it.subscription != null }

    /**
     * What every target of [ref]'s type that a subscription writes holds by now, as their saved checkpoints tell; null
     * when there is none to wait for. With [entry], the log entry caught up on, each has to have passed it: a
     * [TargetCatchUpPendingException] names the first that did not.
     */
    suspend fun passed(ref: AggregateRef, entry: LogPosition? = null): PassedPositions? {
        val writers = targets.of(ref.type).mapNotNull { it.subscription }.distinct()
        if (writers.isEmpty()) return null
        val progress = progressOf(ref.type) ?: return null
        val saved = writers.map { subscription ->
            val through = progress.checkpoints.list(progress.checkpointGroup, subscription)
                .associate { it.partition to it.position }
            if (entry != null && (through[entry.partition] ?: 0L) < entry.sequence) {
                throw TargetCatchUpPendingException(ref, subscription, entry)
            }
            through
        }
        val partitions = saved.flatMap { it.keys }.toSet()
        return PassedPositions(partitions.associateWith { partition -> saved.minOf { it[partition] ?: 0L } })
    }

    /**
     * The last version of [ref] a stamp may raise in the log: [head], its last one, when its streams up to
     * [lastUnstamped], the last that is not of the stamp's epoch yet, are all [passed]; else the last one before it that
     * is, 0 for none. An aggregate's later stream is at a later position, so the positions are searched by halves. One
     * that is not found counts as not passed.
     */
    suspend fun reach(
        claimed: ClaimedLog,
        ref: AggregateRef,
        head: Int,
        lastUnstamped: Int,
        passed: PassedPositions?,
    ): Int {
        val known = passed?.takeIf { lastUnstamped > 0 } ?: return head
        suspend fun isPassed(version: Int): Boolean = claimed.positionOf(ref, version)?.let { known.holds(it) } == true
        if (isPassed(lastUnstamped)) return head
        var last = 0
        var beyond = lastUnstamped
        while (beyond - last > 1) {
            val middle = (last + beyond) / 2
            if (isPassed(middle)) last = middle else beyond = middle
        }
        return last
    }

    /** Writes [stamp] to each target of its type, before the log takes it. */
    suspend fun stampTargets(stamp: AccessStamp) {
        targets.of(stamp.ref.type).forEach { targets.stamp(it, stamp) }
    }
}
