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

package me.ahoo.wow.spring.boot.http

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.Port
import me.ahoo.wow.http.internal.InternalHttp
import me.ahoo.wow.http.internal.InternalPort
import me.ahoo.wow.http.internal.InternalPortSettings
import me.ahoo.wow.http.internal.internalRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ClusterMembers
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.node.NodeIdentity
import me.ahoo.wow.spring.boot.transport.ProviderSettingsSource
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.mock.env.MockEnvironment
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

/**
 * Spring Boot wiring of reader-side wait-origin resolution (#7856): `wow.peer.services`, contract-mapped `wow.peers`,
 * custom `PeerDiscovery` (`targetOf` and `targetsOf`), and `NodeInternalPort.wowOriginResolver`.
 */
class OriginResolutionWiringTest {
    @Test
    fun `PeerEndpoints resolves service seeds from wow peer services, contract-mapped wow peers, and discovery`(): Unit =
        runBlocking {
            val unreachableCalls = AtomicInteger()
            val discovery = object : PeerDiscovery {
                override val type: String = "fake"
                override fun open(config: PeerDiscoveryConfig): PeerTargets = object : PeerTargets {
                    override suspend fun targetsOf(service: String, context: String): List<URI> =
                        if (service == "discovered-service") listOf(URI.create("http://10.0.5.1:9095")) else emptyList()

                    override suspend fun targetOf(service: String, node: String): URI? = when (service) {
                        "discovered-service" -> URI.create("http://10.0.5.1:9095").takeIf { node == "d-1" }
                        "basket-service" -> URI.create("http://10.0.5.2:9092")
                        "ordering-service" -> URI.create("http://10.0.5.3:9093")
                        else -> null
                    }

                    override fun unreachable(service: String, context: String) {
                        unreachableCalls.incrementAndGet()
                    }
                }
            }
            val properties = WowProperties().apply {
                peer.discovery = "fake"
                peer.services["basket-service"] = URI.create("http://127.0.0.1:9092")
                peers["ordering"] = PeerTargetProperties().apply { url = URI.create("http://127.0.0.1:9093") }
            }
            val endpoints = PeerEndpoints.of(
                properties,
                PeerDiscoveries.load(javaClass.classLoader, listOf(discovery)),
                ProviderSettingsSource(MockEnvironment()),
                emptySet(),
                { context -> if (context == "ordering") "ordering-service" else null },
            )
            // Explicit wow.peer.services.<service>
            endpoints.targetsOfService("basket-service").assert().containsExactly(URI.create("http://127.0.0.1:9092"))
            // Reverse-mapped from wow.peers.<context>.url via contract
            endpoints.targetsOfService("ordering-service").assert().containsExactly(URI.create("http://127.0.0.1:9093"))
            // Explicit wow.peer.services and contract-mapped wow.peers win over discovery on targetOf too (#7856).
            endpoints.targetOf("basket-service", "b-1").assert().isNull()
            endpoints.targetOf("ordering-service", "o-1").assert().isNull()
            // Discovery fallback for both seed list and direct node lookup
            endpoints.targetsOfService("discovered-service").assert()
                .containsExactly(URI.create("http://10.0.5.1:9095"))
            endpoints.targetOf("discovered-service", "d-1").assert().isEqualTo(URI.create("http://10.0.5.1:9095"))
            endpoints.targetOf("discovered-service", "missing").assert().isNull()

            // serviceUnreachable forwards only for discovered services, not static entries
            endpoints.serviceUnreachable("basket-service")
            unreachableCalls.get().assert().isEqualTo(0)
            endpoints.serviceUnreachable("discovered-service")
            unreachableCalls.get().assert().isEqualTo(1)

            // EndpointResolver.resolveService / resolveAllService / unreachableService delegate on INTERNAL port only
            endpoints.resolveService("basket-service", Port.INTERNAL).assert()
                .isEqualTo(URI.create("http://127.0.0.1:9092"))
            endpoints.resolveService("discovered-service", Port.INTERNAL).assert()
                .isEqualTo(URI.create("http://10.0.5.1:9095"))
            endpoints.resolveService("discovered-service", Port.PUBLIC).assert().isNull()
            endpoints.resolveAllService("discovered-service", Port.PUBLIC).assert().isEmpty()
            endpoints.unreachableService("discovered-service", Port.PUBLIC)
            unreachableCalls.get().assert().isEqualTo(1)
            endpoints.unreachableService("discovered-service", Port.INTERNAL)
            unreachableCalls.get().assert().isEqualTo(2)
        }

    private fun originResolver(
        properties: WowProperties,
        endpoints: EndpointResolver,
    ) = DefaultListableBeanFactory().let { factory ->
        factory.registerSingleton("endpoints", endpoints)
        NodeInternalPort().wowOriginResolver(
            InternalHttp.client(),
            properties,
            NodeIdentity("payment-service", "payment-1", "127.0.0.1:9095", "127.0.0.1", "127.0.0.1"),
            factory.getBeanProvider(EndpointResolver::class.java),
            factory.getBeanProvider(ContractDirectory::class.java),
            factory.getBeanProvider(ServiceNode::class.java),
        )
    }

    @Test
    fun `wowOriginResolver resolves peer node over internal members route via wow peer services`(): Unit =
        runBlocking {
            val refusing = ClusterChannelHandler { ForwardReply.refused(Refusal.NOT_OWNER) }
            val basketServer = InternalPort.of(
                InternalPortSettings(port = 0, bindHost = "127.0.0.1"),
                internalRoutes(
                    refusing,
                    { },
                    service = "basket-service",
                    members = {
                        ClusterMembers(
                            service = "basket-service",
                            members = listOf(ClusterMembers.NodeEndpoint("basket-1", "10.0.0.12:9092")),
                        )
                    },
                ),
            )
            basketServer.start()
            try {
                val basketAddress = "127.0.0.1:${basketServer.boundPort}"
                val properties = WowProperties().apply {
                    peer.discovery = "static"
                    peer.services["basket-service"] = URI.create("http://$basketAddress")
                }
                val endpoints = PeerEndpoints.of(
                    properties,
                    PeerDiscoveries.load(javaClass.classLoader),
                    ProviderSettingsSource(MockEnvironment()),
                    emptySet(),
                    { null },
                )
                val resolver = originResolver(properties, endpoints)
                resolver.resolve(Origin("basket-service", "basket-1")).assert().isEqualTo("10.0.0.12:9092")
                resolver.resolve(Origin("basket-service", "unknown")).assert().isNull()

                val customEndpoints = EndpointResolver.of(
                    emptyMap(),
                    mapOf("ctx" to URI.create("http://$basketAddress")),
                )
                originResolver(properties, customEndpoints)
                    .resolve(Origin("basket-service", "basket-1")).assert().isEqualTo("10.0.0.12:9092")
                endpoints.resolve("missing", Port.INTERNAL).assert().isNull()
                WowHeaders.SERVICE.assert().isEqualTo("Wow-Service")
            } finally {
                basketServer.stop()
            }
        }

    @Test
    fun `PeerEndpoints refuses invalid wow peer services URLs naming the key without echoing the URL`() {
        listOf(
            "basket.service" to "https://user:secret@10.0.0.5:9090/extra",
            "basket-service" to "http://user:secret@10.0.0.5:9090",
            "basket-service" to "http://user@bad_host:9090",
            "basket-service" to "http://10.0.0.5:9090/extra",
            "basket-service" to "http://10.0.0.5:9090?q=1",
            "basket-service" to "http://10.0.0.5:9090#frag",
            "basket-service" to "http:///no-host",
            "basket-service" to "http://10.0.0.5:70000",
            "basket-service" to "http://bad_host:9090",
        ).forEach { (service, badUrl) ->
            val properties = WowProperties().apply {
                peer.discovery = "static"
                peer.services[service] = URI.create(badUrl)
            }
            val failure = org.junit.jupiter.api.assertThrows<me.ahoo.wow.spi.config.WowConfigurationException> {
                PeerEndpoints.of(
                    properties,
                    PeerDiscoveries.load(javaClass.classLoader),
                    ProviderSettingsSource(MockEnvironment()),
                    emptySet(),
                    { null },
                )
            }
            val expectedKey = if ('.' in service) "wow.peer.services.[$service]" else "wow.peer.services.$service"
            failure.key.assert().isEqualTo(expectedKey)
            failure.message.assert().doesNotContain("secret")
        }
    }

    @Test
    fun `PeerEndpoints static mode returns empty discovery targets and handles serviceUnreachable cleanly`(): Unit =
        runBlocking {
            val properties = WowProperties().apply {
                peer.discovery = "static"
                peer.services["basket-service"] = URI.create("http://basket.internal/")
            }
            val staticEndpoints = PeerEndpoints.of(
                properties,
                PeerDiscoveries.load(javaClass.classLoader),
                ProviderSettingsSource(MockEnvironment()),
                emptySet(),
                { null },
            )
            staticEndpoints.targetOf("basket-service", "b-1").assert().isNull()
            staticEndpoints.targetsOfService("unknown-service").assert().isEmpty()
            staticEndpoints.serviceUnreachable("unknown-service")
            staticEndpoints.reaches("unknown-context", Port.INTERNAL).assert().isFalse()
        }

    @Test
    fun `wowOriginResolver falls back to configured services and peer contracts when endpoints are custom or absent`(): Unit =
        runBlocking {
            val refusing = ClusterChannelHandler { ForwardReply.refused(Refusal.NOT_OWNER) }
            val basketServer = InternalPort.of(
                InternalPortSettings(port = 0, bindHost = "127.0.0.1"),
                internalRoutes(
                    refusing,
                    { },
                    service = "basket-service",
                    members = {
                        ClusterMembers(
                            service = "basket-service",
                            members = listOf(ClusterMembers.NodeEndpoint("basket-1", "10.0.0.12:9092")),
                        )
                    },
                ),
            )
            basketServer.start()
            try {
                val basketUri = URI.create("http://127.0.0.1:${basketServer.boundPort}")
                val emptyFactory = DefaultListableBeanFactory()
                val nullProps = WowProperties().apply { peer.services["basket-service"] = basketUri }
                val identity = NodeIdentity("payment-service", "payment-1", "127.0.0.1:9095", "127.0.0.1", "127.0.0.1")
                val nullResolver = NodeInternalPort().wowOriginResolver(
                    InternalHttp.client(),
                    nullProps,
                    identity,
                    emptyFactory.getBeanProvider(EndpointResolver::class.java),
                    emptyFactory.getBeanProvider(ContractDirectory::class.java),
                    emptyFactory.getBeanProvider(ServiceNode::class.java),
                )
                nullResolver.resolve(Origin("basket-service", "basket-1")).assert().isEqualTo("10.0.0.12:9092")
                nullResolver.resolve(Origin("payment-service", "payment-1")).assert().isNull()

                val contractFactory = DefaultListableBeanFactory().apply {
                    registerSingleton("endpoints", EndpointResolver.of(emptyMap(), mapOf("basket" to basketUri)))
                    val peerManifest = Manifest(
                        service = ServiceInfo(name = "basket-service"),
                        contexts = listOf(ContextManifest(name = "basket")),
                    )
                    registerSingleton(
                        "contracts",
                        ContractDirectory(Manifest(), listOf(ManifestFragment("test", peerManifest))),
                    )
                }
                val contractResolver = NodeInternalPort().wowOriginResolver(
                    InternalHttp.client(),
                    WowProperties(),
                    identity,
                    contractFactory.getBeanProvider(EndpointResolver::class.java),
                    contractFactory.getBeanProvider(ContractDirectory::class.java),
                    contractFactory.getBeanProvider(ServiceNode::class.java),
                )
                contractResolver.resolve(Origin("basket-service", "basket-1")).assert().isEqualTo("10.0.0.12:9092")
            } finally {
                basketServer.stop()
            }
        }
}
