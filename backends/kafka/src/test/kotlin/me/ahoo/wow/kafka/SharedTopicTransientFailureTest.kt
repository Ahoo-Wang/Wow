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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.transport.OffsetGapException
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.clients.consumer.OffsetOutOfRangeException
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.InconsistentTopicIdException
import org.apache.kafka.common.errors.NotEnoughReplicasAfterAppendException
import org.apache.kafka.common.errors.NotLeaderOrFollowerException
import org.apache.kafka.common.errors.SaslAuthenticationException
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.errors.UnknownTopicIdException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Broker unavailability during placement offset lookups fails only the partitions being placed, bounds the lookup
 * timeout when healthy partitions are already placed, and guarantees a poll turn before draining queued rejoins
 * (#10713). A topic that is gone ends every tail of it instead.
 */
class SharedTopicTransientFailureTest {
    private val topic = "wow.shop.order.receipts"
    private val zero = TopicPartition(topic, 0)
    private val one = TopicPartition(topic, 1)
    private val two = TopicPartition(topic, 2)

    private class Tail(partitions: List<TopicPartition>) : MockConsumer<String, ByteArray>("none") {
        val sought = ConcurrentHashMap<Int, Int>()
        val startTimeouts = CopyOnWriteArrayList<Duration?>()
        val endTimeouts = CopyOnWriteArrayList<Duration?>()
        val events = CopyOnWriteArrayList<String>()

        @Volatile
        var starts: KafkaException? = null

        @Volatile
        var ends: KafkaException? = null

        @Volatile
        var onStartLookup: ((Collection<TopicPartition>) -> Unit)? = null

        init {
            updateBeginningOffsets(partitions.associateWith { 0L })
            updateEndOffsets(partitions.associateWith { 0L })
        }

        override fun beginningOffsets(partitions: Collection<TopicPartition>): Map<TopicPartition, Long> =
            lookupStarts(partitions, null)

        override fun beginningOffsets(
            partitions: Collection<TopicPartition>,
            timeout: Duration,
        ): Map<TopicPartition, Long> = lookupStarts(partitions, timeout)

        private fun lookupStarts(partitions: Collection<TopicPartition>, timeout: Duration?): Map<TopicPartition, Long> {
            startTimeouts += timeout
            events += "starts:${partitions.map { it.partition() }.sorted()}"
            onStartLookup?.invoke(partitions)
            starts?.let { throw it }
            return super.beginningOffsets(partitions)
        }

        override fun endOffsets(partitions: Collection<TopicPartition>): Map<TopicPartition, Long> =
            lookupEnds(partitions, null)

        override fun endOffsets(partitions: Collection<TopicPartition>, timeout: Duration): Map<TopicPartition, Long> =
            lookupEnds(partitions, timeout)

        private fun lookupEnds(partitions: Collection<TopicPartition>, timeout: Duration?): Map<TopicPartition, Long> {
            endTimeouts += timeout
            ends?.let { throw it }
            return super.endOffsets(partitions)
        }

        override fun seek(partition: TopicPartition, offset: Long) {
            sought.merge(partition.partition(), 1, Int::plus)
            super.seek(partition, offset)
        }

        override fun poll(timeout: Duration): ConsumerRecords<String, ByteArray> {
            val polled = super.poll(timeout)
            if (!polled.isEmpty) {
                events += "poll:${polled.partitions().map { it.partition() }.sorted()}"
            }
            return polled
        }
    }

    private fun record(partition: Int, offset: Long) =
        ConsumerRecord(topic, partition, offset, "k$partition-$offset", "v$offset".toByteArray())

    private suspend fun eventually(condition: () -> Boolean) {
        withTimeout(10.seconds) {
            while (!condition()) {
                delay(5)
            }
        }
    }

    /** A partition joins as [fail] has its offset lookups throw [failure]: it fails alone, the placed one reads on. */
    private fun joiningFails(
        failure: KafkaException = TimeoutException("Failed to get offsets by times in 5000ms"),
        fail: (Tail, KafkaException?) -> Unit,
    ): Unit = runBlocking {
        val tail = Tail(listOf(zero, one))
        val made = AtomicInteger()
        val gaps = OffsetGapObserver()
        val source = KafkaPartitionedSource(
            {
                made.incrementAndGet()
                tail
            },
            pollTimeout = 1.milliseconds,
            observer = gaps,
        )
        val healthy = async(Dispatchers.Default) {
            source.read(topic, 0, ReadPosition.Resume.of(0)).filterIsInstance<SourceMessage>().take(2).toList()
        }
        eventually { tail.sought[0] == 1 }
        // Cold first placement uses the consumer's configured default timeout (1-arg overload).
        tail.startTimeouts.assert().containsExactly(null)
        tail.endTimeouts.assert().containsExactly(null)

        tail.addRecord(record(0, 0))
        eventually { tail.position(zero) == 1L }

        fail(tail, failure)
        val joining = withTimeout(10.seconds) {
            runCatching { source.read(topic, 1, ReadPosition.Resume.of(0)).toList() }.exceptionOrNull()
        }
        joining.assert().isInstanceOf(TransportUnavailableException::class.java)
        causesOf(checkNotNull(joining)).toList().assert().contains(failure)
        eventually { tail.assignment() == setOf(zero) }
        // With partition 0 already placed, the joining lookup uses the bounded 5s timeout.
        tail.startTimeouts.last().assert().isEqualTo(Duration.ofSeconds(5))

        fail(tail, null)
        val again = async(Dispatchers.Default) {
            source.read(topic, 1, ReadPosition.Resume.of(0)).filterIsInstance<SourceMessage>().take(1).toList()
        }
        eventually { tail.assignment() == setOf(zero, one) && tail.sought[1] == 1 }
        tail.endTimeouts.last().assert().isEqualTo(Duration.ofSeconds(5))
        tail.addRecord(record(1, 0))
        tail.addRecord(record(0, 1))
        withTimeout(10.seconds) {
            again.await().map { it.offset }.assert().containsExactly(0L)
            healthy.await().map { it.offset }.assert().containsExactly(0L, 1L)
        }
        tail.sought.toMap().assert().isEqualTo(mapOf(0 to 1, 1 to 1))
        made.get().assert().isEqualTo(1)
        gaps.met.assert().isEmpty()
        source.close()
    }

    @Test
    fun `a joining partition whose start the broker does not tell in time fails alone`() =
        joiningFails { tail, failure -> tail.starts = failure }

    @Test
    fun `a joining partition whose end the broker does not tell in time fails alone`() =
        joiningFails { tail, failure -> tail.ends = failure }

    @Test
    fun `a joining partition whose leader moved fails alone`() =
        joiningFails(NotLeaderOrFollowerException("moved")) { tail, failure -> tail.starts = failure }

    @Test
    fun `a joining partition whose leader lost its replicas fails alone`() =
        joiningFails(NotEnoughReplicasAfterAppendException("1 of 2")) { tail, failure -> tail.ends = failure }

    @Test
    fun `two partitions joining together fail placement while a placed third reads on`(): Unit = runBlocking {
        val tail = Tail(listOf(zero, one, two))
        val shared = SharedTopicConsumer(topic, { tail }, pollTimeout = 1.milliseconds, dispatcher = Dispatchers.IO)
        val healthy = checkNotNull(shared.join(0, ReadPosition.Resume.of(0)))
        eventually { tail.sought[0] == 1 }

        // Join partitions 1 and 2 together while offset lookups time out; both fail while partition 0 stays placed.
        tail.starts = TimeoutException("leader unavailable")
        val first = checkNotNull(shared.join(1, ReadPosition.Resume.of(0)))
        val second = checkNotNull(shared.join(2, ReadPosition.Resume.of(0)))
        withTimeout(10.seconds) {
            first.channel.receiveCatching().exceptionOrNull().assert()
                .isInstanceOf(TransportUnavailableException::class.java)
            second.channel.receiveCatching().exceptionOrNull().assert()
                .isInstanceOf(TransportUnavailableException::class.java)
        }
        eventually { tail.assignment() == setOf(zero) }
        tail.addRecord(record(0, 0))
        (withTimeout(10.seconds) { healthy.channel.receive() } as SourceMessage).offset.assert().isEqualTo(0L)
        tail.sought.toMap().assert().isEqualTo(mapOf(0 to 1))
        shared.close()
    }

    @Test
    fun `queued rejoins after a failed placement do not starve already-placed partitions`(): Unit = runBlocking {
        val tail = Tail(listOf(zero, one, two))
        val shared = SharedTopicConsumer(topic, { tail }, pollTimeout = 1.milliseconds, dispatcher = Dispatchers.IO)
        val healthy = checkNotNull(shared.join(0, ReadPosition.Resume.of(0)))
        eventually { tail.sought[0] == 1 }
        tail.events.clear()

        // While partition 1's lookup is in flight (and about to time out), enqueue partition 2 into session.changes
        // and make a record ready on healthy partition 0. Partition 0 must be polled BEFORE partition 2's lookup runs.
        var queuedSecond: SharedTopicConsumer.Reader? = null
        tail.starts = TimeoutException("partition 1 and 2 unavailable")
        tail.onStartLookup = { partitions ->
            if (partitions.any { it.partition() == 1 }) {
                queuedSecond = checkNotNull(shared.join(2, ReadPosition.Resume.of(0)))
                tail.addRecord(record(0, 0))
            }
        }
        val first = checkNotNull(shared.join(1, ReadPosition.Resume.of(0)))
        withTimeout(10.seconds) {
            first.channel.receiveCatching().exceptionOrNull().assert()
                .isInstanceOf(TransportUnavailableException::class.java)
            (healthy.channel.receive() as SourceMessage).offset.assert().isEqualTo(0L)
            checkNotNull(queuedSecond).channel.receiveCatching().exceptionOrNull().assert()
                .isInstanceOf(TransportUnavailableException::class.java)
        }
        val firstLookup = tail.events.indexOf("starts:[1]")
        val healthyPoll = tail.events.indexOf("poll:[0]")
        val secondLookup = tail.events.indexOf("starts:[2]")
        firstLookup.assert().isGreaterThanOrEqualTo(0)
        healthyPoll.assert().isGreaterThan(firstLookup)
        secondLookup.assert().isGreaterThan(healthyPoll)
        tail.sought.toMap().assert().isEqualTo(mapOf(0 to 1))
        shared.close()
    }

    @Test
    fun `with no partition placed the failed placement ends the session and closes its consumer`(): Unit = runBlocking {
        val first = Tail(listOf(zero)).apply { starts = TimeoutException("no answer") }
        val second = Tail(listOf(zero))
        val made = ArrayDeque(listOf(first, second))
        val source = KafkaPartitionedSource({ made.removeFirst() }, 1.milliseconds)
        withTimeout(10.seconds) {
            runCatching { source.read(topic, 0, ReadPosition.Resume.of(0)).toList() }.exceptionOrNull()
        }
            .assert().isInstanceOf(TransportUnavailableException::class.java)
        eventually { first.closed() }
        val again = async(Dispatchers.Default) {
            source.read(topic, 0, ReadPosition.Resume.of(0)).filterIsInstance<SourceMessage>().take(1).toList()
        }
        eventually { second.sought[0] == 1 }
        second.addRecord(record(0, 0))
        withTimeout(10.seconds) { again.await() }.map { it.offset }.assert().containsExactly(0L)
        source.close()
    }

    @Test
    fun `a partition out of range whose offsets the broker does not tell fails alone, its gap still met next`(): Unit =
        runBlocking {
            val tail = Tail(listOf(zero, one))
            val gaps = OffsetGapObserver()
            val source = KafkaPartitionedSource({ tail }, 1.milliseconds, observer = gaps)
            val failing = async(Dispatchers.Default) {
                runCatching { source.read(topic, 0, ReadPosition.Resume.of(0)).toList() }.exceptionOrNull()
            }
            val healthy = async(Dispatchers.Default) {
                source.read(topic, 1, ReadPosition.Resume.of(0)).filterIsInstance<SourceMessage>().take(1).toList()
            }
            eventually { tail.sought.size == 2 }
            tail.schedulePollTask {
                tail.updateBeginningOffsets(mapOf(zero to 4L))
                tail.updateEndOffsets(mapOf(zero to 6L))
                tail.starts = TimeoutException("no answer")
                tail.setPollException(OffsetOutOfRangeException("deleted", mapOf(zero to 0L)))
            }
            withTimeout(10.seconds) { failing.await() }.assert().isInstanceOf(TransportUnavailableException::class.java)
            gaps.met.assert().isEmpty()
            tail.starts = null
            withTimeout(10.seconds) {
                runCatching { source.read(topic, 0, ReadPosition.Resume.of(0)).toList() }.exceptionOrNull()
            }
                .assert().isInstanceOf(OffsetGapException::class.java)
            gaps.met.assert().containsExactly(topic to 0)
            tail.addRecord(record(1, 0))
            withTimeout(10.seconds) { healthy.await() }.map { it.offset }.assert().containsExactly(0L)
            tail.sought[1].assert().isEqualTo(1)
            source.close()
        }

    @Test
    fun `a topic gone or a failure that is no unavailability ends every tail, translated`(): Unit = runBlocking {
        val cases = listOf(
            UnknownTopicOrPartitionException("deleted") to TransportUnavailableException::class.java,
            UnknownTopicIdException("unknown id") to TransportUnavailableException::class.java,
            InconsistentTopicIdException("recreated") to TransportUnavailableException::class.java,
            TopicAuthorizationException("denied") to TransportUnavailableException::class.java,
            SaslAuthenticationException("bad creds") to TransportUnavailableException::class.java,
            KafkaException("defect") to KafkaException::class.java,
        )
        cases.forEach { (failure, expectedType) ->
            val placeTail = Tail(listOf(zero, one))
            KafkaPartitionedSource({ placeTail }, 1.milliseconds).use { source ->
                val placed = async(Dispatchers.Default) {
                    runCatching { source.read(topic, 0, ReadPosition.Resume.of(0)).toList() }.exceptionOrNull()
                }
                eventually { placeTail.sought[0] == 1 }
                placeTail.starts = failure
                val joining = withTimeout(10.seconds) {
                    runCatching { source.read(topic, 1, ReadPosition.Resume.of(0)).toList() }.exceptionOrNull()
                }
                listOf(joining, withTimeout(10.seconds) { placed.await() }).forEach { ended ->
                    ended.assert().isInstanceOf(expectedType)
                    causesOf(checkNotNull(ended)).toList().assert().describedAs("what ended a tail").contains(failure)
                }
                eventually { placeTail.closed() }
            }
        }
    }
}
