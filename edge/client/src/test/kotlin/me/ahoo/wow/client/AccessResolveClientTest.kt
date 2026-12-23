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

package me.ahoo.wow.client

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Short-TTL cache, `ttlSeconds = 0` bypass, caller digest isolation, and fail-closed tests for [AccessResolveClient]. */
class AccessResolveClientTest {
    private val document = AggregateType("docs", "document")

    private val alice = Caller.of(
        tenantId = "t-1",
        scope = Scope("alice", "s-1"),
        subject = "alice",
        attributes = mapOf("departments" to listOf("sales")),
        roles = listOf("analyst"),
    )

    private fun startServer(
        handler: (String, Map<String, List<String>>) -> Pair<Int, String>,
    ): Pair<HttpServer, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(AccessResolveClient.ACCESS_RESOLVE_PATH) { exchange ->
            val reqBody = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.toList() }
            val (status, respBody) = handler(reqBody, headers)
            val bytes = respBody.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        return server to "http://127.0.0.1:${server.address.port}"
    }

    @Test
    fun `short-TTL cache hits within TTL, expires after TTL, isolates by callerDigest and policyVersion`() = runTest {
        val calls = AtomicInteger(0)
        val seenHeaders = AtomicReference<Map<String, List<String>>>()
        val (server, baseUrl) = startServer { _, headers ->
            calls.incrementAndGet()
            seenHeaders.set(headers)
            200 to """{"results":[{
                "aggregate":"docs.document",
                "authorized":true,
                "predicate":{"type":"comparison","attribute":"department","valueType":"string","operator":"equal","values":["sales"]},
                "policyVersion":"v1",
                "ttlSeconds":20
            }]}"""
        }
        try {
            val time = TestTimeSource()
            val client = AccessResolveClient(
                service = "insights-service",
                endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
                identityHeaders = { mapOf("CoSec-Identity" to "token-${it.subject}") },
                timeSource = time,
            )

            val req = AccessResolveRequest.of(document, "list", policyVersion = "v1")
            val first = client.resolve(alice, listOf(req))
            calls.get().assert().isEqualTo(1)
            seenHeaders.get()[WowHeaders.SERVICE.lowercase()].assert().containsExactly("insights-service")
            seenHeaders.get()["cosec-identity"].assert().containsExactly("token-alice")
            seenHeaders.get()[WowHeaders.CALL.lowercase()].assert().isNull()

            val expectedPred = AccessPredicate.Comparison(
                AccessAttribute.single<Any, String>("department", String::class.java),
                AccessOperator.EQUAL,
                listOf("sales"),
            )
            first.getValue(document).predicate.assert().isEqualTo(expectedPred)

            // Cache hit within 20s TTL -> 0 RPC
            time += 10.seconds
            client.resolve(alice, listOf(req)).getValue(document).predicate.assert().isEqualTo(expectedPred)
            calls.get().assert().isEqualTo(1)

            // Different caller role/claim -> different callerDigest -> cache miss
            val alicePromoted = Caller.of(
                tenantId = "t-1",
                scope = Scope("alice", "s-1"),
                subject = "alice",
                attributes = mapOf("departments" to listOf("sales")),
                roles = listOf("analyst", "auditor"),
            )
            client.resolve(alicePromoted, listOf(req))
            calls.get().assert().isEqualTo(2)

            // Different policyVersion -> cache miss
            client.resolve(alice, listOf(AccessResolveRequest.of(document, "list", policyVersion = "v2")))
            calls.get().assert().isEqualTo(3)

            // Advance past 20s TTL -> cache expires -> re-fetches
            time += 15.seconds
            client.resolve(alice, listOf(req))
            calls.get().assert().isEqualTo(4)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `ttlSeconds equal to zero bypasses caching on every call`() = runTest {
        val calls = AtomicInteger(0)
        val (server, baseUrl) = startServer { _, _ ->
            calls.incrementAndGet()
            200 to """{"results":[{
                "aggregate":"docs.document",
                "authorized":true,
                "predicate":{"type":"allowed"},
                "policyVersion":"v1",
                "ttlSeconds":0
            }]}"""
        }
        try {
            val client = AccessResolveClient(
                service = "insights-service",
                endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
                identityHeaders = { mapOf("CoSec-Identity" to "token") },
            )
            val req = AccessResolveRequest.of(document, "list")
            client.resolve(alice, listOf(req))
            client.resolve(alice, listOf(req))
            calls.get().assert().isEqualTo(2)
            client.cacheSize().assert().isEqualTo(0)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `fails closed when upstream is unreachable after cache expiry or when identity headers are missing or vouched`() = runTest {
        val (server, baseUrl) = startServer { _, _ ->
            200 to """{"results":[{
                "aggregate":"docs.document",
                "authorized":true,
                "predicate":{"type":"allowed"},
                "policyVersion":"v1",
                "ttlSeconds":15
            }]}"""
        }
        val time = TestTimeSource()
        val client = AccessResolveClient(
            service = "insights-service",
            endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
            identityHeaders = { mapOf("CoSec-Identity" to "token") },
            timeSource = time,
        )
        val req = AccessResolveRequest.of(document, "list")
        client.resolve(alice, listOf(req)).getValue(document).authorized.assert().isTrue()

        // Shut down upstream server; once TTL expires, client MUST fail closed (never serve stale cache).
        server.stop(0)
        time += 20.seconds
        assertThrows<AccessResolveException> {
            client.resolve(alice, listOf(req))
        }

        // Empty identity headers fail closed before sending any request.
        val noIdentity = AccessResolveClient(
            service = "insights-service",
            endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
            identityHeaders = { emptyMap() },
        )
        assertThrows<AccessResolveException> {
            noIdentity.resolve(alice, listOf(req))
        }

        // Bare Wow-Call header rejected client-side too.
        val vouchedClient = AccessResolveClient(
            service = "insights-service",
            endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
            identityHeaders = { mapOf(WowHeaders.CALL to "vouched-call") },
        )
        assertThrows<AccessResolveException> {
            vouchedClient.resolve(alice, listOf(req))
        }
    }

    @Test
    fun `a gateway's own code should not be taken for the peer's refusal (#10541)`() = runTest {
        val answer = AtomicReference(502 to "")
        val (server, baseUrl) = startServer { _, _ -> answer.get() }
        try {
            val client = AccessResolveClient(
                service = "insights-service",
                endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
                identityHeaders = { mapOf("CoSec-Identity" to "token") },
            )
            // The code a read is refused with: the status's for a gateway's own word, the peer's for its problem.
            listOf(
                Triple(502, """{"code":"BAD_GATEWAY"}""", FrameworkCodes.PEER_UNAVAILABLE),
                Triple(404, """{"status":404,"code":"NOT_FOUND"}""", FrameworkCodes.PEER_UNAVAILABLE),
                Triple(403, """{"status":403,"code":"BLOCKED"}""", FrameworkCodes.AUTH_FORBIDDEN),
                Triple(500, "null", FrameworkCodes.PEER_UNAVAILABLE),
                Triple(502, """{"code":"http.502","retry":"none"}""", FrameworkCodes.PEER_UNAVAILABLE),
                Triple(503, """{"code":"wow.node.closing"}""", FrameworkCodes.NODE_CLOSING),
                Triple(403, """{"code":"docs.closed","retry":"none"}""", "docs.closed"),
            ).forEach { (status, body, code) ->
                answer.set(status to body)
                assertThrows<AccessResolveException> {
                    client.resolve(alice, listOf(AccessResolveRequest.of(document, "LIST")))
                }.code.assert().describedAs("%s %s", status, body).isEqualTo(code)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `handles empty batch, upstream HTTP refusals, malformed responses, missing aggregates and value semantics`() =
        runTest {
            val statusToReturn = AtomicInteger(403)
            val bodyToReturn = AtomicReference("""{"code":"wow.auth.forbidden"}""")
            val (server, baseUrl) = startServer { _, _ -> statusToReturn.get() to bodyToReturn.get() }
            try {
                val client = AccessResolveClient(
                    service = "insights-service",
                    endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
                    identityHeaders = { mapOf("CoSec-Identity" to "token") },
                )
                client.resolve(alice, emptyList()).assert().isEmpty()
                client.invalidateAll()

                val req = AccessResolveRequest.of(document, "LIST")
                assertThrows<AccessResolveException> { client.resolve(alice, listOf(req)) }
                    .status.assert().isEqualTo(403)

                statusToReturn.set(401)
                bodyToReturn.set("not-json")
                assertThrows<AccessResolveException> { client.resolve(alice, listOf(req)) }
                    .status.assert().isEqualTo(401)

                statusToReturn.set(500)
                bodyToReturn.set("boom")
                assertThrows<AccessResolveException> { client.resolve(alice, listOf(req)) }
                    .status.assert().isEqualTo(500)

                statusToReturn.set(200)
                bodyToReturn.set("{bad-json")
                assertThrows<AccessResolveException> { client.resolve(alice, listOf(req)) }

                bodyToReturn.set("{}")
                assertThrows<AccessResolveException> { client.resolve(alice, listOf(req)) }

                bodyToReturn.set("""{"results":[]}""")
                assertThrows<AccessResolveException> { client.resolve(alice, listOf(req)) }

                listOf(
                    """{"results":[{"aggregate":"bad","authorized":true}]}""",
                    """{"results":[{"authorized":true,"policyVersion":"v1","ttlSeconds":10}]}""",
                    """{"results":[{"aggregate":"docs.document","policyVersion":"v1","ttlSeconds":10}]}""",
                    """{"results":[{"aggregate":"docs.document","authorized":true,"predicate":{"type":"allowed"},"ttlSeconds":10}]}""",
                    """{"results":[{"aggregate":"docs.document","authorized":true,"predicate":{"type":"allowed"},"policyVersion":"v1"}]}""",
                ).forEach { invalid ->
                    bodyToReturn.set(invalid)
                    assertThrows<AccessResolveException> { client.resolve(alice, listOf(req)) }
                }

                // Missing endpoint fails closed.
                assertThrows<AccessResolveException> {
                    client.resolve(alice, listOf(AccessResolveRequest.of(AggregateType("other", "item"), "list")))
                }
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun `cache evicts at maxCacheEntries and constructor validates bounds`() = runTest {
        val (server, baseUrl) = startServer { _, _ ->
            200 to """{"results":[{
                "aggregate":"docs.document",
                "authorized":true,
                "predicate":{"type":"allowed"},
                "policyVersion":"v1",
                "ttlSeconds":20
            }]}"""
        }
        try {
            val time = TestTimeSource()
            val bounded = AccessResolveClient(
                service = "insights-service",
                endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
                identityHeaders = { mapOf("CoSec-Identity" to "token") },
                maxCacheEntries = 1,
                timeSource = time,
            )
            val bob = Caller.of(
                tenantId = "t-1",
                attributes = mapOf("depts" to listOf("a", "b")),
            )
            bounded.resolve(alice, listOf(AccessResolveRequest.of(document, "list")))
            bounded.cacheSize().assert().isEqualTo(1)
            bounded.resolve(bob, listOf(AccessResolveRequest.of(document, "list")))
            bounded.cacheSize().assert().isEqualTo(1)
        } finally {
            server.stop(0)
        }

        val endpoints = EndpointResolver.NONE
        assertThrows<IllegalArgumentException> { AccessResolveClient(" ", endpoints, { emptyMap() }) }
        assertThrows<IllegalArgumentException> {
            AccessResolveClient("svc", endpoints, { emptyMap() }, requestTimeout = 0.seconds)
        }
        assertThrows<IllegalArgumentException> {
            AccessResolveClient("svc", endpoints, { emptyMap() }, maxCacheTtl = (-1).seconds)
        }
        assertThrows<IllegalArgumentException> {
            AccessResolveClient("svc", endpoints, { emptyMap() }, maxCacheEntries = 0)
        }
    }

    @Test
    fun `AccessResolveRequest and AccessResolveResult enforce invariants and value semantics`() {
        val r1 = AccessResolveRequest.of(document, "LIST", "v1", service = "docs-service")
        val r2 = AccessResolveRequest.of(document, "list", "v1", service = "docs-service")
        val r3 = AccessResolveRequest.of(document, "list", "v1", service = "   ")
        r1.assert().isEqualTo(r2)
        r1.hashCode().assert().isEqualTo(r2.hashCode())
        r1.service.assert().isEqualTo("docs-service")
        r1.toString().assert().contains("docs-service")
        r3.service.assert().isNull()
        assertThrows<IllegalArgumentException> { AccessResolveRequest.of(document, "unknown") }

        val res1 = AccessResolveResult.of(
            aggregate = document,
            authorized = false,
            denyCode = "custom.deny",
            predicate = null,
            policyVersion = "v1",
            ttlSeconds = 10,
        )
        val res2 = AccessResolveResult.of(
            aggregate = document,
            authorized = false,
            denyCode = "custom.deny",
            predicate = null,
            policyVersion = "v1",
            ttlSeconds = 10,
        )
        res1.assert().isEqualTo(res2)
        res1.hashCode().assert().isEqualTo(res2.hashCode())
        res1.toString().assert().isNotBlank()
        assertThrows<IllegalArgumentException> {
            AccessResolveResult.of(document, true, null, null, "v1", 10)
        }
        assertThrows<IllegalArgumentException> {
            AccessResolveResult.of(document, false, "denied", AccessPredicate.Allowed, "v1", 10)
        }
        assertThrows<IllegalArgumentException> {
            AccessResolveResult.of(document, true, "err", AccessPredicate.Allowed, "v1", 10)
        }
    }

    @Test
    fun `falls back to resolveService when context URL is absent and preserves explicit context override precedence`() =
        runTest {
            val serviceHits = AtomicInteger(0)
            val overrideHits = AtomicInteger(0)
            val (serviceServer, serviceUrl) = startServer { _, _ ->
                serviceHits.incrementAndGet()
                200 to """{"results":[{
                    "aggregate":"crm.customer",
                    "authorized":true,
                    "predicate":{"type":"allowed"},
                    "policyVersion":"v1",
                    "ttlSeconds":0
                }]}"""
            }
            val (overrideServer, overrideUrl) = startServer { _, _ ->
                overrideHits.incrementAndGet()
                200 to """{"results":[{
                    "aggregate":"crm.customer",
                    "authorized":true,
                    "predicate":{"type":"allowed"},
                    "policyVersion":"v1",
                    "ttlSeconds":0
                }]}"""
            }
            try {
                val customer = AggregateType("crm", "customer")
                val resolveServiceCalls = AtomicInteger(0)
                val serviceOnlyEndpoints = object : EndpointResolver {
                    override suspend fun resolve(context: String, port: Port): URI? = null
                    override suspend fun resolveService(service: String, port: Port): URI? {
                        resolveServiceCalls.incrementAndGet()
                        return if (service == "crm-service" && port == Port.INTERNAL) {
                            URI.create(serviceUrl.replace("http://", "http://user:pass@"))
                        } else {
                            null
                        }
                    }
                }
                EndpointResolver.NONE.resolveService("crm-service", Port.INTERNAL).assert().isNull()
                EndpointResolver.NONE.resolveAllService("crm-service", Port.INTERNAL).assert().isEmpty()
                EndpointResolver.NONE.unreachableService("crm-service", Port.INTERNAL)
                serviceOnlyEndpoints.resolveAllService("crm-service", Port.INTERNAL).size.assert().isEqualTo(1)

                val fallbackClient = AccessResolveClient(
                    service = "analytics-catalog-service",
                    endpoints = serviceOnlyEndpoints,
                    identityHeaders = { mapOf("CoSec-Identity" to "token") },
                )
                val req = AccessResolveRequest.of(customer, "list", service = "crm-service")
                fallbackClient.resolve(alice, listOf(req)).getValue(customer).authorized.assert().isTrue()
                serviceHits.get().assert().isEqualTo(1)
                resolveServiceCalls.get().assert().isEqualTo(2)

                // Explicit context URL overrides source.service without invoking resolveService.
                val overrideServiceCalls = AtomicInteger(0)
                val overrideEndpoints = object : EndpointResolver {
                    override suspend fun resolve(context: String, port: Port): URI? =
                        if (context == "crm" && port == Port.INTERNAL) URI.create(overrideUrl) else null

                    override suspend fun resolveService(service: String, port: Port): URI? {
                        overrideServiceCalls.incrementAndGet()
                        return URI.create(serviceUrl)
                    }
                }
                val overrideClient = AccessResolveClient(
                    service = "analytics-catalog-service",
                    endpoints = overrideEndpoints,
                    identityHeaders = { mapOf("CoSec-Identity" to "token") },
                )
                overrideClient.resolve(alice, listOf(req)).getValue(customer).authorized.assert().isTrue()
                overrideHits.get().assert().isEqualTo(1)
                serviceHits.get().assert().isEqualTo(1)
                overrideServiceCalls.get().assert().isEqualTo(0)
            } finally {
                serviceServer.stop(0)
                overrideServer.stop(0)
            }
        }

    @Test
    fun `fails closed on invalid service names and invalid resolved URIs without leaking lookups`() = runTest {
        val customer = AggregateType("crm", "customer")
        val serviceLookups = AtomicInteger(0)
        val permissiveEndpoints = object : EndpointResolver {
            override suspend fun resolve(context: String, port: Port): URI? = null
            override suspend fun resolveService(service: String, port: Port): URI? {
                serviceLookups.incrementAndGet()
                return URI.create("http://127.0.0.1:9099")
            }
        }
        val strictClient = AccessResolveClient(
            service = "analytics-catalog-service",
            endpoints = permissiveEndpoints,
            identityHeaders = { mapOf("CoSec-Identity" to "token") },
        )
        val invalidServices = listOf(
            "-leading",
            "trailing-",
            "UpperCase",
            "crm.evil.com",
            "crm/path",
            "crm:9090",
            "user@crm",
            "crm service",
            "a".repeat(64),
        )
        invalidServices.forEach { unsafeService ->
            val req = AccessResolveRequest.of(customer, "list", service = unsafeService)
            val ex = assertThrows<AccessResolveException> { strictClient.resolve(alice, listOf(req)) }
            ex.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        }
        // Blank service normalizes to null and fails closed without calling resolveService.
        val blankReq = AccessResolveRequest.of(customer, "list", service = "   ")
        assertThrows<AccessResolveException> { strictClient.resolve(alice, listOf(blankReq)) }
            .code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        serviceLookups.get().assert().isEqualTo(0)

        // Non-http/https or hostless resolved URI fails closed.
        listOf("ftp://127.0.0.1:9090", "file:///etc/passwd", "http:///no-host").forEach { badUri ->
            val badClient = AccessResolveClient(
                service = "analytics-catalog-service",
                endpoints = object : EndpointResolver {
                    override suspend fun resolve(context: String, port: Port): URI? = null
                    override suspend fun resolveService(service: String, port: Port): URI? = URI.create(badUri)
                },
                identityHeaders = { mapOf("CoSec-Identity" to "token") },
            )
            val req = AccessResolveRequest.of(customer, "list", service = "crm-service")
            assertThrows<AccessResolveException> { badClient.resolve(alice, listOf(req)) }
                .code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        }
    }

    @Test
    fun `fails closed on missing service endpoint and notifies unreachableService on IO failure`() = runTest {
        val customer = AggregateType("crm", "customer")
        val req = AccessResolveRequest.of(customer, "list", service = "crm-service")
        val emptyClient = AccessResolveClient(
            service = "analytics-catalog-service",
            endpoints = EndpointResolver.NONE,
            identityHeaders = { mapOf("CoSec-Identity" to "token") },
        )
        val missingEx = assertThrows<AccessResolveException> { emptyClient.resolve(alice, listOf(req)) }
        missingEx.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        missingEx.message.assert().contains("crm").contains("crm-service")

        val (deadServer, deadUrl) = startServer { _, _ -> 200 to "{}" }
        deadServer.stop(0)
        val unreachableServiceCalls = AtomicInteger(0)
        val unreachableContextCalls = AtomicInteger(0)
        val deadEndpoints = object : EndpointResolver {
            override suspend fun resolve(context: String, port: Port): URI? = null
            override suspend fun resolveService(service: String, port: Port): URI? = URI.create(deadUrl)
            override fun unreachable(context: String, port: Port) {
                unreachableContextCalls.incrementAndGet()
            }

            override fun unreachableService(service: String, port: Port) {
                unreachableServiceCalls.incrementAndGet()
            }
        }
        val deadClient = AccessResolveClient(
            service = "analytics-catalog-service",
            endpoints = deadEndpoints,
            identityHeaders = { mapOf("CoSec-Identity" to "token") },
        )
        assertThrows<AccessResolveException> { deadClient.resolve(alice, listOf(req)) }
            .code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        unreachableServiceCalls.get().assert().isEqualTo(1)
        unreachableContextCalls.get().assert().isEqualTo(0)
    }

    @Test
    fun `fails closed when the answer's body stalls after its head, or is larger than the bound (#9831)`() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(AccessResolveClient.ACCESS_RESOLVE_PATH) { exchange ->
            exchange.requestBody.readBytes()
            exchange.responseHeaders.add("Content-Type", "application/json")
            if (exchange.requestHeaders.getFirst("X-Case") == "large") {
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { body ->
                    val chunk = ByteArray(1024 * 1024) { ' '.code.toByte() }
                    runCatching { repeat(20) { body.write(chunk) } }
                }
            } else {
                // The head, then a body that never comes, as a node whose pod was deleted by force.
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write("{".toByteArray())
                exchange.responseBody.flush()
                release.await(30, java.util.concurrent.TimeUnit.SECONDS)
                runCatching { exchange.responseBody.close() }
            }
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.start()
        try {
            fun client(case: String) = AccessResolveClient(
                service = "insights-service",
                endpoints = EndpointResolver.of(
                    emptyMap(),
                    mapOf("docs" to URI.create("http://127.0.0.1:${server.address.port}")),
                ),
                identityHeaders = { mapOf("CoSec-Identity" to "token", "X-Case" to case) },
                requestTimeout = 1.seconds,
            )
            val req = AccessResolveRequest.of(document, "list")
            assertThrows<AccessResolveException> { client("stall").resolve(alice, listOf(req)) }.also {
                it.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                it.message.assert().contains("did not answer access resolve within 1s")
            }
            assertThrows<AccessResolveException> { client("large").resolve(alice, listOf(req)) }.also {
                it.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                it.message.assert().contains("too large a body")
            }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test
    fun `an exchange the caller gave up before its head arrived frees its connection when the head comes (#9831)`() {
        val received = java.util.concurrent.CountDownLatch(1)
        val writeEnded = java.util.concurrent.CompletableFuture<Throwable?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(AccessResolveClient.ACCESS_RESOLVE_PATH) { exchange ->
            exchange.requestBody.readBytes()
            received.countDown()
            // The head comes after the caller left; then a body larger than any socket buffer, which only a reader
            // or a closed connection lets the server finish writing.
            Thread.sleep(500)
            val outcome = runCatching {
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { body ->
                    val chunk = ByteArray(1024 * 1024) { ' '.code.toByte() }
                    repeat(64) { body.write(chunk) }
                }
            }
            writeEnded.complete(outcome.exceptionOrNull())
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.start()
        try {
            val client = AccessResolveClient(
                service = "insights-service",
                endpoints = EndpointResolver.of(
                    emptyMap(),
                    mapOf("docs" to URI.create("http://127.0.0.1:${server.address.port}")),
                ),
                identityHeaders = { mapOf("CoSec-Identity" to "token") },
                requestTimeout = 30.seconds,
            )
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                val call = launch { client.resolve(alice, listOf(AccessResolveRequest.of(document, "list"))) }
                // The caller leaves once its request reached the node, before the head.
                received.await(10, java.util.concurrent.TimeUnit.SECONDS).assert().isTrue()
                call.cancelAndJoin()
            }
            // Read nowhere, the body ends only when the abandoned exchange's connection is closed.
            val failure = writeEnded.get(10, java.util.concurrent.TimeUnit.SECONDS)
            failure.assert().isNotNull()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `evicts only the oldest slice when cache reaches maxCacheEntries and closes only owned default HttpClient`() =
        runTest {
            val calls = AtomicInteger(0)
            val (server, baseUrl) = startServer { _, _ ->
                calls.incrementAndGet()
                200 to """{"results":[{
                    "aggregate":"docs.document",
                    "authorized":true,
                    "predicate":{"type":"allowed"},
                    "policyVersion":"v1",
                    "ttlSeconds":20
                }]}"""
            }
            val sharedClient = java.net.http.HttpClient.newHttpClient()
            try {
                val time = TestTimeSource()
                val req = AccessResolveRequest.of(document, "list", policyVersion = "v1")
                AccessResolveClient(
                    service = "insights-service",
                    endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
                    identityHeaders = { mapOf("CoSec-Identity" to "token-${it.subject}") },
                    maxCacheEntries = 4,
                    timeSource = time,
                ).use { owned ->
                    val callers = (1..5).map { idx ->
                        Caller.of(tenantId = "t-1", scope = Scope("u-$idx", "s-1"), subject = "u-$idx")
                    }
                    callers.take(4).forEach { caller ->
                        owned.resolve(caller, listOf(req))
                        time += 1.seconds
                    }
                    owned.cacheSize().assert().isEqualTo(4)

                    // Inserting the 5th entry evicts the oldest entry (u-1), preserving hot entries (u-2..u-4).
                    owned.resolve(callers[4], listOf(req))
                    owned.cacheSize().assert().isEqualTo(4)
                    val callsBeforeHit = calls.get()
                    owned.resolve(callers[3], listOf(req))
                    calls.get().assert().isEqualTo(callsBeforeHit)
                }

                // Closing a client with an injected HttpClient leaves the shared HttpClient usable.
                val borrowed = AccessResolveClient(
                    service = "insights-service",
                    endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
                    identityHeaders = { mapOf("CoSec-Identity" to "token") },
                    httpClient = sharedClient,
                )
                borrowed.close()
                borrowed.resolve(alice, listOf(req)).getValue(document).authorized.assert().isTrue()
            } finally {
                sharedClient.close()
                server.stop(0)
            }
        }
}
