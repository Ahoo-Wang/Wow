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

package me.ahoo.wow.runtime.node

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.runtime.subscription.StalledPartition
import me.ahoo.wow.runtime.subscription.SubscriptionPauses
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.ThrottledPartition
import me.ahoo.wow.runtime.timer.overdue
import me.ahoo.wow.spi.subscription.CheckpointGroup
import kotlin.time.Duration

/**
 * Every runtime of the node's subscriptions: each context's log groups' and its command intake's, and each topic's once
 * it reads one.
 */
@InternalWowApi
val ServiceNode.runtimes: List<SubscriptionRuntime>
    get() = contexts.values.flatMap { context ->
        context.logGroups.map { it.subscriptions } + listOfNotNull(context.intake)
    } + topicSubscriptions.values.mapNotNull { it.runtime }

/**
 * The partitions the node's subscriptions have paused on a systemic failure, the built-in ones, the
 * intakes' and those of other contexts' topics included: what the health model reads.
 */
@InternalWowApi
val ServiceNode.pauses: SubscriptionPauses
    get() = SubscriptionPauses.of {
        contexts.values.flatMap { context -> context.logGroups.map { it.subscriptions } + listOfNotNull(context.intake) } +
            topicSubscriptions.values
    }

/**
 * The partitions the node's subscriptions throttle on backpressure now, the built-in ones, the intakes'
 * and those of other contexts' topics included.
 */
@InternalWowApi
val ServiceNode.throttled: List<ThrottledPartition>
    get() = contexts.values.flatMap { context ->
        (context.logGroups.map { it.subscriptions } + listOfNotNull(context.intake)).flatMap { it.throttled() }
    } + topicSubscriptions.values.flatMap { it.throttled() }

/**
 * The partitions where an attempt of the node's subscriptions has run its stalled-after or longer now, the built-in
 * ones, the intakes' and those of other contexts' topics included.
 */
@InternalWowApi
val ServiceNode.stalled: List<StalledPartition>
    get() = contexts.values.flatMap { context ->
        (context.logGroups.map { it.subscriptions } + listOfNotNull(context.intake)).flatMap { it.stalled() }
    } + topicSubscriptions.values.mapNotNull { it.runtime }.flatMap { it.stalled() }

/**
 * The partitions the node's subscriptions cannot read now, grouped by checkpoint group and subscription name, each
 * value the distinct partition numbers failing (including partitions currently restarting): the built-in ones, the
 * intakes' and those of other contexts' topics included.
 */
@InternalWowApi
val ServiceNode.failing: Map<Pair<CheckpointGroup, String>, Set<Int>>
    get() = runtimes.flatMap { runtime ->
        val group = runtime.shown()
        runtime.progressOf.failing().map { (group to it.subscription) to it.partition }
    }.groupBy({ it.first }, { it.second }).mapValues { (_, partitions) -> partitions.toSet() }

/**
 * How long the oldest timer due on this node has waited to be sent, by context: zero when none is overdue and reads
 * succeed, and no entry for a context whose timers it runs in no partition or whose timer reads are failing with
 * nothing known overdue.
 */
@InternalWowApi
val ServiceNode.overdueTimers: Map<String, Duration>
    get() = contexts.mapNotNull { (name, context) ->
        val active = context.logGroups.mapNotNull { it.timers?.runner }.filter { it.partitions.isNotEmpty() }
        if (active.isEmpty()) return@mapNotNull null
        val readings = active.map { it.overdue() }
        val known = readings.filterNotNull().maxOrNull()
        when {
            known != null && known.isPositive() -> name to known
            readings.any { it == null } -> null
            else -> known?.let { name to it }
        }
    }.toMap()
