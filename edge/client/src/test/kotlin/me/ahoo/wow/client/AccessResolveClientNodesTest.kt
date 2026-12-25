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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Which nodes of the owning service [AccessResolveClient] asks (#10683): the next one in turn, on to another where one
 * does not take the question, past one that went silent; and what it ends as, and who hears of it, when none answers.
 */
class AccessResolveClientNodesTest {
    private val document = AggregateType("docs", "document")
    private val alice = Caller.of(tenantId = "t-1", subject = "alice")

    /** The answer of a node that lets the caller read [document], never cached, so every question is asked. */
    private val allowed = Reply(
        200,
        mapOf("Content-Type" to "application/json"),
        """{"results":[{"aggregate":"docs.document","authorized":true,"predicate":{"type":"allowed"},"policyVersion":"v1","ttlSeconds":0}]}"""
            .toByteArray(),
    )

    private fun refusal(status: Int, code: String): Reply =
        Reply.problem(status, mapOf("status" to status, "code" to code))

    /**
     * The nodes of a peer, listed for its context or, with [service], for that service alone. Told that none was
     * reached, it reads the list again at once, as the DNS discovery does: the list is another then ([PeerList]).
     */
    private class ListedNodes(private val nodes: List<URI>, private val service: String? = null) : EndpointResolver {
        private val generation = AtomicInteger(1)
        val told = CopyOnWriteArrayList<String>()

        private fun listed(): List<URI> = PeerList(nodes, generation.get().toLong())

        override suspend fun resolve(context: String, port: Port): URI? = resolveAll(context, port).firstOrNull()

        override suspend fun resolveAll(context: String, port: Port): List<URI> =
            if (service == null && port == Port.INTERNAL) listed() else emptyList()

        override suspend fun resolveService(service: String, port: Port): URI? =
            resolveAllService(service, port).firstOrNull()

        override suspend fun resolveAllService(service: String, port: Port): List<URI> =
            if (service == this.service && port == Port.INTERNAL) listed() else emptyList()

        override fun unreachable(context: String, port: Port) {
            told += "context $context"
            generation.incrementAndGet()
        }

        override fun unreachableService(service: String, port: Port) {
            told += "service $service"
            generation.incrementAndGet()
        }
    }

    private fun clientOf(
        endpoints: EndpointResolver,
        requestTimeout: Duration = 5.seconds,
        identityHeaders: Map<String, String> = mapOf("CoSec-Identity" to "token"),
    ) = AccessResolveClient(
        service = "insights-service",
        endpoints = endpoints,
        identityHeaders = { identityHeaders },
        requestTimeout = requestTimeout,
    )

    private suspend fun AccessResolveClient.ask(service: String? = null): AccessResolveResult =
        resolve(alice, listOf(AccessResolveRequest.of(document, "list", service = service))).getValue(document)

    @ParameterizedTest
    @ValueSource(strings = ["no connection", FrameworkCodes.NODE_CLOSING, FrameworkCodes.ROUTE_NOT_FOUND])
    fun `a question the first node does not take should be answered by the second (#10683)`(refusal: String) = runTest {
        withRefusingPort { port ->
            // The nodes of the context, then those of the service where the context lists none.
            listOf(null, "docs-service").forEach { service ->
                val status = if (refusal == FrameworkCodes.ROUTE_NOT_FOUND) 404 else 503
                FakePeer().reply(refusal(status, refusal)).use { refusing ->
                    FakePeer().reply(allowed).use { second ->
                        val unconnected = refusal == "no connection"
                        val first = if (unconnected) URI.create("http://127.0.0.1:$port") else refusing.base
                        val nodes = ListedNodes(listOf(first, second.base), service)
                        clientOf(nodes).ask(service).authorized.assert().isTrue()
                        refusing.taken.assert().hasSize(if (unconnected) 0 else 1)
                        second.taken.single().path.assert().isEqualTo(AccessResolveClient.ACCESS_RESOLVE_PATH)
                        nodes.told.assert().isEmpty()
                    }
                }
            }
        }
    }

    @Test
    fun `two questions in a row should go to different nodes (#10683)`() = runTest {
        FakePeer().reply(allowed).use { first ->
            FakePeer().reply(allowed).use { second ->
                val client = clientOf(ListedNodes(listOf(first.base, second.base)))
                repeat(2) { client.ask().authorized.assert().isTrue() }
                first.taken.assert().hasSize(1)
                second.taken.assert().hasSize(1)
            }
        }
    }

    @Test
    fun `a node that ran into the timeout should be passed over by the questions that follow (#10683)`() = runTest {
        listOf(null, "docs-service").forEach { service ->
            FakePeer().reply(Reply.HELD).use { held ->
                FakePeer().reply(allowed).use { live ->
                    val client = clientOf(ListedNodes(listOf(held.base, live.base), service), 2.seconds)
                    assertThrows<AccessResolveException> { client.ask(service) }
                        .code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                    // More than one round over both nodes: the silent one is not merely the next in turn.
                    repeat(4) { client.ask(service).authorized.assert().isTrue() }
                    held.taken.assert().hasSize(1)
                    live.taken.assert().hasSize(4)
                }
            }
        }
    }

    @Test
    fun `a question no node answers should be asked of each once and fail closed with its code (#10683)`() = runTest {
        FakePeer().reply(refusal(503, FrameworkCodes.NODE_STARTING)).use { first ->
            FakePeer().reply(refusal(503, FrameworkCodes.NODE_CLOSING)).use { second ->
                val nodes = ListedNodes(listOf(first.base, second.base))
                assertThrows<AccessResolveException> { clientOf(nodes).ask() }.also {
                    it.status.assert().isEqualTo(503)
                    it.code.assert().isEqualTo(FrameworkCodes.NODE_CLOSING)
                }
                first.taken.assert().hasSize(1)
                second.taken.assert().hasSize(1)
                nodes.told.assert().isEmpty()
            }
        }
        // None reached, or the only one silent: the resolver of the list they came from is told, to look again.
        withRefusingPort { port ->
            FakePeer().reply(Reply.HELD).use { held ->
                val refusing = URI.create("http://127.0.0.1:$port")
                listOf(null to "context docs", "docs-service" to "service docs-service").forEach { (service, told) ->
                    listOf(listOf(refusing, refusing), listOf(held.base)).forEach { listed ->
                        val nodes = ListedNodes(listed, service)
                        assertThrows<AccessResolveException> { clientOf(nodes, 1.seconds).ask(service) }.also {
                            it.status.assert().isNull()
                            it.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                        }
                        nodes.told.assert().containsExactly(told)
                    }
                }
            }
        }
    }

    @Test
    fun `an identity header should not name another service than the client's own (#10683)`() = runTest {
        FakePeer().reply(allowed).use { node ->
            val forwarded = mapOf("CoSec-Identity" to "token", "wow-service" to "ops-service")
            clientOf(ListedNodes(listOf(node.base)), identityHeaders = forwarded).ask().authorized.assert().isTrue()
            // The peer takes the first value of the header, so the client's own is the first or the only one.
            node.taken.single().headers.getValue(WowHeaders.SERVICE).substringBefore(",")
                .assert().isEqualTo("insights-service")
        }
    }

    @Test
    fun `a codeless proxy 401 or 403 should keep its auth code while marking peerDecided false (#10683)`() = runTest {
        listOf(
            401 to FrameworkCodes.AUTH_UNAUTHENTICATED,
            403 to FrameworkCodes.AUTH_FORBIDDEN,
        ).forEach { (status, expectedCode) ->
            FakePeer().reply(Reply(status, mapOf("Content-Type" to "text/plain"), "proxy".toByteArray())).use { proxy ->
                assertThrows<AccessResolveException> { clientOf(ListedNodes(listOf(proxy.base))).ask() }.also {
                    it.status.assert().isEqualTo(status)
                    it.code.assert().isEqualTo(expectedCode)
                    it.peerDecided.assert().isFalse()
                }
            }
            FakePeer().reply(refusal(status, expectedCode)).use { peer ->
                assertThrows<AccessResolveException> { clientOf(ListedNodes(listOf(peer.base))).ask() }.also {
                    it.status.assert().isEqualTo(status)
                    it.code.assert().isEqualTo(expectedCode)
                    it.peerDecided.assert().isTrue()
                }
            }
        }
    }

    @Test
    fun `an undecided wow_auth_unavailable result should never be cached and should evict prior entries (#10683)`() =
        runTest {
            val cachedAllowed = Reply(
                200,
                mapOf("Content-Type" to "application/json"),
                """{"results":[{"aggregate":"docs.document","authorized":true,"predicate":{"type":"allowed"},"policyVersion":"v1","ttlSeconds":20}]}"""
                    .toByteArray(),
            )
            val authUnavailable = Reply(
                200,
                mapOf("Content-Type" to "application/json"),
                """{"results":[{"aggregate":"docs.document","authorized":false,"denyCode":"${FrameworkCodes.AUTH_UNAVAILABLE}","policyVersion":"v1","ttlSeconds":20}]}"""
                    .toByteArray(),
            )
            FakePeer().reply(authUnavailable, cachedAllowed).use { node ->
                val client = clientOf(ListedNodes(listOf(node.base)))
                val first = client.ask()
                first.authorized.assert().isFalse()
                first.denyCode.assert().isEqualTo(FrameworkCodes.AUTH_UNAVAILABLE)
                client.cacheSize().assert().isEqualTo(0)

                // Second call hits the peer instead of reusing the transient AUTH_UNAVAILABLE blip.
                client.ask().authorized.assert().isTrue()
                node.taken.assert().hasSize(2)
                client.cacheSize().assert().isEqualTo(1)
            }
        }
}
