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

package me.ahoo.wow.spring.boot.node

import com.sun.net.httpserver.HttpServer
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.wire.CallHeader
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.Port
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.JobManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.http.DnsPeerDiscovery
import me.ahoo.wow.spring.boot.http.NodePeers
import me.ahoo.wow.spring.boot.http.SrvLookup
import me.ahoo.wow.spring.boot.http.SrvRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.context.support.StaticApplicationContext
import org.springframework.mock.env.MockEnvironment
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(InternalWowApi::class)
class TopologySyncerTest {
    @Test
    fun `payload projection excludes defs and produces stable digest`() {
        val manifest = sampleManifest()
        val first = TopologyPayload.buildAll(manifest, "eshop-ordering-service", 100L).single()
        val second = TopologyPayload.buildAll(manifest, "eshop-ordering-service", 999L).single()

        first.contextName.assert().isEqualTo("eshop-ordering")
        first.digest.assert().isEqualTo(second.digest)

        val json = WowJson.mapper.readTree(first.body)
        json["service"].asString().assert().isEqualTo("eshop-ordering-service")
        json["version"].asString().assert().isEqualTo("1.2.3")
        json["digest"].asString().assert().isEqualTo(first.digest)
        json["syncedAt"].asLong().assert().isEqualTo(100L)
        json["context"]["name"].asString().assert().isEqualTo("eshop-ordering")
        val order = json["context"]["aggregates"].first()
        order["commands"].first()["produces"].first().asString().assert().isEqualTo("OrderSubmitted")
        order["commands"].first()["transformsTo"].first().asString().assert().isEqualTo("eshop-ordering.order.Cancel")
        order["commands"].first()["description"].asString().assert().isEqualTo("Submit a new order")
        order["events"].first()["description"].asString().assert().isEqualTo("Order was submitted")
        order["queries"].first().asString().assert().isEqualTo("snapshot")
        order["schedules"].first().asString().assert().isEqualTo("eshop-ordering.order.ExpireOrder")
        val saga = json["context"]["subscriptions"].first()
        saga["derives"].first().asString().assert().isEqualTo("eshop-inventory.stock.ReserveStock")
        saga["calls"].first().asString().assert().isEqualTo("eshop-payment.payment.Authorize")
        saga["schedules"].first().asString().assert().isEqualTo("eshop-ordering.order.RemindPayment")
        saga["rejected"].first().asString().assert().isEqualTo("eshop-inventory.stock.ReserveStock")
        saga["committed"].first().asString().assert().isEqualTo("eshop-inventory.stock.ReserveStock")
        saga["job"]["name"].asString().assert().isEqualTo("order-sweep")
        json["context"]["published"].first()["topic"].asString().assert().isEqualTo("wow.eshop-ordering.order.state")
        String(first.body).assert().doesNotContain("\$defs")

        val versionless = TopologyPayload.buildAll(
            Manifest(service = null, contexts = manifest.contexts),
            "eshop-ordering-service",
            100L,
        ).single()
        WowJson.mapper.readTree(versionless.body).has("version").assert().isFalse()
    }

    @Test
    fun `syncer posts to internal endpoint, reuses request id across retries, and uses fresh request id on restart`() {
        val attempts = AtomicInteger(0)
        val synced = CountDownLatch(1)
        val restarted = CountDownLatch(1)
        val requestIds = CopyOnWriteArrayList<String>()
        val captured = AtomicReference<CapturedRequest>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes()
            requestIds += exchange.requestHeaders.getFirst(WowHeaders.REQUEST_ID)
            val attempt = attempts.incrementAndGet()
            if (attempt == 1) {
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
                return@createContext
            }
            captured.set(captureRequest(exchange, body))
            respondOk(exchange)
            if (attempt == 2) synced.countDown() else restarted.countDown()
        }
        server.start()
        try {
            val baseUrl = URI.create("http://127.0.0.1:${server.address.port}")
            val fixedClock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC)
            val syncer = newSyncer(resolveTargets = { listOf(baseUrl) }, clock = fixedClock)
            syncer.phase.assert().isEqualTo(WowLifecycles.NODE_PHASE + 512)
            syncer.start()
            try {
                synced.await(5, TimeUnit.SECONDS).assert().isTrue()
                attempts.get().assert().isEqualTo(2)
                requestIds[0].assert().isEqualTo(requestIds[1])
                assertCapturedOrderingSync(captured.get())
            } finally {
                syncer.stop()
                syncer.isRunning.assert().isFalse()
            }
            // A restart produces a fresh request id even for the exact same manifest and digest.
            val restartedSyncer = newSyncer(resolveTargets = { listOf(baseUrl) }, clock = fixedClock)
            restartedSyncer.start()
            try {
                restarted.await(5, TimeUnit.SECONDS).assert().isTrue()
                requestIds.size.assert().isEqualTo(3)
                requestIds[2].assert().isNotEqualTo(requestIds[0])
            } finally {
                restartedSyncer.stop()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `syncer does not start when disabled or when manifest has no contexts`() {
        val disabled = newSyncer(enabled = false, resolveTargets = { emptyList() })
        disabled.start()
        disabled.isRunning.assert().isFalse()

        val empty = newSyncer(manifest = Manifest(contexts = emptyList()), resolveTargets = { emptyList() })
        empty.start()
        empty.isRunning.assert().isFalse()
    }

    @Test
    fun `syncer cancels active backoff retry loop on stop`() {
        val attempts = AtomicInteger(0)
        val firstAttempt = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            attempts.incrementAndGet()
            exchange.sendResponseHeaders(503, -1)
            exchange.close()
            firstAttempt.countDown()
        }
        server.start()
        try {
            val baseUrl = URI.create("http://127.0.0.1:${server.address.port}")
            val syncer = newSyncer(
                resolveTargets = { listOf(baseUrl) },
                initialBackoff = Duration.ofSeconds(30),
                maxBackoff = Duration.ofSeconds(60),
            )
            syncer.start()
            try {
                firstAttempt.await(5, TimeUnit.SECONDS).assert().isTrue()
                syncer.isRunning.assert().isTrue()
            } finally {
                syncer.stop()
            }
            syncer.isRunning.assert().isFalse()
            Thread.sleep(100)
            attempts.get().assert().isEqualTo(1)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `syncer stops retrying on 4xx client rejection`() {
        val attempts = AtomicInteger(0)
        val firstAttempt = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            attempts.incrementAndGet()
            exchange.requestBody.readBytes()
            val body = """{"code":"wow.auth.forbidden"}""".toByteArray()
            exchange.sendResponseHeaders(403, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            firstAttempt.countDown()
        }
        server.start()
        try {
            val syncer = newSyncer(resolveTargets = { listOf(URI.create("http://127.0.0.1:${server.address.port}")) })
            syncer.start()
            try {
                firstAttempt.await(5, TimeUnit.SECONDS).assert().isTrue()
                Thread.sleep(150)
                attempts.get().assert().isEqualTo(1)
            } finally {
                syncer.stop()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `syncer retries empty target lookups and transient lookup exceptions until ready`() {
        val lookups = AtomicInteger(0)
        val synced = CountDownLatch(1)
        val server = startOkServer { synced.countDown() }
        try {
            val uri = URI.create("http://127.0.0.1:${server.address.port}")
            val syncer = newSyncer(
                resolveTargets = {
                    when (lookups.incrementAndGet()) {
                        1 -> emptyList()
                        2 -> throw IllegalArgumentException("transient dns hiccup")
                        else -> listOf(uri)
                    }
                },
            )
            syncer.start()
            try {
                synced.await(5, TimeUnit.SECONDS).assert().isTrue()
                lookups.get().assert().isEqualTo(3)
            } finally {
                syncer.stop()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `syncer stays quiet without ops contract or configured service, and discovers when topology service is set`() {
        val synced = CountDownLatch(1)
        val lookedUpNames = CopyOnWriteArrayList<String>()
        val server = startOkServer { synced.countDown() }
        try {
            val srv = SrvLookup { name ->
                lookedUpNames += name
                if (name == "_internal._tcp.ops-service-cluster.shop.svc") {
                    listOf(SrvRecord(0, 10, server.address.port, "127.0.0.1."))
                } else {
                    emptyList()
                }
            }
            val beans = StaticListableBeanFactory().apply {
                addBean("dns", DnsPeerDiscovery(lookup = srv, namespaceFile = Path.of("/nonexistent/namespace")))
            }
            val endpoints = NodePeers().wowEndpointResolver(
                WowProperties(),
                ContractDirectory(sampleManifest(), emptyList()),
                beans.getBeanProvider(PeerDiscovery::class.java),
                MockEnvironment().withProperty("wow.peer.dns.namespace", "shop"),
                StaticApplicationContext(),
            )
            try {
                // Without an ops contract, NodePeers does not synthesize an ops target even when DNS discovery is on.
                runBlocking { endpoints.reaches("ops", Port.INTERNAL) }.assert().isFalse()
                val quietSyncer = nodeServiceSyncer(null, setOf("eshop-ordering"), 0, endpoints)
                quietSyncer.start()
                try {
                    lookedUpNames.assert().isEmpty()
                } finally {
                    quietSyncer.stop()
                }
                // Opting in via wow.ops.topology.service discovers the ops service for topology sync only.
                val syncer = nodeServiceSyncer(null, setOf("eshop-ordering"), 0, endpoints, service = "ops-service")
                syncer.start()
                try {
                    synced.await(5, TimeUnit.SECONDS).assert().isTrue()
                    lookedUpNames.assert().containsExactly("_internal._tcp.ops-service-cluster.shop.svc")
                } finally {
                    syncer.stop()
                }
            } finally {
                (endpoints as AutoCloseable).close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `wow ops topology service does not override an ops contract in endpoint resolver`() {
        val opsContract = ManifestFragment(
            source = "ops-api.jar",
            manifest = Manifest(
                service = ServiceInfo("ops-service"),
                contexts = listOf(ContextManifest("ops", aggregates = emptyList())),
            ),
        )
        val contracts = ContractDirectory(sampleManifest(), listOf(opsContract))
        val lookedUp = CopyOnWriteArrayList<String>()
        val srv = SrvLookup { name ->
            lookedUp += name
            listOf(SrvRecord(0, 10, 9098, "127.0.0.1."))
        }
        val beans = StaticListableBeanFactory().apply {
            addBean("dns", DnsPeerDiscovery(lookup = srv, namespaceFile = Path.of("/nonexistent/namespace")))
        }
        val props = WowProperties().apply { ops.topology.service = "custom-ops" }
        val endpoints = NodePeers().wowEndpointResolver(
            props,
            contracts,
            beans.getBeanProvider(PeerDiscovery::class.java),
            MockEnvironment().withProperty("wow.peer.dns.namespace", "shop"),
            StaticApplicationContext(),
        )
        try {
            runBlocking { endpoints.resolveAll("ops", Port.INTERNAL) }
            lookedUp.single().assert().isEqualTo("_internal._tcp.ops-service-cluster.shop.svc")
        } finally {
            (endpoints as AutoCloseable).close()
        }
    }

    @Test
    fun `wow ops topology service refuses enabled sync when static discovery has no seed for it`() {
        val staticProps = WowProperties().apply { peer.discovery = "static" }
        val endpoints = NodePeers().wowEndpointResolver(
            staticProps,
            ContractDirectory(sampleManifest(), emptyList()),
            StaticListableBeanFactory().getBeanProvider(PeerDiscovery::class.java),
            MockEnvironment(),
            StaticApplicationContext(),
        )
        try {
            assertThrows<WowConfigurationException> {
                nodeServiceSyncer(null, setOf("eshop-ordering"), 0, endpoints, "ops-service", WowProperties.Switch.TRUE)
            }.key.assert().isEqualTo("wow.ops.topology.url")
        } finally {
            (endpoints as AutoCloseable).close()
        }
    }

    @Test
    fun `wow ops topology service falls back to resolveAllService and marks service unreachable on error`() {
        val hits = AtomicInteger(0)
        val synced = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.requestBody.readBytes()
                if (hits.incrementAndGet() == 1) {
                    exchange.sendResponseHeaders(503, -1)
                    exchange.close()
                } else {
                    respondOk(exchange)
                    synced.countDown()
                }
            }
            start()
        }
        try {
            val endpoints = mockk<EndpointResolver>(relaxed = true) {
                coEvery { reaches("ops", Port.INTERNAL) } returns false
                coEvery { resolveAllService("custom-ops", Port.INTERNAL) } returns
                    listOf(URI.create("http://127.0.0.1:${server.address.port}"))
            }
            val syncer = nodeServiceSyncer(null, setOf("eshop-ordering"), 0, endpoints, service = "custom-ops")
            syncer.start()
            try {
                synced.await(5, TimeUnit.SECONDS).assert().isTrue()
                hits.get().assert().isEqualTo(2)
                verify(exactly = 1) { endpoints.unreachableService("custom-ops", Port.INTERNAL) }
            } finally {
                syncer.stop()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `syncer marks unreachable and fails over to refreshed targets on subsequent attempt`() {
        val unreachableCount = AtomicInteger(0)
        val round = AtomicInteger(0)
        val synced = CountDownLatch(1)
        val failingServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        failingServer.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            exchange.sendResponseHeaders(503, -1)
            exchange.close()
        }
        failingServer.start()
        val healthyServer = startOkServer { synced.countDown() }
        try {
            val failingUri = URI.create("http://127.0.0.1:${failingServer.address.port}")
            val healthyUri = URI.create("http://127.0.0.1:${healthyServer.address.port}")
            val syncer = newSyncer(
                automatic = true,
                resolveTargets = { if (round.incrementAndGet() == 1) listOf(failingUri) else listOf(healthyUri) },
                markUnreachable = { unreachableCount.incrementAndGet() },
            )
            syncer.start()
            try {
                synced.await(5, TimeUnit.SECONDS).assert().isTrue()
                unreachableCount.get().assert().isEqualTo(1)
                round.get().assert().isEqualTo(2)
            } finally {
                syncer.stop()
            }
        } finally {
            failingServer.stop(0)
            healthyServer.stop(0)
        }
    }

    @Test
    fun `syncer stops quietly in auto mode and warns in explicit mode when target resolution is misconfigured`() {
        listOf(true, false).forEach { automatic ->
            val lookups = AtomicInteger(0)
            val attempted = CountDownLatch(1)
            val syncer = newSyncer(
                automatic = automatic,
                resolveTargets = {
                    lookups.incrementAndGet()
                    attempted.countDown()
                    error("Peer ops-service (context ops) needs a namespace.")
                },
            )
            syncer.start()
            try {
                attempted.await(5, TimeUnit.SECONDS).assert().isTrue()
                Thread.sleep(150)
                lookups.get().assert().isEqualTo(1)
            } finally {
                syncer.stop()
            }
        }
    }

    @Test
    fun `node service wowTopologySyncer prefers explicit url over selfHosted and endpoint resolver`() {
        val explicitLatch = CountDownLatch(1)
        val selfHits = AtomicInteger(0)
        val resolvedHits = AtomicInteger(0)
        val explicitServer = startOkServer { explicitLatch.countDown() }
        val selfServer = startOkServer { selfHits.incrementAndGet() }
        val resolvedServer = startOkServer { resolvedHits.incrementAndGet() }
        try {
            val syncer = nodeServiceSyncer(
                explicitUrl = URI.create("http://127.0.0.1:${explicitServer.address.port}"),
                hostedContexts = setOf("ops"),
                selfPort = selfServer.address.port,
                endpoints = endpointResolverOf(resolvedServer.address.port),
            )
            syncer.start()
            try {
                explicitLatch.await(5, TimeUnit.SECONDS).assert().isTrue()
                selfHits.get().assert().isEqualTo(0)
                resolvedHits.get().assert().isEqualTo(0)
            } finally {
                syncer.stop()
            }
        } finally {
            explicitServer.stop(0)
            selfServer.stop(0)
            resolvedServer.stop(0)
        }
    }

    @Test
    fun `node service wowTopologySyncer prefers selfHosted over endpoint resolver when url is null`() {
        val selfLatch = CountDownLatch(1)
        val resolvedHits = AtomicInteger(0)
        val selfServer = startOkServer { selfLatch.countDown() }
        val resolvedServer = startOkServer { resolvedHits.incrementAndGet() }
        try {
            val syncer = nodeServiceSyncer(
                explicitUrl = null,
                hostedContexts = setOf("ops"),
                selfPort = selfServer.address.port,
                endpoints = endpointResolverOf(resolvedServer.address.port),
            )
            syncer.start()
            try {
                selfLatch.await(5, TimeUnit.SECONDS).assert().isTrue()
                resolvedHits.get().assert().isEqualTo(0)
            } finally {
                syncer.stop()
            }
        } finally {
            selfServer.stop(0)
            resolvedServer.stop(0)
        }
    }

    @Test
    fun `node service wowTopologySyncer falls back to endpoint resolver and marks unreachable on error`() {
        val resolvedHits = AtomicInteger(0)
        val resolvedLatch = CountDownLatch(1)
        val resolvedServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.requestBody.readBytes()
                if (resolvedHits.incrementAndGet() == 1) {
                    exchange.sendResponseHeaders(503, -1)
                    exchange.close()
                } else {
                    respondOk(exchange)
                    resolvedLatch.countDown()
                }
            }
            start()
        }
        try {
            val endpoints = endpointResolverOf(resolvedServer.address.port)
            val syncer = nodeServiceSyncer(
                explicitUrl = null,
                hostedContexts = setOf("eshop-ordering"),
                selfPort = 0,
                endpoints = endpoints,
            )
            syncer.start()
            try {
                resolvedLatch.await(5, TimeUnit.SECONDS).assert().isTrue()
                resolvedHits.get().assert().isEqualTo(2)
                verify(exactly = 1) { endpoints.unreachable("ops", Port.INTERNAL) }
            } finally {
                syncer.stop()
            }
        } finally {
            resolvedServer.stop(0)
        }
    }

    @Test
    fun `topology properties validate url scheme host durations and target requirements`() {
        val props = TopologyProperties()
        props.service.assert().isNull()
        props.isActive(selfHosted = false, discoverable = false).assert().isFalse()
        props.isActive(selfHosted = false, discoverable = true).assert().isTrue()
        props.isActive(selfHosted = true, discoverable = false).assert().isTrue()

        props.enabled = WowProperties.Switch.FALSE
        props.isActive(selfHosted = true, discoverable = true).assert().isFalse()

        props.enabled = WowProperties.Switch.TRUE
        props.isActive(selfHosted = false, discoverable = true).assert().isTrue()
        assertThrows<WowConfigurationException> {
            props.isActive(selfHosted = false, discoverable = false)
        }.key.assert().isEqualTo("wow.ops.topology.url")

        // Valid http / https URLs pass validation.
        TopologyProperties().apply { url = URI.create("http://ops-service:9098") }
            .isActive(selfHosted = false, discoverable = false).assert().isTrue()
        TopologyProperties().apply { url = URI.create("https://ops.internal:9098") }
            .isActive(selfHosted = false, discoverable = false).assert().isTrue()

        // Invalid URLs fail fast with key wow.ops.topology.url.
        listOf("ops-service:9098", "ftp://ops:9098", "http:///path").forEach { badUrl ->
            assertThrows<WowConfigurationException> {
                TopologyProperties().apply { url = URI.create(badUrl) }
                    .validate(selfHosted = false, discoverable = false)
            }.key.assert().isEqualTo("wow.ops.topology.url")
        }

        // Invalid context name fails fast.
        assertThrows<WowConfigurationException> {
            TopologyProperties().apply { context = "Ops" }
                .isActive(selfHosted = false, discoverable = false)
        }.key.assert().isEqualTo("wow.ops.topology.context")

        // Invalid durations fail fast.
        listOf(Duration.ZERO, Duration.ofSeconds(-1)).forEach { invalid ->
            assertThrows<WowConfigurationException> {
                TopologyProperties().apply { timeout = invalid }
                    .validate(selfHosted = false, discoverable = false)
            }.key.assert().isEqualTo("wow.ops.topology.timeout")
            assertThrows<WowConfigurationException> {
                TopologyProperties().apply { initialBackoff = invalid }
                    .validate(selfHosted = false, discoverable = false)
            }.key.assert().isEqualTo("wow.ops.topology.initial-backoff")
        }
        assertThrows<WowConfigurationException> {
            TopologyProperties().apply {
                initialBackoff = Duration.ofSeconds(10)
                maxBackoff = Duration.ofSeconds(5)
            }.validate(selfHosted = false, discoverable = false)
        }.key.assert().isEqualTo("wow.ops.topology.max-backoff")
    }

    @Test
    fun `refusal of an invalid wow ops topology url does not expose the configured url or its credentials`() {
        listOf(
            "user:secret@ops-service:9098",
            "HTTPS://user:secret@ops-service:9098",
            "ftp://ops-service:9098?token=secret",
        ).forEach { badUrl ->
            val properties = WowProperties.of(
                MockEnvironment().apply { setProperty("wow.ops.topology.url", badUrl) },
            ).ops.topology
            val refusal = assertThrows<WowConfigurationException> {
                properties.validate(selfHosted = false, discoverable = false)
            }
            refusal.key.assert().isEqualTo("wow.ops.topology.url")
            refusal.value.assert().isNull()
            refusal.reason.assert().contains("it is not shown, as a URL may hold a credential.")
            val shown = refusal.reason + refusal.value.toString() + refusal.fix
            shown.assert().describedAs("The refusal of wow.ops.topology.url ($badUrl)")
                .doesNotContain("secret", "user:", "token=")
        }
    }
}

@OptIn(InternalWowApi::class)
private fun newSyncer(
    manifest: Manifest = sampleManifest(),
    enabled: Boolean = true,
    automatic: Boolean = false,
    resolveTargets: suspend () -> List<URI>,
    markUnreachable: () -> Unit = {},
    initialBackoff: Duration = Duration.ofMillis(30),
    maxBackoff: Duration = Duration.ofMillis(60),
    clock: Clock = Clock.systemUTC(),
): TopologySyncer = TopologySyncer(
    service = "eshop-ordering-service",
    manifest = manifest,
    enabled = enabled,
    automatic = automatic,
    resolveTargets = resolveTargets,
    markUnreachable = markUnreachable,
    opsContext = "ops",
    httpClient = HttpClient.newHttpClient(),
    timeout = Duration.ofSeconds(2),
    initialBackoff = initialBackoff,
    maxBackoff = maxBackoff,
    clock = clock,
)

private fun startOkServer(onRequest: () -> Unit): HttpServer =
    HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            respondOk(exchange)
            onRequest()
        }
        start()
    }

private fun respondOk(exchange: com.sun.net.httpserver.HttpExchange) {
    val ok = """{"status":"COMMITTED"}""".toByteArray()
    exchange.sendResponseHeaders(200, ok.size.toLong())
    exchange.responseBody.use { it.write(ok) }
}

private class CapturedRequest(val path: String, val service: String, val call: CallWire, val body: String)

@OptIn(InternalWowApi::class)
private fun captureRequest(exchange: com.sun.net.httpserver.HttpExchange, body: ByteArray): CapturedRequest {
    val callJson = CallHeader.decode(exchange.requestHeaders.getFirst(WowHeaders.CALL))
    return CapturedRequest(
        path = exchange.requestURI.path,
        service = exchange.requestHeaders.getFirst(WowHeaders.SERVICE),
        call = WowJson.mapper.readValue(callJson, CallWire::class.java),
        body = String(body),
    )
}

@OptIn(InternalWowApi::class)
private fun assertCapturedOrderingSync(captured: CapturedRequest) {
    captured.path.assert().isEqualTo("/ops/topology/eshop-ordering/sync-topology")
    captured.service.assert().isEqualTo("eshop-ordering-service")
    captured.call.tenantId.assert().isEqualTo(Caller.PLATFORM_TENANT)
    captured.call.operator?.id.assert().isEqualTo("service:eshop-ordering-service")
    WowJson.mapper.readTree(captured.body)["context"]["name"].asString().assert().isEqualTo("eshop-ordering")
}

private fun endpointResolverOf(port: Int): EndpointResolver = mockk(relaxed = true) {
    coEvery { reaches("ops", Port.INTERNAL) } returns true
    coEvery { resolveAll("ops", Port.INTERNAL) } returns listOf(URI.create("http://127.0.0.1:$port"))
}

@OptIn(InternalWowApi::class)
private fun nodeServiceSyncer(
    explicitUrl: URI?,
    hostedContexts: Set<String>,
    selfPort: Int,
    endpoints: EndpointResolver,
    service: String? = null,
    enabled: WowProperties.Switch = WowProperties.Switch.AUTO,
): TopologySyncer {
    val props = WowProperties().apply {
        ops.topology.enabled = enabled
        ops.topology.url = explicitUrl
        ops.topology.service = service
        ops.topology.initialBackoff = Duration.ofMillis(20)
        ops.topology.maxBackoff = Duration.ofMillis(40)
    }
    val node = mockk<ServiceNode> {
        every { this@mockk.hostedContexts } returns hostedContexts
        every { address } returns "127.0.0.1:$selfPort"
    }
    return NodeService().wowTopologySyncer(
        props,
        NodeIdentity("eshop-ordering-service", "node-1", "127.0.0.1:$selfPort", "127.0.0.1", "127.0.0.1"),
        node,
        sampleManifest(),
        endpoints,
        HttpClient.newHttpClient(),
        Clock.systemUTC(),
        GlobalIdGenerator.UUID_V7,
    )
}

@OptIn(InternalWowApi::class)
private fun sampleManifest(): Manifest = Manifest(
    service = ServiceInfo("eshop-ordering-service", "1.2.3"),
    contexts = listOf(
        ContextManifest(
            name = "eshop-ordering",
            description = "Ordering",
            aggregates = listOf(sampleAggregate()),
            subscriptions = listOf(sampleSubscription()),
            published = listOf(PublishedManifest("order", "wow.eshop-ordering.order.state")),
        ),
    ),
    defs = mapOf("OrderState" to mapOf("type" to "object")),
)

@OptIn(InternalWowApi::class)
private fun sampleAggregate(): AggregateManifest = AggregateManifest(
    name = "order",
    description = "Order aggregate",
    state = StateManifest("#/\$defs/OrderState"),
    commands = listOf(
        CommandManifest(
            name = "SubmitOrder",
            schema = "#/\$defs/SubmitOrder",
            creation = Creation.REQUIRED,
            produces = listOf("OrderSubmitted"),
            routes = listOf(RouteManifest("POST", "/eshop-ordering/order/submit-order")),
            transformsTo = listOf("eshop-ordering.order.Cancel"),
            description = "Submit a new order",
        ),
    ),
    events = listOf(
        EventManifest(
            name = "OrderSubmitted",
            revision = 1,
            schema = "#/\$defs/OrderSubmitted",
            description = "Order was submitted",
        ),
    ),
    queries = listOf(QueryManifest(model = "snapshot")),
    schedules = listOf("eshop-ordering.order.ExpireOrder"),
)

@OptIn(InternalWowApi::class)
private fun sampleSubscription(): SubscriptionManifest = SubscriptionManifest(
    name = "OrderProcessSaga.onOrderSubmitted",
    kind = SubscriptionKind.SAGA,
    source = SubscriptionSource(
        context = "eshop-ordering",
        aggregates = listOf("order"),
        events = listOf("OrderSubmitted"),
    ),
    function = FunctionManifest(
        kind = FunctionKind.SAGA,
        context = "eshop-ordering",
        processor = "OrderProcessSaga",
        name = "onOrderSubmitted",
    ),
    derives = listOf("eshop-inventory.stock.ReserveStock"),
    calls = listOf("eshop-payment.payment.Authorize"),
    schedules = listOf("eshop-ordering.order.RemindPayment"),
    rejected = listOf("eshop-inventory.stock.ReserveStock"),
    committed = listOf("eshop-inventory.stock.ReserveStock"),
    job = JobManifest(name = "order-sweep", cron = "0 */5 * * * *"),
)
