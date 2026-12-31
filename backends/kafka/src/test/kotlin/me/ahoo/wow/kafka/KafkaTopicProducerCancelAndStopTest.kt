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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TransportRefusedException
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.producer.Callback
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.MockProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.errors.InterruptException
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Coroutine cancellation, batch fast-stop on unavailable failures, and what a send of [KafkaTopicProducer] waits for
 * before it returns.
 */
class KafkaTopicProducerCancelAndStopTest {
    private val topic = "wow.shop.order.state"
    private val mock = MockProducer(false, null, StringSerializer(), ByteArraySerializer())
    private val producer = KafkaTopicProducer(mock)

    private fun message(key: String, version: Int) = TopicMessage.of(key, "$key$version".toByteArray(), 0)

    private fun handed(): List<String> = mock.history().map { it.value().decodeToString() }

    private suspend fun awaitHanded(count: Int) = withTimeout(10.seconds) {
        while (mock.history().size < count) {
            delay(1)
        }
    }

    @Test
    fun `distinct-key batch stops sending remaining messages after an unavailable callback or auth failure`(): Unit =
        runBlocking {
            for (cause in listOf(TimeoutException("metadata timeout"), TopicAuthorizationException("denied"))) {
                val calls = AtomicInteger(0)
                val rawProducer = mockk<Producer<String, ByteArray>> {
                    every { send(any(), any<Callback>()) } answers {
                        calls.incrementAndGet()
                        secondArg<Callback>().onCompletion(null, cause)
                        CompletableFuture.completedFuture(null)
                    }
                }
                val fast = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined)
                val messages = (0..4).map { message("k$it", 1) }
                val failure = assertThrows<TransportUnavailableException> { fast.send(topic, messages) }
                failure.cause.assert().isSameAs(cause)
                calls.get().assert().isEqualTo(1)
            }
        }

    @Test
    fun `distinct-key batch continues past callback RecordTooLargeException and throws earliest failure`(): Unit =
        runBlocking {
            val calls = AtomicInteger(0)
            val rawProducer = mockk<Producer<String, ByteArray>> {
                every { send(any(), any<Callback>()) } answers {
                    val idx = calls.getAndIncrement()
                    val error = if (idx == 1) RecordTooLargeException("too-big") else null
                    secondArg<Callback>().onCompletion(null, error)
                    CompletableFuture.completedFuture(null)
                }
            }
            val fast = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined)
            val messages = (0..3).map { message("k$it", 1) }
            val failure = assertThrows<TransportRefusedException> { fast.send(topic, messages) }
            failure.cause!!.message.assert().isEqualTo("too-big")
            calls.get().assert().isEqualTo(4)
        }

    @Test
    fun `distinct-key batch stops after sync unavailable failure while ranking it above earlier refusal`(): Unit =
        runBlocking {
            val callbacks = CopyOnWriteArrayList<Callback>()
            val calls = AtomicInteger(0)
            val rawProducer = mockk<Producer<String, ByteArray>> {
                every { send(any(), any<Callback>()) } answers {
                    val idx = calls.getAndIncrement()
                    if (idx == 1) {
                        throw TimeoutException("sync-unavailable")
                    }
                    callbacks += secondArg<Callback>()
                    CompletableFuture.completedFuture(null)
                }
            }
            val fast = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined)
            val messages = (0..4).map { message("k$it", 1) }
            val sending = async(Dispatchers.Default) { runCatching { fast.send(topic, messages) } }
            withTimeout(10.seconds) { while (calls.get() < 2) delay(1) }
            delay(20)
            // Stopped after index 1: indices 2..4 were never submitted, and index 0 is still awaited.
            calls.get().assert().isEqualTo(2)
            sending.isCompleted.assert().isFalse()

            callbacks[0].onCompletion(null, RecordTooLargeException("idx-0-refused"))
            val failure = sending.await().exceptionOrNull()
            // TransportUnavailableException (which stopped k2..k4) outranks earlier per-record refusal.
            failure.assert().isInstanceOf(TransportUnavailableException::class.java)
            failure!!.cause!!.message.assert().isEqualTo("sync-unavailable")
        }

    @Test
    fun `repeated-key batch ranks unavailable failure over an earlier per-record refusal`(): Unit = runBlocking {
        val messages = listOf(message("a", 1), message("b", 1), message("a", 2), message("b", 2))
        val sending = async(Dispatchers.Default) { runCatching { producer.send(topic, messages) } }
        awaitHanded(2)
        // a1 (index 0) is refused, b1 (index 1) hits unavailable -> TransportUnavailableException wins.
        mock.errorNext(RecordTooLargeException("a1-refused")).assert().isTrue()
        mock.errorNext(TimeoutException("b1-unavailable")).assert().isTrue()
        val failure = sending.await().exceptionOrNull()
        failure.assert().isInstanceOf(TransportUnavailableException::class.java)
        failure!!.cause!!.message.assert().isEqualTo("b1-unavailable")
        handed().assert().containsExactly("a1", "b1")
    }

    @Test
    fun `distinct-key batch waits for pending records even when an earlier record completes synchronously`(): Unit =
        runBlocking {
            val pending = CopyOnWriteArrayList<Callback>()
            val calls = AtomicInteger(0)
            val rawProducer = mockk<Producer<String, ByteArray>> {
                every { send(any(), any<Callback>()) } answers {
                    val idx = calls.getAndIncrement()
                    if (idx == 0) {
                        secondArg<Callback>().onCompletion(null, null)
                    } else {
                        pending += secondArg<Callback>()
                    }
                    CompletableFuture.completedFuture(null)
                }
            }
            val fast = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined)
            val sending = async(Dispatchers.Default) { fast.send(topic, listOf(message("k0", 1), message("k1", 1))) }
            withTimeout(10.seconds) { while (pending.isEmpty()) delay(1) }
            delay(20)
            // k0 completed synchronously inside send(), but send() must stay open until k1 settles.
            sending.isCompleted.assert().isFalse()

            pending.single().onCompletion(null, null)
            sending.await()
        }

    @Test
    fun `interrupted send evicts cached topic existence so the next send re-verifies`(): Unit = runBlocking {
        val exists = AtomicBoolean(true)
        val checks = AtomicInteger(0)
        val calls = AtomicInteger(0)
        val rawProducer = mockk<Producer<String, ByteArray>> {
            every { send(any(), any<Callback>()) } answers {
                if (calls.getAndIncrement() == 0) {
                    secondArg<Callback>().onCompletion(null, null)
                    CompletableFuture.completedFuture(null)
                } else {
                    throw InterruptException(InterruptedException("cancelled"))
                }
            }
        }
        val guarded = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined) {
            checks.incrementAndGet()
            if (exists.get()) 1 else null
        }
        guarded.send(topic, message("k0", 1))
        checks.get().assert().isEqualTo(1)

        // Interrupted during a subsequent single and batch send: evicts partitionCounts each time.
        exists.set(false)
        assertThrows<CancellationException> { guarded.send(topic, message("k1", 1)) }
        assertThrows<TransportUnavailableException> { guarded.send(topic, message("k1", 1)) }
        checks.get().assert().isEqualTo(2)

        exists.set(true)
        calls.set(0)
        guarded.send(topic, message("k2", 1))
        checks.get().assert().isEqualTo(3)

        exists.set(false)
        assertThrows<CancellationException> {
            guarded.send(topic, listOf(message("x", 1), message("y", 1)))
        }
        assertThrows<TransportUnavailableException> { guarded.send(topic, message("x", 1)) }
        checks.get().assert().isEqualTo(4)
    }

    @Test
    fun `an interrupted follow-up message evicts the topic and is thrown out of send`(): Unit = runBlocking {
        val exists = AtomicBoolean(true)
        val checks = AtomicInteger(0)
        val sent = CopyOnWriteArrayList<String>()
        val rawProducer = mockk<Producer<String, ByteArray>> {
            every { send(any(), any<Callback>()) } answers {
                val value = firstArg<ProducerRecord<String, ByteArray>>().value().decodeToString()
                sent += value
                if (value == "a2") {
                    throw InterruptException(InterruptedException("cancelled"))
                }
                secondArg<Callback>().onCompletion(null, null)
                CompletableFuture.completedFuture(null)
            }
        }
        val guarded = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined) {
            checks.incrementAndGet()
            if (exists.get()) 1 else null
        }

        // a2 was not acknowledged and a3 not sent, so the send must not return as if they were.
        assertThrows<CancellationException> {
            guarded.send(topic, listOf(message("a", 1), message("x", 1), message("a", 2), message("a", 3)))
        }
        sent.assert().containsExactly("a1", "x1", "a2")
        checks.get().assert().isEqualTo(1)

        exists.set(false)
        assertThrows<TransportUnavailableException> { guarded.send(topic, message("x", 2)) }
        checks.get().assert().isEqualTo(2)
        sent.size.assert().isEqualTo(3)
    }

    @Test
    fun `coroutine cancellation interrupts a blocked chained follow-up send in repeated-key batch`(): Unit =
        runBlocking {
            val enteredSecond = CountDownLatch(1)
            val interrupted = AtomicBoolean(false)
            val calls = AtomicInteger(0)
            val blockingProducer = mockk<Producer<String, ByteArray>> {
                every { send(any(), any<Callback>()) } answers {
                    if (calls.getAndIncrement() == 0) {
                        secondArg<Callback>().onCompletion(null, null)
                    } else {
                        enteredSecond.countDown()
                        try {
                            CountDownLatch(1).await(5, TimeUnit.SECONDS)
                        } catch (e: InterruptedException) {
                            interrupted.set(true)
                            throw InterruptException(e)
                        }
                    }
                    CompletableFuture.completedFuture(null)
                }
            }
            val blocking = KafkaTopicProducer(blockingProducer)
            val job = launch(Dispatchers.Default) {
                blocking.send(topic, listOf(message("a", 1), message("a", 2)))
            }
            enteredSecond.await(5, TimeUnit.SECONDS).assert().isTrue()
            val mark = TimeSource.Monotonic.markNow()
            withTimeout(5.seconds) { job.cancelAndJoin() }
            mark.elapsedNow().assert().isLessThan(2.seconds)
            interrupted.get().assert().isTrue()
        }

    @Test
    fun `repeated-key batch stops remaining keys and chained messages after an unavailable failure`(): Unit =
        runBlocking {
            // Case 1: unavailable failure in callback during first-round handoff stops remaining keys.
            val calls = AtomicInteger(0)
            val rawProducer = mockk<Producer<String, ByteArray>> {
                every { send(any(), any<Callback>()) } answers {
                    calls.incrementAndGet()
                    secondArg<Callback>().onCompletion(null, TimeoutException("unreachable"))
                    CompletableFuture.completedFuture(null)
                }
            }
            val guarded = KafkaTopicProducer(rawProducer, Dispatchers.Unconfined)
            assertThrows<TransportUnavailableException> {
                guarded.send(topic, listOf(message("a", 1), message("b", 1), message("a", 2), message("c", 1)))
            }
            calls.get().assert().isEqualTo(1)

            // Case 2: async unavailable failure on b1 prevents a2 from being sent once a1 succeeds.
            val messages = listOf(message("a", 1), message("b", 1), message("a", 2), message("b", 2))
            val sending = async(Dispatchers.Default) { runCatching { producer.send(topic, messages) } }
            awaitHanded(2)
            handed().assert().containsExactly("a1", "b1")
            // Complete a1 AFTER b1 fails so a's chain sees batch.stopped == true.
            mock.errorNext(TimeoutException("b1-timeout")).assert().isTrue()
            mock.completeNext().assert().isTrue()
            val failure = sending.await().exceptionOrNull()
            failure.assert().isInstanceOf(TransportUnavailableException::class.java)
            handed().assert().containsExactly("a1", "b1")
        }

    @Test
    fun `coroutine cancellation interrupts a blocked producer send immediately across all send paths`(): Unit =
        runBlocking {
            val batches = listOf(
                listOf(message("single", 1)),
                listOf(message("k0", 1), message("k1", 1), message("k2", 1)),
                listOf(message("a", 1), message("b", 1), message("a", 2)),
            )
            for (batch in batches) {
                val entered = CountDownLatch(1)
                val interrupted = AtomicBoolean(false)
                val calls = AtomicInteger(0)
                val blockingProducer = mockk<Producer<String, ByteArray>> {
                    every { send(any(), any<Callback>()) } answers {
                        calls.incrementAndGet()
                        entered.countDown()
                        try {
                            CountDownLatch(1).await(5, TimeUnit.SECONDS)
                        } catch (e: InterruptedException) {
                            interrupted.set(true)
                            throw InterruptException(e)
                        }
                        CompletableFuture.completedFuture(null)
                    }
                }
                val blocking = KafkaTopicProducer(blockingProducer)
                var caught: Throwable? = null
                val job = launch(Dispatchers.Default) {
                    try {
                        blocking.send(topic, batch)
                    } catch (e: CancellationException) {
                        caught = e
                        throw e
                    }
                }
                entered.await(5, TimeUnit.SECONDS).assert().isTrue()
                val mark = TimeSource.Monotonic.markNow()
                withTimeout(5.seconds) { job.cancelAndJoin() }
                mark.elapsedNow().assert().isLessThan(2.seconds)
                interrupted.get().assert().isTrue()
                caught.assert().isInstanceOf(CancellationException::class.java)
                calls.get().assert().isEqualTo(1)
            }
        }

    @Test
    fun `real KafkaProducer batch send cancels promptly against an unreachable broker`(): Unit = runBlocking {
        val unusedPort = ServerSocket(0).use { it.localPort }
        val raw = KafkaProducer<String, ByteArray>(
            mapOf(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to "127.0.0.1:$unusedPort",
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java.name,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG to ByteArraySerializer::class.java.name,
                ProducerConfig.MAX_BLOCK_MS_CONFIG to 10_000,
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG to 10_000,
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG to 5_000,
            ),
        )
        try {
            val real = KafkaTopicProducer(raw)
            val messages = (1..10).map { message("k$it", 1) }
            val job = launch(Dispatchers.Default) { real.send(topic, messages) }
            delay(100)
            val mark = TimeSource.Monotonic.markNow()
            withTimeout(5.seconds) { job.cancelAndJoin() }
            mark.elapsedNow().assert().isLessThan(2.seconds)
        } finally {
            raw.close(java.time.Duration.ofMillis(200))
        }
    }

    @Test
    fun `batch dispatch loop stops before next record when thread interrupt flag is raised between sends`(): Unit =
        runBlocking {
            val batches = listOf(
                listOf(message("k0", 1), message("k1", 1), message("k2", 1)),
                listOf(message("a", 1), message("b", 1), message("a", 2)),
            )
            for (batch in batches) {
                val calls = AtomicInteger(0)
                val rawProducer = mockk<Producer<String, ByteArray>> {
                    every { send(any(), any<Callback>()) } answers {
                        calls.incrementAndGet()
                        secondArg<Callback>().onCompletion(null, null)
                        Thread.currentThread().interrupt()
                        CompletableFuture.completedFuture(null)
                    }
                }
                val interrupting = KafkaTopicProducer(rawProducer)
                assertThrows<CancellationException> { interrupting.send(topic, batch) }
                calls.get().assert().isEqualTo(1)
            }
        }
}
