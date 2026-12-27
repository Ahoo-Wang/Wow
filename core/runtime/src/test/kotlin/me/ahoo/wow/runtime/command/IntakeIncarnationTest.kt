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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.source.TopicIncarnationException
import me.ahoo.wow.runtime.source.UnadoptedCheckpointsException
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.topicOffsetsWithin
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.transport.BoundedOffsets
import me.ahoo.wow.spi.transport.BoundedOffsetsSource
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceSignal
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The incarnation a context's command intake reads, resolved once, and the checkpoints and reads it gives the intake. */
class IntakeIncarnationTest {
    private val topics = InMemoryTopics(1).also { it.create(TOPIC, 1) }
    private val store = InMemoryCheckpointStore()

    private val told = object : PartitionedSource by topics {
        @Volatile
        var incarnation = A
        val asked = AtomicInteger()

        override suspend fun incarnation(topic: String): String = incarnation.also { asked.incrementAndGet() }
    }

    @Test
    fun `the intake's checkpoints are kept in its own group under its incarnation, resolved once`(): Unit =
        runBlocking {
            val intake = IntakeIncarnation(told, TOPIC, GROUP, store)
            intake.incarnation.assert().isNull()
            intake.checkpoints.saveAll(CheckpointGroup.of(GROUP), listOf(Checkpoint.of(CommandIntake.NAME, 0, 4)))
            intake.checkpoints.saveAll(CheckpointGroup.of(GROUP), listOf(Checkpoint.of(CommandIntake.NAME, 0, 5)))
            intake.checkpoints.loadCheckpoint(CheckpointGroup.of(GROUP), CommandIntake.NAME, 0)?.position
                .assert().isEqualTo(5L)
            intake.checkpoints.list(
                CheckpointGroup.of(GROUP)
            ).assert().containsExactly(Checkpoint.of(CommandIntake.NAME, 0, 5))
            val saved = Checkpoint.of(CommandIntake.NAME, 0, 5)
            intake.checkpoints.list(CheckpointGroup.of(GROUP), CommandIntake.NAME).assert().containsExactly(saved)
            intake.incarnation.assert().isEqualTo(A)
            told.asked.get().assert().isEqualTo(1)
            // In the intake's own group (#8613), never among the log subscriptions' checkpoints.
            store.loadCheckpoint(CheckpointGroup.of(INTAKE, A), CommandIntake.NAME, 0)?.position.assert().isEqualTo(5L)
            store.listByIncarnation(INTAKE).assert().isEqualTo(mapOf(A to listOf(saved)))
            store.listByIncarnation(GROUP).assert().isEmpty()
            // Another group is the store's as it is.
            intake.checkpoints.saveAll(testGroup("other"), listOf(Checkpoint.of(CommandIntake.NAME, 0, 1)))
            store.loadCheckpoint(testGroup("other"), CommandIntake.NAME, 0)?.position.assert().isEqualTo(1L)
            intake.entries(1, Observer.NONE).incarnation.assert().isEqualTo(A)
        }

    @Test
    fun `the intake's checkpoints by incarnation are its own group's, never the log subscriptions'`(): Unit =
        runBlocking {
            val log = Checkpoint.of("wow.snapshot", 0, 4)
            store.saveAll(CheckpointGroup.of(GROUP), listOf(log))
            val earlier = Checkpoint.of(CommandIntake.NAME, 0, 9)
            store.saveAll(CheckpointGroup.of(INTAKE, B), listOf(earlier))
            val intake = IntakeIncarnation(told, TOPIC, GROUP, store)
            val now = Checkpoint.of(CommandIntake.NAME, 0, 5)
            intake.checkpoints.saveAll(CheckpointGroup.of(GROUP), listOf(now))
            intake.checkpoints.listByIncarnation(GROUP).assert()
                .isEqualTo(mapOf(A to listOf(now), B to listOf(earlier)))
            // Another group is the store's as it is.
            val other = testGroup("other")
            store.saveAll(other, listOf(log))
            intake.checkpoints.listByIncarnation(other.group).assert().isEqualTo(mapOf("" to listOf(log)))
        }

    @Test
    fun `the intake's checkpoints keep their leader epoch, and a save at a lower epoch is fenced`(): Unit = runBlocking {
        val intake = IntakeIncarnation(told, TOPIC, GROUP, store)
        val log = CheckpointGroup.of(GROUP)
        intake.checkpoints.saveAll(log, listOf(Checkpoint.of(CommandIntake.NAME, 0, 500, leaderEpoch = 7)))
        val kept = Checkpoint.of(CommandIntake.NAME, 0, 500, leaderEpoch = 7)
        intake.checkpoints.loadCheckpoint(log, CommandIntake.NAME, 0).assert().isEqualTo(kept)
        // A stale replica's offset after an unclean election: ahead, at a lower epoch.
        intake.checkpoints.saveAll(log, listOf(Checkpoint.of(CommandIntake.NAME, 0, 600, leaderEpoch = 6)))
        intake.checkpoints.loadCheckpoint(log, CommandIntake.NAME, 0).assert().isEqualTo(kept)
        intake.checkpoints.saveAll(log, listOf(Checkpoint.of(CommandIntake.NAME, 0, 700, leaderEpoch = 8)))
        val moved = Checkpoint.of(CommandIntake.NAME, 0, 700, leaderEpoch = 8)
        store.loadCheckpoint(CheckpointGroup.of(INTAKE, A), CommandIntake.NAME, 0).assert().isEqualTo(moved)
    }

    @Test
    fun `the intake's first checkpoint is stored in its own group under its incarnation, and the standing one answered`():
        Unit = runBlocking {
        val intake = IntakeIncarnation(told, TOPIC, GROUP, store)
        val log = CheckpointGroup.of(GROUP)
        val first = Checkpoint.of(CommandIntake.NAME, 0, 5, leaderEpoch = 7)
        intake.checkpoints.begin(log, listOf(first)).assert().containsExactly(first)
        intake.checkpoints.begin(log, listOf(Checkpoint.of(CommandIntake.NAME, 0, 9))).assert().containsExactly(first)
        store.list(CheckpointGroup.of(INTAKE, A)).assert().containsExactly(first)
        store.list(log).assert().isEmpty()
        // Another group is the store's as it is.
        intake.checkpoints.begin(testGroup("other"), listOf(first)).assert().containsExactly(first)
        store.list(testGroup("other")).assert().containsExactly(first)
    }

    @Test
    fun `a read of the command topic created again is refused, and one of a source that tells none is not checked`():
        Unit = runBlocking {
        val intake = IntakeIncarnation(told, TOPIC, GROUP, store)
        intake.resolve().assert().isEqualTo(A)
        intake.guarded.read(TOPIC, 0, ReadPosition.First.of(), 0).toList().assert().isEmpty()
        // The new incarnation holds a command at the offset read: a read placed in it would end with it.
        topics.send(TOPIC, listOf(TopicMessage.of("k", byteArrayOf(1), 0)))
        told.incarnation = B
        assertThrownBy<TopicIncarnationException> {
            runBlocking { intake.guarded.read(TOPIC, 0, ReadPosition.First.of(), 1).toList() }
        }
            .hasMessageContaining("incarnation $B now").hasMessageContaining("join $B, when its node starts again.")
        intake.resolve().assert().isEqualTo(A)

        // Bounded read spanning a recreation through the intake's guard refuses with the intake's wording.
        told.incarnation = A
        val spanning = object : PartitionedSource by told {
            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?) =
                kotlinx.coroutines.flow.flow {
                    told.incarnation = B
                    topics.read(topic, partition, from, until).collect { emit(it) }
                }
        }
        val spanningIntake = IntakeIncarnation(spanning, TOPIC, GROUP, store)
        spanningIntake.resolve().assert().isEqualTo(A)
        assertThrownBy<TopicIncarnationException> {
            runBlocking { spanningIntake.guarded.read(TOPIC, 0, ReadPosition.First.of(), 1).toList() }
        }
            .hasMessageContaining("incarnation $B now").hasMessageContaining("join $B, when its node starts again.")

        val untold = IntakeIncarnation(topics, TOPIC, GROUP, store)
        untold.checkpoints.saveAll(CheckpointGroup.of(GROUP), listOf(Checkpoint.of(CommandIntake.NAME, 1, 2)))
        untold.incarnation.assert().isNull()
        // A source that tells none: the intake's group under no incarnation, still not the log's (#8613).
        store.loadCheckpoint(CheckpointGroup.of(INTAKE), CommandIntake.NAME, 1)?.position.assert().isEqualTo(2L)
        store.list(CheckpointGroup.of(GROUP)).assert().isEmpty()
        untold.guarded.offsets(TOPIC, 0).end.assert().isEqualTo(1L)
    }

    @Test
    fun `the intake's checkpoints of no incarnation refuse it before it reads, at its node's start and at its first read`():
        Unit = runBlocking {
        // An intake checkpoint of no incarnation in its own group, beside a log subscription's own under the context's
        // log group (#8064).
        store.saveAll(CheckpointGroup.of(INTAKE), listOf(Checkpoint.of(CommandIntake.LEDGER_NAME, 0, 3)))
        store.saveAll(CheckpointGroup.of(GROUP), listOf(Checkpoint.of("wow.snapshot", 0, 4)))

        IntakeIncarnation.unadoptedAtStart(told, TOPIC, GROUP, store)!!.message.assert()
            .contains("1 checkpoints of its subscriptions (${CommandIntake.LEDGER_NAME})")
            .contains("service 'stock-service' and group 'intake:stock'")
            .doesNotContain("wow.snapshot")
        // Unreadable at the start: nothing refused then, for the first read to judge.
        val away = object : PartitionedSource by told {
            override suspend fun incarnation(topic: String): String = error("The broker does not answer.")
        }
        IntakeIncarnation.unadoptedAtStart(away, TOPIC, GROUP, store).assert().isNull()

        val intake = IntakeIncarnation(told, TOPIC, GROUP, store)
        assertThrownBy<UnadoptedCheckpointsException> {
            runBlocking { intake.checkpoints.loadCheckpoint(CheckpointGroup.of(GROUP), CommandIntake.NAME, 0) }
        }
        // Nothing resolved nor saved: each read asks again until the operator decides.
        intake.incarnation.assert().isNull()
        store.list(
            CheckpointGroup.of(INTAKE)
        ).map { it.subscription }.assert().containsExactly(CommandIntake.LEDGER_NAME)
        store.list(CheckpointGroup.of(GROUP)).map { it.subscription }.assert().containsExactly("wow.snapshot")
        assertThrownBy<UnadoptedCheckpointsException> { runBlocking { intake.resolve() } }
        told.asked.get().assert().isEqualTo(3)
    }

    @Test
    fun `the log subscriptions' own checkpoints under the context's log group do not refuse the intake`(): Unit =
        runBlocking {
            store.saveAll(
                CheckpointGroup.of(GROUP),
                listOf(Checkpoint.of("wow.snapshot", 0, 4), Checkpoint.of("Board.onOrder", 1, 5)),
            )
            IntakeIncarnation.unadoptedAtStart(told, TOPIC, GROUP, store).assert().isNull()
            IntakeIncarnation(told, TOPIC, GROUP, store).resolve().assert().isEqualTo(A)
        }

    @Test
    fun `an intake that reads nothing is not refused and does not touch the broker`(): Unit =
        runBlocking {
            // A node that takes no commands, whose command topic the ledger cannot read: its intake has no
            // subscription, so resolve, read, and offsets must not touch a missing broker topic (#10655).
            store.saveAll(CheckpointGroup.of(INTAKE), listOf(Checkpoint.of(CommandIntake.NAME, 0, 3)))
            val unreachable = object : PartitionedSource by topics {
                override suspend fun incarnation(topic: String): String =
                    error("Topic $topic does not exist on the broker.")

                override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                    error("Must not read $topic when reads() is false.")

                override suspend fun offsets(topic: String, partition: Int): PartitionOffsets =
                    error("Must not query offsets of $topic when reads() is false.")

                override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> =
                    error("Must not query offsets of $topic when reads() is false.")
            }
            val intake = IntakeIncarnation(unreachable, TOPIC, GROUP, store).also { it.reads = { false } }
            intake.resolve().assert().isNull()
            intake.incarnation.assert().isNull()
            store.listByIncarnation(INTAKE).keys.assert().containsExactly("")
            intake.guarded.offsets(TOPIC, 0).assert().isEqualTo(PartitionOffsets.of(0L, 0L))
            intake.guarded.offsets(TOPIC, listOf(0)).assert().isEqualTo(mapOf(0 to PartitionOffsets.of(0L, 0L)))
            withTimeoutOrNull(20.milliseconds) {
                intake.guarded.read(TOPIC, 0, ReadPosition.First.of()).first()
            }.assert().isNull()
            // services() maps the log group name to the intake group without touching the broker, forwarding others.
            store.saveAll(
                CheckpointGroup.of(LeaseGroup.of("other-svc", "other-group")),
                listOf(Checkpoint.of("s", 0, 1)),
            )
            intake.checkpoints.services(GROUP.name).assert().containsExactly(INTAKE.service)
            intake.checkpoints.services("other-group").assert().containsExactly("other-svc")
        }

    @Test
    fun `an intake over a source that bounds its partitions itself does so too, and asks nothing while it is idle`():
        Unit = runBlocking {
        val held = PartitionOffsets.of(0, 3)
        val asked = CopyOnWriteArrayList<Collection<Int>>()
        val bounded = object : PartitionedSource by told, BoundedOffsetsSource {
            override suspend fun offsetsWithin(
                topic: String,
                partitions: Collection<Int>,
                timeout: Duration,
            ): BoundedOffsets {
                asked += partitions
                return BoundedOffsets(partitions.associateWith { held })
            }

            override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> =
                error("Asked for its partitions without a bound.")
        }
        val both = listOf(0, 1)
        val intake = IntakeIncarnation(bounded, TOPIC, GROUP, store).also { it.reads = { false } }

        val idle = topicOffsetsWithin(TOPIC, intake.guarded, both, 5.seconds)
        idle.offsets.assert().isEqualTo(both.associateWith { PartitionOffsets.of(0, 0) })
        idle.failure.assert().isNull()
        asked.assert().isEmpty()
        told.asked.get().assert().isEqualTo(0)

        intake.reads = { true }
        val read = topicOffsetsWithin(TOPIC, intake.guarded, both, 5.seconds)
        read.offsets.assert().isEqualTo(both.associateWith { held })
        read.failure.assert().isNull()
        asked.assert().containsExactly(both)

        // Created again: the whole topic is refused, its partitions not asked for.
        told.incarnation = B
        val refused = topicOffsetsWithin(TOPIC, intake.guarded, both, 5.seconds)
        refused.offsets.assert().isEmpty()
        refused.failure.assert().isInstanceOf(TopicIncarnationException::class.java)
        refused.failure!!.message.assert().contains("join $B, when its node starts again.")
        asked.size.assert().isEqualTo(1)
    }

    @Test
    fun `an intake over a source that does not bound its partitions itself is not taken for one that does`() {
        (IntakeIncarnation(told, TOPIC, GROUP, store).guarded is BoundedOffsetsSource).assert().isFalse()
    }

    private companion object {
        const val TOPIC = "test.wow.stock.commands"
        val GROUP = LeaseGroup.of("stock-service", "stock")

        /** The intake's own group (#8613): `intake:<context>` beside the log group `<context>`. */
        val INTAKE = LeaseGroup.of("stock-service", "intake:stock")
        const val A = "incarnation-a"
        const val B = "incarnation-b"
    }
}
