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

package me.ahoo.wow.gateway.affinity

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.api.principal.CoSecPrincipal
import me.ahoo.cosec.testkit.PermittedRequest
import me.ahoo.cosec.testkit.PipelineFixture
import me.ahoo.cosec.testkit.webflux.CoSecTestBindings
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cloud.client.DefaultServiceInstance
import org.springframework.cloud.client.ServiceInstance
import org.springframework.cloud.client.loadbalancer.DefaultRequest
import org.springframework.cloud.client.loadbalancer.LoadBalancerClientsProperties
import org.springframework.cloud.client.loadbalancer.Request
import org.springframework.cloud.client.loadbalancer.RequestData
import org.springframework.cloud.client.loadbalancer.RequestDataContext
import org.springframework.cloud.gateway.config.GatewayLoadBalancerProperties
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.cloud.loadbalancer.core.RoundRobinLoadBalancer
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.net.URI
import java.time.Duration
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalWowApi::class, ExperimentalCoSecApi::class)
class WowPartitionAffinityLoadBalancerTest {
    private val serviceId = "eshop-ordering-service"
    private val node1 = DefaultServiceInstance(
        "uid-1",
        serviceId,
        "10.0.0.1",
        8080,
        false,
        mapOf("wow-node" to "ordering-pod-1"),
    )
    private val node2 = DefaultServiceInstance(
        "uid-2",
        serviceId,
        "10.0.0.2",
        8080,
        false,
        mapOf("wow-node" to "ordering-pod-2"),
    )
    private val node3 = DefaultServiceInstance(
        "uid-3",
        serviceId,
        "10.0.0.3",
        8080,
        false,
        mapOf("wow-node" to "ordering-pod-3"),
    )
    private val instances = listOf(node1, node2, node3)

    private val anonymousSecurityContext: SecurityContext by lazy {
        PipelineFixture.of(platform = PERMIT_ALL).use { fixture ->
            runBlocking { fixture.securityContext(fixture.request("POST", "/eshop-ordering/order/ord-88/pay-order")) }
        }
    }

    private fun securityContext(
        principalId: String = "alice",
        tenantId: String = "acme",
        authenticated: Boolean = true,
    ): SecurityContext = if (authenticated) {
        PermittedRequest.forSubject(subject = principalId, tenant = tenantId)
    } else {
        anonymousSecurityContext
    }

    private fun bindSecurity(
        exchange: MockServerWebExchange,
        principalId: String = "alice",
        tenantId: String = "acme",
    ) {
        CoSecTestBindings.bind(exchange, securityContext(principalId, tenantId))
    }

    private fun route(
        affinity: Boolean = true,
        extraMetadata: Map<String, Any> = emptyMap(),
    ): Route = Route.async().id("ordering").uri(URI.create("lb://$serviceId")).predicate { true }.apply {
        if (affinity) {
            metadata(GatewayAffinityConstants.METADATA_AFFINITY_ENABLED, true)
        }
        extraMetadata.forEach { (k, v) -> metadata(k, v) }
    }.build()

    private fun supplierProvider(list: List<ServiceInstance> = instances): ObjectProvider<ServiceInstanceListSupplier> {
        val supplier = object : ServiceInstanceListSupplier {
            override fun getServiceId(): String = serviceId
            override fun get(): Flux<List<ServiceInstance>> = Flux.just(list)
        }
        val provider = mockk<ObjectProvider<ServiceInstanceListSupplier>>()
        every { provider.getIfAvailable(any()) } returns supplier
        every { provider.getIfAvailable() } returns supplier
        return provider
    }

    private fun loadBalancer(
        registry: PassiveRouteTableRegistry = PassiveRouteTableRegistry(),
        list: List<ServiceInstance> = instances,
        defaultTenant: String = "(0)",
        nanoTime: () -> Long = System::nanoTime,
    ): WowPartitionAffinityLoadBalancer {
        val provider = supplierProvider(list)
        return WowPartitionAffinityLoadBalancer(
            serviceId = serviceId,
            serviceInstanceListSupplierProvider = provider,
            delegate = RoundRobinLoadBalancer(provider, serviceId),
            registry = registry,
            tenantResolver = CoSecGatewayTenantResolver(defaultTenant),
            initialPosition = 0,
            nanoTime = nanoTime,
        )
    }

    private fun runThroughScgFilter(
        lb: WowPartitionAffinityLoadBalancer,
        exchange: MockServerWebExchange,
    ): URI {
        val factory = object : LoadBalancerClientFactory(LoadBalancerClientsProperties()) {
            override fun <T : Any> getInstance(name: String, type: Class<T>): T? =
                if (type.isInstance(lb)) type.cast(lb) else null

            override fun <T : Any> getInstances(name: String, type: Class<T>): Map<String, T> = emptyMap()
        }
        val routeToUrl = RouteToRequestUrlFilter()
        val lbFilter = ReactiveLoadBalancerClientFilter(factory, GatewayLoadBalancerProperties())
        val chain = GatewayFilterChain { Mono.empty() }
        routeToUrl.filter(exchange) { ex -> lbFilter.filter(ex, chain) }.block(Duration.ofSeconds(5))
        return checkNotNull(exchange.getAttribute<URI>(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR))
    }

    @Test
    fun `cold start RR records AffinityAttempt, learns from Wow-Route-Hint, hits 0-hop and converges in 1 RTT on handoff`() {
        val registry = PassiveRouteTableRegistry()
        val lb = loadBalancer(registry)
        val responseFilter = WowRouteHintResponseFilter(registry)
        val expectedSlot = Partitioner.slotOf("eshop-ordering", "order", "acme", "ord-42")

        // 1. Cold start: falls back to RR, yet records AffinityAttempt on shared exchange attributes.
        val coldExchange = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/ord-42/pay-order"),
        )
        coldExchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        bindSecurity(coldExchange, "alice", "acme")
        val coldTarget = runThroughScgFilter(lb, coldExchange)
        coldTarget.host.assert().isEqualTo("10.0.0.2")

        val attempt = coldExchange.getAttribute<AffinityAttempt>(GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR)
        attempt.assert().isEqualTo(
            AffinityAttempt(serviceId, "eshop-ordering", "order", expectedSlot, "ordering-pod-2"),
        )

        // Backend forwarded to ordering-pod-3 and attached Wow-Route-Hint; response filter learns & strips it.
        coldExchange.response.statusCode = HttpStatus.OK
        val rawRespHeaders = HttpHeaders().apply {
            set(GatewayAffinityConstants.ROUTE_HINT_HEADER, "c=eshop-ordering;s=$expectedSlot;m=64;o=ordering-pod-3")
            set("X-Keep", "1")
        }
        val filteredHeaders = responseFilter.filter(rawRespHeaders, coldExchange)
        filteredHeaders[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
        filteredHeaders.getFirst("X-Keep").assert().isEqualTo("1")

        // 2. Warm steady state: hits ordering-pod-3 directly (0-hop).
        val warmExchange = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/ord-42/ship-order"),
        )
        warmExchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        warmExchange.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        runThroughScgFilter(lb, warmExchange).host.assert().isEqualTo("10.0.0.3")

        // 3. Ownership handoff to ordering-pod-1: single forwarded hint converges in 1 RTT.
        warmExchange.response.statusCode = HttpStatus.OK
        responseFilter.filter(
            HttpHeaders().apply {
                set(
                    GatewayAffinityConstants.ROUTE_HINT_HEADER,
                    "c=eshop-ordering;s=$expectedSlot;m=64;o=ordering-pod-1",
                )
            },
            warmExchange,
        )
        val afterHandoff = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/ord-42/cancel-order"),
        )
        afterHandoff.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        afterHandoff.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        runThroughScgFilter(lb, afterHandoff).host.assert().isEqualTo("10.0.0.1")
    }

    @Test
    fun `slot mismatch discards hint to prevent cache poisoning and skips aggregate for short TTL`() {
        val clock = AtomicLong(100L)
        val registry = PassiveRouteTableRegistry(mismatchSkipTtl = Duration.ofSeconds(30), nanoTime = clock::get)
        val lb = loadBalancer(registry)
        val responseFilter = WowRouteHintResponseFilter(registry)
        val mySlot = Partitioner.slotOf("eshop-ordering", "order", "acme", "ord-9")
        val differentSlot = (mySlot + 1) and 0x0FFF

        val exchange = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/ord-9/pay-order"),
        )
        exchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        exchange.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        runThroughScgFilter(lb, exchange)

        exchange.response.statusCode = HttpStatus.OK
        val cleaned = responseFilter.filter(
            HttpHeaders().apply {
                set(
                    GatewayAffinityConstants.ROUTE_HINT_HEADER,
                    "c=eshop-ordering;s=$differentSlot;m=64;o=ordering-pod-3",
                )
            },
            exchange,
        )
        cleaned[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()

        // Table must NOT be poisoned, and (serviceId, ctx, agg) must be marked skipped.
        registry.lookup(serviceId, "eshop-ordering", mySlot).assert().isNull()
        registry.lookup(serviceId, "eshop-ordering", differentSlot).assert().isNull()
        registry.isSkipped(serviceId, "eshop-ordering", "order").assert().isTrue()

        // Subsequent request skips affinity and does NOT record AffinityAttempt.
        val nextExchange = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/ord-9/pay-order"),
        )
        nextExchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        nextExchange.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        runThroughScgFilter(lb, nextExchange)
        nextExchange.getAttribute<AffinityAttempt>(GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR).assert().isNull()
    }

    @Test
    fun `spoofed Wow-Partition-Key mismatch never triggers skip-set DoS and context mismatch never poisons table`() {
        val registry = PassiveRouteTableRegistry()
        val lb = loadBalancer(registry)
        val responseFilter = WowRouteHintResponseFilter(registry)
        val spoofedSlot = Partitioner.slotOf("eshop-ordering", "order", "acme", "fake-id")
        val realSlot = (spoofedSlot + 7) and 0x0FFF

        // 1. Client supplies spoofed Wow-Partition-Key header (fromHeader = true): mismatch must NOT markSkipped.
        val spoofExchange = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/real-id/pay-order")
                .header(GatewayAffinityConstants.PARTITION_KEY_HEADER, "eshop-ordering.order/fake-id"),
        )
        spoofExchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        spoofExchange.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        runThroughScgFilter(lb, spoofExchange)

        spoofExchange.response.statusCode = HttpStatus.OK
        responseFilter.filter(
            HttpHeaders().apply {
                set(GatewayAffinityConstants.ROUTE_HINT_HEADER, "c=eshop-ordering;s=$realSlot;m=64;o=ordering-pod-3")
            },
            spoofExchange,
        )
        registry.lookup(serviceId, "eshop-ordering", spoofedSlot).assert().isNull()
        registry.lookup(serviceId, "eshop-ordering", realSlot).assert().isNull()
        registry.isSkipped(serviceId, "eshop-ordering", "order").assert().isFalse()

        // 2. Cross-context 12-bit slot collision (same slot, different context) is rejected and does not poison table.
        val collisionExchange = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/fake-id/pay-order")
                .header(GatewayAffinityConstants.PARTITION_KEY_HEADER, "eshop-ordering.order/fake-id"),
        )
        collisionExchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        collisionExchange.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        runThroughScgFilter(lb, collisionExchange)

        collisionExchange.response.statusCode = HttpStatus.OK
        responseFilter.filter(
            HttpHeaders().apply {
                set(
                    GatewayAffinityConstants.ROUTE_HINT_HEADER,
                    "c=other-context;s=$spoofedSlot;m=64;o=ordering-pod-2",
                )
            },
            collisionExchange,
        )
        registry.lookup(serviceId, "eshop-ordering", spoofedSlot).assert().isNull()
        registry.lookup(serviceId, "other-context", spoofedSlot).assert().isNull()
    }

    @Test
    fun `non-200 or multi-valued Wow-Route-Hint headers are stripped and ignored`() {
        val registry = PassiveRouteTableRegistry()
        val lb = loadBalancer(registry)
        val responseFilter = WowRouteHintResponseFilter(registry)
        val spoofedSlot = Partitioner.slotOf("eshop-ordering", "order", "acme", "fake-id")

        val multiHeaderExchange = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/fake-id/pay-order"),
        )
        multiHeaderExchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        multiHeaderExchange.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        runThroughScgFilter(lb, multiHeaderExchange)

        multiHeaderExchange.response.statusCode = HttpStatus.OK
        val multiResp = HttpHeaders().apply {
            add(GatewayAffinityConstants.ROUTE_HINT_HEADER, "c=eshop-ordering;s=$spoofedSlot;m=64;o=ordering-pod-2")
            add(GatewayAffinityConstants.ROUTE_HINT_HEADER, "c=eshop-ordering;s=$spoofedSlot;m=64;o=ordering-pod-3")
        }
        responseFilter.filter(multiResp, multiHeaderExchange)[GatewayAffinityConstants.ROUTE_HINT_HEADER]
            .assert().isNull()
        registry.lookup(serviceId, "eshop-ordering", spoofedSlot).assert().isNull()

        multiHeaderExchange.response.statusCode = HttpStatus.ACCEPTED
        val acceptedResp = HttpHeaders().apply {
            set(GatewayAffinityConstants.ROUTE_HINT_HEADER, "c=eshop-ordering;s=$spoofedSlot;m=64;o=ordering-pod-2")
        }
        responseFilter.filter(acceptedResp, multiHeaderExchange)[GatewayAffinityConstants.ROUTE_HINT_HEADER]
            .assert().isNull()
        registry.lookup(serviceId, "eshop-ordering", spoofedSlot).assert().isNull()
    }

    @Test
    fun `Wow-Route-Hint is stripped globally even on non-affinity routes and Wow-Partition-Key is stripped by default`() {
        val registry = PassiveRouteTableRegistry()
        val responseFilter = WowRouteHintResponseFilter(registry)
        val stripFilter = WowPartitionKeyStripFilter()

        val plainExchange = MockServerWebExchange.from(
            MockServerHttpRequest.post("/other/path")
                .header(GatewayAffinityConstants.PARTITION_KEY_HEADER, "eshop-ordering.order/ord-1"),
        )
        plainExchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route(affinity = false)

        val strippedReq = stripFilter.filter(plainExchange.request.headers, plainExchange)
        strippedReq[GatewayAffinityConstants.PARTITION_KEY_HEADER].assert().isNull()

        val optOutExchange = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/ord-1/pay-order")
                .header(GatewayAffinityConstants.PARTITION_KEY_HEADER, "eshop-ordering.order/ord-1"),
        )
        optOutExchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route(
            extraMetadata = mapOf(GatewayAffinityConstants.METADATA_STRIP_PARTITION_KEY to false),
        )
        stripFilter.filter(optOutExchange.request.headers, optOutExchange)
            .getFirst(GatewayAffinityConstants.PARTITION_KEY_HEADER)
            .assert().isEqualTo("eshop-ordering.order/ord-1")

        val leakedResp = HttpHeaders().apply {
            set(GatewayAffinityConstants.ROUTE_HINT_HEADER, "c=eshop-ordering;s=1;m=64;o=ordering-pod-1")
        }
        responseFilter.filter(leakedResp, plainExchange)[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
    }

    @Test
    fun `503 with state=unavailable cools down node including retries, while plain 503 does not`() {
        val clock = AtomicLong(1_000L)
        val registry = PassiveRouteTableRegistry(cooldownTtl = Duration.ofSeconds(8), nanoTime = clock::get)
        val lb = loadBalancer(registry)
        val responseFilter = WowRouteHintResponseFilter(registry)
        val slot = Partitioner.slotOf("eshop-ordering", "order", "acme", "ord-55")
        registry.record(serviceId, "eshop-ordering", slot, 64, "ordering-pod-1")

        // Plain 503 without state=unavailable (e.g. transient storage error) must NOT cool down the node.
        val storageErrExchange = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/ord-55/pay-order"),
        )
        storageErrExchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        storageErrExchange.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        runThroughScgFilter(lb, storageErrExchange).host.assert().isEqualTo("10.0.0.1")

        storageErrExchange.response.statusCode = HttpStatus.SERVICE_UNAVAILABLE
        responseFilter.filter(HttpHeaders(), storageErrExchange)
        registry.isCooledDown(serviceId, "ordering-pod-1").assert().isFalse()

        // Lifecycle 503 with Wow-Route-Hint: state=unavailable cools down ordering-pod-1 and strips header.
        val standbyHeaders = HttpHeaders().apply {
            set(GatewayAffinityConstants.ROUTE_HINT_HEADER, RouteHintParser.STATE_UNAVAILABLE)
        }
        val strippedStandby = responseFilter.filter(standbyHeaders, storageErrExchange)
        strippedStandby[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
        registry.isCooledDown(serviceId, "ordering-pod-1").assert().isTrue()

        // Retry (retry_iteration = 1) avoids ordering-pod-1; if the retry target also returns 503 state=unavailable,
        // it is cooled down too while never updating route table or skip set.
        val firstRetry = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/ord-55/pay-order"),
        )
        firstRetry.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        firstRetry.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        firstRetry.attributes[GatewayAffinityConstants.RETRY_ITERATION_ATTR] = 1
        val retryTarget = runThroughScgFilter(lb, firstRetry)
        retryTarget.host.assert().isNotEqualTo("10.0.0.1")
        val retryAttempt = checkNotNull(
            firstRetry.getAttribute<AffinityAttempt>(GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR),
        )
        val secondDownNode = checkNotNull(retryAttempt.chosenNodeId)
        firstRetry.response.statusCode = HttpStatus.SERVICE_UNAVAILABLE
        responseFilter.filter(standbyHeaders, firstRetry)
        registry.isCooledDown(serviceId, secondDownNode).assert().isTrue()

        // Subsequent retries avoid BOTH cooled-down nodes.
        repeat(4) {
            val retryExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/eshop-ordering/order/ord-55/pay-order"),
            )
            retryExchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
            retryExchange.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
            retryExchange.attributes[GatewayAffinityConstants.RETRY_ITERATION_ATTR] = 2
            val chosen = runThroughScgFilter(lb, retryExchange)
            chosen.host.assert().isNotEqualTo("10.0.0.1")
            chosen.host.assert().isNotEqualTo(retryTarget.host)
        }
    }

    @Test
    fun `different modulus hint replaces table and SSRF unknown owner falls back safely to live whitelist`() {
        val registry = PassiveRouteTableRegistry()
        val lb = loadBalancer(registry)
        val responseFilter = WowRouteHintResponseFilter(registry)

        val slot = Partitioner.slotOf("eshop-ordering", "order", "acme", "ord-split")
        registry.record(serviceId, "eshop-ordering", slot, 64, "ordering-pod-1")

        val ex = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/ord-split/pay-order"),
        )
        ex.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        ex.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        runThroughScgFilter(lb, ex).host.assert().isEqualTo("10.0.0.1")

        // A hint with another modulus (m=64 -> m=128) replaces the table and assigns this slot to ordering-pod-2.
        ex.response.statusCode = HttpStatus.OK
        responseFilter.filter(
            HttpHeaders().apply {
                set(GatewayAffinityConstants.ROUTE_HINT_HEADER, "c=eshop-ordering;s=$slot;m=128;o=ordering-pod-2")
            },
            ex,
        )
        registry.tableOf(serviceId, "eshop-ordering")!!.modulus.assert().isEqualTo(128)

        val afterSplit = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/ord-split/pay-order"),
        )
        afterSplit.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        afterSplit.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        runThroughScgFilter(lb, afterSplit).host.assert().isEqualTo("10.0.0.2")

        // SSRF defense: unknown owner id never gets dialed; falls back safely to a discovered instance.
        registry.record(serviceId, "eshop-ordering", slot, 128, "169.254.169.254")
        val ssrfCheck = MockServerWebExchange.from(
            MockServerHttpRequest.post("/eshop-ordering/order/ord-split/pay-order"),
        )
        ssrfCheck.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route()
        ssrfCheck.attributes[SecurityContext.KEY] = securityContext("alice", "acme")
        val resolved = runThroughScgFilter(lb, ssrfCheck)
        setOf("10.0.0.1", "10.0.0.2", "10.0.0.3").assert().contains(resolved.host)
    }

    @Test
    fun `CoSec default tenant override, unauthenticated fail-closed and StripPrefix rewritten rawPath work accurately`() {
        val registry = PassiveRouteTableRegistry()
        val lb = loadBalancer(registry, defaultTenant = "global-default")

        // Route overrides CoSec default tenant (0) -> "shop-tenant".
        val slot = Partitioner.slotOf("eshop-ordering", "order", "shop-tenant", "ord-88")
        registry.record(serviceId, "eshop-ordering", slot, 64, "ordering-pod-3")

        // Simulate StripPrefix: incoming request has /api prefix, rewritten GATEWAY_REQUEST_URL_ATTR omits /api.
        val request = MockServerHttpRequest.post("/api/eshop-ordering/order/ord-88/pay-order").build()
        val attributes = mutableMapOf<String, Any>(
            ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR to route(
                extraMetadata = mapOf(GatewayAffinityConstants.METADATA_DEFAULT_TENANT to "shop-tenant"),
            ),
            ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR to URI.create("lb://$serviceId/eshop-ordering/order/ord-88/pay-order"),
            SecurityContext.KEY to securityContext("alice", SecurityContext.DEFAULT_TENANT_ID, authenticated = true),
        )
        val lbRequest: Request<RequestDataContext> =
            DefaultRequest(RequestDataContext(RequestData(request, attributes)))
        val response = lb.choose(lbRequest).block(Duration.ofSeconds(5))
        response!!.server!!.host.assert().isEqualTo("10.0.0.3")

        // Unauthenticated pipeline principal fails closed to RR with no AffinityAttempt recorded.
        val anonAttrs = mutableMapOf<String, Any>(
            ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR to route(),
            ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR to URI.create("lb://$serviceId/eshop-ordering/order/ord-88/pay-order"),
            SecurityContext.KEY to securityContext("", "acme", authenticated = false),
        )
        lb.choose(DefaultRequest(RequestDataContext(RequestData(request, anonAttrs)))).block(Duration.ofSeconds(5))
        anonAttrs[GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR].assert().isNull()

        // PIP-27: forged/unbound SecurityContext manually placed in attributes fails closed to RR.
        val forgedPrincipal = mockk<CoSecPrincipal>()
        every { forgedPrincipal.id } returns "alice"
        every { forgedPrincipal.authenticated } returns true
        val forgedCtx = mockk<SecurityContext>()
        every { forgedCtx.principal } returns forgedPrincipal
        every { forgedCtx.tenantId } returns "shop-tenant"
        val forgedAttrs = mutableMapOf<String, Any>(
            ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR to route(),
            ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR to URI.create("lb://$serviceId/eshop-ordering/order/ord-88/pay-order"),
            SecurityContext.KEY to forgedCtx,
        )
        lb.choose(DefaultRequest(RequestDataContext(RequestData(request, forgedAttrs)))).block(Duration.ofSeconds(5))
        forgedAttrs[GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR].assert().isNull()
    }

    @Test
    fun `delegates non-RequestDataContext, disabled route, GET and falls back to requestData url`() {
        val registry = PassiveRouteTableRegistry()
        val lb = loadBalancer(registry)
        val reqSlot = Partitioner.slotOfRequest("eshop-ordering", "order", "acme", "req-99")
        registry.record(serviceId, "eshop-ordering", reqSlot, 64, "ordering-pod-3")

        // Non-RequestDataContext delegates to RR.
        lb.choose(DefaultRequest("raw-context")).block(Duration.ofSeconds(5))!!.hasServer().assert().isTrue()

        // Missing route or wow-affinity=false delegates to RR.
        val postReq = MockServerHttpRequest.post("/eshop-ordering/order/ord-1/pay-order").build()
        lb.choose(DefaultRequest(RequestDataContext(RequestData(postReq, mutableMapOf()))))
            .block(Duration.ofSeconds(5))!!.hasServer().assert().isTrue()

        val disabledAttrs = mutableMapOf<String, Any>(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR to route(false))
        lb.choose(DefaultRequest(RequestDataContext(RequestData(postReq, disabledAttrs))))
            .block(Duration.ofSeconds(5))!!.hasServer().assert().isTrue()
        disabledAttrs[GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR].assert().isNull()

        // Non-extractable GET delegates without recording attempt.
        val getReq = MockServerHttpRequest.get("/eshop-ordering/order/ord-1/state").build()
        val getAttrs = mutableMapOf<String, Any>(
            ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR to route(),
            SecurityContext.KEY to securityContext("alice", "acme"),
        )
        lb.choose(DefaultRequest(RequestDataContext(RequestData(getReq, getAttrs))))
            .block(Duration.ofSeconds(5))!!.hasServer().assert().isTrue()
        getAttrs[GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR].assert().isNull()

        // Absent GATEWAY_REQUEST_URL_ATTR falls back to requestData.url.rawPath and supports ?requestId hashing.
        val creationReq = MockServerHttpRequest.post("/eshop-ordering/order/submit-order")
            .header(GatewayAffinityConstants.PARTITION_KEY_HEADER, "eshop-ordering.order?req-99")
            .build()
        val creationAttrs = mutableMapOf<String, Any>(
            ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR to route(),
            SecurityContext.KEY to securityContext("alice", "acme"),
        )
        val resp = lb.choose(DefaultRequest(RequestDataContext(RequestData(creationReq, creationAttrs))))
            .block(Duration.ofSeconds(5))!!
        resp.server!!.host.assert().isEqualTo("10.0.0.3")
    }

    @Test
    fun `handles empty instances and read-only attributes safely on normal and retry paths`() {
        val registry = PassiveRouteTableRegistry()
        val postReq = MockServerHttpRequest.post("/eshop-ordering/order/ord-1/pay-order").build()

        // Empty instance list returns EmptyResponse on both normal request and retry.
        val emptyLb = loadBalancer(registry, list = emptyList())
        val normalAttrs = mutableMapOf<String, Any>(
            ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR to route(),
            SecurityContext.KEY to securityContext("alice", "acme"),
        )
        emptyLb.choose(DefaultRequest(RequestDataContext(RequestData(postReq, normalAttrs))))
            .block(Duration.ofSeconds(5))!!.hasServer().assert().isFalse()
        normalAttrs[GatewayAffinityConstants.RETRY_ITERATION_ATTR] = 1
        emptyLb.choose(DefaultRequest(RequestDataContext(RequestData(postReq, normalAttrs))))
            .block(Duration.ofSeconds(5))!!.hasServer().assert().isFalse()

        // Unmodifiable attributes map safely ignores UnsupportedOperationException on normal and retry paths.
        val lb = loadBalancer(registry)
        val roNormal = Collections.unmodifiableMap(
            mapOf<String, Any>(
                ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR to route(),
                SecurityContext.KEY to securityContext("alice", "acme"),
            ),
        )
        lb.choose(DefaultRequest(RequestDataContext(RequestData(postReq, roNormal))))
            .block(Duration.ofSeconds(5))!!.hasServer().assert().isTrue()
        val roRetry = Collections.unmodifiableMap(
            mapOf<String, Any>(
                ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR to route(),
                GatewayAffinityConstants.RETRY_ITERATION_ATTR to 1,
            ),
        )
        lb.choose(DefaultRequest(RequestDataContext(RequestData(postReq, roRetry))))
            .block(Duration.ofSeconds(5))!!.hasServer().assert().isTrue()
    }

    @Test
    fun `handles unresolved owner warn throttle, all-cooled-down fallback and null-id instances`() {
        val clock = AtomicLong(10_000_000_000L)
        val registry = PassiveRouteTableRegistry(nanoTime = clock::get)
        val postReq = MockServerHttpRequest.post("/eshop-ordering/order/ord-1/pay-order").build()
        val slot = Partitioner.slotOf("eshop-ordering", "order", "acme", "ord-1")

        // Unresolved owner triggers rate-limited WARN (throttled within 60s, re-checked after +61s).
        val lb = loadBalancer(registry, nanoTime = clock::get)
        registry.record(serviceId, "eshop-ordering", slot, 64, "ghost-pod")
        val reqAttrs = mutableMapOf<String, Any>(
            ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR to route(),
            SecurityContext.KEY to securityContext("alice", "acme"),
        )
        lb.choose(DefaultRequest(RequestDataContext(RequestData(postReq, reqAttrs))))
            .block(Duration.ofSeconds(5))!!.hasServer().assert().isTrue()
        lb.choose(DefaultRequest(RequestDataContext(RequestData(postReq, reqAttrs))))
            .block(Duration.ofSeconds(5))!!.hasServer().assert().isTrue()
        clock.addAndGet(Duration.ofSeconds(61).toNanos())
        lb.choose(DefaultRequest(RequestDataContext(RequestData(postReq, reqAttrs))))
            .block(Duration.ofSeconds(5))!!.hasServer().assert().isTrue()

        // Cooled-down ghost-pod skips unresolved warn; all-cooled-down falls back to full list; null-id stays healthy.
        registry.markCooledDown(serviceId, "ghost-pod")
        registry.markCooledDown(serviceId, "ordering-pod-1")
        registry.markCooledDown(serviceId, "ordering-pod-2")
        registry.markCooledDown(serviceId, "ordering-pod-3")
        lb.choose(DefaultRequest(RequestDataContext(RequestData(postReq, reqAttrs))))
            .block(Duration.ofSeconds(5))!!.hasServer().assert().isTrue()

        val nullIdInstance = mockk<ServiceInstance>()
        every { nullIdInstance.metadata } returns emptyMap()
        every { nullIdInstance.instanceId } returns null
        every { nullIdInstance.host } returns "10.0.0.9"
        val nullIdLb = loadBalancer(registry, list = listOf(node1, nullIdInstance), nanoTime = clock::get)
        nullIdLb.choose(DefaultRequest(RequestDataContext(RequestData(postReq, reqAttrs))))
            .block(Duration.ofSeconds(5))!!.server!!.host.assert().isEqualTo("10.0.0.9")
    }

    private companion object {
        const val PERMIT_ALL = """
            {
              "schema": 2,
              "revision": 1,
              "publishedAt": "2026-12-21T00:00:00Z",
              "policies": [{ "id": "all", "statements": [{ "name": "all", "effect": "allow", "action": "*" }] }],
              "bindings": [{ "id": "all", "subject": "*", "app": "*", "space": "*", "policy": "all" }]
            }
        """
    }
}
