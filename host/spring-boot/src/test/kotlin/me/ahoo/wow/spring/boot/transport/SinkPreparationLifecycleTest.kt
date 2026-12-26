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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.SinkConfig
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.sink.StreamSinks
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spring.boot.node.WowLifecycles
import me.ahoo.wow.spring.boot.observability.NodeReadinessPart
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class SinkPreparationLifecycleTest {
    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val testLaunch: (String, suspend () -> Boolean) -> Job = { _, round ->
        testScope.launch {
            while (isActive && round()) {
                // Keep retrying until round returns false or the job is cancelled.
            }
        }
    }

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
            launch = testLaunch,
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
    fun `a failing sink or target resolution during startup should degrade health without blocking others and stop cleanly`(): Unit =
        runBlocking {
            val prepared = CopyOnWriteArrayList<String>()
            val healthyDone = CompletableDeferred<Unit>()
            val attempts = AtomicInteger(0)
            val lifecycle = SinkPreparationLifecycle(
                listOf(
                    SinkPreparationTarget("wow.clickhouse-sink@2.broken-resolve") {
                        error("secret resolve detail")
                    },
                    SinkPreparationTarget("wow.clickhouse-sink@2.unreachable") {
                        object : Sink, PreparableSink {
                            override suspend fun write(records: List<StateEventRecord>) = Unit
                            override suspend fun prepare() {
                                attempts.incrementAndGet()
                                throw IllegalStateException("secret warehouse detail")
                            }
                        }
                    },
                    SinkPreparationTarget("wow.clickhouse-sink@2.healthy") {
                        object : Sink, PreparableSink {
                            override suspend fun write(records: List<StateEventRecord>) = Unit
                            override suspend fun prepare() {
                                prepared += "healthy"
                                healthyDone.complete(Unit)
                            }
                        }
                    },
                ),
                launch = testLaunch,
                initialBackoff = 10.milliseconds,
                maxBackoff = 30.milliseconds,
            )

            lifecycle.start()
            healthyDone.await()
            prepared.assert().containsExactly("healthy")

            val health = lifecycle.readiness()
            health.status.assert().isEqualTo(HealthStatus.DEGRADED)
            health.components.map { it.name }.assert().containsExactly(
                "wow.clickhouse-sink@2.broken-resolve",
                "wow.clickhouse-sink@2.unreachable",
            )
            health.components.forEach { part ->
                part.status.assert().isEqualTo(HealthStatus.DEGRADED)
                part.details["error"].assert().isEqualTo(IllegalStateException::class.java.name)
                part.details.values.toString().assert().doesNotContain("secret")
            }

            lifecycle.stop()
            lifecycle.awaitPrepared()
            val afterStop = attempts.get()
            Thread.sleep(60)
            attempts.get().assert().isEqualTo(afterStop)
        }

    @Test
    fun `a sink that fails twice should be retried in the background and prepared without a write`(): Unit =
        runBlocking {
            val attempts = AtomicInteger(0)
            val lifecycle = SinkPreparationLifecycle(
                listOf(
                    SinkPreparationTarget("wow.clickhouse-sink@2.flaky") {
                        object : Sink, PreparableSink {
                            override suspend fun write(records: List<StateEventRecord>) = Unit
                            override suspend fun prepare() {
                                if (attempts.incrementAndGet() <= 2) {
                                    throw IllegalStateException("transient failure")
                                }
                            }
                        }
                    },
                ),
                launch = testLaunch,
                initialBackoff = 10.milliseconds,
                maxBackoff = 20.milliseconds,
            )

            lifecycle.start()
            lifecycle.awaitPrepared()
            attempts.get().assert().isEqualTo(3)
            lifecycle.readiness().status.assert().isEqualTo(HealthStatus.UP)
            lifecycle.readiness().components.assert().isEmpty()
            lifecycle.stop()
        }

    @Test
    fun `a sink with unsettled catalog issues should retry via retryPreparation until healthy`(): Unit = runBlocking {
        val prepareCalls = AtomicInteger(0)
        val retryCalls = AtomicInteger(0)
        val firstFailureObserved = CompletableDeferred<Unit>()
        val allowRecovery = CompletableDeferred<Unit>()
        val settled = AtomicBoolean(false)
        val sink = object : Sink, PreparableSink {
            override suspend fun write(records: List<StateEventRecord>) = Unit
            override suspend fun prepare() {
                prepareCalls.incrementAndGet()
                firstFailureObserved.complete(Unit)
            }

            override suspend fun retryPreparation() {
                allowRecovery.await()
                if (retryCalls.incrementAndGet() >= 2) {
                    settled.set(true)
                }
            }

            override val prepared: Boolean get() = settled.get()

            override fun preparationIssues(): Map<String, Any?> = if (settled.get()) {
                emptyMap()
            } else {
                mapOf("catalog" to mapOf("tables" to listOf("shop__order__state"), "missingColumns" to listOf("note")))
            }
        }
        val lifecycle = SinkPreparationLifecycle(
            listOf(SinkPreparationTarget("wow.clickhouse-sink@2.order") { sink }),
            launch = testLaunch,
            initialBackoff = 10.milliseconds,
            maxBackoff = 20.milliseconds,
        )

        lifecycle.start()
        firstFailureObserved.await()
        // Wait until first pass finishes recording resolved sink.
        val deadline = System.currentTimeMillis() + 2_000L
        while (lifecycle.readiness().status != HealthStatus.DEGRADED && System.currentTimeMillis() < deadline) {
            Thread.sleep(5)
        }
        lifecycle.readiness().status.assert().isEqualTo(HealthStatus.DEGRADED)
        lifecycle.readiness().components.single().details["catalog"].assert().isNotNull()

        allowRecovery.complete(Unit)
        lifecycle.awaitPrepared()
        prepareCalls.get().assert().isEqualTo(1)
        retryCalls.get().assert().isEqualTo(2)
        lifecycle.readiness().status.assert().isEqualTo(HealthStatus.UP)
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
            launch = testLaunch,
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

        val node = mockk<ServiceNode> {
            every { launchWorker(any(), any()) } answers {
                testLaunch(firstArg(), secondArg())
            }
        }

        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    TransportAutoConfiguration::class.java,
                    SinkAutoConfiguration::class.java,
                ),
            )
            .withBean(ServiceNode::class.java, { node })
            .withBean(Manifest::class.java, { manifest })
            .withBean(SinkProvider::class.java, { provider })
            .run { context ->
                val lifecycle = context.getBean(SinkPreparationLifecycle::class.java)
                lifecycle.isRunning.assert().isTrue()
                runBlocking { lifecycle.awaitPrepared() }
                prepared.assert().containsExactly("crm.customer", "crm.lead")
                created.get().assert().isEqualTo(2)
                val readinessPart = context.getBean(NodeReadinessPart::class.java)
                readinessPart.health().name.assert().isEqualTo(SinkPreparationLifecycle.SINKS)
                readinessPart.health().status.assert().isEqualTo(HealthStatus.UP)
            }
    }

    @Test
    fun `health should stay UP for healthy and non-preparable sinks and report DEGRADED for healthIssues without affecting readiness`(): Unit =
        runBlocking {
            val degradedHealth = AtomicBoolean(false)
            val lifecycle = SinkPreparationLifecycle(
                listOf(
                    SinkPreparationTarget("wow.plain-sink.order") {
                        object : Sink {
                            override suspend fun write(records: List<StateEventRecord>) = Unit
                        }
                    },
                    SinkPreparationTarget("wow.clickhouse-sink.healthy") {
                        object : Sink, PreparableSink {
                            override suspend fun write(records: List<StateEventRecord>) = Unit
                            override suspend fun prepare() = Unit
                        }
                    },
                    SinkPreparationTarget("wow.clickhouse-sink.flat") {
                        object : Sink, PreparableSink {
                            override suspend fun write(records: List<StateEventRecord>) = Unit
                            override suspend fun prepare() = Unit
                            override fun healthIssues(): Map<String, Any?> = if (degradedHealth.get()) {
                                mapOf("flatView" to mapOf("view" to "default.shop__order__state_flat"))
                            } else {
                                emptyMap()
                            }
                        }
                    },
                ),
                launch = testLaunch,
            )

            lifecycle.start()
            lifecycle.awaitPrepared()
            lifecycle.readiness().status.assert().isEqualTo(HealthStatus.UP)
            lifecycle.health().status.assert().isEqualTo(HealthStatus.UP)
            lifecycle.health().components.assert().isEmpty()

            degradedHealth.set(true)
            lifecycle.readiness().status.assert().isEqualTo(HealthStatus.UP)
            val health = lifecycle.health()
            health.status.assert().isEqualTo(HealthStatus.DEGRADED)
            health.components.single().name.assert().isEqualTo("wow.clickhouse-sink.flat")
            health.components.single().details["flatView"].assert().isNotNull()
            lifecycle.stop()
        }

    @Test
    fun `a non-Exception failure in sink preparation marks node liveness DOWN naming the loop`(): Unit = runBlocking {
        startHost().use { host ->
            val health = host.context.getBean(NodeHealth::class.java)
            val lifecycle = SinkPreparationLifecycle(
                listOf(
                    SinkPreparationTarget("wow.clickhouse-sink@2.broken") {
                        object : Sink, PreparableSink {
                            override suspend fun write(records: List<StateEventRecord>) = Unit
                            override suspend fun prepare() {
                                throw AssertionError("sink preparation bug")
                            }
                        }
                    },
                ),
                launch = host.node::launchWorker,
            )
            lifecycle.start()
            try {
                val deadline = System.currentTimeMillis() + 5_000L
                while (health.liveness().status == HealthStatus.UP && System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(10)
                }
                val liveness = health.liveness()
                liveness.status.assert().isEqualTo(HealthStatus.DOWN)
                @Suppress("UNCHECKED_CAST")
                val ended = liveness.details["ended"] as Map<String, Any?>
                ended["loop"].assert().isEqualTo(SinkPreparationLifecycle.WORKER)
                ended["error"].assert().isEqualTo(AssertionError::class.java.name)
            } finally {
                lifecycle.stop()
            }
        }
    }

    @Test
    fun `a wrapped fatal JVM error in sink resolution or preparation marks node liveness DOWN`(): Unit = runBlocking {
        // Wrapped fatal during resolution propagates unwrapped out of prepareAll().
        val resolving = SinkPreparationLifecycle(
            listOf(
                SinkPreparationTarget("wow.clickhouse-sink@2.resolve-oom") {
                    throw IllegalStateException("wrapped", OutOfMemoryError("sink-resolve-oom"))
                },
            ),
            launch = testLaunch,
        )
        org.junit.jupiter.api.assertThrows<OutOfMemoryError> { resolving.prepareAll() }
            .message.assert().isEqualTo("sink-resolve-oom")

        startHost().use { host ->
            val health = host.context.getBean(NodeHealth::class.java)
            val lifecycle = SinkPreparationLifecycle(
                listOf(
                    SinkPreparationTarget("wow.clickhouse-sink@2.oom") {
                        object : Sink, PreparableSink {
                            override suspend fun write(records: List<StateEventRecord>) = Unit
                            override suspend fun prepare() {
                                throw IllegalStateException("wrapped", OutOfMemoryError("sink-prep-oom"))
                            }
                        }
                    },
                ),
                launch = host.node::launchWorker,
            )
            lifecycle.start()
            try {
                val deadline = System.currentTimeMillis() + 5_000L
                while (health.liveness().status == HealthStatus.UP && System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(10)
                }
                health.liveness().status.assert().isEqualTo(HealthStatus.DOWN)
            } finally {
                lifecycle.stop()
            }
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
