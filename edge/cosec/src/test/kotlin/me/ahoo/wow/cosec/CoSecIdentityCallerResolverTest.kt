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

package me.ahoo.wow.cosec

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessAttributes
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.internal.InternalHttp
import me.ahoo.wow.http.internal.accessResolveRoutes
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.spi.access.AccessPredicateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.ServerRequest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

/** Direct `CoSec-Identity` header parsing into a full [Caller] preserving roles and claims for internal routes. */
@OptIn(ExperimentalWowApi::class)
class CoSecIdentityCallerResolverTest {
    private class OrderState

    @Suppress("PropertyName", "VariableNaming")
    private object OrderAccess : AccessAttributes<OrderState>() {
        val REGION: AccessAttribute.Single<OrderState, String> =
            AccessAttribute.single("region", String::class.java)
    }
    private fun requestWith(header: String?): ServerRequest {
        val builder = MockServerHttpRequest.post("/wow/internal/access/resolve")
        if (header != null) {
            builder.header(CoSecIdentity.HEADER, header)
        }
        return ServerRequest.create(MockServerWebExchange.from(builder.build()), emptyList())
    }

    @Test
    fun `valid CoSec-Identity resolves full Caller with roles, claims, app, tenant and space`() = runTest {
        val header = CoSecIdentity(
            subject = "alice",
            roles = listOf("auditor", "analyst", "auditor"),
            tenant = "acme",
            app = "insights",
            space = "west",
            ttl = Duration.ofMinutes(10),
            attributes = mapOf(
                "departments" to listOf("sales", "finance"),
                "org" to listOf("/acme/west"),
                // Reserved keys must not override CoSec's verified roles or app.
                Caller.ROLES to listOf("forged-admin"),
                Caller.APP to listOf("forged-app"),
            ),
        ).header()

        val resolver = CoSecIdentityCallerResolver()
        val caller = resolver.resolve(requestWith(header))!!
        caller.subject.assert().isEqualTo("alice")
        caller.tenantId.assert().isEqualTo("acme")
        caller.scope.assert().isEqualTo(Scope(ownerId = "alice", spaceId = "west"))
        caller.app.assert().isEqualTo("insights")
        caller.roles.assert().containsExactly("analyst", "auditor")
        caller.attributes["departments"].assert().containsExactly("sales", "finance")
        caller.attributes["org"].assert().containsExactly("/acme/west")
        caller.service.assert().isFalse()
    }

    @Test
    fun `tenant-level and platform cross-scope roles mirror CoSecCallerResolver options`() = runTest {
        val options = CoSecCallerOptions(
            defaultTenant = "default-t",
            crossScopeRoles = setOf("platform-ops"),
            tenantRoles = setOf("tenant-admin"),
        )
        val resolver = CoSecIdentityCallerResolver(options)

        val tenantAdmin = CoSecIdentity(
            subject = "bob",
            roles = listOf("tenant-admin"),
            tenant = CoSecIdentity.DEFAULT_TENANT,
        ).header()
        val bob = resolver.resolve(requestWith(tenantAdmin))!!
        bob.tenantId.assert().isEqualTo("default-t")
        bob.scope.ownerId.assert().isNull()
        bob.crossScope.assert().isFalse()

        val platformOps = CoSecIdentity(
            subject = "ops",
            roles = listOf("platform-ops"),
            tenant = Caller.PLATFORM_TENANT,
        ).header()
        val ops = resolver.resolve(requestWith(platformOps))!!
        ops.crossScope.assert().isTrue()
    }

    @Test
    fun `missing, malformed, wrong-version, blank-subject or expired CoSec-Identity fails closed as null`() = runTest {
        val now = Instant.now()
        val futureClock = Clock.fixed(now.plusSeconds(600), ZoneOffset.UTC)
        val resolver = CoSecIdentityCallerResolver()

        resolver.resolve(requestWith(null)).assert().isNull()
        resolver.resolve(requestWith("   ")).assert().isNull()
        resolver.resolve(requestWith("!!!not-base64!!!")).assert().isNull()
        resolver.resolve(requestWith(Base64.getUrlEncoder().withoutPadding().encodeToString("not-json".toByteArray())))
            .assert().isNull()

        val wrongVersion = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"v":2,"sub":"alice","auth":{"exp":${now.plusSeconds(300).epochSecond}}}""".toByteArray(),
        )
        resolver.resolve(requestWith(wrongVersion)).assert().isNull()

        val blankSubject = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"v":1,"sub":"  ","auth":{"exp":${now.plusSeconds(300).epochSecond}}}""".toByteArray(),
        )
        resolver.resolve(requestWith(blankSubject)).assert().isNull()

        val missingExp = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"v":1,"sub":"alice","auth":{}}""".toByteArray(),
        )
        resolver.resolve(requestWith(missingExp)).assert().isNull()

        val shortLived = CoSecIdentity("alice", ttl = Duration.ofMinutes(1)).header()
        CoSecIdentityCallerResolver(clock = futureClock).resolve(requestWith(shortLived)).assert().isNull()

        // Non-object JSON and non-integral version are rejected cleanly.
        val arrayPayload = Base64.getUrlEncoder().withoutPadding().encodeToString("[]".toByteArray())
        resolver.resolve(requestWith(arrayPayload)).assert().isNull()
        val stringVersion = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"v":"1","sub":"alice","auth":{"exp":${now.plusSeconds(300).epochSecond}}}""".toByteArray(),
        )
        resolver.resolve(requestWith(stringVersion)).assert().isNull()
    }

    @Test
    fun `oversized integral version or exp and duplicate headers fail closed as null`() = runTest {
        val now = Instant.now()
        val resolver = CoSecIdentityCallerResolver()

        val overflowVersion = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"v":999999999999999999999,"sub":"alice","auth":{"exp":${now.plusSeconds(300).epochSecond}}}"""
                .toByteArray(),
        )
        resolver.resolve(requestWith(overflowVersion)).assert().isNull()

        val overflowExp = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"v":1,"sub":"alice","auth":{"exp":99999999999999999999999}}""".toByteArray(),
        )
        resolver.resolve(requestWith(overflowExp)).assert().isNull()

        val missingVersion = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"sub":"alice","auth":{"exp":${now.plusSeconds(300).epochSecond}}}""".toByteArray(),
        )
        resolver.resolve(requestWith(missingVersion)).assert().isNull()

        val nonIntegralExp = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"v":1,"sub":"alice","auth":{"exp":"${now.plusSeconds(300).epochSecond}"}}""".toByteArray(),
        )
        resolver.resolve(requestWith(nonIntegralExp)).assert().isNull()

        val validHeader = CoSecIdentity("alice", ttl = Duration.ofMinutes(5)).header()
        val duplicateRequest = ServerRequest.create(
            MockServerWebExchange.from(
                MockServerHttpRequest.post("/wow/internal/access/resolve")
                    .header(CoSecIdentity.HEADER, validHeader)
                    .header(CoSecIdentity.HEADER, validHeader)
                    .build(),
            ),
            emptyList(),
        )
        resolver.resolve(duplicateRequest).assert().isNull()
    }

    @Test
    fun `parses comma-separated, scalar, and mixed attribute forms while ignoring blank keys and nested objects`() =
        runTest {
            val exp = Instant.now().plusSeconds(300).epochSecond
            val raw = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{
                    "v":1,
                    "sub":"carol",
                    "roles":["viewer", 123, " "],
                    "auth":{"exp":$exp},
                    "attributes":{
                        "depts":"sales, , ops , sales",
                        "tier":3,
                        "tags":["a", null, {"nested":1}, ["inner"], "b", " "],
                        "nested":{"ignored":true},
                        "empty":null,
                        " ":"blank-key"
                    }
                }""".toByteArray(),
            )
            val caller = CoSecIdentityCallerResolver().parseHeader(raw)!!
            caller.roles.assert().containsExactly("viewer")
            caller.attributes["depts"].assert().containsExactly("sales", "ops")
            caller.attributes["tier"].assert().containsExactly("3")
            caller.attributes["tags"].assert().containsExactly("a", "b")
            caller.attributes.containsKey("nested").assert().isFalse()
            caller.attributes.containsKey("empty").assert().isFalse()
            caller.attributes.containsKey(" ").assert().isFalse()
        }

    @Test
    fun `accessResolveRoutes with CoSecIdentityCallerResolver preserves roles and claims end-to-end`() {
        val order = AggregateType("sales", "order")
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "sales",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "order",
                            state = StateManifest("sales.OrderState"),
                            ownership = Ownership.OWNER,
                            access = listOf(AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)),
                        ),
                    ),
                ),
            ),
        )
        val policy = accessPolicy<OrderState> {
            read { caller ->
                if (caller.hasRole("global-auditor")) allowAll() else OrderAccess.REGION isIn caller.claims("regions")
            }
            write { denyAll() }
        }
        val policies = AccessPolicies.of(manifest, setOf("sales"), listOf(policy), { listOf(order) })
        val router = accessResolveRoutes(manifest, policies, CoSecIdentityCallerResolver())
        val client = WebTestClient.bindToRouterFunction(router).build()

        val analystHeader = CoSecIdentity(
            subject = "alice",
            roles = listOf("analyst"),
            tenant = "acme",
            attributes = mapOf("regions" to listOf("us-east", "eu-west")),
        ).header()
        val body = client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header(CoSecIdentity.HEADER, analystHeader)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"requests":[{"aggregate":"sales.order","queryType":"list"}]}""")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java).returnResult().responseBody!!
        val predicate = AccessPredicateJson.fromJsonNode(WowJson.mapper.readTree(body)["results"][0]["predicate"])
        predicate.assert().isEqualTo(
            AccessPredicate.Comparison(OrderAccess.REGION, AccessOperator.IN, listOf("us-east", "eu-west")),
        )

        val auditorHeader = CoSecIdentity(subject = "boss", roles = listOf("global-auditor"), tenant = "acme").header()
        val auditorBody = client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header(CoSecIdentity.HEADER, auditorHeader)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"requests":[{"aggregate":"sales.order","queryType":"list"}]}""")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java).returnResult().responseBody!!
        AccessPredicateJson.fromJsonNode(WowJson.mapper.readTree(auditorBody)["results"][0]["predicate"])
            .assert().isEqualTo(AccessPredicate.Allowed)
    }
}
