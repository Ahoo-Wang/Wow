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

package me.ahoo.wow.tck.transport

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.OffsetGapException
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.RecreatedTopicException
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.SourceSignal
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.transport.TopicTransportOptions
import me.ahoo.wow.spi.transport.TransportConfig
import me.ahoo.wow.spi.transport.TransportProvider
import me.ahoo.wow.spi.transport.TransportUnavailableException
import me.ahoo.wow.spi.transport.TruncatedPartitionException
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The contract of a topic transport, a [TopicProducer] and the [PartitionedSource] over the same
 * broker, that every transport passes. A transport's test extends it, supplies both and creates the topics; each
 * test writes to a topic of its own.
 */
@WowSpi
abstract class TopicTransportSpec {
    protected abstract val producer: TopicProducer
    protected abstract val source: PartitionedSource

    /** A topic no other test writes to, with [partitions] partitions. */
    protected abstract suspend fun newTopic(partitions: Int): String

    /** How long a read may take to see what was sent. */
    protected open val readTimeout: Duration = 30.seconds

    /**
     * The provider of this transport and a configuration it opens one from, for the check that it reads only the
     * options it declares; null for a transport no provider opens (the topics in memory).
     */
    protected open fun provided(): Pair<TransportProvider, TransportConfig>? = null

    /**
     * Opens a [PartitionedSource] with [policy] against the same broker for gap-policy contract tests, or null when
     * the transport test does not supply alternate-policy sources.
     */
    protected open fun sourceWith(policy: OffsetGapPolicy): PartitionedSource? = null

    /**
     * Drops records of [partition] of [topic] before [from] so offsets start at [from]; returns false when the
     * transport harness does not expose retention trimming.
     */
    protected open suspend fun retain(topic: String, partition: Int, from: Long): Boolean = false

    /**
     * Truncates [partition] of [topic] back to [toOffset] under [newEpoch]; returns false when the transport harness
     * does not expose partition truncation.
     */
    protected open suspend fun truncate(topic: String, partition: Int, toOffset: Long, newEpoch: Int): Boolean = false

    /**
     * Sets the leader epoch of [partition] of [topic] for subsequent writes; returns false when unsupported.
     */
    protected open suspend fun setLeaderEpoch(topic: String, partition: Int, epoch: Int): Boolean = false

    /**
     * Deletes and recreates [topic] with [partitions] partitions at offset 0 and epoch 0; returns false when
     * unsupported.
     */
    protected open suspend fun recreate(topic: String, partitions: Int): Boolean = false

    /**
     * Advances [partition] of [topic]'s end offset by [count] without writing messages (simulating aborted
     * transactions or control batches); returns false when unsupported.
     */
    protected open suspend fun advanceEmpty(topic: String, partition: Int, count: Long): Boolean = false

    @Test
    fun `the transport should read only the options it declares, each declared once`() {
        val provided = provided()
        assumeTrue(provided != null, "No provider opens this transport.")
        val (provider, config) = checkNotNull(provided)
        provider.open(config).close()
        val declared = TopicTransportOptions.of(provider)
        declared.map { it.key }.assert().describedAs("option keys, the topic transports' among them")
            .doesNotHaveDuplicates()
        config.settings.read.assert().describedAs("the options the transport read").isSubsetOf(declared.map { it.key })
    }

    private suspend fun read(
        topic: String,
        partition: Int,
        from: ReadPosition,
        count: Int,
        reader: PartitionedSource = source,
    ): List<SourceMessage> = if (count == 0) {
        emptyList()
    } else {
        withTimeout(readTimeout) {
            reader.read(topic, partition, from).filterIsInstance<SourceMessage>().take(count).toList()
        }
    }

    private suspend fun readSignals(
        topic: String,
        partition: Int,
        from: ReadPosition,
        count: Int,
        reader: PartitionedSource = source,
    ): List<SourceSignal> = withTimeout(readTimeout) { reader.read(topic, partition, from).take(count).toList() }

    private fun message(
        key: String,
        value: String,
        headers: Map<String, String> = emptyMap(),
        partition: Int = 0,
    ) = TopicMessage.of(key, value.toByteArray(), partition, headers)

    private val SourceMessage.text: String get() = String(value)

    @Test
    fun `a topic should list its partitions`(): Unit = runBlocking {
        val topic = newTopic(3)
        source.partitions(topic).assert().containsExactly(0, 1, 2)
    }

    @Test
    fun `the messages of a key should be read back from their partition in the order sent`(): Unit = runBlocking {
        val topic = newTopic(3)
        val headers = mapOf("wow-kind" to "state-event", "wow-type" to "shop.order")
        producer.send(topic, (0 until 5).map { message("order-a", "a-$it", headers, partition = 1) })
        producer.send(topic, message("order-b", "b-0", partition = 2))
        producer.send(topic, message("order-a", "a-5", headers, partition = 1))
        val read = source.partitions(topic).flatMap { partition ->
            val end = source.offsets(topic, partition).end
            read(topic, partition, ReadPosition.First.of(), end.toInt()).map { partition to it }
        }
        read.size.assert().isEqualTo(7)
        val ofA = read.filter { it.second.key == "order-a" }
        ofA.map { it.first }.toSet().assert().containsExactly(1)
        ofA.map { it.second.text }.assert().containsExactly("a-0", "a-1", "a-2", "a-3", "a-4", "a-5")
        ofA.map { it.second.offset }.assert().isSortedAccordingTo(Comparator.naturalOrder())
        ofA.forEach { it.second.headers.assert().isEqualTo(headers) }
        read.single { it.second.key == "order-b" }.second.headers.assert().isEmpty()
    }

    @Test
    fun `a message should go to exactly the partition it names, whatever its key`(): Unit = runBlocking {
        val topic = newTopic(3)
        producer.send(topic, (0 until 3).map { message("same-key", "p-$it", partition = it) })
        (0 until 3).forEach { partition ->
            source.offsets(topic, partition).end.assert().isEqualTo(1L)
            read(topic, partition, ReadPosition.First.of(), 1).single().text.assert().isEqualTo("p-$partition")
        }
    }

    @Test
    fun `a message naming a partition the topic lacks should fail as unavailable, and be written nowhere`(): Unit =
        runBlocking {
            val topicPartitions = 2
            val topic = newTopic(topicPartitions)
            for (partition in listOf(topicPartitions, topicPartitions + 5)) {
                assertThrows<TransportUnavailableException> {
                    runBlocking { producer.send(topic, message("k", "lost", partition = partition)) }
                }
            }
            (0 until topicPartitions).forEach { source.offsets(topic, it).end.assert().isEqualTo(0L) }
            // The topic's own partitions take messages as before.
            producer.send(topic, message("k", "kept", partition = topicPartitions - 1))
            read(topic, topicPartitions - 1, ReadPosition.First.of(), 1).single().text.assert().isEqualTo("kept")
        }

    @Test
    fun `a bounded read should complete after the messages before its bound`(): Unit = runBlocking {
        val topic = newTopic(1)
        producer.send(topic, (0 until 5).map { message("k", "v-$it") })
        withTimeout(readTimeout) { source.read(topic, 0, ReadPosition.Resume.of(1), 4).toList() }
            .filterIsInstance<SourceMessage>()
            .map { it.text }.assert().containsExactly("v-1", "v-2", "v-3")
        withTimeout(readTimeout) { source.read(topic, 0, ReadPosition.Resume.of(3), 3).toList() }.assert().isEmpty()
        withTimeout(readTimeout) {
            source.read(topic, 0, ReadPosition.First.of(), source.offsets(topic, 0).end).toList()
        }.filterIsInstance<SourceMessage>().size.assert().isEqualTo(5)
    }

    @Test
    fun `the offsets should run from the first message retained to the next one written`(): Unit = runBlocking {
        val topic = newTopic(1)
        source.offsets(topic, 0).assert().isEqualTo(PartitionOffsets.of(0, 0))
        producer.send(topic, (0 until 3).map { message("k", "v-$it") })
        source.offsets(topic, 0).assert().isEqualTo(PartitionOffsets.of(0, 3))
    }

    @Test
    fun `the offsets of several partitions should be each one's own, and fail for one the topic lacks`(): Unit =
        runBlocking {
            val topic = newTopic(3)
            val partitions = listOf(0, 1, 2)
            source.offsets(topic, emptyList()).assert().isEmpty()
            source.offsets(topic, partitions).assert().isEqualTo(partitions.associateWith { PartitionOffsets.of(0, 0) })
            producer.send(topic, (0 until 2).map { message("k-1", "v-$it", partition = 1) })
            producer.send(topic, message("k-2", "v-0", partition = 2))
            source.offsets(topic, partitions).assert().isEqualTo(
                mapOf(0 to PartitionOffsets.of(0, 0), 1 to PartitionOffsets.of(0, 2), 2 to PartitionOffsets.of(0, 1)),
            )
            // Never an answer without it. Bounded: a broker's client may go on looking for the partition for a minute.
            runCatching { withTimeout(5.seconds) { source.offsets(topic, listOf(0, 99)) } }.isFailure.assert().isTrue()
        }

    @Test
    fun `a topic's incarnation should stay the same, and fail for a topic that does not exist`(): Unit = runBlocking {
        val topic = newTopic(1)
        val first = source.incarnation(topic)
        assumeTrue(first != null, "This source does not report topic incarnations.")
        checkNotNull(first).isNotBlank().assert().isTrue()
        source.incarnation(topic).assert().isEqualTo(first)
        runCatching { source.incarnation("$topic.never.created") }.isFailure.assert().isTrue()
    }

    @Test
    fun `a read should start at the offset given`(): Unit = runBlocking {
        val topic = newTopic(1)
        producer.send(topic, (0 until 4).map { message("k", "v-$it") })
        val read = read(topic, 0, ReadPosition.Resume.of(2), 2)
        read.map { it.offset }.assert().containsExactly(2L, 3L)
        read.map { it.text }.assert().containsExactly("v-2", "v-3")
    }

    @Test
    fun `a read should wait for the messages sent after it started`(): Unit = runBlocking {
        val topic = newTopic(1)
        producer.send(topic, message("k", "before"))
        val reading = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            read(topic, 0, ReadPosition.Resume.of(1), 2)
        }
        yield()
        producer.send(topic, message("k", "after-1"))
        producer.send(topic, message("k", "after-2"))
        reading.await().map { it.text }.assert().containsExactly("after-1", "after-2")
    }

    @Test
    fun `a read past the partition end should fail with OffsetGapException`(): Unit = runBlocking {
        val topic = newTopic(1)
        producer.send(topic, (0 until 2).map { message("k", "v-$it") })
        val failure = assertThrows<OffsetGapException> {
            withTimeout(readTimeout) { source.read(topic, 0, ReadPosition.Resume.of(5)).first() }
        }
        failure.topic.assert().isEqualTo(topic)
        failure.partition.assert().isEqualTo(0)
        failure.offset.assert().isEqualTo(5L)
        failure.end.assert().isEqualTo(2L)
    }

    @Test
    fun `a bounded read past the partition end should fail with OffsetGapException`(): Unit = runBlocking {
        val topic = newTopic(1)
        producer.send(topic, (0 until 2).map { message("k", "v-$it") })
        val failure = assertThrows<OffsetGapException> {
            withTimeout(readTimeout) { source.read(topic, 0, ReadPosition.Resume.of(0), 5).toList() }
        }
        failure.offset.assert().isEqualTo(5L)
        failure.end.assert().isEqualTo(2L)
    }

    @Test
    fun `a first read on a trimmed partition should emit a source gap and continue`(): Unit = runBlocking {
        val topic = newTopic(1)
        producer.send(topic, (0 until 4).map { message("k", "v-$it") })
        assumeTrue(retain(topic, 0, 2L), "Transport harness does not expose retention trimming.")
        val signals = readSignals(topic, 0, ReadPosition.First.of(0L), 3)
        signals[0].assert().isEqualTo(SourceGap.of(0L, 2L))
        (signals[1] as SourceMessage).text.assert().isEqualTo("v-2")
        (signals[2] as SourceMessage).text.assert().isEqualTo("v-3")
    }

    @Test
    fun `a resumed read behind the earliest retained offset should respect OffsetGapPolicy`(): Unit = runBlocking {
        val topic = newTopic(1)
        producer.send(topic, (0 until 4).map { message("k", "v-$it") })
        assumeTrue(retain(topic, 0, 2L), "Transport harness does not expose retention trimming.")
        val failSource = sourceWith(OffsetGapPolicy.FAIL) ?: source
        val gap = assertThrows<OffsetGapException> {
            withTimeout(readTimeout) { failSource.read(topic, 0, ReadPosition.Resume.of(0L)).first() }
        }
        gap.offset.assert().isEqualTo(0L)
        gap.start.assert().isEqualTo(2L)
        val earliestSource = sourceWith(OffsetGapPolicy.EARLIEST)
        assumeTrue(earliestSource != null, "Transport harness does not supply an EARLIEST source.")
        val signals = readSignals(topic, 0, ReadPosition.Resume.of(0L), 3, checkNotNull(earliestSource))
        signals[0].assert().isEqualTo(SourceGap.of(0L, 2L))
        (signals[1] as SourceMessage).text.assert().isEqualTo("v-2")
        (signals[2] as SourceMessage).text.assert().isEqualTo("v-3")
    }

    @Test
    fun `a resumed read with a diverged leader epoch should fail with TruncatedPartitionException`(): Unit = runBlocking {
        val topic = newTopic(1)
        producer.send(topic, (0 until 15).map { message("k", "old-$it") })
        assumeTrue(truncate(topic, 0, toOffset = 10L, newEpoch = 1), "Transport harness does not expose truncation.")
        producer.send(topic, (10 until 20).map { message("k", "new-$it") })
        val truncated = assertThrows<TruncatedPartitionException> {
            withTimeout(readTimeout) {
                source.read(topic, 0, ReadPosition.Resume.of(15L, leaderEpoch = 0)).first()
            }
        }
        truncated.offset.assert().isEqualTo(15L)
        truncated.leaderEpoch.assert().isEqualTo(0)
        truncated.divergedAt.assert().isEqualTo(10L)
        // Resuming with a null leader epoch still reads from the regrown partition.
        read(topic, 0, ReadPosition.Resume.of(15L, leaderEpoch = null), 1).single().text.assert().isEqualTo("new-15")
    }

    @Test
    fun `a read seeing a lower leader epoch on a recreated topic should fail with RecreatedTopicException`(): Unit =
        runBlocking {
            val topic = newTopic(1)
            assumeTrue(setLeaderEpoch(topic, 0, 2), "Transport harness does not expose leader epochs.")
            producer.send(topic, (0 until 3).map { message("k", "v-$it") })
            assumeTrue(recreate(topic, 1), "Transport harness does not expose topic recreation.")
            producer.send(topic, (0 until 5).map { message("k", "new-$it") })
            val failure = assertThrows<RecreatedTopicException> {
                withTimeout(readTimeout) {
                    source.read(topic, 0, ReadPosition.Resume.of(2L, leaderEpoch = 2)).first()
                }
            }
            failure.epoch.assert().isEqualTo(0)
            failure.previous.assert().isEqualTo(2)
        }

    @Test
    fun `a read past empty offsets should emit AdvancedTo`(): Unit = runBlocking {
        val topic = newTopic(1)
        producer.send(topic, message("k", "v-0"))
        assumeTrue(advanceEmpty(topic, 0, 2L), "Transport harness does not expose empty-offset advancement.")
        val signals = readSignals(topic, 0, ReadPosition.First.of(0L), 2)
        (signals[0] as SourceMessage).offset.assert().isEqualTo(0L)
        val advanced = signals[1] as AdvancedTo
        advanced.next.assert().isEqualTo(3L)
    }
}
