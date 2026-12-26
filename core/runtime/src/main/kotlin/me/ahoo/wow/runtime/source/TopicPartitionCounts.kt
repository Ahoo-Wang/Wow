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

package me.ahoo.wow.runtime.source

import me.ahoo.wow.runtime.cluster.topicPartitionsGroup
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup

/**
 * How many partitions of a topic each of its subscriptions has reached, kept in [checkpoints] so that a growth is told
 * from a first read whoever sees it first: a node that starts after every node was stopped, or one that joins the
 * grown topic before the nodes reading it notice (#10999). A partition below a subscription's count is one it starts
 * in as its start says; one from its count on was added since, holds only what was written since, and is read from
 * offset 0.
 *
 * A count is a checkpoint of the subscription in the group [groupOf] names, `topic-partitions:<topic>` within the
 * service, under the topic's incarnation: at one partition, 0, its position the count. It only grows, as a checkpoint
 * only moves forward. The group is one of its own, since a checkpoint in the topic's (`topic:<topic>`) says that its
 * subscription read that partition.
 */
internal class TopicPartitionCounts(
    service: String,
    topic: String,
    private val checkpoints: CheckpointStore,
    private val incarnations: TopicIncarnations,
    private val options: SubscriptionOptions,
) {
    private val base: LeaseGroup = topicPartitionsGroup(service, topic)

    /** The group of the counts in [incarnation]: a topic created again is counted afresh. */
    internal fun groupOf(incarnation: String?): CheckpointGroup =
        CheckpointGroup.of(base, TopicIncarnations.named(incarnation).orEmpty())

    /**
     * Records that [subscriptions] reach [partitions] partitions of the topic in [incarnation], before any of them
     * reads that many: one without a count begins at its first one ([firstCountOf]), and one whose count is lower gets
     * a checkpoint at 0 in each partition added since, where it has none ([TopicIncarnations.beginAdded]).
     *
     * Its count moves only once those are stored: a call that fails between the two leaves the count as it was, and
     * the next one, here or on another node, covers the same partitions again and moves no checkpoint back. Any number
     * of nodes may call it at once; one that still sees fewer partitions than were recorded changes nothing.
     */
    suspend fun reach(incarnation: String?, subscriptions: Collection<Subscription>, partitions: Int) {
        require(partitions > 0) { "A topic has at least one partition, not $partitions." }
        if (subscriptions.isEmpty()) {
            return
        }
        val group = groupOf(incarnation)
        val formerCounts = formerCountsIn(group, subscriptions)
        val first = subscriptions.map {
            Checkpoint.of(it.name, PARTITION, firstCountOf(it, partitions, formerCounts).toLong())
        }
        val behind = checkpoints.begin(group, first).filter { it.position < partitions }
        if (behind.isEmpty()) {
            return
        }
        behind.groupBy { it.position.toInt().coerceAtLeast(0) }.forEach { (known, counts) ->
            val names = counts.mapTo(mutableSetOf()) { it.subscription }
            incarnations.beginAdded(incarnation, names, known until partitions)
        }
        checkpoints.saveAll(group, behind.map { Checkpoint.of(it.subscription, PARTITION, partitions.toLong()) })
    }

    /**
     * The counts in [group] by subscription, former members' among them; read only when one of [subscriptions] takes
     * over from its former members, and empty otherwise.
     */
    private suspend fun formerCountsIn(
        group: CheckpointGroup,
        subscriptions: Collection<Subscription>,
    ): Map<String, Int> {
        if (subscriptions.none(::takesOver)) {
            return emptyMap()
        }
        return checkpoints.list(group)
            .filter { it.partition == PARTITION }
            .associate { it.subscription to it.position.toInt() }
    }

    /**
     * The count [subscription] begins at when it has none: all the [partitions] there are, as it reads the topic for
     * the first time. A shared saga that goes on from its former members' checkpoints goes on from the lowest of their
     * counts too, so a partition added since one of them last read the topic is added for it as well.
     */
    private fun firstCountOf(subscription: Subscription, partitions: Int, formerCounts: Map<String, Int>): Int {
        if (!takesOver(subscription)) {
            return partitions
        }
        val lowest = subscription.memberNames.mapNotNull { formerCounts[it] }.minOrNull() ?: return partitions
        return lowest.coerceAtMost(partitions)
    }

    /** Whether [subscription] goes on from its former members: not when the host overrides its start. */
    private fun takesOver(subscription: Subscription): Boolean =
        subscription.memberNames.isNotEmpty() && !options.starts.containsKey(subscription.id)

    private companion object {
        /** The one partition a count is kept at: it counts the topic's, and belongs to none of them. */
        const val PARTITION = 0
    }
}
