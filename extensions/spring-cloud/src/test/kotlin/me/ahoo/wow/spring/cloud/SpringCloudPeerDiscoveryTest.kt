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

package me.ahoo.wow.spring.cloud

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.HttpCommandCaller
import me.ahoo.wow.client.Port
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.springframework.cloud.client.DefaultServiceInstance
import org.springframework.cloud.client.ServiceInstance
import org.springframework.cloud.client.discovery.ReactiveDiscoveryClient
import reactor.core.publisher.Flux
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Peer discovery through a Spring Cloud registry (decision D396): an instance's internal port from its metadata, the
 * instances that are passed over, and the cache, kept as the `dns` discovery keeps its records (decision D325 ②).
 */
class SpringCloudPeerDiscoveryTest {
    private val registry = Registry()
    private val clock = TestTimeSource()
    private val targets = SpringCloudPeerTargets(registry, clock)

    @Test
    fun `a service's targets should be the internal ports its instances name`(): Unit = runBlocking {
        registry.instances = listOf(
            node("bank-1", "10.0.0.5:9090"),
            node("bank-2", "10.0.0.6:9090"),
        )
        targets.targetsOf("bank-service", "bank").assert().containsExactly(
            URI.create("http://10.0.0.5:9090"),
            URI.create("http://10.0.0.6:9090"),
        )
        registry.asked.assert().containsExactly("bank-service")
    }

    @Test
    fun `an instance that names no port, or another service or none, should be passed over`(): Unit = runBlocking {
        registry.instances = listOf(
            node("bank-1", "10.0.0.5:9090"),
            instance("bank-2", mapOf(WowInstanceMetadata.SERVICE to "bank-service")),
            instance("bank-3", WowInstanceMetadata.of("teller-service", "10.0.0.7:9090")),
            instance("bank-4", mapOf(WowInstanceMetadata.INTERNAL_PORT to "9090")),
            instance(
                "bank-bad",
                mapOf(
                    WowInstanceMetadata.SERVICE to "bank-service",
                    WowInstanceMetadata.INTERNAL_HOST to "bad host",
                    WowInstanceMetadata.INTERNAL_PORT to "9090",
                ),
            ),
            node("bank-5", "10.0.0.8:9090"),
        )
        targets.targetsOf("bank-service", "bank").assert().containsExactly(
            URI.create("http://10.0.0.5:9090"),
            URI.create("http://10.0.0.8:9090"),
        )
        // The service is compared as written: a registry that upper-cases names (Eureka) still finds its instances.
        targets.targetsOf("BANK-SERVICE", "bank").assert().isEmpty()
    }

    @Test
    fun `an empty-registry warning should bracket a dotted peer context key`(): Unit = runBlocking {
        val logger = LoggerFactory.getLogger(SpringCloudPeerTargets::class.java) as Logger
        val warnings = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(warnings)
        try {
            registry.instances = emptyList()
            targets.targetsOf("billing-service", "acme.billing").assert().isEmpty()
            warnings.list.map { it.level to it.formattedMessage }.assert().containsExactly(
                Level.WARN to
                    "The service registry has no instance of billing-service, peer acme.billing: register its nodes " +
                    "there, or set wow.peers.[acme.billing].url.",
            )
        } finally {
            logger.detachAppender(warnings)
        }
    }

    @Test
    fun `the targets should be cached, read again after the refresh, and kept when a read finds none or fails`(): Unit =
        runBlocking {
            registry.instances = listOf(node("bank-1", "10.0.0.5:9090"))
            val first = targets.targetsOf("bank-service", "bank")
            targets.targetsOf("bank-service", "bank").assert().isEqualTo(first)
            registry.reads.get().assert().isEqualTo(1)

            clock += SpringCloudPeerTargets.REFRESH
            registry.instances = listOf(node("bank-2", "10.0.0.6:9090"))
            val moved = targets.targetsOf("bank-service", "bank")
            moved.assert().containsExactly(URI.create("http://10.0.0.6:9090"))
            registry.reads.get().assert().isEqualTo(2)

            clock += SpringCloudPeerTargets.REFRESH
            registry.instances = emptyList()
            targets.targetsOf("bank-service", "bank").assert().isEqualTo(moved)

            clock += SpringCloudPeerTargets.REFRESH
            registry.failure = IllegalStateException("the registry is down")
            targets.targetsOf("bank-service", "bank").assert().isEqualTo(moved)
            registry.reads.get().assert().isEqualTo(4)
        }

    @Test
    fun `every target failing should read again at once, at most once per refresh`(): Unit = runBlocking {
        registry.instances = listOf(node("bank-1", "10.0.0.5:9090"))
        targets.targetsOf("bank-service", "bank")
        targets.unreachable("bank-service", "bank")
        targets.targetsOf("bank-service", "bank")
        registry.reads.get().assert().isEqualTo(2)
        targets.unreachable("bank-service", "bank")
        targets.targetsOf("bank-service", "bank")
        registry.reads.get().assert().isEqualTo(2)
        clock += SpringCloudPeerTargets.REFRESH
        targets.unreachable("bank-service", "bank")
        targets.targetsOf("bank-service", "bank")
        registry.reads.get().assert().isEqualTo(3)
        // A service never asked for has nothing to read again.
        targets.unreachable("teller-service", "teller")
    }

    @Test
    fun `a read that does not answer should time out and keep the last targets`() = runTest {
        registry.instances = listOf(node("bank-1", "10.0.0.5:9090"))
        val found = targets.targetsOf("bank-service", "bank")
        clock += SpringCloudPeerTargets.REFRESH
        registry.answers = false
        targets.targetsOf("bank-service", "bank").assert().isEqualTo(found)
        testScheduler.currentTime.assert().isEqualTo(SpringCloudPeerTargets.READ_TIMEOUT.inWholeMilliseconds)
    }

    @Test
    fun `a caller cancelled while the registry reads should stay cancelled`() = runTest {
        registry.answers = false
        val read = async { targets.targetsOf("bank-service", "bank") }
        yield()
        read.cancel()
        assertThrows<CancellationException> { read.await() }
    }

    @Test
    fun `a CancellationException from the registry should propagate instead of keeping cached targets (#9314)`(): Unit =
        runBlocking {
            registry.instances = listOf(node("bank-1", "10.0.0.5:9090"))
            targets.targetsOf("bank-service", "bank")
            clock += SpringCloudPeerTargets.REFRESH
            registry.failure = CancellationException("cancelled")
            assertThrows<CancellationException> { targets.targetsOf("bank-service", "bank") }
        }

    @Test
    fun `checked exceptions from the registry should keep last targets and back off for refresh (#9314)`(): Unit =
        runBlocking {
            registry.instances = listOf(node("bank-1", "10.0.0.5:9090"))
            val cached = targets.targetsOf("bank-service", "bank")
            cached.assert().containsExactly(URI.create("http://10.0.0.5:9090"))
            registry.reads.get().assert().isEqualTo(1)

            for (checked in listOf(
                ConnectException("Connection refused"),
                IOException("Socket closed"),
                TimeoutException("Registry timed out"),
            )) {
                clock += SpringCloudPeerTargets.REFRESH
                val readsBefore = registry.reads.get()
                registry.failure = checked
                targets.targetsOf("bank-service", "bank").assert()
                    .describedAs("checked failure ${checked.javaClass.simpleName}")
                    .isEqualTo(cached)
                // peer.read advanced, so an immediate follow-up call does not hammer the failing registry.
                targets.targetsOf("bank-service", "bank").assert().isEqualTo(cached)
                registry.reads.get().assert().isEqualTo(readsBefore + 1)
            }
        }

    @Test
    fun `HttpCommandCaller should fail with peer unavailable when the registry signals ConnectException (#9314)`() {
        registry.failure = ConnectException("Registry unreachable")
        val endpoints = object : EndpointResolver {
            override suspend fun resolve(context: String, port: Port): URI? = resolveAll(context, port).firstOrNull()
            override suspend fun resolveAll(context: String, port: Port): List<URI> =
                if (context == "bank" && port == Port.INTERNAL) {
                    targets.targetsOf("bank-service", context)
                } else {
                    emptyList()
                }

            override suspend fun reaches(context: String, port: Port): Boolean = context == "bank"
        }
        val account = AggregateType("bank", "account")
        val contract = Manifest(
            contexts = listOf(
                ContextManifest(
                    "bank",
                    aggregates = listOf(
                        AggregateManifest(
                            "account",
                            state = StateManifest(Manifest.schemaRef("bank.AccountState")),
                            commands = listOf(
                                CommandManifest(
                                    "Open",
                                    schema = Manifest.schemaRef("bank.Open"),
                                    creation = Creation.ALLOWED,
                                    routes = CommandRoutes.of("bank", "account", "Open", Creation.ALLOWED),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val caller = HttpCommandCaller(
            endpoints,
            "teller-app",
            HttpCommandCaller.client(),
            1.seconds,
            contracts = listOf(contract),
        )
        val command = Command(
            "c-1",
            "r-1",
            account.ref("t", "a-1"),
            emptyMap<String, Any>(),
            causation = Causation("root", "root"),
        )
        val thrown = assertThrows<WowProblemException> {
            runBlocking { caller.call(OutgoingCall("bank.account.Open", command)) }
        }
        thrown.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
    }

    @Test
    fun `the discovery should open on the application's reactive client, and refuse the start without one`() {
        val discovery = SpringCloudPeerDiscovery { registry }
        discovery.type.assert().isEqualTo("spring-cloud")
        discovery.options.assert().isEmpty()
        discovery.isOpened.assert().isFalse()
        discovery.open(PeerDiscoveryConfig.of(SpringCloudPeerDiscovery.TYPE)).assert()
            .isInstanceOf(SpringCloudPeerTargets::class.java)
        discovery.isOpened.assert().isTrue()

        val refused = assertThrows<WowConfigurationException> {
            SpringCloudPeerDiscovery { null }.open(PeerDiscoveryConfig.of(SpringCloudPeerDiscovery.TYPE))
        }
        refused.key.assert().isEqualTo("wow.peer.discovery")
        refused.value.assert().isEqualTo("spring-cloud")
        refused.fix.assert().contains("spring.cloud.discovery.reactive.enabled")
    }

    @Test
    fun `targetOf resolves a specific node directly by wow-node metadata`(): Unit = runBlocking {
        registry.instances = listOf(
            instance("inst-1", WowInstanceMetadata.of("bank-service", "10.0.0.5:9090", "bank-1")),
            instance("inst-2", WowInstanceMetadata.of("bank-service", "10.0.0.6:9090", "bank-2")),
            instance("inst-3", WowInstanceMetadata.of("bank-service", "10.0.0.7:9090")),
        )
        targets.targetOf("bank-service", "bank-2").assert().isEqualTo(URI.create("http://10.0.0.6:9090"))
        targets.targetOf("bank-service", "bank-1").assert().isEqualTo(URI.create("http://10.0.0.5:9090"))
        targets.targetOf("bank-service", "missing").assert().isNull()
        // All three calls share the cached registry read.
        registry.reads.get().assert().isEqualTo(1)
    }

    @Test
    fun `first registry failure warns, retries sooner without targets, and warns again after recovery (#9833)`(): Unit =
        runBlocking {
            val logger = LoggerFactory.getLogger(SpringCloudPeerTargets::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                registry.failure = ConnectException("Registry unreachable")
                targets.targetsOf("bank-service", "bank").assert().isEmpty()
                registry.reads.get().assert().isEqualTo(1)

                // A peer with no targets retries after FAILURE_RETRY (5s) rather than waiting the full REFRESH (30s).
                clock += SpringCloudPeerTargets.FAILURE_RETRY
                targets.targetsOf("bank-service", "bank").assert().isEmpty()
                registry.reads.get().assert().isEqualTo(2)

                // Only the first failure of the outage logs at WARN; consecutive failures stay at DEBUG.
                val firstOutageWarns = appender.list.filter { it.level == Level.WARN }
                firstOutageWarns.size.assert().isEqualTo(1)
                firstOutageWarns.single().formattedMessage.assert().contains("bank-service", "a test registry")

                // Recovery clears the failure-warning latch so a later outage warns once again.
                clock += SpringCloudPeerTargets.FAILURE_RETRY
                registry.failure = null
                registry.instances = listOf(node("bank-1", "10.0.0.5:9090"))
                targets.targetsOf("bank-service", "bank").assert().containsExactly(URI.create("http://10.0.0.5:9090"))

                clock += SpringCloudPeerTargets.REFRESH
                registry.failure = IOException("Registry down again")
                targets.targetsOf("bank-service", "bank").assert().containsExactly(URI.create("http://10.0.0.5:9090"))
                appender.list.count { it.level == Level.WARN }.assert().isEqualTo(2)
            } finally {
                logger.detachAppender(appender)
            }
        }

    @Test
    fun `registry read failures and timeouts should emit NodeStepFailed PEER_DISCOVERY via config observer`() = runTest {
        val seen = mutableListOf<NodeStepFailed>()
        val recording = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is NodeStepFailed) seen += event
            }
        }
        val opened = SpringCloudPeerDiscovery { registry }
            .open(PeerDiscoveryConfig.of(SpringCloudPeerDiscovery.TYPE, observer = recording))

        registry.failure = IOException("secret-registry-host:8848 refused")
        opened.targetsOf("bank-service", "bank").assert().isEmpty()
        seen.assert().containsExactly(
            NodeStepFailed(NodeStepFailed.Step.PEER_DISCOVERY, "bank-service", IOException::class.java.name),
        )
        seen.single().toString().assert().doesNotContain("secret-registry-host")

        val timedTargets = SpringCloudPeerTargets(registry, clock, recording)
        registry.failure = null
        registry.answers = false
        timedTargets.targetsOf("billing-service", "billing").assert().isEmpty()
        seen.last().assert().isEqualTo(
            NodeStepFailed(NodeStepFailed.Step.PEER_DISCOVERY, "billing-service", TimeoutException::class.java.name),
        )
    }

    @Test
    fun `a fatal error wrapped in an exception from the registry should propagate instead of being swallowed`(): Unit =
        runBlocking {
            registry.failure = IllegalStateException("wrapped", OutOfMemoryError("heap"))
            assertThrows<OutOfMemoryError> { targets.targetsOf("bank-service", "bank") }
        }

    private fun node(id: String, address: String) = instance(id, WowInstanceMetadata.of("bank-service", address, id))

    private fun instance(id: String, metadata: Map<String, String>): ServiceInstance =
        DefaultServiceInstance(id, "bank-service", "10.0.1.1", 8080, false, metadata)

    /** A registry of [instances], which fails with [failure] when set and does not answer unless it [answers]. */
    private class Registry : ReactiveDiscoveryClient {
        @Volatile
        var instances: List<ServiceInstance> = emptyList()

        @Volatile
        var failure: Throwable? = null

        @Volatile
        var answers: Boolean = true

        val reads = AtomicInteger()
        val asked: MutableList<String> = mutableListOf()

        override fun description(): String = "a test registry"

        override fun getInstances(serviceId: String): Flux<ServiceInstance> {
            reads.incrementAndGet()
            asked += serviceId
            failure?.let { return Flux.error(it) }
            if (!answers) return Flux.never()
            return Flux.fromIterable(instances)
        }

        override fun getServices(): Flux<String> = Flux.just("bank-service")
    }
}
