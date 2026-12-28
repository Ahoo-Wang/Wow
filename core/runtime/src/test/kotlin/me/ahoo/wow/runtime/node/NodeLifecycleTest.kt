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

package me.ahoo.wow.runtime.node

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.access.AccessWalking
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.ClusterOptions
import me.ahoo.wow.runtime.cluster.Deposit
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.PartitionOwnership
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.health.NodeFatal
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.log.PartitionAppendQueue
import me.ahoo.wow.runtime.snapshot.SnapshotMaintenance
import me.ahoo.wow.runtime.timer.TimerLoop
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** The lifecycle of a node, as its facade drives it: once each, in order, the first failure thrown at the end. */
class NodeLifecycleTest {
    private val steps = CopyOnWriteArrayList<ServiceNode.Step>()

    private fun node(backends: BackendFactory = InMemoryBackends(), address: String? = "node-1.internal:9090") =
        ServiceNode(
            NODE_SERVICE,
            "node-1",
            address,
            listOf(accountModel(BANK)),
            accountsManifest(BANK),
            backends,
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
            listener = { steps += it },
            contracts = ContractDirectory(accountsManifest(BANK)),
        )

    @Test
    fun `a node never started closes what it was built with when it stops, and refuses commands from then on`(): Unit =
        runBlocking {
            val backends = InMemoryBackends()
            val node = node(backends)
            node.stop()
            node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
            // It joined nothing to hand off; it closes its gateway, executors and logs in order.
            steps.assert().containsExactly(*(ServiceNode.Step.entries - ServiceNode.Step.HANDED_OFF).toTypedArray())
            val refused = node.gateway.execute(
                ServerCommandRequest(
                    context = BANK,
                    aggregate = "account",
                    command = "Deposit",
                    body = CommandBody.of("""{"amount":7}"""),
                    caller = Caller("t"),
                    aggregateId = "a-1",
                    wait = WaitPlan.COMMITTED,
                ),
            )
            refused.status.assert().isEqualTo(CommandResult.Status.FAILED)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.NODE_CLOSING)
            backends.opened.getValue(BANK).log.read(refused.ref).toList().assert().isEmpty()
            // The executor refuses too, and stopping again does nothing.
            val bank = node.context(BANK)
            val model = bank.models.first()
            bank.coordinator.executeHere(model, Command("c-1", "r-1", model.type.ref("t", "a-2"), Deposit()), null)
                .committed.error!!.code.assert().isEqualTo(FrameworkCodes.NODE_CLOSING)
            steps.clear()
            node.stop()
            steps.assert().isEmpty()
            assertThrows<IllegalStateException> { runBlocking { node.start() } }
        }

    @Test
    fun `a started node runs every step of its stop once, however often it is stopped`(): Unit = runBlocking {
        val node = node()
        node.start()
        node.isReady.assert().isTrue()
        node.stop()
        node.stop()
        steps.assert().containsExactly(*ServiceNode.Step.entries.toTypedArray())
        node.isReady.assert().isFalse()
    }

    @Test
    fun `a step that fails does not stop the next ones, and the stop throws its failure`(): Unit = runBlocking {
        val inMemory = InMemoryBackends()
        val leaving = object : LeaseStore by InMemoryLeaseStore() {
            override suspend fun leave(service: String, node: String, membership: String): Unit =
                error("The lease store is down.")
        }
        val node = node({ context -> inMemory.backends(context).copyWith(leases = leaving) })
        node.start()
        assertThrows<IllegalStateException> { runBlocking { node.stop() } }
            .message.assert().isEqualTo("The lease store is down.")
        steps.assert().containsExactly(*ServiceNode.Step.entries.toTypedArray())
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
    }

    @Test
    fun `a node is a member of its access walks before it takes a partition, so before it accepts commands`(): Unit =
        runBlocking {
            val inMemory = InMemoryBackends()
            val calls = CopyOnWriteArrayList<String>()
            val leases = InMemoryLeaseStore()
            val recording = object : LeaseStore by leases {
                override suspend fun heartbeat(
                    service: String,
                    node: String,
                    address: String,
                    ttl: Duration,
                    groups: Set<String>,
                    membership: String,
                ): Member = leases.heartbeat(service, node, address, ttl, groups, membership)
                    .also { calls += "member $service $membership" }

                override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? =
                    leases.acquire(group, partition, owner, ttl).also { calls += "acquire $group" }
            }
            val node = node({ context -> inMemory.backends(context).copyWith(leases = recording) })
            node.start()
            val entered = calls.indexOfFirst { it.startsWith("member ") && it.endsWith("#model") }
            val acquired = calls.indexOfFirst { it.startsWith("acquire ") }
            entered.assert().isNotNegative()
            acquired.assert().isGreaterThan(entered)
            node.stop()
        }

    @Test
    fun `an address is bound once, before the node starts`(): Unit = runBlocking {
        val node = node(address = null)
        node.hasAddress.assert().isFalse()
        assertThrows<IllegalStateException> { runBlocking { node.start() } }
        node.bind("node-1.internal:9091")
        node.address.assert().isEqualTo("node-1.internal:9091")
        assertThrows<IllegalStateException> { node.bind("node-1.internal:9092") }
        node.start()
        assertThrows<IllegalStateException> { node.bind("node-1.internal:9093") }
        node.stop()
    }

    @Test
    fun `stop unregisters the fatal listener and cancels every scope of a new node (#8336, #11539)`(): Unit =
        runBlocking {
            val node = node()
            // NodeLifecycle registers its fatal listener and opens its scopes on construction, until stop().
            node.fatals.listenerCount.assert().isEqualTo(1)
            node.activeScopes.assert().containsExactlyInAnyOrder("undo", "decisions", "background", "step-out")

            node.stop()

            node.fatals.listenerCount.assert().isEqualTo(0)
            node.activeScopes.assert().isEmpty()
            node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        }

    @Test
    fun `stop cancels every scope of a node that ran (#11539)`(): Unit = runBlocking {
        val node = node()
        node.start()

        node.stop()

        node.fatals.listenerCount.assert().isEqualTo(0)
        node.activeScopes.assert().isEmpty()
    }

    @Test
    fun `EXECUTORS_CLOSED isolates failures across contexts and suppresses secondary failures (#8336)`(): Unit =
        runBlocking {
            val bankCoordinatorFailed = IllegalStateException("bank coordinator failed")
            val bankExecutorFailed = IllegalStateException("bank executor failed")
            val bank = mockedContext(
                coordinator = mockk<WaitCoordinator>(relaxed = true) {
                    every { close() } throws bankCoordinatorFailed
                },
                executor = mockk<Executor>(relaxed = true) {
                    coEvery { close(any()) } throws bankExecutorFailed
                },
            )
            val ledgerCoordinator = mockk<WaitCoordinator>(relaxed = true)
            val ledgerExecutor = mockk<Executor>(relaxed = true)
            val ledger = mockedContext(coordinator = ledgerCoordinator, executor = ledgerExecutor)
            val lifecycle = mockedLifecycle(linkedMapOf(BANK to bank, LEDGER to ledger))

            val thrown = assertThrows<IllegalStateException> { runBlocking { lifecycle.stop() } }

            thrown.assert().isSameAs(bankCoordinatorFailed)
            thrown.suppressedExceptions.assert().containsExactly(bankExecutorFailed)
            coVerify(exactly = 1) { ledgerCoordinator.close() }
            coVerify(exactly = 1) { ledgerExecutor.close(any()) }
            lifecycle.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        }

    @Test
    fun `LOGS_CLOSED isolates failures across contexts and suppresses secondary failures (#8336)`(): Unit =
        runBlocking {
            val bankLogFailed = IllegalStateException("bank log failed")
            val ledgerLogFailed = IllegalStateException("ledger log failed")
            val bank = mockedContext(
                log = mockk<PartitionAppendQueue>(relaxed = true) {
                    coEvery { close() } throws bankLogFailed
                },
            )
            val ledger = mockedContext(
                log = mockk<PartitionAppendQueue>(relaxed = true) {
                    coEvery { close() } throws ledgerLogFailed
                },
            )
            val shippingLog = mockk<PartitionAppendQueue>(relaxed = true)
            val shipping = mockedContext(log = shippingLog)
            val lifecycle = mockedLifecycle(linkedMapOf(BANK to bank, LEDGER to ledger, SHIPPING to shipping))

            val thrown = assertThrows<IllegalStateException> { runBlocking { lifecycle.stop() } }

            thrown.assert().isSameAs(bankLogFailed)
            thrown.suppressedExceptions.assert().containsExactly(ledgerLogFailed)
            coVerify(exactly = 1) { shippingLog.close() }
            lifecycle.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        }

    @Test
    fun `stepOut should leave snapshots and access walks when ownership throws Error (#10056)`(): Unit = runBlocking {
        val ownership = mockk<PartitionOwnership>(relaxed = true) {
            coEvery { stepOut(any()) } throws OutOfMemoryError("second oom")
        }
        val snapshots = mockk<SnapshotMaintenance>(relaxed = true)
        val walks = mockk<AccessWalking>(relaxed = true)
        val bank = mockedContext(ownership = ownership, snapshotMaintenance = snapshots, accessWalking = walks)
        val lifecycle = mockedLifecycle(linkedMapOf(BANK to bank))
        lifecycle.start(standby = true)

        val fatal = NodeFatal(Component.SUBSCRIPTION, BANK, 0, "java.lang.OutOfMemoryError", 0L)
        withContext(CoroutineExceptionHandler { _, _ -> }) {
            lifecycle.stepOut(fatal)
        }

        coVerify(exactly = 1) { snapshots.stop() }
        coVerify(exactly = 1) { walks.stop() }
        lifecycle.stop()
    }

    @Test
    fun `stepOut quietly should pass a step's cancellation and stop on the bound's (#10056)`(): Unit = runBlocking {
        val ownSnapshots = mockk<SnapshotMaintenance>(relaxed = true) {
            coEvery { stop() } throws CancellationException("snapshot store timed out") andThen Unit
        }
        val ownWalks = mockk<AccessWalking>(relaxed = true)
        val ownLifecycle = mockedLifecycle(
            linkedMapOf(BANK to mockedContext(snapshotMaintenance = ownSnapshots, accessWalking = ownWalks)),
        )
        ownLifecycle.start(standby = true)
        val fatal = NodeFatal(Component.SUBSCRIPTION, BANK, 0, "java.lang.OutOfMemoryError", 0L)
        ownLifecycle.stepOut(fatal)
        coVerify(exactly = 1) { ownWalks.stop() }
        ownLifecycle.stop()

        val releaseHanging = CompletableDeferred<Unit>()
        val hangingSnapshots = mockk<SnapshotMaintenance>(relaxed = true) {
            coEvery { stop() } coAnswers { releaseHanging.await() }
        }
        val skippedWalks = mockk<AccessWalking>(relaxed = true)
        val bounded = fastNodeOptions().copyWith(
            cluster = ClusterOptions(
                leaseTtl = 30.milliseconds,
                renewInterval = 10.milliseconds,
                memberTtl = 30.milliseconds,
                heartbeatInterval = 10.milliseconds,
                reconcileInterval = 10.milliseconds,
                routeRefreshInterval = 10.milliseconds,
                drainTimeout = 20.milliseconds,
                reconcileTimeout = 50.milliseconds,
            ),
        )
        val boundedContext = mockedContext(snapshotMaintenance = hangingSnapshots, accessWalking = skippedWalks)
        val boundedLifecycle = mockedLifecycle(linkedMapOf(BANK to boundedContext), options = bounded)
        boundedLifecycle.start(standby = true)
        boundedLifecycle.stepOut(fatal)
        coVerify(exactly = 1) { hangingSnapshots.stop() }
        coVerify(exactly = 0) { skippedWalks.stop() }
        releaseHanging.complete(Unit)
        boundedLifecycle.stop()
    }

    @Test
    fun `failed stop steps should emit NodeStepFailed NODE_STOP with class name only and still throw first failure`():
        Unit = runBlocking {
        val secret = "secret-stop-dsn-1122"
        val failingOwnership = mockk<PartitionOwnership>(relaxed = true) {
            coEvery { stop() } throws IllegalStateException("handoff failed: $secret")
        }
        val cancellingLog = mockk<PartitionAppendQueue>(relaxed = true) {
            coEvery { close() } throws CancellationException("log close cancelled: $secret")
        }
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val lifecycle = mockedLifecycle(
            linkedMapOf(BANK to mockedContext(ownership = failingOwnership, log = cancellingLog)),
            observer = recording(observed),
        )
        lifecycle.start(standby = true)

        assertThrows<IllegalStateException> { lifecycle.stop() }

        val failures = observed.filterIsInstance<NodeStepFailed>()
        failures.assert().containsExactly(
            NodeStepFailed(
                NodeStepFailed.Step.NODE_STOP,
                ServiceNode.Step.HANDED_OFF.name,
                IllegalStateException::class.java.name,
            ),
            NodeStepFailed(
                NodeStepFailed.Step.NODE_STOP,
                ServiceNode.Step.LOGS_CLOSED.name,
                CancellationException::class.java.name,
            ),
        )
        failures.forEach { event ->
            event.error.assert().doesNotContain(secret)
            event.toString().assert().doesNotContain(secret)
        }
    }

    @Test
    fun `a listener that throws should fail its step, which the later steps run past and the stop throws`(): Unit =
        runBlocking {
            val secret = "secret-listener-token-3344"
            val listenerFailed = IllegalArgumentException("listener failed: $secret")
            val observed = CopyOnWriteArrayList<ObservedEvent>()
            val log = mockk<PartitionAppendQueue>(relaxed = true)
            val lifecycle = mockedLifecycle(
                linkedMapOf(BANK to mockedContext(log = log)),
                observer = recording(observed),
                listener = { step ->
                    steps += step
                    if (step == ServiceNode.Step.HANDED_OFF) throw listenerFailed
                },
            )
            lifecycle.start(standby = true)

            assertThrows<IllegalArgumentException> { lifecycle.stop() }.assert().isSameAs(listenerFailed)

            steps.assert().containsExactly(*ServiceNode.Step.entries.toTypedArray())
            coVerify(exactly = 1) { log.close() }
            lifecycle.state.assert().isEqualTo(ServiceNode.State.STOPPED)
            val failure = observed.filterIsInstance<NodeStepFailed>().single()
            failure.assert().isEqualTo(
                NodeStepFailed(
                    NodeStepFailed.Step.NODE_STOP,
                    ServiceNode.Step.HANDED_OFF.name,
                    IllegalArgumentException::class.java.name,
                ),
            )
            failure.toString().assert().doesNotContain(secret)
        }

    @Test
    fun `a listener that ends with a cancellation of its own should fail its step, not cancel the stop`(): Unit =
        runBlocking {
            val listenerCancelled = CancellationException("listener timed out")
            val observed = CopyOnWriteArrayList<ObservedEvent>()
            val lifecycle = mockedLifecycle(
                linkedMapOf(BANK to mockedContext()),
                observer = recording(observed),
                listener = { step ->
                    steps += step
                    if (step == ServiceNode.Step.WAITS_ENDED) throw listenerCancelled
                },
            )
            lifecycle.start(standby = true)

            val thrown = assertThrows<IllegalStateException> { lifecycle.stop() }

            // Thrown as it is, a caller not cancelled would read it as its own cancellation.
            thrown.assert().isNotInstanceOf(CancellationException::class.java)
            thrown.cause.assert().isSameAs(listenerCancelled)
            steps.assert().containsExactly(*ServiceNode.Step.entries.toTypedArray())
            lifecycle.state.assert().isEqualTo(ServiceNode.State.STOPPED)
            observed.filterIsInstance<NodeStepFailed>().assert().containsExactly(
                NodeStepFailed(
                    NodeStepFailed.Step.NODE_STOP,
                    ServiceNode.Step.WAITS_ENDED.name,
                    CancellationException::class.java.name,
                ),
            )
        }

    private fun recording(events: MutableList<ObservedEvent>) = object : Observer {
        override fun observed(event: ObservedEvent) {
            events += event
        }
    }

    private fun mockedContext(
        coordinator: WaitCoordinator = mockk(relaxed = true),
        executor: Executor = mockk(relaxed = true),
        log: PartitionAppendQueue = mockk(relaxed = true),
        ownership: PartitionOwnership = mockk(relaxed = true),
        snapshotMaintenance: SnapshotMaintenance? = null,
        accessWalking: AccessWalking? = null,
    ): ContextNode = mockk(relaxed = true) {
        every { this@mockk.context } returns BANK
        every { this@mockk.coordinator } returns coordinator
        every { this@mockk.executor } returns executor
        every { this@mockk.log } returns log
        every { this@mockk.ownership } returns ownership
        every { this@mockk.snapshotMaintenance } returns snapshotMaintenance
        every { this@mockk.accessWalking } returns accessWalking
        every { this@mockk.backends } returns mockk(relaxed = true) {
            every { stores } returns mockk(relaxed = true) {
                every { all } returns emptySet()
            }
        }
    }

    private fun mockedLifecycle(
        contexts: Map<String, ContextNode>,
        options: ServiceNodeOptions = fastNodeOptions(),
        observer: Observer = Observer.NONE,
        listener: (ServiceNode.Step) -> Unit = { steps += it },
    ): NodeLifecycle {
        val fatals = NodeFatals("node-1")
        val assembly = mockk<NodeAssembly>(relaxed = true) {
            every { service } returns NODE_SERVICE
            every { node } returns "node-1"
            every { hasAddress } returns true
            every { topics } returns null
            every { ledgerPublisher } returns null
            every { intakes } returns emptyMap()
            every { commandTopics } returns
                CommandTopics("node-1", null, { false }, Observer.NONE, Clock.systemUTC())
            every { topicSubscriptions } returns emptyMap()
            every { applicationSubscriptions } returns contexts.values.associateWith { emptyList() }
            every { this@mockk.options } returns options
            every { this@mockk.fatals } returns fatals
            every { this@mockk.contexts } returns contexts
            every { this@mockk.observer } returns observer
            every { waits } returns WaitRegistry()
            every { timerLoop } returns mockk<TimerLoop>(relaxed = true)
        }
        return NodeLifecycle(assembly, listener)
    }

    private companion object {
        const val BANK = "bank"
        const val LEDGER = "ledger"
        const val SHIPPING = "shipping"
    }
}
