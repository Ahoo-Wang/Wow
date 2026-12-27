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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.TestTimeSource

/** Target scope, caller statement, cache isolation, and refusal tests for [AccessResolveClient]. */
class AccessResolveClientTargetTest {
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

    private fun clientAt(baseUrl: String) = AccessResolveClient(
        service = "insights-service",
        endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to URI.create(baseUrl))),
        identityHeaders = { mapOf("CoSec-Identity" to "token-${it.subject}") },
        timeSource = TestTimeSource(),
    )

    @Test
    fun `a question states its caller, the space it keeps, and the target it reads in`() = runTest {
        val bodies = CopyOnWriteArrayList<String>()
        val (server, baseUrl) = startServer { body, _ ->
            bodies += body
            200 to ALLOWED
        }
        try {
            val client = clientAt(baseUrl)
            val requests = listOf(AccessResolveRequest.of(document, "list"))
            fun operatorIn(tenantId: String, scope: Scope) = Caller.of(tenantId, scope, "root", crossScope = true)

            // In its own scope: the space is stated, and stated as none when it has none.
            client.resolve(alice, requests)
            client.resolve(Caller.of(tenantId = "t-1", subject = "alice"), requests)
            // In a target, the caller acts in it already: the tenant stated is the one it came from.
            val bobs = Scope("bob", "s-2")
            client.resolve(operatorIn("t-2", bobs), requests, TargetScope.of("t-2", bobs), "t-1")
            client.resolve(operatorIn("t-1", Scope("bob")), requests, TargetScope.of(scope = Scope("bob")), "t-1")
            // A target of a tenant alone keeps the caller's own scope, and so its space.
            client.resolve(operatorIn("t-2", Scope(spaceId = "s-1")), requests, TargetScope.of("t-2"), "t-1")
            // A target of Scope.NONE explicitly clears owner and space with JSON nulls.
            client.resolve(operatorIn("t-2", Scope.NONE), requests, TargetScope.of("t-2", Scope.NONE), "t-1")

            val asked = """"requests":[{"aggregate":"docs.document","queryType":"list"}]"""
            bodies.map { WowJson.mapper.readTree(it) }.assert().isEqualTo(
                listOf(
                    """{$asked,"caller":{"subject":"alice","tenantId":"t-1","spaceId":"s-1"}}""",
                    """{$asked,"caller":{"subject":"alice","tenantId":"t-1","spaceId":null}}""",
                    """{$asked,"caller":{"subject":"root","tenantId":"t-1"},
                        "target":{"tenantId":"t-2","ownerId":"bob","spaceId":"s-2"}}""",
                    """{$asked,"caller":{"subject":"root","tenantId":"t-1"},"target":{"ownerId":"bob"}}""",
                    """{$asked,"caller":{"subject":"root","tenantId":"t-1","spaceId":"s-1"},
                        "target":{"tenantId":"t-2"}}""",
                    """{$asked,"caller":{"subject":"root","tenantId":"t-1"},
                        "target":{"tenantId":"t-2","ownerId":null,"spaceId":null}}""",
                ).map { WowJson.mapper.readTree(it) },
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `an answer for one target is never another's, nor one for the caller's own scope`() = runTest {
        val calls = AtomicInteger(0)
        val (server, baseUrl) = startServer { _, _ ->
            calls.incrementAndGet()
            200 to ALLOWED
        }
        try {
            val client = clientAt(baseUrl)
            val requests = listOf(AccessResolveRequest.of(document, "list"))
            val acting = Caller.of("t-2", Scope("bob"), "root", crossScope = true)
            val target = TargetScope.of("t-2", Scope("bob"))
            client.resolve(acting, requests)
            calls.get().assert().isEqualTo(1)
            client.resolve(acting, requests, target, "t-1")
            calls.get().assert().isEqualTo(2)
            client.resolve(acting, requests, target, "t-3")
            calls.get().assert().isEqualTo(3)
            client.resolve(acting, requests, TargetScope.of(scope = Scope("bob")), "t-2")
            calls.get().assert().isEqualTo(4)
            client.resolve(acting, requests)
            client.resolve(acting, requests, target, "t-1")
            client.resolve(acting, requests, target, "t-3")
            calls.get().assert().isEqualTo(4)
            client.cacheSize().assert().isEqualTo(4)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a caller without a subject is refused before anything is sent`() = runTest {
        val calls = AtomicInteger(0)
        val (server, baseUrl) = startServer { _, _ ->
            calls.incrementAndGet()
            200 to ALLOWED
        }
        try {
            val client = clientAt(baseUrl)
            val requests = listOf(AccessResolveRequest.of(document, "list"))
            assertThrows<AccessResolveException> { client.resolve(Caller.of(tenantId = "t-1"), requests) }.apply {
                code.assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
                peerDecided.assert().isTrue()
            }
            calls.get().assert().isEqualTo(0)
            client.cacheSize().assert().isEqualTo(0)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a question refused for its credentials is asked again, never answered from the cache`() = runTest {
        val answer = AtomicReference(403 to """{"code":"wow.auth.forbidden","retry":"none"}""")
        val (server, baseUrl) = startServer { _, _ -> answer.get() }
        try {
            val client = clientAt(baseUrl)
            val requests = listOf(AccessResolveRequest.of(document, "list"))
            assertThrows<AccessResolveException> { client.resolve(alice, requests) }.apply {
                code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                peerDecided.assert().isTrue()
            }
            client.cacheSize().assert().isEqualTo(0)
            answer.set(200 to ALLOWED)
            client.resolve(alice, requests).getValue(document).authorized.assert().isTrue()
        } finally {
            server.stop(0)
        }
    }

    private companion object {
        const val ALLOWED: String = """{"results":[{
            "aggregate":"docs.document",
            "authorized":true,
            "predicate":{"type":"allowed"},
            "ttlSeconds":20
        }]}"""
    }
}
