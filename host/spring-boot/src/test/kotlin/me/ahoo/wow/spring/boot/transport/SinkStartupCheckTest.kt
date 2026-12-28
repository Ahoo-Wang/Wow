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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.health.StartChecks
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.SinkConfig
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.sink.StreamSinks
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.node.AggregateProperties
import me.ahoo.wow.spring.boot.node.WowLifecycles
import me.ahoo.wow.spring.boot.store.HostBackends
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.mock.env.MockEnvironment
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** The start's check of the Sinks' destinations (#10436): refused where one is known to be wrong, else only warned. */
@ExtendWith(OutputCaptureExtension::class)
class SinkStartupCheckTest {
    @Test
    fun `every refused destination should be named in one failure, beside one that cannot be checked`() {
        val check = SinkStartupCheck(
            listOf(
                target("wow.search-sink.shop.unreachable", "wow.stores.far") { error("unreachable") },
                target("wow.search-sink.shop.order", "wow.stores.es") { "The index [order] is missing." },
                target("wow.search-sink.shop.fine", "wow.stores.es") { null },
                target("wow.search-sink.shop.invoice", "wow.stores.[eu.es]") { "The index [invoice] differs." },
            ),
        )
        val refusal = assertThrows<WowConfigurationException> { check.start() }
        refusal.key.assert().isEqualTo("wow.stores.es")
        refusal.value.assert().isNull()
        refusal.reason.lines().filter { it.startsWith("- ") }.assert().containsExactly(
            "- wow.search-sink.shop.order (wow.stores.es): The index [order] is missing.",
            "- wow.search-sink.shop.invoice (wow.stores.[eu.es]): The index [invoice] differs.",
        )
        check.isRunning.assert().isFalse()
    }

    @Test
    fun `a destination that cannot be checked should start the node with a warning that names it`(
        output: CapturedOutput,
    ) {
        val check = SinkStartupCheck(
            listOf(
                target("wow.search-sink.shop.order", "wow.stores.es") { error("no answer") },
                SinkPreparationTarget("wow.search-sink.shop.unopened", "wow.stores.es") { error("not opened") },
            ),
        )
        check.start()
        check.isRunning.assert().isTrue()
        output.all.assert()
            .contains("The destination of the sink wow.search-sink.shop.order (wow.stores.es) could not be checked")
            .contains("The destination of the sink wow.search-sink.shop.unopened (wow.stores.es) could not be checked")
        check.stop()
        check.isRunning.assert().isFalse()
    }

    @Test
    fun `a node without sinks, and a sink that prepares nothing, should start`(output: CapturedOutput) {
        listOf(emptyList(), listOf(SinkPreparationTarget("wow.plain-sink.shop.order") { Sink { _ -> } })).forEach {
            SinkStartupCheck(it).apply { start() }.isRunning.assert().isTrue()
        }
        output.all.assert().doesNotContain("could not be checked")
    }

    @Test
    fun `the sinks should be asked at once, not one after another`(output: CapturedOutput) {
        // Each answers only once both were asked: one after another, the first would wait in vain and be warned of.
        val asked = List(2) { CompletableDeferred<Unit>() }
        SinkStartupCheck(
            asked.mapIndexed { index, own ->
                target("wow.search-sink.shop.$index", "wow.stores.es") {
                    own.complete(Unit)
                    withTimeout(10.seconds) { asked.forEach { it.await() } }
                    null
                }
            },
        ).start()
        output.all.assert().doesNotContain("could not be checked")
    }

    @Test
    fun `a sink opened for the check should be the one prepared, and one that failed to open be opened again`() {
        val opened = AtomicInteger()
        val sink = Sink { _ -> }
        val target = SinkPreparationTarget("wow.search-sink.shop.order") {
            check(opened.incrementAndGet() > 1) { "not yet" }
            sink
        }
        SinkStartupCheck(listOf(target)).start()
        target.sink().assert().isSameAs(sink)
        target.sink().assert().isSameAs(sink)
        opened.get().assert().isEqualTo(2)
    }

    @Test
    fun `the check should come after the stores' schemas and before whatever serves or prepares`() {
        val phase = SinkStartupCheck(emptyList()).phase
        phase.assert().isGreaterThan(WowLifecycles.BACKENDS_PHASE)
            .isLessThan(WowLifecycles.QUERY_INDEXES_PHASE)
            .isLessThan(WowLifecycles.INTERNAL_SERVER_PHASE)
            .isLessThan(WowLifecycles.NODE_PHASE)
            .isLessThan(WowLifecycles.SINK_PREPARATION_PHASE)
    }

    @Test
    fun `a refused destination should fail the host's start before any sink is prepared`() {
        val prepared = AtomicInteger()
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(TransportAutoConfiguration::class.java, SinkAutoConfiguration::class.java),
            )
            .withBean(Manifest::class.java, { MANIFEST })
            .withBean(SinkProvider::class.java, {
                provider({ true }) { _, aggregate ->
                    sink(prepare = { prepared.incrementAndGet() }) { "The table of $aggregate differs." }
                }
            })
            .run { context ->
                val refusal = generateSequence(context.startupFailure) { it.cause }
                    .filterIsInstance<WowConfigurationException>().single()
                refusal.key.assert().isEqualTo("wow.search")
                refusal.reason.assert()
                    .contains("- wow.search-sink.crm.customer (wow.search): The table of customer differs.")
                    .contains("- wow.search-sink.crm.lead (wow.search): The table of lead differs.")
            }
        prepared.get().assert().isZero()
    }

    @Test
    fun `the key of a sink that writes into a store should be the store's as it is written`() {
        mapOf("es" to "wow.stores.es", "eu.es" to "wow.stores.[eu.es]").forEach { (store, key) ->
            val beans = DefaultListableBeanFactory()
            val opened = mockk<Store> {
                every { type } returns "search"
                every { name } returns store
            }
            val backends = HostBackends("search", stores = mapOf(store to opened)) { _, _ -> error("unused") }
            beans.registerSingleton("backends", backends)
            beans.registerSingleton(
                "properties",
                WowProperties().apply {
                    aggregates["crm.customer"] = AggregateProperties().apply { query.events.store = store }
                },
            )
            val provider = provider({ it.store != null }) { _, _ -> sink { null } }
            SinkAutoConfiguration().wowProvidedSinks(
                PortProviders(emptyMap(), mapOf(provider.type to provider)),
                MockEnvironment(),
                beans,
                MANIFEST,
                beans.getBeanProvider(WowProperties::class.java),
                beans.getBeanProvider(HostBackends::class.java),
                beans.getBeanProvider(Observer::class.java),
                beans.getBeanProvider(StartChecks::class.java),
            ).targets.map { it.name to it.key }.assert()
                .containsExactly("wow.search-sink.crm.customer" to key)
        }
    }

    private fun target(name: String, key: String, refusal: suspend () -> String?) =
        SinkPreparationTarget(name, key) { sink(refusal = refusal) }

    private fun sink(prepare: () -> Unit = {}, refusal: suspend () -> String?): Sink = object : Sink, PreparableSink {
        override suspend fun write(records: List<StateEventRecord>) = Unit
        override suspend fun startupRefusal(): String? = refusal()
        override suspend fun prepare() = prepare()
    }

    private fun provider(configured: (SinkConfig) -> Boolean, sinkOf: (String, String) -> Sink) = object : SinkProvider {
        override val type: String = "search"
        override fun available(config: SinkConfig): Boolean = configured(config)
        override fun open(config: SinkConfig): StreamSinks = object : StreamSinks {
            override val processor: String = "wow.search-sink"
            override fun sinkOf(context: String, aggregate: String): Sink = sinkOf(context, aggregate)
        }
    }

    private companion object {
        val MANIFEST = Manifest(
            service = ServiceInfo("crm-service"),
            contexts = listOf(
                ContextManifest(
                    name = "crm",
                    aggregates = listOf("customer", "lead").map {
                        AggregateManifest(it, state = StateManifest("#/\$defs/$it"))
                    },
                    published = listOf("customer", "lead").map { PublishedManifest(it, "crm.$it") },
                ),
            ),
        )
    }
}
