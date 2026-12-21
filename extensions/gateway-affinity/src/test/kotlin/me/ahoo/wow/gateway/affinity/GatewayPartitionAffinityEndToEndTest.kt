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

@file:OptIn(
    ExperimentalWowApi::class,
    InternalWowApi::class,
    InternalCoSecApi::class,
    ExperimentalCoSecApi::class,
)

package me.ahoo.wow.gateway.affinity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.PolicyDocumentCodec
import me.ahoo.cosec.document.PolicyDocumentCompiler
import me.ahoo.cosec.engine.CompiledDocument
import me.ahoo.cosec.engine.SnapshotView
import me.ahoo.cosec.gateway.IdentityHeadersFilter
import me.ahoo.cosec.gateway.IdentityStripFilter
import me.ahoo.cosec.gateway.PipelineGatewayFilter
import me.ahoo.cosec.jwt.JwtSigning
import me.ahoo.cosec.jwt.JwtTokenConverter
import me.ahoo.cosec.jwt.JwtTokenVerifier
import me.ahoo.cosec.login.token.TokenSubject
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.runtime.Pipeline
import me.ahoo.cosec.runtime.authn.TokenAuthenticator
import me.ahoo.cosec.runtime.identity.IdentityIssuer
import me.ahoo.cosec.runtime.snapshot.SnapshotViews
import me.ahoo.cosec.runtime.snapshot.SuspendingSnapshotSource
import me.ahoo.cosec.runtime.snapshot.ViewKey
import me.ahoo.cosec.spi.id.RandomIdGenerator
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.cosec.spi.token.RevocationReader
import me.ahoo.cosec.webflux.PipelineWebFilter
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.cosec.CoSecCallerResolver
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.wowRoutes
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.StateCacheOptions
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.cluster.ClusterOptions
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.log.AppendQueueOptions
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cloud.client.DefaultServiceInstance
import org.springframework.cloud.client.ServiceInstance
import org.springframework.cloud.gateway.config.GatewayLoadBalancerProperties
import org.springframework.cloud.gateway.config.HttpClientProperties
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.cloud.gateway.filter.NettyRoutingFilter
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter
import org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter
import org.springframework.cloud.gateway.handler.FilteringWebHandler
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClientSpecification
import org.springframework.cloud.loadbalancer.config.LoadBalancerAutoConfiguration
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebHandler
import org.springframework.web.server.adapter.WebHttpHandlerBuilder
import reactor.core.publisher.Flux
import reactor.netty.DisposableServer
import reactor.netty.http.client.HttpClient
import reactor.netty.http.server.HttpServer
import java.net.URI
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Zero-mock local TCP/HTTP end-to-end test covering the full CoSec 8.1.0 + Spring Cloud Gateway +
 * `wow-gateway-affinity` + 2-node Wow `PartitionedRouter` loop on real ephemeral loopback ports (`< 5s`, no Docker).
 */
class GatewayPartitionAffinityEndToEndTest {
    data class Deposit(val amount: Int = 1)
    data class Deposited(val amount: Int)

    class Account {
        var balance: Int = 0
    }

    @Test
    fun `full local TCP HTTP loop proves cold learning, 0-hop affinity, key strip, CoSec 401, GET RR and 503 cooldown`() =
        runBlocking {
            val cluster = E2eWowCluster()
            var gateway: E2eCoSecGateway? = null
            try {
                cluster.start()
                val gw = E2eCoSecGateway(cluster.nodeA, cluster.nodeB).also { gateway = it }
                val client = WebTestClient.bindToServer()
                    .baseUrl("http://127.0.0.1:${gw.port}")
                    .responseTimeout(Duration.ofSeconds(10))
                    .build()
                val jwt = gw.issueJwt(subject = "alice", tenant = TENANT)

                // Cold-start RR starts at index 1 (node-b): pick an account owned by node-a so packet 1 hits non-owner.
                val accountId = cluster.findIdOwnedBy(NODE_A)
                val owner = cluster.nodeA
                val nonOwner = cluster.nodeB

                assertColdForwardLearningAndZeroHop(client, jwt, accountId, cluster, owner, nonOwner)
                assertPartitionKeyStrippedAndZeroHop(client, jwt, accountId, cluster, owner, nonOwner)
                assertCoSec401ShortCircuitsBeforeWow(client, accountId, owner, nonOwner)
                assertGetStateBypassesAffinityViaRoundRobin(client, jwt, accountId, owner, nonOwner)
                assertStandby503CoolsDownAndNextWriteHitsActiveNode(client, jwt, accountId, owner, nonOwner)
            } finally {
                gateway?.close()
                cluster.close()
            }
        }

    private fun assertColdForwardLearningAndZeroHop(
        client: WebTestClient,
        jwt: String,
        accountId: String,
        cluster: E2eWowCluster,
        owner: E2eWowNode,
        nonOwner: E2eWowNode,
    ) {
        // 1. Cold-start write hits non-owner -> real cross-node forward to owner -> learns & strips Wow-Route-Hint.
        val first = postDeposit(client, jwt, accountId, amount = 10)
        first.status.value().assert().isEqualTo(200)
        first.responseHeaders[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
        nonOwner.commandPosts.get().assert().isEqualTo(1)
        owner.commandPosts.get().assert().isEqualTo(0)
        cluster.forwardCount.get().assert().isEqualTo(1)

        // 2. Second write hits owner directly with 0 internal forwards.
        val second = postDeposit(client, jwt, accountId, amount = 20)
        second.status.value().assert().isEqualTo(200)
        second.responseHeaders[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
        owner.commandPosts.get().assert().isEqualTo(1)
        nonOwner.commandPosts.get().assert().isEqualTo(1)
        cluster.forwardCount.get().assert().isEqualTo(1)
    }

    private fun assertPartitionKeyStrippedAndZeroHop(
        client: WebTestClient,
        jwt: String,
        accountId: String,
        cluster: E2eWowCluster,
        owner: E2eWowNode,
        nonOwner: E2eWowNode,
    ) {
        // 3. Wow-Partition-Key routes directly to owner and is stripped before reaching Wow PublicRequests (200, not 400).
        val third = postDeposit(
            client,
            jwt,
            accountId,
            amount = 5,
            partitionKey = "$CONTEXT.$AGGREGATE/$accountId",
        )
        third.status.value().assert().isEqualTo(200)
        third.responseHeaders[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
        owner.commandPosts.get().assert().isEqualTo(2)
        nonOwner.commandPosts.get().assert().isEqualTo(1)
        cluster.forwardCount.get().assert().isEqualTo(1)
    }

    private fun assertCoSec401ShortCircuitsBeforeWow(
        client: WebTestClient,
        accountId: String,
        owner: E2eWowNode,
        nonOwner: E2eWowNode,
    ) {
        val ownerBefore = owner.commandPosts.get()
        val nonOwnerBefore = nonOwner.commandPosts.get()

        // 4. Missing and invalid JWT short-circuit with 401 inside CoSec 8.1.0 before LB or Wow nodes.
        client.post()
            .uri("/$CONTEXT/$AGGREGATE/$accountId/deposit")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"amount":1}""")
            .exchange()
            .expectStatus().isUnauthorized

        client.post()
            .uri("/$CONTEXT/$AGGREGATE/$accountId/deposit")
            .header(HttpHeaders.AUTHORIZATION, "Bearer invalid.jwt.token")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"amount":1}""")
            .exchange()
            .expectStatus().isUnauthorized

        owner.commandPosts.get().assert().isEqualTo(ownerBefore)
        nonOwner.commandPosts.get().assert().isEqualTo(nonOwnerBefore)
    }

    private fun assertGetStateBypassesAffinityViaRoundRobin(
        client: WebTestClient,
        jwt: String,
        accountId: String,
        owner: E2eWowNode,
        nonOwner: E2eWowNode,
    ) {
        // 5. GET /state bypasses affinity even with a spoofed Wow-Partition-Key and spreads across both nodes via RR.
        repeat(4) {
            val res = client.get()
                .uri("/$CONTEXT/$AGGREGATE/$accountId/state")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $jwt")
                .header(GatewayAffinityConstants.PARTITION_KEY_HEADER, "$CONTEXT.$AGGREGATE/$accountId")
                .exchange()
                .expectStatus().isOk
                .expectBody(String::class.java)
                .returnResult()
            res.responseBody!!.contains("\"balance\":35").assert().isTrue()
        }
        (owner.stateGets.get() >= 1).assert().isTrue()
        (nonOwner.stateGets.get() >= 1).assert().isTrue()
    }

    private fun assertStandby503CoolsDownAndNextWriteHitsActiveNode(
        client: WebTestClient,
        jwt: String,
        accountId: String,
        owner: E2eWowNode,
        nonOwner: E2eWowNode,
    ) {
        // 6. Owner enters standby -> returns 503 with Wow-Route-Hint stripped & cools down owner.
        owner.service.gateway.standby = true
        val standbyResp = postDeposit(client, jwt, accountId, amount = 1)
        standbyResp.status.value().assert().isEqualTo(503)
        standbyResp.responseHeaders[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()

        // Next write automatically avoids cooled-down standby owner, hits active non-owner and succeeds (200 OK).
        val activeBefore = nonOwner.commandPosts.get()
        val ownerBefore = owner.commandPosts.get()
        val recovered = postDeposit(client, jwt, accountId, amount = 1)
        recovered.status.value().assert().isEqualTo(200)
        recovered.responseHeaders[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
        nonOwner.commandPosts.get().assert().isEqualTo(activeBefore + 1)
        owner.commandPosts.get().assert().isEqualTo(ownerBefore)
    }

    private fun postDeposit(
        client: WebTestClient,
        jwt: String,
        accountId: String,
        amount: Int,
        partitionKey: String? = null,
    ) = client.post()
        .uri("/$CONTEXT/$AGGREGATE/$accountId/deposit")
        .header(HttpHeaders.AUTHORIZATION, "Bearer $jwt")
        .header(WowHeaders.WAIT, "committed")
        .apply { if (partitionKey != null) header(GatewayAffinityConstants.PARTITION_KEY_HEADER, partitionKey) }
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue("""{"amount":$amount}""")
        .exchange()
        .expectBody(String::class.java)
        .returnResult()

    private class E2eWowNode(
        val name: String,
        val address: String,
        val service: ServiceNode,
        private val snapshots: SnapshotStore,
        private val scope: CoroutineScope,
    ) {
        val commandPosts = AtomicInteger(0)
        val stateGets = AtomicInteger(0)
        private lateinit var server: DisposableServer

        val port: Int get() = server.port()

        fun startHttp() {
            val countingFilter = object : WebFilter, Ordered {
                override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE

                override fun filter(
                    exchange: org.springframework.web.server.ServerWebExchange,
                    chain: org.springframework.web.server.WebFilterChain,
                ): reactor.core.publisher.Mono<Void> {
                    val req = exchange.request
                    if (req.method == HttpMethod.POST) {
                        commandPosts.incrementAndGet()
                    } else if (req.method == HttpMethod.GET && req.path.value().endsWith("/state")) {
                        stateGets.incrementAndGet()
                    }
                    return chain.filter(exchange)
                }
            }
            val reads = KernelStateReads(
                service.registry,
                mapOf(CONTEXT to KernelStateReads.ContextReads(service.context(CONTEXT).kernel, snapshots)),
            )
            val routes = wowRoutes(
                manifest = service.manifest,
                gateway = service.gateway,
                reads = reads,
                callerResolver = CoSecCallerResolver(),
                options = WowHttpOptions(routeHint = true),
                scope = scope,
            )
            val webHandler = RouterFunctions.toWebHandler(routes)
            val httpHandler = WebHttpHandlerBuilder.webHandler(webHandler)
                .filter(countingFilter)
                .filter(PipelineWebFilter(Pipeline.behindGateway()))
                .build()
            server = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .handle(ReactorHttpHandlerAdapter(httpHandler))
                .bindNow()
        }

        fun stopHttp() {
            if (::server.isInitialized) {
                server.disposeNow()
            }
        }
    }

    private class E2eWowCluster {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val log = InMemoryEventLog(partitions = PARTITIONS)
        private val leases = InMemoryLeaseStore()
        private val checkpoints = InMemoryCheckpointStore()
        private val snapshots = InMemorySnapshotStore()
        private val ledger = InMemoryFailureLedger()
        private val backends = ContextBackends.of(log, checkpoints, leases, ledger, snapshots, null, null)
        val forwardCount = AtomicInteger(0)
        private val nodesByName = mutableMapOf<String, E2eWowNode>()
        private val channel = ClusterChannel { address, request ->
            forwardCount.incrementAndGet()
            val target = nodesByName.values.first { it.address == address }
            target.service.forwardHandler.forward(request)
        }
        val nodeA: E2eWowNode = buildNode(NODE_A)
        val nodeB: E2eWowNode = buildNode(NODE_B)

        private fun buildNode(name: String): E2eWowNode {
            val address = "$name.internal:7070"
            val model = aggregate<Account>(CONTEXT, AGGREGATE) {
                initial { Account() }
                decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
                evolve<Deposited> { balance += it.amount }
            }
            val service = ServiceNode(
                service = SERVICE,
                node = name,
                address = address,
                models = listOf(model),
                manifest = bankManifest(),
                backends = { backends },
                channel = channel,
                remoteSignals = { origin, signal, _ -> nodesByName[origin.node]?.service?.waits?.signal(signal) },
                options = ServiceNodeOptions(
                    cluster = ClusterOptions(
                        leaseTtl = 10.seconds,
                        renewInterval = 1.seconds,
                        routeRefreshInterval = 50.milliseconds,
                    ),
                    subscription = SubscriptionOptions(checkpointInterval = 1.hours),
                    appendQueue = AppendQueueOptions(maxBatch = 1),
                    stateCache = StateCacheOptions(capacity = 0),
                ),
            )
            return E2eWowNode(name, address, service, snapshots, scope).also { nodesByName[name] = it }
        }

        suspend fun start() {
            listOf(nodeA, nodeB).forEach { node ->
                node.service.start()
            }
            awaitStable()
            nodeA.startHttp()
            nodeB.startHttp()
        }

        private suspend fun awaitStable() {
            val group = LeaseGroup(SERVICE, CONTEXT)
            val expected = Hrw.assignment(listOf(NODE_A, NODE_B), PARTITIONS)
            withTimeout(10.seconds) {
                while (true) {
                    val owners = leases.owners(group).associate { it.partition to it.owner }
                    val routesReady = listOf(nodeA, nodeB).all { node ->
                        node.service.context(CONTEXT).ownership.routes.owners.mapValues { it.value.node } == expected
                    }
                    if (owners == expected && routesReady) break
                    delay(25.milliseconds)
                }
            }
        }

        fun findIdOwnedBy(nodeName: String): String {
            val assignment = Hrw.assignment(listOf(NODE_A, NODE_B), PARTITIONS)
            val type = AggregateType(CONTEXT, AGGREGATE)
            return generateSequence(1) { it + 1 }
                .map { "acc-$it" }
                .first { id ->
                    val partition = Partitioner.partitionOf(type.ref(TENANT, id), PARTITIONS)
                    assignment[partition] == nodeName
                }
        }

        suspend fun close() {
            nodeA.stopHttp()
            nodeB.stopHttp()
            runCatching { nodeA.service.stop() }
            runCatching { nodeB.service.stop() }
            scope.cancel()
        }
    }

    private class E2eCoSecGateway(nodeA: E2eWowNode, nodeB: E2eWowNode) {
        private val signing = JwtSigning.hmac256("wow-gateway-affinity-e2e-test-secret-key-32-bytes!")
        private val tokenConverter = JwtTokenConverter(RandomIdGenerator, signing)
        private val pipeline = buildCoSecPipeline(signing)
        private val context = AnnotationConfigApplicationContext()
        private val server: DisposableServer

        val port: Int get() = server.port()

        init {
            val instances = listOf<ServiceInstance>(
                DefaultServiceInstance(NODE_A, SERVICE, "127.0.0.1", nodeA.port, false, mapOf("wow-node" to NODE_A)),
                DefaultServiceInstance(NODE_B, SERVICE, "127.0.0.1", nodeB.port, false, mapOf("wow-node" to NODE_B)),
            )
            context.registerBean(
                "bankServiceInstancesSpec",
                LoadBalancerClientSpecification::class.java,
                Supplier {
                    LoadBalancerClientSpecification(SERVICE, arrayOf(StaticBankServiceSupplierConfig::class.java))
                },
            )
            StaticBankServiceSupplierConfig.currentInstances = instances
            context.register(
                WowGatewayAffinityAutoConfiguration::class.java,
                LoadBalancerAutoConfiguration::class.java,
            )
            context.refresh()

            val headersFilters = listOf<HttpHeadersFilter>(
                context.getBean(WowPartitionKeyStripFilter::class.java),
                IdentityHeadersFilter(),
                context.getBean(WowRouteHintResponseFilter::class.java),
            )
            val filtersProvider = fixedListProvider(headersFilters)
            val lbFactory = context.getBean(LoadBalancerClientFactory::class.java)
            val globalFilters: List<GlobalFilter> = listOf(
                IdentityStripFilter(),
                PipelineGatewayFilter(pipeline),
                RouteToRequestUrlFilter(),
                ReactiveLoadBalancerClientFilter(lbFactory, GatewayLoadBalancerProperties()),
                NettyRoutingFilter(HttpClient.create(), filtersProvider, HttpClientProperties()),
                NettyWriteResponseFilter(emptyList(), filtersProvider),
            )
            val filteringHandler = FilteringWebHandler(globalFilters, true)
            val route = Route.async()
                .id("bank-route")
                .uri(URI.create("lb://$SERVICE"))
                .predicate { true }
                .metadata(GatewayAffinityConstants.METADATA_AFFINITY_ENABLED, true)
                .metadata(PipelineGatewayFilter.IDENTITY_METADATA, true)
                .build()
            val gatewayHandler = WebHandler { exchange ->
                exchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route
                filteringHandler.handle(exchange)
            }
            val httpHandler = WebHttpHandlerBuilder.webHandler(gatewayHandler).build()
            server = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .handle(ReactorHttpHandlerAdapter(httpHandler))
                .bindNow()
        }

        fun issueJwt(subject: String, tenant: String): String = tokenConverter.toToken(
            TokenSubject(
                id = subject,
                kind = Identity.Credential.Kind.PERSON,
                tenant = tenant,
            ),
        ).accessToken

        fun close() {
            server.disposeNow()
            context.close()
            pipeline.close()
            StaticBankServiceSupplierConfig.currentInstances = emptyList()
        }
    }

    @Configuration(proxyBeanMethods = false)
    internal class StaticBankServiceSupplierConfig {
        @Bean
        fun staticBankServiceInstanceListSupplier(): ServiceInstanceListSupplier =
            object : ServiceInstanceListSupplier {
                override fun getServiceId(): String = SERVICE
                override fun get(): Flux<List<ServiceInstance>> = Flux.just(currentInstances)
            }

        companion object {
            @Volatile
            var currentInstances: List<ServiceInstance> = emptyList()
        }
    }

    private companion object {
        const val SERVICE = "bank-service"
        const val CONTEXT = "bank"
        const val AGGREGATE = "account"
        const val TENANT = "acme"
        const val NODE_A = "node-a"
        const val NODE_B = "node-b"
        const val PARTITIONS = 64

        val AUTHENTICATED_PLATFORM_DOC = """
            {
              "schema": 2,
              "revision": 1,
              "publishedAt": "2026-12-21T00:00:00Z",
              "policies": [
                {
                  "id": "allow-authenticated",
                  "condition": { "eq": ["subject.authenticated", true] },
                  "statements": [{ "name": "allow-all", "effect": "allow", "action": "*" }]
                }
              ],
              "bindings": [
                { "id": "bind-auth", "subject": "*", "app": "*", "space": "*", "policy": "allow-authenticated" }
              ]
            }
        """.trimIndent()

        fun buildCoSecPipeline(signing: JwtSigning): Pipeline {
            val decoded = PolicyDocumentCodec.decode(
                DocumentKind.PLATFORM,
                "",
                AUTHENTICATED_PLATFORM_DOC.toByteArray(),
            )
            val compiled = PolicyDocumentCompiler().compile(decoded)
            val views = object : SnapshotViews {
                override fun peek(key: ViewKey): SnapshotView = SnapshotView(
                    compiled,
                    null,
                    key.tenant?.let { CompiledDocument.tenant(it, emptyList(), emptyList()) },
                )

                override fun load(key: ViewKey): CompletableFuture<SnapshotView> =
                    CompletableFuture.completedFuture(peek(key))
            }
            val authenticator = TokenAuthenticator(
                JwtTokenVerifier(signing),
                RevocationReader.NONE,
                acceptUnavailableRevocations = false,
            )
            return Pipeline.builder(authenticator, SuspendingSnapshotSource(views))
                .identity(IdentityIssuer())
                .build()
        }

        fun bankManifest(): Manifest = Manifest(
            service = ServiceInfo(SERVICE),
            contexts = listOf(
                ContextManifest(
                    CONTEXT,
                    aggregates = listOf(
                        AggregateManifest(
                            AGGREGATE,
                            state = StateManifest(Manifest.schemaRef("Account")),
                            commands = listOf(
                                CommandManifest(
                                    name = "Deposit",
                                    schema = Manifest.schemaRef("Deposit"),
                                    creation = Creation.ALLOWED,
                                    routes = CommandRoutes.of(CONTEXT, AGGREGATE, "Deposit", Creation.ALLOWED),
                                ),
                            ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(CONTEXT, AGGREGATE, it) },
                            events = listOf(EventManifest("Deposited", schema = Manifest.schemaRef("Deposited"))),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "Account" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("balance" to mapOf("type" to "integer")),
                ),
                "Deposit" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("amount" to mapOf("type" to "integer")),
                ),
                "Deposited" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("amount" to mapOf("type" to "integer")),
                ),
                "wow.lifecycle.DeleteAggregate" to mapOf("type" to "object"),
                "wow.lifecycle.RestoreAggregate" to mapOf("type" to "object"),
                "wow.lifecycle.TransferOwner" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("ownerId" to mapOf("type" to "string")),
                    "required" to listOf("ownerId"),
                ),
                "wow.lifecycle.TransferSpace" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("spaceId" to mapOf("type" to "string")),
                    "required" to listOf("spaceId"),
                ),
            ),
        )

        fun fixedListProvider(
            filters: List<HttpHeadersFilter>,
        ): ObjectProvider<List<HttpHeadersFilter>> = object : ObjectProvider<List<HttpHeadersFilter>> {
            override fun getObject(): List<HttpHeadersFilter> = filters
            override fun getObject(vararg args: Any?): List<HttpHeadersFilter> = filters
            override fun getIfAvailable(): List<HttpHeadersFilter> = filters
            override fun getIfUnique(): List<HttpHeadersFilter> = filters
        }
    }
}
