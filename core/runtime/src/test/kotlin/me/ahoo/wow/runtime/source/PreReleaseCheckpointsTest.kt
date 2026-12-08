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
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * #8064: the checkpoints a pre-release kept for a topic's subscriptions, under the topic's lease group with no
 * incarnation, after an in-place upgrade to a version that keeps them per incarnation. A peer saga's start is
 * [StartFrom.JOIN], which is the beginning while no checkpoint of the incarnation exists.
 */
class PreReleaseCheckpointsTest : TopicSubscriptionsFixtures() {
    private val logged = mutableListOf<LoggedEvents>()

    @AfterEach
    fun detach() {
        logged.forEach(LoggedEvents::close)
    }

    /** A peer saga's subscription: it joins the stream, from its beginning while it has no checkpoint. */
    private val saga = Subscription(BOARD, SubscriptionFilter(ORDER.context, setOf(ORDER.name)), StartFrom.JOIN) {
        handled.record(it)
    }

    /** The topic as a broker that names its incarnation [INCARNATION] tells it. */
    private val named: PartitionedSource = object : PartitionedSource by topics {
        override suspend fun incarnation(topic: String): String = INCARNATION
    }

    private val base = LeaseGroup.of(SERVICE, "topic:$ORDER_TOPIC")

    /**
     * What the pre-release's subscription handled before the upgrade: [HANDLED] aggregates at version 1, with its
     * checkpoint at each partition's end, as it saved them, under [group].
     */
    private suspend fun handledBeforeUpgrade(group: CheckpointGroup): List<Checkpoint> {
        topics.publish(*(0 until HANDLED).map { orderRecord("o-$it", 1) }.toTypedArray())
        val positions = (0 until PARTITIONS).map { Checkpoint.of(BOARD, it, topics.offsets(ORDER_TOPIC, it).end) }
        checkpoints.saveAll(group, positions)
        return positions
    }

    /** What the publisher, upgraded too, published after it: the same aggregates at version 2, and new ones. */
    private suspend fun publishedAfterUpgrade() {
        topics.publish(*(0 until HANDLED).map { orderRecord("o-$it", 2) }.toTypedArray())
        topics.publish(*(HANDLED until HANDLED + NEW).map { orderRecord("o-$it", 1) }.toTypedArray())
    }

    @Test
    fun `a checkpoint a pre-release kept, stamped onto the incarnation, is where the saga goes on from, and nothing parks`(): Unit =
        runBlocking {
            val warnings = LoggedEvents.of<TopicSubscriptions>().also { logged += it }
            // The rows of the pre-release, after the operator's stamp: under the incarnation, none left under no
            // incarnation.
            val stamped = handledBeforeUpgrade(CheckpointGroup.of(base, INCARNATION))
            publishedAfterUpgrade()

            start("node-1", saga, source = named)

            eventually { handled.size == HANDLED + NEW }
            (0 until HANDLED).forEach { handled.versionsOf("o-$it").assert().containsExactly(2) }
            (HANDLED until HANDLED + NEW).forEach { handled.versionsOf("o-$it").assert().containsExactly(1) }
            ledger.list(BOARD_ID).assert().isEmpty()
            eventually {
                checkpoints.list(CheckpointGroup.of(base, INCARNATION)).sumOf { it.position } ==
                    (0 until PARTITIONS).sumOf { topics.offsets(ORDER_TOPIC, it).end }
            }
            // Each partition went on from its stamped position, which the run only moved forward.
            val after = checkpoints.list(
                CheckpointGroup.of(base, INCARNATION)
            ).associate { it.partition to it.position }
            stamped.forEach { after.getValue(it.partition).assert().isGreaterThanOrEqualTo(it.position) }
            checkpoints.list(CheckpointGroup.of(base)).assert().isEmpty()
            checkpoints.incarnations(base).map { it.incarnation }.assert().containsExactly(INCARNATION)
            warnings.messages.none { "earlier incarnations" in it }.assert().isTrue()
        }

    @Test
    fun `a record the pre-release published past a stamped checkpoint parks its aggregate, and the partition goes on`(): Unit =
        runBlocking {
            // The condition adoption holds under: a reader that had not caught up, or whose last checkpoint lagged
            // what it handled, reads a record of the pre-release's spelling (an event's data as `payload`) again.
            handledBeforeUpgrade(CheckpointGroup.of(base, INCARNATION))
            val partition = partitionOf("o-0")
            val envelope = WowJson.mapper.readTree(EnvelopeCodec.message(orderRecord("o-0", 2)).value) as ObjectNode
            val event = envelope.path("payload").path("events").path(0) as ObjectNode
            event.set("payload", event.remove("body"))
            val written = WowJson.mapper.writeValueAsBytes(envelope)
            topics.send(ORDER_TOPIC, TopicMessage.of(order("o-0").toString(), written))
            val other = (HANDLED until HANDLED + 100).map { "o-$it" }.first { partitionOf(it) == partition }
            topics.publish(orderRecord(other, 1))

            start("node-1", saga, source = named)

            eventually { handled.versionsOf(other) == listOf(1) }
            eventually { ledger.parked(BOARD_ID, order("o-0")) != null }
            ledger.parked(BOARD_ID, order("o-0"))!!.reason.assert()
                .startsWith("me.ahoo.wow.runtime.subscription.UndecodableEntryException")
            handled.versionsOf("o-0").assert().isEmpty()
        }

    @Test
    fun `a checkpoint a pre-release kept and nobody stamped holds the saga back, where main handled the whole topic again`(): Unit =
        runBlocking {
            // On main the saga joined with no checkpoint of the incarnation, from the topic's beginning, and handled
            // every record again, telling of the checkpoints once it had joined.
            handledBeforeUpgrade(CheckpointGroup.of(base))
            publishedAfterUpgrade()
            val subscriptions = TopicSubscriptions(
                service = SERVICE,
                topic = ORDER_TOPIC,
                node = "node-1",
                addressOf = { "node-1.internal:9090" },
                source = named,
                checkpoints = checkpoints,
                leases = leases,
                ledger = ledger,
                subscriptions = listOf(saga),
                options = testOptions(),
                cluster = fastOptions(),
            ).also { started += it }

            subscriptions.start()

            eventually { subscriptions.lastJoinFailure is UnadoptedCheckpointsException }
            eventually { subscriptions.joinFailures >= 2 }
            (subscriptions.lastJoinFailure as UnadoptedCheckpointsException).checkpoints.size.assert()
                .isEqualTo(PARTITIONS)
            subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)
            handled.size.assert().isZero()
            checkpoints.list(CheckpointGroup.of(base, INCARNATION)).assert().isEmpty()
        }

    private companion object {
        const val INCARNATION = "qHN7g6eVTvKORde9xAkaOw"
        const val HANDLED = 12
        const val NEW = 5
    }
}
