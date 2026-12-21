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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.cloud.client.DefaultServiceInstance
import org.springframework.cloud.client.ServiceInstance
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.core.Ordered
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import java.net.URI

@OptIn(ExperimentalWowApi::class, ExperimentalCoSecApi::class)
class GatewayAffinityEdgeCasesTest {
    private fun route(metadata: Map<String, Any> = emptyMap()): Route =
        Route.async().id("ordering").uri(URI.create("lb://eshop-ordering-service")).predicate { true }.apply {
            metadata.forEach { (k, v) -> metadata(k, v) }
        }.build()

    @Test
    fun `GatewayAffinityConstants parses boolean, string, collection and fallback metadata safely`() {
        GatewayAffinityConstants.isAffinityEnabled(route()).assert().isFalse()
        GatewayAffinityConstants.isAffinityEnabled(
            route(mapOf(GatewayAffinityConstants.METADATA_AFFINITY_ENABLED to "TRUE")),
        ).assert().isTrue()
        GatewayAffinityConstants.isAffinityEnabled(
            route(mapOf(GatewayAffinityConstants.METADATA_AFFINITY_ENABLED to "false")),
        ).assert().isFalse()
        GatewayAffinityConstants.isAffinityEnabled(
            route(mapOf(GatewayAffinityConstants.METADATA_AFFINITY_ENABLED to "maybe")),
        ).assert().isFalse()
        GatewayAffinityConstants.isAffinityEnabled(
            route(mapOf(GatewayAffinityConstants.METADATA_AFFINITY_ENABLED to 123)),
        ).assert().isFalse()

        GatewayAffinityConstants.shouldStripPartitionKey(
            route(mapOf(GatewayAffinityConstants.METADATA_STRIP_PARTITION_KEY to "FALSE")),
        ).assert().isFalse()
        GatewayAffinityConstants.shouldStripPartitionKey(
            route(mapOf(GatewayAffinityConstants.METADATA_STRIP_PARTITION_KEY to "invalid")),
        ).assert().isTrue()

        GatewayAffinityConstants.defaultTenant(
            route(mapOf(GatewayAffinityConstants.METADATA_DEFAULT_TENANT to "  t1  ")),
            "(0)",
        ).assert().isEqualTo("t1")
        GatewayAffinityConstants.defaultTenant(
            route(mapOf(GatewayAffinityConstants.METADATA_DEFAULT_TENANT to "   ")),
            "(0)",
        ).assert().isEqualTo("(0)")
        GatewayAffinityConstants.defaultTenant(
            route(mapOf(GatewayAffinityConstants.METADATA_DEFAULT_TENANT to 42)),
            "(0)",
        ).assert().isEqualTo("(0)")

        GatewayAffinityConstants.excludedPathPrefixes(
            route(mapOf(GatewayAffinityConstants.METADATA_EXCLUDE_PATHS to listOf(" /a/ ", " ", null, "/b/"))),
        ).assert().isEqualTo(listOf("/a/", "/b/"))
        GatewayAffinityConstants.excludedPathPrefixes(
            route(mapOf(GatewayAffinityConstants.METADATA_EXCLUDE_PATHS to "/x/, , /y/")),
        ).assert().isEqualTo(listOf("/x/", "/y/"))
        GatewayAffinityConstants.excludedPathPrefixes(
            route(mapOf(GatewayAffinityConstants.METADATA_EXCLUDE_PATHS to 99)),
        ).assert().isEmpty()
    }

    @Test
    fun `CoSecGatewayTenantResolver enforces PIP-27 provenance, rejects forged or anonymous contexts and maps default tenant`() {
        assertThrows(IllegalArgumentException::class.java) {
            CoSecGatewayTenantResolver("   ")
        }

        val resolver = CoSecGatewayTenantResolver("fallback-tenant")
        val r = route()

        resolver.resolve(emptyMap(), r).assert().isNull()
        resolver.resolve(mapOf(SecurityContext.KEY to "not-a-context"), r).assert().isNull()

        // PIP-27 security regression: forged/unbound SecurityContext in attributes[SecurityContext.KEY] fails closed.
        val forgedPrincipal = mockk<CoSecPrincipal>()
        every { forgedPrincipal.authenticated } returns true
        every { forgedPrincipal.id } returns "alice"
        val forgedCtx = mockk<SecurityContext>()
        every { forgedCtx.principal } returns forgedPrincipal
        every { forgedCtx.tenantId } returns "acme"
        resolver.resolve(mapOf(SecurityContext.KEY to forgedCtx), r).assert().isNull()

        // Pipeline-produced anonymous SecurityContext (authenticated = false) fails closed.
        val anonymousCtx = PipelineFixture.of(platform = PERMIT_ALL).use { fixture ->
            runBlocking { fixture.securityContext(fixture.request("POST", "/eshop-ordering/order/ord-1/pay")) }
        }
        resolver.resolve(mapOf(SecurityContext.KEY to anonymousCtx), r).assert().isNull()

        // Pipeline-produced authenticated SecurityContext resolves tenant and maps CoSec default tenant (0).
        val acmeCtx = PermittedRequest.forSubject(subject = "alice", tenant = "acme")
        resolver.resolve(mapOf(SecurityContext.KEY to acmeCtx), r).assert().isEqualTo("acme")

        val defaultTenantCtx = PermittedRequest.forSubject(
            subject = "alice",
            tenant = SecurityContext.DEFAULT_TENANT_ID,
        )
        resolver.resolve(mapOf(SecurityContext.KEY to defaultTenantCtx), r).assert().isEqualTo("fallback-tenant")
    }

    @Test
    fun `DefaultServiceInstanceNodeIdResolver skips blank metadata and handles null metadata or blank instanceId`() {
        val resolver = DefaultServiceInstanceNodeIdResolver()

        val blankPrimary = DefaultServiceInstance(
            "id-1",
            "svc",
            "10.0.0.1",
            8080,
            false,
            mapOf("wow-node" to "   ", "pod-name" to "  pod-2  "),
        )
        resolver.resolve(blankPrimary).assert().isEqualTo("pod-2")

        val nullMetaAndBlankId = mockk<ServiceInstance>()
        every { nullMetaAndBlankId.metadata } returns null
        every { nullMetaAndBlankId.instanceId } returns "   "
        resolver.resolve(nullMetaAndBlankId).assert().isNull()

        val nullId = mockk<ServiceInstance>()
        every { nullId.metadata } returns emptyMap()
        every { nullId.instanceId } returns null
        resolver.resolve(nullId).assert().isNull()
    }

    @Test
    fun `WowPartitionKeyStripFilter aligns CoSec order contract and handles absent header or route`() {
        val filter = WowPartitionKeyStripFilter()
        filter.supports(HttpHeadersFilter.Type.REQUEST).assert().isTrue()
        filter.supports(HttpHeadersFilter.Type.RESPONSE).assert().isFalse()
        filter.order.assert().isEqualTo(Ordered.LOWEST_PRECEDENCE - 10)
        (filter.order < Ordered.LOWEST_PRECEDENCE).assert().isTrue()

        val noHeaderExchange = MockServerWebExchange.from(MockServerHttpRequest.post("/a/b/c/d"))
        val inputWithoutKey = HttpHeaders().apply { set("X-Keep", "yes") }
        filter.filter(inputWithoutKey, noHeaderExchange).assert().isSameAs(inputWithoutKey)

        // Missing GATEWAY_ROUTE_ATTR still strips Wow-Partition-Key by default.
        val withKey = HttpHeaders().apply {
            set(GatewayAffinityConstants.PARTITION_KEY_HEADER, "ctx.agg/id-1")
            set("X-Keep", "yes")
        }
        val stripped = filter.filter(withKey, noHeaderExchange)
        stripped[GatewayAffinityConstants.PARTITION_KEY_HEADER].assert().isNull()
        stripped.getFirst("X-Keep").assert().isEqualTo("yes")

        // Explicit strip-key=true on route also strips.
        noHeaderExchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route(
            mapOf(GatewayAffinityConstants.METADATA_STRIP_PARTITION_KEY to true),
        )
        filter.filter(withKey, noHeaderExchange)[GatewayAffinityConstants.PARTITION_KEY_HEADER].assert().isNull()
    }

    @Test
    fun `WowRouteHintResponseFilter aligns CoSec order and handles null status, null node and malformed hint`() {
        val registry = PassiveRouteTableRegistry()
        val filter = WowRouteHintResponseFilter(registry)
        filter.supports(HttpHeadersFilter.Type.RESPONSE).assert().isTrue()
        filter.supports(HttpHeadersFilter.Type.REQUEST).assert().isFalse()
        filter.order.assert().isEqualTo(Ordered.LOWEST_PRECEDENCE - 10)
        (filter.order < Ordered.LOWEST_PRECEDENCE).assert().isTrue()

        val ex = MockServerWebExchange.from(MockServerHttpRequest.post("/eshop-ordering/order/ord-1/pay"))
        ex.attributes[GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR] =
            AffinityAttempt("svc", "eshop-ordering", "order", slot = 5, chosenNodeId = null)

        // 503 + state=unavailable with null chosenNodeId strips header without crashing or cooling down.
        ex.response.statusCode = HttpStatus.SERVICE_UNAVAILABLE
        val unavailableHeaders = HttpHeaders().apply {
            set(GatewayAffinityConstants.ROUTE_HINT_HEADER, RouteHintParser.STATE_UNAVAILABLE)
        }
        filter.filter(unavailableHeaders, ex)[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
        registry.hasCooldowns().assert().isFalse()

        // 503 with non-unavailable hint strips header and does not cool down.
        ex.attributes[GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR] =
            AffinityAttempt("svc", "eshop-ordering", "order", slot = 5, chosenNodeId = "node-1")
        val nonUnavailable503 = HttpHeaders().apply {
            set(GatewayAffinityConstants.ROUTE_HINT_HEADER, "c=eshop-ordering;s=5;m=64;o=node-2")
        }
        filter.filter(nonUnavailable503, ex)[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
        registry.hasCooldowns().assert().isFalse()

        // 200 without hint returns original headers untouched; malformed hint is stripped and ignored.
        ex.response.statusCode = HttpStatus.OK
        val plainHeaders = HttpHeaders().apply { set("X-Ok", "1") }
        filter.filter(plainHeaders, ex).assert().isSameAs(plainHeaders)
        val malformedHeaders = HttpHeaders().apply {
            set(GatewayAffinityConstants.ROUTE_HINT_HEADER, "not-a-hint")
        }
        filter.filter(malformedHeaders, ex)[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
        registry.lookup("svc", "eshop-ordering", 5).assert().isNull()

        // 200 with retry cooldown-only attempt (slot = -1) strips header and ignores hint.
        ex.attributes[GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR] =
            AffinityAttempt("svc", "", "", slot = -1, chosenNodeId = "node-1", fromHeader = true)
        filter.filter(nonUnavailable503, ex)[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
        registry.lookup("svc", "eshop-ordering", 5).assert().isNull()

        // Null statusCode on response is safely ignored while still stripping leaked hint.
        val nullStatusEx = MockServerWebExchange.from(MockServerHttpRequest.post("/eshop-ordering/order/ord-1/pay"))
        nullStatusEx.attributes[GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR] =
            AffinityAttempt("svc", "eshop-ordering", "order", slot = 5, chosenNodeId = "node-1")
        filter.filter(nonUnavailable503, nullStatusEx)[GatewayAffinityConstants.ROUTE_HINT_HEADER].assert().isNull()
        registry.lookup("svc", "eshop-ordering", 5).assert().isNull()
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
