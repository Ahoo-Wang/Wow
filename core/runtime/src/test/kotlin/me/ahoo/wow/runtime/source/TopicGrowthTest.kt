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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.subscription.Handled
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.PartitionedSource
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds

/**
 * A topic that gains partitions: read once it has some, and partitions added while reading. A Wow publisher places an
 * aggregate's records by its log's partition (`wow-partitions`), so no aggregate moves with the growth.
 */
class TopicGrowthTest : TopicSubscriptionsFixtures() {
    @Test
    fun `a topic without partitions yet should be read once it has some`(): Unit = runBlocking {
        val empty = object : me.ahoo.wow.spi.transport.PartitionedSource by topics {
            @Volatile
            var ready = false

            override suspend fun partitions(topic: String): List<Int> =
                if (ready) topics.partitions(topic) else emptyList()
        }
        val subscriptions = TopicSubscriptions(
            SERVICE,
            ORDER_TOPIC,
            "node-1",
            { "node-1.internal:9090" },
            empty,
            checkpoints,
            leases,
            ledger,
            listOf(board),
            testOptions(),
            fastOptions(),
        )
        started += subscriptions
        subscriptions.start()
        subscriptions.runtime.assert().isNull()
        // Not reading the topic yet: neither acts, and nothing is resolved behind its owner.
        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.NOT_HERE)
        subscriptions.skip(BOARD, order("o-1")).assert().isFalse()
        empty.ready = true
        subscriptions.awaitStarted()
        topics.publish(orderRecord("o-1", 1))
        eventually { handled.size == 1 }
        subscriptions.toString().assert().contains(ORDER_TOPIC)
    }

    @Test
    fun `partitions added while reading should be read too, the others going on from their checkpoints`(): Unit =
        runBlocking {
            val topic = "wow.sales.growing.state"
            topics.create(topic, 2)
            val growing = TopicSubscriptions(
                service = SERVICE,
                topic = topic,
                node = "node-1",
                addressOf = { "node-1.internal:9090" },
                source = topics,
                checkpoints = checkpoints,
                leases = leases,
                ledger = ledger,
                subscriptions = listOf(board),
                options = testOptions(),
                cluster = fastOptions(),
                partitionRefreshInterval = 20.milliseconds,
            ).also {
                started += it
                it.start()
                it.awaitStarted()
            }
            topics.publish(orderRecord("o-1", 1), orderRecord("o-2", 1), topic = topic)
            eventually { handled.size == 2 }
            topics.grow(topic, PARTITIONS)
            eventually { growing.ownership?.owned == (0 until PARTITIONS).toSet() }
            topics.send(topic, EnvelopeCodec.placed(orderRecord(ADDED, 1), PARTITIONS))
            eventually { handled.versionsOf(ADDED) == listOf(1) }
            // A record of each first partition, read after o-1 and o-2 would be if they were read again.
            val sentinels = (0 until 2).map { partition ->
                generateSequence(0) { it + 1 }.map { "s-$it" }
                    .first { Partitioner.partitionOf(order(it), 2) == partition }
            }
            // Placed as before the growth: the publishing log's partitions are the topic's first two.
            topics.send(topic, sentinels.map { EnvelopeCodec.placed(orderRecord(it, 1), 2) })
            eventually { sentinels.all { handled.versionsOf(it) == listOf(1) } }
            // Nothing read before the partitions were added was handled again.
            listOf("o-1", "o-2").forEach { handled.versionsOf(it).assert().containsExactly(1) }
            handled.size.assert().isEqualTo(5)
        }

    @Test
    fun `a record written to an added partition before the node reads it reaches every subscription, whatever its start`():
        Unit = runBlocking {
        // #6754: an added partition holds only what was written while the subscriptions existed, none of it history
        // a start chose to skip: read from its beginning by a JOIN and an END subscription too.
        val filter = SubscriptionFilter(ORDER.context, setOf(ORDER.name))
        val joined = Handled()
        val joining = Subscription("Saga.onOrder", filter, StartFrom.JOIN) { joined.record(it) }
        val ended = Handled()
        val ending = Subscription("Reactor.onOrder", filter, StartFrom.END) { ended.record(it) }
        val topic = "wow.sales.joining.state"
        topics.create(topic, 2)
        topics.publish(orderRecord("o-0", 1), topic = topic)
        val growing = joining(topic, listOf(board, joining, ending))
        // The END subscription starts at the end of the first partitions: it does not read o-0.
        topics.publish(orderRecord("o-1", 1), orderRecord("o-2", 1), topic = topic)
        eventually { handled.size == 3 && joined.size == 3 && ended.size == 2 }
        // The publisher writes to an added partition before this node's refresh reads it.
        topics.grow(topic, PARTITIONS)
        topics.send(topic, EnvelopeCodec.placed(orderRecord(ADDED, 1), PARTITIONS))
        eventually { growing.ownership?.owned == (0 until PARTITIONS).toSet() }
        eventually { listOf(handled, joined, ended).all { it.versionsOf(ADDED) == listOf(1) } }
        // What the first partitions held is not read again.
        for (id in listOf("o-1", "o-2")) {
            listOf(handled, joined, ended).forEach { it.versionsOf(id).assert().containsExactly(1) }
        }
        ended.versionsOf("o-0").assert().isEmpty()
    }

    @Test
    fun `what retention deleted from an added partition before the node read it stops its read, as any loss does`():
        Unit = runBlocking {
        // The subscriptions were reading the topic: the partition's first records were theirs, unlike those of a topic
        // read for the first time (#10336).
        val topic = "wow.sales.trimmed.state"
        topics.create(topic, 2)
        val stopping = TopicFaultSource(topics)
        val shown = object : PartitionedSource by stopping {
            @Volatile
            var grown = false

            override suspend fun partitions(topic: String): List<Int> =
                topics.partitions(topic).let { if (grown) it else it.take(2) }
        }
        val growing = joining(topic, listOf(board), source = shown)
        topics.grow(topic, PARTITIONS)
        topics.send(topic, (1..2).map { EnvelopeCodec.placed(orderRecord(ADDED, it), PARTITIONS) })
        topics.retain(topic, PARTITIONS - 1, 1)
        shown.grown = true

        eventually { stopping.gaps.size >= 3 }

        stopping.gaps.toSet().assert().containsExactly(0L)
        handled.versionsOf(ADDED).assert().isEmpty()
        checkpoints.loadCheckpoint(
            CheckpointGroup.of(growing.group),
            BOARD,
            PARTITIONS - 1
        )?.position.assert().isEqualTo(0L)
    }

    @Test
    fun `a node that sees the added partitions after another read them does not move their checkpoints back`(): Unit =
        runBlocking {
            val topic = "wow.sales.seen-twice.state"
            topics.create(topic, 2)
            // Two nodes, the one that sees the growth first owning the added partition 3 among both.
            val slowNode = "node-slow"
            val fastNode = generateSequence(1) { it + 1 }.map { "node-$it" }
                .first { Hrw.owner(PARTITIONS - 1, listOf(it, slowNode), PARTITIONS) == it }
            val shown = object : PartitionedSource by topics {
                @Volatile
                var grown = false

                override suspend fun partitions(topic: String): List<Int> =
                    topics.partitions(topic).let { if (grown) it else it.take(2) }
            }
            val fast = joining(topic, listOf(board), node = fastNode)
            val slow = joining(topic, listOf(board), node = slowNode, source = shown)
            eventually { (fast.ownership?.owned.orEmpty() + slow.ownership?.owned.orEmpty()) == setOf(0, 1) }
            topics.grow(topic, PARTITIONS)
            topics.send(topic, EnvelopeCodec.placed(orderRecord(ADDED, 1), PARTITIONS))
            // The fast node saves the added partitions' first checkpoints, reads partition 3 and moves its checkpoint on.
            eventually { handled.versionsOf(ADDED) == listOf(1) }
            eventually { checkpoints.loadCheckpoint(CheckpointGroup.of(fast.group), BOARD, PARTITIONS - 1)?.position == 1L }
            // The slow node sees the growth now and joins again: the fast one recorded the count, so it begins nothing.
            val before = slow.ownership
            shown.grown = true
            eventually {
                slow.ownership.let { it != null && it !== before } &&
                    slow.joinState == TopicSubscriptions.JoinState.READING
            }
            checkpoints.savesOf(BOARD, PARTITIONS - 1).count { it == 0L }.assert().isEqualTo(1)
            checkpoints.loadCheckpoint(
                CheckpointGroup.of(fast.group),
                BOARD,
                PARTITIONS - 1
            )?.position.assert().isEqualTo(1L)
            handled.versionsOf(ADDED).assert().containsExactly(1)
        }

    /** Reads [topic] on [node] with [subscriptions], looking for new partitions every 50 ms. */
    private suspend fun joining(
        topic: String,
        subscriptions: List<Subscription>,
        node: String = "node-1",
        source: PartitionedSource = topics,
    ): TopicSubscriptions = TopicSubscriptions(
        service = SERVICE,
        topic = topic,
        node = node,
        addressOf = { "$node.internal:9090" },
        source = source,
        checkpoints = checkpoints,
        leases = leases,
        ledger = ledger,
        subscriptions = subscriptions,
        options = testOptions(),
        cluster = fastOptions(),
        partitionRefreshInterval = 50.milliseconds,
    ).also {
        started += it
        it.start()
        it.awaitStarted()
    }

    private companion object {
        /** An order whose log partition, among the grown topic's [PARTITIONS], is the last, added one. */
        val ADDED: String = generateSequence(0) { it + 1 }.map { "a-$it" }
            .first { Partitioner.partitionOf(order(it), PARTITIONS) == PARTITIONS - 1 }
    }
}
