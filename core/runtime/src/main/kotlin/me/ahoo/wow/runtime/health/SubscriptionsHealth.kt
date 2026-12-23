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
import me.ahoo.wow.runtime.node.ParkedSubscription
import me.ahoo.wow.runtime.subscription.FailingPartition
import me.ahoo.wow.runtime.subscription.PausedPartition
import me.ahoo.wow.runtime.subscription.StalledPartition
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import java.time.Clock
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The `subscriptions` component of a node's health ([NodeHealth]): each subscription of each runtime, by its group and
 * name, from the node's last sample: its lag, its parked entries, the partitions it has paused ([pausedOf]), those it
 * has stalled in ([stalledOf]: an attempt that has run its `stalled-after` or longer, under `stalled`, with how long,
 * never the aggregate, whose id may carry data and is in the log), and those whose reads fail
 * ([SubscriptionRuntime.progressOf], under `failing`, with how long, the failure's class and, where it waits for the
 * operator, the `remedy`). Each of them degrades it. So does a log or a topic whose heads the sample could not read: the
 * subscription is marked `unread`, without a lag.
 */
internal class SubscriptionsHealth(
    private val options: HealthOptions,
    /** The wall clock the pauses' `since` is of (epoch milliseconds): the node's. */
    private val clock: Clock,
    private val nanos: () -> Long,
    private val pausedOf: (SubscriptionRuntime) -> List<PausedPartition>,
    private val stalledOf: (SubscriptionRuntime) -> List<StalledPartition>,
) {
    /** The component of [runtimes], from [sample]. */
    fun of(runtimes: List<SubscriptionRuntime>, sample: NodeSample): ComponentHealth = ComponentHealth.of(
        NodeHealth.SUBSCRIPTIONS,
        runtimes.map { runtime ->
            val paused = pausedOf(runtime).groupBy { it.subscription }
            val stalled = stalledOf(runtime).groupBy { it.subscription }
            val failing = runtime.progressOf.failing().groupBy { it.subscription }
            ComponentHealth.of(
                runtime.shown().display,
                runtime.subscriptionIds.map { it.name }.sorted().map { subscription ->
                    val held = Held(
                        paused[subscription].orEmpty(),
                        stalled[subscription].orEmpty(),
                        failing[subscription].orEmpty(),
                    )
                    subscriptionHealth(runtime, subscription, sample, held)
                },
            )
        },
        if (sample.at == StoreActivity.NONE) {
            emptyMap()
        } else {
            mapOf("sampledMillis" to (nanos() - sample.at).nanoseconds.inWholeMilliseconds)
        },
    )

    /** What holds a subscription's partitions back: those it paused, those it stalled in, and those it cannot read. */
    private class Held(
        val paused: List<PausedPartition>,
        val stalled: List<StalledPartition>,
        val failing: List<FailingPartition>,
    ) {
        val any: Boolean get() = paused.isNotEmpty() || stalled.isNotEmpty() || failing.isNotEmpty()
    }

    private fun subscriptionHealth(
        runtime: SubscriptionRuntime,
        subscription: String,
        sample: NodeSample,
        held: Held,
    ): ComponentHealth {
        val lag = lagOf(runtime, subscription, sample)
        val unread = runtime.shown() in sample.unreadHeads
        val key = ParkedSubscription(runtime.shown(), subscription)
        val parked = sample.parked[key]
        val growing = parked != null && parked > (sample.previousParked[key] ?: parked)
        val status = when {
            held.any || unread -> HealthStatus.DEGRADED
            lag != null && lag >= options.lagDegradedAt -> HealthStatus.DEGRADED
            parked != null && (parked >= options.parkedDegradedAt || growing) -> HealthStatus.DEGRADED
            else -> HealthStatus.UP
        }
        val details = linkedMapOf<String, Any?>("partitions" to runtime.partitions.size)
        lag?.let { details["lag"] = it }
        if (unread) {
            details["unread"] = true
        }
        parked?.let {
            details["parked"] = it
            details["parkedGrowing"] = growing
        }
        details.putAll(heldDetails(held))
        return ComponentHealth(subscription, status, details)
    }

    /** The details of what holds a subscription's partitions back, each of `paused`, `stalled` and `failing` if any. */
    private fun heldDetails(held: Held): Map<String, Any?> {
        val details = linkedMapOf<String, Any?>()
        if (held.paused.isNotEmpty()) {
            details["paused"] = held.paused.map {
                mapOf(
                    "partition" to it.partition,
                    "pausedMillis" to (clock.millis() - it.since).coerceAtLeast(0),
                    // The class name alone: a failure's message may carry data.
                    "failure" to it.failure,
                )
            }
        }
        if (held.stalled.isNotEmpty()) {
            // How long alone: the aggregate's id may carry data, and is in the log.
            details["stalled"] = held.stalled.sortedBy { it.partition }.map {
                mapOf("partition" to it.partition, "stalledMillis" to it.stalledFor.inWholeMilliseconds)
            }
        }
        if (held.failing.isNotEmpty()) {
            details["failing"] = held.failing.sortedBy { it.partition }.map {
                buildMap {
                    put("partition", it.partition)
                    put("failingMillis", it.failingFor.inWholeMilliseconds)
                    put("failure", it.failure)
                    it.remedy?.let { remedy -> put("remedy", remedy) }
                }
            }
        }
        return details
    }

    /**
     * The entries [subscription] has yet to handle in the partitions [runtime] runs here, to the heads [sample] read, by
     * the group it is shown under; null when it read none of them. A partition taken since is not counted.
     */
    private fun lagOf(runtime: SubscriptionRuntime, subscription: String, sample: NodeSample): Long? {
        val behind = runtime.positions().filter { it.subscription == subscription }.mapNotNull { position ->
            sample.remaining(runtime.shown(), position)?.let { it.end - it.start }
        }
        return if (behind.isEmpty()) null else behind.sum()
    }
}
