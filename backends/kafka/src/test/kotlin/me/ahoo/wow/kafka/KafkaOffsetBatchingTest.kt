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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.common.PartitionInfo
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Failure isolation and leader-cancellation tests for coalesced [KafkaPartitionedSource.offsets] batches. */
class KafkaOffsetBatchingTest {
    private val topic = "wow.offset.batch"

    private suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(10.seconds) {
            while (!condition()) {
                delay(5.milliseconds)
            }
        }
    }

    @Test
    fun `single-topic offsets failure propagates and non-Kafka fallback errors isolate per topic`(): Unit = runBlocking {
        val healthy = "wow.healthy.single"
        val missing = "wow.missing.single"
        val mock = object : MockConsumer<String, ByteArray>("earliest") {
            override fun beginningOffsets(partitions: Collection<TopicPartition>): MutableMap<TopicPartition, Long> {
                if (partitions.size == 1 && partitions.single().topic() == missing) {
                    throw TopicAuthorizationException("denied: $missing")
                }
                return super.beginningOffsets(partitions)
            }
        }
        val p0 = TopicPartition(healthy, 0)
        mock.updateBeginningOffsets(mapOf(p0 to 1L))
        mock.updateEndOffsets(mapOf(p0 to 9L))
        val source = KafkaPartitionedSource({ mock }, pollTimeout = 1.milliseconds, dispatcher = Dispatchers.IO)

        val singleFailure = runCatching { source.offsets(missing, 0) }.exceptionOrNull()
        singleFailure.assert().isInstanceOf(TransportUnavailableException::class.java)

        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val holdOnce = AtomicBoolean(true)
        val fallbackMock = object : MockConsumer<String, ByteArray>("earliest") {
            override fun assign(partitions: Collection<TopicPartition>) {
                super.assign(partitions)
                if (holdOnce.compareAndSet(true, false)) {
                    entered.countDown()
                    gate.await()
                }
            }

            override fun beginningOffsets(partitions: Collection<TopicPartition>): MutableMap<TopicPartition, Long> =
                partitions.filter { it.topic() == healthy }.associateWith { 1L }.toMutableMap()

            override fun endOffsets(partitions: Collection<TopicPartition>): MutableMap<TopicPartition, Long> =
                partitions.filter { it.topic() == healthy }.associateWith { 9L }.toMutableMap()
        }
        val fallbackSource = KafkaPartitionedSource(
            { fallbackMock },
            pollTimeout = 1.milliseconds,
            dispatcher = Dispatchers.IO,
        )
        val holder = async(Dispatchers.Default) { fallbackSource.offsets(healthy, 0) }
        withTimeout(10.seconds) { runInterruptible(Dispatchers.IO) { entered.await() } }
        val missingOutcome = async(Dispatchers.Default) { runCatching { fallbackSource.offsets(missing, 0) } }
        val healthyOutcome = async(Dispatchers.Default) { fallbackSource.offsets(healthy, 0) }
        awaitCondition { fallbackSource.pendingOffsetRequests() == 2 }
        gate.countDown()

        holder.await().assert().isEqualTo(PartitionOffsets.of(1L, 9L))
        healthyOutcome.await().assert().isEqualTo(PartitionOffsets.of(1L, 9L))
        missingOutcome.await().exceptionOrNull().assert().isInstanceOf(NoSuchElementException::class.java)
        source.close()
        fallbackSource.close()
    }

    @Test
    fun `cancelling offsets leader while queued behind metadata lets follower retry and succeed`(): Unit = runBlocking {
        val partitionsGate = CountDownLatch(1)
        val partitionsEntered = CountDownLatch(1)
        val mock = object : MockConsumer<String, ByteArray>("earliest") {
            override fun partitionsFor(topic: String): List<PartitionInfo> {
                partitionsEntered.countDown()
                partitionsGate.await()
                return super.partitionsFor(topic)
            }
        }
        val p0 = TopicPartition(topic, 0)
        mock.updatePartitions(topic, listOf(PartitionInfo(topic, 0, null, emptyArray(), emptyArray())))
        mock.updateBeginningOffsets(mapOf(p0 to 3L))
        mock.updateEndOffsets(mapOf(p0 to 8L))
        val source = KafkaPartitionedSource({ mock }, pollTimeout = 1.milliseconds, dispatcher = Dispatchers.IO)

        val blocker = async(Dispatchers.Default) { source.partitions(topic) }
        withTimeout(10.seconds) { runInterruptible(Dispatchers.IO) { partitionsEntered.await() } }
        val leader = async(Dispatchers.Default) { source.offsets(topic, 0) }
        awaitCondition { source.pendingOffsetRequests() == 1 }
        val follower = async(Dispatchers.Default) { source.offsets(topic, 0) }
        awaitCondition { source.pendingOffsetRequests() == 2 }

        leader.cancel()
        leader.join()
        partitionsGate.countDown()
        blocker.await()
        follower.await().assert().isEqualTo(PartitionOffsets.of(3L, 8L))
        source.close()
    }
}
