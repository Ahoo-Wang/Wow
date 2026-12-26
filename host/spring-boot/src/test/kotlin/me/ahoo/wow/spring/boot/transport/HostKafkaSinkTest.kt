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

package me.ahoo.wow.spring.boot.transport

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kafka.KafkaPartitionedSource
import me.ahoo.wow.kafka.KafkaTopicAdmin
import me.ahoo.wow.kafka.KafkaTopicProducer
import me.ahoo.wow.kafka.KafkaTransportProvider
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.runtime.manifest.ManifestLoader
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.read.StateMasks
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.TopicAdmin
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.node.NodeIdentity
import me.ahoo.wow.spring.boot.node.WowModels
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The Kafka Sink, over the topic transport of type `kafka` that [TransportAutoConfiguration] opens (decisions D58, D132,
 * finding R5.B-5): with `wow.kafka.bootstrap-servers` set, every
 * stream the Manifest publishes reaches its topic through the [TopicProducer], beside the application's own
 * subscriptions.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostKafkaSinkTest {
    private val host = startHost(
        "wow.kafka.bootstrap-servers" to "127.0.0.1:1",
        "wow.kafka.topics.prefix" to "test.",
        // No broker to validate the topics on, nor to read the node's command topic from, which a node that publishes
        // its failure ledger reads for the operators' actions.
        "wow.kafka.ddl" to "none",
        "wow.ops.publish.enabled" to "false",
        sources = listOf(HostTestApp::class.java, KafkaBeans::class.java),
    )

    @AfterAll
    fun close() {
        host.close()
    }

    @Test
    fun `a published aggregate's commits should reach its topic`(): Unit = runBlocking {
        host.post("/bank/account/open-account", """{"owner":"kim"}""").status.assert().isEqualTo(200)
        val beans = host.context.getBean(KafkaBeans::class.java)
        withTimeout(10.seconds) {
            while (beans.sent.isEmpty() || beans.handled.isEmpty()) {
                delay(5)
            }
        }
        val (topic, message) = beans.sent.first()
        topic.assert().isEqualTo("test.wow.bank.account.state")
        val record = EnvelopeCodec.stateEventOf(message.value)
        record.ref.type.assert().isEqualTo(AggregateType(BANK, "account"))
        // The owner is DISPLAY in the account's state and CONFIDENTIAL in the event (KafkaBeans): both masked on the
        // topic, the DISPLAY one as the stream is not declared revealing.
        record.state!!.state["owner"].asString().assert().isEqualTo("***")
        record.events.single().body["owner"].asString().assert().isEqualTo("***")
        message.key.assert().isEqualTo(record.ref.toString())
        // The application's own subscription runs beside the sink.
        beans.handled.first().assert().isEqualTo(record.ref.toString())
        host.context.getBeansOfType(KafkaTopicProducer::class.java).assert().isEmpty()
        host.node.context(BANK).views.readers.keys.assert().contains("wow.transport-sink.account")
    }

    @Test
    fun `without bootstrap servers nothing should be wired`() {
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TransportAutoConfiguration::class.java))
            .run { context -> context.getBeansOfType(SubscriptionFactory::class.java).assert().isEmpty() }
    }

    @Test
    fun `with bootstrap servers the producer should be Kafka's, closed with the context`() {
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TransportAutoConfiguration::class.java))
            .withPropertyValues(
                "wow.kafka.bootstrap-servers=127.0.0.1:1",
                "wow.kafka.properties.client.id=bank",
                "wow.kafka.topics.prefix=test.",
                "wow.kafka.poll-timeout=50ms",
                "wow.kafka.ddl=auto",
                "wow.kafka.topics.replication-factor=3",
                "wow.kafka.topics.configs.retention.ms=600000",
                "wow.kafka.topics.partition-refresh-interval=5s",
                "wow.kafka.offset-gap=earliest",
            )
            .withBean(Manifest::class.java, { Manifest(service = ServiceInfo("bank-service")) })
            .withBean(StateMasks::class.java, { PayloadMasks.NONE })
            .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
            .run { context ->
                context.getBean(TopicProducer::class.java).assert().isInstanceOf(KafkaTopicProducer::class.java)
                val sinks = context.getBean(PublishedSinks::class.java)
                sinks.factory.assert().isNotNull()
                val topics = context.getBean(SourceTopics::class.java)
                val source = topics.source as KafkaPartitionedSource
                // An offset gap reads on from the earliest offset, as configured, and is counted (finding A2-11).
                source.offsetGap.assert().isEqualTo(OffsetGapPolicy.EARLIEST)
                source.offsetGaps.assert().isZero()
                topics.topicOf("wow.order.order.state").assert().isEqualTo("test.wow.order.order.state")
                // Commands across contexts go through the same producer; the intake is off unless asked for.
                topics.producer.assert().isSameAs(context.getBean(TopicProducer::class.java))
                topics.commandsOf("bank").assert().isEqualTo("test.wow.bank.commands")
                topics.receiptsOf("bank").assert().isEqualTo("test.wow.bank.receipts")
                topics.intake.assert().isFalse()
                // The topics the node owns are created through Kafka's admin, as configured (decision D168).
                topics.admin.assert().isSameAs(
                    context.getBean(TopicAdmin::class.java)
                ).isInstanceOf(KafkaTopicAdmin::class.java)
                topics.ddl.assert().isEqualTo(Ddl.AUTO)
                topics.partitionRefreshInterval.assert().isEqualTo(5.seconds)
                // The transport reads the settings it declares under wow.kafka, flattened (finding R5.B-5).
                val config = context.getBean(SelectedTransport::class.java).config
                config.settings.values.assert().containsEntry("topics.replication-factor", "3")
                    .containsEntry("topics.configs.retention.ms", "600000")
                val options = KafkaTransportProvider.options(config)
                options.metadataMaxAge.assert().isEqualTo(5.seconds)
                options.pollTimeout.assert().isEqualTo(50.milliseconds)
                options.properties.assert().isEqualTo(mapOf("client.id" to "bank"))
                // The Manifest publishes nothing: no sink reads any state.
                sinks.factory.viewTypes(BANK, emptyList()).assert().isEmpty()
            }
    }

    @Test
    fun `the command intake should be switched on by its property`() {
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TransportAutoConfiguration::class.java))
            .withPropertyValues("wow.kafka.bootstrap-servers=127.0.0.1:1", "wow.kafka.command-intake.enabled=true")
            .withBean(Manifest::class.java, { Manifest(service = ServiceInfo("bank-service")) })
            .withBean(StateMasks::class.java, { PayloadMasks.NONE })
            .run { context ->
                context.getBean(SourceTopics::class.java).intake.assert().isTrue()
                // The topics follow wow.ddl, auto by default.
                context.getBean(SourceTopics::class.java).ddl.assert().isEqualTo(Ddl.AUTO)
            }
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TransportAutoConfiguration::class.java))
            .withPropertyValues("wow.kafka.bootstrap-servers=127.0.0.1:1", "wow.kafka.ddl=none")
            .withBean(Manifest::class.java, { Manifest(service = ServiceInfo("bank-service")) })
            .withBean(StateMasks::class.java, { PayloadMasks.NONE })
            .withBean(WowProperties::class.java, { WowProperties().apply { ddl = Ddl.VALIDATE } })
            .run { context ->
                context.getBean(SourceTopics::class.java).intake.assert().isFalse()
                // Its own key over wow.ddl.
                context.getBean(SourceTopics::class.java).ddl.assert().isEqualTo(Ddl.NONE)
            }
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TransportAutoConfiguration::class.java))
            .withPropertyValues("wow.kafka.bootstrap-servers=127.0.0.1:1")
            .withBean(Manifest::class.java, { Manifest(service = ServiceInfo("bank-service")) })
            .withBean(StateMasks::class.java, { PayloadMasks.NONE })
            .withBean(WowProperties::class.java, { WowProperties().apply { ddl = Ddl.VALIDATE } })
            .run { context -> context.getBean(SourceTopics::class.java).ddl.assert().isEqualTo(Ddl.VALIDATE) }
    }

    /**
     * A recording producer, the Manifest publishing every aggregate, the account's owner `DISPLAY` in its state and
     * `CONFIDENTIAL` in its event, and a subscription of the application's own.
     */
    @Configuration(proxyBeanMethods = false)
    class KafkaBeans {
        val sent = CopyOnWriteArrayList<Pair<String, TopicMessage>>()
        val handled = CopyOnWriteArrayList<String>()

        @Bean
        fun recordingProducer(): TopicProducer = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>) {
                messages.forEach { sent += topic to it }
            }
        }

        /**
         * The broker's answer to the node's start, which reads each published stream's topic count whatever
         * `wow.kafka.ddl` says (#6783): every topic has the most partitions a log may have, so none has fewer than its
         * log's.
         */
        @Bean
        fun recordingAdmin(): TopicAdmin = object : TopicAdmin {
            override suspend fun partitions(topics: Set<String>): Map<String, Int> =
                topics.associateWith { Partitioner.SLOTS }

            override suspend fun create(topics: Map<String, Int>) = Unit
        }

        @Bean
        fun publishingManifest(loader: ManifestLoader, models: WowModels, identity: NodeIdentity): Manifest =
            loader.load(ServiceInfo(identity.service), models.providers).let { manifest ->
                manifest.copyWith(
                    contexts = manifest.contexts.map { context ->
                        context.copyWith(
                            published = context.aggregates.map {
                                PublishedManifest(it.name, PublishedManifest.defaultTopic(context.name, it.name))
                            },
                        )
                    },
                    defs = manifest.defs + sensitiveOwner(manifest.defs),
                )
            }

        private fun sensitiveOwner(defs: Map<String, Any?>): Map<String, Any?> {
            fun owner(level: String) = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to level))

            @Suppress("UNCHECKED_CAST")
            val account = defs.getValue("Account") as Map<String, Any?>
            val properties = account.getValue("properties") as Map<String, Any?>
            return mapOf(
                "Account" to account + ("properties" to properties + ("owner" to owner("display"))),
                "AccountOpened" to mapOf("type" to "object", "properties" to mapOf("owner" to owner("confidential"))),
            )
        }

        @Bean
        fun applicationSubscriptions(): SubscriptionFactory = object : SubscriptionFactory {
            override fun subscriptions(context: ContextNode): List<Subscription> = listOf(
                Subscription("Audit.onEvent", SubscriptionFilter(context.context)) { handled += it.ref.toString() },
            )

            override fun viewTypes(context: String, models: List<AggregateModel<*>>): Set<AggregateType> = emptySet()
        }
    }
}
