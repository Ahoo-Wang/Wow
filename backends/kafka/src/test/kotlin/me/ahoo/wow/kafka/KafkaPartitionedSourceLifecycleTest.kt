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
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.InterruptException
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.WakeupException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class KafkaPartitionedSourceLifecycleTest {
    @Test
    fun `poll translates KafkaException thrown when constructing consumer`(): Unit = runBlocking {
        val boom = TimeoutException("metadata fetch timed out")
        val source = KafkaPartitionedSource(
            consumers = { throw boom },
            pollTimeout = 50.milliseconds,
            dispatcher = Dispatchers.IO,
        )
        val pollFailure = assertThrows<TransportUnavailableException> {
            runBlocking { source.read("orders", 0, ReadPosition.First.of(), 10L).toList() }
        }
        causesOf(pollFailure).any {
            it is TimeoutException && it.message == "metadata fetch timed out"
        }.assert().isTrue()
    }

    @Test
    fun `poll closes consumer if cancelled while consumer factory completes`(): Unit = runBlocking {
        suspend fun verifyCancelledCreationCloses(run: suspend (KafkaPartitionedSource) -> Unit) {
            val consumer = mockk<Consumer<String, ByteArray>>(relaxed = true)
            val inFactory = CompletableDeferred<Unit>()
            val releaseFactory = CompletableDeferred<Unit>()
            val source = KafkaPartitionedSource(
                consumers = {
                    inFactory.complete(Unit)
                    runBlocking { releaseFactory.await() }
                    consumer
                },
                pollTimeout = 50.milliseconds,
                dispatcher = Dispatchers.IO,
            )
            val job = launch { run(source) }
            inFactory.await()
            val cancelling = launch { job.cancelAndJoin() }
            // Wait briefly so cancellation is pending on the coroutine before the factory returns the consumer.
            releaseFactory.complete(Unit)
            cancelling.join()
            verify(exactly = 1) { consumer.close(any<CloseOptions>()) }
        }

        verifyCancelledCreationCloses { source -> source.read("orders", 0, ReadPosition.First.of(), 10L).toList() }
    }

    @Test
    fun `poll stops at until offset while closing consumer`(): Unit = runBlocking {
        val target = TopicPartition("orders", 0)
        val pollConsumer = mockk<Consumer<String, ByteArray>>(relaxed = true)
        every { pollConsumer.beginningOffsets(listOf(target)) } returns mapOf(target to 0L)
        every { pollConsumer.endOffsets(listOf(target)) } returns mapOf(target to 3L)
        every { pollConsumer.position(target) } returns 3L
        val r0 = ConsumerRecord("orders", 0, 0L, "k0", "v0".toByteArray())
        val r1 = ConsumerRecord("orders", 0, 1L, "k1", "v1".toByteArray())
        val r2 = ConsumerRecord("orders", 0, 2L, "k2", "v2".toByteArray())
        every { pollConsumer.poll(any<Duration>()) } returns ConsumerRecords(mapOf(target to listOf(r0, r1, r2)))

        val pollSource = KafkaPartitionedSource(
            consumers = { pollConsumer },
            pollTimeout = 50.milliseconds,
            dispatcher = Dispatchers.IO,
        )
        val polled = pollSource.read("orders", 0, ReadPosition.First.of(), 2L)
            .filterIsInstance<SourceMessage>().toList()
        polled.map { it.offset }.assert().containsExactly(0L, 1L)
        verify(exactly = 1) { pollConsumer.close(any<CloseOptions>()) }
    }

    @Test
    fun `cancelled metadata offsets interrupts consumer, clears interrupt flag, and unblocks other topics (#10555)`():
        Unit = runBlocking {
        val stuckTopic = "stuck-orders"
        val healthyTopic = "healthy-stock"
        val inEndOffsets = CompletableDeferred<Unit>()
        val gate = CountDownLatch(1)
        val consumer = mockk<Consumer<String, ByteArray>>(relaxed = true)
        every { consumer.beginningOffsets(any()) } answers {
            firstArg<Collection<TopicPartition>>().associateWith { 0L }
        }
        every { consumer.endOffsets(any()) } answers {
            val partitions = firstArg<Collection<TopicPartition>>()
            if (partitions.any { it.topic() == stuckTopic }) {
                inEndOffsets.complete(Unit)
                try {
                    gate.await(30, TimeUnit.SECONDS)
                } catch (e: InterruptedException) {
                    throw InterruptException(e)
                }
                partitions.associateWith { 0L }
            } else {
                // Single-thread executor guarantees this runs on the exact thread interrupted above.
                check(!Thread.currentThread().isInterrupted) { "Interrupt flag remained set on metadata call." }
                partitions.associateWith { 9L }
            }
        }
        val singleThread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val source = KafkaPartitionedSource(
            consumers = { consumer },
            pollTimeout = 50.milliseconds,
            dispatcher = singleThread,
        )
        try {
            val stuck = async { source.offsets(stuckTopic, 0) }
            inEndOffsets.await()
            withTimeout(5.seconds) { stuck.cancelAndJoin() }
            stuck.isCancelled.assert().isTrue()
            val other = withTimeout(5.seconds) { source.offsets(healthyTopic, 0) }
            other.assert().isEqualTo(PartitionOffsets.of(0L, 9L))
        } finally {
            gate.countDown()
            source.close()
            singleThread.close()
        }
    }

    @Test
    fun `cancelled second read ends promptly when dedicated consumer blocks in endOffsets (#10555)`(): Unit =
        runBlocking {
            val topic = "orders"
            val zero = TopicPartition(topic, 0)
            val shared = MockConsumer<String, ByteArray>("earliest").apply {
                updateBeginningOffsets(mapOf(zero to 0L))
                updateEndOffsets(mapOf(zero to 0L))
            }
            val inEndOffsets = CompletableDeferred<Unit>()
            val gate = CountDownLatch(1)
            val dedicated = mockk<Consumer<String, ByteArray>>(relaxed = true)
            every { dedicated.beginningOffsets(listOf(zero)) } returns mapOf(zero to 0L)
            every { dedicated.endOffsets(listOf(zero)) } answers {
                inEndOffsets.complete(Unit)
                try {
                    gate.await(30, TimeUnit.SECONDS)
                } catch (e: InterruptedException) {
                    throw InterruptException(e)
                }
                mapOf(zero to 0L)
            }
            val made = ArrayDeque<Consumer<String, ByteArray>>(listOf(shared, dedicated))
            val source = KafkaPartitionedSource(
                consumers = { synchronized(made) { made.removeFirst() } },
                pollTimeout = 50.milliseconds,
                dispatcher = Dispatchers.IO,
            )
            val first = launch { source.read(topic, 0, ReadPosition.First.of()).toList() }
            try {
                // Wait until partition 0 is held by the shared consumer so the second read opens its own consumer.
                withTimeout(5.seconds) {
                    while (synchronized(made) { made.size > 1 }) {
                        kotlinx.coroutines.delay(5)
                    }
                }
                var caught: Throwable? = null
                val second = launch {
                    try {
                        source.read(topic, 0, ReadPosition.First.of()).toList()
                    } catch (e: CancellationException) {
                        caught = e
                        throw e
                    }
                }
                inEndOffsets.await()
                withTimeout(5.seconds) { second.cancelAndJoin() }
                caught.assert().isNotNull()
                verify(exactly = 1) {
                    dedicated.close(match<CloseOptions> { it.timeout() == Optional.of(Duration.ZERO) })
                }
            } finally {
                gate.countDown()
                first.cancelAndJoin()
                source.close()
            }
        }

    @Test
    fun `cancelled bounded read ends promptly when poll loop blocks in verifyEnd (#10555)`(): Unit = runBlocking {
        val topic = "orders"
        val zero = TopicPartition(topic, 0)
        val inVerifyEnd = CompletableDeferred<Unit>()
        val gate = CountDownLatch(1)
        val endCalls = AtomicInteger(0)
        val dedicated = mockk<Consumer<String, ByteArray>>(relaxed = true)
        every { dedicated.beginningOffsets(listOf(zero)) } returns mapOf(zero to 0L)
        every { dedicated.endOffsets(listOf(zero)) } answers {
            if (endCalls.incrementAndGet() == 1) {
                mapOf(zero to 10L)
            } else {
                inVerifyEnd.complete(Unit)
                try {
                    gate.await(30, TimeUnit.SECONDS)
                } catch (e: InterruptedException) {
                    throw InterruptException(e)
                }
                mapOf(zero to 10L)
            }
        }
        every { dedicated.poll(any<Duration>()) } returns ConsumerRecords.empty()
        every { dedicated.position(zero) } returns 0L
        val source = KafkaPartitionedSource(
            consumers = { dedicated },
            pollTimeout = 50.milliseconds,
            dispatcher = Dispatchers.IO,
        )
        var caught: Throwable? = null
        val reading = launch {
            try {
                source.read(topic, 0, ReadPosition.First.of(), 10L).toList()
            } catch (e: CancellationException) {
                caught = e
                throw e
            }
        }
        try {
            inVerifyEnd.await()
            withTimeout(5.seconds) { reading.cancelAndJoin() }
            caught.assert().isNotNull()
            verify(exactly = 1) {
                dedicated.close(match<CloseOptions> { it.timeout() == Optional.of(Duration.ZERO) })
            }
        } finally {
            gate.countDown()
            source.close()
        }
    }

    @Test
    fun `last leave wakes shared consumer in endOffsets and closes at once, while join and non-last leave do not (#10555)`():
        Unit = runBlocking {
        val topic = "orders"
        val inEndOffsets = CompletableDeferred<Unit>()
        val gate = CountDownLatch(1)
        val woken = AtomicBoolean(false)
        val wakeups = AtomicInteger(0)
        val consumer = mockk<Consumer<String, ByteArray>>(relaxed = true)
        every { consumer.beginningOffsets(any()) } answers {
            firstArg<Collection<TopicPartition>>().associateWith { 0L }
        }
        every { consumer.endOffsets(any()) } answers {
            inEndOffsets.complete(Unit)
            gate.await(30, TimeUnit.SECONDS)
            if (woken.getAndSet(false)) {
                throw WakeupException()
            }
            firstArg<Collection<TopicPartition>>().associateWith { 0L }
        }
        every { consumer.wakeup() } answers {
            wakeups.incrementAndGet()
            woken.set(true)
            gate.countDown()
        }
        val shared = SharedTopicConsumer(topic, { consumer }, 50.milliseconds, Dispatchers.IO)
        val first = checkNotNull(shared.join(0, ReadPosition.First.of()))
        inEndOffsets.await()

        // Joining or leaving while another partition remains joined must NOT wake placement's endOffsets.
        val second = checkNotNull(shared.join(1, ReadPosition.First.of()))
        wakeups.get().assert().isZero()
        shared.leave(second)
        wakeups.get().assert().isZero()

        // Leaving the last partition MUST wake endOffsets and close with zero timeout.
        withTimeout(5.seconds) { shared.leave(first) }
        wakeups.get().assert().isEqualTo(1)
        verify(exactly = 1) { consumer.close(match<CloseOptions> { it.timeout() == Optional.of(Duration.ZERO) }) }
        shared.close()
    }
}
