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

package me.ahoo.wow.spring.boot.http

import kotlinx.coroutines.Dispatchers
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.Port
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.callRoutes
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.internal.FastForwardHandler
import me.ahoo.wow.http.internal.HttpClusterChannel
import me.ahoo.wow.http.internal.HttpSignalSender
import me.ahoo.wow.http.internal.HttpSignalSenderOptions
import me.ahoo.wow.http.internal.InternalHttp
import me.ahoo.wow.http.internal.InternalPort
import me.ahoo.wow.http.internal.InternalPortSettings
import me.ahoo.wow.http.internal.NodeOriginResolver
import me.ahoo.wow.http.internal.accessResolveRoutes
import me.ahoo.wow.http.internal.internalRoutes
import me.ahoo.wow.http.peerReadRoutes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.cluster.ClusterMembers
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.runtime.wait.OriginResolver
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.WowAutoConfiguration.Companion.INTERNAL_HTTP_CLIENT
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.node.HostFatals
import me.ahoo.wow.spring.boot.node.InternalServerLifecycle
import me.ahoo.wow.spring.boot.node.NodeIdentity
import me.ahoo.wow.spring.boot.node.NodeStandby
import me.ahoo.wow.spring.boot.node.RoutesScope
import me.ahoo.wow.spring.boot.transport.PortProviders.Companion.configured
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.util.unit.DataSize
import java.net.http.HttpClient
import kotlin.time.toKotlinDuration

/**
 * The node's internal port: the pooled Reactor Netty HTTP/1.1 cluster channel ([HttpClusterChannel.pooled]), the wait
 * signals and origin resolution over a shared JDK HTTP/2 client ([HttpSignalSender], [NodeOriginResolver]), and the
 * [InternalPort] that serves the other nodes' forwards and signals, the peers' reads and the services' calls, on a
 * port of its own at `wow.internal.port`, never on the public server. Imported by [WowAutoConfiguration], whose order
 * and conditions it shares.
 */
@Configuration(proxyBeanMethods = false)
internal class NodeInternalPort {
    /** Shut down at once with the context: `HttpClient.close`, which Spring infers, waits for every open exchange. */
    @Bean(defaultCandidate = false, destroyMethod = "shutdownNow")
    @ConditionalOnMissingBean(name = [INTERNAL_HTTP_CLIENT])
    @InternalWowApi
    fun wowInternalHttpClient(properties: WowProperties): HttpClient =
        configured("wow.internal") { InternalHttp.client(properties.internal.connectTimeout.toKotlinDuration()) }

    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowClusterChannel(
        properties: WowProperties,
        identity: NodeIdentity,
    ): ClusterChannel = configured("wow.internal") {
        HttpClusterChannel.pooled(
            connectTimeout = properties.internal.connectTimeout.toKotlinDuration(),
            service = identity.service,
            maxConnections = defaultClusterMaxConnections(
                maxInFlightPerNode = properties.cluster.maxInFlightPerNode,
            ),
        )
    }

    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowOriginResolver(
        @Qualifier(INTERNAL_HTTP_CLIENT) client: HttpClient,
        properties: WowProperties,
        identity: NodeIdentity,
        endpoints: ObjectProvider<EndpointResolver>,
        contracts: ObjectProvider<ContractDirectory>,
        nodes: ObjectProvider<ServiceNode>,
    ): OriginResolver {
        val resolver = endpoints.ifAvailable
        val configuredServices = properties.peer.services.toMap()
        return NodeOriginResolver(
            service = identity.service,
            localMember = { nodeId, refresh -> nodes.ifAvailable?.memberAddress(nodeId, refresh) },
            directTarget = { service, node -> (resolver as? PeerEndpoints)?.targetOf(service, node) },
            serviceSeeds = { service ->
                when (resolver) {
                    is PeerEndpoints -> resolver.targetsOfService(service)
                    null -> listOfNotNull(configuredServices[service])
                    else -> configuredServices[service]?.let(::listOf) ?: contracts.ifAvailable?.peers
                        ?.filter { it.manifest.service?.name == service }
                        ?.flatMap { it.manifest.contexts }
                        ?.flatMap { resolver.resolveAll(it.name, Port.INTERNAL) }
                        ?.distinct()
                        .orEmpty()
                }
            },
            seedsUnreachable = { service -> (resolver as? PeerEndpoints)?.serviceUnreachable(service) },
            client = client,
        )
    }

    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowSignalSender(
        @Qualifier(INTERNAL_HTTP_CLIENT) client: HttpClient,
        properties: WowProperties,
        identity: NodeIdentity,
        observers: ObjectProvider<Observer>,
        origins: OriginResolver,
        fatals: HostFatals,
    ): SignalSender = HttpSignalSender(
        client,
        service = identity.service,
        observer = Observer.of(observers.orderedStream().toList()),
        options = configured("wow.internal") {
            HttpSignalSenderOptions(queueCapacity = properties.internal.signalQueueCapacity)
        },
        context = Dispatchers.Default + fatals.contextOf(ObservedEvent.Fatal.Component.NODE, "signals"),
        origins = origins,
    )

    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowCallPermits(properties: WowProperties): CallPermits = callPermits(properties)

    @Bean(destroyMethod = "stop")
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowInternalServer(
        properties: WowProperties,
        node: ServiceNode,
        identity: NodeIdentity,
        manifest: Manifest,
        options: WowHttpOptions,
        environment: Environment,
        reads: StateReads,
        queries: ObjectProvider<HttpQueries>,
        engine: ObjectProvider<QueryEngine>,
        accessResolveCallers: ObjectProvider<AccessResolveCallerResolver>,
        callerResolver: ObjectProvider<CallerResolver>,
        masks: PayloadMasks,
        routes: RoutesScope,
        permits: CallPermits,
    ): InternalPort {
        // The service each request names, its identity in the default tenant.
        val services = DeclaredServices.resolver(properties.tenant.checkedDefault())
        val settings = InternalPortSettings(
            port = properties.internal.port,
            bindHost = identity.bindHost,
            maxMessageSize = InternalHttp.messageLimit(publicCodecLimit(environment)),
            readTimeout = properties.http.checkedReadTimeout(),
        )
        val baseRoutes = internalRoutes(
            node.forwardHandler,
            node.waits,
            scope = routes.scope,
            service = identity.service,
            standby = NodeStandby(node),
            members = {
                ClusterMembers(
                    service = node.service,
                    members = node.knownMembers().map { (id, address) -> ClusterMembers.NodeEndpoint(id, address) },
                )
            },
        )
            // The services' peer reads, before the call routes: their catch-all routes of an
            // unknown command would take a query's POST.
            .and(
                peerReadRoutes(
                    manifest,
                    node.gateway,
                    services,
                    queries.getIfAvailable { HttpQueries.NONE },
                    reads,
                    options,
                    permits,
                    masks,
                    routes.scope,
                ),
            )
            .and(callRoutes(manifest, node.gateway, services, options, permits, routes.scope))
        val allRoutes = engine.ifAvailable?.let { queryEngine ->
            val resolveCaller = accessResolveCallerResolver(
                accessResolveCallers.orderedStream().map { it.resolver }.toList(),
                callerResolver.ifAvailable,
            )
            accessResolveRoutes(
                manifest = manifest,
                access = queryEngine.access,
                callerResolver = resolveCaller,
                readAuthorizer = queryEngine.readAuthorizer,
                options = options,
                targets = queryEngine.targets,
            ).and(baseRoutes)
        } ?: baseRoutes
        return InternalPort.of(
            settings = settings,
            routes = allRoutes,
            fastForward = FastForwardHandler(node.forwardHandler, routes.scope, identity.service),
        )
    }

    /** Binds the internal port, then gives a node without a configured address the one it is bound at. */
    @Bean
    @InternalWowApi
    fun wowInternalServerLifecycle(
        server: InternalPort,
        node: ServiceNode,
        identity: NodeIdentity,
    ): InternalServerLifecycle = InternalServerLifecycle(server) { port ->
        if (!node.hasAddress) {
            node.bind(identity.addressAt(port))
        }
    }

    internal companion object {
        /**
         * The in-memory limit of the public port's codecs, in bytes (negative: none): Spring Boot's
         * `spring.http.codecs.max-in-memory-size`, the one key it binds, else WebFlux's default. The internal port
         * takes a forward of a body that large. Spring Boot 4 no longer reads the older `spring.codec` key, so
         * neither does the internal port (#6957).
         */
        internal fun publicCodecLimit(environment: Environment): Int {
            val size = Binder.get(environment).bind(CODEC_LIMIT, DataSize::class.java).orElse(null)
                ?: return InternalHttp.MAX_UPGRADE_BODY
            return size.toBytes().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        private const val CODEC_LIMIT = "spring.http.codecs.max-in-memory-size"

        /** The commands each service may call on the internal port (`wow.callers.*.commands`). */
        internal fun callPermits(properties: WowProperties): CallPermits =
            CallPermits(
                properties.callers.mapValues { it.value.commands.toList() },
                properties.callers.mapValues { it.value.reads.toList() },
            )

        internal fun accessResolveCallerResolver(
            dedicated: List<CallerResolver>,
            fallback: CallerResolver?,
        ): CallerResolver {
            val chain = buildList(dedicated.size + 1) {
                addAll(dedicated)
                if (fallback != null) add(fallback)
            }
            return when (chain.size) {
                0 -> CallerResolver { null }
                1 -> chain.single()
                else -> CallerResolver { request -> chain.firstNotNullOfOrNull { it.resolve(request) } }
            }
        }
    }
}

/**
 * Default per-peer HTTP/1.1 connection pool size for [HttpClusterChannel.pooled]: scales with CPU cores
 * (`32 * processors`, clamped to `64..256`) and never exceeds [maxInFlightPerNode] (at least `1`).
 */
internal fun defaultClusterMaxConnections(
    processors: Int = Runtime.getRuntime().availableProcessors(),
    maxInFlightPerNode: Int,
): Int = minOf(maxInFlightPerNode, (processors * 32).coerceIn(64, 256)).coerceAtLeast(1)

/**
 * Dedicated [CallerResolver] for the internal `POST /wow/internal/access/resolve` route, kept distinct from the
 * public port's [CallerResolver] bean so optional identity-header resolvers (such as CoSec's `CoSec-Identity`)
 * never interfere with public caller resolution. One that returns null leaves the caller to the next, and last to the
 * host's [CallerResolver].
 */
@InternalWowApi
class AccessResolveCallerResolver(val resolver: CallerResolver)
