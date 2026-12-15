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
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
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
        val r1 = AccessResolveRequest.of(document, "LIST", "v1")
        val r2 = AccessResolveRequest.of(document, "list", "v1")
        r1.assert().isEqualTo(r2)
        r1.hashCode().assert().isEqualTo(r2.hashCode())
        r1.toString().assert().isNotBlank()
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
}
