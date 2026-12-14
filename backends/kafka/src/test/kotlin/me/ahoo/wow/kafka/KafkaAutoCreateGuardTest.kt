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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.transport.TransportConfig
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.Config
import org.apache.kafka.clients.admin.ConfigEntry
import org.apache.kafka.clients.admin.DescribeClusterResult
import org.apache.kafka.clients.admin.DescribeConfigsResult
import org.apache.kafka.clients.admin.DescribeTopicsResult
import org.apache.kafka.clients.admin.TopicDescription
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.Node
import org.apache.kafka.common.TopicPartitionInfo
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.errors.ClusterAuthorizationException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.apache.kafka.common.internals.KafkaFutureImpl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.concurrent.ExecutionException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Guards against Kafka broker topic auto-creation (#8703): admin topic existence checks, broker
 * `auto.create.topics.enable` startup warnings, and provider wiring.
 */
class KafkaAutoCreateGuardTest {
    private val provider = KafkaTransportProvider()

    private fun config(vararg options: Pair<String, String>, development: Boolean = false) =
        TransportConfig.of("kafka", "kafka", options.toMap(), development = development)

    private fun brokerConfigsAdmin(nodes: List<Node>, configsByBroker: Map<Node, Config>): Admin {
        val cluster = mockk<DescribeClusterResult> {
            every { nodes() } returns KafkaFuture.completedFuture(nodes)
        }
        val resources = configsByBroker.mapKeys { (node, _) ->
            ConfigResource(ConfigResource.Type.BROKER, node.idString())
        }
        val describeConfigs = mockk<DescribeConfigsResult> {
            every { all() } returns KafkaFuture.completedFuture(resources)
        }
        return mockk(relaxed = true) {
            every { describeCluster() } returns cluster
            every { describeConfigs(any()) } returns describeConfigs
        }
    }

    @Test
    fun `exists returns true for existing topics and false for missing topics`(): Unit = runBlocking {
        val node = Node(0, "localhost", 9092)
        val present = TopicDescription(
            "wow.shop.commands",
            false,
            listOf(TopicPartitionInfo(0, node, listOf(node), listOf(node))),
        )
        val missingFuture = KafkaFutureImpl<TopicDescription>().apply {
            completeExceptionally(UnknownTopicOrPartitionException("missing"))
        }
        val admin = mockk<Admin>(relaxed = true) {
            every { describeTopics(setOf("wow.shop.commands")) } returns mockk<DescribeTopicsResult> {
                every { topicNameValues() } returns mapOf("wow.shop.commands" to KafkaFuture.completedFuture(present))
            }
            every { describeTopics(setOf("wow.missing.commands")) } returns mockk<DescribeTopicsResult> {
                every { topicNameValues() } returns mapOf("wow.missing.commands" to missingFuture)
            }
        }
        val topicAdmin = KafkaTopicAdmin(admin, dispatcher = Dispatchers.Unconfined)
        topicAdmin.exists("wow.shop.commands").assert().isTrue()
        topicAdmin.exists("wow.missing.commands").assert().isFalse()
    }

    @Test
    fun `autoCreateTopicsEnabled detects broker config true, false, absent, and empty cluster`(): Unit = runBlocking {
        val broker0 = Node(0, "localhost", 9092)
        val broker1 = Node(1, "localhost", 9093)

        val enabled = brokerConfigsAdmin(
            listOf(broker0, broker1),
            mapOf(
                broker0 to Config(listOf(ConfigEntry(KafkaTopicAdmin.AUTO_CREATE_TOPICS_ENABLE, "false"))),
                broker1 to Config(listOf(ConfigEntry(KafkaTopicAdmin.AUTO_CREATE_TOPICS_ENABLE, " TRUE "))),
            ),
        )
        KafkaTopicAdmin(enabled, dispatcher = Dispatchers.Unconfined).autoCreateTopicsEnabled().assert().isTrue()

        val disabled = brokerConfigsAdmin(
            listOf(broker0),
            mapOf(broker0 to Config(listOf(ConfigEntry(KafkaTopicAdmin.AUTO_CREATE_TOPICS_ENABLE, "false")))),
        )
        KafkaTopicAdmin(disabled, dispatcher = Dispatchers.Unconfined).autoCreateTopicsEnabled().assert().isFalse()

        val absent = brokerConfigsAdmin(listOf(broker0), mapOf(broker0 to Config(emptyList())))
        KafkaTopicAdmin(absent, dispatcher = Dispatchers.Unconfined).autoCreateTopicsEnabled().assert().isFalse()

        val emptyCluster = brokerConfigsAdmin(emptyList(), emptyMap())
        KafkaTopicAdmin(emptyCluster, dispatcher = Dispatchers.Unconfined).autoCreateTopicsEnabled().assert().isFalse()
    }

    @Test
    fun `autoCreateTopicsEnabled translates ExecutionException from describeCluster and describeConfigs`(): Unit =
        runBlocking {
            val authFailure = ClusterAuthorizationException("cannot describe cluster")
            val failedCluster = KafkaFutureImpl<Collection<Node>>().apply { completeExceptionally(authFailure) }
            val admin = mockk<Admin>(relaxed = true) {
                every { describeCluster() } returns mockk { every { nodes() } returns failedCluster }
            }
            val topicAdmin = KafkaTopicAdmin(admin, dispatcher = Dispatchers.Unconfined)
            assertThrows<TransportUnavailableException> { topicAdmin.autoCreateTopicsEnabled() }
                .cause.assert().isSameAs(authFailure)

            val nullClusterExec = ExecutionException(null)
            every { admin.describeCluster() } returns mockk {
                every { nodes() } returns mockk { every { get() } throws nullClusterExec }
            }
            val rethrownCluster = assertThrows<ExecutionException> { topicAdmin.autoCreateTopicsEnabled() }
            (rethrownCluster as Throwable).assert().isSameAs(nullClusterExec)

            val broker0 = Node(0, "localhost", 9092)
            every { admin.describeCluster() } returns mockk {
                every { nodes() } returns KafkaFuture.completedFuture(listOf(broker0))
            }
            val failedConfigs = KafkaFutureImpl<Map<ConfigResource, Config>>().apply {
                completeExceptionally(authFailure)
            }
            every { admin.describeConfigs(any()) } returns mockk { every { all() } returns failedConfigs }
            assertThrows<TransportUnavailableException> { topicAdmin.autoCreateTopicsEnabled() }
                .cause.assert().isSameAs(authFailure)

            val nullConfigsExec = ExecutionException(null)
            every { admin.describeConfigs(any()) } returns mockk {
                every { all() } returns mockk { every { get() } throws nullConfigsExec }
            }
            val rethrownConfigs = assertThrows<ExecutionException> { topicAdmin.autoCreateTopicsEnabled() }
            (rethrownConfigs as Throwable).assert().isSameAs(nullConfigsExec)
        }

    @Test
    fun `checkAutoCreateQuietly warns when enabled, suppresses in dev, and logs gently when refused or unavailable`():
        Unit = runBlocking {
        val durability = KafkaTransportProvider.durability(config())
        val enabled = durability.checkAutoCreateQuietly { true }
        enabled.size.assert().isEqualTo(1)
        enabled.single().assert()
            .contains("auto.create.topics.enable=true")
            .contains("num.partitions")
            .contains("auto.create.topics.enable=false")

        durability.checkAutoCreateQuietly { false }.assert().isEmpty()
        KafkaTransportProvider.durability(config(development = true))
            .checkAutoCreateQuietly { error("not asked") }.assert().isEmpty()

        val logger = LoggerFactory.getLogger(KafkaTransportProvider::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            durability.checkAutoCreateQuietly {
                throw KafkaFailures.translate(ClusterAuthorizationException("Cluster authorization failed."))
            }.assert().isEmpty()
            durability.checkAutoCreateQuietly { error("broker unavailable") }.assert().isEmpty()
            durability.checkAutoCreateQuietly(50.milliseconds) { awaitCancellation() }.assert().isEmpty()
        } finally {
            logger.detachAppender(appender)
        }
        val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        warnings.size.assert().isEqualTo(1)
        warnings.single().assert().contains("DESCRIBE_CONFIGS").contains("auto.create.topics.enable")
        val infos = appender.list.filter { it.level == Level.INFO }.map { it.formattedMessage }
        infos.assert().contains("The broker's auto.create.topics.enable setting could not be read.")
        infos.any { "could not be read in 50ms" in it }.assert().isTrue()

        assertThrows<CancellationException> {
            runBlocking { durability.checkAutoCreateQuietly { throw CancellationException("shutdown") } }
        }.message.assert().isEqualTo("shutdown")
    }

    @Test
    fun `transport warnings combine durability and broker auto-create checks and open wires admin exists to producer`():
        Unit = runBlocking {
        val admin = mockk<KafkaTopicAdmin>(relaxed = true) {
            coEvery { exists("wow.shop.commands") } returns true
            coEvery { exists("wow.missing.commands") } returns false
            coEvery { durability(setOf("wow.shop.commands")) } returns mapOf("wow.shop.commands" to TopicDurability(1, 1))
            coEvery { autoCreateTopicsEnabled() } returns true
        }
        var existsCheck: (suspend (String) -> Boolean)? = null
        val transport = provider.open(
            config = config("bootstrap-servers" to "localhost:9092", "topics.allow-single-replica" to "true"),
            producerOf = { _, check ->
                existsCheck = check
                mockk(relaxed = true)
            },
            adminOf = { _, _, _ -> admin },
            sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
        )
        val check = checkNotNull(existsCheck)
        check("wow.shop.commands").assert().isTrue()
        check("wow.missing.commands").assert().isFalse()

        val warnings = transport.warnings(setOf("wow.shop.commands"))
        warnings.size.assert().isEqualTo(2)
        warnings[0].assert().contains("wow.shop.commands")
        warnings[1].assert().contains("auto.create.topics.enable=true")
        transport.close()

        // Without topics.allow-single-replica, a non-durable command topic refuses startup outside development.
        val strict = provider.open(
            config = config("bootstrap-servers" to "localhost:9092"),
            producerOf = { _, _ -> mockk(relaxed = true) },
            adminOf = { _, _, _ -> admin },
            sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
        )
        assertThrows<me.ahoo.wow.spi.config.WowConfigurationException> {
            strict.warnings(setOf("wow.shop.commands"))
        }.key.assert().isEqualTo("wow.kafka.topics.allow-single-replica")
        strict.close()
    }

    @Test
    fun `transport warnings run durability and broker auto-create checks concurrently`(): Unit = runBlocking {
        val durabilityStarted = CompletableDeferred<Unit>()
        val autoCreateStarted = CompletableDeferred<Unit>()
        val admin = mockk<KafkaTopicAdmin>(relaxed = true) {
            coEvery { durability(setOf("wow.shop.commands")) } coAnswers {
                durabilityStarted.complete(Unit)
                autoCreateStarted.await()
                mapOf("wow.shop.commands" to TopicDurability(1, 1))
            }
            coEvery { autoCreateTopicsEnabled() } coAnswers {
                autoCreateStarted.complete(Unit)
                durabilityStarted.await()
                true
            }
        }
        val transport = provider.open(
            config = config("bootstrap-servers" to "localhost:9092", "topics.allow-single-replica" to "true"),
            producerOf = { _, _ -> mockk(relaxed = true) },
            adminOf = { _, _, _ -> admin },
            sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
        )
        // Only finishes if both checks run concurrently; sequential execution would deadlock until timeout.
        val warnings = withTimeout(5.seconds) { transport.warnings(setOf("wow.shop.commands")) }
        warnings.size.assert().isEqualTo(2)
        transport.close()
    }
}
