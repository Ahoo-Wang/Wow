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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.transport.PartitionedSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #8064: checkpoints a topic's readers keep under no incarnation, while the topic names one and they keep none under
 * any of its incarnations, refuse the readers before any of them reads; every other store reads as before.
 */
class UnadoptedCheckpointsTest : TopicSubscriptionsFixtures() {
    private val store = InMemoryCheckpointStore()
    private val base = LeaseGroup.of(SERVICE, "topic:$ORDER_TOPIC")
    private val incarnations = TopicIncarnations(ORDER_TOPIC, base, store)

    /** The checkpoints kept for the topic's readers while the broker told no topic id, under no incarnation. */
    private suspend fun keptByPreRelease(store: CheckpointStore = this.store) {
        store.saveAll(
            CheckpointGroup.of(base),
            listOf(Checkpoint.of(BOARD, 0, 3), Checkpoint.of(BOARD, 1, 5), Checkpoint.of(OTHER, 0, 2)),
        )
    }

    @Test
    fun `checkpoints of no incarnation and none under any incarnation are refused, by topic, count and readers`(): Unit =
        runBlocking {
            keptByPreRelease()
            incarnations.unadopted(A).map { it.subscription }.assert().containsExactlyInAnyOrder(BOARD, BOARD, OTHER)

            val refusal = assertThrows<UnadoptedCheckpointsException> { incarnations.requireAdopted(A) }
            refusal.topic.assert().isEqualTo(ORDER_TOPIC)
            refusal.group.assert().isEqualTo(base)
            refusal.incarnation.assert().isEqualTo(A)
            refusal.checkpoints.size.assert().isEqualTo(3)
            refusal.refused.assert().containsExactly(refusal)
            refusal.adopted.assert().isEqualTo(CheckpointGroup.of(base, A))
            refusal.message.assert().isEqualTo(
                "Topic $ORDER_TOPIC is its incarnation $A, and 3 checkpoints of its subscriptions ($BOARD, $OTHER) " +
                    "are kept in group ${base.display} under no incarnation, none under any incarnation of the topic: " +
                    "the statements for a topic take service '$SERVICE' and group 'topic:$ORDER_TOPIC', and the " +
                    "stamp's incarnation '$A'. A broker that told no topic id then saved them. Nothing tells whether " +
                    "a topic was created again since, so none of its subscriptions starts on them. With every node of " +
                    "the service stopped, one of three ways for each group (Kafka, Checkpoints of no incarnation, " +
                    "operate/kafka#checkpoints-of-no-incarnation): 1. adopt them, only if the topic was never created " +
                    "again since and every node of the service and of the topic's publishers stopped cleanly after " +
                    "the subscriptions caught up (backlog 0, parked 0): the stamp moves them to the incarnation named, " +
                    "and each subscription goes on from its own; 2. read from each subscription's start: delete them " +
                    "with the page's statement, and each subscription reads the topic from where it starts: for a " +
                    "saga of another service's stream its beginning, but the end of a partition another subscription " +
                    "has a checkpoint of under the topic's id, for an intake (wow.commands) the commands the topic " +
                    "retains, and for a ledger-only intake (wow.ledger.commands) the topic's end (check the failure " +
                    "ledger afterwards and give again any operator action that is missing); 3. start at the end: " +
                    "delete them, and wow.subscriptions.[<context>.<name>].start set to end starts that subscription " +
                    "at the topic's end.",
            )
            // What the check reads, it never writes.
            store.list(
                CheckpointGroup.of(base)
            ).map { it.subscription }.assert().containsExactlyInAnyOrder(BOARD, BOARD, OTHER)
        }

    @Test
    fun `a source that tells no incarnation is not checked, its checkpoints being the lease group's own`(): Unit =
        runBlocking {
            keptByPreRelease()
            incarnations.unadopted(null).assert().isEmpty()
            incarnations.requireAdopted(null)
        }

    @Test
    fun `an empty store is not refused`(): Unit = runBlocking {
        incarnations.unadopted(A).assert().isEmpty()
        incarnations.requireAdopted(A)
    }

    @Test
    fun `checkpoints under no incarnation never count as adopted, nor their readers as earlier ones, whatever is kept beside them`(): Unit =
        runBlocking {
            keptByPreRelease()
            val unnamed = setOf(BOARD to 0, BOARD to 1, OTHER to 0)
            suspend fun refused(current: String, mixed: Boolean) {
                val refusal = assertThrows<UnadoptedCheckpointsException> { incarnations.requireAdopted(current) }
                refusal.checkpoints.map { it.subscription to it.partition }.toSet().assert().isEqualTo(unnamed)
                refusal.mixed.assert().isEqualTo(mixed)
            }
            // Alone: they adopt nothing, themselves least of all, and tell of no topic read before.
            refused(A, mixed = false)
            incarnations.earlierReaders(A).assert().isEmpty()

            // Beside an incarnation whose checkpoints are of another partition and another reader, both now and when
            // the topic is created again, its new incarnation without any checkpoint: refused all the same.
            store.saveAll(
                incarnations.groupOf(A),
                listOf(Checkpoint.of(BOARD, 2, 9), Checkpoint.of(THIRD, 0, 9)),
            )
            refused(A, mixed = true)
            refused(B, mixed = true)
            incarnations.earlierReaders(A).assert().isEmpty()
            // OTHER read under no incarnation alone: nothing tells which topic that was.
            incarnations.earlierReaders(B).assert().containsExactlyInAnyOrder(BOARD, THIRD)

            // They are told apart as what they are: kept, under the empty name.
            incarnations.earlier(B).mapValues { (_, kept) -> kept.map { it.subscription to it.partition }.toSet() }
                .assert().isEqualTo(mapOf("" to unnamed, A to setOf(BOARD to 2, THIRD to 0)))
        }

    @Test
    fun `checkpoints covered under the current incarnation are not refused, while missing reader partitions are`(): Unit =
        runBlocking {
            keptByPreRelease()
            // Partial adoption: BOARD(0) is covered, BOARD(1) and OTHER(0) remain unadopted (#8086).
            store.saveAll(incarnations.groupOf(A), listOf(Checkpoint.of(BOARD, 0, 9)))
            incarnations.unadopted(A).map { it.subscription to it.partition }.assert()
                .containsExactlyInAnyOrder(BOARD to 1, OTHER to 0)
            // Once every unnamed (subscription, partition) has a named checkpoint, nothing is refused.
            store.saveAll(incarnations.groupOf(A), listOf(Checkpoint.of(BOARD, 1, 9), Checkpoint.of(OTHER, 0, 9)))
            incarnations.unadopted(A).assert().isEmpty()
        }

    @Test
    fun `checkpoints covered under an earlier incarnation are not refused, and the topic created again reads from start`(): Unit =
        runBlocking {
            keptByPreRelease()
            store.saveAll(
                incarnations.groupOf(A),
                listOf(Checkpoint.of(BOARD, 0, 9), Checkpoint.of(BOARD, 1, 9), Checkpoint.of(OTHER, 0, 9)),
            )
            // Created again: incarnation B's group is empty, and every unnamed (subscription, partition) was read in A.
            incarnations.unadopted(B).assert().isEmpty()
            incarnations.earlier(B).keys.assert().containsExactlyInAnyOrder("", A)
        }

    @Test
    fun `of the intake's group, the log subscriptions' own checkpoints are not the intake's, and are not refused`(): Unit =
        runBlocking {
            val readers = setOf(CommandIntake.NAME, CommandIntake.LEDGER_NAME)
            val intake = TopicIncarnations(COMMANDS, LOG_GROUP, store, readers)
            // The log subscriptions keep their checkpoints in the log group under no incarnation.
            store.saveAll(
                CheckpointGroup.of(LOG_GROUP),
                listOf(Checkpoint.of(BOARD, 0, 3), Checkpoint.of("wow.snapshot", 0, 4)),
            )
            intake.unadopted(A).assert().isEmpty()

            store.saveAll(CheckpointGroup.of(LOG_GROUP), listOf(Checkpoint.of(CommandIntake.LEDGER_NAME, 0, 6)))
            intake.unadopted(A).assert().containsExactly(Checkpoint.of(CommandIntake.LEDGER_NAME, 0, 6))
            assertThrows<UnadoptedCheckpointsException> { intake.requireAdopted(A) }.message.assert()
                .contains("1 checkpoints of its subscriptions (${CommandIntake.LEDGER_NAME})")
                .contains(
                    "for a ledger-only intake (${CommandIntake.LEDGER_NAME}) the topic's end (check the failure " +
                        "ledger afterwards and give again any operator action that is missing)",
                )
                .doesNotContain(BOARD).doesNotContain("wow.snapshot")
        }

    @Test
    fun `at a node's start, an incarnation or checkpoints that cannot be read now refuse nothing`(): Unit =
        runBlocking {
            keptByPreRelease()
            incarnations.unadoptedAtStart { error("The broker does not answer.") }.assert().isNull()
            val away = object : CheckpointStore by store {
                override suspend fun listByIncarnation(group: LeaseGroup): Map<String, List<Checkpoint>> =
                    error("The store does not answer.")
            }
            TopicIncarnations(ORDER_TOPIC, base, away).unadoptedAtStart { A }.assert().isNull()
            incarnations.unadoptedAtStart { null }.assert().isNull()
            // A start cancelled while it asks is cancelled, not taken for a source that cannot be read.
            assertThrows<CancellationException> {
                runBlocking { incarnations.unadoptedAtStart { throw CancellationException("The start is stopped.") } }
            }

            incarnations.unadoptedAtStart { A }!!.checkpoints.size.assert().isEqualTo(3)
        }

    @Test
    fun `the checkpoints of a subscription that no longer reads the topic count on neither side`(): Unit =
        runBlocking {
            // A pre-release's reader, removed in this upgrade, kept checkpoints under no incarnation: the board, which
            // reads the topic now, has none anywhere, and reads it from its start as on main.
            store.saveAll(CheckpointGroup.of(base), listOf(Checkpoint.of(OTHER, 0, 2)))
            incarnations.unadopted(A, setOf(BOARD)).assert().isEmpty()
            incarnations.requireAdopted(A, setOf(BOARD))
            // The removed reader's checkpoint under the incarnation does not make the board's unnamed ones adopted.
            store.saveAll(CheckpointGroup.of(base), listOf(Checkpoint.of(BOARD, 0, 3)))
            store.saveAll(incarnations.groupOf(A), listOf(Checkpoint.of(OTHER, 0, 9)))
            incarnations.unadopted(A, setOf(BOARD)).assert().containsExactly(Checkpoint.of(BOARD, 0, 3))
            // Even when all readers are checked, BOARD(0) is still unadopted while OTHER(0) is covered (#8086).
            incarnations.unadopted(A).assert().containsExactly(Checkpoint.of(BOARD, 0, 3))
        }

    @Test
    fun `the topic's join is held back while refused, no handler running, and goes on from the start once deleted`(): Unit =
        runBlocking {
            topics.publish(*(1..6).map { orderRecord("o-$it", 1) }.toTypedArray())
            var deleted = false
            val kept = object : CheckpointStore by checkpoints {
                override suspend fun listByIncarnation(group: LeaseGroup): Map<String, List<Checkpoint>> =
                    checkpoints.listByIncarnation(group).filterKeys { !deleted || it.isNotEmpty() }
            }
            keptByPreRelease(checkpoints)
            val named = object : PartitionedSource by topics {
                override suspend fun incarnation(topic: String): String = A
            }
            val saga = Subscription(BOARD, SubscriptionFilter(ORDER.context, setOf(ORDER.name)), StartFrom.JOIN) {
                handled.record(it)
            }
            val subscriptions = TopicSubscriptions(
                service = SERVICE,
                topic = ORDER_TOPIC,
                node = "node-1",
                addressOf = { "node-1.internal:9090" },
                source = named,
                checkpoints = kept,
                leases = leases,
                ledger = ledger,
                subscriptions = listOf(saga),
                options = testOptions(),
                cluster = fastOptions(),
            ).also { started += it }

            subscriptions.unadoptedAtStart().assert().isNotNull()
            subscriptions.start()
            eventually { subscriptions.lastJoinFailure is UnadoptedCheckpointsException }
            eventually { subscriptions.joinFailures >= 2 }
            subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)
            subscriptions.runtime.assert().isNull()
            handled.size.assert().isZero()
            checkpoints.list(CheckpointGroup.of(base, A)).assert().isEmpty()

            // The operator deletes them: the join goes on, each reader from where it starts.
            deleted = true
            subscriptions.awaitStarted()
            eventually { handled.size == 6 }
            subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.READING)
        }

    @Test
    fun `a topic whose readers still have unadopted partitions beside named ones refuses until they are decided`(): Unit =
        runBlocking {
            // Before: twelve aggregates, kept by both readers at each partition's end under no incarnation; then the
            // board started on this version in partitions 0 and 1 alone, keeping checkpoints of incarnation A there.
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
            val named = object : PartitionedSource by topics {
                override suspend fun incarnation(topic: String): String = A
            }
            val read = mapOf(BOARD to CopyOnWriteArrayList<String>(), OTHER to CopyOnWriteArrayList<String>())
            val readers = read.keys.map { name ->
                Subscription(name, SubscriptionFilter(ORDER.context, setOf(ORDER.name)), StartFrom.JOIN) {
                    read.getValue(name) += it.ref.id
                }
            }
            val subscriptions = TopicSubscriptions(
                service = SERVICE,
                topic = ORDER_TOPIC,
                node = "node-1",
                addressOf = { "node-1.internal:9090" },
                source = named,
                checkpoints = checkpoints,
                leases = leases,
                ledger = ledger,
                subscriptions = readers,
                options = testOptions(),
                cluster = fastOptions(),
            ).also { started += it }

            // #8086: BOARD(2..3) and OTHER(0..3) are unadopted, so the join refuses before any handler runs.
            val refusal = subscriptions.unadoptedAtStart()
            refusal.assert().isNotNull()
            refusal!!.mixed.assert().isTrue()
            refusal.checkpoints.size.assert().isEqualTo(6)
            subscriptions.start()
            eventually { subscriptions.lastJoinFailure is UnadoptedCheckpointsException }
            subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)
            read.getValue(BOARD).assert().isEmpty()
            read.getValue(OTHER).assert().isEmpty()
        }

    private companion object {
        const val A = "incarnation-a"
        const val B = "incarnation-b"
        const val OTHER = "Payout.onOrder"
        const val THIRD = "Audit.onOrder"
        const val COMMANDS = "wow.sales.commands"
        val LOG_GROUP = LeaseGroup.of(SERVICE, "sales")
    }
}
