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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.TopicTransport
import me.ahoo.wow.spi.transport.TransportConfig
import me.ahoo.wow.spi.transport.TransportRefusedException
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.Config
import org.apache.kafka.clients.admin.ConfigEntry
import org.apache.kafka.clients.admin.DescribeConfigsResult
import org.apache.kafka.clients.admin.DescribeTopicsResult
import org.apache.kafka.clients.admin.TopicDescription
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.Node
import org.apache.kafka.common.TopicPartitionInfo
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.config.TopicConfig
import org.apache.kafka.common.errors.InvalidTopicException
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.apache.kafka.common.internals.KafkaFutureImpl
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies per-topic durability isolation: one unreadable topic (authorization or non-authorization failure, or no
 * answer at all, in either `describeTopics` or `describeConfigs`, in any iteration order) never hides durability or
 * compaction checks on any other readable command or advisory topic.
 */
class KafkaTopicDurabilityIsolationTest {
    private val provider = KafkaTransportProvider()
    private val nodes = listOf(
        Node(0, "broker-0", 9092),
        Node(1, "broker-1", 9092),
        Node(2, "broker-2", 9092),
    )

    private enum class FailureStage {
        DESCRIBE_TOPICS,
        DESCRIBE_CONFIGS,
    }

    private data class FailureCase(
        val label: String,
        val stage: FailureStage,
        val cause: Throwable,
        val expectedObservedType: Class<out Throwable>,
        val isAuth: Boolean,
        val unreadableFirst: Boolean,
    )

    private fun topicDescription(topic: String, replicas: Int): TopicDescription = TopicDescription(
        topic,
        false,
        listOf(TopicPartitionInfo(0, nodes[0], nodes.take(replicas), nodes.take(replicas))),
    )

    private fun <T> failedFuture(cause: Throwable): KafkaFuture<T> = KafkaFutureImpl<T>().apply {
        completeExceptionally(cause)
    }

    private fun mockAdmin(
        readableTopic: String,
        readableReplicas: Int,
        readableConfig: Config,
        unreadableTopic: String,
        stage: FailureStage,
        failure: Throwable,
        unreadableFirst: Boolean,
    ): Admin {
        val ordered = if (unreadableFirst) {
            listOf(unreadableTopic, readableTopic)
        } else {
            listOf(readableTopic, unreadableTopic)
        }
        val topicFutures = LinkedHashMap<String, KafkaFuture<TopicDescription>>()
        for (topic in ordered) {
            topicFutures[topic] = if (topic == unreadableTopic && stage == FailureStage.DESCRIBE_TOPICS) {
                failedFuture(failure)
            } else {
                KafkaFuture.completedFuture(
                    topicDescription(topic, if (topic == readableTopic) readableReplicas else 3),
                )
            }
        }
        val configFutures = LinkedHashMap<ConfigResource, KafkaFuture<Config>>()
        for (topic in ordered) {
            if (topic == unreadableTopic && stage == FailureStage.DESCRIBE_TOPICS) {
                continue
            }
            val resource = ConfigResource(ConfigResource.Type.TOPIC, topic)
            configFutures[resource] = if (topic == unreadableTopic) {
                failedFuture(failure)
            } else {
                KafkaFuture.completedFuture(readableConfig)
            }
        }
        return adminOf(topicFutures, configFutures)
    }

    private fun adminOf(
        topicFutures: Map<String, KafkaFuture<TopicDescription>>,
        configFutures: Map<ConfigResource, KafkaFuture<Config>>,
    ): Admin {
        val allConfigsFuture: KafkaFuture<Map<ConfigResource, Config>> =
            KafkaFuture.allOf(*configFutures.values.toTypedArray()).thenApply {
                configFutures.mapValues { (_, f) -> f.get() }
            }
        return mockk(relaxed = true) {
            every { describeTopics(any<Collection<String>>()) } returns mockk<DescribeTopicsResult> {
                every { topicNameValues() } returns topicFutures
            }
            every { describeConfigs(any<Collection<ConfigResource>>()) } returns mockk<DescribeConfigsResult> {
                every { values() } returns configFutures
                every { all() } returns allConfigsFuture
            }
            every { describeCluster() } returns mockk {
                every { nodes() } returns KafkaFuture.completedFuture(emptyList())
            }
            every { describeFeatures() } returns mockk {
                every { featureMetadata() } returns failedFuture(UnsupportedOperationException("unused"))
            }
        }
    }

    /** A future that fails with [failure] as it is, a cancellation as its cause too, which Kafka's own unwraps. */
    private fun <T> wrappingFuture(failure: ExecutionException): KafkaFuture<T> = object : KafkaFutureImpl<T>() {
        override fun get(): T = throw failure

        override fun get(timeout: Long, unit: TimeUnit): T = get()
    }

    private fun topicResource(topic: String) = ConfigResource(ConfigResource.Type.TOPIC, topic)

    /** An admin that answers for [topics] in their order, each compacted, but never for those [hung] in [stage]. */
    private fun hungAdmin(topics: List<String>, hung: Set<String>, stage: FailureStage): KafkaTopicAdmin {
        val undescribed = if (stage == FailureStage.DESCRIBE_TOPICS) hung else emptySet()
        val topicFutures = LinkedHashMap<String, KafkaFuture<TopicDescription>>()
        val configFutures = LinkedHashMap<ConfigResource, KafkaFuture<Config>>()
        for (topic in topics) {
            topicFutures[topic] = if (topic in undescribed) {
                KafkaFutureImpl()
            } else {
                KafkaFuture.completedFuture(topicDescription(topic, 3))
            }
        }
        for (topic in topics - undescribed) {
            configFutures[topicResource(topic)] = if (topic in hung) {
                KafkaFutureImpl()
            } else {
                KafkaFuture.completedFuture(
                    Config(listOf(ConfigEntry(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_COMPACT))),
                )
            }
        }
        return KafkaTopicAdmin(adminOf(topicFutures, configFutures), dispatcher = Dispatchers.Unconfined)
    }

    /**
     * An admin of [MIXED]: topics Kafka refuses and topics that fail otherwise, in both stages, around a compacted and
     * a durable one that can be read.
     */
    private fun mixedAdmin(): Admin {
        fun described(topic: String) = topic to KafkaFuture.completedFuture(topicDescription(topic, 3))
        fun configured(topic: String, policy: String) = topicResource(topic) to KafkaFuture.completedFuture(
            Config(
                listOf(
                    ConfigEntry(KafkaTopicAdmin.MIN_INSYNC_REPLICAS, "2"),
                    ConfigEntry(TopicConfig.CLEANUP_POLICY_CONFIG, policy),
                ),
            ),
        )
        return adminOf(
            topicFutures = linkedMapOf(
                DENIED_TOPIC to failedFuture(TopicAuthorizationException(CANARY)),
                INVALID_TOPIC to failedFuture(InvalidTopicException("invalid")),
                described(SLOW_CONFIG),
                described(DENIED_CONFIG),
                described(COMPACTED),
                described(BROKEN_CONFIG),
                described(DURABLE),
            ),
            configFutures = linkedMapOf(
                topicResource(SLOW_CONFIG) to failedFuture(TimeoutException("slow")),
                topicResource(DENIED_CONFIG) to failedFuture(TopicAuthorizationException(CANARY)),
                configured(COMPACTED, TopicConfig.CLEANUP_POLICY_COMPACT),
                topicResource(BROKEN_CONFIG) to failedFuture(IllegalStateException("broken")),
                configured(DURABLE, TopicConfig.CLEANUP_POLICY_DELETE),
            ),
        )
    }

    private class Recorded(val seen: List<NodeStepFailed>, logs: List<ILoggingEvent>) {
        private val logs = logs.filter { it.formattedMessage.startsWith("The durability of") }

        fun logged(level: Level): List<ILoggingEvent> = logs.filter { it.level == level }
    }

    /** What the transport over [admin] tells its observer and logs of the topics' durability while [call] runs. */
    private fun record(
        admin: Admin,
        vararg options: Pair<String, String>,
        call: suspend (TopicTransport) -> Unit,
    ): Recorded = recordObserved { observer ->
        val transport = provider.open(
            config = TransportConfig.of(
                name = KafkaTransportProvider.TYPE,
                type = KafkaTransportProvider.TYPE,
                options = mapOf("bootstrap-servers" to "localhost:9092", *options),
                development = false,
                observer = observer,
            ),
            producerOf = { _, _ -> mockk(relaxed = true) },
            adminOf = { _, _, _ -> KafkaTopicAdmin(admin, dispatcher = Dispatchers.Unconfined) },
            sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
        )
        try {
            call(transport)
        } finally {
            transport.close()
        }
    }

    /** What [call] tells the observer it is given, and logs, of the topics' durability. */
    private fun recordObserved(call: suspend (Observer) -> Unit): Recorded {
        val seen = mutableListOf<NodeStepFailed>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is NodeStepFailed && event.step == NodeStepFailed.Step.TOPIC_DURABILITY) {
                    seen += event
                }
            }
        }
        val logger = LoggerFactory.getLogger(KafkaTransportProvider::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            runBlocking { call(observer) }
        } finally {
            logger.detachAppender(appender)
        }
        return Recorded(seen, appender.list)
    }

    private fun durability(observer: Observer) = KafkaDurability(
        replicationFactor = null,
        minInsyncReplicas = null,
        dev = false,
        observer = observer,
    )

    /** [topics], and none else, are reported as unavailable, each by itself, and named in the one warning logged. */
    private fun assertNotVerified(recorded: Recorded, topics: List<String>, label: String) {
        recorded.seen.assert().describedAs(label).isEqualTo(
            topics.map {
                NodeStepFailed(
                    NodeStepFailed.Step.TOPIC_DURABILITY,
                    it,
                    TransportUnavailableException::class.java.name,
                )
            },
        )
        recorded.logged(Level.WARN).map { it.formattedMessage }.assert().describedAs(label).containsExactly(
            "The durability of ${topics.joinToString()} could not be read; durability was not verified.",
        )
    }

    /** Neither the message of [event] nor any throwable it logs says what Kafka refused with. */
    private fun assertRedacted(event: ILoggingEvent) {
        event.formattedMessage.assert().doesNotContain(CANARY)
        event.throwableProxy.message.assert().contains(TransportUnavailableException::class.java.name)
        generateSequence(event.throwableProxy) { it.cause }.forEach { logged ->
            logged.message.assert().doesNotContain(CANARY)
        }
    }

    /** [Recorded.seen] of [MIXED]: each topic that cannot be read, by name, with the class of its own failure. */
    private fun assertMixedSeen(recorded: Recorded) {
        recorded.seen.map { it.target to it.error }.assert().containsExactly(
            BROKEN_CONFIG to IllegalStateException::class.java.name,
            DENIED_CONFIG to TransportUnavailableException::class.java.name,
            SLOW_CONFIG to TransportUnavailableException::class.java.name,
            INVALID_TOPIC to TransportRefusedException::class.java.name,
            DENIED_TOPIC to TransportUnavailableException::class.java.name,
        )
    }

    @Test
    fun `mixed auth and non-auth unreadable topics log apart and report their own failure beside readable topics`() {
        val commands = record(mixedAdmin()) { transport ->
            assertThrows<WowConfigurationException> {
                transport.warnings(commandTopics = MIXED, receiptsTopics = emptySet(), publishedTopics = emptySet())
            }.also { refused ->
                refused.key.assert().isEqualTo(TopicConfig.CLEANUP_POLICY_CONFIG)
                refused.message.assert().contains(COMPACTED).doesNotContain(DURABLE)
            }
        }
        val advisory = record(mixedAdmin()) { transport ->
            transport.warnings(commandTopics = emptySet(), receiptsTopics = emptySet(), publishedTopics = MIXED)
                .single().assert().contains(COMPACTED, "log compaction")
        }
        val runs = listOf(commands to "command topics", advisory to "receipts and published state topics")
        for ((recorded, granted) in runs) {
            assertMixedSeen(recorded)
            recorded.logged(Level.INFO).assert().isEmpty()
            val warnings = recorded.logged(Level.WARN)
            warnings.assert().hasSize(2)
            val (denied, otherFailed) = warnings
            denied.formattedMessage.assert()
                .startsWith("The durability of $DENIED_CONFIG, $DENIED_TOPIC could not be read because Kafka refused")
                .contains("grant DESCRIBE_CONFIGS on the service's $granted")
            assertRedacted(denied)
            otherFailed.formattedMessage.assert().isEqualTo(
                "The durability of $BROKEN_CONFIG, $SLOW_CONFIG, $INVALID_TOPIC could not be read; " +
                    "durability was not verified.",
            )
            otherFailed.throwableProxy.message.assert().isEqualTo(IllegalStateException::class.java.name)
        }
    }

    @Test
    fun `allow-single-replica logs non-auth failures at INFO while auth failures warn and compaction still refuses`() {
        val recorded = record(mixedAdmin(), "topics.allow-single-replica" to "true") { transport ->
            assertThrows<WowConfigurationException> {
                transport.warnings(commandTopics = MIXED, receiptsTopics = emptySet(), publishedTopics = emptySet())
            }.also { refused ->
                refused.key.assert().isEqualTo(TopicConfig.CLEANUP_POLICY_CONFIG)
                refused.message.assert().contains(COMPACTED)
            }
        }
        assertMixedSeen(recorded)
        recorded.logged(Level.WARN).single().formattedMessage.assert()
            .contains("$DENIED_CONFIG, $DENIED_TOPIC", "DESCRIBE_CONFIGS")
            .doesNotContain(BROKEN_CONFIG, SLOW_CONFIG, INVALID_TOPIC)
        recorded.logged(Level.INFO).single().formattedMessage.assert()
            .isEqualTo("The durability of $BROKEN_CONFIG, $SLOW_CONFIG, $INVALID_TOPIC could not be read.")
    }

    @Test
    fun `a topic whose future never completes does not hide a compacted command topic in either stage or order`() {
        for (stage in FailureStage.entries) {
            for (topics in listOf(listOf(COMPACTED, HUNG), listOf(HUNG, COMPACTED))) {
                val label = "$stage/$topics"
                val admin = hungAdmin(topics, setOf(HUNG), stage)
                val recorded = recordObserved { observer ->
                    val refused = assertThrows<WowConfigurationException>(label) {
                        durability(observer).checkCommands(topics.toSet(), SHORT, admin::durabilityPerTopic)
                    }
                    refused.key.assert().describedAs(label).isEqualTo(TopicConfig.CLEANUP_POLICY_CONFIG)
                    refused.message.assert().describedAs(label).contains(COMPACTED).doesNotContain(HUNG)
                }
                assertNotVerified(recorded, listOf(HUNG), label)
            }
        }
    }

    @Test
    fun `command topics whose futures never complete are each reported and let the start go on`() {
        val topics = listOf(COMPACTED, HUNG)
        for (stage in FailureStage.entries) {
            val admin = hungAdmin(topics, topics.toSet(), stage)
            val recorded = recordObserved { observer ->
                durability(observer).checkCommands(topics.toSet(), SHORT, admin::durabilityPerTopic)
                    .assert().describedAs(stage.name).isEmpty()
            }
            assertNotVerified(recorded, topics, stage.name)
        }
    }

    @Test
    fun `an error or a cancellation in either stage ends durabilityPerTopic instead of counting as a topic's failure`() {
        val cases: List<Pair<ExecutionException, Class<out Throwable>>> = listOf(
            ExecutionException(OutOfMemoryError("oom")) to OutOfMemoryError::class.java,
            ExecutionException(IOException("boom", OutOfMemoryError("oom"))) to OutOfMemoryError::class.java,
            // Beside a cause that alone only says the broker does not know the topic.
            ExecutionException(UnknownTopicOrPartitionException("missing")).apply {
                addSuppressed(OutOfMemoryError("oom"))
            } to OutOfMemoryError::class.java,
            ExecutionException(AssertionError("broken")) to AssertionError::class.java,
            ExecutionException(CancellationException("closed")) to CancellationException::class.java,
            // What an interrupted read is to its caller.
            ExecutionException(InterruptedException("interrupted")) to CancellationException::class.java,
        )
        val described = KafkaFuture.completedFuture(topicDescription(DURABLE, 3))
        for ((failure, expected) in cases) {
            val undescribed = adminOf(mapOf(DURABLE to wrappingFuture(failure)), emptyMap())
            val unconfigured = adminOf(
                mapOf(DURABLE to described),
                mapOf(topicResource(DURABLE) to wrappingFuture(failure)),
            )
            for ((stage, admin) in listOf("describeTopics" to undescribed, "describeConfigs" to unconfigured)) {
                val topicAdmin = KafkaTopicAdmin(admin, dispatcher = Dispatchers.Unconfined)
                Assertions.assertThrows(expected, {
                    runBlocking { topicAdmin.durabilityPerTopic(setOf(DURABLE), 1.minutes) }
                }, "$stage: $failure")
            }
        }
    }

    @Test
    fun `a request that fails as a whole still fails durabilityPerTopic`() {
        val topics = setOf(DURABLE)
        val undescribed = mockk<Admin> {
            every { describeTopics(topics) } throws IllegalStateException("topics")
        }
        val unconfigured = mockk<Admin> {
            every { describeTopics(topics) } returns mockk {
                every { topicNameValues() } returns
                    mapOf(DURABLE to KafkaFuture.completedFuture(topicDescription(DURABLE, 3)))
            }
            every { describeConfigs(any()) } throws IllegalStateException("configs")
        }
        for ((admin, message) in listOf(undescribed to "topics", unconfigured to "configs")) {
            val topicAdmin = KafkaTopicAdmin(admin, dispatcher = Dispatchers.Unconfined)
            assertThrows<IllegalStateException> {
                runBlocking { topicAdmin.durabilityPerTopic(topics, KafkaDurability.CHECK_TIMEOUT) }
            }.message.assert().isEqualTo(message)
        }
    }

    private fun compactedFailureCases(): List<FailureCase> = buildList {
        for (stage in FailureStage.entries) {
            for (unreadableFirst in listOf(false, true)) {
                add(
                    FailureCase(
                        label = "$stage/auth/unreadableFirst=$unreadableFirst",
                        stage = stage,
                        cause = TopicAuthorizationException("secret-acl-denied"),
                        expectedObservedType = TransportUnavailableException::class.java,
                        isAuth = true,
                        unreadableFirst = unreadableFirst,
                    ),
                )
                add(
                    FailureCase(
                        label = "$stage/timeout/unreadableFirst=$unreadableFirst",
                        stage = stage,
                        cause = TimeoutException("broker-timeout"),
                        expectedObservedType = TransportUnavailableException::class.java,
                        isAuth = false,
                        unreadableFirst = unreadableFirst,
                    ),
                )
                add(
                    FailureCase(
                        label = "$stage/invalid-topic/unreadableFirst=$unreadableFirst",
                        stage = stage,
                        cause = InvalidTopicException("invalid-topic"),
                        expectedObservedType = TransportRefusedException::class.java,
                        isAuth = false,
                        unreadableFirst = unreadableFirst,
                    ),
                )
            }
        }
    }

    private fun assertCompactedRefusedWithUnreadable(case: FailureCase) {
        val compactedTopic = "wow.alpha.commands"
        val unreadableTopic = "wow.beta.commands"
        val compactedConfig = Config(
            listOf(
                ConfigEntry(KafkaTopicAdmin.MIN_INSYNC_REPLICAS, "2"),
                ConfigEntry(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_COMPACT),
            ),
        )
        val rawAdmin = mockAdmin(
            readableTopic = compactedTopic,
            readableReplicas = 3,
            readableConfig = compactedConfig,
            unreadableTopic = unreadableTopic,
            stage = case.stage,
            failure = case.cause,
            unreadableFirst = case.unreadableFirst,
        )
        val topics = if (case.unreadableFirst) {
            linkedSetOf(unreadableTopic, compactedTopic)
        } else {
            linkedSetOf(compactedTopic, unreadableTopic)
        }
        val recorded = record(rawAdmin) { transport ->
            val refused = assertThrows<WowConfigurationException> {
                transport.warnings(commandTopics = topics, receiptsTopics = emptySet(), publishedTopics = emptySet())
            }
            refused.key.assert().describedAs(case.label).isEqualTo(TopicConfig.CLEANUP_POLICY_CONFIG)
            refused.message.assert().describedAs(case.label).contains(compactedTopic).contains("compact")
        }
        recorded.seen.assert().describedAs(case.label).containsExactly(
            NodeStepFailed(NodeStepFailed.Step.TOPIC_DURABILITY, unreadableTopic, case.expectedObservedType.name),
        )
        val warnLogs = recorded.logged(Level.WARN).map { it.formattedMessage }
        warnLogs.assert().describedAs(case.label).hasSize(1)
        warnLogs.single().assert().describedAs(case.label).contains(unreadableTopic).doesNotContain(compactedTopic)
        val expectedText = if (case.isAuth) "DESCRIBE_CONFIGS" else "durability was not verified"
        warnLogs.single().assert().describedAs(case.label).contains(expectedText)
    }

    @Test
    fun `compacted command topic refuses startup and names unreadable topic across auth and non-auth failures in both stages and orders`() {
        compactedFailureCases().forEach(::assertCompactedRefusedWithUnreadable)
    }

    @Test
    fun `single-replica command topic still refuses startup when sibling command topic fails with non-auth error`() {
        val singleReplicaTopic = "wow.shop.commands"
        val unreadableTopic = "wow.cart.commands"
        val singleReplicaConfig = Config(listOf(ConfigEntry(KafkaTopicAdmin.MIN_INSYNC_REPLICAS, "1")))
        val rawAdmin = mockAdmin(
            readableTopic = singleReplicaTopic,
            readableReplicas = 1,
            readableConfig = singleReplicaConfig,
            unreadableTopic = unreadableTopic,
            stage = FailureStage.DESCRIBE_CONFIGS,
            failure = TimeoutException("timed out"),
            unreadableFirst = true,
        )
        val recorded = record(rawAdmin) { transport ->
            val refused = assertThrows<WowConfigurationException> {
                transport.warnings(
                    commandTopics = linkedSetOf(unreadableTopic, singleReplicaTopic),
                    receiptsTopics = emptySet(),
                    publishedTopics = emptySet(),
                )
            }
            refused.key.assert().isEqualTo("wow.kafka.topics.allow-single-replica")
            refused.message.assert().contains(singleReplicaTopic)
        }
        recorded.seen.assert().containsExactly(
            NodeStepFailed(
                NodeStepFailed.Step.TOPIC_DURABILITY,
                unreadableTopic,
                TransportUnavailableException::class.java.name,
            ),
        )
        recorded.logged(Level.WARN).single().formattedMessage.assert()
            .contains(unreadableTopic)
            .doesNotContain(singleReplicaTopic)
    }

    @Test
    fun `advisory topic warnings still fire when sibling advisory topic fails with non-auth error`() {
        val compactedState = "wow.shop.order.state"
        val unreadableReceipts = "wow.shop.receipts"
        val compactedConfig = Config(
            listOf(
                ConfigEntry(KafkaTopicAdmin.MIN_INSYNC_REPLICAS, "2"),
                ConfigEntry(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_COMPACT),
            ),
        )
        val rawAdmin = mockAdmin(
            readableTopic = compactedState,
            readableReplicas = 3,
            readableConfig = compactedConfig,
            unreadableTopic = unreadableReceipts,
            stage = FailureStage.DESCRIBE_CONFIGS,
            failure = TimeoutException("timed out"),
            unreadableFirst = true,
        )
        val recorded = record(rawAdmin) { transport ->
            val warnings = transport.warnings(
                commandTopics = emptySet(),
                receiptsTopics = setOf(unreadableReceipts),
                publishedTopics = setOf(compactedState),
            )
            warnings.single().assert().contains(compactedState, "log compaction")
        }
        recorded.seen.assert().containsExactly(
            NodeStepFailed(
                NodeStepFailed.Step.TOPIC_DURABILITY,
                unreadableReceipts,
                TransportUnavailableException::class.java.name,
            ),
        )
        recorded.logged(Level.WARN).single().formattedMessage.assert()
            .contains(unreadableReceipts, "durability was not verified")
            .doesNotContain(compactedState)
    }

    private companion object {
        const val BROKEN_CONFIG = "wow.a.broken"
        const val DENIED_CONFIG = "wow.b.denied"
        const val SLOW_CONFIG = "wow.c.slow"
        const val COMPACTED = "wow.m.compacted"
        const val DURABLE = "wow.n.durable"
        const val INVALID_TOPIC = "wow.y.invalid"
        const val DENIED_TOPIC = "wow.z.denied"

        /** A topic whose futures never complete, last by its name. */
        const val HUNG = "wow.z.hung"

        /** What Kafka's refusals say, which no log line may repeat. */
        const val CANARY = "canary-secret-token"

        /** A check's timeout: short, yet long enough that the read's own deadline keeps its whole margin inside it. */
        val SHORT = 500.milliseconds

        /** The topics of the mixed admin, out of their names' order. */
        val MIXED = linkedSetOf(
            DENIED_TOPIC,
            INVALID_TOPIC,
            SLOW_CONFIG,
            DENIED_CONFIG,
            COMPACTED,
            BROKEN_CONFIG,
            DURABLE,
        )
    }
}
