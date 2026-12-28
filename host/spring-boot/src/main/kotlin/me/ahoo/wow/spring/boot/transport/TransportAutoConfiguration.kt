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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.health.StartChecks
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.TopicRequirement
import me.ahoo.wow.runtime.sink.PublicationMasks
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.config.configNotNull
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.read.StateMasks
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TopicAdmin
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.transport.TopicTransport
import me.ahoo.wow.spi.transport.TopicTransportOptions
import me.ahoo.wow.spi.transport.TransportConfig
import me.ahoo.wow.spi.transport.TransportProvider
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import me.ahoo.wow.spring.boot.query.QueryProperties
import me.ahoo.wow.spring.boot.store.BeanStoreResources
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.spring.boot.store.LogPartitions
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionOutcome
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.SpringBootCondition
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.ApplicationListener
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.type.AnnotatedTypeMetadata
import kotlin.time.Duration

/**
 * The node's topic transport: the one a [TransportProvider] gives, found on the
 * classpath or among the application's beans ([PortProviders]), configured by its keys (`wow.kafka.*` for Wow's Kafka
 * transport). The host builds nothing of a broker's own: it takes the transport's ports.
 *
 * - **Transport**: the [TopicTransport] the configured provider opens, closed with the context after the node stopped;
 *   its [TopicProducer], [PartitionedSource] and [TopicAdmin] as beans, unless the application has its own.
 * - **Sink**: [PublishedSinks.topics] over the producer, one subscription per stream the Manifest publishes, each
 *   written to its topic after the transport's `topics.prefix` (`wow.kafka.topics.prefix`), masked by the node's
 *   [StateMasks] (the query side's, which the host declares): its `DISPLAY` values too, unless the stream is declared
 *   revealing and `wow.query.sensitivity.display-shared` is on ([PublicationMasks]). Each record goes to its aggregate's
 *   partition in its log ([LogPartitions]).
 * - **Source**: the [SourceTopics] over the source, the producer and the admin, after the same prefix, with the
 *   transport's `command-intake.enabled`, `ddl` and `topics.partition-refresh-interval` ([TopicTransportOptions], which every
 *   topic transport has): the subscriptions of other contexts' streams read through it, and a saga's commands to
 *   other contexts go through it.
 * - **Warnings**: once the application is ready, what the transport warns about the node's owned topics (command,
 *   receipts and published state topics, [TopicTransport.warnings]), such as one that does not survive the loss of a
 *   broker.
 * - **Offset gaps**: the transport is opened with the node's observers ([TransportConfig.observer]), which it tells of
 *   every read that started past its partition's retention; wow-observability counts them. A check at the start that
 *   fails without refusing it is told the same way, and the node's health lists it ([StartChecks]).
 */
@AutoConfiguration(after = [InMemoryTopicsAutoConfiguration::class])
class TransportAutoConfiguration {
    /** The topic transports and the Sinks of the node: on the classpath, and the application's provider beans. */
    @Bean
    internal fun wowPortProviders(
        beanFactory: ConfigurableListableBeanFactory,
        transports: ObjectProvider<TransportProvider>,
        sinks: ObjectProvider<SinkProvider>,
    ): PortProviders = PortProviders.load(
        beanFactory.beanClassLoader,
        transports.orderedStream().toList(),
        sinks.orderedStream().toList(),
    )

    @Configuration(proxyBeanMethods = false)
    @Conditional(TransportAutoConfiguration.OnTransport::class)
    @InternalWowApi
    class Transport {
        /** The provider of the node's transport and the configuration it opens it from. */
        @Bean
        internal fun wowSelectedTransport(
            providers: PortProviders,
            environment: Environment,
            beanFactory: ConfigurableListableBeanFactory,
            development: ObjectProvider<DevelopmentMode>,
            properties: ObjectProvider<WowProperties>,
        ): SelectedTransport {
            val named = (properties.ifAvailable?.transport ?: TransportSelection.AUTO).trim().lowercase()
                .takeUnless { it == TransportSelection.AUTO }
            val (provider, config) = configNotNull(
                providers.transportConfig(
                    environment,
                    BeanStoreResources(beanFactory, TOPIC_TRANSPORT),
                    development.ifAvailable?.active == true,
                    named,
                ),
                named?.let { "wow.$it" } ?: "wow.<transport>",
                "Configure the transport of a provider: ${providers.transports.keys.joinToString { "wow.$it.*" }}.",
            ) {
                named?.let { "wow.transport is $it, but no transport of that type is configured." }
                    ?: "A transport provider is declared, but no transport is configured."
            }
            logger.info { "The node's topic transport is ${provider.type} (${config.key})." }
            return SelectedTransport(provider, config)
        }

        /** The transport, opened with the node's observers and, for the node's health, its [StartChecks]. */
        @Bean(TOPIC_TRANSPORT, destroyMethod = "close")
        internal fun wowTopicTransport(
            selected: SelectedTransport,
            observers: ObjectProvider<Observer>,
            startChecks: ObjectProvider<StartChecks>,
        ): TopicTransport {
            val config = selected.config
            val base = Observer.of(observers.orderedStream().toList())
            val transportObserver = startChecks.ifAvailable?.observer(base) ?: base
            val observed = TransportConfig.of(
                config.name,
                config.type,
                config.settings.values,
                config.resources,
                config.development,
                transportObserver,
            )
            return PortProviders.configured(config.key) { selected.provider.open(observed) }
        }

        // The transport closes its ports itself: they are not closed again as beans.
        @Bean(destroyMethod = "")
        @ConditionalOnMissingBean(TopicProducer::class)
        @InternalWowApi
        fun wowTopicProducer(transport: TopicTransport): TopicProducer = transport.producer

        @Bean(destroyMethod = "")
        @ConditionalOnMissingBean(PartitionedSource::class)
        @InternalWowApi
        fun wowPartitionedSource(transport: TopicTransport): PartitionedSource = transport.source

        @Bean(destroyMethod = "")
        @ConditionalOnMissingBean(TopicAdmin::class)
        @InternalWowApi
        fun wowTopicAdmin(transport: TopicTransport): TopicAdmin = transport.admin

        @Bean(TRANSPORT_SINKS)
        internal fun wowTransportSinks(
            manifest: Manifest,
            producer: TopicProducer,
            selected: SelectedTransport,
            masks: StateMasks,
            environment: Environment,
            backends: ObjectProvider<HostBackends>,
        ): PublishedSinks = PublishedSinks.topics(
            manifest,
            producer,
            PublicationMasks(masks, QueryProperties.displaySharedOf(environment)),
            LogPartitions.ofPublished(WowProperties.of(environment).log.partitions, manifest, backends),
            selected.topicPrefix,
        )

        @Bean
        @ConditionalOnMissingBean
        internal fun wowSourceTopics(
            source: PartitionedSource,
            producer: TopicProducer,
            admin: TopicAdmin,
            selected: SelectedTransport,
            wow: ObjectProvider<WowProperties>,
        ): SourceTopics = SourceTopics(
            source,
            selected.topicPrefix,
            producer,
            selected.commandIntake,
            admin,
            selected.ddl ?: wow.ifAvailable?.ddl ?: Ddl.AUTO,
            selected.partitionRefreshInterval,
        )

        /** Logs, once the application is ready, what the transport warns about the node's owned topics. */
        @Bean
        internal fun wowTransportWarnings(
            transport: TopicTransport,
            node: ObjectProvider<ServiceNode>,
            topics: ObjectProvider<SourceTopics>,
        ): ApplicationListener<ApplicationReadyEvent> = ApplicationListener {
            val owned = node.ifAvailable?.let { serviceNode ->
                topics.ifAvailable?.let { sourceTopics ->
                    OwnedTopics.of(serviceNode.contexts.keys, serviceNode.topicRequirements, sourceTopics)
                }
            } ?: OwnedTopics.NONE
            runBlocking {
                transport.warnings(
                    commandTopics = owned.commands,
                    receiptsTopics = owned.receipts,
                    publishedTopics = owned.published,
                )
            }.forEach { logger.warn { it } }
        }
    }

    /**
     * Whether `wow.transport` selects a provider's transport ([TransportSelection.PROVIDER]): one a provider on the
     * classpath finds configured under `wow.<type>`, a [TransportProvider] bean of the application, or the type it names.
     */
    internal class OnTransport : SpringBootCondition() {
        override fun getMatchOutcome(context: ConditionContext, metadata: AnnotatedTypeMetadata): ConditionOutcome {
            val selection = TransportSelection.of(context)
            return if (selection == TransportSelection.PROVIDER) {
                ConditionOutcome.match("wow.transport selects a provider's transport")
            } else {
                ConditionOutcome.noMatch("wow.transport selects $selection")
            }
        }
    }

    companion object {
        private val logger = KotlinLogging.logger {}

        /** The name of the transport's [PublishedSinks] bean. */
        const val TRANSPORT_SINKS: String = "wowTransportSinks"

        /** The name of the [TopicTransport] bean, which closes the transport its provider opened. */
        internal const val TOPIC_TRANSPORT: String = "wowTopicTransport"
    }
}

/**
 * The [provider] of the node's topic transport and the [config] it is opened from, whose settings every topic
 * transport has ([TopicTransportOptions]) the host reads for the node's topics.
 */
internal class SelectedTransport(val provider: TransportProvider, val config: TransportConfig) {
    val topicPrefix: String get() = config.settings.option(TopicTransportOptions.TOPIC_PREFIX)

    val commandIntake: Boolean get() = config.settings.option(TopicTransportOptions.COMMAND_INTAKE)

    val partitionRefreshInterval: Duration
        get() = config.settings.option(TopicTransportOptions.PARTITION_REFRESH_INTERVAL)

    /** The transport's `ddl`, null when it sets none. */
    val ddl: Ddl? get() = config.settings.option(TopicTransportOptions.DDL)
}

/**
 * The topics the node's contexts own, partitioned by kind for [TopicTransport.warnings]: [commands], [receipts] (read
 * by the node's own contexts) and [published] (streams they publish). A peer's command topic (present in
 * [ServiceNode.topicRequirements] under `validate`) belongs to none.
 */
internal class OwnedTopics(
    val commands: Set<String>,
    val receipts: Set<String>,
    val published: Set<String>,
) {
    companion object {
        val NONE: OwnedTopics = OwnedTopics(emptySet(), emptySet(), emptySet())

        fun of(
            contexts: Set<String>,
            requirements: List<TopicRequirement>,
            topics: SourceTopics,
        ): OwnedTopics {
            val commands = contexts.mapTo(LinkedHashSet(), topics::commandsOf)
            val receiptsNames = contexts.mapTo(HashSet(), topics::receiptsOf)
            val (receipts, rest) = requirements.filter { it.topic !in commands }.partition { it.topic in receiptsNames }
            return OwnedTopics(
                commands = commands,
                receipts = receipts.mapTo(LinkedHashSet()) { it.topic },
                published = rest.filter { it.count == TopicRequirement.Count.AT_LEAST }
                    .mapTo(LinkedHashSet()) { it.topic },
            )
        }
    }
}
