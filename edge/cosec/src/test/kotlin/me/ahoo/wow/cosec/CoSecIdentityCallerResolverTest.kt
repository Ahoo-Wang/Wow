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
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.identity.IdentityCodec
import me.ahoo.cosec.model.scope.HostScope
import me.ahoo.cosec.runtime.http.Cookies
import me.ahoo.cosec.runtime.http.Headers
import me.ahoo.cosec.runtime.http.HttpFacts
import me.ahoo.cosec.runtime.identity.IdentityGate
import me.ahoo.cosec.spi.identity.Identity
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
@OptIn(ExperimentalWowApi::class, InternalCoSecApi::class, ExperimentalCoSecApi::class)
class CoSecIdentityCallerResolverTest {
    private class OrderState

    @Suppress("PropertyName", "VariableNaming")
    private object OrderAccess : AccessAttributes<OrderState>() {
        val REGION: AccessAttribute.Single<OrderState, String> =
            AccessAttribute.single("region", String::class.java)
    }

    private fun encodeJson(json: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())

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
                // Reserved keys do not override CoSec's verified roles or app.
                Caller.ROLES to listOf("other-role"),
                Caller.APP to listOf("other-app"),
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

    private suspend fun callerThroughCoSecGate(
        gate: IdentityGate,
        contextResolver: CoSecCallerResolver,
        header: String,
    ): Caller {
        val outcome = gate.evaluate(
            HttpFacts(
                method = "POST",
                rawPath = "/wow/internal/access/resolve",
                rawQuery = null,
                headers = Headers.of(mapOf(CoSecIdentity.HEADER to listOf(header))),
                cookies = Cookies.of(emptyMap()),
                remoteAddress = "10.0.0.1",
                host = HostScope(null),
            ),
        )
        return contextResolver.callerOf(checkNotNull(outcome.security).securityContext)!!
    }

    private fun sampleIdentities(now: Instant): List<Identity> {
        val credential = Identity.Credential(
            method = Identity.Method.JWT,
            kind = Identity.Credential.Kind.PERSON,
            id = "jti-1",
            expiresAt = now.plusSeconds(600),
            issuedAt = now,
        )
        return listOf(
            Identity(
                tenant = "acme",
                subject = "alice",
                app = "insights",
                space = "west",
                roles = setOf("auditor", "analyst"),
                credential = credential,
                issuedAt = now,
                requestId = "rid-1",
                claims = mapOf(
                    "departments" to "sales, finance",
                    "tier" to 3L,
                    "active" to true,
                    "ratio" to 1.5,
                    Caller.ROLES to "ignored-role",
                    Caller.APP to "ignored-app",
                ),
            ),
            Identity(
                tenant = CoSecIdentity.DEFAULT_TENANT,
                subject = "bob",
                app = "",
                space = "",
                roles = setOf("tenant-admin"),
                credential = credential,
                issuedAt = now,
                requestId = "rid-2",
            ),
            Identity(
                tenant = Caller.PLATFORM_TENANT,
                subject = "ops",
                app = "console",
                space = "",
                roles = setOf("platform-ops"),
                credential = credential,
                issuedAt = now,
                requestId = "rid-3",
            ),
        )
    }

    @Test
    fun `reads real headers serialized by CoSec's own codec identically to CoSecCallerResolver`() = runTest {
        val now = Instant.parse("2026-12-25T12:00:00Z")
        val clock = Clock.fixed(now, ZoneOffset.UTC)
        val options = CoSecCallerOptions(
            defaultTenant = "home",
            crossScopeRoles = setOf("platform-ops"),
            tenantRoles = setOf("tenant-admin"),
        )
        val identityResolver = CoSecIdentityCallerResolver(options, clock)
        val contextResolver = CoSecCallerResolver(options)
        val gate = IdentityGate(clock = clock)

        for (identity in sampleIdentities(now)) {
            val encoded = IdentityCodec.encode(identity)
            val fromHeader = identityResolver.parseHeader(encoded)!!
            val fromGate = callerThroughCoSecGate(gate, contextResolver, encoded)
            fromHeader.assert().isEqualTo(fromGate)
        }
    }

    @Test
    fun `missing, malformed, wrong-version, blank-subject or expired CoSec-Identity fails closed as null`() = runTest {
        val now = Instant.now()
        val exp = now.plusSeconds(300).epochSecond
        val futureClock = Clock.fixed(now.plusSeconds(600), ZoneOffset.UTC)
        val resolver = CoSecIdentityCallerResolver()

        resolver.resolve(requestWith(null)).assert().isNull()
        resolver.resolve(requestWith("   ")).assert().isNull()
        resolver.parseHeader("").assert().isNull()
        resolver.resolve(requestWith("!!!not-base64!!!")).assert().isNull()
        resolver.resolve(requestWith(encodeJson("not-json"))).assert().isNull()
        resolver.parseHeader(encodeJson("   ")).assert().isNull()

        val wrongVersion = encodeJson("""{"v":2,"tenant":"acme","sub":"alice","auth":{"exp":$exp}}""")
        resolver.resolve(requestWith(wrongVersion)).assert().isNull()

        val blankSubject = encodeJson("""{"v":1,"tenant":"acme","sub":"  ","auth":{"exp":$exp}}""")
        resolver.resolve(requestWith(blankSubject)).assert().isNull()

        val missingExp = encodeJson("""{"v":1,"tenant":"acme","sub":"alice","auth":{}}""")
        resolver.resolve(requestWith(missingExp)).assert().isNull()

        val shortLived = CoSecIdentity("alice", ttl = Duration.ofMinutes(1)).header()
        CoSecIdentityCallerResolver(clock = futureClock).resolve(requestWith(shortLived)).assert().isNull()

        // Non-object JSON and non-integral version are refused cleanly.
        resolver.resolve(requestWith(encodeJson("[]"))).assert().isNull()
        val stringVersion = encodeJson("""{"v":"1","tenant":"acme","sub":"alice","auth":{"exp":$exp}}""")
        resolver.resolve(requestWith(stringVersion)).assert().isNull()
    }

    @Test
    fun `an identity missing or carrying a malformed tenant is refused`() = runTest {
        val exp = Instant.now().plusSeconds(300).epochSecond
        val resolver = CoSecIdentityCallerResolver(CoSecCallerOptions(defaultTenant = "home"))

        listOf(
            """{"v":1,"sub":"alice","auth":{"exp":$exp}}""",
            """{"v":1,"tenant":"","sub":"alice","auth":{"exp":$exp}}""",
            """{"v":1,"tenant":"   ","sub":"alice","auth":{"exp":$exp}}""",
            """{"v":1,"tenant":null,"sub":"alice","auth":{"exp":$exp}}""",
            """{"v":1,"tenant":123,"sub":"alice","auth":{"exp":$exp}}""",
            """{"v":1,"tenant":true,"sub":"alice","auth":{"exp":$exp}}""",
            """{"v":1,"tenant":[],"sub":"alice","auth":{"exp":$exp}}""",
            """{"v":1,"tenant":{},"sub":"alice","auth":{"exp":$exp}}""",
        ).forEach { json ->
            resolver.parseHeader(encodeJson(json)).assert().describedAs(json).isNull()
        }

        val defaultTenant = encodeJson("""{"v":1,"tenant":"(0)","sub":"alice","auth":{"exp":$exp}}""")
        resolver.parseHeader(defaultTenant)!!.tenantId.assert().isEqualTo("home")
    }

    @Test
    fun `an identity naming a critical extension this resolver does not handle or omitting a listed member is refused`() =
        runTest {
            val exp = Instant.now().plusSeconds(300).epochSecond
            val resolver = CoSecIdentityCallerResolver()

            val emptyCrit = encodeJson("""{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"crit":[]}""")
            resolver.parseHeader(emptyCrit)!!.subject.assert().isEqualTo("alice")

            val handledCrit = encodeJson(
                """{
                    "v":1,
                    "tenant":"acme",
                    "sub":"alice",
                    "scope":{"app":"shop","space":"east"},
                    "roles":["viewer"],
                    "auth":{"exp":$exp},
                    "claims":{"region":"east"},
                    "crit":["tenant","scope.app","claims","auth.exp"]
                }""",
            )
            val caller = resolver.parseHeader(handledCrit)!!
            caller.tenantId.assert().isEqualTo("acme")
            caller.app.assert().isEqualTo("shop")
            caller.attributes["region"].assert().containsExactly("east")

            val tooManyCrit = (1..17).joinToString(",") { "\"ext_$it\"" }
            listOf(
                // Unknown critical extension.
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"x_ext":true,"crit":["x_ext"]}""",
                // CoSec members this resolver does not read or enforce.
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp,"capped":true},"crit":["auth.capped"]}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"memberships":{"spaces":{},"attachments":[]},"crit":["memberships"]}""",
                // Known member named in crit but absent from the payload.
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"crit":["claims"]}""",
                """{"v":1,"tenant":"acme","sub":"alice","scope":{"app":"shop"},"auth":{"exp":$exp},"crit":["scope.space"]}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"crit":["scope.app"]}""",
                // Malformed crit shapes, invalid paths, duplicates, and > 16 entries.
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"crit":null}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"crit":"tenant"}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"crit":[123]}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"crit":["BAD"]}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"crit":["tenant","tenant"]}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"crit":[$tooManyCrit]}""",
            ).forEach { json ->
                resolver.parseHeader(encodeJson(json)).assert().describedAs(json).isNull()
            }
        }

    @Test
    fun `oversized integral version or exp, malformed framing or members, and duplicate headers fail closed as null`() =
        runTest {
            val now = Instant.now()
            val exp = now.plusSeconds(300).epochSecond
            val resolver = CoSecIdentityCallerResolver()

            val overflowVersion = encodeJson(
                """{"v":999999999999999999999,"tenant":"acme","sub":"alice","auth":{"exp":$exp}}""",
            )
            resolver.resolve(requestWith(overflowVersion)).assert().isNull()

            val overflowExp = encodeJson(
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":99999999999999999999999}}""",
            )
            resolver.resolve(requestWith(overflowExp)).assert().isNull()

            val missingVersion = encodeJson("""{"tenant":"acme","sub":"alice","auth":{"exp":$exp}}""")
            resolver.resolve(requestWith(missingVersion)).assert().isNull()

            val nonIntegralExp = encodeJson("""{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":"$exp"}}""")
            resolver.resolve(requestWith(nonIntegralExp)).assert().isNull()

            // Padded base64url, oversize headers, duplicate JSON keys, and wrong-typed members are refused.
            val padded = Base64.getUrlEncoder().encodeToString(
                """{"v":1,"tenant":"acme","sub":"ali","auth":{"exp":$exp}}""".toByteArray(),
            )
            padded.endsWith('=').assert().isTrue()
            resolver.parseHeader(padded).assert().isNull()

            val oversize = "a".repeat(8193)
            resolver.parseHeader(oversize).assert().isNull()

            listOf(
                """{"v":1,"tenant":"acme","tenant":"(0)","sub":"alice","auth":{"exp":$exp}}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":"bad"}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"scope":"bad"}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"scope":{"app":1}}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"scope":{"space":true}}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"roles":"viewer"}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"claims":[]}""",
                """{"v":1,"tenant":"acme","sub":"alice","auth":{"exp":$exp},"claims":null}""",
            ).forEach { json ->
                resolver.parseHeader(encodeJson(json)).assert().describedAs(json).isNull()
            }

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
    fun `parses published claims member while ignoring non-published attributes member, blank keys and nested objects`() =
        runTest {
            val exp = Instant.now().plusSeconds(300).epochSecond
            val raw = encodeJson(
                """{
                    "v":1,
                    "tenant":"acme",
                    "sub":"carol",
                    "roles":["viewer", 123, " "],
                    "auth":{"exp":$exp},
                    "attributes":{"legacy":["ignored"]},
                    "claims":{
                        "depts":"sales, , ops , sales",
                        "tier":3,
                        "tags":["a", null, {"nested":1}, ["inner"], "b", " "],
                        "nested":{"ignored":true},
                        "empty":null,
                        " ":"blank-key"
                    }
                }""",
            )
            val caller = CoSecIdentityCallerResolver().parseHeader(raw)!!
            caller.tenantId.assert().isEqualTo("acme")
            caller.roles.assert().containsExactly("viewer")
            caller.attributes["depts"].assert().containsExactly("sales", "ops")
            caller.attributes["tier"].assert().containsExactly("3")
            caller.attributes["tags"].assert().containsExactly("a", "b")
            caller.attributes.containsKey("legacy").assert().isFalse()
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
