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

package me.ahoo.wow.spring.boot.node

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.Port
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.ops.WebhookNotifier
import me.ahoo.wow.kernel.ContextQueries
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.access.EventsSource
import me.ahoo.wow.runtime.access.EventsSources
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommandTransformer
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.runtime.store.StoreLayout
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.config.configNotNull
import me.ahoo.wow.spi.id.AggregateIdGenerator
import me.ahoo.wow.spi.id.AggregateIdGeneratorSource
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.FailureClassifier
import me.ahoo.wow.spi.subscription.FailureDescriber
import me.ahoo.wow.spi.transport.TransportProvider
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.WowAutoConfiguration.Companion.PEER_HTTP_CLIENT
import me.ahoo.wow.spring.boot.WowAutoConfiguration.Companion.WOW_AGGREGATE_ID_GENERATOR
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.http.NodeInternalPort
import me.ahoo.wow.spring.boot.http.PeerEndpoints
import me.ahoo.wow.spring.boot.node.NodeAdmission.Companion.aggregateIdGenerators
import me.ahoo.wow.spring.boot.node.NodeAdmission.Companion.idGeneratorLookup
import me.ahoo.wow.spring.boot.node.NodeAdmission.Companion.tenants
import me.ahoo.wow.spring.boot.node.NodeAdmission.Companion.writePolicies
import me.ahoo.wow.spring.boot.query.EventQueryBackend
import me.ahoo.wow.spring.boot.query.QueryAutoConfiguration
import me.ahoo.wow.spring.boot.query.QueryStateProperties
import me.ahoo.wow.spring.boot.security.CoSecAuthorizerSwitch
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.spring.boot.transport.PortProviders
import me.ahoo.wow.spring.boot.transport.PortProviders.Companion.configured
import me.ahoo.wow.spring.boot.transport.ProvidedSinks
import me.ahoo.wow.spring.boot.transport.TransportNeeds
import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.availability.ApplicationAvailability
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.net.URI
import java.net.http.HttpClient
import java.time.Clock
import kotlin.time.toKotlinDuration

/**
 * The node itself: the [ServiceNode] assembled from what the node is made of (its models, its stores, its admission, its
 * peers and its ports) with the application's subscriptions, sinks, listeners and observers; its lifecycle
 * ([ServiceNodeLifecycle]), its command gateway, the state reads over its contexts ([StateReads]), and the webhook it
 * tells of its parked entries ([WebhookNotifier]). Imported by [WowAutoConfiguration], whose order and conditions it
 * shares.
 */
@Configuration(proxyBeanMethods = false)
internal class NodeService {
    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowQueryStateProperties(environment: Environment): QueryStateProperties =
        QueryStateProperties.of(environment)

    @Bean
    @ConditionalOnMissingBean
    // One parameter per part of the node, each a bean the application may replace, and one line per option.
    @Suppress("LongMethod")
    @InternalWowApi
    fun wowServiceNode(
        properties: WowProperties,
        environment: Environment,
        identity: NodeIdentity,
        models: WowModels,
        manifest: Manifest,
        contracts: ContractDirectory,
        backends: HostBackends,
        dependencies: Dependencies,
        channel: ClusterChannel,
        signals: SignalSender,
        globalIds: GlobalIdGenerator,
        @Qualifier(WOW_AGGREGATE_ID_GENERATOR) aggregateIds: AggregateIdGenerator,
        idSources: ObjectProvider<AggregateIdGeneratorSource>,
        beanFactory: ConfigurableListableBeanFactory,
        authorizers: ObjectProvider<CommandAuthorizer>,
        transformers: ObjectProvider<CommandTransformer>,
        validators: ObjectProvider<CommandValidator>,
        subscriptions: ObjectProvider<SubscriptionFactory>,
        sinks: ObjectProvider<PublishedSinks>,
        providedSinks: ObjectProvider<ProvidedSinks>,
        listeners: ObjectProvider<ServiceNodeListener>,
        topics: ObjectProvider<SourceTopics>,
        transports: ObjectProvider<TransportProvider>,
        notifiers: ObjectProvider<ParkedNotifier>,
        observers: ObjectProvider<Observer>,
        callers: ObjectProvider<CommandCaller>,
        classifiers: ObjectProvider<FailureClassifier>,
        describers: ObjectProvider<FailureDescriber>,
        queries: ObjectProvider<ContextQueries>,
        access: ObjectProvider<AccessPolicy<*>>,
        clock: Clock,
        replayGates: ObjectProvider<ReplayGate>,
        customizer: ObjectProvider<NodeOptionsCustomizer>,
        reserved: ObjectProvider<ReservedTargets>,
        platformRoles: ObjectProvider<PlatformRoles>,
        callPermits: ObjectProvider<CallPermits>,
    ): ServiceNode {
        checkShutdownTimeout(environment)
        CoSecAuthorizerSwitch.check(properties, environment, beanFactory)
        val sourceTopics = topics.ifAvailable
        if (sourceTopics == null) {
            val contexts = models.models.mapTo(HashSet()) { it.type.context }
            TransportNeeds.check(
                TransportNeeds.of(
                    CommandRoutings.topicRouted(properties, models.models),
                    properties.ops.publish.enabled == WowProperties.Switch.TRUE,
                    TransportNeeds.intake(environment, transportTypes(beanFactory, transports)),
                ),
                properties.transport,
                TransportNeeds.unpublished(manifest, contexts),
            )
        }
        val routing = CommandRoutings.routing(properties, backends.local)
        val stepListeners = listeners.orderedStream().toList()
        return ServiceNode(
            clock = clock,
            service = identity.service,
            node = identity.node,
            address = identity.address,
            models = models.models,
            manifest = manifest,
            backends = backends.factory,
            channel = channel,
            remoteSignals = signals,
            options = properties.serviceNodeOptions(
                routing,
                CommandRoutings.topicRouted(properties, models.models),
                transport = sourceTopics?.producer != null,
            ).let { options -> customizer.ifAvailable?.customize(options) ?: options },
            admission = AdmissionPlugins(
                authorizer = authorizers.orderedStream().toList().takeIf { it.isNotEmpty() }
                    ?.let(CommandAuthorizer::allOf),
                transformers = transformers.orderedStream().toList(),
                validators = validators.orderedStream().toList(),
                ids = IdGenerators(
                    globalIds,
                    aggregateIdGenerators(
                        properties,
                        models.models,
                        aggregateIds,
                        idGeneratorLookup(beanFactory, idSources.orderedStream().toList()),
                    ),
                ),
                // The targets the service's code reserves, which any of its callers names (#7333).
                tenants = tenants(properties, models.models)
                    .withReserved(reserved.orderedStream().toList().flatMap { it.targets }),
                policies = writePolicies(properties, models, access),
                // The edge's too: a relayed caller's request is refused at the intake as at the port (#7786).
                platformRoles = platformRolesOf(platformRoles),
                // The internal port's wow.callers permits too: a peer service sending as itself meets them (#7741).
                callPermits = callPermits.getIfAvailable { NodeInternalPort.callPermits(properties) }::refusal,
            ),
            subscriptions = bindings(
                models.providers,
                dependencies,
                contracts.local,
                subscriptions.orderedStream().toList() + sinks.orderedStream().map { it.factory }.toList() +
                    providedSinks.ifAvailable?.sinks.orEmpty().map { it.factory },
            ),
            listener = { step -> stepListeners.forEach { it.onStep(step) } },
            contracts = contracts,
            topics = sourceTopics,
            parkedNotifier = ParkedNotifier.of(notifiers.orderedStream().toList()),
            observer = Observer.of(observers.orderedStream().toList()),
            caller = callers.ifAvailable,
            failureClassifiers = classifiers.orderedStream().toList(),
            queries = lazyQueries(queries),
            eventsSources = eventsSources(backends.layout, hostEventQueries(beanFactory)),
            // The gate over the query bulkheads, built before the node: its state rebuilds replay under it.
            replayGate = replayGates.getIfAvailable { ReplayGate.OPEN },
            failureDescribers = describers.orderedStream().toList(),
            leftOutContexts = models.leftOut,
        )
    }

    /**
     * The handlers' queries, the query plane's [ContextQueries] bean resolved when a handler first reads:
     * the query plane is built over the node, so it cannot be one of the node's parameters.
     */
    private fun lazyQueries(queries: ObjectProvider<ContextQueries>): ContextQueries {
        val resolved by lazy { queries.getIfAvailable { ContextQueries.NONE } }
        return ContextQueries { tenantId -> resolved.of(tenantId) }
    }

    @Bean
    @InternalWowApi
    fun wowServiceNodeLifecycle(
        node: ServiceNode,
        events: ApplicationEventPublisher,
        availability: ObjectProvider<ApplicationAvailability>,
        properties: WowProperties,
    ): ServiceNodeLifecycle = ServiceNodeLifecycle(node, events, properties.node.standby) { availability.ifAvailable }

    /**
     * The node's command gateway, through which the application sends commands in process. The node
     * closes it when it stops.
     */
    @Bean(destroyMethod = "")
    @InternalWowApi
    fun wowCommandGateway(node: ServiceNode): CommandGateway = node.gateway

    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowStateReads(
        node: ServiceNode,
        backends: HostBackends,
        gate: ObjectProvider<ReplayGate>,
        state: QueryStateProperties,
    ): StateReads {
        val opened = backends.contexts
        val contexts = node.contexts.mapNotNull { (name, context) ->
            opened[name]?.primarySnapshots?.let { name to KernelStateReads.ContextReads(context.kernel, it) }
        }.toMap()
        // The query plane's gate runs a state read's replay under its log store's bulkhead,
        // and `wow.query.state.max-replay` bounds it.
        val maxReplay = state.maxReplay
        // How long a read of a minimum version waits for it: `wow.query.state.min-version-wait`.
        val minVersionWait = state.minVersionWait.toKotlinDuration()
        return configured("wow.query.state") {
            KernelStateReads(
                node.registry,
                contexts,
                gate.getIfAvailable { ReplayGate.OPEN },
                maxReplay,
                minVersionWait
            )
        }
    }

    /** Tells `wow.ops.webhook.url` when an entry parks or spends its retries. */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "${WowProperties.PREFIX}.ops.webhook", name = ["url"])
    @InternalWowApi
    fun wowWebhookNotifier(properties: WowProperties): WebhookNotifier {
        val webhook = properties.ops.webhook
        return configured("wow.ops.webhook") {
            webhookNotifier(webhook)
        }
    }

    /** Syncs this service's static context topologies to the ops service on startup over HTTP. */
    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowTopologySyncer(
        properties: WowProperties,
        identity: NodeIdentity,
        node: ServiceNode,
        manifest: Manifest,
        endpoints: EndpointResolver,
        @Qualifier(PEER_HTTP_CLIENT) httpClient: HttpClient,
        clock: Clock,
        globalIds: GlobalIdGenerator,
    ): TopologySyncer {
        val topology = properties.ops.topology
        val opsContext = topology.context
        val selfHosted = opsContext in node.hostedContexts
        val contextDiscoverable = runBlocking { endpoints.reaches(opsContext, Port.INTERNAL) }
        val configuredService = topology.service?.trim()?.takeIf { it.isNotEmpty() }
        val serviceDiscoverable = !contextDiscoverable && configuredService != null &&
            (endpoints !is PeerEndpoints || endpoints.reachesService(configuredService))
        val discoverable = contextDiscoverable || serviceDiscoverable
        // Validate eagerly at bean creation so misconfigurations fail fast on startup; the node's own internal
        // address is bound later at INTERNAL_SERVER_PHASE, before TopologySyncer starts.
        val active = topology.isActive(selfHosted = selfHosted, discoverable = discoverable)
        val explicitUrl = topology.url?.let(TopologySyncer::stripUserInfo)
        val (resolveTargets, markUnreachable) = topologyTargetAccess(
            explicitUrl = explicitUrl,
            selfHosted = selfHosted,
            serviceDiscoverable = serviceDiscoverable,
            configuredService = configuredService,
            opsContext = opsContext,
            node = node,
            endpoints = endpoints,
        )
        return TopologySyncer(
            service = identity.service,
            manifest = manifest,
            enabled = active,
            automatic = topology.enabled == WowProperties.Switch.AUTO,
            resolveTargets = resolveTargets,
            markUnreachable = markUnreachable,
            opsContext = opsContext,
            httpClient = httpClient,
            timeout = topology.timeout,
            initialBackoff = topology.initialBackoff,
            maxBackoff = topology.maxBackoff,
            clock = clock,
            ids = globalIds,
        )
    }

    private fun topologyTargetAccess(
        explicitUrl: URI?,
        selfHosted: Boolean,
        serviceDiscoverable: Boolean,
        configuredService: String?,
        opsContext: String,
        node: ServiceNode,
        endpoints: EndpointResolver,
    ): Pair<suspend () -> List<URI>, () -> Unit> = when {
        explicitUrl != null -> {
            val targets: suspend () -> List<URI> = { listOf(explicitUrl) }
            targets to {}
        }

        selfHosted -> {
            val targets: suspend () -> List<URI> = { listOf(URI.create("http://${node.address}")) }
            targets to {}
        }

        serviceDiscoverable -> {
            val service = checkNotNull(configuredService)
            val targets: suspend () -> List<URI> = { endpoints.resolveAllService(service, Port.INTERNAL) }
            targets to { endpoints.unreachableService(service, Port.INTERNAL) }
        }

        else -> {
            val targets: suspend () -> List<URI> = { endpoints.resolveAll(opsContext, Port.INTERNAL) }
            targets to { endpoints.unreachable(opsContext, Port.INTERNAL) }
        }
    }

    private fun webhookNotifier(webhook: WebhookProperties): WebhookNotifier =
        WebhookNotifier(
            uri = configNotNull(webhook.url, "wow.ops.webhook.url", "Set it to the URL the webhook posts to.") {
                "wow.ops.webhook.url is not set."
            },
            format = webhook.format,
            kinds = webhook.events.toSet(),
            headers = webhook.headers.toMap(),
            timeout = webhook.timeout.toKotlinDuration(),
        )

    internal companion object {
        /** The host's log category: the lines that moved here from [WowAutoConfiguration] keep it. */
        private val logger = KotlinLogging.logger(WowAutoConfiguration::class.java.name)

        /** The types of the topic transports the node can open: on the classpath, and the application's beans. */
        internal fun transportTypes(
            beanFactory: ConfigurableListableBeanFactory,
            transports: ObjectProvider<TransportProvider>,
        ): Set<String> =
            PortProviders.load(beanFactory.beanClassLoader, transports.orderedStream().toList()).transports.keys

        /**
         * The subscriptions of the annotated processors of the node's contexts (the generated
         * [ModelProvider.processors] of [providers], the selected ones on the class path), their processors built
         * from [dependencies], a handler of another context's events by type reading the aggregates the service's
         * [manifest] says, then those of every [SubscriptionFactory] bean in [factories], in their order.
         */
        internal fun bindings(
            providers: List<ModelProvider>,
            dependencies: Dependencies,
            manifest: Manifest,
            factories: List<SubscriptionFactory>,
        ): SubscriptionFactory {
            val bindings = SubscriptionBindings.of(dependencies, providers, manifest)
            return SubscriptionFactory.of(listOf(bindings) + factories)
        }

        private fun checkShutdownTimeout(environment: Environment) {
            val required = ShutdownTimeoutEnvironmentPostProcessor.required(environment)
            val configured = ShutdownTimeoutEnvironmentPostProcessor.configured(environment) ?: return
            if (configured < required) {
                logger.warn {
                    "${ShutdownTimeoutEnvironmentPostProcessor.TIMEOUT_PER_SHUTDOWN_PHASE} is $configured, less than " +
                        "the node's stop bound ($required): a stopping node may be cut off."
                }
            }
        }
    }
}

/**
 * The service's platform roles: every [PlatformRoles] bean united, each service's declaration and an integration's
 * (#7346). The node's command intake holds a caller's request another service relayed to them (#7786) and the edge
 * every caller ([me.ahoo.wow.spring.boot.http.NodePublicPort]): the set the two share is these beans'. Roles a
 * `WowHttpOptions` is built with besides them are the edge's alone.
 */
internal fun platformRolesOf(roles: ObjectProvider<PlatformRoles>): PlatformRoles =
    roles.orderedStream().toList().fold(PlatformRoles.NONE, PlatformRoles::plus)

/**
 * Where each type's `events` model is served from, as the query plane bound it ([events]): its log's store in place,
 * or another store (a Sink's index); none for a type it does not serve, or for an application's own backends, whose
 * stores the host does not know.
 */
internal fun eventsSources(layout: StoreLayout?, events: EventQueryBackend?): EventsSources {
    if (layout == null || events == null) {
        return EventsSources.NONE
    }
    return EventsSources { type ->
        events.storeOf(type)?.let { store ->
            if (store == layout.logStoreOf(type)) EventsSource.Log else EventsSource.Store(store)
        }
    }
}

/**
 * The host's own events backend ([QueryAutoConfiguration.wowEventQueryBackend]) when it is the query plane's, without
 * creating anything else: an application's own backend reads stores the host does not know, and may read through the
 * node it would then be resolved from.
 */
internal fun hostEventQueries(beans: ListableBeanFactory): EventQueryBackend? =
    beans.getBeanNamesForType(EventQueryBackend::class.java, false, false).singleOrNull()
        ?.takeIf { it == HOST_EVENT_QUERIES }
        ?.let { beans.getBean(it, EventQueryBackend::class.java) }

/** The name of the host's own events backend bean. */
private const val HOST_EVENT_QUERIES = "wowEventQueryBackend"
