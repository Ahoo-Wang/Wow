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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.subscription.CheckpointGroup
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A subscription's partition whose oldest attempt in flight has run its [stalledAfter] or longer
 * ([SubscriptionOptions.stalledAfterOf]): [subscription] of the group [group] has been handling an entry of [ref] in
 * [partition] for [stalledFor], and the partition's checkpoint waits for it. An attempt that hangs is ended by its
 * timeout, if it has one, and its aggregate parks once its retries are spent; until then, this is what shows it, and an
 * attempt that does not end at all (a handler that swallows its interrupt, a subscription with no timeout). [ref] is
 * for the log alone: an aggregate's id may carry data, so the health and the metrics never show it.
 */
@InternalWowApi
data class StalledPartition(
    val group: CheckpointGroup,
    val subscription: String,
    val partition: Int,
    val stalledFor: Duration,
    val stalledAfter: Duration,
    val ref: AggregateRef,
)

/**
 * The stalled partitions of one [SubscriptionRuntime]'s workers, read from the attempts in flight their lanes record
 * ([AggregateLanes.attempts]): nothing is kept per entry, and each read walks the workers' lanes. [report] logs one
 * line as a partition starts to be stalled and one as it clears, each once, from the runtime's parked scan.
 */
internal class StalledPartitions(
    /** The group its partitions are of, read at each: the runtime's as it is shown ([SubscriptionRuntime.shown]). */
    private val group: () -> CheckpointGroup,
    private val options: SubscriptionOptions,
) {
    /**
     * The workers whose partitions were reported stalled: the ones whose clearing is logged while that worker still
     * runs. Keyed by worker identity so a partition handed over and re-acquired before the next scan forgets its old
     * worker without logging recovery.
     */
    private val reported = ConcurrentHashMap.newKeySet<SubscriptionWorker>()

    /** [worker]'s partition when its oldest attempt has run its stalled-after or longer by [now] ([System.nanoTime]). */
    fun of(worker: SubscriptionWorker, now: Long): StalledPartition? {
        if (worker.abandoned) {
            return null
        }
        val (lane, nanos) = worker.oldestAttempt(now) ?: return null
        val ran = nanos.nanoseconds
        val after = options.stalledAfterOf(worker.subscription.id)
        if (ran < after) {
            return null
        }
        return StalledPartition(group(), worker.subscription.name, worker.partition, ran, after, lane.ref)
    }

    /** The stalled partitions of [workers] at [now]. */
    fun of(workers: Collection<SubscriptionWorker>, now: Long = System.nanoTime()): List<StalledPartition> =
        workers.mapNotNull { of(it, now) }

    /**
     * Logs each partition of [workers] that became stalled since the last report, and each that is no longer; one that
     * left this node (handed over, stopped) is forgotten without a line: it did not recover here.
     */
    fun report(workers: Collection<SubscriptionWorker>, now: Long = System.nanoTime()) {
        val stalled = workers.mapNotNull { worker -> of(worker, now)?.let { worker to it } }
        // Read after [of]: a stop marks a worker abandoned before cancelling its lanes, so a cancellation seen above
        // cannot look like a recovery here.
        val active = workers.filterTo(HashSet()) { !it.abandoned }
        val keys = stalled.mapTo(HashSet()) { it.first }
        stalled.filter { reported.add(it.first) }.forEach { (_, stall) ->
            logger.warn {
                "Subscription ${stall.subscription} has been handling ${stall.ref} in partition ${stall.partition} of group " +
                    "${stall.group.display} for ${stall.stalledFor}, past its stalled-after of ${stall.stalledAfter}: the partition's " +
                    "checkpoint waits for it."
            }
        }
        reported.filterNot { it in keys }.forEach { worker ->
            reported.remove(worker)
            if (worker in active) {
                logger.info {
                    "Subscription ${worker.subscription.name} is no longer stalled in partition ${worker.partition} of group " +
                        "${group().display}."
                }
            }
        }
    }

    /** Forgets what was reported: the runtime stopped, and its next start reports afresh. */
    fun clear() {
        reported.clear()
    }
}

/**
 * [stalledAfter], checked as a stalled-after: how long an attempt runs before its partition is reported stalled, a
 * positive and finite time. Each place that takes one checks it so, under its own configuration key.
 */
@InternalWowApi
fun checkStalledAfter(stalledAfter: Duration): Duration = stalledAfter.also {
    require(it.isPositive() && it.isFinite()) {
        "A partition is reported stalled after a positive, finite time, not $it."
    }
}

/** The runtime's: its partitions' stalls are logged as its own lines are. */
private val logger = KotlinLogging.logger(SubscriptionRuntime::class.java.name)
