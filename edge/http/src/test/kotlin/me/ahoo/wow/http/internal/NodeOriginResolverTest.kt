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

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ClusterMembers
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.coRouter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Reader-side resolution of a wait's [Origin] (`service`, `node`) to an internal `host:port` (#7856):
 * same-service lookup via local memberships, direct registry lookup, cross-service seed `/wow/internal/members`,
 * failover, caching, cooldown, invalid-address rejection, and end-to-end delivery through [HttpSignalSender].
 */
class NodeOriginResolverTest {
    private val refusing = ClusterChannelHandler { ForwardReply.refused(Refusal.NOT_OWNER) }

    @Test
    fun `same-service origins resolve via localMember and refresh on unreachable`(): Unit = runBlocking {
        val calls = mutableListOf<Pair<String, Boolean>>()
        val addresses = mutableMapOf("node-1" to "10.0.0.1:9090", "bad" to "10.0.0.1:9090/evil")
        val resolver = NodeOriginResolver(
            service = "ordering-service",
            localMember = { node, refresh ->
                calls += node to refresh
                addresses[node]
            },
        )
        val origin = Origin("ordering-service", "node-1")
        resolver.resolve(origin).assert().isEqualTo("10.0.0.1:9090")
        calls.assert().containsExactly("node-1" to false)

        // An invalid address from localMember is never returned.
        resolver.resolve(Origin("ordering-service", "bad")).assert().isNull()

        // Marking unreachable forces a refresh on the next lookup.
        addresses["node-1"] = "10.0.0.9:9090"
        resolver.unreachable(origin, "10.0.0.1:9090")
        resolver.resolve(origin).assert().isEqualTo("10.0.0.9:9090")
        calls.last().assert().isEqualTo("node-1" to true)
    }

    @Test
    fun `cross-service origins resolve via directTarget, invalidate cached discovery on unreachable, and expire cleanly`(): Unit =
        runBlocking {
            val clock = TestTimeSource()
            val registryReads = AtomicInteger()
            var liveNodes = mapOf(
                "basket-1" to URI.create("http://10.0.1.5:9092"),
                "basket-2" to URI.create("http://10.0.1.6:9092"),
            )
            // Simulates a cached PeerTargets (like SpringCloudPeerTargets's 30s cache) invalidated by seedsUnreachable.
            var registryCache: Map<String, URI>? = null
            val resolver = NodeOriginResolver(
                service = "payment-service",
                localMember = { _, _ -> null },
                directTarget = { service, node ->
                    if (service != "basket-service") return@NodeOriginResolver null
                    val cached = registryCache ?: liveNodes.also {
                        registryCache = it
                        registryReads.incrementAndGet()
                    }
                    cached[node]
                },
                seedsUnreachable = { service -> if (service == "basket-service") registryCache = null },
                cacheTtl = 30.seconds,
                refreshCooldown = 2.seconds,
                timeSource = clock,
            )
            val one = Origin("basket-service", "basket-1")
            resolver.resolve(one).assert().isEqualTo("10.0.1.5:9092")
            resolver.resolve(one).assert().isEqualTo("10.0.1.5:9092")
            registryReads.get().assert().isEqualTo(1)

            // Unreachable invalidates the cached discovery BEFORE tryDirect and recovers immediately under default 2s cooldown.
            liveNodes = mapOf("basket-1" to URI.create("http://10.0.1.8:9092"))
            resolver.unreachable(one, "10.0.1.5:9092")
            resolver.resolve(one).assert().isEqualTo("10.0.1.8:9092")
            registryReads.get().assert().isEqualTo(2)

            // A second unreachable within cooldown evicts the dead address without returning it.
            resolver.unreachable(one, "10.0.1.8:9092")
            resolver.resolve(one).assert().isNull()
            registryReads.get().assert().isEqualTo(2)
        }

    @Test
    fun `tryDirect refresh after cacheTtl expiry does not extend TTL of stale unrelated entries`(): Unit = runBlocking {
        val clock = TestTimeSource()
        var liveNodes = mapOf(
            "basket-1" to URI.create("http://10.0.1.5:9092"),
            "basket-2" to URI.create("http://10.0.1.6:9092"),
        )
        val resolver = NodeOriginResolver(
            service = "payment-service",
            localMember = { _, _ -> null },
            directTarget = { service, node -> liveNodes[node].takeIf { service == "basket-service" } },
            cacheTtl = 30.seconds,
            refreshCooldown = 2.seconds,
            timeSource = clock,
        )
        val one = Origin("basket-service", "basket-1")
        val two = Origin("basket-service", "basket-2")
        resolver.resolve(one).assert().isEqualTo("10.0.1.5:9092")
        resolver.resolve(two).assert().isEqualTo("10.0.1.6:9092")

        // Expire the service entry; basket-2 is gone, basket-1 moved.
        clock += 31.seconds
        liveNodes = mapOf("basket-1" to URI.create("http://10.0.1.9:9092"))
        resolver.resolve(one).assert().isEqualTo("10.0.1.9:9092")
        resolver.resolve(two).assert().isNull()
    }

    @Test
    fun `resolving distinct peer nodes via directTarget within refreshCooldown should not suppress newly seen nodes`():
        Unit = runBlocking {
        val clock = TestTimeSource()
        val liveNodes = mapOf(
            "basket-1" to URI.create("http://10.0.1.5:9092"),
            "basket-2" to URI.create("http://10.0.1.6:9092"),
            "basket-3" to URI.create("http://10.0.1.7:9092"),
        )
        val resolver = NodeOriginResolver(
            service = "payment-service",
            localMember = { _, _ -> null },
            directTarget = { service, node -> liveNodes[node].takeIf { service == "basket-service" } },
            cacheTtl = 30.seconds,
            refreshCooldown = 2.seconds,
            timeSource = clock,
        )
        resolver.resolve(Origin("basket-service", "basket-1")).assert().isEqualTo("10.0.1.5:9092")
        resolver.resolve(Origin("basket-service", "basket-2")).assert().isEqualTo("10.0.1.6:9092")
        resolver.resolve(Origin("basket-service", "basket-3")).assert().isEqualTo("10.0.1.7:9092")
    }

    /**
     * A registry that lists nodes by id behind a cache, as a discovery's: [live] is what it holds, and a lookup finds
     * what [live] held when the cache was last dropped.
     */
    private class CachedRegistry(var live: Map<String, String>) {
        val asked = mutableListOf<String>()
        val seedReads = AtomicInteger()
        var drops = 0
            private set
        private var cached: Map<String, String>? = null

        fun resolver(clock: TestTimeSource) = NodeOriginResolver(
            service = "payment-service",
            localMember = { _, _ -> null },
            directTarget = { _, node ->
                asked += node
                val held = cached ?: live.also { cached = it }
                held[node]?.let { URI.create("http://$it") }
            },
            serviceSeeds = {
                seedReads.incrementAndGet()
                emptyList()
            },
            seedsUnreachable = {
                drops++
                cached = null
            },
            cacheTtl = 30.seconds,
            refreshCooldown = 2.seconds,
            timeSource = clock,
        )
    }

    @Test
    fun `an unknown node asked for twice within the cooldown should cost one direct lookup and one seed read`(): Unit =
        runBlocking {
            val clock = TestTimeSource()
            val registry = CachedRegistry(mapOf("basket-1" to "10.0.1.5:9092", "basket-2" to "10.0.1.6:9092"))
            val resolver = registry.resolver(clock)
            resolver.resolve(Origin("basket-service", "basket-1")).assert().isEqualTo("10.0.1.5:9092")
            val unknown = Origin("basket-service", "basket-gone")
            repeat(2) { resolver.resolve(unknown).assert().isNull() }
            registry.asked.assert().containsExactly("basket-1", "basket-gone")
            registry.seedReads.get().assert().isEqualTo(1)

            // The service's cooldown, which the miss spent, holds no other node's lookup back.
            resolver.resolve(Origin("basket-service", "basket-2")).assert().isEqualTo("10.0.1.6:9092")
            registry.seedReads.get().assert().isEqualTo(1)

            clock += 2.seconds
            resolver.resolve(unknown).assert().isNull()
            registry.asked.assert().containsExactly("basket-1", "basket-gone", "basket-2", "basket-gone")
            registry.seedReads.get().assert().isEqualTo(2)
        }

    @Test
    fun `a node that moves soon after it was found should be found again at once`(): Unit = runBlocking {
        val registry = CachedRegistry(mapOf("basket-1" to "10.0.1.5:9092", "basket-2" to "10.0.1.6:9092"))
        val resolver = registry.resolver(TestTimeSource())
        val two = Origin("basket-service", "basket-2")
        resolver.resolve(Origin("basket-service", "basket-1"))
        resolver.resolve(two).assert().isEqualTo("10.0.1.6:9092")
        registry.live = mapOf("basket-1" to "10.0.1.5:9092", "basket-2" to "10.0.1.16:9092")
        resolver.unreachable(two, "10.0.1.6:9092")
        // Asked for at this instant already: its report has the registry read again, which is asked all the same.
        resolver.resolve(two).assert().isEqualTo("10.0.1.16:9092")
        registry.drops.assert().isEqualTo(1)
        registry.seedReads.get().assert().isZero()
    }

    @Test
    fun `a dead address the registry still caches should not be returned, its report kept for later`(): Unit =
        runBlocking {
            val clock = TestTimeSource()
            val registry = CachedRegistry(mapOf("basket-1" to "10.0.1.5:9092", "basket-2" to "10.0.1.6:9092"))
            val resolver = registry.resolver(clock)
            val one = Origin("basket-service", "basket-1")
            val two = Origin("basket-service", "basket-2")
            resolver.resolve(one)
            resolver.resolve(two)
            clock += 2.seconds
            // The first report drops the registry's cache, and spends the service's cooldown.
            resolver.unreachable(one, "10.0.1.5:9092")
            resolver.resolve(one).assert().isEqualTo("10.0.1.5:9092")
            registry.drops.assert().isEqualTo(1)

            // The second comes within it: the registry is asked, and its cache still gives the dead address.
            registry.live = mapOf("basket-1" to "10.0.1.5:9092", "basket-2" to "10.0.1.16:9092")
            clock += 1.seconds
            resolver.unreachable(two, "10.0.1.6:9092")
            resolver.resolve(two).assert().isNull()
            registry.asked.assert().containsExactly("basket-1", "basket-2", "basket-1", "basket-2")
            registry.drops.assert().isEqualTo(1)

            // Its report was kept: the next lookup past the cooldown drops the cache for it.
            clock += 1.seconds
            resolver.resolve(two).assert().isEqualTo("10.0.1.16:9092")
            registry.drops.assert().isEqualTo(2)
            registry.seedReads.get().assert().isZero()
        }

    @Test
    fun `a node no table ever held, asked for twice within the cooldown, should cost one direct lookup`(): Unit =
        runBlocking {
            val clock = TestTimeSource()
            val registry = CachedRegistry(mapOf("basket-1" to "10.0.1.5:9092"))
            val resolver = registry.resolver(clock)
            val unknown = Origin("basket-service", "basket-gone")
            // The first finds no table at all, then an expired one; the second the empty one just read.
            listOf(1, 2).forEach { lookups ->
                repeat(2) { resolver.resolve(unknown).assert().isNull() }
                registry.asked.assert().hasSize(lookups)
                registry.seedReads.get().assert().isEqualTo(lookups)
                clock += 30.seconds
            }
        }

    @Test
    fun `reports of nodes gone for good should not add up over the tables that expire`(): Unit = runBlocking {
        val clock = TestTimeSource()
        val live = mutableMapOf<String, URI>()
        val resolver = NodeOriginResolver(
            service = "payment-service",
            localMember = { _, _ -> null },
            directTarget = { _, node -> live[node] },
            cacheTtl = 30.seconds,
            refreshCooldown = 2.seconds,
            timeSource = clock,
        )
        repeat(20) { generation ->
            // Each generation's nodes are found, then reported unreachable, and never asked for again.
            listOf("a", "b").forEach { name ->
                val node = Origin("basket-service", "basket-$generation-$name")
                live[node.node] = URI.create("http://10.0.$generation.5:9092")
                resolver.resolve(node).assert().isEqualTo("10.0.$generation.5:9092")
                resolver.unreachable(node, "10.0.$generation.5:9092")
            }
            resolver.staleCount("basket-service").assert().isEqualTo(2)
            clock += 30.seconds
        }
        // Nor do they where nothing is looked up between them.
        repeat(5) { index ->
            resolver.unreachable(Origin("basket-service", "basket-late-$index"), "10.1.$index.5:9092")
            resolver.staleCount("basket-service").assert().isEqualTo(1)
            clock += 30.seconds
        }
    }

    @Test
    fun `a dead address should be kept out for the cooldown also when the table expires within it`(): Unit =
        runBlocking {
            val clock = TestTimeSource()
            val all = mapOf("basket-1" to "10.0.1.5:9092", "basket-2" to "10.0.1.6:9092", "basket-3" to "10.0.1.7:9092")
            val registry = CachedRegistry(all)
            val resolver = registry.resolver(clock)
            val (one, two, three) = all.keys.map { Origin("basket-service", it) }
            listOf(one, two, three).forEach { resolver.resolve(it).assert().isEqualTo(all[it.node]) }
            clock += 29.seconds
            // The first report has the registry read again, which spends the service's cooldown.
            resolver.unreachable(one, "10.0.1.5:9092")
            resolver.resolve(one).assert().isEqualTo("10.0.1.5:9092")
            resolver.unreachable(two, "10.0.1.6:9092")
            registry.live = all + ("basket-2" to "10.0.1.16:9092")

            // The table expires, and another node's lookup starts the next: the registry's cache still lists the dead.
            clock += 1.seconds
            resolver.resolve(three).assert().isEqualTo("10.0.1.7:9092")
            resolver.resolve(two).assert().isNull()
            registry.drops.assert().isEqualTo(1)

            clock += 1.seconds
            resolver.resolve(two).assert().isEqualTo("10.0.1.16:9092")
            registry.drops.assert().isEqualTo(2)
        }

    private fun membersServer(service: String, members: () -> ClusterMembers): InternalServer =
        InternalServer(internalRoutes(refusing, { }, service = service, members = members))

    @Test
    fun `cross-service origins resolve via peer members route, cache all nodes, fail over, and ignore bad entries`(): Unit =
        runBlocking {
            val clock = TestTimeSource()
            val fetches = AtomicInteger()
            val members = AtomicReference(
                listOf(
                    ClusterMembers.NodeEndpoint("basket-1", "10.0.2.1:9092"),
                    ClusterMembers.NodeEndpoint("basket-2", "10.0.2.2:9092"),
                    ClusterMembers.NodeEndpoint("basket-bad", "user:secret@10.0.2.3:9092/x"),
                ),
            )
            // First seed returns the wrong service name; second returns 500; third returns real basket-service.
            membersServer("other-service") { ClusterMembers(service = "other-service", members = emptyList()) }
                .use { wrongService ->
                    InternalServer(
                        coRouter { GET(InternalHttp.MEMBERS_PATH) { ServerResponse.status(500).buildAndAwait() } },
                    ).use { failingSeed ->
                        membersServer("basket-service") {
                            fetches.incrementAndGet()
                            ClusterMembers(service = "basket-service", members = members.get())
                        }.use { goodSeed ->
                            val seeds = listOf(wrongService, failingSeed, goodSeed)
                                .map { URI.create("http://${it.address}") }
                            val resolver = NodeOriginResolver(
                                service = "payment-service",
                                localMember = { _, _ -> null },
                                serviceSeeds = { seeds },
                                cacheTtl = 30.seconds,
                                refreshCooldown = 2.seconds,
                                timeSource = clock,
                            )
                            resolver.resolve(Origin("basket-service", "basket-1")).assert().isEqualTo("10.0.2.1:9092")
                            resolver.resolve(Origin("basket-service", "basket-2")).assert().isEqualTo("10.0.2.2:9092")
                            fetches.get().assert().isEqualTo(1)

                            // Malformed entry is filtered out; first miss after initial fetch refreshes once,
                            // then a second miss within refreshCooldown is throttled.
                            resolver.resolve(Origin("basket-service", "basket-bad")).assert().isNull()
                            fetches.get().assert().isEqualTo(2)
                            resolver.resolve(Origin("basket-service", "basket-gone")).assert().isNull()
                            fetches.get().assert().isEqualTo(2)

                            // After cooldown, a miss triggers a fresh fetch and picks up a newly joined node.
                            clock += 2.seconds
                            members.set(
                                listOf(
                                    ClusterMembers.NodeEndpoint("basket-1", "10.0.2.1:9092"),
                                    ClusterMembers.NodeEndpoint("basket-3", "10.0.2.9:9092"),
                                ),
                            )
                            resolver.resolve(Origin("basket-service", "basket-3")).assert().isEqualTo("10.0.2.9:9092")
                            fetches.get().assert().isEqualTo(3)
                        }
                    }
                }
        }

    @Test
    fun `discovery failures and unreachable seeds return null cleanly and notify seedsUnreachable`(): Unit =
        runBlocking {
            val clock = TestTimeSource()
            val notified = mutableListOf<String>()
            val failingDiscovery = NodeOriginResolver(
                service = "payment-service",
                localMember = { _, _ -> null },
                directTarget = { _, _ -> error("direct lookup failed") },
                serviceSeeds = { error("no namespace configured") },
                cacheTtl = 1.seconds,
                refreshCooldown = 0.milliseconds,
                timeSource = clock,
            )
            failingDiscovery.resolve(Origin("basket-service", "basket-1")).assert().isNull()
            // After TTL expiry, second failure does not warn again and still returns null cleanly.
            clock += 2.seconds
            failingDiscovery.resolve(Origin("basket-service", "basket-1")).assert().isNull()

            withRefusingPort { closedPort ->
                val unreachableSeeds = NodeOriginResolver(
                    service = "payment-service",
                    localMember = { _, _ -> null },
                    serviceSeeds = {
                        listOf(
                            URI.create("https://ignored:9090"),
                            URI.create("http://127.0.0.1:$closedPort"),
                        )
                    },
                    seedsUnreachable = { notified += it },
                    refreshCooldown = 0.milliseconds,
                    timeSource = clock,
                )
                unreachableSeeds.resolve(Origin("basket-service", "basket-1")).assert().isNull()
                notified.assert().containsExactly("basket-service")
                unreachableSeeds.unreachable(Origin("basket-service", "basket-1"), "127.0.0.1:$closedPort")
                unreachableSeeds.resolve(Origin("basket-service", "basket-1")).assert().isNull()
            }
        }

    @Test
    fun `HttpSignalSender resolves origin by node id and follows a restarted node to its new port`(): Unit =
        runBlocking {
            val receivedFirst = CopyOnWriteArrayList<WaitSignal>()
            val receivedSecond = CopyOnWriteArrayList<WaitSignal>()
            val originTwoAddress = AtomicReference<String>()
            val clock = TestTimeSource()
            withRefusingPort { deadPort ->
                originTwoAddress.set("127.0.0.1:$deadPort")
                InternalServer(
                    internalRoutes(refusing, { receivedFirst += it }, service = "basket-service"),
                ).use { first ->
                    InternalServer(
                        internalRoutes(
                            refusing,
                            { receivedSecond += it },
                            service = "basket-service",
                            members = {
                                ClusterMembers(
                                    service = "basket-service",
                                    members = listOf(
                                        ClusterMembers.NodeEndpoint("basket-1", first.address),
                                        ClusterMembers.NodeEndpoint("basket-2", originTwoAddress.get()),
                                    ),
                                )
                            },
                        ),
                    ).use { second ->
                        val resolver = NodeOriginResolver(
                            service = "ordering-service",
                            localMember = { _, _ -> null },
                            serviceSeeds = { listOf(URI.create("http://${second.address}")) },
                            cacheTtl = 30.seconds,
                            timeSource = clock,
                        )
                        HttpSignalSender(
                            service = "ordering-service",
                            options = HttpSignalSenderOptions(retryBackoff = 20.milliseconds, maxAttempts = 5),
                            origins = resolver,
                        ).use { sender ->
                            // 1) Resolve basket-1 via /wow/internal/members and deliver w-1 (also caches basket-2 -> deadPort).
                            val originOne = Origin("basket-service", "basket-1")
                            sender.send(originOne, WaitSignal(waitId = "w-1", result = committed("c-1")), deadline())
                            eventually { receivedFirst.size == 1 }
                            receivedFirst.single().waitId.assert().isEqualTo("w-1")

                            // 2) basket-2 restarts on second.address; sender tries cached deadPort, gets ConnectException,
                            //    marks it unreachable, re-resolves via /wow/internal/members, and delivers w-2 to second.
                            originTwoAddress.set(second.address)
                            val originTwo = Origin("basket-service", "basket-2")
                            sender.send(originTwo, WaitSignal(waitId = "w-2", result = committed("c-2")), deadline())
                            eventually { receivedSecond.size == 1 }
                            receivedSecond.single().waitId.assert().isEqualTo("w-2")
                            sender.dropped.assert().isEqualTo(0L)
                        }
                    }
                }
            }
        }

    @Test
    fun `addressOf parses valid http URIs and rejects invalid ones`() {
        NodeOriginResolver.addressOf(URI.create("http://10.0.0.5:9090")).assert().isEqualTo("10.0.0.5:9090")
        NodeOriginResolver.addressOf(URI.create("http://10.0.0.5:9090/")).assert().isEqualTo("10.0.0.5:9090")
        NodeOriginResolver.addressOf(URI.create("http://[::1]:9090")).assert().isEqualTo("[::1]:9090")
        NodeOriginResolver.addressOf(URI.create("http://basket.internal")).assert().isEqualTo("basket.internal:80")
        listOf(
            "https://10.0.0.5:9090",
            "http://user@10.0.0.5:9090",
            "http://user@bad_host:9090",
            "http://10.0.0.5:9090/extra",
            "http://10.0.0.5:9090?a=1",
            "http://10.0.0.5:9090#frag",
            "http:///no-host",
            "http://10.0.0.5:70000",
            "http://bad_host:9090",
        ).forEach { invalid ->
            NodeOriginResolver.addressOf(URI.create(invalid)).assert().isNull()
        }
    }

    @Test
    fun `a seed that stalls or overflows its response body fails over to the next healthy seed without hanging close`(): Unit =
        runBlocking {
            val oversized = ByteArray(NodeOriginResolver.MAX_MEMBERS_RESPONSE_BYTES + 128) { ' '.code.toByte() }
            val oversizedServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext(InternalHttp.MEMBERS_PATH) { exchange ->
                    exchange.sendResponseHeaders(200, oversized.size.toLong())
                    runCatching { exchange.responseBody.use { it.write(oversized) } }
                }
                start()
            }
            val client = InternalHttp.client()
            try {
                membersServer("peer-service") {
                    ClusterMembers(
                        service = "peer-service",
                        members = listOf(ClusterMembers.NodeEndpoint("peer-1", "10.0.0.5:9091")),
                    )
                }.use { healthy ->
                    StallingSeed().use { stalling ->
                        val oversizedUri = URI.create("http://127.0.0.1:${oversizedServer.address.port}")
                        val healthyUri = URI.create("http://${healthy.address}")
                        // Warm up the Reactor Netty + WebFlux server once so cold classloading cannot trip lookupTimeout.
                        BoundedHttpExchange.sendBytes(
                            client = client,
                            request = HttpRequest.newBuilder(
                                InternalHttp.uri(healthy.address, InternalHttp.MEMBERS_PATH),
                            ).header(WowHeaders.SERVICE, "caller-service").GET().build(),
                            timeout = 10.seconds,
                            maxBytes = NodeOriginResolver.MAX_MEMBERS_RESPONSE_BYTES,
                        ) { "warmup timed out" }.statusCode().assert().isEqualTo(200)

                        val resolver = NodeOriginResolver(
                            service = "caller-service",
                            localMember = { _, _ -> null },
                            serviceSeeds = { listOf(stalling.uri, oversizedUri, healthyUri) },
                            client = client,
                            lookupTimeout = 500.milliseconds,
                        )
                        val resolved = withTimeoutOrNull(10.seconds) {
                            resolver.resolve(Origin("peer-service", "peer-1"))
                        }
                        resolved.assert().isEqualTo("10.0.0.5:9091")
                        assertClientClosesPromptly(client)
                    }
                }
            } finally {
                oversizedServer.stop(0)
                client.shutdownNow()
                client.close()
            }
        }

    @Test
    fun `cancelling a stalled origin lookup releases peer lock and cancels the exchange so client close returns`(): Unit =
        runBlocking {
            val client = InternalHttp.client()
            try {
                membersServer("peer-service") {
                    ClusterMembers(
                        service = "peer-service",
                        members = listOf(ClusterMembers.NodeEndpoint("peer-1", "10.0.0.8:9091")),
                    )
                }.use { healthy ->
                    StallingSeed().use { stalling ->
                        val seeds = AtomicReference(listOf(stalling.uri))
                        val resolver = NodeOriginResolver(
                            service = "caller-service",
                            localMember = { _, _ -> null },
                            serviceSeeds = { seeds.get() },
                            client = client,
                            lookupTimeout = 30.seconds,
                            refreshCooldown = 0.milliseconds,
                        )
                        val stalledLookup = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                            resolver.resolve(Origin("peer-service", "peer-1"))
                        }
                        stalling.stalled.await(5, TimeUnit.SECONDS).assert().isTrue()
                        stalledLookup.cancelAndJoin()
                        stalledLookup.isCancelled.assert().isTrue()

                        // peer.lock was released on cancellation, so a subsequent lookup succeeds immediately.
                        seeds.set(listOf(URI.create("http://${healthy.address}")))
                        withTimeoutOrNull(2.seconds) {
                            resolver.resolve(Origin("peer-service", "peer-1"))
                        }.assert().isEqualTo("10.0.0.8:9091")

                        assertClientClosesPromptly(client)
                    }
                }
            } finally {
                client.shutdownNow()
                client.close()
            }
        }

    private fun assertClientClosesPromptly(client: java.net.http.HttpClient) {
        val closed = AtomicBoolean(false)
        val closer = thread(isDaemon = true, name = "origin-resolver-client-close") {
            client.close()
            closed.set(true)
        }
        closer.join(5_000)
        closed.get().assert().describedAs("HttpClient.close() returned within 5s").isTrue()
    }

    private class StallingSeed : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val stalled = CountDownLatch(1)
        val uri: URI = URI.create("http://127.0.0.1:${server.localPort}")
        private val thread = thread(isDaemon = true, name = "stalling-members-seed") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets += socket
                runCatching {
                    val input = socket.getInputStream()
                    val buffer = ByteArray(8 * 1024)
                    var read = 0
                    while (read < buffer.size) {
                        val n = input.read(buffer, read, buffer.size - read)
                        if (n < 0 || String(buffer, 0, read + n, Charsets.US_ASCII).contains("\r\n\r\n")) break
                        read += n
                    }
                    socket.getOutputStream().apply {
                        write(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 128\r\n\r\n"
                                .toByteArray(Charsets.US_ASCII),
                        )
                        write('{'.code)
                        flush()
                    }
                    stalled.countDown()
                }
            }
        }

        override fun close() {
            sockets.forEach { runCatching { it.close() } }
            runCatching { server.close() }
            thread.join(5_000)
        }
    }
}
