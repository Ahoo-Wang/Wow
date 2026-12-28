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

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.ahoo.test.asserts.assert
import me.ahoo.wow.http.internal.InternalPort
import me.ahoo.wow.http.internal.InternalPortSettings
import me.ahoo.wow.http.internal.internalRoutes
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.manifest.ManifestLoader
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.Routing
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spring.boot.BankModels
import me.ahoo.wow.spring.boot.DecidedCommands
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.spring.boot.store.memoryHostBackends
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.availability.ApplicationAvailability
import org.springframework.boot.availability.AvailabilityChangeEvent
import org.springframework.boot.availability.AvailabilityState
import org.springframework.boot.availability.LivenessState
import org.springframework.boot.availability.ReadinessState
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.support.DefaultLifecycleProcessor
import org.springframework.mock.env.MockEnvironment
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/** The host's lifecycles outside a Spring context: what each start and stop does. */
class WowLifecyclesTest {
    private val events = CopyOnWriteArrayList<Any>()
    private val publisher = ApplicationEventPublisher { events += it }

    private fun node(
        address: String? = "127.0.0.1:1",
        observer: Observer = Observer.NONE,
        failModelLeaveSecret: String? = null,
    ): ServiceNode {
        val dependencies = Dependencies.of(DecidedCommands())
        val providers = listOf(BankModels())
        val baseFactory = memoryHostBackends(2).factory
        return ServiceNode(
            service = "bank-service",
            node = "node-1",
            address = address,
            models = ServiceNode.models(dependencies, providers),
            manifest = ManifestLoader(javaClass.classLoader, WowJson.mapper).load("bank-service"),
            backends = { context ->
                val base = baseFactory.backends(context)
                if (failModelLeaveSecret == null) {
                    base
                } else {
                    val failingLeases = object : LeaseStore by base.leases {
                        // The context's model membership has a name; the service's own, which the ownership leaves, none.
                        override suspend fun leave(service: String, node: String, membership: String) {
                            check(membership.isEmpty()) { "model leave failed: $failModelLeaveSecret" }
                            base.leases.leave(service, node, membership)
                        }
                    }
                    ContextBackends(
                        base.log,
                        base.checkpoints,
                        failingLeases,
                        base.ledger,
                        base.snapshots,
                        base.reservations,
                        base.timers,
                    )
                }
            },
            channel = ClusterChannel { _, _ -> error("A single node forwards nothing.") },
            options = ServiceNodeOptions(routing = Routing.LOCAL),
            observer = observer,
        )
    }

    private class Readiness(private val state: ReadinessState) : ApplicationAvailability {
        override fun <S : AvailabilityState> getState(type: Class<S>, defaultState: S): S = defaultState

        override fun <S : AvailabilityState> getState(type: Class<S>): S? = null

        override fun <S : AvailabilityState> getLastChangeEvent(type: Class<S>): AvailabilityChangeEvent<S>? = null

        override fun getReadinessState(): ReadinessState = state

        override fun getLivenessState(): LivenessState = LivenessState.CORRECT
    }

    @Test
    fun `the routes' scope should end what they still stream once the node and the internal port stopped`() {
        val routes = RoutesScope()
        val stream = routes.scope.launch { awaitCancellation() }
        routes.start()
        routes.isRunning.assert().isTrue()
        routes.phase.assert().isLessThan(
            WowLifecycles.INTERNAL_SERVER_PHASE
        ).isGreaterThan(WowLifecycles.BACKENDS_PHASE)

        routes.stop()

        routes.isRunning.assert().isFalse()
        stream.isCancelled.assert().isTrue()
        routes.scope.isActive.assert().isFalse()
    }

    @Test
    fun `stopping the node without a callback should report not ready and stop it`() {
        val node = node()
        val lifecycle = ServiceNodeLifecycle(node, publisher) { Readiness(ReadinessState.ACCEPTING_TRAFFIC) }
        lifecycle.start()
        lifecycle.isRunning.assert().isTrue()
        node.state.assert().isEqualTo(ServiceNode.State.RUNNING)

        lifecycle.stop()

        lifecycle.isRunning.assert().isFalse()
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        events.filterIsInstance<AvailabilityChangeEvent<*>>().single().state
            .assert().isEqualTo(ReadinessState.REFUSING_TRAFFIC)
    }

    @Test
    fun `a stop with a callback should not report not ready twice`() {
        val node = node()
        val lifecycle = ServiceNodeLifecycle(node, publisher) { Readiness(ReadinessState.REFUSING_TRAFFIC) }
        lifecycle.start()
        val stopped = CountDownLatch(1)

        lifecycle.stop { stopped.countDown() }

        stopped.await(30, TimeUnit.SECONDS).assert().isTrue()
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        events.assert().isEmpty()
    }

    @Test
    fun `async stop with a failing node step should still run callback and have emitted NODE_STOP`() {
        val secret = "secret-model-leave-9911"
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                observed += event
            }
        }
        val failingNode = node(observer = observer, failModelLeaveSecret = secret)
        val lifecycle = ServiceNodeLifecycle(failingNode, publisher) { Readiness(ReadinessState.REFUSING_TRAFFIC) }
        lifecycle.start()
        val stopped = CountDownLatch(1)

        lifecycle.stop { stopped.countDown() }

        stopped.await(30, TimeUnit.SECONDS).assert().isTrue()
        failingNode.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        val failures = observed.filterIsInstance<NodeStepFailed>()
        failures.assert().containsExactly(
            NodeStepFailed(
                NodeStepFailed.Step.NODE_STOP,
                ServiceNode.Step.HANDED_OFF.name,
                IllegalStateException::class.java.name,
            ),
        )
        failures.single().toString().assert().doesNotContain(secret)
    }

    @Test
    fun `the internal server should bind once and unbind`() {
        val node = node()
        val server = InternalPort.of(
            InternalPortSettings(0, "127.0.0.1"),
            internalRoutes(node.forwardHandler, node.waits)
        )
        val lifecycle = InternalServerLifecycle(server)
        lifecycle.start()
        lifecycle.start()
        lifecycle.isRunning.assert().isTrue()
        lifecycle.stop()
        lifecycle.isRunning.assert().isFalse()
        assertThrows<IllegalStateException> { server.boundPort }
    }

    @Test
    fun `a node without an address should learn the port the internal server is bound at`() {
        val node = node(address = null)
        node.hasAddress.assert().isFalse()
        val server = InternalPort.of(
            InternalPortSettings(0, "127.0.0.1"),
            internalRoutes(node.forwardHandler, node.waits)
        )
        val lifecycle = InternalServerLifecycle(server) { port -> node.bind("127.0.0.1:$port") }
        lifecycle.start()
        try {
            server.boundPort.assert().isNotEqualTo(0)
            node.address.assert().isEqualTo("127.0.0.1:${server.boundPort}")
        } finally {
            lifecycle.stop()
        }
    }

    @Test
    fun `the backends lifecycle should create the schemas once started`() {
        var created = 0
        val backends = HostBackends(null, listOf({ created++ })) { _, _ ->
            memoryHostBackends(1).factory.backends("bank")
        }
        val lifecycle = BackendsLifecycle(backends)
        lifecycle.start()
        created.assert().isEqualTo(1)
        lifecycle.isRunning.assert().isTrue()
        lifecycle.stop()
        lifecycle.isRunning.assert().isFalse()
    }

    @Test
    fun `the public server's graceful shutdown should be bounded by the longest wait and a margin (#6958)`() {
        GracefulShutdownBound.of(MockEnvironment()).bound.assert().isEqualTo(60.seconds + GracefulShutdownBound.MARGIN)
        GracefulShutdownBound.of(MockEnvironment().withProperty("wow.wait.max-timeout", "3s")).bound.assert()
            .isEqualTo(5.seconds)
        // A shorter phase the application sets is kept, for this phase as for the others.
        GracefulShutdownBound.of(
            MockEnvironment().withProperty("spring.lifecycle.timeout-per-shutdown-phase", "4s"),
        ).bound.assert().isEqualTo(4.seconds)
        // A wait setting that does not bind is the properties' bean's to refuse: the bound takes the default.
        GracefulShutdownBound.of(MockEnvironment().withProperty("wow.wait.max-timeout", "soon")).bound.assert()
            .isEqualTo(60.seconds + GracefulShutdownBound.MARGIN)
    }

    @Test
    fun `the bound should be the graceful shutdown's phase timeout, and leave other beans alone`() {
        val timeouts = HashMap<Int, Long>()
        val processor = object : DefaultLifecycleProcessor() {
            override fun setTimeoutForShutdownPhase(phase: Int, timeout: Long) {
                timeouts[phase] = timeout
                super.setTimeoutForShutdownPhase(phase, timeout)
            }
        }
        val bound = GracefulShutdownBound(5.seconds)
        bound.postProcessBeforeInitialization(processor, "lifecycleProcessor").assert().isSameAs(processor)
        timeouts.assert().isEqualTo(mapOf(WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE to 5_000L))
        val other = Any()
        bound.postProcessBeforeInitialization(other, "other").assert().isSameAs(other)
    }
}
