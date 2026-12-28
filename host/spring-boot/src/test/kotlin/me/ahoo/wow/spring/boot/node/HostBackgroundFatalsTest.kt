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

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.client.Port
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.query.admission.AdaptiveQueryLimit
import me.ahoo.wow.query.admission.AdaptiveQueryLimits
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.wait.OriginResolver
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.store.WritePressure
import me.ahoo.wow.spi.store.WritePressureSample
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.http.JndiSrvLookup
import me.ahoo.wow.spring.boot.http.NodeInternalPort
import me.ahoo.wow.spring.boot.http.NodePeers
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.support.StaticApplicationContext
import org.springframework.mock.env.MockEnvironment
import java.net.http.HttpClient
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

/**
 * A fatal error of the background work of a part built before the node (its signal sender, its peers' lookups) makes
 * the node fatal, through the beans the host builds them as.
 */
class HostBackgroundFatalsTest {
    private val nodeFatals = NodeFatals("node-1")
    private val hostFatals = HostFatals().apply { bind(nodeFatals) }

    @Test
    fun `a fatal error of the signal sender is recorded as the node's signals`(): Unit = runBlocking {
        val sender = NodeInternalPort().wowSignalSender(
            HttpClient.newHttpClient(),
            WowProperties(),
            NodeIdentity("bank-service", "node-1", null, "127.0.0.1", "127.0.0.1"),
            StaticListableBeanFactory().getBeanProvider(Observer::class.java),
            OriginResolver { throw OutOfMemoryError("resolve") },
            hostFatals,
        )
        (sender as AutoCloseable).use {
            val signal = mockk<WaitSignal> { every { waitId } returns "w-1" }
            sender.send(Origin("bank-service", "node-2"), signal, System.currentTimeMillis() + 10_000)
            withTimeout(10_000) {
                while (!nodeFatals.isFatal) delay(5)
            }
        }
        nodeFatals.first!!.component.assert().isEqualTo(Component.NODE)
        nodeFatals.first!!.name.assert().isEqualTo("signals")
    }

    @Test
    fun `a fatal error of a peer's lookup is recorded as the node's peer discovery`() {
        val contracts = ContractDirectory(
            Manifest(service = ServiceInfo("bank-service"), contexts = listOf(ContextManifest(BANK))),
            listOf(
                ManifestFragment(
                    "mail-api",
                    Manifest(service = ServiceInfo("mail-service"), contexts = listOf(ContextManifest("mail"))),
                ),
            ),
        )
        mockkConstructor(JndiSrvLookup::class)
        try {
            every { anyConstructed<JndiSrvLookup>().srv(any()) } throws OutOfMemoryError("dns")
            val resolver = NodePeers().wowEndpointResolver(
                WowProperties(),
                contracts,
                StaticListableBeanFactory().getBeanProvider(PeerDiscovery::class.java),
                MockEnvironment().withProperty("wow.peer.dns.namespace", "default"),
                StaticApplicationContext(),
                hostFatals,
                StaticListableBeanFactory().getBeanProvider(Observer::class.java),
            )
            (resolver as AutoCloseable).use {
                assertThrows<OutOfMemoryError> { runBlocking { resolver.resolveAll("mail", Port.INTERNAL) } }
            }
        } finally {
            unmockkConstructor(JndiSrvLookup::class)
        }
        nodeFatals.first!!.component.assert().isEqualTo(Component.NODE)
        nodeFatals.first!!.name.assert().isEqualTo("peer-discovery")
    }

    @Test
    fun `a host's parts report to the node it builds`() {
        startHost().use { host ->
            val context = host.context.getBean(HostFatals::class.java).contextOf(Component.NODE, "signals")
            val node = host.context.getBean(ServiceNode::class.java)
            node.fatals.isFatal.assert().isFalse()
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + context)
                .launch { throw OutOfMemoryError("host") }
            node.fatals.first!!.name.assert().isEqualTo("signals")
        }
    }

    @Test
    fun `a fatal error in AdaptiveQueryLimits reaches the host node's fatals`(): Unit = runBlocking {
        FailingAdaptiveLimits.armed.set(false)
        startHost(sources = listOf(HostTestApp::class.java, FailingAdaptiveLimits::class.java)).use { host ->
            val node = host.context.getBean(ServiceNode::class.java)
            node.fatals.isFatal.assert().isFalse()
            FailingAdaptiveLimits.armed.set(true)
            withTimeout(10_000) {
                while (!node.fatals.isFatal) delay(5)
            }
            node.fatals.first!!.component.assert().isEqualTo(Component.NODE)
            node.fatals.first!!.name.assert().isEqualTo("query-limits")
        }
    }

    @Test
    fun `HostFatals still binds ServiceNode when an unordered BeanPostProcessor depends on CommandGateway`() {
        startHost(sources = listOf(HostTestApp::class.java, EarlyGatewayPostProcessor::class.java)).use { host ->
            val context = host.context.getBean(HostFatals::class.java).contextOf(Component.NODE, "signals")
            val node = host.context.getBean(ServiceNode::class.java)
            node.fatals.isFatal.assert().isFalse()
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + context)
                .launch { throw OutOfMemoryError("early-bpp") }
            node.fatals.first!!.name.assert().isEqualTo("signals")
        }
    }

    @Configuration(proxyBeanMethods = false)
    class FailingAdaptiveLimits {
        @Bean(initMethod = "start", destroyMethod = "close")
        fun failingAdaptiveQueryLimits(): AdaptiveQueryLimits = AdaptiveQueryLimits(
            listOf(
                AdaptiveQueryLimit(
                    QueryBulkhead("test-store", maxConcurrent = 4),
                    WritePressure {
                        if (armed.get()) throw OutOfMemoryError("limits")
                        WritePressureSample.NONE
                    },
                ),
            ),
            interval = 10.milliseconds,
        )

        companion object {
            val armed = AtomicBoolean(false)
        }
    }

    @Configuration(proxyBeanMethods = false)
    class EarlyGatewayPostProcessor {
        @Bean
        fun auditPostProcessor(gateway: CommandGateway): BeanPostProcessor = object : BeanPostProcessor {
            init {
                gateway.toString()
            }
        }
    }
}
