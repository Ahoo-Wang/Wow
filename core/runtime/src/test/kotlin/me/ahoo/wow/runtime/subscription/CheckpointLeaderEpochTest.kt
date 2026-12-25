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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.IntakeIncarnation
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.source.TopicEntries
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.SourceMessage
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * Subscription checkpoint leader epoch persistence and regression detection across restarts and handovers (D500,
 * #9258).
 */
class CheckpointLeaderEpochTest {
    private val group = CheckpointGroup.of(LeaseGroup.of("shop-service", "topic:wow.shop.order.state"), "inc-1")
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()

    private fun entry(sequence: Long, aggregateId: String, leaderEpoch: Int?): SourcedEntry {
        val ref = AggregateType("shop", "order").ref("t", aggregateId)
        val stream = EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "cmd-$sequence",
            requestId = "req-$sequence",
            commandType = "shop.order.Act",
            commitTime = sequence,
            events = listOf(EventRecord("shop.order.Acted", 1, "{}")),
            scope = Scope.NONE,
        )
        return SourcedEntry(LogPosition(0, sequence), stream, null, leaderEpoch = leaderEpoch)
    }

    private fun sourceOf(
        entries: () -> List<SourcedEntry>,
        onError: (Throwable) -> Unit = {},
    ): EntrySource = object : EntrySource {
        override val name: String = "topic wow.shop.order.state"
        override val topic: String = "wow.shop.order.state"

        override fun requirePartition(partition: Int) {
            require(partition == 0) { "Only partition 0." }
        }

        override fun tail(partition: Int, after: Long?): Flow<SourcedEntry> = flow {
            val from = after ?: 0L
            for (item in entries()) {
                if (item.position.sequence > from) {
                    try {
                        emit(item)
                    } catch (failure: Throwable) {
                        onError(failure)
                        throw failure
                    }
                }
            }
            kotlinx.coroutines.awaitCancellation()
        }

        override suspend fun checkpointOf(start: SubscriptionStart, partition: Int): Long = 0L

        override suspend fun retainedFrom(start: SubscriptionStart.At, found: Long, partition: Int): Long = found

        override suspend fun headOf(partition: Int): Long = entries().maxOfOrNull { it.position.sequence } ?: 0L

        override suspend fun offsetsOf(partitions: Collection<Int>): Map<Int, PartitionOffsets> =
            partitions.associateWith { PartitionOffsets.of(0, headOf(it)) }

        override suspend fun partitionOf(ref: AggregateRef): Int = 0

        override fun sourcePosition(entry: SourcedEntry): Long = entry.position.sequence - 1

        override suspend fun retryEntries(parked: ParkedAggregate): Flow<SourcedEntry> = emptyFlow()

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = null
    }

    @Test
    fun `runtime persists leader epoch at the contiguous watermark and advances across leader changes`(): Unit =
        runBlocking {
            val slowGate = CompletableDeferred<Unit>()
            val handled = CopyOnWriteArrayList<Long>()
            val feed = listOf(
                entry(1L, "a-1", leaderEpoch = 2),
                entry(2L, "slow", leaderEpoch = 2),
                entry(3L, "a-2", leaderEpoch = 3),
            )
            val runtime = SubscriptionRuntime(
                group = group,
                source = sourceOf({ feed }),
                checkpoints = checkpoints,
                ledger = ledger,
                subscriptions = listOf(
                    Subscription("board", SubscriptionFilter("shop")) {
                        if (it.ref.id == "slow") slowGate.await()
                        handled += it.position!!.sequence
                    },
                ),
                options = testOptions(checkpointInterval = 5.milliseconds),
            )
            runtime.start(setOf(0))
            // Entry 3 (epoch 3) finishes while entry 2 (epoch 2) is still blocked: watermark stays at (1, epoch 2).
            eventually { 1L in handled && 3L in handled }
            eventually { checkpoints.loadCheckpoint(group, "board", 0) == Checkpoint.of("board", 0, 1L, 2) }

            // Once entry 2 finishes, watermark advances to (3, epoch 3).
            slowGate.complete(Unit)
            eventually { checkpoints.loadCheckpoint(group, "board", 0) == Checkpoint.of("board", 0, 3L, 3) }
            runtime.stop()
            checkpoints.loadCheckpoint(group, "board", 0).assert().isEqualTo(Checkpoint.of("board", 0, 3L, 3))
        }

    @Test
    fun `restarting a subscription rejects a lower leader epoch than persisted without admitting the entry`(): Unit =
        runBlocking {
            checkpoints.saveAll(group, listOf(Checkpoint.of("board", 0, 5L, leaderEpoch = 4)))
            val handled = CopyOnWriteArrayList<Long>()
            val regressed = AtomicReference<LeaderEpochRegressionException?>(null)
            val feed = AtomicReference(listOf(entry(6L, "diverged", leaderEpoch = 3)))
            val runtime = SubscriptionRuntime(
                group = group,
                source = sourceOf(
                    entries = { feed.get() },
                    onError = { if (it is LeaderEpochRegressionException) regressed.compareAndSet(null, it) },
                ),
                checkpoints = checkpoints,
                ledger = ledger,
                subscriptions = listOf(
                    Subscription("board", SubscriptionFilter("shop")) { handled += it.position!!.sequence },
                ),
                options = testOptions(checkpointInterval = 5.milliseconds),
            )
            runtime.start(setOf(0))
            eventually { regressed.get() != null }
            val failure = checkNotNull(regressed.get())
            failure.epoch.assert().isEqualTo(3)
            failure.expected.assert().isEqualTo(4)
            failure.sequence.assert().isEqualTo(6L)
            handled.assert().isEmpty()
            checkpoints.loadCheckpoint(group, "board", 0).assert().isEqualTo(Checkpoint.of("board", 0, 5L, 4))

            // Once the partition delivers records at epoch >= 4, the subscription resumes and advances.
            feed.set(listOf(entry(6L, "valid", leaderEpoch = 4), entry(7L, "newer", leaderEpoch = 5)))
            eventually { checkpoints.loadCheckpoint(group, "board", 0) == Checkpoint.of("board", 0, 7L, 5) }
            handled.assert().containsExactlyInAnyOrder(6L, 7L)
            runtime.stop()
        }

    @Test
    fun `the command intake's start rejects a lower leader epoch than its checkpoint holds (#9787)`(): Unit =
        runBlocking {
            // The intake's runtime keys its checkpoints by its log group; its wrapper keeps them in its own group. The
            // source is this file's stand-in, with a topic as the intake's own (`MessageEntries.commands`) has: the
            // start reads its checkpoint through `loadCheckpoint` as the intake's does (`WorkerStarts`).
            val log = LeaseGroup.of("shop-service", "shop")
            val topics = InMemoryTopics(1).also { it.create(INTAKE_TOPIC, 1) }
            val told = object : PartitionedSource by topics {
                override suspend fun incarnation(topic: String): String = "inc-1"
            }
            val intake = IntakeIncarnation(told, INTAKE_TOPIC, log, checkpoints)
            val own = CheckpointGroup.of(LeaseGroup.of("shop-service", "intake:shop"), "inc-1")
            checkpoints.saveAll(own, listOf(Checkpoint.of("intake", 0, 5L, leaderEpoch = 4)))
            val handled = CopyOnWriteArrayList<Long>()
            val regressed = AtomicReference<LeaderEpochRegressionException?>(null)
            val runtime = SubscriptionRuntime(
                group = CheckpointGroup.of(log),
                source = sourceOf(
                    entries = { listOf(entry(6L, "diverged", leaderEpoch = 3)) },
                    onError = { if (it is LeaderEpochRegressionException) regressed.compareAndSet(null, it) },
                ),
                checkpoints = intake.checkpoints,
                ledger = ledger,
                subscriptions = listOf(
                    Subscription("intake", SubscriptionFilter("shop")) { handled += it.position!!.sequence },
                ),
                options = testOptions(checkpointInterval = 5.milliseconds),
            )
            try {
                runtime.start(setOf(0))
                eventually { regressed.get() != null }
                checkNotNull(regressed.get()).expected.assert().isEqualTo(4)
                handled.assert().isEmpty()
                checkpoints.loadCheckpoint(own, "intake", 0).assert().isEqualTo(Checkpoint.of("intake", 0, 5L, 4))
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `catch-up read of an added subscription enforces persisted leader epoch`(): Unit = runBlocking {
        checkpoints.saveAll(
            group,
            listOf(Checkpoint.of("fast", 0, 10L, leaderEpoch = 5), Checkpoint.of("late", 0, 5L, leaderEpoch = 4)),
        )
        val lateHandled = CopyOnWriteArrayList<Long>()
        val regressed = AtomicReference<LeaderEpochRegressionException?>(null)
        val feed = AtomicReference(listOf(entry(6L, "diverged", leaderEpoch = 2)))
        val runtime = SubscriptionRuntime(
            group = group,
            source = sourceOf(
                entries = { feed.get() },
                onError = { if (it is LeaderEpochRegressionException) regressed.compareAndSet(null, it) },
            ),
            checkpoints = checkpoints,
            ledger = ledger,
            subscriptions = listOf(Subscription("fast", SubscriptionFilter("shop")) {}),
            options = testOptions(checkpointInterval = 5.milliseconds),
        )
        runtime.start(setOf(0))
        runtime.add(Subscription("late", SubscriptionFilter("shop")) { lateHandled += it.position!!.sequence })
        eventually { regressed.get() != null }
        checkNotNull(regressed.get()).let {
            it.subscription.assert().isEqualTo("late")
            it.epoch.assert().isEqualTo(2)
            it.expected.assert().isEqualTo(4)
        }
        lateHandled.assert().isEmpty()
        runtime.stop()
    }

    @Test
    fun `shared ordered saga takeover inherits the lowest member's position and leader epoch`(): Unit = runBlocking {
        checkpoints.saveAll(
            group,
            listOf(
                Checkpoint.of("member-a", 0, 10L, leaderEpoch = 3),
                Checkpoint.of("member-b", 0, 20L, leaderEpoch = 6),
            ),
        )
        val runtime = SubscriptionRuntime(
            group = group,
            source = sourceOf({ emptyList() }),
            checkpoints = checkpoints,
            ledger = ledger,
            subscriptions = listOf(
                Subscription.saga(
                    name = "shared-saga",
                    filter = SubscriptionFilter("shop"),
                    startFrom = StartFrom.BEGINNING,
                    memberNames = listOf("member-a", "member-b"),
                ) { HandledEntry.NOTHING },
            ),
            options = testOptions(checkpointInterval = 1.hours),
        )
        runtime.start(setOf(0))
        checkpoints.loadCheckpoint(group, "shared-saga", 0).assert().isEqualTo(Checkpoint.of("shared-saga", 0, 10L, 3))
        runtime.stop()
    }

    @Test
    fun `TopicEntries propagates SourceMessage leaderEpoch on decoded and undecodable entries`(): Unit = runBlocking {
        val ref = AggregateType("shop", "order").ref("t", "o-1")
        val stateRecord = StateEventRecord(
            ref = ref,
            version = 1,
            commandId = "cmd-1",
            requestId = "req-1",
            commandType = "shop.order.Place",
            commitTime = 100L,
            events = listOf(StateEventPayload("shop.order.Placed", 1, JsonNodeFactory.instance.objectNode())),
            state = null,
            scope = Scope.NONE,
        )
        val stateBytes = EnvelopeCodec.encode(EnvelopeCodec.stateEvent(stateRecord))
        val stateHeaders = mapOf(EnvelopeHeaders.FORMAT to "1", EnvelopeHeaders.KIND to "state-event")
        val stateMsg = SourceMessage.of(
            offset = 0L,
            key = ref.toString(),
            headers = stateHeaders + (EnvelopeHeaders.PARTITIONS to "4"),
            value = stateBytes,
            leaderEpoch = 7,
        )
        val badStateMsg = SourceMessage.of(
            offset = 1L,
            key = ref.toString(),
            headers = stateHeaders, // missing PARTITIONS -> undecodable
            value = stateBytes,
            leaderEpoch = 8,
        )
        val topicSource = singleBatchSource(listOf(stateMsg, badStateMsg))
        val topicEntries = TopicEntries("wow.shop.order.state", topicSource, partitions = 4)
        val readTopic = topicEntries.tail(0, after = null).toList()
        readTopic.map { it.leaderEpoch }.assert().containsExactly(7, 8)
    }

    @Test
    fun `MessageEntries propagates SourceMessage leaderEpoch on decoded and undecodable entries`(): Unit = runBlocking {
        val ref = AggregateType("shop", "order").ref("t", "o-1")
        val wire = ClusterCodec.wire(
            "shop.order.Place",
            Command("cmd-9", "req-cmd", ref, mapOf("note" to "hi")),
        )
        val cmdProduced = CommandMessages.command(wire, 0)
        val cmdMsg = SourceMessage.of(
            offset = 0L,
            key = ref.toString(),
            headers = cmdProduced.headers,
            value = cmdProduced.value,
            leaderEpoch = 9,
        )
        val badCmdMsg = SourceMessage.of(
            offset = 1L,
            key = ref.toString(),
            headers = cmdProduced.headers,
            value = "{not-an-envelope}".toByteArray(),
            leaderEpoch = 10,
        )
        val messageSource = singleBatchSource(listOf(cmdMsg, badCmdMsg))
        val messageEntries = MessageEntries.commands("wow.shop.command", messageSource, partitions = 4)
        val readCmds = messageEntries.tail(0, after = null).toList()
        readCmds.map { it.leaderEpoch }.assert().containsExactly(9, 10)
    }

    @Test
    fun `SourceMessage rejects negative leaderEpoch and preserves equality and text`() {
        val m1 = SourceMessage.of(1L, "k", mapOf("h" to "v"), "body".toByteArray(), leaderEpoch = 3)
        val m2 = SourceMessage.of(1L, "k", mapOf("h" to "v"), "body".toByteArray(), leaderEpoch = 3)
        val m3 = SourceMessage.of(1L, "k", mapOf("h" to "v"), "body".toByteArray(), leaderEpoch = 4)
        m1.assert().isEqualTo(m2)
        m1.hashCode().assert().isEqualTo(m2.hashCode())
        m1.assert().isNotEqualTo(m3)
        m1.toString().assert().contains("leaderEpoch=3")
        assertThrownBy<IllegalArgumentException> {
            SourceMessage.of(1L, "k", emptyMap(), ByteArray(0), leaderEpoch = -1)
        }
    }

    private fun singleBatchSource(messages: List<SourceMessage>): PartitionedSource = object : PartitionedSource {
        override suspend fun partitions(topic: String): List<Int> = listOf(0)
        override suspend fun partitionOf(topic: String, key: String): Int = 0
        override suspend fun offsets(topic: String, partition: Int): PartitionOffsets =
            PartitionOffsets.of(0L, messages.size.toLong())

        override fun read(topic: String, partition: Int, from: Long): Flow<SourceMessage> = flow {
            messages.filter { it.offset >= from }.forEach { emit(it) }
        }

        override fun read(topic: String, partition: Int, from: Long, until: Long): Flow<SourceMessage> = flow {
            messages.filter { it.offset in from until until }.forEach { emit(it) }
        }
    }

    private companion object {
        const val INTAKE_TOPIC = "wow.shop.commands"
    }
}
