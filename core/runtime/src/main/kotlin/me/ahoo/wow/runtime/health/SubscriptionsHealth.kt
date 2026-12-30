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
import me.ahoo.wow.runtime.subscription.catchUpWaitingPartitions
import java.time.Clock
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The `subscriptions` component of a node's health ([NodeHealth]): each subscription of each runtime, by its group and
 * name, from the node's last sample: its lag, its parked entries, the partitions it has paused ([pausedOf]), those it
 * has stalled in ([stalledOf]: an attempt that has run its `stalled-after` or longer, under `stalled`, with how long,
 * never the aggregate, whose id may carry data and is in the log), those whose reads fail
 * ([SubscriptionRuntime.progressOf], under `failing`, with how long, the failure's class and, where it waits for the
 * operator, the `remedy`), and those of a log where it waits idle behind the head for a minute ([WaitingPartitions],
 * under `waiting`, with how long, #10643). Each of them degrades it. So does a log or a topic whose heads the sample
 * could not read: the subscription is marked `unread`, without a lag. Where it read some of a topic's partitions, those
 * it could not are listed under `unreadPartitions` instead, and the lag is that of the others. One whose parked entries
 * the sample could not count is marked `unread` too, without `parked`: what it could not read is never taken for none.
 *
 * The partitions where it waits for one of the node's catch-up permits are counted under `catchUpWaitingPartitions`,
 * and those of all runtimes on the component itself, while there are any (#11569). A wait for its turn degrades nothing:
 * the lag says how far behind it is.
 */
internal class SubscriptionsHealth(
    private val options: HealthOptions,
    /** The wall clock the pauses' `since` is of (epoch milliseconds): the node's. */
    private val clock: Clock,
    private val nanos: () -> Long,
    private val pausedOf: (SubscriptionRuntime) -> List<PausedPartition>,
    private val stalledOf: (SubscriptionRuntime) -> List<StalledPartition>,
) {
    /** The partitions of the logs the subscriptions wait in, as the samples told so far ([sampled]) saw them. */
    private val waits = WaitingPartitions(nanos)

    /** Takes [sample], the node's next: what each subscription of [runtimes] waits in is told by the samples alone. */
    fun sampled(runtimes: List<SubscriptionRuntime>, sample: NodeSample) = waits.sampled(sample) {
        runtimes.flatMap { runtime ->
            val held = heldIn(runtime, includeWaiting = false)
            runtime.progressOf.reading()
                .filter { it.inFlight == 0 && it.partition !in held(it.subscription).listed }
                .map { runtime.shown() to it }
        }
    }

    /** The component of [runtimes], from [sample]. */
    fun of(runtimes: List<SubscriptionRuntime>, sample: NodeSample): ComponentHealth = ComponentHealth.of(
        NodeHealth.SUBSCRIPTIONS,
        runtimes.map { runtime ->
            val held = heldIn(runtime, includeWaiting = true)
            ComponentHealth.of(
                runtime.shown().display,
                runtime.subscriptionIds.map { it.name }.sorted().map { subscription ->
                    subscriptionHealth(runtime, subscription, sample, held(subscription))
                },
            )
        },
        buildMap {
            if (sample.at != StoreActivity.NONE) {
                put("sampledMillis", (nanos() - sample.at).nanoseconds.inWholeMilliseconds)
            }
            val waiting = runtimes.sumOf { it.catchUpWaitingPartitions().size }
            if (waiting > 0) {
                put(CATCH_UP_WAITING, waiting)
            }
        },
    )

    /**
     * What holds a subscription's partitions back: those it paused, those it stalled in, those it cannot read, and
     * those it waits in for an entry its log lacks, none of which is [listed] for another reason.
     */
    private class Held(
        val paused: List<PausedPartition>,
        val stalled: List<StalledPartition>,
        val failing: List<FailingPartition>,
        waits: List<WaitingPartition>,
    ) {
        val listed: Set<Int> =
            (paused.map { it.partition } + stalled.map { it.partition } + failing.map { it.partition }).toSet()
        val waiting: List<WaitingPartition> = waits.filterNot { it.partition in listed }
        val any: Boolean get() = listed.isNotEmpty() || waiting.isNotEmpty()
    }

    /** What holds the partitions of each subscription of [runtime] back, by its name: only those it runs here now. */
    private fun heldIn(runtime: SubscriptionRuntime, includeWaiting: Boolean): (String) -> Held {
        val here = if (includeWaiting) runtime.partitions else emptySet()
        val paused = pausedOf(runtime).groupBy { it.subscription }
        val stalled = stalledOf(runtime).groupBy { it.subscription }
        val failing = runtime.progressOf.failing().groupBy { it.subscription }
        val group = runtime.shown()
        return { name ->
            val waiting = if (includeWaiting) waits.of(group, name).filter { it.partition in here } else emptyList()
            Held(paused[name].orEmpty(), stalled[name].orEmpty(), failing[name].orEmpty(), waiting)
        }
    }

    private fun subscriptionHealth(
        runtime: SubscriptionRuntime,
        subscription: String,
        sample: NodeSample,
        held: Held,
    ): ComponentHealth {
        val lag = lagOf(runtime, subscription, sample)
        val key = ParkedSubscription(runtime.shown(), subscription)
        val unread = unreadDetails(runtime, key, sample)
        val parked = sample.parked[key]
        val growing = parked != null && parked > (sample.previousParked[key] ?: parked)
        val status = when {
            held.any || unread.isNotEmpty() -> HealthStatus.DEGRADED
            lag != null && lag >= options.lagDegradedAt -> HealthStatus.DEGRADED
            parked != null && (parked >= options.parkedDegradedAt || growing) -> HealthStatus.DEGRADED
            else -> HealthStatus.UP
        }
        val details = linkedMapOf<String, Any?>("partitions" to runtime.partitions.size)
        lag?.let { details["lag"] = it }
        details.putAll(unread)
        parked?.let {
            details["parked"] = it
            details["parkedGrowing"] = growing
        }
        details.putAll(heldDetails(held))
        val waiting = runtime.catchUpWaitingPartitions(subscription).size
        if (waiting > 0) {
            details[CATCH_UP_WAITING] = waiting
        }
        return ComponentHealth(subscription, status, details)
    }

    /**
     * The details of what [sample] could not read of [key], a subscription of [runtime]: `unread` when it read none of
     * the heads of its log or topic, or could not count its parked entries, `unreadPartitions` for the heads it missed
     * of those run here while it read others, and nothing when it read them all.
     */
    private fun unreadDetails(
        runtime: SubscriptionRuntime,
        key: ParkedSubscription,
        sample: NodeSample,
    ): Map<String, Any?> {
        val group = runtime.shown()
        if (group in sample.unreadHeads) {
            return mapOf("unread" to true)
        }
        val here = runtime.partitions
        val partitions = sample.unreadPartitionsOf(group).filter { it in here }
        return buildMap {
            if (key in sample.unreadParked) put("unread", true)
            if (partitions.isNotEmpty()) put("unreadPartitions", partitions)
        }
    }

    /** The details of what holds a subscription's partitions back: `paused`, `stalled`, `failing`, and `waiting`. */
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
        if (held.waiting.isNotEmpty()) {
            details["waiting"] = held.waiting.map {
                mapOf("partition" to it.partition, "waitingMillis" to it.waitingFor.inWholeMilliseconds)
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

    private companion object {
        /** The detail that counts the partitions waiting for one of the node's catch-up permits. */
        const val CATCH_UP_WAITING = "catchUpWaitingPartitions"
    }
}
