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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.clients.consumer.OffsetOutOfRangeException
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.DisconnectException
import org.apache.kafka.common.errors.NetworkException
import org.apache.kafka.common.errors.SaslAuthenticationException
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Transient broker unavailability during placement or polling does not tear down healthy partitions of a
 * [SharedTopicConsumer], while sustained poll outages and non-unavailable failures still end the session (#10713).
 */
class SharedTopicTransientFailureTest {
    private val topic = "wow.shop.order.receipts"
    private val zero = TopicPartition(topic, 0)
    private val one = TopicPartition(topic, 1)
    private val two = TopicPartition(topic, 2)

    private class Tail(partitions: List<TopicPartition>) : MockConsumer<String, ByteArray>("none") {
        val sought = ConcurrentHashMap<Int, Int>()
        val pollErrors = ConcurrentLinkedQueue<KafkaException?>()
        val stickyPollHits = AtomicInteger(0)

        @Volatile
        var starts: KafkaException? = null

        @Volatile
        var ends: KafkaException? = null

        @Volatile
        var stickyPollError: KafkaException? = null

        init {
            updateBeginningOffsets(partitions.associateWith { 0L })
            updateEndOffsets(partitions.associateWith { 0L })
        }

        override fun beginningOffsets(partitions: Collection<TopicPartition>): Map<TopicPartition, Long> {
            starts?.let { throw it }
            return super.beginningOffsets(partitions)
        }

        override fun endOffsets(partitions: Collection<TopicPartition>): Map<TopicPartition, Long> {
            ends?.let { throw it }
            return super.endOffsets(partitions)
        }

        override fun seek(partition: TopicPartition, offset: Long) {
            sought.merge(partition.partition(), 1, Int::plus)
            super.seek(partition, offset)
        }

        override fun poll(timeout: Duration): ConsumerRecords<String, ByteArray> {
            stickyPollError?.let {
                stickyPollHits.incrementAndGet()
                throw it
            }
            val next = pollErrors.poll()
            if (next != null) {
                throw next
            }
            return super.poll(timeout)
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

    private fun joiningFails(fail: (Tail, KafkaException?) -> Unit): Unit = runBlocking {
        val tail = Tail(listOf(zero, one))
        val made = AtomicInteger()
        val source = KafkaPartitionedSource(
            {
                made.incrementAndGet()
                tail
            },
            pollTimeout = 1.milliseconds,
        )
        val healthy = async(Dispatchers.Default) { source.read(topic, 0, 0).take(2).toList() }
        eventually { tail.sought[0] == 1 }
        tail.addRecord(record(0, 0))
        eventually { tail.position(zero) == 1L }

        fail(tail, TimeoutException("Failed to get offsets by times in 60000ms"))
        val joining = withTimeout(10.seconds) {
            runCatching { source.read(topic, 1, 0).toList() }.exceptionOrNull()
        }
        joining.assert().isInstanceOf(TransportUnavailableException::class.java)
        eventually { tail.assignment() == setOf(zero) }

        fail(tail, null)
        val again = async(Dispatchers.Default) { source.read(topic, 1, 0).take(1).toList() }
        eventually { tail.assignment() == setOf(zero, one) && tail.sought[1] == 1 }
        tail.addRecord(record(1, 0))
        tail.addRecord(record(0, 1))
        withTimeout(10.seconds) {
            again.await().map { it.offset }.assert().containsExactly(0L)
            healthy.await().map { it.offset }.assert().containsExactly(0L, 1L)
        }
        tail.sought.toMap().assert().isEqualTo(mapOf(0 to 1, 1 to 1))
        made.get().assert().isEqualTo(1)
        source.offsetGaps.assert().isZero()
        source.close()
    }

    @Test
    fun `a joining partition whose start the broker does not tell in time fails alone`() =
        joiningFails { tail, failure -> tail.starts = failure }

    @Test
    fun `a joining partition whose end the broker does not tell in time fails alone`() =
        joiningFails { tail, failure -> tail.ends = failure }

    @Test
    fun `with no partition placed the failed placement ends the session and closes its consumer`(): Unit = runBlocking {
        val first = Tail(listOf(zero)).apply { starts = TimeoutException("no answer") }
        val second = Tail(listOf(zero))
        val made = ArrayDeque(listOf(first, second))
        val source = KafkaPartitionedSource({ made.removeFirst() }, 1.milliseconds)
        withTimeout(10.seconds) { runCatching { source.read(topic, 0, 0).toList() }.exceptionOrNull() }
            .assert().isInstanceOf(TransportUnavailableException::class.java)
        eventually { first.closed() }
        val again = async(Dispatchers.Default) { source.read(topic, 0, 0).take(1).toList() }
        eventually { second.sought[0] == 1 }
        second.addRecord(record(0, 0))
        withTimeout(10.seconds) { again.await() }.map { it.offset }.assert().containsExactly(0L)
        source.close()
    }

    @Test
    fun `a partition out of range whose offsets the broker does not tell fails alone, its gap still met next`(): Unit =
        runBlocking {
            val tail = Tail(listOf(zero, one))
            val source = KafkaPartitionedSource({ tail }, 1.milliseconds)
            val failing = async(Dispatchers.Default) {
                runCatching { source.read(topic, 0, 0).toList() }.exceptionOrNull()
            }
            val healthy = async(Dispatchers.Default) { source.read(topic, 1, 0).take(1).toList() }
            eventually { tail.sought.size == 2 }
            tail.schedulePollTask {
                tail.updateBeginningOffsets(mapOf(zero to 4L))
                tail.updateEndOffsets(mapOf(zero to 6L))
                tail.starts = TimeoutException("no answer")
                tail.setPollException(OffsetOutOfRangeException("deleted", mapOf(zero to 0L)))
            }
            withTimeout(10.seconds) { failing.await() }.assert().isInstanceOf(TransportUnavailableException::class.java)
            source.offsetGaps.assert().isZero()
            tail.starts = null
            withTimeout(10.seconds) { runCatching { source.read(topic, 0, 0).toList() }.exceptionOrNull() }
                .assert().isInstanceOf(OffsetGapException::class.java)
            source.offsetGaps.assert().isEqualTo(1L)
            tail.addRecord(record(1, 0))
            withTimeout(10.seconds) { healthy.await() }.map { it.offset }.assert().containsExactly(0L)
            tail.sought[1].assert().isEqualTo(1)
            source.close()
        }

    @Test
    fun `transient poll errors keep all joined partitions alive without re-seeking and reset after recovery`(): Unit =
        runBlocking {
            val tail = Tail(listOf(zero, one))
            val made = AtomicInteger()
            val source = KafkaPartitionedSource(
                {
                    made.incrementAndGet()
                    tail
                },
                pollTimeout = 1.milliseconds,
            )
            val first = async(Dispatchers.Default) { source.read(topic, 0, 0).take(2).toList() }
            val second = async(Dispatchers.Default) { source.read(topic, 1, 0).take(2).toList() }
            eventually { tail.sought.toMap() == mapOf(0 to 1, 1 to 1) }

            // Three consecutive transient poll errors, then recovery with records, then three more transient errors:
            // healthy poll resets the counter so neither burst tears down the shared consumer.
            tail.pollErrors.add(TimeoutException("poll timeout 1"))
            tail.pollErrors.add(DisconnectException("broker disconnect"))
            tail.pollErrors.add(NetworkException("transient network error"))
            tail.addRecord(record(0, 0))
            tail.addRecord(record(1, 0))
            eventually { tail.position(zero) == 1L && tail.position(one) == 1L }

            tail.pollErrors.add(TimeoutException("poll timeout 2"))
            tail.pollErrors.add(DisconnectException("broker disconnect 2"))
            tail.pollErrors.add(NetworkException("transient network error 2"))
            tail.addRecord(record(0, 1))
            tail.addRecord(record(1, 1))

            withTimeout(10.seconds) {
                first.await().map { it.offset }.assert().containsExactly(0L, 1L)
                second.await().map { it.offset }.assert().containsExactly(0L, 1L)
            }
            tail.sought.toMap().assert().isEqualTo(mapOf(0 to 1, 1 to 1))
            made.get().assert().isEqualTo(1)
            source.close()
        }

    @Test
    fun `sustained transient poll errors escalate and fail all tails after the retry bound`(): Unit = runBlocking {
        val tail = Tail(listOf(zero, one))
        val source = KafkaPartitionedSource({ tail }, pollTimeout = 1.milliseconds)
        val first = async(Dispatchers.Default) { runCatching { source.read(topic, 0, 0).toList() }.exceptionOrNull() }
        val second = async(Dispatchers.Default) { runCatching { source.read(topic, 1, 0).toList() }.exceptionOrNull() }
        eventually { tail.sought.toMap() == mapOf(0 to 1, 1 to 1) }

        tail.stickyPollError = TimeoutException("sustained outage")

        withTimeout(10.seconds) {
            first.await().assert().isInstanceOf(TransportUnavailableException::class.java)
            second.await().assert().isInstanceOf(TransportUnavailableException::class.java)
        }
        eventually { tail.closed() }
        tail.stickyPollHits.get().assert().isEqualTo(5)
        source.close()
    }

    @Test
    fun `joins arriving during a sustained poll outage do not reset the retry counter`(): Unit = runBlocking {
        val tail = Tail(listOf(zero, one, two))
        val waited = AtomicInteger()
        val shared = SharedTopicConsumer(
            topic = topic,
            consumers = { tail },
            pollTimeout = 1.milliseconds,
            dispatcher = Dispatchers.IO,
            pollRetryBackoff = {
                waited.incrementAndGet()
                5.milliseconds
            },
        )
        val r0 = checkNotNull(shared.join(0, 0))
        eventually { tail.sought[0] == 1 }

        tail.stickyPollError = TimeoutException("sustained outage")
        eventually { waited.get() >= 2 }
        // Joining partitions while polling fails causes poll() to return early for pending changes;
        // that early return must not reset the consecutive failure counter.
        val r1 = checkNotNull(shared.join(1, 0))
        val r2 = checkNotNull(shared.join(2, 0))

        withTimeout(10.seconds) {
            r0.channel.receiveCatching().exceptionOrNull().assert()
                .isInstanceOf(TransportUnavailableException::class.java)
            r1.channel.receiveCatching().exceptionOrNull().assert()
                .isInstanceOf(TransportUnavailableException::class.java)
            r2.channel.receiveCatching().exceptionOrNull().assert()
                .isInstanceOf(TransportUnavailableException::class.java)
        }
        eventually { tail.closed() }
        tail.stickyPollHits.get().assert().isEqualTo(5)
        shared.close()
    }

    @Test
    fun `last leave and close wake transient poll retry backoff immediately`(): Unit = runBlocking {
        val leavingTail = Tail(listOf(zero))
        val inBackoff = CompletableDeferred<Unit>()
        val leavingShared = SharedTopicConsumer(
            topic = topic,
            consumers = { leavingTail },
            pollTimeout = 1.milliseconds,
            dispatcher = Dispatchers.IO,
            pollRetryBackoff = {
                inBackoff.complete(Unit)
                30.seconds
            },
        )
        val reader = checkNotNull(leavingShared.join(0, 0))
        eventually { leavingTail.sought[0] == 1 }
        leavingTail.stickyPollError = TimeoutException("transient")
        withTimeout(5.seconds) { inBackoff.await() }
        withTimeout(2.seconds) { leavingShared.leave(reader) }
        leavingTail.closed().assert().isTrue()
        leavingShared.close()

        val closingTail = Tail(listOf(zero))
        val inCloseBackoff = CompletableDeferred<Unit>()
        val closingShared = SharedTopicConsumer(
            topic = topic,
            consumers = { closingTail },
            pollTimeout = 1.milliseconds,
            dispatcher = Dispatchers.IO,
            pollRetryBackoff = {
                inCloseBackoff.complete(Unit)
                30.seconds
            },
        )
        checkNotNull(closingShared.join(0, 0))
        eventually { closingTail.sought[0] == 1 }
        closingTail.stickyPollError = TimeoutException("transient")
        withTimeout(5.seconds) { inCloseBackoff.await() }
        withTimeout(2.seconds) { closingShared.close() }
        closingTail.closed().assert().isTrue()
    }

    @Test
    fun `non-unavailable failures during placement or polling fail every tail immediately`(): Unit = runBlocking {
        val immediate = listOf(
            UnknownTopicOrPartitionException("recreated"),
            TopicAuthorizationException("denied"),
            SaslAuthenticationException("bad creds"),
            KafkaException("defect"),
        )
        immediate.forEach { failure ->
            val placeTail = Tail(listOf(zero, one))
            KafkaPartitionedSource({ placeTail }, 1.milliseconds).use { source ->
                val placed = async(Dispatchers.Default) {
                    runCatching { source.read(topic, 0, 0).toList() }.exceptionOrNull()
                }
                eventually { placeTail.sought[0] == 1 }
                placeTail.starts = failure
                val joining = withTimeout(10.seconds) {
                    runCatching { source.read(topic, 1, 0).toList() }.exceptionOrNull()
                }
                joining.assert().isNotNull()
                withTimeout(10.seconds) { placed.await() }.assert().isInstanceOf(joining!!.javaClass)
                eventually { placeTail.closed() }
            }

            val pollTail = Tail(listOf(zero, one))
            KafkaPartitionedSource({ pollTail }, 1.milliseconds).use { source ->
                val first = async(Dispatchers.Default) {
                    runCatching { source.read(topic, 0, 0).toList() }.exceptionOrNull()
                }
                val second = async(Dispatchers.Default) {
                    runCatching { source.read(topic, 1, 0).toList() }.exceptionOrNull()
                }
                eventually { pollTail.sought.toMap() == mapOf(0 to 1, 1 to 1) }
                pollTail.stickyPollError = failure
                withTimeout(10.seconds) {
                    val f1 = first.await()
                    val f2 = second.await()
                    f1.assert().isNotNull()
                    f2.assert().isInstanceOf(f1!!.javaClass)
                }
                eventually { pollTail.closed() }
                pollTail.stickyPollHits.get().assert().isEqualTo(1)
            }
        }
    }

    @Test
    fun `a full channel still flushes buffered records while retrying transient poll errors`(): Unit = runBlocking {
        val tail = Tail(listOf(zero))
        val gate = CompletableDeferred<Unit>()
        val source = KafkaPartitionedSource({ tail }, pollTimeout = 1.milliseconds)
        val reading = async(Dispatchers.Default) {
            source.read(topic, 0, 0).take(1_200).collect { gate.await() }
        }
        eventually { tail.sought[0] == 1 }
        (0L until 1_200L).forEach { tail.addRecord(record(0, it)) }
        eventually { tail.paused() == setOf(zero) }

        tail.pollErrors.add(TimeoutException("transient poll timeout"))
        tail.pollErrors.add(DisconnectException("transient disconnect"))
        gate.complete(Unit)

        withTimeout(10.seconds) { reading.await() }
        tail.sought[0].assert().isEqualTo(1)
        source.close()
    }
}
