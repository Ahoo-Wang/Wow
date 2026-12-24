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
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.PartitionedSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * #8086: a `JOIN` subscription with checkpoints only outside the topic's current incarnation never silently skips to
 * the end or replays in a mixed-incarnation store:
 *
 * - Mixed pre-release (unnamed) checkpoints refuse per `(subscription, partition)` before any handler runs.
 * - On a recreated named incarnation (`A -> B`), an existing `JOIN` reader with checkpoints in `A` starts `B` at the
 *   beginning across every partition even if another subscription already checkpointed some partitions of `B`, while a
 *   brand-new `JOIN` reader still starts at the end and explicit `start` overrides win.
 * - Earlier-incarnation warnings are logged before workers handle records.
 */
class JoinEarlierIncarnationTest : TopicSubscriptionsFixtures() {
    private val base = LeaseGroup.of(SERVICE, "topic:$ORDER_TOPIC")
    private val logged = CopyOnWriteArrayList<LoggedEvents>()

    @AfterEach
    fun detach() {
        logged.forEach(LoggedEvents::close)
    }

    private fun named(incarnation: String): PartitionedSource = object : PartitionedSource by topics {
        override suspend fun incarnation(topic: String): String = incarnation
    }

    private fun joinSubscriptions(
        incarnation: String,
        readers: Collection<Subscription>,
        starts: Map<SubscriptionId, SubscriptionStart> = emptyMap(),
    ): TopicSubscriptions = TopicSubscriptions(
        service = SERVICE,
        topic = ORDER_TOPIC,
        node = "node-1",
        addressOf = { "node-1.internal:9090" },
        source = named(incarnation),
        checkpoints = checkpoints,
        leases = leases,
        ledger = ledger,
        subscriptions = readers,
        options = testOptions().copyWith(starts = starts),
        cluster = fastOptions(),
    ).also { started += it }

    @Test
    fun `mixed unnamed checkpoints refuse unadopted reader partitions before any handler runs`(): Unit = runBlocking {
        val before = (0 until 12).map { "o-$it" }
        topics.publish(*before.map { orderRecord(it, 1) }.toTypedArray())
        (0 until PARTITIONS).forEach { partition ->
            val end = topics.offsets(ORDER_TOPIC, partition).end
            checkpoints.saveAll(
                if (partition < 2) CheckpointGroup.of(base, A) else CheckpointGroup.of(base),
                listOf(Checkpoint.of(BOARD, partition, end)),
            )
            checkpoints.saveAll(CheckpointGroup.of(base), listOf(Checkpoint.of(OTHER, partition, end)))
        }
        val read = mapOf(BOARD to CopyOnWriteArrayList<String>(), OTHER to CopyOnWriteArrayList<String>())
        val readers = read.keys.map { name ->
            Subscription(name, SubscriptionFilter(ORDER.context, setOf(ORDER.name)), StartFrom.JOIN) {
                read.getValue(name) += it.ref.id
            }
        }
        val subscriptions = joinSubscriptions(A, readers)

        val refusal = subscriptions.unadoptedAtStart()
        refusal.assert().isNotNull()
        refusal!!.checkpoints.map { it.subscription to it.partition }.assert().containsExactlyInAnyOrder(
            BOARD to 2,
            BOARD to 3,
            OTHER to 0,
            OTHER to 1,
            OTHER to 2,
            OTHER to 3,
        )
        refusal.message.assert()
            .contains("6 checkpoints of its subscriptions ($BOARD, $OTHER)")
            .contains("with no checkpoint for those partitions under any incarnation of the topic")

        subscriptions.start()
        eventually { subscriptions.lastJoinFailure is UnadoptedCheckpointsException }
        subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)
        read.getValue(BOARD).assert().isEmpty()
        read.getValue(OTHER).assert().isEmpty()
    }

    @Test
    fun `on a recreated incarnation an earlier JOIN reader starts from beginning across every partition while a new JOIN starts at end`(): Unit =
        runBlocking {
            // Incarnation A had both BOARD and OTHER; incarnation B was created and has history across all partitions.
            (0 until PARTITIONS).forEach { partition ->
                checkpoints.saveAll(
                    CheckpointGroup.of(base, A),
                    listOf(Checkpoint.of(BOARD, partition, 5L), Checkpoint.of(OTHER, partition, 5L)),
                )
            }
            val before = (0 until 16).map { "o-$it" }
            topics.publish(*before.map { orderRecord(it, 1) }.toTypedArray())
            // BOARD already checkpointed partitions 0 and 1 of B at their end (e.g. rolling deploy / partial start).
            (0 until 2).forEach { partition ->
                checkpoints.saveAll(
                    CheckpointGroup.of(base, B),
                    listOf(Checkpoint.of(BOARD, partition, topics.offsets(ORDER_TOPIC, partition).end)),
                )
            }

            val read = mapOf(
                BOARD to CopyOnWriteArrayList<String>(),
                OTHER to CopyOnWriteArrayList<String>(),
                NEW_SAGA to CopyOnWriteArrayList<String>(),
                OVERRIDE_END to CopyOnWriteArrayList<String>(),
            )
            // Also give OVERRIDE_END checkpoints in A, and verify explicit `start: end` still overrides to End.
            (0 until PARTITIONS).forEach { partition ->
                checkpoints.saveAll(CheckpointGroup.of(base, A), listOf(Checkpoint.of(OVERRIDE_END, partition, 5L)))
            }
            val warnings = LoggedEvents.of<TopicSubscriptions>().also { logged += it }
            val warnedBeforeFirstHandle = AtomicBoolean(false)
            val firstHandled = AtomicBoolean(false)
            val readers = read.keys.map { name ->
                Subscription(name, SubscriptionFilter(ORDER.context, setOf(ORDER.name)), StartFrom.JOIN) {
                    if (firstHandled.compareAndSet(false, true)) {
                        warnedBeforeFirstHandle.set(warnings.messages.any { "earlier incarnations" in it })
                    }
                    read.getValue(name) += it.ref.id
                }
            }
            val subscriptions = joinSubscriptions(
                B,
                readers,
                starts = mapOf(SubscriptionId(ORDER.context, OVERRIDE_END) to SubscriptionStart.End),
            )

            subscriptions.unadoptedAtStart().assert().isNull()
            subscriptions.start()
            subscriptions.awaitStarted()
            val after = (16 until 116).map { "o-$it" }.groupBy { partitionOf(it) }.values.map { it.first() }
            topics.publish(*after.map { orderRecord(it, 1) }.toTypedArray())
            val ends = (0 until PARTITIONS).map { topics.offsets(ORDER_TOPIC, it).end }
            // Wait for every subscription's contiguous watermark to pass `after`: `before` and `after` belong to
            // different aggregates whose lanes run in parallel, so seeing `after` alone can race earlier lanes.
            eventually {
                val positions = subscriptions.runtime?.positions().orEmpty()
                positions.size == read.size * PARTITIONS && positions.all { it.watermark >= ends[it.partition] }
            }

            val inUncheckpointedPartitions = before.filter { partitionOf(it) >= 2 }
            // BOARD resumes from its saved B checkpoints on 0..1 and starts at beginning on 2..3.
            read.getValue(BOARD).assert().containsExactlyInAnyOrderElementsOf(inUncheckpointedPartitions + after)
            // OTHER read incarnation A, so on recreated B it starts at beginning across ALL partitions (no skip on 0..1).
            read.getValue(OTHER).assert().containsExactlyInAnyOrderElementsOf(before + after)
            // NEW_SAGA never read any incarnation: skips 0..1 (where BOARD joined B) to end, reads 2..3 from beginning.
            read.getValue(NEW_SAGA).assert().containsExactlyInAnyOrderElementsOf(inUncheckpointedPartitions + after)
            // OVERRIDE_END explicitly configured `start: end` — starts at end across every partition.
            read.getValue(OVERRIDE_END).assert().containsExactlyInAnyOrderElementsOf(after)
            // Earlier-incarnation warning was logged before the first handler ran.
            warnedBeforeFirstHandle.get().assert().isTrue()
        }

    @Test
    fun `partial unnamed adoption flags only missing subscription-partition pairs and keeps mixed flag on combined refusal`(): Unit =
        runBlocking {
            val incarnations = TopicIncarnations(ORDER_TOPIC, base, checkpoints)
            checkpoints.saveAll(
                CheckpointGroup.of(base),
                listOf(Checkpoint.of(BOARD, 0, 3L), Checkpoint.of(BOARD, 1, 5L), Checkpoint.of(OTHER, 0, 2L)),
            )
            checkpoints.saveAll(CheckpointGroup.of(base, A), listOf(Checkpoint.of(BOARD, 0, 9L)))

            val refusal = assertThrows<UnadoptedCheckpointsException> { incarnations.requireAdopted(A) }
            refusal.mixed.assert().isTrue()
            refusal.checkpoints.map { it.subscription to it.partition }.assert()
                .containsExactlyInAnyOrder(BOARD to 1, OTHER to 0)
            UnadoptedCheckpointsException.of(listOf(refusal)).mixed.assert().isTrue()
            incarnations.earlierReaders(null).assert().isEmpty()
            incarnations.earlierReaders(A).assert().isEmpty()
            incarnations.earlierReaders(B).assert().containsExactly(BOARD)
        }

    @Test
    fun `distinct readers across two earlier incarnations are all reported, and adoption spans every earlier incarnation`(): Unit =
        runBlocking {
            val incarnations = TopicIncarnations(ORDER_TOPIC, base, checkpoints)
            checkpoints.saveAll(
                CheckpointGroup.of(base),
                listOf(Checkpoint.of(BOARD, 0, 1L), Checkpoint.of(OTHER, 0, 2L)),
            )
            checkpoints.saveAll(CheckpointGroup.of(base, A), listOf(Checkpoint.of(BOARD, 0, 4L)))
            checkpoints.saveAll(CheckpointGroup.of(base, B), listOf(Checkpoint.of(OTHER, 0, 7L)))
            checkpoints.saveAll(CheckpointGroup.of(base, C), listOf(Checkpoint.of(NEW_SAGA, 0, 3L)))

            incarnations.requireAdopted(C)
            incarnations.earlierReaders(C).assert().containsExactlyInAnyOrder(BOARD, OTHER)
            incarnations.earlier(C).keys.assert().containsExactly("", A, B)
        }

    private companion object {
        const val A = "incarnation-a"
        const val B = "incarnation-b"
        const val C = "incarnation-c"
        const val OTHER = "Payout.onOrder"
        const val NEW_SAGA = "Audit.onOrder"
        const val OVERRIDE_END = "Ledger.onOrder"
    }
}
