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

import com.mongodb.MongoOperationTimeoutException
import kotlinx.coroutines.isActive
import me.ahoo.test.asserts.assert
import me.ahoo.wow.http.internal.HttpClusterChannel
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.manifest.ManifestLoader
import me.ahoo.wow.runtime.node.Routing
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.timer.TimerStore
import me.ahoo.wow.spring.boot.BankModels
import me.ahoo.wow.spring.boot.DecidedCommands
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.hostProperties
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.spring.boot.store.memoryHostBackends
import me.ahoo.wow.spring.boot.transport.HostClickHouseSinkTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.beans.factory.config.DestructionAwareBeanPostProcessor
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextException
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Regression tests for #11539: when [BackendsLifecycle.start] fails during Spring Boot startup, unstarted lifecycles
 * and eager singletons must be torn down cleanly and zero non-daemon Wow/client/Netty threads may survive to wedge the
 * JVM in `0/1 Running`.
 */
class BackendsLifecycleFailureExitTest {
    class CapturedBeans {
        val node = AtomicReference<ServiceNode>()
        val routes = AtomicReference<RoutesScope>()
        val queries = AtomicReference<HttpQueries>()
        val httpClients = ConcurrentHashMap<String, HttpClient>()

        /** The names of the watched beans, in the order Spring destroyed them. */
        val destroyed = CopyOnWriteArrayList<String>()
    }

    @Configuration(proxyBeanMethods = false)
    class FailingSchemaStoreConfiguration {
        @Bean
        fun capturedBeans(): CapturedBeans = CapturedBeans()

        @Bean
        fun beanCapturer(captured: CapturedBeans): BeanPostProcessor = object : DestructionAwareBeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any {
                when (bean) {
                    is ServiceNode -> captured.node.set(bean)
                    is RoutesScope -> captured.routes.set(bean)
                    is HttpQueries -> captured.queries.set(bean)
                    is HttpClient -> captured.httpClients[beanName] = bean
                }
                return bean
            }

            override fun requiresDestruction(bean: Any): Boolean =
                bean is ServiceNodeLifecycle || bean is ServiceNode ||
                    bean is HttpClusterChannel || bean is HostBackends

            override fun postProcessBeforeDestruction(bean: Any, beanName: String) {
                captured.destroyed += beanName
            }
        }

        @Bean
        fun failingStoreProvider(): StoreProvider = object : StoreProvider {
            override val type: String = "failing-schema"
            override val requirement: String = "test"
            override fun available(config: StoreConfig): Boolean = true
            override fun open(config: StoreConfig): Store = object : Store(config) {
                override val location: Any = this
                override val durable: Boolean = false
                override suspend fun probe() = Unit
                override fun openCheckpoints(): Opened<CheckpointStore> = Opened.of(InMemoryCheckpointStore()) {
                    throw MongoOperationTimeoutException("Simulated transient timeout during createSchemas")
                }
                override fun openLeases(): Opened<LeaseStore> = Opened.of(InMemoryLeaseStore(config.clock))
                override fun openLedger(): Opened<FailureLedger> = Opened.of(InMemoryFailureLedger())
                override fun openReservations(): Opened<ReservationStore> = Opened.of(InMemoryReservationStore())
                override fun openLog(context: String, partitions: Int): Opened<EventLog> =
                    Opened.of(InMemoryEventLog(partitions, context))
                override fun openSnapshots(context: String): Opened<SnapshotStore> =
                    Opened.of(InMemorySnapshotStore())
                override fun openTimers(context: String, partitions: Int): Opened<TimerStore> =
                    Opened.of(InMemoryTimerStore())
            }
        }
    }

    private fun localNode(listener: (ServiceNode.Step) -> Unit = {}): ServiceNode {
        val dependencies = Dependencies.of(DecidedCommands())
        val providers = listOf(BankModels())
        return ServiceNode(
            service = "bank-service",
            node = "node-1",
            address = "127.0.0.1:1",
            models = ServiceNode.models(dependencies, providers),
            manifest = ManifestLoader(javaClass.classLoader, WowJson.mapper).load("bank-service"),
            backends = memoryHostBackends(2).factory,
            channel = ClusterChannel { _, _ -> error("A single node forwards nothing.") },
            options = ServiceNodeOptions(routing = Routing.LOCAL),
            listener = listener,
        )
    }

    private fun liveNonDaemonThreads(): Map<Long, String> =
        Thread.getAllStackTraces().keys
            .filter { !it.isDaemon && it.isAlive }
            .associate { it.threadId() to it.name }

    @Test
    fun `failed BackendsLifecycle start tears down unstarted ServiceNode and RoutesScope with no non-daemon threads`() {
        val captured = AtomicReference<CapturedBeans>()
        val before = liveNonDaemonThreads()
        val failure = assertThrows<ApplicationContextException> {
            SpringApplicationBuilder(
                HostTestApp::class.java,
                HostClickHouseSinkTest.PublishingManifest::class.java,
                FailingSchemaStoreConfiguration::class.java,
            )
                .initializers({ context ->
                    context.addBeanFactoryPostProcessor { factory ->
                        factory.addBeanPostProcessor(
                            object : BeanPostProcessor {
                                override fun postProcessAfterInitialization(bean: Any, beanName: String): Any {
                                    if (bean is CapturedBeans) captured.set(bean)
                                    return bean
                                }
                            },
                        )
                    }
                })
                .properties(failingBackendsProperties)
                .run()
        }
        failure.cause.assert().isInstanceOf(MongoOperationTimeoutException::class.java)
        val beans = checkNotNull(captured.get())
        val node = checkNotNull(beans.node.get())
        val routes = checkNotNull(beans.routes.get())
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        routes.scope.isActive.assert().isFalse()
        checkNotNull(beans.queries.get()).streams.closed.assert().isTrue()
        // The node stops before what it was built over is closed.
        beans.destroyed.assert()
            .containsSubsequence("wowServiceNodeLifecycle", "wowServiceNode", "wowClusterChannel")
            .containsSubsequence("wowServiceNodeLifecycle", "wowServiceNode", "wowBackends")
        // Spring only logs a destroy method it cannot call: the clients themselves say they were shut down.
        beans.httpClients.keys.assert().contains("wowInternalHttpClient", "wowPeerHttpClient")
        beans.httpClients.forEach { (name, client) ->
            client.awaitTermination(Duration.ofSeconds(10)).assert().describedAs("$name terminated").isTrue()
        }
        val leaked = liveNonDaemonThreads().filterKeys { it !in before }
        leaked.assert()
            .describedAs("Non-daemon threads survived failed BackendsLifecycle.start(): $leaked")
            .isEmpty()
    }

    @Test
    fun `stopping a node that never started closes it and does not report the application not ready`() {
        val node = localNode()
        val events = CopyOnWriteArrayList<Any>()
        val lifecycle = ServiceNodeLifecycle(node, ApplicationEventPublisher { events += it }) { null }

        lifecycle.stop()

        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        events.assert().isEmpty()
    }

    @Test
    fun `destroying the bean does not wait for a stop that hangs past its phase`() {
        val release = CountDownLatch(1)
        val node = localNode { release.await() }
        val lifecycle = ServiceNodeLifecycle(node, ApplicationEventPublisher { }) { null }
        lifecycle.start()
        val stopped = CountDownLatch(1)
        lifecycle.stop { stopped.countDown() }
        try {
            // What Spring does once the phase's timeout passed: it destroys the bean, the stop still under way.
            val destroyed = CountDownLatch(1)
            thread(isDaemon = true) {
                lifecycle.stop()
                destroyed.countDown()
            }
            destroyed.await(10, TimeUnit.SECONDS).assert().isTrue()
            stopped.count.assert().isEqualTo(1L)
        } finally {
            release.countDown()
        }
        stopped.await(30, TimeUnit.SECONDS).assert().isTrue()
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
    }

    @Test
    fun `ServiceNodeLifecycle stop with callback runs on a daemon thread`() {
        val node = localNode()
        val lifecycle = ServiceNodeLifecycle(node, ApplicationEventPublisher { }) { null }
        lifecycle.start()
        val stopThreadDaemon = AtomicBoolean(false)
        val stopThreadName = AtomicReference<String>()
        val done = CountDownLatch(1)

        lifecycle.stop {
            stopThreadDaemon.set(Thread.currentThread().isDaemon)
            stopThreadName.set(Thread.currentThread().name)
            done.countDown()
        }

        done.await(30, TimeUnit.SECONDS).assert().isTrue()
        stopThreadName.get().assert().startsWith("wow-node-stop-")
        stopThreadDaemon.get().assert()
            .describedAs("wow-node-stop thread must be daemon so a hung stop cannot wedge JVM exit")
            .isTrue()
    }

    @Test
    fun `closing the context does not wait for an open exchange on wowInternalHttpClient or wowPeerHttpClient`() {
        val accepted = CountDownLatch(2)
        val openSockets = CopyOnWriteArrayList<Socket>()
        ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { server ->
            val acceptor = thread(isDaemon = true, name = "silent-http-server") {
                repeat(2) {
                    runCatching {
                        val socket = server.accept()
                        openSockets += socket
                        accepted.countDown()
                    }
                }
            }
            val context = SpringApplicationBuilder(HostTestApp::class.java)
                .properties(hostProperties + ("wow.log.partitions" to "1"))
                .run()
            try {
                val internalClient = context.getBean(WowAutoConfiguration.INTERNAL_HTTP_CLIENT, HttpClient::class.java)
                val peerClient = context.getBean(WowAutoConfiguration.PEER_HTTP_CLIENT, HttpClient::class.java)
                val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.localPort}/hang"))
                    .timeout(Duration.ofSeconds(60))
                    .GET()
                    .build()
                val internalExchange = internalClient.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                val peerExchange = peerClient.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                accepted.await(10, TimeUnit.SECONDS).assert()
                    .describedAs("Both HTTP exchanges reached the silent server before context close")
                    .isTrue()

                val closed = CountDownLatch(1)
                thread(isDaemon = true, name = "context-close-shutdown-now") {
                    context.close()
                    closed.countDown()
                }
                closed.await(15, TimeUnit.SECONDS).assert()
                    .describedAs("context.close() must abort open exchanges via shutdownNow() instead of waiting 60s")
                    .isTrue()
                internalClient.awaitTermination(Duration.ofSeconds(5)).assert().isTrue()
                peerClient.awaitTermination(Duration.ofSeconds(5)).assert().isTrue()
                assertThrows<ExecutionException> { internalExchange.get(5, TimeUnit.SECONDS) }
                assertThrows<ExecutionException> { peerExchange.get(5, TimeUnit.SECONDS) }
            } finally {
                openSockets.forEach { runCatching { it.close() } }
                runCatching { server.close() }
                if (context.isActive) {
                    context.close()
                }
                acceptor.join(1_000)
            }
        }
    }

    @Test
    fun `failed BackendsLifecycle start exits a child JVM non-zero promptly`() {
        val (exited, exitCode, output) = runChildJvm(FailedBackendsChildMain::class.java.name, timeoutSeconds = 60)
        exited.assert()
            .describedAs("Child JVM must exit promptly when BackendsLifecycle.start() fails; output:\n$output")
            .isTrue()
        exitCode.assert()
            .describedAs("Child JVM must exit non-zero on startup failure; output:\n$output")
            .isNotEqualTo(0)
        output.assert()
            .describedAs("Child JVM must fail in BackendsLifecycle.start(); output:\n$output")
            .contains("Simulated transient timeout during createSchemas")
    }

    @Test
    fun `hung ServiceNodeLifecycle stop does not prevent a child JVM from exiting`() {
        val (exited, exitCode, output) = runChildJvm(HungNodeStopChildMain::class.java.name, timeoutSeconds = 30)
        exited.assert()
            .describedAs("Child JVM wedged on non-daemon wow-node-stop thread; output:\n$output")
            .isTrue()
        exitCode.assert()
            .describedAs("Child JVM should exit 0 once main returns; output:\n$output")
            .isEqualTo(0)
    }

    private fun runChildJvm(mainClass: String, timeoutSeconds: Long): Triple<Boolean, Int, String> {
        val log = Files.createTempFile("wow-child-", ".log").toFile()
        val argsFile = Files.createTempFile("wow-child-cp-", ".args").toFile()
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        argsFile.writeText("-cp\n\"$classpath\"\n")
        val process = ProcessBuilder(javaBin, "@${argsFile.absolutePath}", mainClass)
            .redirectErrorStream(true)
            .redirectOutput(log)
            .start()
        try {
            val exited = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!exited) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
            val output = runCatching { log.readText() }.getOrDefault("")
            return Triple(exited, if (exited) process.exitValue() else -1, output)
        } finally {
            process.destroyForcibly()
            runCatching { log.delete() }
            runCatching { argsFile.delete() }
        }
    }

    object FailedBackendsChildMain {
        @JvmStatic
        fun main(args: Array<String>) {
            SpringApplicationBuilder(
                HostTestApp::class.java,
                HostClickHouseSinkTest.PublishingManifest::class.java,
                FailingSchemaStoreConfiguration::class.java,
            )
                .properties(failingBackendsProperties + ("logging.level.root" to "ERROR"))
                .run()
        }
    }

    object HungNodeStopChildMain {
        @JvmStatic
        fun main(args: Array<String>) {
            val enteredStop = CountDownLatch(1)
            val dependencies = Dependencies.of(DecidedCommands())
            val providers = listOf(BankModels())
            val node = ServiceNode(
                service = "bank-service",
                node = "node-1",
                address = "127.0.0.1:1",
                models = ServiceNode.models(dependencies, providers),
                manifest = ManifestLoader(HungNodeStopChildMain::class.java.classLoader, WowJson.mapper)
                    .load("bank-service"),
                backends = memoryHostBackends(2).factory,
                channel = ClusterChannel { _, _ -> error("A single node forwards nothing.") },
                options = ServiceNodeOptions(routing = Routing.LOCAL),
                listener = {
                    enteredStop.countDown()
                    CountDownLatch(1).await()
                },
            )
            val lifecycle = ServiceNodeLifecycle(node, ApplicationEventPublisher { }) { null }
            lifecycle.start()
            lifecycle.stop { }
            check(enteredStop.await(10, TimeUnit.SECONDS)) { "wow-node-stop thread did not enter node.stop()." }
            // main() returns naturally without System.exit: a non-daemon stop thread would wedge the JVM here.
        }
    }

    companion object {
        private val failingBackendsProperties: Map<String, Any> = hostProperties + mapOf(
            "wow.log.partitions" to "1",
            "wow.backend" to "failing-schema",
            "spring.mongodb.uri" to "mongodb://127.0.0.1:1/wow?serverSelectionTimeoutMS=200&connectTimeoutMS=200",
            "wow.clickhouse.endpoint" to "http://127.0.0.1:18123",
            "wow.clickhouse.sink.enabled" to "true",
            "wow.clickhouse.ddl" to "none",
            "wow.kafka.bootstrap-servers" to "127.0.0.1:19092",
            "wow.ops.webhook.url" to "http://127.0.0.1:18080/hook",
            "wow.http.ops.enabled" to "true",
        )
    }
}
