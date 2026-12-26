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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.command.Reserve
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.TrimmedStart
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceSignal
import me.ahoo.wow.spi.transport.TruncatedPartitionException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verifies runtime [ReadPosition] propagation (epoch with incarnation, stripped without incarnation, shared-tail
 * precedence), emptied-partition [SourceGap] checkpointing, [AdvancedTo] epoch persistence, and exact `fromPosition`
 * parked-retry checks (compaction / gap -> `skipOnly`).
 */
class TypedReadPositionAndCompactionTest {
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    @AfterEach
    fun stop(): Unit = runBlocking { started.forEach { it.stop() } }

    @Test
    fun `runtime passes leaderEpoch to source only when topic reports an incarnation, across restart and catch-up`():
        Unit = runBlocking {
        val topics = InMemoryTopics(1).also { it.create(ORDER_TOPIC, 1) }
        topics.setLeaderEpoch(ORDER_TOPIC, 0, 4)
        topics.publish(orderRecord("o-1", 1), orderRecord("o-2", 1))

        val seenWithIncarnation = CopyOnWriteArrayList<ReadPosition>()
        val recordingIncarnation = object : PartitionedSource by topics {
            override suspend fun incarnation(topic: String): String = "inc-1"

            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> {
                if (until == null) seenWithIncarnation += from
                return topics.read(topic, partition, from, until)
            }
        }
        val checkpoints = InMemoryCheckpointStore()
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "topic:$ORDER_TOPIC"), "inc-1")
        val handled = CopyOnWriteArrayList<String>()
        val sub = Subscription("board", SubscriptionFilter("sales"), StartFrom.BEGINNING) {
            handled += it.stream.ref.id
        }

        // First run: brand-new subscription starts with First(0), reads epoch 4, saves checkpoint (2, epoch=4).
        val firstRun = SubscriptionRuntime(
            group,
            TopicEntries(ORDER_TOPIC, recordingIncarnation, 1, incarnation = "inc-1"),
            checkpoints,
            InMemoryFailureLedger(),
            listOf(sub),
            testOptions(),
        ).also { started += it }
        firstRun.start(setOf(0))
        eventually { checkpoints.loadCheckpoint(group, "board", 0)?.position == 2L }
        firstRun.stop()
        checkpoints.loadCheckpoint(group, "board", 0)?.leaderEpoch.assert().isEqualTo(4)
        seenWithIncarnation.first().assert().isEqualTo(ReadPosition.First.of(0L))

        // Restart with incarnation: passes Resume(2, leaderEpoch = 4).
        seenWithIncarnation.clear()
        val secondRun = SubscriptionRuntime(
            group,
            TopicEntries(ORDER_TOPIC, recordingIncarnation, 1, incarnation = "inc-1"),
            checkpoints,
            InMemoryFailureLedger(),
            listOf(sub),
            testOptions(),
        ).also { started += it }
        secondRun.start(setOf(0))
        eventually { seenWithIncarnation.isNotEmpty() }
        secondRun.stop()
        seenWithIncarnation.first().assert().isEqualTo(ReadPosition.Resume.of(2L, leaderEpoch = 4))

        // Restart WITHOUT incarnation: leaderEpoch MUST be stripped to null to avoid broker stall.
        val seenWithoutIncarnation = CopyOnWriteArrayList<ReadPosition>()
        val recordingNoIncarnation = object : PartitionedSource by topics {
            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> {
                if (until == null) seenWithoutIncarnation += from
                return topics.read(topic, partition, from, until)
            }
        }
        val thirdRun = SubscriptionRuntime(
            group,
            TopicEntries(ORDER_TOPIC, recordingNoIncarnation, 1, incarnation = null),
            checkpoints,
            InMemoryFailureLedger(),
            listOf(sub),
            testOptions(),
        ).also { started += it }
        thirdRun.start(setOf(0))
        eventually { seenWithoutIncarnation.isNotEmpty() }
        thirdRun.stop()
        seenWithoutIncarnation.first().assert().isEqualTo(ReadPosition.Resume.of(2L, leaderEpoch = null))
    }

    @Test
    fun `shared tail uses Resume when any joined worker at head is resuming, and persists AdvancedTo epoch`(): Unit =
        runBlocking {
            val topics = InMemoryTopics(1).also { it.create(ORDER_TOPIC, 1) }
            topics.setLeaderEpoch(ORDER_TOPIC, 0, 3)
            topics.publish(orderRecord("o-1", 1))
            topics.setLeaderEpoch(ORDER_TOPIC, 0, 5)
            topics.advanceEmpty(ORDER_TOPIC, 0, count = 2L)

            val seenPositions = CopyOnWriteArrayList<ReadPosition>()
            val source = object : PartitionedSource by topics {
                override suspend fun incarnation(topic: String): String = "inc-1"

                override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> {
                    if (until == null) seenPositions += from
                    return topics.read(topic, partition, from, until)
                }
            }
            val checkpoints = InMemoryCheckpointStore()
            val group = CheckpointGroup.of(LeaseGroup.of("svc", "topic:$ORDER_TOPIC"), "inc-1")
            // Worker A resumes at (1, epoch=3); Worker B starts fresh at First(1) after retaining 0..1.
            topics.retain(ORDER_TOPIC, 0, 1L)
            checkpoints.saveAll(group, listOf(Checkpoint.of("resuming", 0, 1L, leaderEpoch = 3)))
            val resuming = Subscription("resuming", SubscriptionFilter("sales"), StartFrom.BEGINNING) {}
            val brandNew = Subscription("brand-new", SubscriptionFilter("sales"), StartFrom.BEGINNING) {}
            val runtime = SubscriptionRuntime(
                group,
                TopicEntries(ORDER_TOPIC, source, 1, incarnation = "inc-1"),
                checkpoints,
                InMemoryFailureLedger(),
                listOf(resuming, brandNew),
                testOptions(),
            ).also { started += it }
            runtime.start(setOf(0))
            // Both workers advance past the 2 empty offsets (1 -> 3) via AdvancedTo(3, leaderEpoch=5) and save it!
            eventually {
                checkpoints.loadCheckpoint(group, "resuming", 0)?.position == 3L &&
                    checkpoints.loadCheckpoint(group, "brand-new", 0)?.position == 3L
            }
            seenPositions.assert().contains(ReadPosition.Resume.of(1L, leaderEpoch = 3))
            seenPositions.assert().contains(ReadPosition.First.of(1L))
            checkpoints.loadCheckpoint(group, "resuming", 0)?.leaderEpoch.assert().isEqualTo(5)
            checkpoints.loadCheckpoint(group, "brand-new", 0)?.leaderEpoch.assert().isEqualTo(5)
        }

    @Test
    fun `emptied partition EARLIEST skip advances and persists checkpoint without emitting TrimmedStart`(): Unit =
        runBlocking {
            val topics = InMemoryTopics(1, OffsetGapPolicy.EARLIEST).also { it.create(ORDER_TOPIC, 1) }
            repeat(5) { topics.publish(orderRecord("o-$it", 1)) }
            topics.retain(ORDER_TOPIC, 0, 5L) // Partition is now completely empty: start == end == 5!

            val checkpoints = InMemoryCheckpointStore()
            val group = CheckpointGroup.of(LeaseGroup.of("svc", "topic:$ORDER_TOPIC"))
            checkpoints.saveAll(group, listOf(Checkpoint.of("board", 0, 0L)))
            val observed = CopyOnWriteArrayList<ObservedEvent>()
            val observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    observed += event
                }
            }
            val sub = Subscription("board", SubscriptionFilter("sales"), StartFrom.BEGINNING) {}
            val runtime = SubscriptionRuntime(
                group,
                TopicEntries(ORDER_TOPIC, topics, 1, observer),
                checkpoints,
                InMemoryFailureLedger(),
                listOf(sub),
                testOptions(),
            ).also { started += it }
            runtime.start(setOf(0))
            eventually { checkpoints.loadCheckpoint(group, "board", 0)?.position == 5L }
            observed.filterIsInstance<TrimmedStart>().assert().isEmpty()
        }

    @Test
    fun `compacted parked state-topic record marks the park skipOnly instead of silently skipping the version`(): Unit =
        runBlocking {
            val topics = InMemoryTopics(1).also { it.create(ORDER_TOPIC, 1) }
            val ref = order("o-compact")
            val failV1 = AtomicBoolean(true)
            val handled = CopyOnWriteArrayList<Int>()
            val sub = Subscription("board", SubscriptionFilter("sales"), StartFrom.BEGINNING) { entry ->
                if (entry.stream.ref == ref && entry.stream.version == 1 && failV1.get()) {
                    error("transient failure on v1")
                }
                handled += entry.stream.version
            }
            val ledger = InMemoryFailureLedger()
            val subId = SubscriptionId("sales", "board")
            val group = CheckpointGroup.of(LeaseGroup.of("svc", "topic:$ORDER_TOPIC"))
            val runtime = SubscriptionRuntime(
                group,
                TopicEntries(ORDER_TOPIC, topics, 1),
                InMemoryCheckpointStore(),
                ledger,
                listOf(sub),
                testOptions(),
            ).also { started += it }
            runtime.start(setOf(0))

            topics.publish(orderRecord("o-compact", 1), orderRecord("o-compact", 2))
            eventually { ledger.parked(subId, ref) != null }
            val parkedOffset = checkNotNull(ledger.parked(subId, ref)?.fromPosition)
            parkedOffset.assert().isEqualTo(0L)

            // Simulate log compaction dropping v1 (offset 0) while leaving v2 (offset 1) intact.
            topics.remove(ORDER_TOPIC, 0, parkedOffset)
            failV1.set(false)

            runtime.retry("board", ref).assert().isEqualTo(RetryOutcome.PARKED)
            val updated = checkNotNull(ledger.parked(subId, ref))
            updated.skipOnly.assert().isTrue()
            updated.reason.assert().contains("compacted or deleted")
            handled.assert().isEmpty()
        }

    @Test
    fun `compacted or truncated parked command-topic record marks the park skipOnly`(): Unit = runBlocking {
        val topics = InMemoryTopics(1, OffsetGapPolicy.EARLIEST).also { it.create(CMD_TOPIC, 1) }
        val ref = ITEM.ref("t", "i-1")
        val cmd1 = CommandMessages.command(
            ClusterCodec.wire("stock.item.Reserve", Command("c-1", "r-1", ref, Reserve(1))),
            0
        )
        val cmd2 = CommandMessages.command(
            ClusterCodec.wire("stock.item.Reserve", Command("c-2", "r-2", ref, Reserve(2))),
            0
        )
        topics.send(CMD_TOPIC, listOf(cmd1, cmd2))

        val failFirst = AtomicBoolean(true)
        val ledger = InMemoryFailureLedger()
        val subId = SubscriptionId("stock", "intake")
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "intake:stock"))
        val sub = Subscription("intake", SubscriptionFilter("stock"), StartFrom.BEGINNING, context = "stock") { entry ->
            if (entry.stream.commandId == "c-1" && failFirst.get()) {
                error("transient")
            }
        }
        val runtime = SubscriptionRuntime(
            group,
            MessageEntries.commands(CMD_TOPIC, topics, 1),
            InMemoryCheckpointStore(),
            ledger,
            listOf(sub),
            testOptions(),
        ).also { started += it }
        runtime.start(setOf(0))
        eventually { ledger.parked(subId, ref) != null }
        val parkedOffset = checkNotNull(ledger.parked(subId, ref)?.fromPosition)

        // Compact away offset 0 (leaving offset 1 for same key) -> retry marks skipOnly!
        topics.remove(CMD_TOPIC, 0, parkedOffset)
        failFirst.set(false)
        runtime.retry("intake", ref).assert().isEqualTo(RetryOutcome.PARKED)
        checkNotNull(ledger.parked(subId, ref)).skipOnly.assert().isTrue()
    }

    @Test
    fun `MessageEntries retryEntries rejects mid-scan gaps, truncation, wrong key, and empty advances`(): Unit =
        runBlocking {
            val topics = InMemoryTopics(1).also { it.create(CMD_TOPIC, 1) }
            val ref = ITEM.ref("t", "i-1")
            val otherRef = ITEM.ref("t", "i-other")
            val subId = SubscriptionId("stock", "intake")
            val parked = ParkedAggregate(subId, ref, 0, 1, "boom", 1L, fromPosition = 0L)
            val otherCmd = ClusterCodec.wire("stock.item.Reserve", Command("c-other", "r-o", otherRef, Reserve(1)))
            topics.send(CMD_TOPIC, CommandMessages.command(otherCmd, 0))

            val gapSource = object : PartitionedSource by topics {
                override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                    flow { emit(SourceGap.of(0L, 1L)) }
            }
            runCatching { MessageEntries.commands(CMD_TOPIC, gapSource, 1).retryEntries(parked).toList() }
                .exceptionOrNull()
                .assert().isInstanceOf(me.ahoo.wow.runtime.subscription.UnrecoverableException::class.java)

            val truncSource = object : PartitionedSource by topics {
                override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                    flow { throw TruncatedPartitionException.of(topic, partition, 0L, 1, 0L) }
            }
            runCatching { MessageEntries.commands(CMD_TOPIC, truncSource, 1).retryEntries(parked).toList() }
                .exceptionOrNull()
                .assert().isInstanceOf(me.ahoo.wow.runtime.subscription.UnrecoverableException::class.java)

            val wrongKeyError =
                runCatching { MessageEntries.commands(CMD_TOPIC, topics, 1).retryEntries(parked).toList() }
                    .exceptionOrNull()
            wrongKeyError.assert().isInstanceOf(me.ahoo.wow.runtime.subscription.UnrecoverableException::class.java)
            wrongKeyError?.message.orEmpty().assert().doesNotContain(otherRef.toString())

            // Mid-scan truncation strictly after fromPosition once matchedStart stays retriable (not Unrecoverable).
            val midTruncSource = object : PartitionedSource by topics {
                override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                    flow {
                        val ownCmd = ClusterCodec.wire("stock.item.Reserve", Command("c-1", "r-1", ref, Reserve(1)))
                        val msg = me.ahoo.wow.spi.transport.SourceMessage.of(
                            0L,
                            ref.toString(),
                            emptyMap(),
                            CommandMessages.command(ownCmd, 0).value,
                            leaderEpoch = 0,
                        )
                        emit(msg)
                        throw TruncatedPartitionException.of(topic, partition, 5L, leaderEpoch = 0, divergedAt = 3L)
                    }
            }
            runCatching { MessageEntries.commands(CMD_TOPIC, midTruncSource, 1).retryEntries(parked).toList() }
                .exceptionOrNull()
                .assert().isInstanceOf(TruncatedPartitionException::class.java)

            val advancedOnlySource = object : PartitionedSource by topics {
                override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                    flow { emit(AdvancedTo.of(1L, leaderEpoch = 0)) }
            }
            runCatching { MessageEntries.commands(CMD_TOPIC, advancedOnlySource, 1).retryEntries(parked).toList() }
                .exceptionOrNull()
                .assert().isInstanceOf(me.ahoo.wow.runtime.subscription.UnrecoverableException::class.java)
        }

    @Test
    fun `catching-up subscription at newer epoch does not clear another subscription's truncation stop`(): Unit =
        runBlocking {
            val topics = InMemoryTopics(1, OffsetGapPolicy.FAIL).also { it.create(ORDER_TOPIC, 1) }
            topics.setLeaderEpoch(ORDER_TOPIC, 0, 5)
            repeat(4) { topics.publish(orderRecord("old-$it", 1)) }
            // Unclean election truncates offset 2..3 and regrows past offset 4 under epoch 6.
            topics.truncate(ORDER_TOPIC, 0, toOffset = 2L, newEpoch = 6)
            repeat(3) { topics.publish(orderRecord("new-$it", 1)) }

            val checkpoints = InMemoryCheckpointStore()
            val group = CheckpointGroup.of(LeaseGroup.of("svc", "topic:$ORDER_TOPIC"), "inc-1")
            // Sub A stood at (4, epoch=5) before truncation; Sub B catches up from (0, epoch=5) through epoch 6.
            checkpoints.saveAll(
                group,
                listOf(
                    Checkpoint.of("sub-a", 0, 4L, leaderEpoch = 5),
                    Checkpoint.of("sub-b", 0, 0L, leaderEpoch = 5),
                ),
            )
            val handledA = CopyOnWriteArrayList<String>()
            val handledB = CopyOnWriteArrayList<String>()
            val subA = Subscription("sub-a", SubscriptionFilter("sales"), StartFrom.BEGINNING) {
                handledA += it.stream.ref.id
            }
            val subB = Subscription("sub-b", SubscriptionFilter("sales"), StartFrom.BEGINNING) {
                handledB += it.stream.ref.id
            }
            val runtime = SubscriptionRuntime(
                group,
                TopicEntries(ORDER_TOPIC, topics, 1, incarnation = "inc-1"),
                checkpoints,
                InMemoryFailureLedger(),
                listOf(subA, subB),
                testOptions(),
            ).also { started += it }
            runtime.start(setOf(0))

            eventually { handledB.size == 5 && runtime.progressOf.failing().any { it.subscription == "sub-a" } }
            handledA.assert().isEmpty()
            runtime.progressOf.failing().map { it.subscription }.assert().containsExactly("sub-a")
            checkpoints.loadCheckpoint(group, "sub-a", 0).assert().isEqualTo(Checkpoint.of("sub-a", 0, 4L, 5))
        }

    @Test
    fun `SourceGap clears stale epoch in checkpoint so earliest to fail restart succeeds on empty partition`():
        Unit = runBlocking {
        val topics = InMemoryTopics(1, OffsetGapPolicy.EARLIEST).also { it.create(ORDER_TOPIC, 1) }
        topics.setLeaderEpoch(ORDER_TOPIC, 0, 5)
        repeat(3) { topics.publish(orderRecord("e5-$it", 1)) }
        topics.setLeaderEpoch(ORDER_TOPIC, 0, 6)
        repeat(3) { topics.publish(orderRecord("e6-$it", 1)) }
        // Trim all 6 records so start == end == 6; epoch 5 ended at 3 (< 6).
        topics.retain(ORDER_TOPIC, 0, 6L)

        val checkpoints = InMemoryCheckpointStore()
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "topic:$ORDER_TOPIC"), "inc-1")
        checkpoints.saveAll(group, listOf(Checkpoint.of("board", 0, 1L, leaderEpoch = 5)))
        val handled = CopyOnWriteArrayList<String>()
        val board = Subscription("board", SubscriptionFilter("sales"), StartFrom.BEGINNING) {
            handled += it.stream.ref.id
        }
        fun startRuntime(): SubscriptionRuntime = SubscriptionRuntime(
            group,
            TopicEntries(ORDER_TOPIC, topics, 1, incarnation = "inc-1"),
            checkpoints,
            InMemoryFailureLedger(),
            listOf(board),
            testOptions(),
        ).also { started += it }

        val first = startRuntime()
        first.start(setOf(0))
        // Checkpoint advances to (6, null): clears stale epoch 5 even on an emptied partition.
        eventually { checkpoints.loadCheckpoint(group, "board", 0) == Checkpoint.of("board", 0, 6L, null) }
        first.stop()

        // Switching back to FAIL on the emptied partition succeeds without OffsetGap or false TruncatedPartition!
        topics.offsetGap = OffsetGapPolicy.FAIL
        val second = startRuntime()
        second.start(setOf(0))
        eventually { second.progressOf.positions().singleOrNull()?.watermark == 6L }
        topics.publish(orderRecord("after-gap", 1))
        eventually { handled == listOf("after-gap") }
        eventually { checkpoints.loadCheckpoint(group, "board", 0) == Checkpoint.of("board", 0, 7L, 6) }
    }

    @Test
    fun `SourceGap after a held command lane saves the cleared-epoch checkpoint and does not deadlock`(): Unit =
        runBlocking {
            val topics = InMemoryTopics(1, OffsetGapPolicy.EARLIEST).also { it.create(CMD_TOPIC, 1) }
            val ref = ITEM.ref("t", "x-1")
            val c1Wire = ClusterCodec.wire("stock.item.Reserve", Command("c-1", "r-1", ref, Reserve(1)))
            val c2Wire = ClusterCodec.wire("stock.item.Reserve", Command("c-2", "r-2", ref, Reserve(2)))
            val c1 = CommandMessages.command(c1Wire, 0)
            val c2 = CommandMessages.command(c2Wire, 0)
            val source = object : PartitionedSource by topics {
                override suspend fun incarnation(topic: String): String = "inc-1"

                override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                    flow {
                        if (from.offset == 0L) {
                            emit(me.ahoo.wow.spi.transport.SourceMessage.of(0L, c1.key, c1.headers, c1.value, 5))
                            emit(SourceGap.of(1L, 10L))
                            emit(me.ahoo.wow.spi.transport.SourceMessage.of(10L, c2.key, c2.headers, c2.value, 6))
                        }
                    }
            }
            val checkpoints = InMemoryCheckpointStore()
            val group = CheckpointGroup.of(LeaseGroup.of("svc", "intake:stock"), "inc-1")
            val handled = CopyOnWriteArrayList<String>()
            val sub = Subscription.messages("intake", "stock") { entry ->
                handled += entry.stream.commandId
                if (entry.stream.commandId == "c-1") {
                    me.ahoo.wow.runtime.subscription.HandledEntry.UNRECORDED
                } else {
                    me.ahoo.wow.runtime.subscription.HandledEntry.NOTHING
                }
            }
            val runtime = SubscriptionRuntime(
                group,
                MessageEntries.commands(CMD_TOPIC, source, 1, incarnation = { "inc-1" }),
                checkpoints,
                InMemoryFailureLedger(),
                listOf(sub),
                testOptions(),
            ).also { started += it }
            runtime.start(setOf(0))
            eventually { handled == listOf("c-1", "c-2") }
            eventually { checkpoints.loadCheckpoint(group, "intake", 0) == Checkpoint.of("intake", 0, 11L, 6) }
        }

    @Test
    fun `new EventLog subscription shares the single shared tail on an idle partition`(): Unit = runBlocking {
        val log = me.ahoo.wow.kernel.memory.InMemoryEventLog(1)
        val tailCalls = java.util.concurrent.atomic.AtomicInteger()
        val countingLog = object : me.ahoo.wow.spi.log.EventLog by log {
            override fun tail(partition: Int, after: Long?) = log.tail(partition, after).also {
                tailCalls.incrementAndGet()
            }
        }
        val checkpoints = InMemoryCheckpointStore()
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "log:sales"))
        checkpoints.saveAll(group, listOf(Checkpoint.of("existing", 0, 0L)))
        val existing = Subscription("existing", SubscriptionFilter("sales"), StartFrom.BEGINNING) {}
        val added = Subscription("added", SubscriptionFilter("sales"), StartFrom.BEGINNING) {}
        val runtime = SubscriptionRuntime(
            group,
            me.ahoo.wow.runtime.subscription.LogSource(countingLog),
            checkpoints,
            InMemoryFailureLedger(),
            listOf(existing, added),
            testOptions(),
        ).also { started += it }
        runtime.start(setOf(0))
        eventually { runtime.progressOf.reading().size == 2 && tailCalls.get() >= 1 }
        // Give any stray catch-up coroutine a chance to run: only the single shared tail should have been opened.
        kotlinx.coroutines.delay(50)
        tailCalls.get().assert().isEqualTo(1)
    }

    @Test
    fun `First worker at same trimmed offset as Resume worker advances under FAIL while Resume stays failing`():
        Unit = runBlocking {
        val topics = InMemoryTopics(1, OffsetGapPolicy.FAIL).also { it.create(ORDER_TOPIC, 1) }
        repeat(6) { topics.publish(orderRecord("o-$it", 1)) }
        topics.retain(ORDER_TOPIC, 0, 2L)

        val checkpoints = InMemoryCheckpointStore()
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "topic:$ORDER_TOPIC"), "inc-1")
        checkpoints.saveAll(group, listOf(Checkpoint.of("existing", 0, 2L, leaderEpoch = 0)))
        val permits = kotlinx.coroutines.sync.Semaphore(1).also { it.acquire() }
        val handledNew = CopyOnWriteArrayList<String>()
        val handledExisting = CopyOnWriteArrayList<String>()
        val existing = Subscription("existing", SubscriptionFilter("sales"), StartFrom.BEGINNING) {
            handledExisting += it.stream.ref.id
        }
        val brandNew = Subscription("brand-new", SubscriptionFilter("sales"), StartFrom.BEGINNING) {
            handledNew += it.stream.ref.id
        }
        val runtime = SubscriptionRuntime(
            group,
            TopicEntries(ORDER_TOPIC, topics, 1, incarnation = "inc-1"),
            checkpoints,
            InMemoryFailureLedger(),
            listOf(existing, brandNew),
            testOptions(),
            catchUps = permits,
        ).also { started += it }
        // Hold reads until retention trims past offset 2 to offset 4!
        val hold = kotlinx.coroutines.CompletableDeferred<Unit>()
        runtime.start(emptySet())
        runtime.startPartition(0, reads = hold)
        topics.retain(ORDER_TOPIC, 0, 4L)
        hold.complete(Unit)
        permits.release()

        eventually { handledNew.toSet() == setOf("o-4", "o-5") && runtime.progressOf.failing().isNotEmpty() }
        handledExisting.assert().isEmpty()
        runtime.progressOf.failing().map { it.subscription }.assert().containsExactly("existing")
    }

    @Test
    fun `syncFirstReads adopts same-offset checkpoint with leaderEpoch saved during wait`(): Unit = runBlocking {
        val topics = InMemoryTopics(1, OffsetGapPolicy.FAIL).also { it.create(ORDER_TOPIC, 1) }
        topics.setLeaderEpoch(ORDER_TOPIC, 0, 2)
        repeat(4) { topics.publish(orderRecord("o-$it", 1)) }
        topics.retain(ORDER_TOPIC, 0, 2L)

        val seenPositions = CopyOnWriteArrayList<ReadPosition>()
        val source = object : PartitionedSource by topics {
            override suspend fun incarnation(topic: String): String = "inc-1"

            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> {
                if (until == null) seenPositions += from
                return topics.read(topic, partition, from, until)
            }
        }
        val checkpoints = InMemoryCheckpointStore()
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "topic:$ORDER_TOPIC"), "inc-1")
        val runtime = SubscriptionRuntime(
            group,
            TopicEntries(ORDER_TOPIC, source, 1, incarnation = "inc-1"),
            checkpoints,
            InMemoryFailureLedger(),
            listOf(Subscription("board", SubscriptionFilter("sales"), StartFrom.BEGINNING) {}),
            testOptions(),
        ).also { started += it }
        val hold = kotlinx.coroutines.CompletableDeferred<Unit>()
        runtime.start(emptySet())
        runtime.startPartition(0, reads = hold)
        eventually { checkpoints.loadCheckpoint(group, "board", 0) == Checkpoint.of("board", 0, 2L) }
        // Another owner saved the SAME offset (2) with leaderEpoch = 2 while reads were held.
        checkpoints.saveAll(group, listOf(Checkpoint.of("board", 0, 2L, leaderEpoch = 2)))
        hold.complete(Unit)

        eventually { seenPositions.isNotEmpty() }
        seenPositions.first().assert().isEqualTo(ReadPosition.Resume.of(2L, leaderEpoch = 2))
    }

    @Test
    fun `MessageEntries tail maps AdvancedTo and Resume SourceGap into PassedOverMessage entries`(): Unit = runBlocking {
        val topics = InMemoryTopics(1).also { it.create(CMD_TOPIC, 1) }
        val signalSource = object : PartitionedSource by topics {
            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                flow {
                    emit(AdvancedTo.of(5L, leaderEpoch = 2))
                    emit(SourceGap.of(5L, 9L))
                }
        }
        val entries = MessageEntries.commands(CMD_TOPIC, signalSource, 1)
            .tail(0, ReadPosition.Resume.of(0L, leaderEpoch = 0))
            .toList()
        entries.map { it.position.sequence to it.leaderEpoch }.assert().containsExactly(
            5L to 2,
            9L to null,
        )
    }

    private companion object {
        const val CMD_TOPIC = "wow.stock.commands"
        val ITEM = AggregateType("stock", "item")
    }
}
