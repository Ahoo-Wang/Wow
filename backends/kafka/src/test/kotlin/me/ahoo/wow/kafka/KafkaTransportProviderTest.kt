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
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.TransportConfig
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.config.ConfigException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.function.ThrowingSupplier
import org.slf4j.LoggerFactory
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The Kafka transport provider's settings (finding R5.B-5) and decision D143's durability check (review A3-15). */
class KafkaTransportProviderTest {
    private val provider = KafkaTransportProvider()

    private fun config(vararg options: Pair<String, String>, development: Boolean = false) =
        TransportConfig.of("kafka", "kafka", options.toMap(), development = development)

    @Test
    fun `the transport is available once its brokers are set, and reads its clients' settings`() {
        provider.type.assert().isEqualTo("kafka")
        provider.available(config()).assert().isFalse()
        provider.available(config("bootstrap-servers" to " ")).assert().isFalse()
        val config = config(
            "bootstrap-servers" to "b:9092",
            "properties.client.id" to "bank",
            "poll-timeout" to "50ms",
            "topics.partition-refresh-interval" to "5000",
        )
        provider.available(config).assert().isTrue()
        val options = KafkaTransportProvider.options(config)
        options.bootstrapServers.assert().isEqualTo("b:9092")
        options.properties.assert().isEqualTo(mapOf("client.id" to "bank"))
        options.pollTimeout.assert().isEqualTo(50.milliseconds)
        options.metadataMaxAge.assert().isEqualTo(5.seconds)
        KafkaTransportProvider.options(config("bootstrap-servers" to "b:9092")).pollTimeout
            .assert().isEqualTo(KafkaOptions.DEFAULT_POLL_TIMEOUT)
        assertThrows<IllegalArgumentException> { KafkaTransportProvider.options(config()) }
            .message.assert().contains("wow.kafka.bootstrap-servers")
    }

    @Test
    fun `an offset gap fails the read unless it is set to read on from the earliest offset`() {
        val gap = KafkaTransportProvider.OFFSET_GAP
        config().settings.option(gap).assert().isEqualTo(OffsetGapPolicy.FAIL)
        config("offset-gap" to "EARLIEST").settings.option(gap).assert().isEqualTo(OffsetGapPolicy.EARLIEST)
        assertThrows<WowConfigurationException> { config("offset-gap" to "skip").settings.option(gap) }
            .message.assert().contains("wow.kafka.offset-gap").contains("fail, earliest")
    }

    @Test
    fun `auto should create topics with the configured replication and min insync replicas`() {
        val config = config(
            "topics.replication-factor" to "3",
            "topics.min-insync-replicas" to "2",
            "topics.configs.retention.ms" to "1000",
        )
        KafkaTransportProvider.replicationFactor(config).assert().isEqualTo(3.toShort())
        KafkaTransportProvider.creationConfigs(config).assert()
            .isEqualTo(mapOf("retention.ms" to "1000", "min.insync.replicas" to "2"))
        KafkaTransportProvider.creationConfigs(config("topics.configs.min.insync.replicas" to "3")).assert()
            .isEqualTo(mapOf("min.insync.replicas" to "3"))
        KafkaTransportProvider.replicationFactor(config()).assert().isNull()
        assertThrows<IllegalArgumentException> {
            KafkaTransportProvider.replicationFactor(config("topics.replication-factor" to "0"))
        }.message.assert().contains("wow.kafka.topics.replication-factor is 0")
    }

    @Test
    fun `a configuration below two replicas refuses startup outside dev unless allow-single-replica is true (#9261)`() {
        val low = arrayOf("topics.replication-factor" to "1", "topics.min-insync-replicas" to "1")
        assertThrows<WowConfigurationException> {
            KafkaTransportProvider.durability(config(*low))
        }.also { refused ->
            refused.key.assert().isEqualTo("wow.kafka.topics.replication-factor")
            refused.value.assert().isEqualTo(1)
            refused.fix.assert().contains("wow.kafka.topics.allow-single-replica=true", "wow.dev-profiles")
        }
        assertThrows<WowConfigurationException> {
            KafkaTransportProvider.durability(config("topics.min-insync-replicas" to "1"))
        }.also { refused ->
            refused.key.assert().isEqualTo("wow.kafka.topics.min-insync-replicas")
            refused.value.assert().isEqualTo(1)
            refused.fix.assert().contains("wow.kafka.topics.allow-single-replica=true")
        }
        assertThrows<WowConfigurationException> {
            KafkaTransportProvider.durability(config("topics.configs.min.insync.replicas" to "1"))
        }.also { refused ->
            refused.key.assert().isEqualTo("wow.kafka.topics.configs.min.insync.replicas")
            refused.value.assert().isEqualTo(1)
            refused.fix.assert().contains("wow.kafka.topics.allow-single-replica=true")
        }
        // With the explicit override enabled, startup proceeds and warns instead.
        KafkaTransportProvider.durability(config(*low, "topics.allow-single-replica" to "true"))
            .configured().size.assert().isEqualTo(2)
        KafkaTransportProvider.durability(
            config("topics.configs.min.insync.replicas" to "1", "topics.allow-single-replica" to "true"),
        ).configured().single().assert().contains("min-insync-replicas is 1")
        KafkaTransportProvider.durability(
            config("topics.replication-factor" to "3", "topics.min-insync-replicas" to "2")
        )
            .configured().assert().isEmpty()
        // The broker's defaults are not known here: the topics themselves are checked.
        KafkaTransportProvider.durability(config()).configured().assert().isEmpty()
        KafkaTransportProvider.durability(config(*low, development = true)).configured().assert().isEmpty()
    }

    @Test
    fun `more in-sync replicas than the topics are created with should refuse the start, naming the key that sets them`() {
        assertThrows<WowConfigurationException> {
            KafkaTransportProvider.durability(
                config("topics.replication-factor" to "2", "topics.min-insync-replicas" to "3"),
            )
        }.also { refused ->
            refused.key.assert().isEqualTo("wow.kafka.topics.min-insync-replicas")
            refused.value.assert().isEqualTo(3)
            refused.fix.assert().contains("2 or less", "wow.kafka.topics.replication-factor")
        }
        assertThrows<WowConfigurationException> {
            KafkaTransportProvider.durability(
                config("topics.replication-factor" to "1", "topics.configs.min.insync.replicas" to "2"),
            )
        }.key.assert().isEqualTo("wow.kafka.topics.configs.min.insync.replicas")
        // As many as the replicas is a setting that holds; against the broker's defaults nothing is known here.
        KafkaTransportProvider.durability(
            config("topics.replication-factor" to "3", "topics.min-insync-replicas" to "3"),
        ).configured().assert().isEmpty()
        KafkaTransportProvider.durability(config("topics.min-insync-replicas" to "3")).configured().assert().isEmpty()
    }

    @Test
    fun `a command topic that loses commands with one broker refuses startup outside dev unless allow-single-replica is true (#9261)`() {
        val durability = mapOf(
            "wow.shop.commands" to TopicDurability(1, 1),
            "wow.cart.commands" to TopicDurability(3, 1),
            "wow.order.commands" to TopicDurability(3, 2),
        )
        assertThrows<WowConfigurationException> {
            KafkaTransportProvider.durability(config()).warnings(durability)
        }.also { refused ->
            refused.key.assert().isEqualTo("wow.kafka.topics.allow-single-replica")
            refused.value.assert().isEqualTo(false)
            refused.message.assert()
                .contains("wow.shop.commands", "replication factor 1", "min.insync.replicas 1")
                .contains("wow.cart.commands", "replication factor 3", "min.insync.replicas 1")
            refused.fix.assert().contains("wow.kafka.topics.allow-single-replica=true", "wow.dev-profiles")
        }
        // Durable topics pass without refusal or warning.
        KafkaTransportProvider.durability(config())
            .warnings(mapOf("wow.order.commands" to TopicDurability(3, 2))).assert().isEmpty()
        // Explicit override downgrades the refusal to warnings.
        val warnings = KafkaTransportProvider.durability(config("topics.allow-single-replica" to "true"))
            .warnings(durability)
        warnings.size.assert().isEqualTo(2)
        warnings.first().assert().contains("wow.shop.commands", "replication factor 1", "min.insync.replicas 1")
        KafkaTransportProvider.durability(config(development = true)).warnings(durability).assert().isEmpty()
        TopicDurability(2, 2).survivesOneBroker.assert().isTrue()
        TopicDurability(2, 1).survivesOneBroker.assert().isFalse()
    }

    @Test
    fun `a receipts or published topic that loses records with one broker warns without refusing startup (#10639)`() {
        val durability = mapOf(
            "wow.shop.receipts" to TopicDurability(1, 1),
            "wow.shop.order.state" to TopicDurability(3, 1),
            "wow.shop.stock.state" to TopicDurability(3, 2),
        )
        val warnings = KafkaTransportProvider.durability(config()).advisoryWarnings(durability)
        warnings.size.assert().isEqualTo(2)
        warnings[0].assert()
            .contains(
                "wow.shop.receipts",
                "replication factor 1",
                "min.insync.replicas 1",
                "lost with one broker",
                "Raise its replication factor, then its min.insync.replicas, to at least 2",
            )
            .doesNotContain("Command topic")
        warnings[1].assert()
            .contains("wow.shop.order.state", "replication factor 3", "min.insync.replicas 1", "lost with one broker")
        KafkaTransportProvider.durability(config())
            .advisoryWarnings(mapOf("wow.shop.stock.state" to TopicDurability(3, 2))).assert().isEmpty()
        KafkaTransportProvider.durability(config(development = true)).advisoryWarnings(durability).assert().isEmpty()
    }

    @Test
    fun `a check that cannot read the topics should not stop the node, while a read non-durable topic refuses startup`():
        Unit = runBlocking {
        val durability = KafkaTransportProvider.durability(config())
        val topics = setOf("t")
        durability.checkCommands(emptySet()) { _, _ -> error("not asked") }.assert().isEmpty()
        durability.checkAdvisory(emptySet()) { _, _ -> error("not asked") }.assert().isEmpty()
        durability.checkCommands(topics) { _, _ -> error("The broker is down.") }.assert().isEmpty()
        durability.checkCommands(topics, 50.milliseconds) { _, _ -> awaitCancellation() }.assert().isEmpty()
        assertThrows<WowConfigurationException> {
            durability.checkCommands(topics) { _, _ -> PartialDurability(mapOf("t" to TopicDurability(1, 1))) }
        }.key.assert().isEqualTo("wow.kafka.topics.allow-single-replica")
        KafkaTransportProvider.durability(config("topics.allow-single-replica" to "true"))
            .checkCommands(topics) { _, _ -> PartialDurability(mapOf("t" to TopicDurability(1, 1))) }
            .size.assert().isEqualTo(1)
        KafkaTransportProvider.durability(config(development = true))
            .checkCommands(topics) { _, _ -> error("not asked") }.assert().isEmpty()
        assertThrows<CancellationException> {
            runBlocking { durability.checkCommands(topics) { _, _ -> throw CancellationException("shutdown") } }
        }.message.assert().isEqualTo("shutdown")

        // Advisory (receipts and published) topics warn without refusing startup, and skip in development.
        val receipts = setOf("wow.shop.receipts")
        durability.checkAdvisory(receipts) { _, _ ->
            PartialDurability(mapOf("wow.shop.receipts" to TopicDurability(1, 1)))
        }.single().assert().contains("wow.shop.receipts", "lost with one broker")
        durability.checkAdvisory(receipts) { _, _ -> error("The broker is down.") }.assert().isEmpty()
        durability.checkAdvisory(receipts, 50.milliseconds) { _, _ -> awaitCancellation() }.assert().isEmpty()
        KafkaTransportProvider.durability(config(development = true))
            .checkAdvisory(receipts) { _, _ -> error("not asked") }.assert().isEmpty()
    }

    @Test
    fun `durability read failures should warn naming topics unless allow-single-replica is enabled (#9833)`(): Unit =
        runBlocking {
            val durability = KafkaTransportProvider.durability(config())
            val optedOut = KafkaTransportProvider.durability(config("topics.allow-single-replica" to "true"))
            val logger = LoggerFactory.getLogger(KafkaTransportProvider::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                durability.checkCommands(setOf("wow.shop.commands")) { _, _ ->
                    throw KafkaFailures.translate(TopicAuthorizationException("Topic authorization failed."))
                }.assert().isEmpty()
                durability.checkCommands(setOf("wow.shop.commands")) { _, _ ->
                    error("The broker is down.")
                }.assert().isEmpty()
                durability.checkCommands(setOf("wow.order.commands"), timeout = 20.milliseconds) { _, _ ->
                    awaitCancellation()
                }.assert().isEmpty()
                durability.checkAdvisory(setOf("wow.shop.receipts", "wow.shop.order.state")) { _, _ ->
                    throw KafkaFailures.translate(TopicAuthorizationException("Topic authorization failed."))
                }.assert().isEmpty()
                durability.checkAdvisory(setOf("wow.shop.receipts")) { _, _ ->
                    error("The broker is down.")
                }.assert().isEmpty()
                durability.checkAdvisory(setOf("wow.order.receipts"), timeout = 20.milliseconds) { _, _ ->
                    awaitCancellation()
                }.assert().isEmpty()
                optedOut.checkCommands(setOf("wow.cart.commands")) { _, _ ->
                    error("The broker is down.")
                }.assert().isEmpty()
                optedOut.checkAdvisory(setOf("wow.cart.receipts")) { _, _ ->
                    error("The broker is down.")
                }.assert().isEmpty()
                optedOut.checkAutoCreateQuietly { error("The broker is down.") }.assert().isEmpty()
            } finally {
                logger.detachAppender(appender)
            }
            val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            warnings.size.assert().isEqualTo(6)
            warnings[0].assert().contains("DESCRIBE_CONFIGS", "wow.shop.commands")
            warnings[1].assert().contains("wow.shop.commands", "durability was not verified")
            warnings[2].assert().contains("wow.order.commands", "durability was not verified")
            warnings[3].assert().contains(
                "DESCRIBE_CONFIGS",
                "wow.shop.order.state, wow.shop.receipts",
                "receipts and published state topics",
            )
            warnings[4].assert().contains("wow.shop.receipts", "durability was not verified")
            warnings[5].assert().contains("wow.order.receipts", "durability was not verified")
            val infos = appender.list.filter { it.level == Level.INFO }.map { it.formattedMessage }
            infos.any { "wow.cart.commands" in it }.assert().isTrue()
            infos.any { "wow.cart.receipts" in it }.assert().isTrue()
        }

    @Test
    fun `open closes already-created admin and producer when later setup fails`() {
        val admin = mockk<KafkaTopicAdmin>(relaxed = true)
        val producerBoom = KafkaException("producer failed")
        assertThrows<KafkaException> {
            provider.open(
                config = config("bootstrap-servers" to "localhost:9092"),
                producerOf = { _, _ -> throw producerBoom },
                adminOf = { _, _, _ -> admin },
                sourceOf = { _, _, _, _ -> error("unreachable") },
            )
        }.assert().isSameAs(producerBoom)
        verify(exactly = 1) { admin.close() }

        val closed = mutableListOf<String>()
        val admin2 = mockk<KafkaTopicAdmin>(relaxed = true) { every { close() } answers { closed += "admin" } }
        val producer2 = mockk<KafkaTopicProducer>(relaxed = true) { every { close() } answers { closed += "producer" } }
        val sourceBoom = IllegalStateException("source failed")
        assertThrows<IllegalStateException> {
            provider.open(
                config = config("bootstrap-servers" to "localhost:9092"),
                producerOf = { _, _ -> producer2 },
                adminOf = { _, _, _ -> admin2 },
                sourceOf = { _, _, _, _ -> throw sourceBoom },
            )
        }.assert().isSameAs(sourceBoom)
        closed.assert().containsExactly("producer", "admin")

        val producer3 = mockk<KafkaTopicProducer>(relaxed = true)
        val admin3 = mockk<KafkaTopicAdmin>(relaxed = true)
        val source3 = mockk<KafkaPartitionedSource>(relaxed = true)
        val transport = provider.open(
            config = config("bootstrap-servers" to "localhost:9092"),
            producerOf = { _, _ -> producer3 },
            adminOf = { _, _, _ -> admin3 },
            sourceOf = { _, _, _, _ -> source3 },
        )
        transport.producer.assert().isSameAs(producer3)
        transport.admin.assert().isSameAs(admin3)
        transport.source.assert().isSameAs(source3)
        transport.close()
        verify(exactly = 1) { producer3.close() }
        verify(exactly = 1) { source3.close() }
        verify(exactly = 1) { admin3.close() }
    }

    @Test
    fun `brokers whose names do not resolve stop the start with a failure that names them and their setting`() {
        val failure = assertThrows<WowConfigurationException> {
            provider.open(config("bootstrap-servers" to "$UNRESOLVABLE:9092, $OTHER_UNRESOLVABLE:9092"))
        }
        failure.message.assert().isEqualTo(
            "The Kafka bootstrap hosts $UNRESOLVABLE:9092, $OTHER_UNRESOLVABLE:9092 do not resolve, and the node " +
                "cannot start without its brokers. Check the host names and the DNS that resolves them; once they " +
                "resolve, the node starts.",
        )
        failure.key.assert().isEqualTo("wow.kafka.bootstrap-servers")
        failure.value.assert().isEqualTo("$UNRESOLVABLE:9092, $OTHER_UNRESOLVABLE:9092")
        // The client's own failure is its cause, and nothing else failed with it.
        failure.cause.assert().isInstanceOf(KafkaException::class.java)
        generateSequence(failure as Throwable) { it.cause }.last().assert().isInstanceOf(ConfigException::class.java)
        failure.suppressed.assert().isEmpty()
    }

    @Test
    fun `only the failure of names that do not resolve is reported so`() {
        val config = config("bootstrap-servers" to "localhost:9092")
        val options = KafkaTransportProvider.options(config)
        KafkaTransportProvider.unresolved(config, options, KafkaException("Failed to construct kafka producer"))
            .assert().isNull()
        KafkaTransportProvider.unresolved(config, options, KafkaException(ConfigException("Invalid url")))
            .assert().isNull()
        // Names that resolve again by the time the failure is read: all of them are named.
        KafkaTransportProvider.unresolved(
            config,
            options,
            KafkaException(ConfigException("No resolvable bootstrap urls given in bootstrap.servers")),
        )!!.message.assert().contains("hosts localhost:9092 do not resolve")
    }

    @Test
    fun `a failure whose causes loop should name no unresolved host, the walk of its causes ending`() {
        val config = config("bootstrap-servers" to "localhost:9092")
        val options = KafkaTransportProvider.options(config)
        val first = KafkaException("a")
        first.initCause(KafkaException("b", first))
        // Bounded on the test's side alone, so a walk that does not end fails the test instead of hanging the suite.
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            ThrowingSupplier { KafkaTransportProvider.unresolved(config, options, first) },
        ).assert().isNull()
    }

    @Test
    fun `a malformed bootstrap entry with user info is refused naming the setting without repeating the entry`() {
        val entry = "user:s3cret@broker:9092"
        val failure = assertThrows<WowConfigurationException> {
            provider.open(config("bootstrap-servers" to entry))
        }
        failure.key.assert().isEqualTo("wow.kafka.bootstrap-servers")
        failure.value.assert().isNull()
        failure.message.assert()
            .contains("wow.kafka.bootstrap-servers")
            .doesNotContain("s3cret")
            .doesNotContain(entry)
        failure.cause.assert().isNull()
    }

    @Test
    fun `a malformed bootstrap entry without credentials is refused naming the setting and keeping no cause`() {
        val entry = "broker:notaport"
        val failure = assertThrows<WowConfigurationException> {
            provider.open(config("bootstrap-servers" to entry))
        }
        failure.key.assert().isEqualTo("wow.kafka.bootstrap-servers")
        failure.value.assert().isEqualTo(entry)
        failure.message.assert()
            .contains("wow.kafka.bootstrap-servers")
            .doesNotContain(entry)
        failure.cause.assert().isNull()
    }

    @Test
    fun `only a ConfigException about bootstrap servers is refused as malformed bootstrap`() {
        val config = config("bootstrap-servers" to "localhost:9092")
        val options = KafkaTransportProvider.options(config)
        KafkaTransportProvider.invalidBootstrap(config, options, KafkaException("Failed to construct kafka producer"))
            .assert().isNull()
        KafkaTransportProvider.invalidBootstrap(
            config,
            options,
            KafkaException(ConfigException("Invalid value for configuration linger.ms")),
        ).assert().isNull()
        KafkaTransportProvider.invalidBootstrap(
            config,
            options,
            KafkaException(ConfigException("No resolvable bootstrap urls given in bootstrap.servers")),
        ).assert().isNull()
    }

    @Test
    fun `the provider is found on the classpath`() {
        java.util.ServiceLoader.load(me.ahoo.wow.spi.transport.TransportProvider::class.java).map { it.type }
            .assert().contains("kafka")
    }

    private companion object {
        /** A name that never resolves: `.invalid` is reserved for that (RFC 6761). */
        const val UNRESOLVABLE = "wow-unresolvable.invalid"

        /** Another under `.invalid`: a resolver that answers any other name (a proxy's fake IP) answers neither. */
        const val OTHER_UNRESOLVABLE = "wow-unresolvable-2.invalid"
    }
}
