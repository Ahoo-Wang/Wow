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

package me.ahoo.wow.spring.boot.observability

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.health.StartChecks
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spi.transport.TopicTransport
import me.ahoo.wow.spi.transport.TransportConfig
import me.ahoo.wow.spi.transport.TransportProvider
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.WowPropertiesConfiguration
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import me.ahoo.wow.spring.boot.http.PeerDiscoveries
import me.ahoo.wow.spring.boot.http.PeerEndpoints
import me.ahoo.wow.spring.boot.node.NodeIdentity
import me.ahoo.wow.spring.boot.node.WowModels
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.spring.boot.store.AcmeStoreProvider
import me.ahoo.wow.spring.boot.store.NodeStores
import me.ahoo.wow.spring.boot.store.StoreInstances
import me.ahoo.wow.spring.boot.store.StoreProperties
import me.ahoo.wow.spring.boot.store.StoreProviders
import me.ahoo.wow.spring.boot.transport.ProviderSettingsSource
import me.ahoo.wow.spring.boot.transport.RecordedWarnings
import me.ahoo.wow.spring.boot.transport.RecordingTransportConfiguration
import me.ahoo.wow.spring.boot.transport.SelectedTransport
import me.ahoo.wow.spring.boot.transport.TransportAutoConfiguration
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.health.contributor.CompositeHealthContributor
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.health.contributor.Status
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.mock.env.MockEnvironment
import java.io.IOException
import java.net.URI
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList

/** Host wiring tests for [StartChecks], `failedChecks` health detail, and config observers. */
class StartChecksAndConfigObserverWiringTest {
    @Test
    fun `Actuator node health should report failedChecks without changing UP status`() {
        val checks = StartChecks()
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(NodeSamplerAutoConfiguration::class.java, HealthAutoConfiguration::class.java),
            )
            .withUserConfiguration(RunningNodeConfiguration::class.java)
            .withBean(StartChecks::class.java, { checks })
            .run { context ->
                val node = context.getBean(ServiceNode::class.java)
                runBlocking { node.start() }
                try {
                    checks.record(NodeStepFailed.Step.SERVER_VERSION, "main", IOException("probe failed"))
                    val wow = context.getBean(
                        HealthAutoConfiguration.WOW_CONTRIBUTOR,
                        CompositeHealthContributor::class.java,
                    )
                    val indicator = wow.getContributor(NodeHealth.NODE) as HealthIndicator
                    val health = indicator.health()!!
                    health.status.assert().isEqualTo(Status.UP)
                    health.details[NodeHealth.FAILED_CHECKS].assert().isEqualTo(
                        mapOf("server-version/main" to IO_EXCEPTION),
                    )
                    // StartChecks must NOT be registered as an Observer bean.
                    context.getBeanNamesForType(Observer::class.java).toList().assert().isEmpty()
                } finally {
                    runBlocking { node.stop() }
                }
            }
    }

    @Test
    fun `a host should open its stores, transport and peers with its observers, its health keeping start checks`() {
        startHost(
            "wow.stores.main.type" to "memory",
            "wow.stores.orders.type" to CHECKED,
            "wow.log.store" to "main",
            "wow.aggregates.[bank.account].log.store" to "orders",
            "wow.transport" to CHECKED,
            "wow.peer.discovery" to CHECKED,
            sources = listOf(HostTestApp::class.java, FailingChecks::class.java),
        ).use { host ->
            // Each is told to the application's observer once, whoever keeps it.
            host.context.getBean(StepFailures::class.java).seen.assert().containsExactlyInAnyOrder(
                NodeStepFailed(NodeStepFailed.Step.SERVER_VERSION, "orders", IO_EXCEPTION),
                NodeStepFailed(NodeStepFailed.Step.TOPIC_DURABILITY, "topics", IO_EXCEPTION),
                NodeStepFailed(NodeStepFailed.Step.PEER_DISCOVERY, "billing", IO_EXCEPTION),
            )
            // The node's health keeps the checks of its start alone, in the StartChecks the stores were opened with.
            val startChecks = mapOf("server-version/orders" to IO_EXCEPTION, "topic-durability/topics" to IO_EXCEPTION)
            host.node.startChecks.assert().isSameAs(host.context.getBean(StartChecks::class.java))
            host.node.failedChecks.assert().isEqualTo(startChecks)
            val node = host.context.getBean(NodeHealth::class.java).health().component(NodeHealth.NODE)!!
            node.status.assert().isEqualTo(HealthStatus.UP)
            node.details[NodeHealth.FAILED_CHECKS].assert().isEqualTo(startChecks)
            // No Observer bean, so the node does not ask it on every command.
            host.context.getBeanNamesForType(Observer::class.java).toList().assert()
                .contains("stepFailures")
                .doesNotContainAnyElementsOf(host.context.getBeanNamesForType(StartChecks::class.java).toList())
        }
    }

    @Test
    fun `without a StartChecks bean the stores and the transport should tell the observers alone`() {
        val failures = StepFailures()
        val beans = StaticListableBeanFactory().apply { addBean("stepFailures", failures) }
        val observers = beans.getBeanProvider(Observer::class.java)
        val startChecks = beans.getBeanProvider(StartChecks::class.java)
        NodeStores().wowBackends(
            WowProperties().apply { stores["orders"] = StoreProperties().apply { type = CHECKED } },
            DefaultListableBeanFactory(),
            beans.getBeanProvider(BackendFactory::class.java),
            StoreProviders(mapOf(CHECKED to FailingChecks().checkedStores())),
            WowModels(emptyList(), emptyList()),
            beans.getBeanProvider(NodeIdentity::class.java),
            DevelopmentMode(null),
            MockEnvironment(),
            Clock.systemUTC(),
            observers,
            startChecks,
        ).close()
        failures.seen.map { it.step }.assert().containsExactly(NodeStepFailed.Step.SERVER_VERSION)
        TransportAutoConfiguration.Transport().wowTopicTransport(
            SelectedTransport(FailingChecks().checkedTransport(), TransportConfig.of(CHECKED, CHECKED)),
            observers,
            startChecks,
        ).close()
        failures.seen.map { it.step }.assert()
            .containsExactly(NodeStepFailed.Step.SERVER_VERSION, NodeStepFailed.Step.TOPIC_DURABILITY)
    }

    @Test
    fun `StoreInstances open should pass observer into StoreConfig so start checks reach health and observer`() {
        val checks = StartChecks()
        val delegate = StepFailures()
        val captured = CopyOnWriteArrayList<StoreConfig>()
        val provider = object : AcmeStoreProvider("acme") {
            override fun available(config: StoreConfig): Boolean = true

            override fun open(config: StoreConfig): Store {
                captured += config
                listOf(NodeStepFailed.Step.SERVER_VERSION, NodeStepFailed.Step.LEASE_CLEANUP).forEach { step ->
                    config.observer.observed(NodeStepFailed.of(step, config.name, IOException("secret")))
                }
                return super.open(config)
            }
        }
        val properties = WowProperties().apply { backend = "acme" }
        val stores = StoreInstances.open(
            properties = properties,
            providers = StoreProviders(mapOf("acme" to provider)),
            resources = StoreResources.NONE,
            settings = ProviderSettingsSource(MockEnvironment()),
            observer = checks.observer(delegate),
        )
        stores.values.forEach { it.close() }
        captured.single().observer.assert().isNotSameAs(Observer.NONE)
        delegate.seen.size.assert().isEqualTo(2)
        checks.failures.assert().isEqualTo(mapOf("server-version/default" to IO_EXCEPTION))
    }

    @Test
    fun `PeerEndpoints of should pass observer into PeerDiscoveryConfig`() {
        val observer = StepFailures()
        val captured = CopyOnWriteArrayList<PeerDiscoveryConfig>()
        val checked = FailingChecks().checkedPeers()
        val discovery = object : PeerDiscovery by checked {
            override fun open(config: PeerDiscoveryConfig): PeerTargets {
                captured += config
                return checked.open(config)
            }
        }
        val properties = WowProperties().apply { peer.discovery = CHECKED }
        PeerEndpoints.of(
            properties = properties,
            discoveries = PeerDiscoveries(mapOf(CHECKED to discovery)),
            settings = ProviderSettingsSource(MockEnvironment()),
            localContexts = emptySet(),
            serviceOf = { null },
            observer = observer,
        ).use {
            captured.single().observer.assert().isSameAs(observer)
            observer.seen.single().assert().isEqualTo(
                NodeStepFailed(NodeStepFailed.Step.PEER_DISCOVERY, "billing", IO_EXCEPTION),
            )
        }
    }

    /** An application's observer that keeps the failed steps it is told of. */
    class StepFailures : Observer {
        val seen = CopyOnWriteArrayList<NodeStepFailed>()

        override fun observed(event: ObservedEvent) {
            if (event is NodeStepFailed) {
                seen += event
            }
        }
    }

    /** A store, a transport and a discovery of peers that each tell their observer of a failure as they open. */
    @Configuration(proxyBeanMethods = false)
    class FailingChecks {
        @Bean
        fun stepFailures(): StepFailures = StepFailures()

        @Bean
        fun checkedStores(): StoreProvider = object : AcmeStoreProvider(CHECKED) {
            override fun open(config: StoreConfig): Store {
                config.observer.failed(NodeStepFailed.Step.SERVER_VERSION, config.name)
                return super.open(config)
            }
        }

        @Bean
        fun checkedTransport(): TransportProvider = object : TransportProvider {
            private val topics = RecordingTransportConfiguration().recordingTransportProvider(RecordedWarnings())

            override val type: String = CHECKED

            override fun available(config: TransportConfig): Boolean = true

            override fun open(config: TransportConfig): TopicTransport {
                config.observer.failed(NodeStepFailed.Step.TOPIC_DURABILITY, "topics")
                return topics.open(config)
            }
        }

        @Bean
        fun checkedPeers(): PeerDiscovery = object : PeerDiscovery {
            override val type: String = CHECKED

            override fun open(config: PeerDiscoveryConfig): PeerTargets {
                config.observer.failed(NodeStepFailed.Step.PEER_DISCOVERY, "billing")
                return object : PeerTargets {
                    override suspend fun targetsOf(service: String, context: String): List<URI> = emptyList()
                }
            }
        }

        private fun Observer.failed(step: NodeStepFailed.Step, target: String) =
            observed(NodeStepFailed.of(step, target, IOException("secret")))
    }

    @Configuration(proxyBeanMethods = false)
    @Import(WowPropertiesConfiguration::class)
    class RunningNodeConfiguration {
        @Bean(destroyMethod = "")
        fun serviceNode(startChecks: StartChecks): ServiceNode = ServiceNode(
            "orders-service",
            "node-1",
            "127.0.0.1:9090",
            emptyList(),
            Manifest(service = ServiceInfo("orders-service")),
            { error("unused") },
            { _, _ -> ForwardReply.refused(Refusal.UNKNOWN_TYPE) },
            startChecks = startChecks,
        )
    }

    private companion object {
        /** The type of the store, the transport and the discovery of [FailingChecks]. */
        const val CHECKED = "checked"
        val IO_EXCEPTION: String = IOException::class.java.name
    }
}
