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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.SinkConfig
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.sink.StreamSinks
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spring.boot.node.WowLifecycles
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SinkPreparationLifecycleTest {
    @Test
    fun `start should prepare every PreparableSink for idle aggregates and skip plain sinks (#9608)`(): Unit = runTest {
        val prepared = CopyOnWriteArrayList<String>()
        val lifecycle = SinkPreparationLifecycle(
            listOf(
                SinkPreparationTarget("wow.clickhouse-sink@2.order") {
                    recordingPreparableSink("order", prepared)
                },
                SinkPreparationTarget("wow.plain-sink.audit") {
                    Sink { _ -> }
                },
                SinkPreparationTarget("wow.clickhouse-sink@2.customer") {
                    recordingPreparableSink("customer", prepared)
                },
            ),
        )

        (lifecycle.phase > WowLifecycles.NODE_PHASE).assert().isTrue()
        (lifecycle.phase < WowLifecycles.PUBLIC_SERVER_PHASE).assert().isTrue()

        lifecycle.start()
        lifecycle.isRunning.assert().isTrue()
        // Starting again while running is a no-op.
        lifecycle.start()
        lifecycle.awaitPrepared()
        prepared.assert().containsExactly("order", "customer")

        lifecycle.stop()
        lifecycle.isRunning.assert().isFalse()
    }

    @Test
    fun `a failing sink or target resolution during startup should degrade gracefully without blocking others (#9608)`(): Unit =
        runTest {
            val prepared = CopyOnWriteArrayList<String>()
            val lifecycle = SinkPreparationLifecycle(
                listOf(
                    SinkPreparationTarget("wow.clickhouse-sink@2.broken-resolve") {
                        error("sink factory temporarily unavailable")
                    },
                    SinkPreparationTarget("wow.clickhouse-sink@2.unreachable") {
                        object : Sink, PreparableSink {
                            override suspend fun write(records: List<StateEventRecord>) = Unit
                            override suspend fun prepare() {
                                throw IllegalStateException("ClickHouse unreachable during boot")
                            }
                        }
                    },
                    SinkPreparationTarget("wow.clickhouse-sink@2.healthy") {
                        recordingPreparableSink("healthy", prepared)
                    },
                ),
            )

            lifecycle.start()
            lifecycle.awaitPrepared()
            prepared.assert().containsExactly("healthy")
            lifecycle.stop()
        }

    @Test
    fun `stop should cancel an in-flight startup preparation cleanly (#9608)`(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)
        val lifecycle = SinkPreparationLifecycle(
            listOf(
                SinkPreparationTarget("wow.clickhouse-sink@2.slow") {
                    object : Sink, PreparableSink {
                        override suspend fun write(records: List<StateEventRecord>) = Unit
                        override suspend fun prepare() {
                            entered.complete(Unit)
                            try {
                                CompletableDeferred<Unit>().await()
                            } catch (e: CancellationException) {
                                cancelled.set(true)
                                throw e
                            }
                        }
                    }
                },
            ),
        )

        lifecycle.start()
        entered.await()
        lifecycle.stop()
        lifecycle.isRunning.assert().isFalse()
        // Wait briefly for cancellation handler to observe cancellation on IO dispatcher.
        val deadline = System.currentTimeMillis() + 2_000L
        while (!cancelled.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        cancelled.get().assert().isTrue()
    }

    @Test
    fun `SinkAutoConfiguration should wire SinkPreparationLifecycle and prepare configured sinks on startup (#9608)`() {
        val prepared = CopyOnWriteArrayList<String>()
        val created = AtomicInteger(0)
        val provider = object : SinkProvider {
            override val type: String = "test-warehouse"
            override fun available(config: SinkConfig): Boolean = true
            override fun open(config: SinkConfig): StreamSinks = object : StreamSinks {
                override val processor: String = "wow.test-warehouse-sink"
                override fun sinkOf(context: String, aggregate: String): Sink {
                    created.incrementAndGet()
                    return recordingPreparableSink("$context.$aggregate", prepared)
                }
            }
        }
        val manifest = Manifest(
            service = ServiceInfo("crm-service"),
            contexts = listOf(
                ContextManifest(
                    name = "crm",
                    aggregates = listOf(
                        AggregateManifest("customer", state = StateManifest("#/\$defs/CustomerState")),
                        AggregateManifest("lead", state = StateManifest("#/\$defs/LeadState")),
                    ),
                    published = listOf(
                        PublishedManifest("customer", "crm.customer"),
                        PublishedManifest("lead", "crm.lead"),
                    ),
                ),
            ),
        )

        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    TransportAutoConfiguration::class.java,
                    SinkAutoConfiguration::class.java,
                ),
            )
            .withBean(Manifest::class.java, { manifest })
            .withBean(SinkProvider::class.java, { provider })
            .run { context ->
                val lifecycle = context.getBean(SinkPreparationLifecycle::class.java)
                lifecycle.isRunning.assert().isTrue()
                runBlocking { lifecycle.awaitPrepared() }
                prepared.assert().containsExactly("crm.customer", "crm.lead")
                created.get().assert().isEqualTo(2)
            }
    }

    private fun recordingPreparableSink(name: String, prepared: MutableList<String>): Sink =
        object : Sink, PreparableSink {
            override suspend fun write(records: List<StateEventRecord>) = Unit
            override suspend fun prepare() {
                prepared += name
            }
        }
}
