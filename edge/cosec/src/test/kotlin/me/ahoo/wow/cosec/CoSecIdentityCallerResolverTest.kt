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
import me.ahoo.cosec.spi.identity.IdentityFormatException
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
import me.ahoo.wow.api.caller.CredentialKind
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
import org.junit.jupiter.api.assertThrows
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

    private fun fullPayload(
        exp: Long = Instant.now().plusSeconds(300).epochSecond,
        iat: Long = Instant.now().epochSecond,
        tenant: String = "\"acme\"",
        sub: String = "\"alice\"",
        scope: String = """{"app":"","space":""}""",
        roles: String = "[]",
        auth: String = """{"method":"jwt","kind":"person","jti":"jti-1","exp":$exp}""",
        rid: String = "\"rid-1\"",
        extra: String = "",
    ): String {
        val tail = if (extra.isEmpty()) "" else ",$extra"
        return """{"v":1,"tenant":$tenant,"sub":$sub,"scope":$scope,"roles":$roles,"auth":$auth,"iat":$iat,"rid":$rid$tail}"""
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
                // Reserved keys do not override CoSec's verified roles, app, or credential kind.
                Caller.ROLES to listOf("other-role"),
                Caller.APP to listOf("other-app"),
                Caller.CREDENTIAL_KIND to listOf("workload"),
            ),
        ).header()

        val resolver = CoSecIdentityCallerResolver()
        val caller = resolver.resolve(requestWith(header))!!
        caller.subject.assert().isEqualTo("alice")
        caller.tenantId.assert().isEqualTo("acme")
        caller.scope.assert().isEqualTo(Scope(ownerId = "alice", spaceId = "west"))
        caller.app.assert().isEqualTo("insights")
        caller.roles.assert().containsExactly("analyst", "auditor")
        caller.credentialKind.assert().isEqualTo(CredentialKind.PERSON)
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
        bob.tenantLevel.assert().isTrue()
        bob.crossScope.assert().isFalse()

        // Role identifiers are matched verbatim without trimming.
        val paddedRole = CoSecIdentity(
            subject = "bob",
            roles = listOf(" tenant-admin "),
            tenant = CoSecIdentity.DEFAULT_TENANT,
        ).header()
        val ownerCaller = resolver.resolve(requestWith(paddedRole))!!
        ownerCaller.scope.ownerId.assert().isEqualTo("bob")
        ownerCaller.tenantLevel.assert().isFalse()
        ownerCaller.roles.assert().containsExactly(" tenant-admin ")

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
                    "largeDecimal" to 1.0E10,
                    "smallDecimal" to 0.000010,
                    "preciseDecimal" to 123456789.125,
                    "blankString" to "   ",
                    " " to "blank-key",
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
            workloadIdentity(now),
        )
    }

    private fun workloadIdentity(now: Instant): Identity = Identity(
        tenant = "acme",
        subject = "ak-sync",
        app = "openapi",
        space = "",
        roles = setOf("openapi-reader"),
        credential = Identity.Credential(
            method = Identity.Method.API_KEY,
            kind = Identity.Credential.Kind.WORKLOAD,
            id = "key-1",
            expiresAt = now.plusSeconds(600),
            issuedAt = now,
        ),
        issuedAt = now,
        requestId = "rid-4",
        claims = mapOf(Caller.CREDENTIAL_KIND to "person"),
    )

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

        // Non-canonical JSON decimal spellings match CoSec's Double representation identically.
        val rawDecimals = encodeJson(
            fullPayload(
                exp = now.plusSeconds(600).epochSecond,
                iat = now.epochSecond,
                extra = """"claims":{"a":1.0E+10,"b":0.000010,"c":123456789.125}""",
            ),
        )
        val fromRaw = identityResolver.parseHeader(rawDecimals)!!
        fromRaw.assert().isEqualTo(callerThroughCoSecGate(gate, contextResolver, rawDecimals))
        fromRaw.attributes["a"].assert().containsExactly("1.0E10")
        fromRaw.attributes["b"].assert().containsExactly("1.0E-5")
        fromRaw.attributes["c"].assert().containsExactly("1.23456789125E8")
    }

    @Test
    fun `missing, expired, duplicate, or invalid base64 headers fail closed as null`() = runTest {
        val now = Instant.now()
        val futureClock = Clock.fixed(now.plusSeconds(600), ZoneOffset.UTC)
        val resolver = CoSecIdentityCallerResolver()

        resolver.resolve(requestWith(null)).assert().isNull()
        resolver.resolve(requestWith("   ")).assert().isNull()
        resolver.parseHeader("").assert().isNull()
        resolver.resolve(requestWith("!!!not-base64!!!")).assert().isNull()
        resolver.resolve(requestWith(encodeJson("not-json"))).assert().isNull()
        resolver.parseHeader(encodeJson("   ")).assert().isNull()
        resolver.resolve(requestWith(encodeJson("[]"))).assert().isNull()

        val shortLived = CoSecIdentity("alice", ttl = Duration.ofMinutes(1)).header()
        CoSecIdentityCallerResolver(clock = futureClock).resolve(requestWith(shortLived)).assert().isNull()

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

    private fun refusedPayloads(exp: Long, iat: Long): List<String> = listOf(
        // Version defects.
        """{"tenant":"acme","sub":"alice","scope":{"app":"","space":""},"roles":[],"auth":{"method":"jwt","jti":"j","exp":$exp},"iat":$iat,"rid":"r"}""",
        fullPayload(exp, iat).replace("\"v\":1", "\"v\":2"),
        fullPayload(exp, iat).replace("\"v\":1", "\"v\":\"1\""),
        // Tenant defects.
        """{"v":1,"sub":"alice","scope":{"app":"","space":""},"roles":[],"auth":{"method":"jwt","jti":"j","exp":$exp},"iat":$iat,"rid":"r"}""",
        fullPayload(exp, iat, tenant = "\"\""),
        fullPayload(exp, iat, tenant = "\"   \""),
        fullPayload(exp, iat, tenant = "null"),
        fullPayload(exp, iat, tenant = "123"),
        // Subject defects (including unpaired surrogates).
        fullPayload(exp, iat, sub = "\"  \""),
        fullPayload(exp, iat, sub = "123"),
        fullPayload(exp, iat, sub = "\"bad\\uD800\""),
        fullPayload(exp, iat, sub = "\"bad\\uDC00\""),
        fullPayload(exp, iat, sub = "\"bad\\uD800x\""),
        // Scope defects.
        """{"v":1,"tenant":"acme","sub":"alice","roles":[],"auth":{"method":"jwt","jti":"j","exp":$exp},"iat":$iat,"rid":"r"}""",
        fullPayload(exp, iat, scope = "\"bad\""),
        fullPayload(exp, iat, scope = """{"space":""}"""),
        fullPayload(exp, iat, scope = """{"app":""}"""),
        fullPayload(exp, iat, scope = """{"app":1,"space":""}"""),
        fullPayload(exp, iat, scope = """{"app":"","space":true}"""),
        // Roles defects (missing, non-array, non-string, empty, duplicate).
        """{"v":1,"tenant":"acme","sub":"alice","scope":{"app":"","space":""},"auth":{"method":"jwt","jti":"j","exp":$exp},"iat":$iat,"rid":"r"}""",
        fullPayload(exp, iat, roles = "\"viewer\""),
        fullPayload(exp, iat, roles = """["viewer",123]"""),
        fullPayload(exp, iat, roles = """[""]"""),
        fullPayload(exp, iat, roles = """["viewer","viewer"]"""),
        // Auth defects.
        fullPayload(exp, iat, auth = "\"bad\""),
        fullPayload(exp, iat, auth = """{"jti":"j","exp":$exp}"""),
        fullPayload(exp, iat, auth = """{"method":"","jti":"j","exp":$exp}"""),
        fullPayload(exp, iat, auth = """{"method":"jwt","kind":1,"jti":"j","exp":$exp}"""),
        fullPayload(exp, iat, auth = """{"method":"jwt","kind":null,"jti":"j","exp":$exp}"""),
        fullPayload(exp, iat, auth = """{"method":"api-key","kind":"person","jti":"j","exp":$exp}"""),
        fullPayload(exp, iat, auth = """{"method":"service","kind":"person","jti":"j","exp":$exp}"""),
        fullPayload(exp, iat, auth = """{"method":"jwt","exp":$exp}"""),
        fullPayload(exp, iat, auth = """{"method":"jwt","jti":"","exp":$exp}"""),
        fullPayload(exp, iat, auth = """{"method":"jwt","jti":"j"}"""),
        fullPayload(exp, iat, auth = """{"method":"jwt","jti":"j","exp":"$exp"}"""),
        fullPayload(exp, iat, auth = """{"method":"jwt","jti":"j","exp":99999999999999999999999}"""),
        fullPayload(exp, iat, auth = """{"method":"jwt","jti":"j","exp":${Long.MAX_VALUE}}"""),
        fullPayload(exp, iat, auth = """{"method":"jwt","jti":"j","exp":253402300800}"""),
        fullPayload(exp, iat, auth = """{"method":"jwt","jti":"j","exp":-1}"""),
        // iat and rid defects.
        """{"v":1,"tenant":"acme","sub":"alice","scope":{"app":"","space":""},"roles":[],"auth":{"method":"jwt","jti":"j","exp":$exp},"rid":"r"}""",
        fullPayload(exp, iat = 253402300800L),
        """{"v":1,"tenant":"acme","sub":"alice","scope":{"app":"","space":""},"roles":[],"auth":{"method":"jwt","jti":"j","exp":$exp},"iat":$iat}""",
        fullPayload(exp, iat, rid = "\"  \""),
        // Claims defects.
        fullPayload(exp, iat, extra = """"claims":[]"""),
        fullPayload(exp, iat, extra = """"claims":null"""),
        fullPayload(exp, iat, extra = """"claims":{"":"x"}"""),
        fullPayload(exp, iat, extra = """"claims":{"tags":["a","b"]}"""),
        fullPayload(exp, iat, extra = """"claims":{"nested":{"k":1}}"""),
        fullPayload(exp, iat, extra = """"claims":{"empty":null}"""),
        fullPayload(exp, iat, extra = """"claims":{"long":"${"x".repeat(1025)}"}"""),
        fullPayload(exp, iat, extra = """"claims":{"big":99999999999999999999999}"""),
        fullPayload(exp, iat, extra = """"claims":{"inf":1e400}"""),
        // Duplicate JSON keys.
        """{"v":1,"tenant":"acme","tenant":"(0)","sub":"alice","scope":{"app":"","space":""},"roles":[],"auth":{"method":"jwt","jti":"j","exp":$exp},"iat":$iat,"rid":"r"}""",
    )

    @Test
    fun `an identity missing a required member or carrying a malformed member is refused in parity with CoSec`() =
        runTest {
            val now = Instant.parse("2026-12-25T12:00:00Z")
            val exp = now.plusSeconds(600).epochSecond
            val iat = now.epochSecond
            val resolver = CoSecIdentityCallerResolver(clock = Clock.fixed(now, ZoneOffset.UTC))

            for (json in refusedPayloads(exp, iat)) {
                val encoded = encodeJson(json)
                assertThrows<IdentityFormatException> { IdentityCodec.decode(encoded) }
                resolver.parseHeader(encoded).assert().describedAs(json).isNull()
            }

            // Overflowing version integer fails both CoSec and this resolver.
            val overflowVersion = encodeJson(fullPayload(exp, iat).replace("\"v\":1", "\"v\":999999999999999999999"))
            runCatching { IdentityCodec.decode(overflowVersion) }.isFailure.assert().isTrue()
            resolver.parseHeader(overflowVersion).assert().isNull()

            // A valid surrogate pair in an identifier is accepted.
            val validSurrogate = encodeJson(fullPayload(exp, iat, sub = "\"alice-\\uD83D\\uDE00\""))
            IdentityCodec.decode(validSurrogate).subject.assert().isEqualTo("alice-\uD83D\uDE00")
            resolver.parseHeader(validSurrogate)!!.subject.assert().isEqualTo("alice-\uD83D\uDE00")
        }

    @Test
    fun `an identity naming a critical extension this resolver does not handle or omitting a listed member is refused`() =
        runTest {
            val exp = Instant.now().plusSeconds(300).epochSecond
            val resolver = CoSecIdentityCallerResolver()

            val emptyCrit = encodeJson(fullPayload(exp, extra = """"crit":[]"""))
            resolver.parseHeader(emptyCrit)!!.subject.assert().isEqualTo("alice")

            val handledCrit = encodeJson(
                fullPayload(
                    exp = exp,
                    scope = """{"app":"shop","space":"east"}""",
                    roles = """["viewer"]""",
                    extra = """"claims":{"region":"east"},"crit":["tenant","scope.app","claims","auth.exp","auth.kind"]""",
                ),
            )
            val caller = resolver.parseHeader(handledCrit)!!
            caller.tenantId.assert().isEqualTo("acme")
            caller.app.assert().isEqualTo("shop")
            caller.attributes["region"].assert().containsExactly("east")
            caller.credentialKind.assert().isEqualTo(CredentialKind.PERSON)

            listOf(
                // Unknown critical extension.
                fullPayload(exp, extra = """"x_ext":true,"crit":["x_ext"]"""),
                // CoSec members this resolver does not read or enforce.
                fullPayload(
                    exp,
                    auth = """{"method":"jwt","kind":"person","jti":"j","exp":$exp,"capped":true}""",
                    extra = """"crit":["auth.capped"]""",
                ),
                fullPayload(exp, extra = """"memberships":{"spaces":{},"attachments":[]},"crit":["memberships"]"""),
                // Handled member named in crit but absent from the payload.
                fullPayload(exp, extra = """"crit":["claims"]"""),
                // Malformed crit shapes, invalid entries, and duplicates.
                fullPayload(exp, extra = """"crit":null"""),
                fullPayload(exp, extra = """"crit":"tenant""""),
                fullPayload(exp, extra = """"crit":[123]"""),
                fullPayload(exp, extra = """"crit":["BAD"]"""),
                fullPayload(exp, extra = """"crit":["tenant","tenant"]"""),
            ).forEach { json ->
                resolver.parseHeader(encodeJson(json)).assert().describedAs(json).isNull()
            }
        }

    @Test
    fun `padded base64url and valid headers past 8192 characters are refused while valid headers under 8192 pass`() =
        runTest {
            val exp = Instant.now().plusSeconds(300).epochSecond
            val resolver = CoSecIdentityCallerResolver()

            // Padded base64url is refused in parity with CoSec.
            val rawJson = fullPayload(exp, sub = "\"al\"").toByteArray()
            val paddedJson = if (rawJson.size % 3 == 0) rawJson + ' '.code.toByte() else rawJson
            val padded = Base64.getUrlEncoder().encodeToString(paddedJson)
            padded.endsWith('=').assert().isTrue()
            assertThrows<IdentityFormatException> { IdentityCodec.decode(padded) }
            resolver.parseHeader(padded).assert().isNull()

            // Valid unpadded base64url headers just under and just over the 8192-character limit.
            fun sizedHeader(claimCount: Int, lastLength: Int): String {
                val entries = (1 until claimCount).map { i -> "\"c$i\":\"${"a".repeat(1000)}\"" } +
                    "\"c$claimCount\":\"${"a".repeat(lastLength)}\""
                return encodeJson(fullPayload(exp, extra = """"claims":{${entries.joinToString(",")}}"""))
            }

            val underLimit = sizedHeader(claimCount = 6, lastLength = 900)
            (underLimit.length in 8100..8192).assert().isTrue()
            IdentityCodec.decode(underLimit).subject.assert().isEqualTo("alice")
            resolver.parseHeader(underLimit)!!.subject.assert().isEqualTo("alice")

            val overLimit = sizedHeader(claimCount = 6, lastLength = 980)
            (overLimit.length > 8192).assert().isTrue()
            // Confirm overLimit is valid base64url JSON that fails strictly due to the size limit.
            Base64.getUrlDecoder().decode(overLimit).isNotEmpty().assert().isTrue()
            assertThrows<IdentityFormatException> { IdentityCodec.decode(overLimit) }
            resolver.parseHeader(overLimit).assert().isNull()
        }

    @Test
    fun `reads published claims member while ignoring non-published attributes member`() = runTest {
        val exp = Instant.now().plusSeconds(300).epochSecond
        val raw = encodeJson(
            fullPayload(
                exp = exp,
                sub = "\"carol\"",
                roles = """["viewer"]""",
                extra = """"attributes":{"legacy":["ignored"]},"claims":{"depts":"sales, , ops , sales","tier":3," ":"blank-key"}""",
            ),
        )
        val caller = CoSecIdentityCallerResolver().parseHeader(raw)!!
        caller.tenantId.assert().isEqualTo("acme")
        caller.roles.assert().containsExactly("viewer")
        caller.attributes["depts"].assert().containsExactly("sales", "ops")
        caller.attributes["tier"].assert().containsExactly("3")
        caller.attributes.containsKey("legacy").assert().isFalse()
        caller.attributes.containsKey(" ").assert().isFalse()
    }

    @Test
    fun `tenant, sub, scope app and scope space verdicts match CoSec IdentityCodec decode across edge cases`() =
        runTest {
            val now = Instant.parse("2026-12-25T12:00:00Z")
            val exp = now.plusSeconds(600).epochSecond
            val iat = now.epochSecond
            val resolver = CoSecIdentityCallerResolver(clock = Clock.fixed(now, ZoneOffset.UTC))
            val candidates = listOf(
                "(0)",
                "(platform)",
                "(x)",
                "(anonymous)",
                "(default)",
                "*",
                "a/b",
                "a:b",
                " alice",
                "a b",
                "a.b",
                "east",
                "",
                "   ",
                "a\u0000b",
                "a".repeat(128),
                "a".repeat(129),
            )
            // Unpaired UTF-16 surrogates must be encoded as JSON \uXXXX escapes so UTF-8 encoding does not map them to '?'.
            val quotedCandidates = candidates.map { it to WowJson.mapper.writeValueAsString(it) } + listOf(
                "unpaired-high-surrogate" to """"\uD800"""",
                "unpaired-low-surrogate" to """"a\uDC00b"""",
            )
            fun checkParity(label: String, json: String) {
                val encoded = encodeJson(json)
                val cosecAccepted = runCatching { IdentityCodec.decode(encoded) }.isSuccess
                val resolverAccepted = resolver.parseHeader(encoded) != null
                resolverAccepted.assert().describedAs("$label ($json)").isEqualTo(cosecAccepted)
            }
            for ((label, q) in quotedCandidates) {
                checkParity("tenant=$label", fullPayload(exp, iat, tenant = q))
                checkParity("sub=$label", fullPayload(exp, iat, sub = q))
                checkParity("scope.app=$label", fullPayload(exp, iat, scope = """{"app":$q,"space":""}"""))
                checkParity("scope.space=$label", fullPayload(exp, iat, scope = """{"app":"","space":$q}"""))
            }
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

    @Test
    fun `auth kind values and claims credentialKind match CoSec IdentityCodec parity`() = runTest {
        val now = Instant.parse("2026-12-25T12:00:00Z")
        val exp = now.plusSeconds(600).epochSecond
        val iat = now.epochSecond
        val resolver = CoSecIdentityCallerResolver(clock = Clock.fixed(now, ZoneOffset.UTC))

        val cases = listOf(
            """{"method":"jwt","kind":"person","jti":"j","exp":$exp}""" to CredentialKind.PERSON,
            """{"method":"jwt","kind":"workload","jti":"j","exp":$exp}""" to CredentialKind.WORKLOAD,
            """{"method":"jwt","jti":"j","exp":$exp}""" to CredentialKind.WORKLOAD,
            """{"method":"jwt","kind":"robot","jti":"j","exp":$exp}""" to CredentialKind.WORKLOAD,
            """{"method":"jwt","kind":"PERSON","jti":"j","exp":$exp}""" to CredentialKind.WORKLOAD,
            """{"method":"jwt","kind":"","jti":"j","exp":$exp}""" to CredentialKind.WORKLOAD,
            """{"method":"api-key","kind":"workload","jti":"k","exp":$exp}""" to CredentialKind.WORKLOAD,
        )
        for ((authJson, expected) in cases) {
            val encoded = encodeJson(
                fullPayload(exp, iat, auth = authJson, extra = """"claims":{"credentialKind":"person"}"""),
            )
            val decoded = IdentityCodec.decode(encoded)
            val expectedFromCoSec = when (decoded.credential.kind) {
                Identity.Credential.Kind.PERSON -> CredentialKind.PERSON
                Identity.Credential.Kind.WORKLOAD -> CredentialKind.WORKLOAD
            }
            expectedFromCoSec.assert().describedAs(authJson).isEqualTo(expected)
            resolver.parseHeader(encoded)!!.credentialKind.assert().describedAs(authJson).isEqualTo(expected)
        }
    }
}
