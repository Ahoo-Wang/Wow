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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spi.transport.TopicTransportOptions
import me.ahoo.wow.spi.transport.TransportConfig
import me.ahoo.wow.spi.transport.TransportProvider
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.annotation.ConditionContext
import org.springframework.core.env.Environment

/**
 * The node's topic transport, as `wow.transport` selects it (derived, the key an override):
 *
 * - [PROVIDER]: `auto` with a transport a provider on the classpath finds configured, or a [TransportProvider] bean of
 *   the application; `kafka` or another provider's type names it.
 * - [MEMORY]: `memory`, or `auto` without a configured transport in development ([DevelopmentMode]): the topics are in
 *   the node's JVM ([InMemoryTopicsAutoConfiguration]).
 * - [NONE]: `none`, or `auto` without a configured transport outside development: no topics, whatever is configured
 *   (a blank `wow.kafka.bootstrap-servers` in development is no `none`: it falls back to the topics in the JVM). A node
 *   whose Manifest needs topics refuses to start then ([TransportNeeds]).
 */
@InternalWowApi
enum class TransportSelection {
    PROVIDER,
    MEMORY,
    NONE,
    ;

    @InternalWowApi
    companion object {
        /** The value of `wow.transport` that derives the transport. */
        const val AUTO: String = "auto"

        /** The value of `wow.transport` that keeps the topics in the JVM. */
        const val MEMORY_TYPE: String = "memory"

        /** The value of `wow.transport` that gives the node no topics at all. */
        const val NONE_TYPE: String = "none"

        /** The selection of [context], a condition's: the environment, the classpath's providers and the beans. */
        fun of(context: ConditionContext): TransportSelection {
            val beanFactory = context.beanFactory
            val beans = beanFactory?.getBeanNamesForType(TransportProvider::class.java, true, false).orEmpty()
            val resources = beanFactory?.let(::ConditionStoreResources) ?: StoreResources.NONE
            return of(context.environment, PortProviders.load(context.classLoader), beans.isNotEmpty(), resources)
        }

        /** The selection of [environment], with [providers] on the classpath, [beans] and [resources] of the application's. */
        internal fun of(
            environment: Environment,
            providers: PortProviders,
            beans: Boolean,
            resources: StoreResources = StoreResources.NONE,
        ): TransportSelection {
            val properties = WowProperties.of(environment)
            return when (properties.transport.trim().lowercase()) {
                MEMORY_TYPE -> MEMORY
                NONE_TYPE -> NONE
                AUTO, "" -> when {
                    beans || configured(environment, providers, resources).isNotEmpty() -> PROVIDER
                    DevelopmentMode.of(properties, environment).active -> MEMORY
                    else -> NONE
                }

                else -> PROVIDER
            }
        }

        /** The types of the transports of [providers] that [environment] and [resources] make available. */
        internal fun configured(
            environment: Environment,
            providers: PortProviders,
            resources: StoreResources = StoreResources.NONE,
        ): List<String> =
            providers.transports.values.filter { provider ->
                provider.available(
                    TransportConfig.of(
                        provider.type,
                        provider.type,
                        PortProviders.bound(environment, "wow.${provider.type}", TopicTransportOptions.of(provider)),
                        resources,
                    )
                )
            }.map { it.type }

        /** Bean presence over [beanFactory] during condition evaluation, without eagerly initializing factory beans. */
        internal fun resourcesOf(beanFactory: ConfigurableListableBeanFactory): StoreResources =
            ConditionStoreResources(beanFactory)

        /**
         * Bean presence during condition evaluation without eagerly initializing factory beans
         * (`allowEagerInit = false`), matching Spring Boot's bean conditions.
         */
        private class ConditionStoreResources(
            private val beanFactory: ConfigurableListableBeanFactory,
        ) : StoreResources {
            override fun has(type: Class<*>): Boolean =
                beanFactory.getBeanNamesForType(type, true, false).isNotEmpty()

            override fun <T : Any> resource(type: Class<T>, name: String?, key: String): T = error(
                "ConditionStoreResources checks bean presence only; do not resolve ${type.name} from available()."
            )
        }
    }
}

/**
 * What needs a topic transport in a node without one ([TransportSelection.NONE]), in words: its aggregate types routed
 * through Kafka (`wow.aggregates.[..].routing=topic`), its failure ledger published to the ops context
 * (`wow.ops.publish.enabled`), and the command intake (a transport's `command-intake.enabled`, [intake]). A sourced subscription or a
 * saga's commands to another context need it too, which the node itself refuses when it is built.
 *
 * The streams its contexts publish are no need: every aggregate is published by default, so a
 * published stream says nothing of whether anyone reads it. A node without a transport publishes none of them, and
 * says so once ([unpublished], [check]).
 */
@InternalWowApi
object TransportNeeds {
    private val logger = KotlinLogging.logger {}

    /**
     * What needs a transport in a node with the settings given; empty for none.
     * [ledger] is whether the failure ledger is published whatever the node finds (`wow.ops.publish.enabled=true`):
     * `auto`, which publishes only while a transport has the ops context's command topic, is no need.
     */
    fun of(topicRouted: Set<AggregateType>, ledger: Boolean, intake: Collection<String>): List<String> = buildList {
        if (topicRouted.isNotEmpty()) add("it routes ${topicRouted.joinToString()} through Kafka")
        if (ledger) add("it publishes its failure ledger (wow.ops.publish.enabled=true)")
        if (intake.isNotEmpty()) add("it takes commands from its command topics (${intake.joinToString()})")
    }

    /**
     * The keys that switch the command intake on in [environment]: `wow.<type>.command-intake.enabled` of each
     * transport type of [types] it sets to `true` ([TopicTransportOptions.COMMAND_INTAKE]), read through Spring's
     * relaxed binding as [PortProviders.bound] reads the transport's options.
     */
    fun intake(environment: Environment, types: Collection<String>): List<String> {
        val binder = Binder.get(environment)
        return types.map { "wow.$it.${TopicTransportOptions.COMMAND_INTAKE.key}" }.filter { key ->
            binder.bind(key, String::class.java).orElse(null)
                ?.let { TopicTransportOptions.COMMAND_INTAKE.parse(it, key) } == true
        }
    }

    /** The streams the contexts of [manifest] among [contexts] publish, `context.aggregate`, in the Manifest's order. */
    fun unpublished(manifest: Manifest, contexts: Set<String>): List<String> =
        manifest.contexts.filter { it.name in contexts }
            .flatMap { context -> context.published.map { "${context.name}.${it.aggregate}" } }

    /**
     * Refuses a node without a transport whose [needs] are not empty. Otherwise logs once that it runs without one: the
     * streams it then does not publish ([unpublished]), and how to publish them, or that it needs none.
     */
    fun check(needs: List<String>, transport: String, unpublished: List<String> = emptyList()) {
        if (needs.isEmpty()) {
            if (unpublished.isEmpty()) {
                logger.info { "This service needs no topic transport: it publishes no stream and takes no topic." }
            } else {
                logger.info {
                    "This service runs without a topic transport, so it does not publish its streams $unpublished. " +
                        "To publish them, configure Kafka (wow.kafka.bootstrap-servers) or another transport provider."
                }
            }
            return
        }
        val none = transport.trim().equals(TransportSelection.NONE_TYPE, ignoreCase = true)
        throw WowConfigurationException(
            "wow.transport",
            transport,
            if (none) {
                "wow.transport is none, but the service needs a topic transport: ${needs.joinToString("; ")}."
            } else {
                "The service needs a topic transport, but none is configured: ${needs.joinToString("; ")}."
            },
            if (none) {
                "Set wow.transport to auto, memory (development) or a transport provider's type, or drop what needs it."
            } else {
                "Configure Kafka (wow.kafka.bootstrap-servers) or another transport provider, or drop what needs it. " +
                    "A node in development keeps its topics in its JVM instead (wow.dev-profiles)."
            },
        )
    }
}
