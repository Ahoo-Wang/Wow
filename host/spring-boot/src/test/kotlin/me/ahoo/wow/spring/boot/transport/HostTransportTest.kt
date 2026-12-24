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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.runtime.command.ReceiptHandler
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.TopicRequirement
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.read.StateMasks
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TopicAdmin
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.transport.TopicTransport
import me.ahoo.wow.spi.transport.TransportConfig
import me.ahoo.wow.spi.transport.TransportProvider
import me.ahoo.wow.spi.wait.WaitContext
import me.ahoo.wow.spring.boot.AnonymousCallers
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.NO_DEVELOPMENT
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.core.io.ResourceLoader
import org.springframework.mock.env.MockEnvironment
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.Collections
import java.util.Enumeration

/**
 * `wow.transport`: `auto` takes a configured provider's transport, else the topics in the JVM in
 * development, else none; a node without one whose Manifest needs topics refuses to start; `memory` is for
 * development alone.
 */
class HostTransportTest {
    private val providers = PortProviders.load(javaClass.classLoader)

    private fun environment(vararg properties: Pair<String, String>, profiles: Array<String> = emptyArray()) =
        MockEnvironment().apply {
            setProperty("wow.internal.host", "0.0.0.0")
            properties.forEach { (key, value) -> setProperty(key, value) }
            setActiveProfiles(*profiles)
        }

    @Test
    fun `auto should take the configured transport, else memory in development, else none`() {
        TransportSelection.of(environment("wow.kafka.bootstrap-servers" to "k:9092"), providers, beans = false)
            .assert().isEqualTo(TransportSelection.PROVIDER)
        TransportSelection.of(environment(), providers, beans = true).assert().isEqualTo(TransportSelection.PROVIDER)
        TransportSelection.of(environment(profiles = arrayOf("dev")), providers, beans = false)
            .assert().isEqualTo(TransportSelection.MEMORY)
        // A loopback internal port is no development statement (#6972): a node there without a profile has no topics.
        TransportSelection.of(environment("wow.internal.host" to "127.0.0.1"), providers, beans = false)
            .assert().isEqualTo(TransportSelection.NONE)
        TransportSelection.of(environment(), providers, beans = false).assert().isEqualTo(TransportSelection.NONE)
    }

    @Test
    fun `auto should discover a classpath transport provider whose availability comes from a resource bean`() {
        class CustomClient
        val beanBacked = object : TransportProvider {
            override val type: String = "custom"

            override fun available(config: TransportConfig): Boolean = config.resources.has(CustomClient::class.java)

            override fun open(config: TransportConfig): TopicTransport = error("not opened")
        }
        val customProviders = PortProviders(mapOf(beanBacked.type to beanBacked), emptyMap())
        val beanFactory = DefaultListableBeanFactory()
        val resources = TransportSelection.resourcesOf(beanFactory)
        TransportSelection.of(environment(), customProviders, beans = false, resources = resources)
            .assert().isEqualTo(TransportSelection.NONE)
        TransportSelection.of(
            environment(profiles = arrayOf("dev")),
            customProviders,
            beans = false,
            resources = resources,
        ).assert().isEqualTo(TransportSelection.MEMORY)

        beanFactory.registerBeanDefinition("customClient", RootBeanDefinition(CustomClient::class.java))
        TransportSelection.of(environment(), customProviders, beans = false, resources = resources)
            .assert().isEqualTo(TransportSelection.PROVIDER)
        // Checking presence in a Spring condition must not eagerly instantiate the bean, nor resolve it.
        beanFactory.containsSingleton("customClient").assert().isFalse()
        assertThrows<IllegalStateException> {
            resources.resource(CustomClient::class.java, null, "wow.custom.client")
        }.message.assert().contains("ConditionStoreResources checks bean presence only", "do not resolve")

        // 2-arg configured() defaults resources to StoreResources.NONE, still matching option-configured providers.
        TransportSelection.configured(environment(), customProviders).assert().isEmpty()
        TransportSelection.configured(environment("wow.kafka.bootstrap-servers" to "k:9092"), providers)
            .assert().containsExactly("kafka")

        // ConditionContext with a null beanFactory falls back cleanly to StoreResources.NONE.
        fun conditionContext(env: Environment): ConditionContext = object : ConditionContext {
            override fun getRegistry(): BeanDefinitionRegistry = beanFactory
            override fun getBeanFactory(): ConfigurableListableBeanFactory? = null
            override fun getEnvironment(): Environment = env
            override fun getResourceLoader(): ResourceLoader = DefaultResourceLoader(javaClass.classLoader)
            override fun getClassLoader(): ClassLoader? = javaClass.classLoader
        }
        TransportSelection.of(conditionContext(environment())).assert().isEqualTo(TransportSelection.NONE)
        TransportSelection.of(conditionContext(environment("wow.kafka.bootstrap-servers" to "k:9092")))
            .assert().isEqualTo(TransportSelection.PROVIDER)
    }

    @Test
    fun `a named transport should be selected whatever is configured`() {
        TransportSelection.of(environment("wow.transport" to "memory"), providers, beans = false)
            .assert().isEqualTo(TransportSelection.MEMORY)
        TransportSelection.of(environment("wow.transport" to "Kafka"), providers, beans = false)
            .assert().isEqualTo(TransportSelection.PROVIDER)
        // No topics, said explicitly (X-33): over a configured transport, a provider bean and development alike.
        TransportSelection.of(
            environment(
                "wow.transport" to "None",
                "wow.kafka.bootstrap-servers" to "k:9092",
                profiles = arrayOf("dev")
            ),
            providers,
            beans = true,
        ).assert().isEqualTo(TransportSelection.NONE)
    }

    @Test
    fun `the command intake should be the need of each transport type that switches it on`() {
        val environment = MockEnvironment()
            .withProperty("wow.kafka.command-intake.enabled", "true")
            .withProperty("wow.pulsar.command-intake.enabled", "false")
        TransportNeeds.intake(environment, listOf("kafka", "pulsar", "nats"))
            .assert().containsExactly("wow.kafka.command-intake.enabled")
    }

    @Test
    fun `what needs a transport should be named, and nothing needed should pass`() {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(BANK, published = listOf(PublishedManifest("account", "wow.bank.account.state"))),
                ContextManifest("other", published = listOf(PublishedManifest("x", "wow.other.x.state"))),
            ),
        )
        val intake = listOf("wow.kafka.command-intake.enabled")
        val needs = TransportNeeds.of(setOf(AggregateType(BANK, "account")), ledger = true, intake = intake)
        needs.assert().hasSize(3)
        needs.first().assert().contains("routes $BANK.account through Kafka")
        // Decision D322: a published stream is no need; the node without a transport names those it does not publish.
        TransportNeeds.of(emptySet(), ledger = false, intake = emptyList()).assert().isEmpty()
        TransportNeeds.unpublished(manifest, setOf(BANK)).assert().containsExactly("$BANK.account")
        TransportNeeds.check(emptyList(), "auto")
        assertThrows<WowConfigurationException> { TransportNeeds.check(needs, "auto") }.also {
            it.key.assert().isEqualTo("wow.transport")
            it.message.assert().contains("needs a topic transport", "wow.ops.publish.enabled")
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `a node outside development whose aggregates are published should start without a transport, saying so`(
        output: CapturedOutput,
    ) {
        // Decision D322: every aggregate is published by default (D156), which needs no transport.
        startHost(
            *DEPLOYED,
            sources = listOf(
                HostTestApp::class.java,
                AnonymousCallers::class.java,
                HostClickHouseSinkTest.PublishingManifest::class.java,
            ),
        ).use { host ->
            host.context.getBeanProvider(SourceTopics::class.java).ifAvailable.assert().isNull()
        }
        output.out.assert().contains(
            "runs without a topic transport, so it does not publish its streams [$BANK.account",
            "configure Kafka (wow.kafka.bootstrap-servers)",
        )
    }

    @Test
    fun `a node outside development that routes commands through Kafka should refuse to start without a transport`() {
        val failure = assertThrows<Exception> {
            startHost(
                *DEPLOYED,
                "wow.aggregates.[$BANK.account].routing" to "topic",
                sources = listOf(HostTestApp::class.java, AnonymousCallers::class.java),
            ).close()
        }
        generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<WowConfigurationException>().first().also {
            it.key.assert().isEqualTo("wow.transport")
            it.message.assert().contains("routes $BANK.account through Kafka")
        }
    }

    @Test
    fun `a node outside development that needs no topics should start without a transport`() {
        startHost(*DEPLOYED, sources = listOf(HostTestApp::class.java, AnonymousCallers::class.java)).use { host ->
            host.context.getBeanProvider(SourceTopics::class.java).ifAvailable.assert().isNull()
        }
    }

    @Test
    fun `a node in development should keep its topics in its JVM, each partition its last messages`() {
        startHost().use { host ->
            host.context.getBean(SourceTopics::class.java).intake.assert().isTrue()
            host.context.getBean(InMemoryTopics::class.java).retention.assert()
                .isEqualTo(InMemoryTopics.DEFAULT_RETENTION)
        }
        startHost("wow.memory.topic-retention" to 50).use { host ->
            host.context.getBean(InMemoryTopics::class.java).retention.assert().isEqualTo(50)
        }
    }

    @Test
    fun `none in development should give the node no topics, and refuse it when it needs some (X-33)`() {
        startHost("wow.transport" to "none").use { host ->
            host.context.getBeanProvider(SourceTopics::class.java).ifAvailable.assert().isNull()
            host.context.getBeanProvider(InMemoryTopics::class.java).ifAvailable.assert().isNull()
        }
        val failure = assertThrows<Exception> {
            startHost("wow.transport" to "none", "wow.aggregates.[$BANK.account].routing" to "topic").close()
        }
        generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<WowConfigurationException>().first().also {
            it.key.assert().isEqualTo("wow.transport")
            it.message.assert().contains("wow.transport is none", "routes $BANK.account through Kafka")
        }
    }

    @Test
    fun `memory outside development should be refused`() {
        val failure = assertThrows<Exception> {
            startHost(
                *DEPLOYED,
                "wow.transport" to "memory",
                sources = listOf(HostTestApp::class.java, AnonymousCallers::class.java),
            ).close()
        }
        generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<WowConfigurationException>().first()
            .key.assert().isEqualTo("wow.transport")
    }

    @Test
    fun `development should be derived from the profiles alone, an address stating nothing`() {
        val everywhere = WowProperties().apply { internal.host = "0.0.0.0" }
        DevelopmentMode.of(everywhere, environment()).active.assert().isFalse()
        DevelopmentMode.of(everywhere, environment(profiles = arrayOf("local"))).reason
            .assert().isEqualTo("profile local")
        // Spring's default profiles count when none is active, as Spring takes them.
        val defaulted = MockEnvironment().apply { setDefaultProfiles("dev") }
        DevelopmentMode.of(everywhere, defaulted).profiles.assert().containsExactly("dev")
        DevelopmentMode.of(everywhere, environment(profiles = arrayOf("prod"))).byProfile.assert().isFalse()
        // dev and local by default: a test or demo profile is often a shared environment's, unless the node lists it.
        WowProperties().devProfiles.assert().containsExactly("dev", "local")
        for (shared in listOf("test", "demo")) {
            DevelopmentMode.of(everywhere, environment(profiles = arrayOf(shared))).active.assert().isFalse()
            val listed = WowProperties().apply {
                internal.host = "0.0.0.0"
                devProfiles += shared
            }
            DevelopmentMode.of(listed, environment(profiles = arrayOf(shared))).reason.assert()
                .isEqualTo("profile $shared")
        }
        // A loopback address the operator names, for the internal port or the node, is no development statement.
        for (named in listOf(
            WowProperties().apply { internal.host = "127.0.0.1" },
            WowProperties().apply { internal.host = "::1" },
            WowProperties().apply { node.address = "[::1]:9090" },
        )) {
            DevelopmentMode.of(named, environment()).active.assert().isFalse()
            DevelopmentMode.of(named, environment(profiles = arrayOf("dev"))).reason.assert().isEqualTo("profile dev")
        }
    }

    @Test
    fun `a named transport that is not configured should fail the start, naming it`() {
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TransportAutoConfiguration::class.java))
            .withPropertyValues("wow.transport=kafka")
            .withBean(Manifest::class.java, { Manifest(service = ServiceInfo("bank-service")) })
            .withBean(StateMasks::class.java, { PayloadMasks.NONE })
            .withBean(WowProperties::class.java, { WowProperties().apply { transport = "kafka" } })
            .run { context ->
                generateSequence(context.startupFailure) { it.cause }.mapNotNull { it.message }.joinToString()
                    .assert().contains("wow.transport is kafka, but no transport of that type is configured")
            }
    }

    @Test
    fun `wowPortProviders loads SPI providers from beanFactory beanClassLoader instead of thread context (#9809)`() {
        val serviceResource = "META-INF/services/${TransportProvider::class.java.name}"
        val customLoader = object : ClassLoader(javaClass.classLoader) {
            override fun getResources(name: String): Enumeration<URL> {
                if (name != serviceResource) return super.getResources(name)
                val url = URL.of(
                    URI("mem", "spi", "/$name", null),
                    object : URLStreamHandler() {
                        override fun openConnection(u: URL): URLConnection = object : URLConnection(u) {
                            override fun connect() = Unit
                            override fun getInputStream() = ByteArrayInputStream(
                                "${ClassLoaderProbeTransportProvider::class.java.name}\n".toByteArray(),
                            )
                        }
                    },
                )
                return Collections.enumeration(listOf(url))
            }
        }
        val factory = DefaultListableBeanFactory().apply { beanClassLoader = customLoader }
        val emptyLoader = object : ClassLoader(null) {}
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = emptyLoader
        try {
            val loaded = TransportAutoConfiguration().wowPortProviders(
                factory,
                factory.getBeanProvider(TransportProvider::class.java),
                factory.getBeanProvider(SinkProvider::class.java),
            )
            loaded.transports["probe-loader"].assert().isNotNull()
        } finally {
            thread.contextClassLoader = previous
        }
    }

    @Test
    fun `OwnedTopics partitions own commands, receipts and published streams and excludes peer topics (#10639)`() {
        val topics = SourceTopics(InMemoryTopics(), prefix = "staging.")
        val requirements = listOf(
            TopicRequirement("staging.wow.ordering.commands", 64, TopicRequirement.Count.EXACT, "own command"),
            TopicRequirement("staging.wow.ordering.receipts", 64, TopicRequirement.Count.ANY, "own receipts"),
            TopicRequirement("staging.wow.ordering.order.state", 64, TopicRequirement.Count.AT_LEAST, "published"),
            // Peer command topic present under ddl=validate must be excluded.
            TopicRequirement("staging.wow.inventory.commands", 1, TopicRequirement.Count.ANY, "peer command"),
            // Overlap: a context without intake whose published stream is named like its command topic stays in
            // commands alone (no duplication in published).
            TopicRequirement("staging.wow.billing.commands", 64, TopicRequirement.Count.AT_LEAST, "overlap"),
        )
        val owned = OwnedTopics.of(setOf("ordering", "billing"), requirements, topics)
        owned.commands.assert().containsExactly("staging.wow.ordering.commands", "staging.wow.billing.commands")
        owned.receipts.assert().containsExactly("staging.wow.ordering.receipts")
        owned.published.assert().containsExactly("staging.wow.ordering.order.state")
        // Null node or SourceTopics falls back to OwnedTopics.NONE and still invokes transport.warnings.
        val beanFactory = DefaultListableBeanFactory()
        val recorded = RecordedWarnings()
        val listener = TransportAutoConfiguration.Transport().wowTransportWarnings(
            transport = RecordingTransportConfiguration().recordingTransportProvider(recorded).open(
                TransportConfig.of("recording", "recording"),
            ),
            node = beanFactory.getBeanProvider(ServiceNode::class.java),
            topics = beanFactory.getBeanProvider(SourceTopics::class.java),
        )
        listener.onApplicationEvent(
            ApplicationReadyEvent(
                org.springframework.boot.SpringApplication(),
                emptyArray(),
                org.springframework.context.support.GenericApplicationContext(),
                null,
            ),
        )
        recorded.invoked.assert().isTrue()
        recorded.commandTopics.assert().isEmpty()
        recorded.receiptsTopics.assert().isEmpty()
        recorded.publishedTopics.assert().isEmpty()
    }

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `wowTransportWarnings hands over command, receipts and published topics on startup (#10639)`(
        output: CapturedOutput,
    ) {
        startHost(
            "wow.transport" to "recording",
            "wow.recording.topics.prefix" to "test.",
            sources = listOf(
                HostTestApp::class.java,
                HostClickHouseSinkTest.PublishingManifest::class.java,
                RecordingTransportConfiguration::class.java,
            ),
        ).use { host ->
            val recorded = host.context.getBean(RecordedWarnings::class.java)
            recorded.commandTopics.assert().containsExactly("test.wow.$BANK.commands")
            recorded.receiptsTopics.assert().containsExactly("test.wow.$BANK.receipts")
            recorded.publishedTopics.assert().containsExactly("test.wow.$BANK.account.state")
        }
        output.out.assert().contains("recorded transport warning")
    }

    private companion object {
        /** A node bound to every interface, in memory on purpose, so that the backend is not what it refuses. */
        val DEPLOYED = arrayOf("wow.internal.host" to "0.0.0.0", "wow.backend" to "memory", NO_DEVELOPMENT)
    }
}

class RecordedWarnings {
    var invoked: Boolean = false
    var commandTopics: Set<String> = emptySet()
    var receiptsTopics: Set<String> = emptySet()
    var publishedTopics: Set<String> = emptySet()
}

@Configuration(proxyBeanMethods = false)
class RecordingTransportConfiguration {
    @Bean
    fun recordedWarnings(): RecordedWarnings = RecordedWarnings()

    @Bean
    fun recordingTransportProvider(recorded: RecordedWarnings): TransportProvider = object : TransportProvider {
        override val type: String = "recording"

        override fun available(config: TransportConfig): Boolean = true

        override fun open(config: TransportConfig): TopicTransport {
            val topics = InMemoryTopics()
            return object : TopicTransport {
                override val producer: TopicProducer = object : TopicProducer by topics {}
                override val source: PartitionedSource = object : PartitionedSource by topics {}
                override val admin: TopicAdmin = object : TopicAdmin by topics {}

                override suspend fun warnings(
                    commandTopics: Set<String>,
                    receiptsTopics: Set<String>,
                    publishedTopics: Set<String>,
                ): List<String> {
                    recorded.invoked = true
                    recorded.commandTopics = commandTopics
                    recorded.receiptsTopics = receiptsTopics
                    recorded.publishedTopics = publishedTopics
                    return listOf("recorded transport warning")
                }
            }
        }
    }

    @Bean
    fun receiptsSubscriptions(): SubscriptionFactory = object : SubscriptionFactory {
        override fun subscriptions(context: ContextNode): List<Subscription> = emptyList()

        override fun receipts(context: ContextNode): ReceiptHandler = object : ReceiptHandler {
            override suspend fun rejected(rejected: CommandReceipt.Rejected<*>, command: Class<*>): List<String>? =
                null

            override suspend fun committed(
                committed: CommandReceipt.Committed<*>,
                command: Class<*>,
                wait: WaitContext?,
            ): List<String>? = null
        }

        override fun viewTypes(context: String, models: List<AggregateModel<*>>): Set<AggregateType> = emptySet()
    }
}

class ClassLoaderProbeTransportProvider : TransportProvider {
    override val type: String = "probe-loader"
    override fun available(config: TransportConfig): Boolean = false
    override fun open(config: TransportConfig): TopicTransport = error("not opened in test")
}
