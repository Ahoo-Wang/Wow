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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runInterruptible
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.runtime.health.ComponentHealth
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.StartChecks
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.spi.Closing
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkConfig
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.sink.StreamSinks
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.WowPropertiesConfiguration
import me.ahoo.wow.spring.boot.node.AggregateProperties
import me.ahoo.wow.spring.boot.node.NodeIdentity
import me.ahoo.wow.spring.boot.node.WowLifecycles
import me.ahoo.wow.spring.boot.observability.NodeReadinessPart
import me.ahoo.wow.spring.boot.query.HostEventStores
import me.ahoo.wow.spring.boot.store.BeanStoreResources
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.spring.boot.store.storeKey
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The Sinks of the streams the service publishes: those the [me.ahoo.wow.spi.sink]
 * providers on the classpath or among the application's beans find configured ([PortProviders]), the ClickHouse Sink by
 * `wow.clickhouse.sink.enabled=true` alone, over the application's ClickHouse client when it has one, else one of
 * `wow.clickhouse.endpoint`. Each is one subscription per published
 * stream, named `<processor>.<aggregate>`, which the node takes with its subscription factories ([ProvidedSinks]).
 *
 * A Sink that writes into one of the node's stores starts by itself, with no key of its own: for each store
 * that an aggregate type's `wow.aggregates.[<context>.<aggregate>].query.events.store` names, a provider of the
 * store's type (Wow's Elasticsearch event search Sink) writes exactly those types' streams into it, so that store
 * serves their `events` queries ([storeSinkConfigs]).
 * Any Sink also reads each aggregate type's `wow.aggregates.[<context>.<aggregate>].sinks.<type>.*`, and is opened with
 * the node's observers and, for the node's health, its [StartChecks] ([SinkConfig.observer]).
 *
 * A Sink that fails to open fails the startup, and the Sinks opened before it are closed, as the stores are.
 */
@AutoConfiguration(after = [WowAutoConfiguration::class, TransportAutoConfiguration::class])
@Import(WowPropertiesConfiguration::class)
class SinkAutoConfiguration {
    @Bean(PROVIDED_SINKS, destroyMethod = "close")
    internal fun wowProvidedSinks(
        providers: PortProviders,
        environment: Environment,
        beanFactory: ConfigurableListableBeanFactory,
        manifest: Manifest,
        properties: ObjectProvider<WowProperties>,
        backends: ObjectProvider<HostBackends>,
        observers: ObjectProvider<Observer>,
        startChecks: ObjectProvider<StartChecks>,
    ): ProvidedSinks {
        val wow = properties.ifAvailable
        checkAggregateSinks(providers.sinks, wow?.aggregates.orEmpty())
        val resources = BeanStoreResources(beanFactory, PROVIDED_SINKS)
        val base = Observer.of(observers.orderedStream().toList())
        val sinkObserver = startChecks.ifAvailable?.observer(base) ?: base
        val configs = providers.sinkConfigs(environment, resources, sinkObserver) { type ->
            mapOf(DDL to (wow?.ddl ?: Ddl.AUTO).name.lowercase()) + aggregateOptions(type, wow?.aggregates.orEmpty())
        } + storeSinkConfigs(providers, wow, backends.ifAvailable, resources, sinkObserver)
        val published = PublishedSinks.publishedOf(manifest)
        // Each Sink recorded as it is opened: one failing to open closes those opened before it ([Closing]).
        val opened = ArrayList<StreamSinks>()
        return Closing.onFailure(opened) {
            val targets = ArrayList<SinkPreparationTarget>()
            val processors = HashMap<Pair<AggregateType, String>, String>()
            ProvidedSinks(
                configs.map { (provider, config) ->
                    val streams = config.streams?.let(::streamsOf) ?: published
                    logger.info {
                        "The node writes ${config.streams ?: "its published streams"} to the Sink ${provider.type} " +
                            "(${config.key})."
                    }
                    val sinks = PortProviders.configured(config.key) { provider.open(config) }.also(opened::add)
                    // A store's key as it is written, which brackets a dotted name; the config's own does not.
                    val key = config.store?.let { storeKey(it.name) } ?: config.key
                    streams.forEach { (context, contextStreams) ->
                        contextStreams.forEach { stream ->
                            processors[AggregateType(context, stream.aggregate) to provider.type] = sinks.processor
                            targets += SinkPreparationTarget("${sinks.processor}.$context.${stream.aggregate}", key) {
                                sinks.sinkOf(context, stream.aggregate)
                            }
                        }
                    }
                    // A Sink writes into a store of the owner's, which masks what a read of it returns: as committed.
                    sinks to PublishedSinks(streams, sinks.processor, masks = null) { context, stream ->
                        sinks.sinkOf(context, stream.aggregate)
                    }
                },
                targets,
                processors,
            )
        }
    }

    @Bean
    internal fun wowSinkCheckpoints(
        backends: ObjectProvider<HostBackends>,
        identity: ObjectProvider<NodeIdentity>,
        providedSinks: ObjectProvider<ProvidedSinks>,
        properties: ObjectProvider<WowProperties>,
    ): SinkCheckpoints = HostSinkCheckpoints(backends, identity, providedSinks, properties)

    @Bean
    internal fun wowSinkStartupCheck(providedSinks: ProvidedSinks): SinkStartupCheck =
        SinkStartupCheck(providedSinks.targets)

    @Bean
    @ConditionalOnBean(ServiceNode::class)
    internal fun wowSinkPreparationLifecycle(
        providedSinks: ProvidedSinks,
        node: ServiceNode,
    ): SinkPreparationLifecycle = SinkPreparationLifecycle(providedSinks.targets, launch = node::launchWorker)

    @Bean
    @ConditionalOnBean(SinkPreparationLifecycle::class)
    internal fun wowSinksReadiness(lifecycle: SinkPreparationLifecycle): NodeReadinessPart? =
        lifecycle.takeIf { it.hasTargets }?.let { NodeReadinessPart(it::readiness) }

    internal companion object {
        private val logger = KotlinLogging.logger {}

        /** The name of the [ProvidedSinks] bean, which closes the Sinks the providers opened. */
        private const val PROVIDED_SINKS = "wowProvidedSinks"

        /**
         * The Sinks that write into a store of the node: for each store of [backends] that an aggregate type's
         * `query.events.store` names ([HostEventStores]) and whose type a Sink provider of [providers] has, one Sink of
         * exactly those types, over the opened store; a provider that finds it unavailable opens none.
         */
        fun storeSinkConfigs(
            providers: PortProviders,
            wow: WowProperties?,
            backends: HostBackends?,
            resources: StoreResources,
            observer: Observer = Observer.NONE,
        ): List<Pair<SinkProvider, SinkConfig>> {
            backends ?: return emptyList()
            return HostEventStores.configured(wow, backends.stores.keys).entries
                .groupBy({ it.value }, { it.key })
                .mapNotNull { (name, types) ->
                    val store = backends.stores.getValue(name)
                    val provider = providers.sinks[store.type] ?: return@mapNotNull null
                    val config =
                        SinkConfig.of("stores.$name", store.type, emptyMap(), resources, types.toSet(), store, observer)
                    (provider to config).takeIf { PortProviders.configured(config.key) { provider.available(config) } }
                }
        }

        /** [types] as the streams of a Sink, by context: each with its events alone, the state not needed. */
        fun streamsOf(types: Set<AggregateType>): Map<String, List<PublishedManifest>> =
            types.groupBy { it.context }.mapValues { (context, ofContext) ->
                ofContext.map { PublishedManifest(it.name, PublishedManifest.defaultTopic(context, it.name), false) }
            }

        /**
         * The per-aggregate settings of the Sinks of [type] under `wow.aggregates.[<context>.<aggregate>].sinks.<type>.*`,
         * forwarded to that Sink provider as `aggregates.<context>.<aggregate>.<option>`.
         */
        fun aggregateOptions(type: String, aggregates: Map<String, AggregateProperties>): Map<String, String> =
            buildMap {
                aggregates.forEach { (key, aggregate) ->
                    aggregate.sinks[type].orEmpty().forEach { (option, value) ->
                        if (option.isNotBlank() && value.isNotBlank()) {
                            put("aggregates.$key.$option", value)
                        }
                    }
                }
            }

        /**
         * Refuses the startup for a per-aggregate Sink setting nothing reads (#9806): under
         * `wow.aggregates.[<context>.<aggregate>].sinks.<type>.<key>`, a type no Sink provider of the node has, or a
         * key its provider does not declare ([SinkProvider.aggregateOptions]). It would otherwise be dropped, as a
         * misspelt `history.enabled=false` that leaves the history written.
         */
        fun checkAggregateSinks(providers: Map<String, SinkProvider>, aggregates: Map<String, AggregateProperties>) {
            aggregates.forEach { (aggregate, properties) ->
                properties.sinks.forEach { (type, settings) ->
                    val prefix = "wow.aggregates.[$aggregate].sinks.$type"
                    val provider = providers[type]
                    configCheck(
                        provider != null,
                        prefix,
                        settings.keys.sorted(),
                        "Name one of the node's Sinks (${providers.keys.sorted().joinToString().ifEmpty { "none" }}), " +
                            "or add the module of that Sink.",
                    ) { "No Sink of this node is of the type $type, so nothing reads $prefix." }
                    // A Sink that reads them through its `aggregates` map and declares none, as before #9806, is
                    // given every key there unchecked.
                    val delivered = provider.options.any {
                        it.isMap && it.key == AGGREGATES_OPTION && it.scope == ProviderOption.Scope.INSTANCE
                    }
                    if (provider.aggregateOptions.isEmpty() && delivered) {
                        return@forEach
                    }
                    // Declared settings the host could not deliver would be dropped, as #9806's misspellings were.
                    configCheck(
                        provider.aggregateOptions.isEmpty() || delivered,
                        prefix,
                        null,
                        "Declare the instance-scope map option `$AGGREGATES_OPTION` in the Sink's options.",
                    ) { "The Sink $type declares settings of an aggregate type but no option the host gives them to." }
                    val declared = provider.aggregateOptions.associateBy { it.key }
                    settings.keys.sorted().forEach { key ->
                        val option = declared[key]
                        // Its value is not printed: a misspelt key may hold a secret.
                        configCheck(
                            option != null,
                            "$prefix.$key",
                            null,
                            "Fix its spelling: the Sink $type reads ${
                                declared.keys.sorted().joinToString().ifEmpty { "no setting" }
                            } of an aggregate type.",
                        ) { "The Sink $type reads no setting $key of an aggregate type." }
                        // A declared setting is read at start, and refused under the key it was written at.
                        settings[key]?.takeIf { it.isNotBlank() }?.let { option.parse(it, "$prefix.$key") }
                    }
                }
            }
        }

        /** The map option under which a Sink provider is given its per-aggregate settings. */
        private const val AGGREGATES_OPTION = "aggregates"

        /** The option of a Sink's DDL, `wow.ddl` unless `wow.<type>.ddl` sets its own. */
        private const val DDL = "ddl"
    }
}

/**
 * The Sinks the node's providers opened, each its subscriptions' factory; closed in reverse order of opening
 * ([Closing.inReverse]) when the context closes (#8039).
 */
@InternalWowApi
class ProvidedSinks internal constructor(
    private val opened: List<Pair<StreamSinks, PublishedSinks>>,
    internal val targets: List<SinkPreparationTarget> = emptyList(),
    private val processors: Map<Pair<AggregateType, String>, String> = emptyMap(),
) : AutoCloseable {
    /** Each Sink's published streams, as the node takes them. */
    val sinks: List<PublishedSinks> get() = opened.map { it.second }

    /** The processor name of the sink of [sinkType] writing [type] on this node, or `null` when none runs. */
    internal fun processorOf(type: AggregateType, sinkType: String): String? = processors[type to sinkType]

    /** All sink subscription names writing [type] on this node (`<processor>.<aggregate>`). */
    internal fun subscriptionsOf(type: AggregateType): List<String> =
        processors.entries.mapNotNull { (key, processor) ->
            if (key.first == type) "$processor.${type.name}" else null
        }

    /** Closes the opened Sinks, each once, in reverse order of opening ([Closing.inReverse]). */
    override fun close() {
        Closing.inReverse(opened.map { it.first })
    }
}

/**
 * Host [SinkCheckpoints] implementation resolved lazily via [ObjectProvider] so stores, sinks and dataset bindings can
 * look up checkpoints and sink configuration without circular bean dependencies.
 */
internal class HostSinkCheckpoints(
    private val backends: ObjectProvider<HostBackends>,
    private val identity: ObjectProvider<NodeIdentity>,
    private val providedSinks: ObjectProvider<ProvidedSinks>,
    private val properties: ObjectProvider<WowProperties>,
) : SinkCheckpoints {
    override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean {
        val hostBackends = checkNotNull(backends.ifAvailable) {
            "HostBackends is required to inspect sink checkpoints for $type ($processor)."
        }
        val service = checkNotNull(identity.ifAvailable?.service) {
            "NodeIdentity is required to inspect sink checkpoints for $type ($processor)."
        }
        val contextBackends = checkNotNull(hostBackends.contexts[type.context]) {
            "No opened backends for context [${type.context}] to inspect sink checkpoints for $type ($processor)."
        }
        val logGroup = contextBackends.groups.firstOrNull { type in it.types }
        val checkpoints = logGroup?.checkpoints ?: contextBackends.checkpoints
        // Each log group keeps its checkpoints under the context's name, in its own store (#11118).
        val group = CheckpointGroup.of(LeaseGroup.of(service, type.context))
        val subscription = "$processor.${type.name}"
        return checkpoints.list(group, subscription).any { it.position > 0L }
    }

    override fun processorOf(type: AggregateType, sinkType: String): String? =
        providedSinks.ifAvailable?.processorOf(type, sinkType)

    override fun settingOf(type: AggregateType, sinkType: String, key: String): String? =
        properties.ifAvailable?.aggregates?.get("${type.context}.${type.name}")
            ?.sinks?.get(sinkType)?.get(key)?.trim()?.takeIf { it.isNotEmpty() }

    override suspend fun holds(ref: AggregateRef, version: Int, commandId: String, commitTime: Long): Boolean {
        val hostBackends = checkNotNull(backends.ifAvailable) {
            "HostBackends is required to verify log history for $ref@$version."
        }
        val contextBackends = checkNotNull(hostBackends.contexts[ref.type.context]) {
            "No opened backends for context [${ref.type.context}] to verify log history for $ref@$version."
        }
        val logGroup = contextBackends.groups.firstOrNull { ref.type in it.types }
        val log = logGroup?.log ?: contextBackends.log
        val stream = log.read(ref, version, version).firstOrNull() ?: return false
        return stream.commandId == commandId && stream.commitTime == commitTime
    }
}

/**
 * One Sink the host checks as it starts ([SinkStartupCheck]) and then prepares ([SinkPreparationLifecycle]): [name] is
 * its subscription with its context, [key] the configuration key of its destination, [name] itself when it has none.
 */
internal class SinkPreparationTarget(val name: String, val key: String = name, open: () -> Sink) {
    private val opened: Sink by lazy(open)

    /** The Sink, opened once for both: a failure to open it is thrown, and the next call tries again. */
    fun sink(): Sink = opened
}

/**
 * Eagerly prepares every [PreparableSink] opened by [SinkAutoConfiguration] when the host starts, so warehouse tables
 * and `wow_catalog` metadata are created/validated and recorded even for idle aggregates that receive no new events.
 *
 * Runs asynchronously via the node's background worker launcher (`ServiceNode.launchWorker`), cancelled cleanly on
 * [stop]: any target that fails resolution, fails preparation, or reports [PreparableSink.prepared] as `false` is
 * retried with exponential backoff until settled (beside its subscription's preparation gate, which retries before
 * taking entries or saving a checkpoint), and surfaced in readiness as `DEGRADED`. Fatal JVM errors and uncaught
 * non-`Exception` errors escape to the node worker launcher and mark node liveness `DOWN`.
 */
@InternalWowApi
class SinkPreparationLifecycle internal constructor(
    private val targets: List<SinkPreparationTarget>,
    private val launch: (loop: String, round: suspend () -> Boolean) -> Job,
    private val initialBackoff: Duration = DEFAULT_INITIAL_BACKOFF,
    private val maxBackoff: Duration = DEFAULT_MAX_BACKOFF,
) : SmartLifecycle {
    private val states: List<TargetState> = targets.map(::TargetState)

    @Volatile
    private var running = false

    @Volatile
    private var job: Job? = null

    /** Whether the host configured any sinks for this node. */
    val hasTargets: Boolean get() = targets.isNotEmpty()

    override fun start() {
        if (running) return
        running = true
        if (states.isEmpty()) return
        var backoff = initialBackoff
        job = launch(WORKER) {
            val more = prepareAll()
            if (more) {
                delay(backoff)
                backoff = minOf(backoff * 2, maxBackoff)
            }
            more
        }
    }

    /**
     * Runs one pass over every unsettled target, returning `true` when at least one target still requires another
     * retry.
     */
    internal suspend fun prepareAll(): Boolean {
        for (state in states) {
            if (state.done) continue
            val sink = resolve(state) ?: continue
            if (sink !is PreparableSink) {
                state.done = true
                continue
            }
            prepare(state, sink)
        }
        return states.any { !it.done }
    }

    private suspend fun resolve(state: TargetState): Sink? {
        state.resolved?.let { return it }
        return try {
            runInterruptible(VirtualThreads.dispatcher) { state.target.sink() }.also {
                state.resolved = it
                state.failure = null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Startup sink resolution degrades gracefully and retries.
            failure: Exception,
        ) {
            Fatals.fatalIn(failure)?.let { throw it }
            recordFailure(state, failure, "Startup resolution")
            null
        }
    }

    private suspend fun prepare(state: TargetState, sink: PreparableSink) {
        try {
            if (!state.attempted) {
                sink.prepare()
                state.attempted = true
            } else {
                sink.retryPreparation()
            }
            state.failure = null
            state.done = sink.prepared
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Startup sink preparation degrades gracefully and retries.
            failure: Exception,
        ) {
            Fatals.fatalIn(failure)?.let { throw it }
            recordFailure(state, failure, "Startup preparation")
            state.done = false
        }
    }

    private fun recordFailure(state: TargetState, failure: Exception, phase: String) {
        val failureClass = failure.javaClass.name
        if (failureClass != state.failure) {
            logger.warn(failure) {
                "$phase of sink ${state.target.name} failed; " +
                    "it will retry in the background and its subscription will retry preparation."
            }
        }
        state.failure = failureClass
    }

    /**
     * Preparation health of the node's sinks for [NodeReadinessPart]: `DEGRADED` (never `DOWN`) while any sink failed
     * preparation or has unsettled catalog rows, `UP` otherwise. Reads only recorded state and never calls a store.
     */
    fun readiness(): ComponentHealth {
        val degraded = states.mapNotNull { state ->
            val details = state.preparationDetails()
            details.takeIf { it.isNotEmpty() }?.let { ComponentHealth(state.target.name, HealthStatus.DEGRADED, it) }
        }
        val status = if (degraded.isEmpty()) HealthStatus.UP else HealthStatus.DEGRADED
        return ComponentHealth(SINKS, status, components = degraded)
    }

    /**
     * Overall health of the node's sinks for `/actuator/health/wow`: `DEGRADED` (never `DOWN`) while any sink has
     * unsettled preparation or non-readiness health issues (such as a superseded flat view lacking columns), `UP`
     * otherwise.
     */
    fun health(): ComponentHealth {
        val degraded = states.mapNotNull { state ->
            val details = state.healthDetails()
            details.takeIf { it.isNotEmpty() }?.let { ComponentHealth(state.target.name, HealthStatus.DEGRADED, it) }
        }
        val status = if (degraded.isEmpty()) HealthStatus.UP else HealthStatus.DEGRADED
        return ComponentHealth(SINKS, status, components = degraded)
    }

    internal suspend fun awaitPrepared() {
        job?.join()
    }

    override fun stop() {
        running = false
        job?.cancel()
    }

    override fun isRunning(): Boolean = running

    override fun getPhase(): Int = WowLifecycles.SINK_PREPARATION_PHASE

    private class TargetState(val target: SinkPreparationTarget) {
        @Volatile
        var resolved: Sink? = null

        @Volatile
        var attempted: Boolean = false

        @Volatile
        var done: Boolean = false

        @Volatile
        var failure: String? = null

        fun preparationDetails(): Map<String, Any?> {
            val sink = resolved
            val details = LinkedHashMap<String, Any?>()
            failure?.let { details["error"] = it }
            if (sink is PreparableSink) {
                details += sink.preparationIssues()
            }
            return details
        }

        fun healthDetails(): Map<String, Any?> {
            val details = LinkedHashMap(preparationDetails())
            val sink = resolved
            if (sink is PreparableSink) {
                details += sink.healthIssues()
            }
            return details
        }
    }

    internal companion object {
        const val SINKS: String = "sinks"
        const val WORKER: String = "sink preparation"
        val DEFAULT_INITIAL_BACKOFF: Duration = 500.milliseconds
        val DEFAULT_MAX_BACKOFF: Duration = 30.seconds
        val logger = KotlinLogging.logger {}
    }
}
