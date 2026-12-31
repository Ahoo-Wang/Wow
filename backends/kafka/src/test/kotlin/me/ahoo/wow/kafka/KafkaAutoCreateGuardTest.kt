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
import io.mockk.coVerify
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
import me.ahoo.wow.spi.transport.TransportRefusedException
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
import org.apache.kafka.common.errors.InvalidTopicException
import org.apache.kafka.common.errors.LeaderNotAvailableException
import org.apache.kafka.common.errors.TopicAuthorizationException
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
    fun `partitionCount returns the count of an existing topic and null for a missing one`(): Unit = runBlocking {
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
        topicAdmin.partitionCount("wow.shop.commands").assert().isEqualTo(1)
        topicAdmin.partitionCount("wow.missing.commands").assert().isNull()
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
                every { nodes() } returns mockk {
                    every { get() } throws nullClusterExec
                    every { get(any(), any()) } throws nullClusterExec
                }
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
                every { all() } returns mockk {
                    every { get() } throws nullConfigsExec
                    every { get(any(), any()) } throws nullConfigsExec
                }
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
    fun `transport warnings combine durability and broker auto-create checks and open wires admin counts to producer`():
        Unit = runBlocking {
        val admin = mockk<KafkaTopicAdmin>(relaxed = true) {
            coEvery { partitionCount("wow.shop.commands") } returns 1
            coEvery { partitionCount("wow.missing.commands") } returns null
            coEvery { durabilityPerTopic(setOf("wow.shop.commands"), any()) } returns
                PartialDurability(mapOf("wow.shop.commands" to TopicDurability(1, 1)))
            coEvery { autoCreateTopicsEnabled() } returns true
        }
        var countOf: (suspend (String) -> Int?)? = null
        val transport = provider.open(
            config = config("bootstrap-servers" to "localhost:9092", "topics.allow-single-replica" to "true"),
            producerOf = { _, partitionCount ->
                countOf = partitionCount
                mockk(relaxed = true)
            },
            adminOf = { _, _, _ -> admin },
            sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
        )
        val count = checkNotNull(countOf)
        count("wow.shop.commands").assert().isEqualTo(1)
        count("wow.missing.commands").assert().isNull()

        val warnings = transport.warnings(setOf("wow.shop.commands"), emptySet(), emptySet())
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
            strict.warnings(setOf("wow.shop.commands"), emptySet(), emptySet())
        }.key.assert().isEqualTo("wow.kafka.topics.allow-single-replica")
        strict.close()
    }

    @Test
    fun `receipts and published topics below two replicas warn without refusing startup while command topics refuse (#10639)`():
        Unit = runBlocking {
        val receipts = "wow.shop.receipts"
        val state = "wow.shop.order.state"
        val commands = "wow.shop.commands"
        val admin = mockk<KafkaTopicAdmin>(relaxed = true) {
            coEvery { durabilityPerTopic(setOf(commands), any()) } returns
                PartialDurability(mapOf(commands to TopicDurability(3, 2)))
            coEvery { durabilityPerTopic(setOf(receipts, state), any()) } returns PartialDurability(
                mapOf(
                    receipts to TopicDurability(1, 1),
                    state to TopicDurability(2, 1),
                ),
            )
            coEvery { autoCreateTopicsEnabled() } returns false
        }
        val transport = provider.open(
            config = config("bootstrap-servers" to "localhost:9092"),
            producerOf = { _, _ -> mockk(relaxed = true) },
            adminOf = { _, _, _ -> admin },
            sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
        )
        val warnings = transport.warnings(setOf(commands), setOf(receipts), setOf(state))
        warnings.size.assert().isEqualTo(2)
        warnings[0].assert()
            .contains(receipts, "replication factor 1", "min.insync.replicas 1", "lost with one broker")
        warnings[1].assert()
            .contains(state, "replication factor 2", "min.insync.replicas 1", "lost with one broker")
        transport.close()

        // A non-durable command topic beside non-durable receipts and published topics still refuses startup.
        val mixedAdmin = mockk<KafkaTopicAdmin>(relaxed = true) {
            coEvery { durabilityPerTopic(setOf(commands), any()) } returns
                PartialDurability(mapOf(commands to TopicDurability(1, 1)))
            coEvery { durabilityPerTopic(setOf(receipts, state), any()) } returns PartialDurability(
                mapOf(
                    receipts to TopicDurability(1, 1),
                    state to TopicDurability(1, 1),
                ),
            )
            coEvery { autoCreateTopicsEnabled() } returns false
        }
        val strict = provider.open(
            config = config("bootstrap-servers" to "localhost:9092"),
            producerOf = { _, _ -> mockk(relaxed = true) },
            adminOf = { _, _, _ -> mixedAdmin },
            sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
        )
        assertThrows<me.ahoo.wow.spi.config.WowConfigurationException> {
            strict.warnings(setOf(commands), setOf(receipts), setOf(state))
        }.also { refused ->
            refused.key.assert().isEqualTo("wow.kafka.topics.allow-single-replica")
            refused.message.assert().contains(commands)
        }
        strict.close()
    }

    @Test
    fun `development suppresses owned topic warnings and overlap treats a topic as command topic (#10639)`(): Unit =
        runBlocking {
            val commands = "wow.shop.commands"
            val receipts = "wow.shop.receipts"
            val state = "wow.shop.order.state"
            // In development, receipts and published topics produce no warning and are not queried.
            val devAdmin = mockk<KafkaTopicAdmin>(relaxed = true)
            val devTransport = provider.open(
                config = config("bootstrap-servers" to "localhost:9092", development = true),
                producerOf = { _, _ -> mockk(relaxed = true) },
                adminOf = { _, _, _ -> devAdmin },
                sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
            )
            devTransport.warnings(setOf(commands), setOf(receipts), setOf(state)).assert().isEmpty()
            coVerify(exactly = 0) { devAdmin.durabilityPerTopic(any(), any()) }
            devTransport.close()

            // A topic present in both commandTopics and publishedTopics is checked only as a command topic.
            val overlapAdmin = mockk<KafkaTopicAdmin>(relaxed = true) {
                coEvery { durabilityPerTopic(setOf(commands), any()) } returns
                    PartialDurability(mapOf(commands to TopicDurability(1, 1)))
                coEvery { autoCreateTopicsEnabled() } returns false
            }
            val overlap = provider.open(
                config = config("bootstrap-servers" to "localhost:9092", "topics.allow-single-replica" to "true"),
                producerOf = { _, _ -> mockk(relaxed = true) },
                adminOf = { _, _, _ -> overlapAdmin },
                sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
            )
            overlap.warnings(setOf(commands), emptySet(), setOf(commands)).single().assert().contains("Command topic")
            coVerify(exactly = 1) { overlapAdmin.durabilityPerTopic(setOf(commands), any()) }
            coVerify(exactly = 1) { overlapAdmin.durabilityPerTopic(any(), any()) }
            overlap.close()
        }

    @Test
    fun `missing DESCRIBE_CONFIGS on receipts topic does not skip command topic durability check (#10639)`(): Unit =
        runBlocking {
            val commands = "wow.shop.commands"
            val receipts = "wow.shop.receipts"
            val admin = mockk<KafkaTopicAdmin>(relaxed = true) {
                coEvery { durabilityPerTopic(setOf(commands), any()) } returns
                    PartialDurability(mapOf(commands to TopicDurability(1, 1)))
                coEvery { durabilityPerTopic(setOf(receipts), any()) } throws
                    KafkaFailures.translate(TopicAuthorizationException("Topic authorization failed."))
                coEvery { autoCreateTopicsEnabled() } returns false
            }
            val logger = LoggerFactory.getLogger(KafkaTransportProvider::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                // With strict enforcement, command topic still refuses even when receipts topic lacks DESCRIBE_CONFIGS.
                val strict = provider.open(
                    config = config("bootstrap-servers" to "localhost:9092"),
                    producerOf = { _, _ -> mockk(relaxed = true) },
                    adminOf = { _, _, _ -> admin },
                    sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
                )
                assertThrows<me.ahoo.wow.spi.config.WowConfigurationException> {
                    strict.warnings(setOf(commands), setOf(receipts), emptySet())
                }.message.assert().contains(commands)
                strict.close()

                // With allow-single-replica, command topic warns AND receipts auth refusal logs WARN naming it.
                val lenient = provider.open(
                    config = config("bootstrap-servers" to "localhost:9092", "topics.allow-single-replica" to "true"),
                    producerOf = { _, _ -> mockk(relaxed = true) },
                    adminOf = { _, _, _ -> admin },
                    sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
                )
                val warnings = lenient.warnings(setOf(commands), setOf(receipts), emptySet())
                warnings.single().assert().contains(commands)
                lenient.close()
            } finally {
                logger.detachAppender(appender)
            }
            val logged = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            logged.any { "DESCRIBE_CONFIGS" in it && receipts in it }.assert().isTrue()
        }

    @Test
    fun `partial DESCRIBE_CONFIGS refusal in receipts and published group still warns on readable topics (#10639)`():
        Unit = runBlocking {
        val receipts = "wow.shop.receipts"
        val state = "wow.shop.order.state"
        val missing = "wow.shop.missing.state"
        val node = Node(0, "localhost", 9092)
        val oneReplica = TopicPartitionInfo(0, node, listOf(node), listOf(node))
        val deniedFuture = KafkaFutureImpl<Config>().apply {
            completeExceptionally(TopicAuthorizationException("Missing DESCRIBE_CONFIGS"))
        }
        val missingFuture = KafkaFutureImpl<TopicDescription>().apply {
            completeExceptionally(UnknownTopicOrPartitionException("missing"))
        }
        val rawAdmin = mockk<Admin>(relaxed = true) {
            every { describeTopics(setOf(receipts, state, missing)) } returns mockk<DescribeTopicsResult> {
                every { topicNameValues() } returns mapOf(
                    receipts to KafkaFuture.completedFuture(TopicDescription(receipts, false, listOf(oneReplica))),
                    state to KafkaFuture.completedFuture(TopicDescription(state, false, listOf(oneReplica))),
                    missing to missingFuture,
                )
            }
            every { describeConfigs(any()) } returns mockk<DescribeConfigsResult> {
                every { values() } returns mapOf(
                    ConfigResource(ConfigResource.Type.TOPIC, receipts) to deniedFuture,
                    ConfigResource(ConfigResource.Type.TOPIC, state) to KafkaFuture.completedFuture(
                        Config(listOf(ConfigEntry(KafkaTopicAdmin.MIN_INSYNC_REPLICAS, "1"))),
                    ),
                )
            }
            every { describeCluster() } returns mockk {
                every { nodes() } returns KafkaFuture.completedFuture(emptyList())
            }
        }
        val topicAdmin = KafkaTopicAdmin(rawAdmin, dispatcher = Dispatchers.Unconfined)
        topicAdmin.durabilityPerTopic(emptySet(), KafkaDurability.CHECK_TIMEOUT).durability.assert().isEmpty()

        val logger = LoggerFactory.getLogger(KafkaTransportProvider::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val transport = provider.open(
            config = config("bootstrap-servers" to "localhost:9092"),
            producerOf = { _, _ -> mockk(relaxed = true) },
            adminOf = { _, _, _ -> topicAdmin },
            sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
        )
        try {
            val warnings = transport.warnings(emptySet(), setOf(receipts), setOf(state, missing))
            warnings.single().assert().contains(state, "replication factor 1", "min.insync.replicas 1")
        } finally {
            logger.detachAppender(appender)
            transport.close()
        }
        val logged = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        logged.single().assert().contains("DESCRIBE_CONFIGS", receipts).doesNotContain(state)
    }

    @Test
    fun `durabilityPerTopic handles describeTopics auth failure and vanished topic configs`(): Unit = runBlocking {
        val deniedTopic = "wow.shop.denied.receipts"
        val vanishedTopic = "wow.shop.vanished.state"
        val node = Node(0, "localhost", 9092)
        val oneReplica = TopicPartitionInfo(0, node, listOf(node), listOf(node))
        val rawAdmin = mockk<Admin>(relaxed = true) {
            every { describeTopics(setOf(deniedTopic, vanishedTopic)) } returns mockk {
                every { topicNameValues() } returns mapOf(
                    deniedTopic to KafkaFutureImpl<TopicDescription>().apply {
                        completeExceptionally(TopicAuthorizationException("denied"))
                    },
                    vanishedTopic to KafkaFuture.completedFuture(
                        TopicDescription(vanishedTopic, false, listOf(oneReplica)),
                    ),
                )
            }
            every { describeConfigs(any()) } returns mockk {
                every { values() } returns mapOf(
                    ConfigResource(ConfigResource.Type.TOPIC, vanishedTopic) to KafkaFutureImpl<Config>().apply {
                        completeExceptionally(UnknownTopicOrPartitionException("vanished"))
                    },
                )
            }
        }
        val partial = KafkaTopicAdmin(rawAdmin, dispatcher = Dispatchers.Unconfined)
            .durabilityPerTopic(setOf(deniedTopic, vanishedTopic), KafkaDurability.CHECK_TIMEOUT)
        partial.durability.assert().isEmpty()
        partial.failures.keys.assert().containsExactly(deniedTopic)
        partial.failures.getValue(deniedTopic).assert().isInstanceOf(TransportUnavailableException::class.java)
    }

    @Test
    fun `durabilityPerTopic isolates non-auth failures from describeTopics and describeConfigs but passes fatal errors`():
        Unit = runBlocking {
        val undescribed = "wow.shop.err"
        val unconfigured = "wow.shop.cfg"
        val readable = "wow.shop.ok"
        val node = Node(0, "localhost", 9092)
        val oneReplica = TopicPartitionInfo(0, node, listOf(node), listOf(node))

        fun description(topic: String): KafkaFuture<TopicDescription> =
            KafkaFuture.completedFuture(TopicDescription(topic, false, listOf(oneReplica)))

        fun adminFailing(ofTopics: Throwable, ofConfigs: Throwable): KafkaTopicAdmin {
            val rawAdmin = mockk<Admin>(relaxed = true) {
                every { describeTopics(setOf(undescribed, unconfigured, readable)) } returns mockk {
                    every { topicNameValues() } returns mapOf(
                        undescribed to KafkaFutureImpl<TopicDescription>().apply { completeExceptionally(ofTopics) },
                        unconfigured to description(unconfigured),
                        readable to description(readable),
                    )
                }
                every { describeConfigs(any()) } returns mockk {
                    every { values() } returns mapOf(
                        ConfigResource(ConfigResource.Type.TOPIC, unconfigured) to
                            KafkaFutureImpl<Config>().apply { completeExceptionally(ofConfigs) },
                        ConfigResource(ConfigResource.Type.TOPIC, readable) to
                            KafkaFuture.completedFuture(Config(emptyList())),
                    )
                }
            }
            return KafkaTopicAdmin(rawAdmin, dispatcher = Dispatchers.Unconfined)
        }

        suspend fun durabilityOf(ofTopics: Throwable, ofConfigs: Throwable): PartialDurability =
            adminFailing(ofTopics, ofConfigs)
                .durabilityPerTopic(setOf(undescribed, unconfigured, readable), KafkaDurability.CHECK_TIMEOUT)

        val boom = IllegalStateException("boom")
        val configBoom = IllegalStateException("cfg boom")
        val untranslated = durabilityOf(boom, configBoom)
        untranslated.durability.assert().isEqualTo(mapOf(readable to TopicDurability(1, 1)))
        untranslated.failures.assert().isEqualTo(mapOf(undescribed to boom, unconfigured to configBoom))

        val noLeader = LeaderNotAvailableException("no leader")
        val invalid = InvalidTopicException("invalid")
        val translated = durabilityOf(noLeader, invalid)
        translated.durability.assert().isEqualTo(mapOf(readable to TopicDurability(1, 1)))
        translated.failures.keys.assert().containsExactlyInAnyOrder(undescribed, unconfigured)
        translated.failures.getValue(undescribed).assert()
            .isInstanceOf(TransportUnavailableException::class.java).hasCause(noLeader)
        translated.failures.getValue(unconfigured).assert()
            .isInstanceOf(TransportRefusedException::class.java).hasCause(invalid)

        assertThrows<OutOfMemoryError> { durabilityOf(OutOfMemoryError("topics"), boom) }
            .message.assert().isEqualTo("topics")
        assertThrows<OutOfMemoryError> { durabilityOf(boom, OutOfMemoryError("configs")) }
            .message.assert().isEqualTo("configs")
    }

    @Test
    fun `transport warnings run durability and broker auto-create checks concurrently`(): Unit = runBlocking {
        val durabilityStarted = CompletableDeferred<Unit>()
        val otherDurabilityStarted = CompletableDeferred<Unit>()
        val autoCreateStarted = CompletableDeferred<Unit>()
        val admin = mockk<KafkaTopicAdmin>(relaxed = true) {
            coEvery { durabilityPerTopic(setOf("wow.shop.commands"), any()) } coAnswers {
                durabilityStarted.complete(Unit)
                otherDurabilityStarted.await()
                autoCreateStarted.await()
                PartialDurability(mapOf("wow.shop.commands" to TopicDurability(1, 1)))
            }
            coEvery { durabilityPerTopic(setOf("wow.shop.receipts", "wow.shop.order.state"), any()) } coAnswers {
                otherDurabilityStarted.complete(Unit)
                durabilityStarted.await()
                autoCreateStarted.await()
                PartialDurability(mapOf("wow.shop.receipts" to TopicDurability(1, 1)))
            }
            coEvery { autoCreateTopicsEnabled() } coAnswers {
                autoCreateStarted.complete(Unit)
                durabilityStarted.await()
                otherDurabilityStarted.await()
                true
            }
        }
        val transport = provider.open(
            config = config("bootstrap-servers" to "localhost:9092", "topics.allow-single-replica" to "true"),
            producerOf = { _, _ -> mockk(relaxed = true) },
            adminOf = { _, _, _ -> admin },
            sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
        )
        // Only finishes if all three checks run concurrently; sequential execution would deadlock until timeout.
        val warnings = withTimeout(5.seconds) {
            transport.warnings(
                setOf("wow.shop.commands"),
                setOf("wow.shop.receipts"),
                setOf("wow.shop.order.state"),
            )
        }
        warnings.size.assert().isEqualTo(3)
        transport.close()
    }
}
