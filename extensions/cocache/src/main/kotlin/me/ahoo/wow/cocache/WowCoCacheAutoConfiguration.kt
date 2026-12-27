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

package me.ahoo.wow.cocache

import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.read.StateMasks
import me.ahoo.wow.spi.sink.Sink
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.ConfigurationCondition
import org.springframework.context.annotation.Lazy
import org.springframework.core.env.CompositePropertySource
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.Environment
import org.springframework.core.env.PropertySource
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.core.type.AnnotatedTypeMetadata
import org.springframework.format.datetime.standard.DurationFormatterUtils
import java.time.Clock
import java.time.Duration

/**
 * Shares the services' aggregate states through CoCache when the application runs CoCache (it has CoCache's
 * [CacheRuntime] bean, which CoCache's starter gives with `cocache.backend` set). This module lists it in
 * `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`; its ordering (after CoCache's
 * auto-configuration) is in `META-INF/spring-autoconfigure-metadata.properties`, so that it imports no Spring Boot
 * type.
 *
 * - **The readers**: a lazy `StateViewCache<V>` bean of each state view the peer contracts on the class path name
 *   ([StateViewCacheRegistrar]), from the service's [StateViewCaches], whose misses read through the node's
 *   [NodeQueryApi] whenever a [NodeQueryApi] bean is present, falling back to the application's [QueryApi] bean only
 *   when no [NodeQueryApi] exists ([queriesOf]). Its caches are created at startup, through the starter's [CoCacheFactory]
 *   when the application has it, so CoCache's settings (`cocache.defaults.cache.*`,
 *   `cocache.caches.[wow.<context>.<aggregate>].*`) apply to them. They are created at startup even under
 *   `spring.main.lazy-initialization` (`@Lazy(false)`), so the starter's check that every `cocache.caches.[name]`
 *   names a cache, made once the singletons exist, finds them, and a name CoCache refuses fails the start rather than
 *   a first read. (CoCache's `CacheNameContributor` would only relax the check.)
 * - **The owner**: for each aggregate type `wow.cocache.publish` lists, a sink subscription that writes its states
 *   after each commit (`wow.cocache-sink.<aggregate>`, [StateViewSink]), which the node runs beside the application's.
 *   It writes them masked by the node's [StateMasks] (the query side's, which Wow's Spring Boot host declares), as a
 *   read of the owner returns them, so the cache holds no raw `@Sensitive` value. A node that lists types and has
 *   no [StateMasks] bean does not start ([masksOf]).
 */
@Configuration(proxyBeanMethods = false)
@Conditional(WowCoCacheAutoConfiguration.RunsCoCache::class)
class WowCoCacheAutoConfiguration {
    @Bean
    @Lazy(false)
    @InternalWowApi
    fun wowStateViewCaches(
        runtime: CacheRuntime,
        factories: ObjectProvider<CoCacheFactory>,
        beanFactory: ConfigurableListableBeanFactory,
        queries: ObjectProvider<QueryApi>,
        nodeQueries: ObjectProvider<NodeQueryApi>,
    ): StateViewCaches {
        val factory = factories.ifAvailable ?: CoCacheFactory(runtime)
        return StateViewCaches(factory) { queriesOf(queries, nodeQueries) }.apply {
            declare(ContractViews.onClassPath(classLoaderOf(beanFactory)).values)
        }
    }

    @Bean
    @Conditional(Publishes::class)
    @InternalWowApi
    fun wowCoCacheSinks(
        caches: StateViewCaches,
        manifest: Manifest,
        environment: Environment,
        beanFactory: ConfigurableListableBeanFactory,
        clock: ObjectProvider<Clock>,
    ): PublishedSinks {
        val publish = publishOf(environment)
        return sinksOf(
            publish,
            ttlOf(environment),
            manifest,
            ContractViews.onClassPath(classLoaderOf(beanFactory)),
            caches,
            masksOf(publish, beanFactory.getBeanProvider(StateMasks::class.java).ifAvailable),
            clock.ifUnique ?: Clock.systemUTC(),
        )
    }

    /**
     * The query API a miss is read through: the node's [NodeQueryApi] whenever a [NodeQueryApi] bean is present (so
     * the node's own aggregate types are always read through its read authorizer, tenancy, in-process budget and
     * tracing, even if the application marks another [QueryApi] `@Primary`), falling back to the application's
     * [QueryApi] bean only when no [NodeQueryApi] exists (#8036).
     */
    private fun queriesOf(
        queries: ObjectProvider<QueryApi>,
        nodeQueries: ObjectProvider<NodeQueryApi>,
    ): QueryApi = nodeQueries.ifAvailable ?: queries.getObject()

    /**
     * The application runs CoCache: it has CoCache's runtime. Read once the beans are registered, CoCache's
     * auto-configuration before this one.
     */
    internal class RunsCoCache : ConfigurationCondition {
        override fun getConfigurationPhase(): ConfigurationCondition.ConfigurationPhase =
            ConfigurationCondition.ConfigurationPhase.REGISTER_BEAN

        override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean = runsCoCache(context)
    }

    /** The application runs CoCache, and lists the aggregate types whose states it writes. */
    internal class Publishes : ConfigurationCondition {
        override fun getConfigurationPhase(): ConfigurationCondition.ConfigurationPhase =
            ConfigurationCondition.ConfigurationPhase.REGISTER_BEAN

        override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
            runsCoCache(context) && publishOf(context.environment).isNotEmpty()
    }

    companion object {
        /** The processor of the sink subscriptions that write the states: `wow.cocache-sink.<aggregate>`. */
        const val PROCESSOR: String = "wow.cocache-sink"

        /** Registers the `StateViewCache<V>` beans before the others are created. */
        @Bean
        @JvmStatic
        @InternalWowApi
        fun wowStateViewCacheRegistrar(): StateViewCacheRegistrar = StateViewCacheRegistrar()

        /**
         * The aggregate types whose states the service writes: `wow.cocache.publish`, read from the environment since
         * the module imports no Spring Boot, from the highest-precedence property source that defines it (as a YAML
         * list `publish[0]`, ... or a comma-separated value), else [WowCoCacheProperties]' default, its one default.
         */
        internal fun publishOf(environment: Environment): List<String> {
            val configured = if (environment is ConfigurableEnvironment) {
                leafSourcesOf(environment.propertySources).firstNotNullOfOrNull { source ->
                    publishFrom(source, environment)
                }
            } else {
                publishFromEnvironment(environment)
            }
            return configured ?: WowCoCacheProperties().publish
        }

        private fun leafSourcesOf(sources: Iterable<PropertySource<*>>): Sequence<PropertySource<*>> =
            sources.asSequence().flatMap { source ->
                when {
                    // Spring Boot attaches a facade source named `configurationProperties` that aggregates all
                    // underlying sources; skip it so each real source is inspected in precedence order.
                    source.javaClass.simpleName == CONFIGURATION_PROPERTIES_SOURCE -> emptySequence()
                    source is CompositePropertySource -> leafSourcesOf(source.propertySources)
                    else -> sequenceOf(source)
                }
            }

        private fun publishFrom(source: PropertySource<*>, environment: Environment): List<String>? {
            val raw = source.getProperty(WowCoCacheProperties.PUBLISH)
            if (raw != null) {
                return normalizePublish(splitRawValue(environment, raw))
            }
            val listed = generateSequence(0) { it + 1 }
                .map { index -> indexedPublishFrom(source, index) }
                .takeWhile { it != null }
                .mapNotNull { it?.let { value -> resolveValue(environment, value) } }
                .toList()
            return if (listed.isNotEmpty()) normalizePublish(listed) else null
        }

        private fun indexedPublishFrom(source: PropertySource<*>, index: Int): Any? =
            source.getProperty("${WowCoCacheProperties.PUBLISH}[$index]")
                ?: if (source is SystemEnvironmentPropertySource) {
                    source.getProperty("${WowCoCacheProperties.PUBLISH}_$index")
                } else {
                    null
                }

        private fun publishFromEnvironment(environment: Environment): List<String>? {
            val joined = environment.getProperty(WowCoCacheProperties.PUBLISH)
            if (joined != null) {
                return normalizePublish(joined.split(','))
            }
            val listed = generateSequence(0) { it + 1 }
                .map { environment.getProperty("${WowCoCacheProperties.PUBLISH}[$it]") }
                .takeWhile { it != null }
                .filterNotNull()
                .toList()
            return if (listed.isNotEmpty()) normalizePublish(listed) else null
        }

        private fun splitRawValue(environment: Environment, raw: Any): List<String> =
            when (raw) {
                is Collection<*> -> raw.mapNotNull { it?.let { item -> resolveValue(environment, item) } }
                is Array<*> -> raw.mapNotNull { it?.let { item -> resolveValue(environment, item) } }
                else -> resolveValue(environment, raw).split(',')
            }

        private fun resolveValue(environment: Environment, raw: Any): String =
            when (raw) {
                is String -> environment.resolvePlaceholders(raw)
                else -> raw.toString()
            }

        private fun normalizePublish(values: List<String>): List<String> =
            values.map(String::trim).filter(String::isNotEmpty).distinct()

        private const val CONFIGURATION_PROPERTIES_SOURCE = "ConfigurationPropertySourcesPropertySource"

        /**
         * How long the written states live: `wow.cocache.ttl`, as Spring reads a duration (`10m`, `PT10M`), else
         * [WowCoCacheProperties]' default.
         */
        internal fun ttlOf(environment: Environment): Duration {
            val value = environment.getProperty(WowCoCacheProperties.TTL)?.takeIf { it.isNotBlank() }
                ?: return WowCoCacheProperties().ttl
            val ttl = runCatching { DurationFormatterUtils.detectAndParse(value.trim()) }.getOrNull()
            // A text that converted is a duration and is shown; one that did not has any shape, and may hold a
            // credential pasted under the key, so it is not shown (#8723, #8805).
            configCheck(
                ttl != null && ttl > Duration.ZERO,
                WowCoCacheProperties.TTL,
                ttl?.let { value },
                "Give a positive duration, as 10m."
            ) {
                if (ttl == null) {
                    "wow.cocache.ttl is not a duration; the value is not shown, as it may hold a credential."
                } else {
                    "wow.cocache.ttl is $value, not a positive duration."
                }
            }
            return ttl
        }

        /**
         * The sinks of the aggregate types [publish] lists, each writing for [ttl]: each must be one of [manifest]'s,
         * the service's own, and have a view among [views], its api's contract on the class path; the sinks write
         * through [caches], each state masked by [masks]: by the mask [StateMasks.stateMaskOf] gives its type, none
         * for a type whose schema masks and leaves out nothing.
         */
        internal fun sinksOf(
            publish: List<String>,
            ttl: Duration,
            manifest: Manifest,
            views: Map<AggregateType, Class<*>>,
            caches: StateViewCaches,
            masks: StateMasks,
            clock: Clock,
        ): PublishedSinks {
            val sinks = sinksByTypeOf(publish, ttl, manifest, views, caches, masks, clock)
            val streams = sinks.keys.groupBy { it.context }.mapValues { (context, ofContext) ->
                ofContext.map { PublishedManifest(it.name, PublishedManifest.defaultTopic(context, it.name), true) }
            }
            // Each sink masks the states it writes itself, as a read of the owner returns them.
            return PublishedSinks(streams, PROCESSOR, masks = null) { context, stream ->
                sinks.getValue(AggregateType(context, stream.aggregate))
            }
        }

        internal fun sinksByTypeOf(
            publish: List<String>,
            ttl: Duration,
            manifest: Manifest,
            views: Map<AggregateType, Class<*>>,
            caches: StateViewCaches,
            masks: StateMasks,
            clock: Clock,
        ): Map<AggregateType, Sink> {
            val own: Map<AggregateType, StateManifest> = manifest.contexts.flatMap { context ->
                context.aggregates.map { AggregateType(context.name, it.name) to it.state }
            }.toMap()
            val schemas = Schemas(manifest.defs)
            val types = publish.map { name ->
                val type = typeOf(name)
                configCheck(
                    type in own,
                    WowCoCacheProperties.PUBLISH,
                    name,
                    "List an aggregate type this service serves."
                ) {
                    "wow.cocache.publish lists $name, which is no aggregate type of this service."
                }
                configCheck(
                    type in views,
                    WowCoCacheProperties.PUBLISH,
                    name,
                    "Depend on the context's api module, whose contract names the view; a state the contract " +
                        "withholds is not shared.",
                ) { "wow.cocache.publish lists $name, whose state no contract on the class path has a view of." }
                type
            }
            return types.associateWith { type ->
                val state = own.getValue(type)
                // Only a Manifest that records the state's fingerprint was built from its class, and says what it does.
                val sensitivity = state.fingerprint?.let { SchemaPlaces.fingerprintOf(schemas, state.schema) }
                sinkOf(type, views.getValue(type), ttl, caches, masks, clock, state.fingerprint, sensitivity)
            }
        }

        /**
         * The node's [masks], which the sinks of the types [publish] lists write through: a node without them does not
         * start, whatever the types' schemas, so no sink writes a raw `@Sensitive` value that a read masks.
         */
        internal fun masksOf(publish: List<String>, masks: StateMasks?): StateMasks {
            configCheck(
                masks != null,
                WowCoCacheProperties.PUBLISH,
                publish.joinToString(","),
                "Run the node with Wow's query side, whose PayloadMasks is the node's ${StateMasks::class.java.name} " +
                    "bean, or declare one.",
            ) {
                "wow.cocache.publish lists ${publish.joinToString()}, and the node has no " +
                    "${StateMasks::class.java.name} bean to mask their states by: the cache would hold the raw " +
                    "@Sensitive values a read masks."
            }
            return masks
        }

        private fun typeOf(name: String): AggregateType {
            val context = name.substringBefore('.', "")
            val aggregate = name.substringAfter('.')
            configCheck(
                context.isNotEmpty() && aggregate.isNotEmpty() && '.' !in aggregate,
                WowCoCacheProperties.PUBLISH,
                name,
                "Name each as <context>.<aggregate>.",
            ) { "wow.cocache.publish lists $name, not an aggregate type's qualified name." }
            return AggregateType(context, aggregate)
        }

        /**
         * The sink of [type]'s states, written for [ttl] through [caches] as the view [viewType], each masked by the
         * mask [masks] give [type], none when its schema masks and leaves out nothing. When [schemaFingerprint] is
         * given, records whose state carries a different fingerprint are evicted rather than masked with stale rules;
         * so are those that tell another [sensitivityFingerprint] than the one given, and all of them while an owner of
         * another one writes the cache.
         */
        internal fun <V : Any> sinkOf(
            type: AggregateType,
            viewType: Class<V>,
            ttl: Duration,
            caches: StateViewCaches,
            masks: StateMasks,
            clock: Clock,
            schemaFingerprint: String? = null,
            sensitivityFingerprint: String? = null,
        ): Sink = StateViewSink(
            viewType,
            caches.writerOf(viewType, ttl),
            masks.stateMaskOf(type, revealsDisplay = false),
            clock,
            schemaFingerprint,
            sensitivityFingerprint,
        )

        private fun classLoaderOf(beans: ConfigurableListableBeanFactory): ClassLoader =
            beans.beanClassLoader ?: WowCoCacheAutoConfiguration::class.java.classLoader

        private fun runsCoCache(context: ConditionContext): Boolean =
            context.beanFactory?.getBeanNamesForType(CacheRuntime::class.java, true, false).orEmpty().isNotEmpty()
    }
}
