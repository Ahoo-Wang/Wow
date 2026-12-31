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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TransportRefusedException
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.producer.Callback
import org.apache.kafka.clients.producer.MockProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.errors.InconsistentTopicIdException
import org.apache.kafka.common.errors.NotEnoughReplicasAfterAppendException
import org.apache.kafka.common.errors.NotLeaderOrFollowerException
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.UnknownTopicIdException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * A send's order per key (#6782), over `kafka-clients`' mock producer, which acknowledges nothing until told: a key's
 * next message goes to the broker only once its previous one was acknowledged, whatever the other keys wait for.
 *
 * A key's next message is handed only after an acknowledgement this test gives, so while it gives none, what the mock
 * was handed is all the send can hand: the counts below are exact for that reason, not by timing.
 */
class KafkaTopicProducerTest {
    private val topic = "wow.shop.order.state"
    private val mock = MockProducer(false, null, StringSerializer(), ByteArraySerializer())
    private val producer = KafkaTopicProducer(mock)

    private fun message(key: String, version: Int, partition: Int = 0) =
        TopicMessage.of(key, "$key$version".toByteArray(), partition)

    private fun handed(): List<String> = mock.history().map { it.value().decodeToString() }

    /** Waits until the mock was handed [count] messages. */
    private suspend fun awaitHanded(count: Int) = withTimeout(10.seconds) {
        while (mock.history().size < count) {
            delay(1)
        }
    }

    @Test
    fun `a key's next message should go to the broker only once its previous one is acknowledged`(): Unit =
        runBlocking {
            val messages = listOf(message("a", 1), message("b", 1), message("a", 2), message("c", 1), message("a", 3))
            val sending = async(Dispatchers.Default) { producer.send(topic, messages) }
            awaitHanded(3)
            handed().assert().containsExactly("a1", "b1", "c1")
            repeat(3) { mock.completeNext().assert().isTrue() }
            awaitHanded(4)
            handed().assert().containsExactly("a1", "b1", "c1", "a2")
            mock.completeNext().assert().isTrue()
            awaitHanded(5)
            handed().last().assert().isEqualTo("a3")
            mock.completeNext().assert().isTrue()
            sending.await()
        }

    @Test
    fun `a key whose acknowledgement is held should not hold another key's next message`(): Unit =
        runBlocking {
            val messages = listOf(message("a", 1), message("b", 1), message("a", 2), message("b", 2))
            val sending = async(Dispatchers.Default) { producer.send(topic, messages) }
            awaitHanded(2)
            // a1 acknowledged, b1 not: a2 goes, b2 waits for b1.
            mock.completeNext().assert().isTrue()
            awaitHanded(3)
            handed().assert().containsExactly("a1", "b1", "a2")
            mock.completeNext().assert().isTrue()
            awaitHanded(4)
            handed().last().assert().isEqualTo("b2")
            repeat(2) { mock.completeNext().assert().isTrue() }
            sending.await()
        }

    @Test
    fun `messages of distinct keys should all go to the broker before any is acknowledged, in one round`(): Unit =
        runBlocking {
            val messages = (1..32).map { message("k$it-", 1) }
            val sending = async(Dispatchers.Default) { producer.send(topic, messages) }
            // One round trip for the whole call: all 32 handed while none is acknowledged, as before #6782.
            awaitHanded(32)
            handed().assert().isEqualTo(messages.map { it.value.decodeToString() })
            repeat(32) { mock.completeNext().assert().isTrue() }
            sending.await()
            mock.history().size.assert().isEqualTo(32)
        }

    @Test
    fun `a message refused for good should stop its key's later messages of the call, which fail with it`(): Unit =
        runBlocking {
            val messages = listOf(message("a", 1), message("b", 1), message("a", 2), message("b", 2), message("a", 3))
            val sending = async(Dispatchers.Default) { runCatching { producer.send(topic, messages) } }
            awaitHanded(2)
            mock.errorNext(RecordTooLargeException("too large")).assert().isTrue()
            mock.completeNext().assert().isTrue()
            // The other key goes on; a2 and a3 are never handed to the broker.
            awaitHanded(3)
            mock.completeNext().assert().isTrue()
            sending.await().exceptionOrNull().assert().isInstanceOf(TransportRefusedException::class.java)
            handed().assert().containsExactly("a1", "b1", "b2")
        }

    @Test
    fun `send refuses a missing topic without calling the producer and does not cache it`(): Unit = runBlocking {
        val exists = AtomicBoolean(false)
        val checks = AtomicInteger(0)
        val autoMock = MockProducer(true, null, StringSerializer(), ByteArraySerializer())
        val guarded = KafkaTopicProducer(autoMock) {
            checks.incrementAndGet()
            if (exists.get()) 1 else null
        }

        val first = assertThrows<TransportUnavailableException> {
            guarded.send(topic, message("a", 1))
        }
        first.message.assert().contains(topic).contains("does not exist")
        autoMock.history().assert().isEmpty()
        checks.get().assert().isEqualTo(1)

        // Still missing: not cached, re-checked and still refused.
        assertThrows<TransportUnavailableException> {
            guarded.send(topic, message("a", 1))
        }
        autoMock.history().assert().isEmpty()
        checks.get().assert().isEqualTo(2)

        // Once created, verified once and cached for subsequent sends (zero hot-path overhead).
        exists.set(true)
        guarded.send(topic, message("a", 1))
        guarded.send(topic, message("a", 2))
        guarded.send(topic, message("b", 1))
        checks.get().assert().isEqualTo(3)
        autoMock.history().size.assert().isEqualTo(3)
    }

    @Test
    fun `a partition past the cached count describes the topic once more and is sent when the topic grew`(): Unit =
        runBlocking {
            val partitions = AtomicInteger(2)
            val checks = AtomicInteger(0)
            val autoMock = MockProducer(true, null, StringSerializer(), ByteArraySerializer())
            val guarded = KafkaTopicProducer(autoMock) {
                checks.incrementAndGet()
                partitions.get()
            }
            guarded.send(topic, message("a", 1, partition = 1))
            checks.get().assert().isEqualTo(1)

            partitions.set(4)
            // Within the cached count nothing is asked, though the topic grew.
            guarded.send(topic, message("a", 2, partition = 1))
            checks.get().assert().isEqualTo(1)

            guarded.send(topic, listOf(message("b", 1, partition = 3), message("c", 1, partition = 2)))
            checks.get().assert().isEqualTo(2)
            // The new count is kept.
            guarded.send(topic, message("b", 2, partition = 3))
            checks.get().assert().isEqualTo(2)
            autoMock.history().map { it.partition() }.assert().containsExactly(1, 1, 3, 2, 3)
        }

    @Test
    fun `a partition the topic still lacks fails at once naming it, with nothing of its batch handed over`(): Unit =
        runBlocking {
            val checks = AtomicInteger(0)
            val autoMock = MockProducer(true, null, StringSerializer(), ByteArraySerializer())
            val guarded = KafkaTopicProducer(autoMock) {
                checks.incrementAndGet()
                2
            }
            guarded.send(topic, message("a", 1))
            checks.get().assert().isEqualTo(1)

            val refused = assertThrows<TransportUnavailableException> {
                guarded.send(topic, listOf(message("b", 1), message("c", 1, partition = 2)))
            }
            refused.message.assert().contains(topic, "has 2 partitions", "no partition 2")
            checks.get().assert().isEqualTo(2)
            autoMock.history().map { it.key() }.assert().containsExactly("a")
        }

    @Test
    fun `UnknownTopicOrPartitionException evicts the verified topic so the next send re-verifies`(): Unit =
        runBlocking {
            val exists = AtomicBoolean(true)
            val checks = AtomicInteger(0)
            val manualMock = MockProducer(false, null, StringSerializer(), ByteArraySerializer())
            val guarded = KafkaTopicProducer(manualMock) {
                checks.incrementAndGet()
                if (exists.get()) 1 else null
            }

            // First send verifies and caches the topic.
            val first = async(Dispatchers.Default) { guarded.send(topic, message("a", 1)) }
            withTimeout(10.seconds) { while (manualMock.history().size < 1) delay(1) }
            manualMock.completeNext().assert().isTrue()
            first.await()
            checks.get().assert().isEqualTo(1)

            // Topic is deleted on the broker; next send hits UnknownTopicOrPartitionException and evicts cache.
            exists.set(false)
            val failed = async(Dispatchers.Default) { runCatching { guarded.send(topic, message("a", 2)) } }
            withTimeout(10.seconds) { while (manualMock.history().size < 2) delay(1) }
            val gone = UnknownTopicOrPartitionException("deleted")
            manualMock.errorNext(gone).assert().isTrue()
            failed.await().exceptionOrNull().assert().isInstanceOf(TransportUnavailableException::class.java)
                .hasCause(gone)
            checks.get().assert().isEqualTo(1)

            // Retry re-verifies before sending, refusing instead of recreating the deleted topic.
            assertThrows<TransportUnavailableException> {
                guarded.send(topic, message("a", 2))
            }.message.assert().contains(topic)
            checks.get().assert().isEqualTo(2)
            manualMock.history().size.assert().isEqualTo(2)

            // Once recreated, re-verifies and succeeds, caching again.
            exists.set(true)
            val recovered = async(Dispatchers.Default) { guarded.send(topic, message("a", 2)) }
            withTimeout(10.seconds) { while (manualMock.history().size < 3) delay(1) }
            manualMock.completeNext().assert().isTrue()
            recovered.await()
            checks.get().assert().isEqualTo(3)
        }

    /** A producer whose every send fails at once with [failure], each counted in [calls]. */
    private fun failing(failure: Exception, calls: AtomicInteger = AtomicInteger(0)): Producer<String, ByteArray> =
        mockk {
            every { send(any(), any<Callback>()) } answers {
                calls.incrementAndGet()
                secondArg<Callback>().onCompletion(null, failure)
                CompletableFuture.completedFuture(null)
            }
        }

    @Test
    fun `a send that finds the topic made again evicts it, one that meets a partition's moved leader does not`(): Unit =
        runBlocking {
            listOf(
                UnknownTopicIdException("unknown id") to 2,
                InconsistentTopicIdException("another id") to 2,
                NotLeaderOrFollowerException("moved") to 1,
                NotEnoughReplicasAfterAppendException("1 of 2") to 1,
            ).forEach { (failure, described) ->
                val checks = AtomicInteger(0)
                val guarded = KafkaTopicProducer(failing(failure), Dispatchers.Unconfined) {
                    checks.incrementAndGet()
                    1
                }
                repeat(2) {
                    assertThrows<TransportUnavailableException> { guarded.send(topic, message("a", 1)) }
                        .cause.assert().isSameAs(failure)
                }
                checks.get().assert().describedAs("times described after $failure").isEqualTo(described)
            }
        }

    @Test
    fun `a batch stops at a failure of the topic's metadata or replicas, whether its keys repeat or not`(): Unit =
        runBlocking {
            val batches = listOf(
                (0..4).map { message("k$it", 1) },
                listOf(message("a", 1), message("b", 1), message("a", 2), message("c", 1)),
            )
            stopping.forEach { failure ->
                batches.forEach { batch ->
                    val calls = AtomicInteger(0)
                    val stopped = KafkaTopicProducer(failing(failure, calls), Dispatchers.Unconfined)
                    assertThrows<TransportUnavailableException> { stopped.send(topic, batch) }
                        .cause.assert().isSameAs(failure)
                    calls.get().assert().describedAs("records handed before $failure").isEqualTo(1)
                }
            }
        }

    @Test
    fun `a key's next message is not handed once another key's failed on the topic's metadata or replicas`(): Unit =
        runBlocking {
            stopping.forEach { failure ->
                val manualMock = MockProducer(false, null, StringSerializer(), ByteArraySerializer())
                val messages = listOf(message("a", 1), message("b", 1), message("a", 2), message("b", 2))
                val sending = async(Dispatchers.Default) {
                    runCatching { KafkaTopicProducer(manualMock).send(topic, messages) }
                }
                withTimeout(10.seconds) { while (manualMock.history().size < 2) delay(1) }
                // a1 fails, then b1 is acknowledged: b's chain finds the batch stopped.
                manualMock.errorNext(failure).assert().isTrue()
                manualMock.completeNext().assert().isTrue()
                sending.await().exceptionOrNull().assert()
                    .isInstanceOf(TransportUnavailableException::class.java).hasCause(failure)
                manualMock.history().map { it.value().decodeToString() }.assert().containsExactly("a1", "b1")
            }
        }

    /** The failures that say Kafka cannot take the topic's records now, none of which says so of one record alone. */
    private val stopping = listOf(
        UnknownTopicOrPartitionException("deleted"),
        NotLeaderOrFollowerException("moved"),
        NotEnoughReplicasAfterAppendException("1 of 2"),
    )

    @Test
    fun `callback TimeoutException evicts the verified topic so the next send re-verifies`(): Unit = runBlocking {
        val exists = AtomicBoolean(true)
        val checks = AtomicInteger(0)
        val manualMock = MockProducer(false, null, StringSerializer(), ByteArraySerializer())
        val guarded = KafkaTopicProducer(manualMock) {
            checks.incrementAndGet()
            if (exists.get()) 1 else null
        }

        // First send verifies and caches the topic.
        val first = async(Dispatchers.Default) { guarded.send(topic, message("a", 1)) }
        withTimeout(10.seconds) { while (manualMock.history().size < 1) delay(1) }
        manualMock.completeNext().assert().isTrue()
        first.await()
        checks.get().assert().isEqualTo(1)

        // Topic deleted on broker; KafkaProducer surfaces TimeoutException (cause == null) to callback.
        exists.set(false)
        val failed = async(Dispatchers.Default) { runCatching { guarded.send(topic, message("a", 2)) } }
        withTimeout(10.seconds) { while (manualMock.history().size < 2) delay(1) }
        val timeout = TimeoutException("Topic $topic not present in metadata after 60000 ms.")
        timeout.cause.assert().isNull()
        manualMock.errorNext(timeout).assert().isTrue()
        failed.await().exceptionOrNull().assert().isInstanceOf(TransportUnavailableException::class.java)
            .hasCause(timeout)

        // Subsequent send re-verifies before calling producer.send and refuses since the topic is absent.
        assertThrows<TransportUnavailableException> {
            guarded.send(topic, message("a", 2))
        }.message.assert().contains(topic).contains("does not exist")
        checks.get().assert().isEqualTo(2)
        manualMock.history().size.assert().isEqualTo(2)
    }

    @Test
    fun `synchronous exception from producer send evicts the verified topic and translates the failure`(): Unit =
        runBlocking {
            val exists = AtomicBoolean(true)
            val checks = AtomicInteger(0)
            val sendCalls = AtomicInteger(0)
            val timeout = TimeoutException("Topic $topic not present in metadata after 60000 ms.")
            val rawProducer = mockk<Producer<String, ByteArray>> {
                every { send(any(), any<Callback>()) } answers {
                    val attempt = sendCalls.incrementAndGet()
                    if (attempt == 1) {
                        secondArg<Callback>().onCompletion(null, null)
                        CompletableFuture.completedFuture(null)
                    } else {
                        throw timeout
                    }
                }
            }
            val guarded = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined) {
                checks.incrementAndGet()
                if (exists.get()) 1 else null
            }

            // First send verifies and caches the topic.
            guarded.send(topic, message("a", 1))
            checks.get().assert().isEqualTo(1)

            // Second send throws TimeoutException synchronously: translated and evicted.
            exists.set(false)
            val failure = assertThrows<TransportUnavailableException> {
                guarded.send(topic, message("a", 2))
            }
            failure.cause.assert().isSameAs(timeout)
            checks.get().assert().isEqualTo(1)

            // Next send re-verifies before calling producer.send and refuses without touching the producer.
            assertThrows<TransportUnavailableException> {
                guarded.send(topic, message("a", 2))
            }.message.assert().contains(topic).contains("does not exist")
            checks.get().assert().isEqualTo(2)
            sendCalls.get().assert().isEqualTo(2)
        }

    @Test
    fun `an existence check failure propagates without sending or caching`(): Unit = runBlocking {
        val autoMock = MockProducer(true, null, StringSerializer(), ByteArraySerializer())
        val boom = TransportUnavailableException("Kafka refused permissions.")
        val checks = AtomicInteger(0)
        val guarded = KafkaTopicProducer(autoMock) {
            checks.incrementAndGet()
            throw boom
        }
        assertThrows<TransportUnavailableException> { guarded.send(topic, message("a", 1)) }.assert().isSameAs(boom)
        assertThrows<TransportUnavailableException> { guarded.send(topic, message("a", 1)) }.assert().isSameAs(boom)
        checks.get().assert().isEqualTo(2)
        autoMock.history().assert().isEmpty()
    }

    @Test
    fun `empty message list returns without touching the producer`(): Unit = runBlocking {
        producer.send(topic, emptyList())
        mock.history().assert().isEmpty()
    }

    @Test
    fun `two distinct keys go at once while two identical keys wait for the acknowledgement between them`(): Unit =
        runBlocking {
            // Two distinct keys: both handed before either is acknowledged.
            val distinctSend = async(Dispatchers.Default) {
                producer.send(topic, listOf(message("x", 1), message("y", 1)))
            }
            awaitHanded(2)
            handed().assert().containsExactly("x1", "y1")
            repeat(2) { mock.completeNext().assert().isTrue() }
            distinctSend.await()

            // Two identical keys: second waits for the first's acknowledgement (#6782).
            val sameKeySend = async(Dispatchers.Default) {
                producer.send(topic, listOf(message("z", 1), message("z", 2)))
            }
            awaitHanded(3)
            handed().assert().containsExactly("x1", "y1", "z1")
            mock.completeNext().assert().isTrue()
            awaitHanded(4)
            handed().assert().containsExactly("x1", "y1", "z1", "z2")
            mock.completeNext().assert().isTrue()
            sameKeySend.await()
        }

    @Test
    fun `distinct keys wait for every acknowledgement and throw the earliest-index failure`(): Unit =
        runBlocking {
            val callbacks = CopyOnWriteArrayList<Callback>()
            val rawProducer = mockk<Producer<String, ByteArray>> {
                every { send(any(), any<Callback>()) } answers {
                    callbacks += secondArg<Callback>()
                    CompletableFuture.completedFuture(null)
                }
            }
            val fast = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined)
            val messages = listOf(message("k0", 1), message("k1", 1), message("k2", 1), message("k3", 1))
            val sending = async(Dispatchers.Default) { runCatching { fast.send(topic, messages) } }
            withTimeout(10.seconds) { while (callbacks.size < 4) delay(1) }

            // Fail index 3 first, then fail index 1 (earliest failure), then succeed index 0:
            // send() must still wait until index 2 completes before throwing index 1's failure.
            callbacks[3].onCompletion(null, RecordTooLargeException("idx-3"))
            callbacks[1].onCompletion(null, RecordTooLargeException("idx-1"))
            callbacks[0].onCompletion(null, null)
            delay(20)
            sending.isCompleted.assert().isFalse()

            callbacks[2].onCompletion(null, null)
            val failure = sending.await().exceptionOrNull()
            failure.assert().isInstanceOf(TransportRefusedException::class.java)
            failure!!.cause!!.message.assert().isEqualTo("idx-1")
        }

    @Test
    fun `a synchronous failure among distinct keys is thrown after awaiting the remaining messages`(): Unit =
        runBlocking {
            val callbacks = CopyOnWriteArrayList<Callback>()
            val calls = AtomicInteger(0)
            val rawProducer = mockk<Producer<String, ByteArray>> {
                every { send(any(), any<Callback>()) } answers {
                    val i = calls.getAndIncrement()
                    if (i == 1) {
                        throw RecordTooLargeException("sync-idx-1")
                    }
                    callbacks += secondArg<Callback>()
                    CompletableFuture.completedFuture(null)
                }
            }
            val fast = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined)
            val messages = listOf(message("k0", 1), message("k1", 1), message("k2", 1))
            val sending = async(Dispatchers.Default) { runCatching { fast.send(topic, messages) } }
            withTimeout(10.seconds) { while (callbacks.size < 2) delay(1) }

            // Synchronous failure at index 1 did not prevent index 2 from being submitted, nor return early.
            callbacks[0].onCompletion(null, null)
            delay(20)
            sending.isCompleted.assert().isFalse()

            callbacks[1].onCompletion(null, RecordTooLargeException("async-idx-2"))
            val failure = sending.await().exceptionOrNull()
            failure.assert().isInstanceOf(TransportRefusedException::class.java)
            failure!!.cause!!.message.assert().isEqualTo("sync-idx-1")
        }

    @Test
    fun `repeated keys throw the earliest-index failure across keys after waiting for all keys`(): Unit =
        runBlocking {
            val messages = listOf(message("a", 1), message("b", 1), message("c", 1), message("a", 2))
            val sending = async(Dispatchers.Default) { runCatching { producer.send(topic, messages) } }
            awaitHanded(3)
            // a1 succeeds (triggering a2), b1 fails with idx-1, c1 fails with idx-2.
            mock.completeNext().assert().isTrue()
            mock.errorNext(RecordTooLargeException("b1-earliest")).assert().isTrue()
            mock.errorNext(RecordTooLargeException("c1-later")).assert().isTrue()
            awaitHanded(4)
            // Must still wait for a2 before throwing b1's failure.
            delay(20)
            sending.isCompleted.assert().isFalse()
            mock.completeNext().assert().isTrue()
            val failure = sending.await().exceptionOrNull()
            failure.assert().isInstanceOf(TransportRefusedException::class.java)
            failure!!.cause!!.message.assert().isEqualTo("b1-earliest")
        }

    @Test
    fun `distinct keys throw the earliest-index failure even when a later index fails first`(): Unit = runBlocking {
        val callbacks = CopyOnWriteArrayList<Callback>()
        val rawProducer = mockk<Producer<String, ByteArray>> {
            every { send(any(), any<Callback>()) } answers {
                callbacks += secondArg<Callback>()
                CompletableFuture.completedFuture(null)
            }
        }
        val fast = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined)
        val messages = listOf(message("k0", 1), message("k1", 1), message("k2", 1))
        val sending = async(Dispatchers.Default) { runCatching { fast.send(topic, messages) } }
        withTimeout(10.seconds) { while (callbacks.size < 3) delay(1) }

        // Index 2 fails first, then index 1 succeeds, then index 0 fails last: index 0 must win.
        callbacks[2].onCompletion(null, RecordTooLargeException("idx-2"))
        callbacks[1].onCompletion(null, null)
        callbacks[0].onCompletion(null, RecordTooLargeException("idx-0"))

        val failure = sending.await().exceptionOrNull()
        failure.assert().isInstanceOf(TransportRefusedException::class.java)
        failure!!.cause!!.message.assert().isEqualTo("idx-0")
    }

    @Test
    fun `a send completes immediately when its final message fails synchronously`(): Unit = runBlocking {
        val calls = AtomicInteger(0)
        val rawProducer = mockk<Producer<String, ByteArray>> {
            every { send(any(), any<Callback>()) } answers {
                val i = calls.getAndIncrement()
                if (i == 1) {
                    throw TimeoutException("sync-last")
                }
                secondArg<Callback>().onCompletion(null, null)
                CompletableFuture.completedFuture(null)
            }
        }
        val fast = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined)
        val failure = assertThrows<TransportUnavailableException> {
            fast.send(topic, listOf(message("k0", 1), message("k1", 1)))
        }
        failure.cause.assert().isInstanceOf(TimeoutException::class.java)
    }

    @Test
    fun `a lone key's refusal fails the send while another key's later messages still go`(): Unit = runBlocking {
        val messages = listOf(message("b", 1), message("a", 1), message("a", 2), message("a", 3))
        val sending = async(Dispatchers.Default) { runCatching { producer.send(topic, messages) } }
        awaitHanded(2)
        handed().assert().containsExactly("b1", "a1")
        mock.errorNext(RecordTooLargeException("b1-refused")).assert().isTrue()
        mock.completeNext().assert().isTrue()
        awaitHanded(3)
        mock.completeNext().assert().isTrue()
        awaitHanded(4)
        sending.isCompleted.assert().isFalse()
        mock.completeNext().assert().isTrue()

        val failure = sending.await().exceptionOrNull()
        failure.assert().isInstanceOf(TransportRefusedException::class.java)
        failure!!.cause!!.message.assert().isEqualTo("b1-refused")
        handed().assert().containsExactly("b1", "a1", "a2", "a3")
    }

    @Test
    fun `an unavailable first message leaves the later keys unsent, whether they repeat or not`(): Unit = runBlocking {
        val pending = CopyOnWriteArrayList<Callback>()
        val sent = CopyOnWriteArrayList<String>()
        val rawProducer = mockk<Producer<String, ByteArray>> {
            every { send(any(), any<Callback>()) } answers {
                val value = firstArg<ProducerRecord<String, ByteArray>>().value().decodeToString()
                sent += value
                if (value == "x1") {
                    throw TimeoutException("unreachable")
                }
                pending += secondArg<Callback>()
                CompletableFuture.completedFuture(null)
            }
        }
        val stopped = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined)
        val messages = listOf(
            message("a", 1),
            message("x", 1),
            message("b", 1),
            message("a", 2),
            message("b", 2),
            message("c", 1),
        )
        val sending = async(Dispatchers.Default) { runCatching { stopped.send(topic, messages) } }
        withTimeout(10.seconds) { while (sent.size < 2) delay(1) }
        delay(20)
        // Neither b's chain nor c was handed; a1, which was, is still awaited.
        sending.isCompleted.assert().isFalse()

        pending.single().onCompletion(null, null)
        val failure = withTimeout(10.seconds) { sending.await() }.exceptionOrNull()
        failure.assert().isInstanceOf(TransportUnavailableException::class.java)
        failure!!.cause!!.message.assert().isEqualTo("unreachable")
        sent.assert().containsExactly("a1", "x1")
    }

    @Test
    fun `a send waits for a lone key's acknowledgement though every repeated key is done`(): Unit = runBlocking {
        val callbacks = ConcurrentHashMap<String, Callback>()
        val rawProducer = mockk<Producer<String, ByteArray>> {
            every { send(any(), any<Callback>()) } answers {
                val value = firstArg<ProducerRecord<String, ByteArray>>().value().decodeToString()
                callbacks[value] = secondArg<Callback>()
                CompletableFuture.completedFuture(null)
            }
        }
        val sender = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined)
        val messages = listOf(message("a", 1), message("x", 1), message("a", 2))
        val sending = async(Dispatchers.Default) { sender.send(topic, messages) }
        withTimeout(10.seconds) { while (callbacks.size < 2) delay(1) }
        callbacks.getValue("a1").onCompletion(null, null)
        withTimeout(10.seconds) { while (!callbacks.containsKey("a2")) delay(1) }
        callbacks.getValue("a2").onCompletion(null, null)
        delay(20)
        sending.isCompleted.assert().isFalse()

        callbacks.getValue("x1").onCompletion(null, null)
        withTimeout(10.seconds) { sending.await() }
    }
}
