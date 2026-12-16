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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.Config
import org.apache.kafka.clients.admin.CreateTopicsResult
import org.apache.kafka.clients.admin.DescribeConfigsResult
import org.apache.kafka.clients.admin.DescribeTopicsResult
import org.apache.kafka.clients.admin.TopicDescription
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.Node
import org.apache.kafka.common.TopicPartitionInfo
import org.apache.kafka.common.config.ConfigResource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [KafkaTopicAdmin] runs its blocking [KafkaFuture.get] calls interruptibly, so cancelling the caller or hitting
 * `withTimeout` (as `KafkaTransportProvider.Durability.checkQuietly` does at startup) interrupts the blocked thread
 * immediately instead of waiting out the AdminClient's default API timeout.
 */
class KafkaTopicAdminInterruptionTest {
    private fun <T> blockingFuture(entered: CountDownLatch, interrupted: AtomicBoolean): KafkaFuture<T> = mockk {
        every { get() } answers {
            entered.countDown()
            try {
                Thread.sleep(BLOCK_MILLIS)
            } catch (cancelled: InterruptedException) {
                interrupted.set(true)
                throw cancelled
            }
            error("Future was not interrupted before sleeping out.")
        }
    }

    private suspend fun assertInterruptsOnCancel(
        entered: CountDownLatch,
        interrupted: AtomicBoolean,
        call: suspend () -> Unit,
    ) {
        val job = coroutineScope {
            val running = launch(Dispatchers.Default) { call() }
            withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) }.assert().isTrue()
            withTimeout(1.seconds) { running.cancelAndJoin() }
            running
        }
        job.isCancelled.assert().isTrue()
        interrupted.get().assert().isTrue()
    }

    @Test
    @Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `partitions interrupts blocking KafkaFuture on cancellation`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val stuck = blockingFuture<TopicDescription>(entered, interrupted)
        val describe = mockk<DescribeTopicsResult> {
            every { topicNameValues() } returns mapOf("orders" to stuck)
        }
        val admin = mockk<Admin> { every { describeTopics(setOf("orders")) } returns describe }
        assertInterruptsOnCancel(entered, interrupted) {
            KafkaTopicAdmin(admin).partitions(setOf("orders"))
        }
    }

    @Test
    @Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `topicId interrupts blocking KafkaFuture on cancellation`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val stuck = blockingFuture<TopicDescription>(entered, interrupted)
        val describe = mockk<DescribeTopicsResult> {
            every { topicNameValues() } returns mapOf("orders" to stuck)
        }
        val admin = mockk<Admin> { every { describeTopics(setOf("orders")) } returns describe }
        assertInterruptsOnCancel(entered, interrupted) {
            KafkaTopicAdmin(admin).topicId("orders")
        }
    }

    @Test
    @Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `create interrupts blocking KafkaFuture on cancellation`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val stuck = blockingFuture<Void>(entered, interrupted)
        val created = mockk<CreateTopicsResult> {
            every { values() } returns mapOf("orders" to stuck)
        }
        val admin = mockk<Admin> { every { createTopics(any()) } returns created }
        assertInterruptsOnCancel(entered, interrupted) {
            KafkaTopicAdmin(admin).create(mapOf("orders" to 4))
        }
    }

    @Test
    @Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `durability interrupts blocking describeConfigs under checkQuietly timeout`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val partition = TopicPartitionInfo(
            0,
            Node(0, "localhost", 9092),
            listOf(Node(0, "localhost", 9092)),
            emptyList()
        )
        val description = TopicDescription("orders", false, listOf(partition))
        val describeTopics = mockk<DescribeTopicsResult> {
            every { topicNameValues() } returns mapOf("orders" to KafkaFuture.completedFuture(description))
        }
        val stuckConfigs = blockingFuture<Map<ConfigResource, Config>>(entered, interrupted)
        val describeConfigs = mockk<DescribeConfigsResult> { every { all() } returns stuckConfigs }
        val admin = mockk<Admin> {
            every { describeTopics(setOf("orders")) } returns describeTopics
            every { describeConfigs(any()) } returns describeConfigs
        }
        val durability = KafkaTransportProvider.Durability(
            replicationFactor = null,
            minInsyncReplicas = null,
            dev = false
        )

        val warnings = withTimeout(1.seconds) {
            durability.checkQuietly(timeout = 100.milliseconds) {
                KafkaTopicAdmin(admin).durability(setOf("orders"))
            }
        }
        warnings.assert().isEmpty()
        entered.count.assert().isZero()
        interrupted.get().assert().isTrue()
    }

    private companion object {
        const val BLOCK_MILLIS = 5_000L
    }
}
