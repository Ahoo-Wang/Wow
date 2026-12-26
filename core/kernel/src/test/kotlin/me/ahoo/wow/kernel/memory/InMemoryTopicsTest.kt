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

package me.ahoo.wow.kernel.memory

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.transport.TransportUnavailableException
import me.ahoo.wow.spi.transport.TruncatedPartitionException
import me.ahoo.wow.tck.transport.TopicTransportSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

class InMemoryTopicsTest : TopicTransportSpec() {
    private val topics = InMemoryTopics()
    private val created = AtomicInteger()

    override val producer: TopicProducer = topics
    override val source: PartitionedSource = topics

    override suspend fun newTopic(partitions: Int): String =
        "topic-${created.incrementAndGet()}".also { topics.create(it, partitions) }

    override fun sourceWith(policy: OffsetGapPolicy): PartitionedSource = object : PartitionedSource by topics {
        override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?) =
            kotlinx.coroutines.flow.flow {
                val previous = topics.offsetGap
                topics.offsetGap = policy
                try {
                    topics.read(topic, partition, from, until).collect { emit(it) }
                } finally {
                    topics.offsetGap = previous
                }
            }
    }

    override suspend fun retain(topic: String, partition: Int, from: Long): Boolean {
        topics.retain(topic, partition, from)
        return true
    }

    override suspend fun truncate(topic: String, partition: Int, toOffset: Long, newEpoch: Int): Boolean {
        topics.truncate(topic, partition, toOffset, newEpoch)
        return true
    }

    override suspend fun setLeaderEpoch(topic: String, partition: Int, epoch: Int): Boolean {
        topics.setLeaderEpoch(topic, partition, epoch)
        return true
    }

    override suspend fun recreate(topic: String, partitions: Int): Boolean {
        topics.recreate(topic, partitions)
        return true
    }

    override suspend fun advanceEmpty(topic: String, partition: Int, count: Long): Boolean {
        topics.advanceEmpty(topic, partition, count)
        return true
    }

    @Test
    fun `a failing broker should acknowledge nothing`(): Unit = runBlocking {
        val topics = InMemoryTopics(1)
        topics.failure = IllegalStateException("down")
        assertThrows<IllegalStateException> {
            runBlocking { topics.send("t", TopicMessage.of("k", byteArrayOf(1), 0)) }
        }
        topics.messages("t").assert().isEmpty()
        topics.failure = null
        topics.send("t", TopicMessage.of("k", byteArrayOf(1), 0))
        topics.messages("t").single().offset.assert().isEqualTo(0L)
    }

    @Test
    fun `a batch naming a partition its topic lacks should be refused whole, saying so`(): Unit = runBlocking {
        val topics = InMemoryTopics(1).also { it.create("t", 2) }
        val batch = listOf(TopicMessage.of("k", byteArrayOf(1), 0), TopicMessage.of("k", byteArrayOf(4), 2))
        assertThrows<TransportUnavailableException> { runBlocking { topics.send("t", batch) } }
            .message.assert().contains("topic t has 2 partitions", "none numbered 2")
        topics.messages("t").assert().isEmpty()
        topics.grow("t", 4)
        topics.send("t", batch)
        (0 until 4).map { topics.offsets("t", it).end }.assert().containsExactly(1L, 0L, 1L, 0L)
    }

    @Test
    fun `retention should drop the oldest messages and keep the offsets`(): Unit = runBlocking {
        val topics = InMemoryTopics(1)
        topics.send("t", (0 until 4).map { TopicMessage.of("k", byteArrayOf(it.toByte()), 0) })
        topics.retain("t", 0, 2)
        topics.offsets("t", 0).assert().isEqualTo(PartitionOffsets.of(2, 4))
        val signals = topics.read("t", 0, ReadPosition.First.of(0), 4).toList()
        signals[0].assert().isEqualTo(SourceGap.of(0, 2))
        signals.filterIsInstance<SourceMessage>().map { it.offset }.assert().containsExactly(2L, 3L)
        topics.send("t", TopicMessage.of("k", byteArrayOf(9), 0))
        topics.messages("t").map { it.offset }.assert().containsExactly(2L, 3L, 4L)
        topics.retain("t", 0, 10)
        topics.offsets("t", 0).assert().isEqualTo(PartitionOffsets.of(5, 5))
    }

    @Test
    fun `a partition should keep its last messages alone, however long the stream (X-33)`(): Unit = runBlocking {
        val topics = InMemoryTopics(2)
        topics.retention = 100
        val value = ByteArray(1024)
        // A long stream, 200 batches of 500 messages over two partitions: each keeps its last 100, all along.
        repeat(200) { batch ->
            topics.send("t", (0 until 500).map { TopicMessage.of("k-${batch * 500 + it}", value, it % 2) })
            topics.messages("t").size.assert().isLessThanOrEqualTo(200)
        }
        (0..1).forEach { partition ->
            val offsets = topics.offsets("t", partition)
            (offsets.end - offsets.start).assert().isEqualTo(100L)
            // A first reader behind the messages kept emits a SourceGap and reads on from the oldest kept.
            topics.read("t", partition, ReadPosition.First.of(0), offsets.end).toList()
                .filterIsInstance<SourceMessage>().map { it.offset }.assert()
                .isEqualTo((offsets.start until offsets.end).toList())
        }
        (topics.offsets("t", 0).end + topics.offsets("t", 1).end).assert().isEqualTo(100_000L)
    }

    @Test
    fun `a partition should keep the default retention unless set, and at least one message`(): Unit = runBlocking {
        val topics = InMemoryTopics(1)
        topics.retention.assert().isEqualTo(InMemoryTopics.DEFAULT_RETENTION)
        topics.send("t", (0..InMemoryTopics.DEFAULT_RETENTION).map { TopicMessage.of("k", byteArrayOf(1), 0) })
        topics.offsets("t", 0).assert().isEqualTo(PartitionOffsets.of(1, InMemoryTopics.DEFAULT_RETENTION + 1L))
        assertThrows<IllegalArgumentException> { topics.retention = 0 }
    }

    @Test
    fun `bounded read should handle empty ranges, wait up to until, and complete past retention`(): Unit = runBlocking {
        val topics = InMemoryTopics(1)
        topics.send("t", (0 until 4).map { TopicMessage.of("k", byteArrayOf(it.toByte()), 0) })
        topics.read("t", 0, ReadPosition.Resume.of(2), 2).toList().assert().isEmpty()
        topics.read("t", 0, ReadPosition.Resume.of(4), 2).toList().assert().isEmpty()
        topics.read("t", 0, ReadPosition.Resume.of(1), 3).toList()
            .filterIsInstance<SourceMessage>().map { it.offset }.assert().containsExactly(1L, 2L)

        topics.send("t", listOf(TopicMessage.of("k", byteArrayOf(4), 0), TopicMessage.of("k", byteArrayOf(5), 0)))
        val read = async {
            topics.read("t", 0, ReadPosition.Resume.of(3), 6).toList()
                .filterIsInstance<SourceMessage>().map { it.offset }
        }
        withTimeout(5.seconds) { read.await() }.assert().containsExactly(3L, 4L, 5L)

        topics.retain("t", 0, 6)
        topics.read("t", 0, ReadPosition.First.of(0), 6).toList().assert().containsExactly(SourceGap.of(0, 6))
    }

    @Test
    fun `a message should describe itself without its bytes`() {
        TopicMessage.of("k", byteArrayOf(1, 2), 0, mapOf("h" to "v")).toString()
            .assert().isEqualTo("TopicMessage(key=k, partition=0, headers={h=v}, 2 bytes)")
        SourceMessage.of(3, "k", emptyMap(), byteArrayOf(1)).toString()
            .assert().isEqualTo("SourceMessage(offset=3, key=k, headers={}, 1 bytes)")
    }

    @Test
    fun `live reader catches truncate-and-regrow while parked and wakes reliably on recreate`(): Unit = runBlocking {
        val topics = InMemoryTopics(1, OffsetGapPolicy.FAIL).also { it.create("t", 1) }
        topics.setLeaderEpoch("t", 0, 1)
        topics.send("t", (0 until 3).map { TopicMessage.of("k", byteArrayOf(it.toByte()), 0) })

        val seen = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reading = async {
            runCatching {
                topics.read("t", 0, ReadPosition.First.of(0L)).collect { signal ->
                    if (signal is SourceMessage && signal.offset == 2L) seen.complete(Unit)
                }
            }.exceptionOrNull()
        }
        withTimeout(5.seconds) { seen.await() }
        // Truncate back to offset 1 and immediately regrow to offset 4 under epoch 2 while the live reader is parked.
        topics.truncate("t", 0, toOffset = 1L, newEpoch = 2)
        topics.send("t", (0 until 3).map { TopicMessage.of("k", byteArrayOf(it.toByte()), 0) })
        val failure = withTimeout(5.seconds) { reading.await() }
        failure.assert().isInstanceOf(TruncatedPartitionException::class.java)
        (failure as TruncatedPartitionException).divergedAt.assert().isEqualTo(1L)

        // Recreating a topic wakes a live reader even if it parks right as recreate swaps the topic.
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        topics.send("r", TopicMessage.of("k", byteArrayOf(1), 0))
        val recreatedRead = async {
            runCatching {
                topics.read("r", 0, ReadPosition.First.of(0L)).collect {
                    if (it is SourceMessage) ready.complete(Unit)
                }
            }.exceptionOrNull()
        }
        withTimeout(5.seconds) { ready.await() }
        topics.recreate("r", 1)
        withTimeout(5.seconds) { recreatedRead.await() }
            .assert().isInstanceOf(me.ahoo.wow.spi.transport.OffsetGapException::class.java)
    }
}
