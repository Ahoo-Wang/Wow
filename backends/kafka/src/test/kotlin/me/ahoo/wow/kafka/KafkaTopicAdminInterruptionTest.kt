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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.Config
import org.apache.kafka.clients.admin.CreateTopicsResult
import org.apache.kafka.clients.admin.DescribeConfigsResult
import org.apache.kafka.clients.admin.DescribeTopicsResult
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.admin.TopicDescription
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.Node
import org.apache.kafka.common.TopicPartitionInfo
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.internals.KafkaFutureImpl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [KafkaTopicAdmin] runs its blocking [KafkaFuture.get] calls interruptibly, so cancelling the caller or hitting
 * `withTimeout` (as `KafkaDurability.checkCommands` does at startup) interrupts the blocked thread
 * immediately instead of waiting out the AdminClient's default API timeout.
 *
 * Uses lightweight direct Kafka subclasses and a JDK dynamic proxy for [Admin] rather than MockK, because MockK's
 * first-call `kotlin-reflect` member scan of [Admin] and ByteBuddy proxy generation can exceed the 15-second JUnit
 * `@Timeout` on a cold JVM under CI load.
 */
class KafkaTopicAdminInterruptionTest {
    private fun <T> blockingFuture(entered: CountDownLatch, interrupted: AtomicBoolean): KafkaFuture<T> =
        object : KafkaFutureImpl<T>() {
            override fun get(): T {
                entered.countDown()
                try {
                    Thread.sleep(BLOCK_MILLIS)
                } catch (cancelled: InterruptedException) {
                    interrupted.set(true)
                    throw cancelled
                }
                error("Future was not interrupted before sleeping out.")
            }

            override fun get(timeout: Long, unit: TimeUnit): T = get()
        }

    private fun createTopicsResult(values: Map<String, KafkaFuture<Void>>): CreateTopicsResult =
        object : CreateTopicsResult(emptyMap()) {
            override fun values(): Map<String, KafkaFuture<Void>> = values
        }

    private fun describeTopicsResult(values: Map<String, KafkaFuture<TopicDescription>>): DescribeTopicsResult =
        object : DescribeTopicsResult(null, values) {}

    private fun describeConfigsResult(values: Map<ConfigResource, KafkaFuture<Config>>): DescribeConfigsResult =
        object : DescribeConfigsResult(emptyMap()) {
            override fun values(): Map<ConfigResource, KafkaFuture<Config>> = values
        }

    private fun stubAdmin(
        onDescribeTopics: ((Collection<String>) -> DescribeTopicsResult)? = null,
        onCreateTopics: ((Collection<NewTopic>) -> CreateTopicsResult)? = null,
        onDescribeConfigs: ((Collection<ConfigResource>) -> DescribeConfigsResult)? = null,
    ): Admin = Proxy.newProxyInstance(
        Admin::class.java.classLoader,
        arrayOf(Admin::class.java),
    ) { proxy, method, args ->
        @Suppress("UNCHECKED_CAST")
        when (method.name) {
            "describeTopics" -> requireNotNull(onDescribeTopics) { "Unexpected Admin.describeTopics call." }(
                args[0] as Collection<String>,
            )

            "createTopics" -> requireNotNull(onCreateTopics) { "Unexpected Admin.createTopics call." }(
                args[0] as Collection<NewTopic>,
            )

            "describeConfigs" -> requireNotNull(onDescribeConfigs) { "Unexpected Admin.describeConfigs call." }(
                args[0] as Collection<ConfigResource>,
            )

            "toString" -> "StubAdmin"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            else -> throw UnsupportedOperationException("Unexpected Admin.${method.name} call.")
        }
    } as Admin

    private suspend fun assertInterruptsOnCancel(
        entered: CountDownLatch,
        interrupted: AtomicBoolean,
        call: suspend () -> Unit,
    ) {
        val job = coroutineScope {
            val running = launch(Dispatchers.Default) { call() }
            runInterruptible(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) }.assert().isTrue()
            withTimeout(5.seconds) { running.cancelAndJoin() }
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
        val describe = describeTopicsResult(mapOf("orders" to stuck))
        val admin = stubAdmin(onDescribeTopics = { topics ->
            topics.assert().isEqualTo(setOf("orders"))
            describe
        })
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
        val describe = describeTopicsResult(mapOf("orders" to stuck))
        val admin = stubAdmin(onDescribeTopics = { topics ->
            topics.assert().isEqualTo(setOf("orders"))
            describe
        })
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
        val created = createTopicsResult(mapOf("orders" to stuck))
        val admin = stubAdmin(onCreateTopics = { created })
        assertInterruptsOnCancel(entered, interrupted) {
            KafkaTopicAdmin(admin).create(mapOf("orders" to 4))
        }
    }

    @Test
    @Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `durability interrupts blocking describeConfigs under checkCommands timeout`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val partition = TopicPartitionInfo(
            0,
            Node(0, "localhost", 9092),
            listOf(Node(0, "localhost", 9092)),
            emptyList()
        )
        val description = TopicDescription("orders", false, listOf(partition))
        val describeTopics = describeTopicsResult(mapOf("orders" to KafkaFuture.completedFuture(description)))
        val stuckConfig = blockingFuture<Config>(entered, interrupted)
        val describeConfigs = describeConfigsResult(
            mapOf(ConfigResource(ConfigResource.Type.TOPIC, "orders") to stuckConfig),
        )
        val admin = stubAdmin(
            onDescribeTopics = { topics ->
                topics.assert().isEqualTo(setOf("orders"))
                describeTopics
            },
            onDescribeConfigs = { describeConfigs },
        )
        val durability = KafkaDurability(
            replicationFactor = null,
            minInsyncReplicas = null,
            dev = false,
        )

        val warnings = withTimeout(5.seconds) {
            // A read that outlasts the check: its own deadline does not end it, so the check's interrupt has to.
            durability.checkCommands(setOf("orders"), timeout = 250.milliseconds) { topics, _ ->
                KafkaTopicAdmin(admin).durabilityPerTopic(topics, 5.seconds)
            }
        }
        warnings.assert().isEmpty()
        entered.count.assert().isZero()
        interrupted.get().assert().isTrue()
    }

    private companion object {
        const val BLOCK_MILLIS = 10_000L
    }
}
