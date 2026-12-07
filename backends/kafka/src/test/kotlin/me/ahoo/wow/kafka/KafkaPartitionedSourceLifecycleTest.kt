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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.TimeoutException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class KafkaPartitionedSourceLifecycleTest {
    @Test
    fun `poll and readAt translate KafkaException thrown when constructing consumer`(): Unit = runBlocking {
        val boom = TimeoutException("metadata fetch timed out")
        val source = KafkaPartitionedSource(
            consumers = { throw boom },
            pollTimeout = 50.milliseconds,
            dispatcher = Dispatchers.IO,
        )
        val pollFailure = assertThrows<TransportUnavailableException> {
            runBlocking { source.read("orders", 0, 0L, 10L).toList() }
        }
        causesOf(pollFailure).any {
            it is TimeoutException && it.message == "metadata fetch timed out"
        }.assert().isTrue()

        val readAtFailure = assertThrows<TransportUnavailableException> {
            runBlocking { source.readAt("orders", 0, listOf(1L)) }
        }
        causesOf(readAtFailure).any {
            it is TimeoutException && it.message == "metadata fetch timed out"
        }.assert().isTrue()
    }

    @Test
    fun `poll and readAt close consumer if cancelled while consumer factory completes`(): Unit = runBlocking {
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

        verifyCancelledCreationCloses { source -> source.read("orders", 0, 0L, 10L).toList() }
        verifyCancelledCreationCloses { source -> source.readAt("orders", 0, listOf(1L)) }
    }

    @Test
    fun `poll stops at until offset and readAt reads offset while closing consumer`(): Unit = runBlocking {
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
        val polled = pollSource.read("orders", 0, 0L, 2L).toList()
        polled.map { it.offset }.assert().containsExactly(0L, 1L)
        verify(exactly = 1) { pollConsumer.close(any<CloseOptions>()) }

        val readAtConsumer = mockk<Consumer<String, ByteArray>>(relaxed = true)
        every { readAtConsumer.beginningOffsets(listOf(target)) } returns mapOf(target to 0L)
        every { readAtConsumer.endOffsets(listOf(target)) } returns mapOf(target to 3L)
        every { readAtConsumer.position(target) } returns 2L
        every { readAtConsumer.poll(any<Duration>()) } returns ConsumerRecords(mapOf(target to listOf(r1)))

        val readAtSource = KafkaPartitionedSource(
            consumers = { readAtConsumer },
            pollTimeout = 50.milliseconds,
            dispatcher = Dispatchers.IO,
        )
        val fetched = readAtSource.readAt("orders", 0, listOf(1L))
        fetched.keys.assert().containsExactly(1L)
        verify(exactly = 1) { readAtConsumer.close(any<CloseOptions>()) }
    }
}
