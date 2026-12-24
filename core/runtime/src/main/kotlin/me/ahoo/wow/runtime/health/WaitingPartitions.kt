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

package me.ahoo.wow.runtime.health

import me.ahoo.wow.runtime.node.NodeSample
import me.ahoo.wow.runtime.subscription.SubscriptionPosition
import me.ahoo.wow.spi.subscription.CheckpointGroup
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds

/** A log partition a subscription has waited in for an entry its log does not give, and how long. */
internal data class WaitingPartition(val partition: Int, val waitingFor: Duration)

/**
 * Tracks log partitions where an idle subscription stands behind the log's head across consecutive samples (#10643):
 * a partition waits once two samples at least [WAITS_AFTER] apart confirm the head was past its watermark already in
 * the first, the watermark did not move, nothing was in flight, and the partition was not paused, stalled, or failing.
 */
internal class WaitingPartitions(private val nanos: () -> Long) {
    private data class Key(val group: CheckpointGroup, val subscription: String, val partition: Int)

    /** A candidate wait at [watermark]: first observed at [since], confirmed unchanged at [seen]. */
    private class Wait(val watermark: Long, val since: Long, val seen: Long)

    @Volatile
    private var waits: Map<Key, Wait> = emptyMap()

    /** Takes [sample] and the idle, reading log positions ([idle]), updating the standing waits. */
    @Synchronized
    fun sampled(sample: NodeSample, idle: () -> List<Pair<CheckpointGroup, SubscriptionPosition>>) {
        val positions = idle()
        // Read on the health's clock as the positions are taken: the sample's heads are at least as old.
        val now = nanos()
        waits = buildMap {
            positions.forEach { (group, position) ->
                val key = Key(group, position.subscription, position.partition)
                val before = waits[key]?.takeIf { it.watermark == position.watermark }
                val head = sample.heads[group to position.partition]?.end
                val wait = when {
                    // Unread this time: a log's head never goes back, so a prior wait stays without advancing `seen`.
                    head == null -> before
                    head <= position.watermark -> null
                    else -> Wait(position.watermark, before?.since ?: now, now)
                }
                wait?.let { put(key, it) }
            }
        }
    }

    /** The partitions [subscription] of [group] is confirmed waiting in, with elapsed wait duration by now. */
    fun of(group: CheckpointGroup, subscription: String): List<WaitingPartition> {
        val now = nanos()
        return waits
            .filterKeys { it.group == group && it.subscription == subscription }
            .filterValues { (it.seen - it.since).nanoseconds >= WAITS_AFTER }
            .map { (key, wait) -> WaitingPartition(key.partition, (now - wait.since).coerceAtLeast(0L).nanoseconds) }
            .sortedBy { it.partition }
    }

    private companion object {
        /** How long a subscription stands idle behind a log head before health marks it waiting. */
        val WAITS_AFTER: Duration = 1.minutes
    }
}
