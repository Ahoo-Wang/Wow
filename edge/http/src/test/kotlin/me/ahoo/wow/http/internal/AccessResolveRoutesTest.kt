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

package me.ahoo.wow.http.internal

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessAttributes
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.spi.access.AccessPredicateJson
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient

/** Layer 2 internal partial-evaluation route `POST /wow/internal/access/resolve`. */
class AccessResolveRoutesTest {
    private class DocumentState
    private class NoteState

    @Suppress("PropertyName", "VariableNaming")
    private object DocAccess : AccessAttributes<DocumentState>() {
        val DEPARTMENT: AccessAttribute.Single<DocumentState, String> =
            AccessAttribute.single("department", String::class.java)
        val SHARED_WITH: AccessAttribute.Multiple<DocumentState, String> =
            AccessAttribute.multiple("sharedWith", String::class.java)
    }

    private val document = AggregateType("docs", "document")
    private val note = AggregateType("docs", "note")

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "docs",
                aggregates = listOf(
                    AggregateManifest(
                        name = "document",
                        state = StateManifest("docs.DocumentState"),
                        ownership = Ownership.OWNER,
                        access = listOf(
                            AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING),
                            AccessAttributeManifest("sharedWith", AccessAttributeManifest.Type.STRING, multiple = true),
                        ),
                    ),
                    AggregateManifest(
                        name = "note",
                        state = StateManifest("docs.NoteState"),
                        ownership = Ownership.TENANT,
                    ),
                ),
            ),
        ),
    )

    // Closure-based AccessPolicy relying on caller.roles and custom caller.claims("departments")!
    private val closurePolicy = accessPolicy<DocumentState> {
        read { caller ->
            if (caller.hasRole("super-auditor") == true) {
                allowAll()
            } else {
                anyOf(
                    DocAccess.DEPARTMENT isIn caller.claims("departments"),
                    DocAccess.SHARED_WITH contains caller.subject,
                )
            }
        }
        write { denyAll() }
    }

    private val accessPolicies = AccessPolicies.of(
        manifest = manifest,
        contexts = setOf("docs"),
        policies = listOf(closurePolicy),
        aggregatesOf = { type ->
            when (type) {
                DocumentState::class.java -> listOf(document)
                NoteState::class.java -> listOf(note)
                else -> emptyList()
            }
        },
    )

    private val fullCaller = Caller.of(
        tenantId = "t-1",
        scope = Scope(ownerId = "alice", spaceId = "s-1"),
        subject = "alice",
        attributes = mapOf("departments" to listOf("sales", "finance")),
        roles = listOf("analyst"),
    )

    private val auditorCaller = Caller.of(
        tenantId = "t-1",
        scope = Scope(ownerId = "boss", spaceId = "s-1"),
        subject = "boss",
        roles = listOf("super-auditor"),
    )

    private fun testClient(
        caller: Caller? = fullCaller,
        readAuthorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    ): WebTestClient {
        val resolver = CallerResolver { request ->
            request.headers().firstHeader("X-Test-Identity")?.let { token ->
                when (token) {
                    "alice" -> fullCaller
                    "boss" -> auditorCaller
                    "service" -> Caller.ofService("peer-svc")
                    "anonymous" -> Caller.ANONYMOUS
                    else -> caller
                }
            }
        }
        val router = accessResolveRoutes(
            manifest = manifest,
            access = accessPolicies,
            callerResolver = resolver,
            readAuthorizer = readAuthorizer,
        )
        return WebTestClient.bindToRouterFunction(router).build()
    }

    @Test
    fun `batch evaluation executes custom closure AccessPolicy and custom ReadAuthorizer with full roles and claims`() {
        val authorizer = ReadAuthorizer { caller, action ->
            if (action.operation == QueryType.AGGREGATION && caller.hasRole("super-auditor") != true) {
                Authorization.Denied.of("Only super-auditor may aggregate.", code = "docs.agg.denied")
            } else {
                Authorization.Allowed
            }
        }
        val client = testClient(readAuthorizer = authorizer)

        val body = client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header("X-Test-Identity", "alice")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                """{"requests":[
                    {"aggregate":"docs.document","queryType":"list"},
                    {"aggregate":"docs.document","queryType":"aggregation"},
                    {"aggregate":"docs.note","queryType":"list"},
                    {"aggregate":"docs.unknown","queryType":"list"}
                ]}""",
            )
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java).returnResult().responseBody!!

        val results = WowJson.mapper.readTree(body)["results"]
        results.size().assert().isEqualTo(4)

        // 0: docs.document LIST -> closure ran with alice's departments claim & subject
        results[0]["aggregate"].asString().assert().isEqualTo("docs.document")
        results[0]["authorized"].booleanValue().assert().isTrue()
        results[0]["ttlSeconds"].intValue().assert().isEqualTo(20)
        results[0].has("policyVersion").assert().isFalse()
        AccessPredicateJson.fromJsonNode(results[0]["predicate"]).assert().isEqualTo(
            AccessPredicate.AnyOf(
                listOf(
                    AccessPredicate.Comparison(DocAccess.DEPARTMENT, AccessOperator.IN, listOf("sales", "finance")),
                    AccessPredicate.Comparison(DocAccess.SHARED_WITH, AccessOperator.CONTAINS, listOf("alice")),
                ),
            ),
        )

        // 1: docs.document AGGREGATION -> denied by custom ReadAuthorizer
        results[1]["authorized"].booleanValue().assert().isFalse()
        results[1]["denyCode"].asString().assert().isEqualTo("docs.agg.denied")
        results[1].has("predicate").assert().isFalse()

        // 2: docs.note LIST -> ungoverned TENANT aggregate uses ScopeAccess (space only)
        results[2]["authorized"].booleanValue().assert().isTrue()
        AccessPredicateJson.fromJsonNode(results[2]["predicate"]).assert().isEqualTo(
            AccessPredicate.Comparison(AccessAttribute.SPACE, AccessOperator.EQUAL, listOf("s-1")),
        )

        // 3: docs.unknown -> fail-closed denied with ttlSeconds = 0
        results[3]["authorized"].booleanValue().assert().isFalse()
        results[3]["denyCode"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        results[3]["ttlSeconds"].intValue().assert().isEqualTo(0)
    }

    @Test
    fun `auditor caller satisfies role exemption branch of closure policy and custom ReadAuthorizer`() {
        val authorizer = ReadAuthorizer { caller, action ->
            if (action.operation == QueryType.AGGREGATION && caller.hasRole("super-auditor") != true) {
                Authorization.Denied.of("Only super-auditor may aggregate.", code = "docs.agg.denied")
            } else {
                Authorization.Allowed
            }
        }
        val client = testClient(readAuthorizer = authorizer)
        val auditorBody = client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header("X-Test-Identity", "boss")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"requests":[{"aggregate":"docs.document","queryType":"aggregation"}]}""")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java).returnResult().responseBody!!
        val auditorResult = WowJson.mapper.readTree(auditorBody)["results"][0]
        auditorResult["authorized"].booleanValue().assert().isTrue()
        AccessPredicateJson.fromJsonNode(auditorResult["predicate"]).assert().isEqualTo(AccessPredicate.Allowed)
    }

    @Test
    fun `rejects bare vouched Wow-Call requests, unauthenticated requests, anonymous and service identities`() {
        val client = testClient()
        val vouchedCall = CallHeaders.format(
            CallContext(
                commandId = "c-1",
                tenantId = "t-1",
                scope = Scope("alice"),
                causation = null,
                operator = Operator.of("alice", "t-1"),
                request = CallRequest(),
            ),
        )
        val payload = """{"requests":[{"aggregate":"docs.document","queryType":"list"}]}"""

        // Bare vouched Wow-Call MUST be rejected 403 even if identity header is also sent!
        client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header(WowHeaders.CALL, vouchedCall)
            .header("X-Test-Identity", "alice")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isForbidden

        // Missing Wow-Service -> 401
        client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header("X-Test-Identity", "alice")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isUnauthorized

        // Missing caller identity -> 401
        client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isUnauthorized

        // Anonymous caller (null subject) -> 401
        client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header("X-Test-Identity", "anonymous")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isUnauthorized

        // Service identity as caller -> 403
        client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header("X-Test-Identity", "service")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isForbidden
    }

    @Test
    fun `rejects malformed batch bodies with 400`() {
        val client = testClient()
        listOf(
            "",
            "{invalid",
            """{}""",
            """{"requests":[]}""",
            """{"requests":[123]}""",
            """{"requests":[1e2147483648]}""",
            """{"requests":[{"aggregate":"bad-name","queryType":"list"}]}""",
            """{"requests":[{"aggregate":"docs. ","queryType":"list"}]}""",
            """{"requests":[{"aggregate":"docs.document","queryType":"unknown-op"}]}""",
            """{"requests":[${(1..65).joinToString(
                ","
            ) { """{"aggregate":"docs.document","queryType":"list"}""" }}]}""",
        ).forEach { bad ->
            client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
                .header(WowHeaders.SERVICE, "insights-service")
                .header("X-Test-Identity", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(bad)
                .exchange()
                .expectStatus().isBadRequest
        }
    }

    @Test
    fun `rejects reserved subject, cross-tenant platform role, and ungoverned deferred policy fail-closed`() {
        val reservedCaller = Caller.of(subject = "system:spoof", tenantId = "t-1")
        val badPlatformCaller = Caller.of(subject = "eve", tenantId = "t-1", roles = listOf("ops-admin"))
        val resolver = CallerResolver { req ->
            when (req.headers().firstHeader("X-Id")) {
                "reserved" -> reservedCaller
                "platform" -> badPlatformCaller
                else -> fullCaller
            }
        }
        val deferredAccess = AccessPolicies.of(
            manifest = manifest,
            contexts = setOf("docs"),
            policies = emptyList(),
            aggregatesOf = { emptyList() },
            missingAtRead = "missing policy",
        )
        val router = accessResolveRoutes(
            manifest = manifest,
            access = deferredAccess,
            callerResolver = resolver,
            options = WowHttpOptions(platformRoles = PlatformRoles.of(setOf("ops-admin"))),
        )
        val client = WebTestClient.bindToRouterFunction(router).build()
        val payload = """{"requests":[{"aggregate":"docs.document","queryType":"list"}]}"""

        client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header("X-Id", "reserved")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isForbidden

        client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header("X-Id", "platform")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isForbidden

        // Deferred missing policy fails closed with authorized = false and ttlSeconds = 0.
        val body = client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header("X-Id", "alice")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java).returnResult().responseBody!!
        val res = WowJson.mapper.readTree(body)["results"][0]
        res["authorized"].booleanValue().assert().isFalse()
        res["ttlSeconds"].intValue().assert().isEqualTo(0)
    }

    @Test
    fun `sanitizes resolver failures via FailureProblems, enforces spaceHeader, and rejects non-JSON Content-Type`() {
        val failingRouter = accessResolveRoutes(
            manifest = manifest,
            access = accessPolicies,
            callerResolver = CallerResolver { throw IllegalStateException("internal secret token") },
            options = WowHttpOptions(spaceHeader = "CoSec-Space-Id"),
        )
        val failingBody = WebTestClient.bindToRouterFunction(failingRouter).build()
            .post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"requests":[{"aggregate":"docs.document","queryType":"list"}]}""")
            .exchange()
            .expectStatus().isEqualTo(500)
            .expectBody(String::class.java).returnResult().responseBody!!
        failingBody.assert().doesNotContain("internal secret token")

        val spaceRouter = accessResolveRoutes(
            manifest = manifest,
            access = accessPolicies,
            callerResolver = CallerResolver { fullCaller },
            options = WowHttpOptions(spaceHeader = "CoSec-Space-Id"),
        )
        val spaceClient = WebTestClient.bindToRouterFunction(spaceRouter).build()
        val payload = """{"requests":[{"aggregate":"docs.document","queryType":"list"}]}"""

        // Mismatched custom spaceHeader -> 403
        spaceClient.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header("CoSec-Space-Id", "other-space")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isForbidden

        // Default Wow-Space rejected when host configures a custom spaceHeader -> 400
        spaceClient.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header(WowHeaders.SPACE, "s-1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isBadRequest

        // Non-JSON Content-Type -> 415
        spaceClient.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .contentType(MediaType.TEXT_PLAIN)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isEqualTo(415)
    }

    @Test
    fun `rejects matrix parameters with 400 and RFC 9457 catalog title`() {
        val client = testClient()
        val payload = """{"requests":[{"aggregate":"docs.document","queryType":"list"}]}"""
        listOf(
            "${InternalHttp.ACCESS_RESOLVE_PATH};x=1",
            "${InternalHttp.ACCESS_RESOLVE_PATH};",
            "${InternalHttp.ACCESS_RESOLVE_PATH};=v",
            "/wow/internal;x=1/access/resolve",
        ).forEach { path ->
            val body = client.post().uri(path)
                .header(WowHeaders.SERVICE, "insights-service")
                .header("X-Test-Identity", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(payload)
                .exchange()
                .expectStatus().isBadRequest
                .expectBody(String::class.java).returnResult().responseBody!!
            val problem = WowJson.mapper.readTree(body)
            problem["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
            problem["title"].asString().assert().isEqualTo("Malformed request")
            problem["detail"].asString().assert().contains("matrix parameters")
        }
    }

    @Test
    fun `uses RFC 9457 catalog titles and honors configured errorStatuses`() {
        val client = testClient()
        val payload = """{"requests":[{"aggregate":"docs.document","queryType":"list"}]}"""

        val unauthBody = client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header("X-Test-Identity", "alice")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isUnauthorized
            .expectBody(String::class.java).returnResult().responseBody!!
        WowJson.mapper.readTree(unauthBody).let { problem ->
            problem["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
            problem["title"].asString().assert().isEqualTo("Unauthenticated")
        }

        val forbiddenBody = client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header(WowHeaders.CALL, "vouched")
            .header("X-Test-Identity", "alice")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isForbidden
            .expectBody(String::class.java).returnResult().responseBody!!
        WowJson.mapper.readTree(forbiddenBody).let { problem ->
            problem["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            problem["title"].asString().assert().isEqualTo("Forbidden")
        }

        val overriddenRouter = accessResolveRoutes(
            manifest = manifest,
            access = accessPolicies,
            callerResolver = CallerResolver { fullCaller },
            options = WowHttpOptions(
                errorStatuses = mapOf(
                    FrameworkCodes.AUTH_UNAUTHENTICATED to 418,
                    FrameworkCodes.AUTH_FORBIDDEN to 451,
                    FrameworkCodes.REQUEST_MALFORMED to 422,
                ),
            ),
        )
        val overriddenClient = WebTestClient.bindToRouterFunction(overriddenRouter).build()
        overriddenClient.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isEqualTo(418)
        overriddenClient.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header(WowHeaders.CALL, "vouched")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isEqualTo(451)
        overriddenClient.post().uri("${InternalHttp.ACCESS_RESOLVE_PATH};x=1")
            .header(WowHeaders.SERVICE, "insights-service")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange()
            .expectStatus().isEqualTo(422)
    }

    @Test
    fun `logs malformed access resolve body at DEBUG without leaking payload values`() {
        val secret = "secret-resolve-token-9876"
        val logger = LoggerFactory.getLogger("me.ahoo.wow.http.internal.AccessResolveRoutes") as Logger
        val previousLevel = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            testClient().post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
                .header(WowHeaders.SERVICE, "insights-service")
                .header("X-Test-Identity", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""{"requests": "$secret" """)
                .exchange()
                .expectStatus().isBadRequest
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
        val logged = appender.list.single { it.formattedMessage.contains("Malformed access resolve body") }
        logged.formattedMessage.assert().doesNotContain(secret)
    }
}
