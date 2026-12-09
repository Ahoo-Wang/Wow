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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.Deposit
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.log.PartitionAppendQueue
import me.ahoo.wow.runtime.timer.TimerLoop
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration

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
            val entered = calls.indexOfFirst { it.startsWith("member ") && it.endsWith("#access") }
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
    fun `stop unregisters the fatal listener and cancels the stepping scope (#8336)`(): Unit = runBlocking {
        val node = node()
        // NodeLifecycle registers its fatal listener on construction and keeps stepping active until stop().
        node.fatals.listenerCount.assert().isEqualTo(1)
        node.isSteppingActive.assert().isTrue()

        node.stop()

        node.fatals.listenerCount.assert().isEqualTo(0)
        node.isSteppingActive.assert().isFalse()
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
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

    private fun mockedContext(
        coordinator: WaitCoordinator = mockk(relaxed = true),
        executor: Executor = mockk(relaxed = true),
        log: PartitionAppendQueue = mockk(relaxed = true),
    ): ContextNode = mockk(relaxed = true) {
        every { this@mockk.coordinator } returns coordinator
        every { this@mockk.executor } returns executor
        every { this@mockk.log } returns log
    }

    private fun mockedLifecycle(contexts: Map<String, ContextNode>): NodeLifecycle {
        val fatals = NodeFatals("node-1")
        val assembly = mockk<NodeAssembly>(relaxed = true) {
            every { service } returns NODE_SERVICE
            every { node } returns "node-1"
            every { options } returns fastNodeOptions()
            every { this@mockk.fatals } returns fatals
            every { this@mockk.contexts } returns contexts
            every { waits } returns WaitRegistry()
            every { timerLoop } returns mockk<TimerLoop>(relaxed = true)
        }
        return NodeLifecycle(assembly) { steps += it }
    }

    private companion object {
        const val BANK = "bank"
        const val LEDGER = "ledger"
        const val SHIPPING = "shipping"
    }
}
