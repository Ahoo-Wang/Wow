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

package me.ahoo.wow.kafka

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.OffsetGapException
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.RecreatedTopicException
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceMessage
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.clients.consumer.OffsetOutOfRangeException
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.header.internals.RecordHeaders
import org.apache.kafka.common.record.TimestampType
import org.junit.jupiter.api.Test
import java.util.Optional
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A topic deleted and created again under its name while a tail reads it, the new partition already holding the
 * tail's offset (#7399): the client's validation finds a recreation only when the new partition is shorter, so the
 * tail compares the leader epochs it reads, which never decrease along one partition's offsets. A lower one ends the
 * read as a gap; an equal one, which a topic whose leader never changed has on both sides, cannot be told apart. A
 * second read of a partition compares them too, and a partition that ends before a read's offset ends it whatever the
 * offset gap policy (#7495).
 */
class RecreatedTopicReadTest {
    private val topic = "wow.shop.order.state"
    private val zero = TopicPartition(topic, 0)
    private val gaps = OffsetGapObserver()

    private fun record(offset: Long, epoch: Int?) = ConsumerRecord<String, ByteArray>(
        topic,
        0,
        offset,
        0L,
        TimestampType.CREATE_TIME,
        0,
        0,
        "shop.order/t/o-$offset",
        "m-$offset".toByteArray(),
        RecordHeaders(),
        Optional.ofNullable(epoch),
    )

    private fun consumer() = MockConsumer<String, ByteArray>("earliest").apply {
        updateBeginningOffsets(mapOf(zero to 0L))
        updateEndOffsets(mapOf(zero to 0L))
    }

    /** A source reading through [consumer], its offset gaps told to [gaps]. */
    private fun sourceOf(consumer: MockConsumer<String, ByteArray>, offsetGap: OffsetGapPolicy = OffsetGapPolicy.FAIL) =
        KafkaPartitionedSource({ consumer }, 1.milliseconds, offsetGap = offsetGap, observer = gaps)

    private suspend fun eventually(condition: () -> Boolean) {
        withTimeout(10.seconds) {
            while (!condition()) {
                delay(1)
            }
        }
    }

    /**
     * The tail of partition 0 read through [shared] while records arrive at the leader epochs [epochs] (by offset):
     * the offsets it handed on, and what ended it, a failure of its own or the end once [count] offsets came.
     */
    private suspend fun tail(
        shared: MockConsumer<String, ByteArray>,
        source: KafkaPartitionedSource,
        epochs: List<Int?>,
        count: Int,
    ): Pair<List<Long>, Throwable?> = coroutineScope {
        val seen = CopyOnWriteArrayList<Long>()
        val reading = async(Dispatchers.Default) {
            runCatching {
                source.read(topic, 0, ReadPosition.Resume.of(0)).filterIsInstance<SourceMessage>().collect {
                    seen += it.offset
                    check(seen.size < count) { READ_ENOUGH }
                }
            }.exceptionOrNull()
        }
        eventually { shared.assignment() == setOf(zero) }
        arriveInOnePoll(shared, epochs)
        val ended = withTimeout(10.seconds) { reading.await() }
        seen.toList() to ended
    }

    /**
     * Records at the leader epochs [epochs] (by offset) arriving at [consumer] in its next poll, all of them: added one
     * by one from the test's thread, a read that a lower epoch ends could close the consumer before the last was added,
     * and the add would fail (#7652). The task runs inside the consumer's next poll, on the thread that polls it, which
     * closes the consumer only once that poll has returned.
     */
    private fun arriveInOnePoll(consumer: MockConsumer<String, ByteArray>, epochs: List<Int?>) =
        consumer.schedulePollTask {
            consumer.updateEndOffsets(mapOf(zero to epochs.size.toLong()))
            epochs.forEachIndexed { offset, epoch -> consumer.addRecord(record(offset.toLong(), epoch)) }
        }

    @Test
    fun `a record at a lower leader epoch than the one before it ends the read as a gap, after what came before`(): Unit =
        runBlocking {
            val shared = consumer()
            val source = sourceOf(shared)

            val (seen, ended) = tail(shared, source, listOf(4, 4, 0, 0), count = 4)

            // What the topic held before it was created again is handed on; the new topic's records are not.
            seen.assert().containsExactly(0L, 1L)
            ended.assert().isInstanceOf(RecreatedTopicException::class.java)
            (ended as RecreatedTopicException).let {
                it.offset.assert().isEqualTo(2L)
                it.epoch.assert().isEqualTo(0)
                it.previous.assert().isEqualTo(4)
            }
            gaps.met.assert().containsExactly(topic to 0)
            source.close()
        }

    @Test
    fun `a read that meets a lower epoch hands on all it took before, though its channel was full`(): Unit =
        runBlocking {
            val shared = consumer()
            val source = sourceOf(shared)
            val seen = CopyOnWriteArrayList<Long>()
            val open = CompletableDeferred<Unit>()
            val reading = async(Dispatchers.Default) {
                runCatching {
                    source.read(topic, 0, ReadPosition.Resume.of(0)).filterIsInstance<SourceMessage>().collect {
                        open.await()
                        seen += it.offset
                    }
                }.exceptionOrNull()
            }
            eventually { shared.assignment() == setOf(zero) }
            // Every record arrives in one poll, while the read takes nothing: more than its channel holds waits, and
            // the lower epoch is met in the same batch. Added one by one between the tail's polls, a poll could take
            // more than the channel holds before the last record was added, and pause the partition short of it.
            shared.schedulePollTask {
                shared.updateEndOffsets(mapOf(zero to MANY + 1L))
                (0 until MANY).forEach { shared.addRecord(record(it.toLong(), 4)) }
                shared.addRecord(record(MANY.toLong(), 0))
            }
            eventually { gaps.met.size == 1 }
            open.complete(Unit)

            withTimeout(10.seconds) { reading.await() }.assert().isInstanceOf(RecreatedTopicException::class.java)
            seen.assert().hasSize(MANY)
            source.close()
        }

    @Test
    fun `equal leader epochs on both sides of a recreation are read on, as nothing tells them apart`(): Unit =
        runBlocking {
            // A topic whose leader never changed, a single broker's, is at epoch 0, as the topic created again is.
            val shared = consumer()
            val source = sourceOf(shared)

            val (seen, ended) = tail(shared, source, listOf(0, 0, 0, 0), count = 4)

            seen.assert().containsExactly(0L, 1L, 2L, 3L)
            ended!!.message.assert().isEqualTo(READ_ENOUGH)
            gaps.met.assert().isEmpty()
            source.close()
        }

    @Test
    fun `a record carrying no leader epoch is read on and compares nothing`(): Unit = runBlocking {
        val shared = consumer()
        val source = sourceOf(shared)

        // The epoch before the one that carries none is the one a later record is compared with.
        val (seen, ended) = tail(shared, source, listOf(5, null, 5, 2), count = 4)

        seen.assert().containsExactly(0L, 1L, 2L)
        (ended as RecreatedTopicException).previous.assert().isEqualTo(5)
        gaps.met.assert().containsExactly(topic to 0)
        source.close()
    }

    @Test
    fun `a partition that ends before a running read's offset ends the read under the earliest policy too`(): Unit =
        runBlocking {
            // #7495: the end drops below a read's offset only when the topic was created again (or truncated), so the
            // earliest policy, which decides an offset the retention deleted, does not place it at the new start.
            val shared = consumer()
            val source = sourceOf(shared, OffsetGapPolicy.EARLIEST)
            val seen = CopyOnWriteArrayList<Long>()
            val reading = async(Dispatchers.Default) {
                runCatching {
                    source.read(topic, 0, ReadPosition.Resume.of(0)).filterIsInstance<SourceMessage>()
                        .collect { seen += it.offset }
                }.exceptionOrNull()
            }
            eventually { shared.assignment() == setOf(zero) }
            shared.updateEndOffsets(mapOf(zero to 2L))
            shared.addRecord(record(0, 3))
            shared.addRecord(record(1, 3))
            eventually { seen.size == 2 }
            // The topic created again: its partition ends before the read's offset, and holds a record of its own. All
            // of it in one poll, since that poll ends the read and closes the consumer (#7652).
            shared.schedulePollTask {
                shared.updateEndOffsets(mapOf(zero to 1L))
                shared.setPollException(OffsetOutOfRangeException(mapOf(zero to 2L)))
                shared.addRecord(record(0, 0))
            }

            val ended = withTimeout(10.seconds) { reading.await() }
            ended.assert().isInstanceOf(OffsetGapException::class.java)
            ended!!.message.assert().contains("ends at 1, before offset 2")
            // Nothing of the new topic is handed on.
            seen.assert().containsExactly(0L, 1L)
            gaps.met.assert().containsExactly(topic to 0)
            source.close()
        }

    @Test
    fun `a read placed past its partition's end fails under the earliest policy too, tail or bounded`(): Unit =
        runBlocking {
            val ended = { consumer().apply { updateEndOffsets(mapOf(zero to 3L)) } }
            val source = KafkaPartitionedSource(
                { ended() },
                1.milliseconds,
                offsetGap = OffsetGapPolicy.EARLIEST,
                observer = gaps,
            )
            val tail = runCatching {
                withTimeout(10.seconds) { source.read(topic, 0, ReadPosition.Resume.of(10)).toList() }
            }.exceptionOrNull()
            tail.assert().isInstanceOf(OffsetGapException::class.java)
            tail!!.message.assert().contains("ends at 3, before offset 10")
            val bounded = runCatching {
                withTimeout(10.seconds) { source.read(topic, 0, ReadPosition.Resume.of(10), 20).toList() }
            }
            bounded.exceptionOrNull().assert().isInstanceOf(OffsetGapException::class.java)
            gaps.met.assert().containsExactly(topic to 0, topic to 0)
            source.close()
        }

    @Test
    fun `a second read of a partition ends at a lower leader epoch, as the tail does`(): Unit = runBlocking {
        // #7495: a subscription catching up reads a partition the shared tail reads already, through a consumer of
        // its own.
        val shared = consumer()
        val own = consumer()
        val source = KafkaPartitionedSource(
            { name -> if (name.startsWith("tail.")) shared else own },
            pollTimeout = 1.milliseconds,
            observer = gaps,
        )
        val tailing = async(Dispatchers.Default) {
            runCatching { source.read(topic, 0, ReadPosition.Resume.of(0)).collect {} }
        }
        eventually { shared.assignment() == setOf(zero) }
        val seen = CopyOnWriteArrayList<Long>()
        val second = async(Dispatchers.Default) {
            runCatching {
                source.read(topic, 0, ReadPosition.Resume.of(0)).filterIsInstance<SourceMessage>()
                    .collect { seen += it.offset }
            }.exceptionOrNull()
        }
        eventually { own.assignment() == setOf(zero) }
        arriveInOnePoll(own, listOf(4, 4, 0, 0))

        val ended = withTimeout(10.seconds) { second.await() }
        ended.assert().isInstanceOf(RecreatedTopicException::class.java)
        (ended as RecreatedTopicException).offset.assert().isEqualTo(2L)
        ended.previous.assert().isEqualTo(4)
        seen.assert().containsExactly(0L, 1L)
        gaps.met.assert().containsExactly(topic to 0)
        tailing.cancel()
        source.close()
    }

    @Test
    fun `a bounded read whose partition already ends below its target fails as a gap under either policy`(): Unit =
        runBlocking {
            listOf(OffsetGapPolicy.FAIL, OffsetGapPolicy.EARLIEST).forEach { policy ->
                val mock = consumer().apply { updateEndOffsets(mapOf(zero to 1L)) }
                val source = sourceOf(mock, policy)

                val ended = runCatching {
                    withTimeout(10.seconds) { source.read(topic, 0, ReadPosition.Resume.of(0L), 3L).toList() }
                }
                    .exceptionOrNull()

                ended.assert().isInstanceOf(OffsetGapException::class.java)
                (ended as OffsetGapException).let {
                    it.offset.assert().isEqualTo(3L)
                    it.start.assert().isEqualTo(0L)
                    it.end.assert().isEqualTo(1L)
                    it.message.assert().contains("ends at 1, before offset 3")
                }
                gaps.met.assert().containsExactly(topic to 0)
                gaps.met.clear()
                source.close()
            }
        }

    @Test
    fun `a bounded read whose partition is recreated shorter while reading ends as a gap`(): Unit = runBlocking {
        val shared = consumer().apply { updateEndOffsets(mapOf(zero to 3L)) }
        val source = sourceOf(shared, OffsetGapPolicy.EARLIEST)
        val firstSeen = CompletableDeferred<Unit>()
        val seen = CopyOnWriteArrayList<Long>()
        val reading = async(Dispatchers.Default) {
            runCatching {
                source.read(topic, 0, ReadPosition.Resume.of(0L), 3L).filterIsInstance<SourceMessage>().collect {
                    seen += it.offset
                    firstSeen.complete(Unit)
                }
            }.exceptionOrNull()
        }
        eventually { shared.assignment() == setOf(zero) }
        // Deliver offset 0 of the old topic (epoch 0), then recreate the topic shorter (end 2, below target 3) with
        // one record at equal epoch 0 so neither OffsetOutOfRangeException nor LeaderEpochs fires.
        shared.schedulePollTask { shared.addRecord(record(0, 0)) }
        withTimeout(10.seconds) { firstSeen.await() }
        shared.schedulePollTask {
            shared.updateEndOffsets(mapOf(zero to 2L))
            shared.addRecord(record(1, 0))
        }

        val ended = withTimeout(10.seconds) { reading.await() }
        ended.assert().isInstanceOf(OffsetGapException::class.java)
        (ended as OffsetGapException).let {
            it.offset.assert().isEqualTo(3L)
            it.start.assert().isEqualTo(0L)
            it.end.assert().isEqualTo(2L)
            it.message.assert().contains("ends at 2, before offset 3")
        }
        seen.assert().containsExactly(0L, 1L)
        gaps.met.assert().containsExactly(topic to 0)
        source.close()
    }

    @Test
    fun `a bounded read makes no extra endOffsets call on the happy path and skips empty polls once position passes until`():
        Unit = runBlocking {
        var endChecks = 0
        val mock = object : MockConsumer<String, ByteArray>("earliest") {
            override fun endOffsets(partitions: Collection<TopicPartition>): Map<TopicPartition, Long> {
                endChecks++
                return super.endOffsets(partitions)
            }
        }.apply {
            updateBeginningOffsets(mapOf(zero to 0L))
            updateEndOffsets(mapOf(zero to 3L))
        }
        mock.schedulePollTask { (0L..2L).forEach { mock.addRecord(record(it, 0)) } }
        val source = sourceOf(mock)

        val read = withTimeout(10.seconds) {
            source.read(topic, 0, ReadPosition.Resume.of(0L), 3L).filterIsInstance<SourceMessage>().toList()
        }

        read.map { it.offset }.assert().containsExactly(0L, 1L, 2L)
        // Only once, in place().
        endChecks.assert().isEqualTo(1)
        source.close()
    }

    @Test
    fun `a bounded read completes without calling endOffsets again when an empty poll advances position to until`():
        Unit = runBlocking {
        var endChecks = 0
        val mock = object : MockConsumer<String, ByteArray>("earliest") {
            override fun endOffsets(partitions: Collection<TopicPartition>): Map<TopicPartition, Long> {
                endChecks++
                return super.endOffsets(partitions)
            }
        }.apply {
            updateBeginningOffsets(mapOf(zero to 0L))
            updateEndOffsets(mapOf(zero to 2L))
        }
        // Control record / transaction marker at offset 1: poll returns empty and advances position to until (2).
        mock.schedulePollTask { mock.seek(zero, 2L) }
        val source = sourceOf(mock)

        val read = withTimeout(10.seconds) { source.read(topic, 0, ReadPosition.Resume.of(1L), 2L).toList() }

        read.assert().containsExactly(AdvancedTo.of(2L, null))
        endChecks.assert().isEqualTo(1)
        source.close()
    }

    @Test
    fun `a bounded read keeps polling across an empty poll while the partition still reaches its target`(): Unit =
        runBlocking {
            var endChecks = 0
            val mock = object : MockConsumer<String, ByteArray>("earliest") {
                override fun endOffsets(partitions: Collection<TopicPartition>): Map<TopicPartition, Long> {
                    endChecks++
                    return super.endOffsets(partitions)
                }
            }.apply {
                updateBeginningOffsets(mapOf(zero to 0L))
                updateEndOffsets(mapOf(zero to 3L))
            }
            // Poll 1: offset 0. Poll 2: empty (slow broker, end is still 3 >= 3). Poll 3: offsets 1 and 2.
            mock.schedulePollTask { mock.addRecord(record(0, 0)) }
            mock.schedulePollTask { }
            mock.schedulePollTask {
                mock.addRecord(record(1, 0))
                mock.addRecord(record(2, 0))
            }
            val source = sourceOf(mock)

            val read = withTimeout(10.seconds) {
                source.read(topic, 0, ReadPosition.Resume.of(0L), 3L).filterIsInstance<SourceMessage>().toList()
            }

            read.map { it.offset }.assert().containsExactly(0L, 1L, 2L)
            gaps.met.assert().isEmpty()
            // Once in place(), once on the empty poll (and not on the non-empty polls).
            endChecks.assert().isEqualTo(2)
            source.close()
        }

    @Test
    fun `a bounded read whose retained start moves past until under earliest completes without hanging`(): Unit =
        runBlocking {
            val mock = consumer().apply { updateEndOffsets(mapOf(zero to 6L)) }
            mock.schedulePollTask {
                mock.updateBeginningOffsets(mapOf(zero to 4L))
                mock.setPollException(OffsetOutOfRangeException("deleted", mapOf(zero to 0L)))
            }
            val source = sourceOf(mock, OffsetGapPolicy.EARLIEST)

            val read = withTimeout(10.seconds) { source.read(topic, 0, ReadPosition.Resume.of(0L), 3L).toList() }

            read.assert().containsExactly(SourceGap.of(0L, 4L))
            gaps.met.assert().containsExactly(topic to 0)
            source.close()
        }

    private companion object {
        /** How a tail that handed on every record it was to read ends itself. */
        const val READ_ENOUGH = "read enough"

        /** More records than a tail's channel holds (`SharedTopicConsumer`'s buffer, 1,024). */
        const val MANY = 1_200
    }
}
