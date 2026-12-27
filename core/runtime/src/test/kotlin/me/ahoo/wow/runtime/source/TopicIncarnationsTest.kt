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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.UnrecoverableException
import me.ahoo.wow.runtime.subscription.topicOffsetsWithin
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.BoundedOffsets
import me.ahoo.wow.spi.transport.BoundedOffsetsSource
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.SourceSignal
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The checkpoint groups of a topic's incarnations, and the guard of their reads ([TopicIncarnations]): a read placed
 * by the subscriptions of one incarnation never starts from, nor hands on, a message of another, however many the
 * new incarnation holds past their checkpoint (#7232, whose two review cases these are at the level of the fix).
 */
class TopicIncarnationsTest {
    private val topics = InMemoryTopics(1).also { it.create(TOPIC, 1) }

    /** The topic of [topics], told as incarnation [incarnation]. */
    private val told = object : PartitionedSource by topics {
        @Volatile
        var incarnation = A

        /** How often the incarnation was asked. */
        val asked = AtomicInteger()

        override suspend fun incarnation(topic: String): String = incarnation.also { asked.incrementAndGet() }
    }

    /** [told] as a source that bounds each partition itself, as Kafka's does, and is never to be asked without it. */
    private val bounded = object : PartitionedSource by told, BoundedOffsetsSource {
        /** What each bounded call was given. */
        val within = CopyOnWriteArrayList<Duration>()

        override suspend fun offsetsWithin(
            topic: String,
            partitions: Collection<Int>,
            timeout: Duration,
        ): BoundedOffsets {
            within += timeout
            return BoundedOffsets(partitions.associateWith { HELD })
        }

        override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> =
            error("Asked for its partitions without a bound.")
    }
    private val checkpoints = InMemoryCheckpointStore()
    private val incarnations = TopicIncarnations(TOPIC, BASE, checkpoints)

    private suspend fun write(count: Int) =
        topics.send(TOPIC, (0 until count).map { TopicMessage.of("k-$it", byteArrayOf(it.toByte()), 0) })

    @Test
    fun `a read of the new incarnation, shorter than the checkpoint, is refused by name and not as an offset gap`(): Unit =
        runBlocking {
            val guarded = incarnations.guarded(told, A)
            write(3)
            told.incarnation = B

            // Bounded: a read placed in the new incarnation finds nothing at its offset, and would wait for it.
            assertThrownBy<TopicIncarnationException> {
                runBlocking {
                    withTimeout(10.seconds) { guarded.read(TOPIC, 0, ReadPosition.Resume.of(10)).toList() }
                }
            }.hasMessageContaining("created again").hasMessageContaining(B).hasMessageContaining(A)
        }

    @Test
    fun `a read of the new incarnation, already longer than the checkpoint, is refused by name, nothing read`(): Unit =
        runBlocking {
            val guarded = incarnations.guarded(told, A)
            told.incarnation = B
            write(15)

            // Bounded, so that a read placed in the new incarnation ends with what it read instead of waiting for more.
            assertThrownBy<TopicIncarnationException> {
                runBlocking { guarded.read(TOPIC, 0, ReadPosition.Resume.of(10)).take(1).toList() }
            }
            assertThrownBy<TopicIncarnationException> {
                runBlocking { guarded.read(TOPIC, 0, ReadPosition.Resume.of(10), 12).toList() }
            }
            assertThrownBy<TopicIncarnationException> { runBlocking { guarded.offsets(TOPIC, 0) } }
            assertThrownBy<TopicIncarnationException> { runBlocking { guarded.offsets(TOPIC, listOf(0)) } }
        }

    @Test
    fun `a read placed in its incarnation is checked once, at its placement, and hands the source's messages on as they are`():
        Unit = runBlocking {
        val guarded = incarnations.guarded(told, A)
        val placed = guarded.read(TOPIC, 0, ReadPosition.First.of()).take(3)
        val read = coroutineScope {
            val reading = async { placed.toList() }
            // Placed: the topic's incarnation was asked once.
            withTimeout(10.seconds) {
                while (told.asked.get() < 1) {
                    delay(1)
                }
            }
            // Created again after the check: what the source emits then is the source's (the window of a running read).
            told.incarnation = B
            write(3)
            withTimeout(10.seconds) { reading.await() }
        }

        read.filterIsInstance<SourceMessage>().map { it.offset }.assert().containsExactly(0L, 1L, 2L)
        // Asked at the placement alone: nothing per message.
        told.asked.get().assert().isEqualTo(1)
    }

    @Test
    fun `each read and each look at the offsets asks anew, however soon after the one before`(): Unit = runBlocking {
        val guarded = incarnations.guarded(told, A)
        write(3)
        guarded.offsets(TOPIC, 0).end.assert().isEqualTo(3L)
        guarded.read(TOPIC, 0, ReadPosition.First.of()).take(3).toList().size.assert().isEqualTo(3)

        told.incarnation = B
        assertThrownBy<TopicIncarnationException> {
            runBlocking { guarded.read(TOPIC, 0, ReadPosition.First.of()).take(3).toList() }
        }
        assertThrownBy<TopicIncarnationException> { runBlocking { guarded.offsets(TOPIC, 0) } }
        assertThrownBy<TopicIncarnationException> { runBlocking { guarded.offsets(TOPIC, listOf(0)) } }
        told.asked.get().assert().isEqualTo(5)
    }

    @Test
    fun `a read of its own incarnation reads as the source does, and a source that tells none is not guarded`(): Unit =
        runBlocking {
            write(3)
            incarnations.guarded(told, A)
                .read(TOPIC, 0, ReadPosition.Resume.of(1), 3).toList()
                .filterIsInstance<SourceMessage>().map { it.offset }.assert().containsExactly(1L, 2L)
            told.asked.get().assert().isEqualTo(2)
            incarnations.guarded(topics, null).assert().isSameAs(topics)
        }

    @Test
    fun `a guarded source reads another topic, and its own incarnation's offsets, as the source does`():
        Unit = runBlocking {
        topics.create(OTHER, 1)
        topics.send(OTHER, listOf(TopicMessage.of("k", byteArrayOf(1), 0)))
        val guarded = incarnations.guarded(told, A)
        guarded.offsets(TOPIC, 0).end.assert().isEqualTo(0L)
        // The topic is another incarnation now: a read of another topic of the source is not its concern.
        told.incarnation = B
        guarded.offsets(OTHER, 0).end.assert().isEqualTo(1L)
        guarded.offsets(OTHER, listOf(0)).getValue(0).end.assert().isEqualTo(1L)
        guarded.read(OTHER, 0, ReadPosition.First.of(), 1).toList()
            .filterIsInstance<SourceMessage>().map { it.offset }.assert().containsExactly(0L)
    }

    @Test
    fun `a guarded source that bounds its partitions itself is asked once, and not at all for a topic created again`():
        Unit = runBlocking {
        val guarded = incarnations.guarded(bounded, A)
        val read = topicOffsetsWithin(TOPIC, guarded, listOf(0, 1), 5.seconds)
        read.offsets.assert().isEqualTo(mapOf(0 to HELD, 1 to HELD))
        read.failure.assert().isNull()
        // The incarnation is asked first, once, and its time comes out of what the source is given.
        told.asked.get().assert().isEqualTo(1)
        val given = bounded.within.single()
        (given > Duration.ZERO && given <= 4800.milliseconds).assert().isTrue()

        told.incarnation = B
        val refused = topicOffsetsWithin(TOPIC, guarded, listOf(0, 1), 5.seconds)
        refused.offsets.assert().isEmpty()
        refused.failure.assert().isInstanceOf(TopicIncarnationException::class.java)
        assertThrownBy<TopicIncarnationException> {
            runBlocking { (guarded as BoundedOffsetsSource).offsetsWithin(TOPIC, listOf(0, 1), 5.seconds) }
        }.hasMessageContaining("join $B, at the next refresh")
        bounded.within.size.assert().isEqualTo(1)
    }

    @Test
    fun `a guarded source whose check leaves no time answers for no partition, and asks its source for none`(): Unit =
        runBlocking {
            val guarded = incarnations.guarded(bounded, A) as BoundedOffsetsSource
            val late = guarded.offsetsWithin(TOPIC, listOf(0, 1), Duration.ZERO)
            late.offsets.assert().isEmpty()
            late.failure.assert().isNull()
            bounded.within.assert().isEmpty()
        }

    @Test
    fun `a guarded source bounds its partitions itself only when its source does`() {
        (incarnations.guarded(bounded, A) is BoundedOffsetsSource).assert().isTrue()
        (incarnations.guarded(bounded, "later") { A } is BoundedOffsetsSource).assert().isTrue()
        (incarnations.guarded(told, A) is BoundedOffsetsSource).assert().isFalse()
        (incarnations.guarded(told, "later") { A } is BoundedOffsetsSource).assert().isFalse()
    }

    @Test
    fun `a refusal names the topic and both incarnations, or says the topic does not exist now`() {
        TopicIncarnationException(TOPIC, A, B).message.assert().contains(TOPIC).contains("incarnation $B").contains(A)
            .endsWith("join $B, at the next refresh of the topic's partitions.")
        TopicIncarnationException(TOPIC, A, null).message.assert().contains("does not exist now").contains(A)
    }

    @Test
    fun `each incarnation has its own checkpoint group, and the ones before the current are told with their checkpoints`():
        Unit = runBlocking {
        incarnations.groupOf(A).assert().isEqualTo(CheckpointGroup.of(BASE, A))
        incarnations.groupOf(null).assert().isEqualTo(CheckpointGroup.of(BASE))
        incarnations.earlier(null).assert().isEmpty()
        checkpoints.saveAll(incarnations.groupOf(A), listOf(Checkpoint.of("Board.onOrder", 0, 7)))
        // Saved by a node of a pre-release, or of a source that told no incarnation.
        checkpoints.saveAll(CheckpointGroup.of(BASE), listOf(Checkpoint.of("Board.onOrder", 0, 3)))

        incarnations.earlier(A).assert().isEqualTo(mapOf("" to listOf(Checkpoint.of("Board.onOrder", 0, 3))))
        incarnations.earlier(B).assert().isEqualTo(
            mapOf(
                "" to listOf(Checkpoint.of("Board.onOrder", 0, 3)),
                A to listOf(Checkpoint.of("Board.onOrder", 0, 7)),
            ),
        )
    }

    @Test
    fun `a blank incarnation is none, with no group of its own, nothing judged and no read guarded`(): Unit =
        runBlocking {
            listOf("", " ").forEach { blank ->
                incarnations.groupOf(blank).assert().isEqualTo(CheckpointGroup.of(BASE))
                incarnations.guarded(topics, blank).assert().isSameAs(topics)
            }
            checkpoints.saveAll(CheckpointGroup.of(BASE), listOf(Checkpoint.of("Board.onOrder", 0, 3)))
            incarnations.earlier("").assert().isEmpty()
            incarnations.earlierReaders("").assert().isEmpty()
            incarnations.unadopted("").assert().isEmpty()
            incarnations.requireAdopted(" ")
            // A guard whose source answers a blank incarnation now takes it for none, as the topic deleted.
            val blankNow = object : PartitionedSource by topics {
                override suspend fun incarnation(topic: String): String = " "
            }
            assertThrownBy<TopicIncarnationException> {
                runBlocking { incarnations.guarded(blankNow, A).offsets(TOPIC, 0) }
            }.hasMessageContaining("does not exist now")
        }

    @Test
    fun `of a group other subscriptions share, only the readers' checkpoints are told, never the others'`(): Unit =
        runBlocking {
            val intake = TopicIncarnations(TOPIC, BASE, checkpoints, setOf(READER))
            // The log subscriptions' checkpoints, in the group under no incarnation.
            checkpoints.saveAll(
                CheckpointGroup.of(BASE),
                listOf(Checkpoint.of("Board.onOrder", 0, 3), Checkpoint.of("wow.snapshot", 0, 4)),
            )
            intake.earlier(A).assert().isEmpty()

            checkpoints.saveAll(
                intake.groupOf(A),
                listOf(Checkpoint.of(READER, 0, 7), Checkpoint.of("Board.onOrder", 0, 8)),
            )
            // Saved by an intake of a source that told no incarnation.
            checkpoints.saveAll(CheckpointGroup.of(BASE), listOf(Checkpoint.of(READER, 1, 2)))
            intake.earlier(B).assert().isEqualTo(
                mapOf("" to listOf(Checkpoint.of(READER, 1, 2)), A to listOf(Checkpoint.of(READER, 0, 7))),
            )
            intake.earlierReport(B, left = null).assert().isNotNull().doesNotContain("Board.onOrder")
                .doesNotContain("wow.snapshot").endsWith(
                    "by incarnation: none named: 1 ($READER); $A: 1 ($READER). They are harmless: leave them.",
                )
        }

    @Test
    fun `the command intake refuses a retry of an entry parked in the incarnation its topic was before`(): Unit =
        runBlocking {
            // The intake asks its topic's incarnation at each call: the topic is created again while it runs.
            var current = A
            val commands = MessageEntries.commands(TOPIC, told, 1, incarnation = { current })
            val parked = ParkedAggregate.of(
                SubscriptionId("sales", "wow.commands"),
                order("o-1"),
                0,
                2,
                "failed",
                1,
                fromPosition = 1,
                fromIncarnation = A,
            )
            commands.ofAnotherIncarnation(parked).assert().isFalse()

            current = B
            commands.ofAnotherIncarnation(parked).assert().isTrue()
            assertThrownBy<UnrecoverableException> { runBlocking { commands.retryEntries(parked) } }
                .hasMessageContaining("earlier incarnation of topic $TOPIC ($A)").hasMessageContaining(B)
        }

    @Test
    fun `an entry parked in another incarnation is neither re-scanned nor read again where its key maps, by either source`():
        Unit = runBlocking {
        write(3)
        val subscription = SubscriptionId("sales", "Board.onOrder")
        val ofA = ParkedAggregate.of(
            subscription,
            order("o-1"),
            0,
            2,
            "failed",
            1,
            fromPosition = 1,
            fromIncarnation = A
        )
        val unnamed = ofA.copyWith(fromIncarnation = null)
        val entries = TopicEntries(TOPIC, told, 1, incarnation = B)
        val receipts = MessageEntries.receipts(TOPIC, told, 1, logPartitions = 1, incarnation = B)
        listOf(ofA, unnamed).forEach { parked ->
            entries.ofAnotherIncarnation(parked).assert().isTrue()
            assertThrownBy<UnrecoverableException> { runBlocking { entries.retryEntries(parked) } }
                .hasMessageContaining("earlier incarnation of topic $TOPIC").hasMessageContaining(B)
            assertThrownBy<UnrecoverableException> { runBlocking { receipts.retryEntries(parked) } }
        }
        entries.ofAnotherIncarnation(ofA.copyWith(fromIncarnation = B)).assert().isFalse()
        TopicEntries(TOPIC, told, 1).ofAnotherIncarnation(unnamed).assert().isFalse()
    }

    @Test
    fun `a bounded read spanning a recreation of the topic is refused once it has read, and asks twice`(): Unit =
        runBlocking {
            write(3)
            val gate = CompletableDeferred<Unit>()
            val askedOnce = CompletableDeferred<Unit>()
            val gated = object : PartitionedSource by told {
                override suspend fun incarnation(topic: String): String =
                    told.incarnation(topic).also { askedOnce.complete(Unit) }

                override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                    flow {
                        var emitted = 0
                        topics.read(topic, partition, from, until).collect { message ->
                            emit(message)
                            emitted++
                            if (emitted == 1) gate.await()
                        }
                    }
            }
            val guarded = incarnations.guarded(gated, A)
            val result = coroutineScope {
                val reading = async {
                    runCatching {
                        withTimeout(10.seconds) { guarded.read(TOPIC, 0, ReadPosition.First.of(), 3).toList() }
                    }
                }
                withTimeout(10.seconds) { askedOnce.await() }
                told.incarnation = B
                gate.complete(Unit)
                reading.await().exceptionOrNull()
            }
            result.assert().isInstanceOf(TopicIncarnationException::class.java)
            result!!.message.assert().contains(A).contains(B)
            told.asked.get().assert().isEqualTo(2)
        }

    @Test
    fun `an empty bounded read spanning a recreation of the topic is refused once it has read`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val askedOnce = CompletableDeferred<Unit>()
        val emptyGated = object : PartitionedSource by told {
            override suspend fun incarnation(topic: String): String =
                told.incarnation(topic).also { askedOnce.complete(Unit) }

            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                flow {
                    gate.await()
                }
        }
        val guarded = incarnations.guarded(emptyGated, A)
        val result = coroutineScope {
            val reading = async {
                runCatching {
                    withTimeout(10.seconds) { guarded.read(TOPIC, 0, ReadPosition.First.of(), 3).toList() }
                }
            }
            withTimeout(10.seconds) { askedOnce.await() }
            told.incarnation = B
            gate.complete(Unit)
            reading.await().exceptionOrNull()
        }
        result.assert().isInstanceOf(TopicIncarnationException::class.java)
        result!!.message.assert().contains(A).contains(B)
        told.asked.get().assert().isEqualTo(2)
    }

    @Test
    fun `a bounded read whose collector stops early is checked after reading, including SubscriptionStart At`(): Unit =
        runBlocking {
            topics.publish(orderRecord("o-1", 1), orderRecord("o-1", 2), orderRecord("o-1", 3), topic = TOPIC)
            val guarded = incarnations.guarded(told, A)

            // Same incarnation: early termination succeeds and asks before and after reading.
            guarded.read(TOPIC, 0, ReadPosition.First.of(), 3)
                .firstOrNull { it is SourceMessage && it.offset == 0L }!!.let { it as SourceMessage }
                .offset.assert().isEqualTo(0L)
            told.asked.get().assert().isEqualTo(2)

            // Spanning recreation: even though firstOrNull matches the first record and aborts the flow,
            // checkpointOf(SubscriptionStart.At) refuses with TopicIncarnationException instead of returning B's offset.
            val gate = CompletableDeferred<Unit>()
            val enteredRead = CompletableDeferred<Unit>()
            val gated = object : PartitionedSource by told {
                override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                    flow {
                        enteredRead.complete(Unit)
                        gate.await()
                        topics.read(topic, partition, from, until).collect { emit(it) }
                    }
            }
            val entries = TopicEntries(TOPIC, incarnations.guarded(gated, A), 1)
            val result = coroutineScope {
                val searching = async {
                    runCatching {
                        withTimeout(10.seconds) {
                            entries.checkpointOf(SubscriptionStart.At(Instant.ofEpochMilli(1_000)), 0)
                        }
                    }
                }
                withTimeout(10.seconds) { enteredRead.await() }
                told.incarnation = B
                gate.complete(Unit)
                searching.await().exceptionOrNull()
            }
            result.assert().isInstanceOf(TopicIncarnationException::class.java)
            result!!.message.assert().contains(A).contains(B)
        }

    @Test
    fun `an externally cancelled bounded read does not ask the topic incarnation again`(): Unit = runBlocking {
        val enteredRead = CompletableDeferred<Unit>()
        val stuck = CompletableDeferred<Unit>()
        val hanging = object : PartitionedSource by told {
            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                flow {
                    enteredRead.complete(Unit)
                    stuck.await()
                }
        }
        val guarded = incarnations.guarded(hanging, A)
        val job = launch { guarded.read(TOPIC, 0, ReadPosition.First.of(), 3).toList() }
        withTimeout(10.seconds) { enteredRead.await() }
        told.asked.get().assert().isEqualTo(1)
        job.cancelAndJoin()
        told.asked.get().assert().isEqualTo(1)
    }

    @Test
    fun `a bounded read that fails in the source propagates its failure without masking it`(): Unit = runBlocking {
        val boom = IllegalStateException("broker error")
        val failing = object : PartitionedSource by told {
            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                flow {
                    told.incarnation = B
                    throw boom
                }
        }
        val caught = runCatching {
            incarnations.guarded(failing, A).read(TOPIC, 0, ReadPosition.First.of(), 3).toList()
        }.exceptionOrNull()
        caught.assert().isSameAs(boom)
        told.asked.get().assert().isEqualTo(1)
    }

    private companion object {
        const val TOPIC = "wow.sales.order.state"
        const val OTHER = "wow.sales.other.state"
        val BASE = LeaseGroup.of("board-service", "topic:wow.sales.order.state")
        const val A = "incarnation-a"
        const val B = "incarnation-b"
        const val READER = "wow.commands"

        /** What each partition of the bounded source holds. */
        val HELD = PartitionOffsets.of(0, 3)
    }
}
