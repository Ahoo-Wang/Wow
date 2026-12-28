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

package me.ahoo.wow.spring.boot.transport

import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.runtime.health.StartChecks
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.SinkConfig
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.sink.StreamSinks
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.node.AggregateProperties
import me.ahoo.wow.spring.boot.store.HostBackends
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.mock.env.MockEnvironment
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** Verifies [SinkConfig.observer] wiring in [SinkAutoConfiguration] and [PortProviders] into [StartChecks]. */
class SinkConfigObserverWiringTest {
    private val ioClass = IOException::class.java.name
    private val seen = CopyOnWriteArrayList<NodeStepFailed>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is NodeStepFailed) seen += event
        }
    }

    @Test
    fun `SinkAutoConfiguration should wire StartChecks and Observer beans into standalone and store SinkConfigs`() {
        val checks = StartChecks()
        openSinks(beans().apply { registerSingleton("startChecks", checks) })

        assertBothSinksObserved()
        // StartChecks retains start steps only (never TAIL_SEAL) and keeps exception class names only.
        checks.failures.assert().isEqualTo(
            mapOf(
                "server-version/clickhouse" to ioClass,
                "server-version/stores.main-es" to ioClass,
            ),
        )
    }

    @Test
    fun `a host without StartChecks should still wire its Observer beans into standalone and store SinkConfigs`() {
        openSinks(beans())

        assertBothSinksObserved()
    }

    @Test
    fun `SinkConfig of should default observer to Observer NONE and retain an explicit observer`() {
        SinkConfig.of("clickhouse", "clickhouse").observer.assert().isSameAs(Observer.NONE)
        val custom = object : Observer {}
        SinkConfig.of("clickhouse", "clickhouse", observer = custom).observer.assert().isSameAs(custom)
    }

    /** A node's beans: an [Observer], and a store that serves an aggregate's events queries. No [StartChecks]. */
    private fun beans(): DefaultListableBeanFactory = DefaultListableBeanFactory().apply {
        val store = mockk<Store>(relaxed = true) {
            every { type } returns "search"
            every { name } returns "main-es"
        }
        registerSingleton("observer", observer)
        registerSingleton(
            "backends",
            HostBackends("search", stores = mapOf("main-es" to store)) { _, _ -> error("unused") },
        )
        registerSingleton(
            "properties",
            WowProperties().apply {
                aggregates["shop.order"] = AggregateProperties().apply { query.events.store = "main-es" }
            },
        )
    }

    /** Opens a Sink of a destination of its own and one that writes into the store, as the host does from [beans]. */
    private fun openSinks(beans: DefaultListableBeanFactory) {
        val standaloneProvider = emittingProvider("clickhouse", onlyForStore = false)
        val storeProvider = emittingProvider("search", onlyForStore = true)
        SinkAutoConfiguration().wowProvidedSinks(
            PortProviders(emptyMap(), mapOf("clickhouse" to standaloneProvider, "search" to storeProvider)),
            MockEnvironment(),
            beans,
            Manifest(service = ServiceInfo("shop-service")),
            beans.getBeanProvider(WowProperties::class.java),
            beans.getBeanProvider(HostBackends::class.java),
            beans.getBeanProvider(Observer::class.java),
            beans.getBeanProvider(StartChecks::class.java),
        ).close()
    }

    private fun assertBothSinksObserved() {
        seen.assert().containsExactlyInAnyOrder(
            NodeStepFailed(NodeStepFailed.Step.SERVER_VERSION, "clickhouse", ioClass),
            NodeStepFailed(NodeStepFailed.Step.TAIL_SEAL, "clickhouse", ioClass),
            NodeStepFailed(NodeStepFailed.Step.SERVER_VERSION, "stores.main-es", ioClass),
            NodeStepFailed(NodeStepFailed.Step.TAIL_SEAL, "stores.main-es", ioClass),
        )
    }

    private fun emittingProvider(sinkType: String, onlyForStore: Boolean): SinkProvider = object : SinkProvider {
        override val type: String = sinkType

        override fun available(config: SinkConfig): Boolean = if (onlyForStore) config.store != null else config.store == null

        override fun open(config: SinkConfig): StreamSinks {
            config.observer.observed(
                NodeStepFailed.of(NodeStepFailed.Step.SERVER_VERSION, config.name, IOException("secret-host:8123")),
            )
            config.observer.observed(
                NodeStepFailed.of(NodeStepFailed.Step.TAIL_SEAL, config.name, IOException("secret-detail")),
            )
            return object : StreamSinks {
                override val processor: String = "wow.$sinkType-sink"
                override fun sinkOf(context: String, aggregate: String): Sink = error("unused")
            }
        }
    }
}
