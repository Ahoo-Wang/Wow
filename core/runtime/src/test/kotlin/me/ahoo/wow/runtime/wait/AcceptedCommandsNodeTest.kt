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

package me.ahoo.wow.runtime.wait

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.cluster.Deposit
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.accountModel
import me.ahoo.wow.runtime.node.accountsManifest
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Node, gateway, `ParkedOps`, and `NodeHealth` integration for detached `accepted` commands (#10414).
 */
class AcceptedCommandsNodeTest {
    private data class SecretPayload(val secret: String)
    private data class SecretRecorded(val secret: String)
    private class VaultState {
        val secrets = mutableListOf<String>()
    }

    private val vaultType = AggregateType("vault", "item")
    private val tier = AccessAttribute.single<VaultState, String>("tier", String::class.java)
    private val bankModel = accountModel("bank")

    private fun vaultModel(failAccess: () -> Boolean = { false }): AggregateModel<VaultState> =
        aggregate("vault", "item") {
            initial { VaultState() }
            decide<SecretPayload>(Creation.ALLOWED) { _, body -> Decision.events(SecretRecorded(body.secret)) }
            evolve<SecretRecorded> { secrets += it.secret }
            access(tier) { _ ->
                if (failAccess()) error("policy attribute down")
                "open"
            }
        }

    private fun ref(id: String): AggregateRef = vaultType.ref("(0)", id)

    private fun node(ledger: FailureLedger): ServiceNode = ServiceNode(
        NODE_SERVICE,
        "node-1",
        "node-1.internal:9090",
        listOf(bankModel),
        accountsManifest("bank"),
        BackendFactory {
            ContextBackends(
                log = InMemoryEventLog(partitions = 2),
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = ledger,
            )
        },
        LoopbackClusterChannel(),
    )

    private fun bankCommand(id: String, aggregateId: String = "acct-1"): Command<Deposit> = Command(
        id = id,
        requestId = "req-$id",
        ref = bankModel.type.ref("(0)", aggregateId),
        body = Deposit(10),
        wait = WaitPlan.ACCEPTED,
        caller = Caller.of("(0)", subject = "alice"),
    )

    private fun failedBankSettlement(command: Command<*>, code: String): Settlement = Settlement(
        CommandResult(
            commandId = command.id,
            requestId = command.requestId,
            correlationId = command.id,
            ref = command.ref,
            hop = Hop.committed("bank"),
            function = FunctionInfo(FunctionKind.COMMAND, "bank", "account", "Deposit"),
            status = CommandResult.Status.FAILED,
            error = ErrorInfo(code, "sensitive-msg"),
            signalTime = 1L,
        ),
    )

    private fun fastOptions(retryWindow: Duration = 60.milliseconds): AcceptedCommands.Options =
        AcceptedCommands.Options(
            retryWindow = retryWindow,
            initialBackoff = 5.milliseconds,
            maxBackoff = 20.milliseconds,
            maxRetrying = 64,
            maxWaitingForLedger = 64,
            ledgerInitialBackoff = 20.milliseconds,
            ledgerMaxBackoff = 50.milliseconds,
        )

    @Test
    fun `access policy that throws retries and commits on recovery`(): Unit = runBlocking {
        val failPolicy = AtomicBoolean(true)
        val governed = vaultModel { failPolicy.get() }
        val policy = accessPolicy(VaultState::class.java) {
            read { tier eq "open" }
            write { tier eq "open" }
        }
        val policies = WritePolicies.of(listOf(policy), listOf(governed))
        val log = InMemoryEventLog(partitions = 2)
        val ledger = InMemoryFailureLedger()
        val waits = WaitRegistry()
        val accepted = AcceptedCommands("vault", { SkipLedger(ledger, 2) }, options = fastOptions(5.seconds))
        val coordinator = WaitCoordinator(
            Executor(Kernel(log, policies = policies)),
            waits,
            SubscriptionDirectory.NONE,
            LocalSignalSender("n1", waits),
            Origin("svc", "n1"),
            accepted = accepted,
        )
        val gateway = CommandGateway(
            ModelRegistry(listOf(governed)),
            mapOf("vault" to coordinator),
            committed = CommittedRequests.of(log),
            policies = policies,
        )
        val req = ServerCommandRequest(
            context = "vault",
            aggregate = "item",
            command = "SecretPayload",
            body = CommandBody.Value(SecretPayload("recovered")),
            caller = Caller.of("(0)", subject = "alice"),
            aggregateId = "v-policy",
            requestId = "req-policy-1",
            wait = WaitPlan.ACCEPTED,
        )
        gateway.execute(req).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { accepted.stats().retrying == 1 }
        failPolicy.set(false)
        eventually { log.read(ref("v-policy")).toList().size == 1 }
        log.read(ref("v-policy")).toList().single().requestId.assert().isEqualTo("req-policy-1")
        ledger.parked(SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION), ref("v-policy")).assert().isNull()
        gateway.close(5.seconds)
    }

    @Test
    fun `access policy that stays throwing parks under wow commands accepted without leaking body`(): Unit =
        runBlocking {
            val governed = vaultModel { true }
            val policy = accessPolicy(VaultState::class.java) {
                read { tier eq "open" }
                write { tier eq "open" }
            }
            val policies = WritePolicies.of(listOf(policy), listOf(governed))
            val log = InMemoryEventLog(partitions = 2)
            val ledger = InMemoryFailureLedger()
            val waits = WaitRegistry()
            val accepted = AcceptedCommands("vault", { SkipLedger(ledger, 2) }, options = fastOptions(100.milliseconds))
            val coordinator = WaitCoordinator(
                Executor(Kernel(log, policies = policies)),
                waits,
                SubscriptionDirectory.NONE,
                LocalSignalSender("n1", waits),
                Origin("svc", "n1"),
                accepted = accepted,
            )
            val gateway = CommandGateway(
                ModelRegistry(listOf(governed)),
                mapOf("vault" to coordinator),
                committed = CommittedRequests.of(log),
                policies = policies,
            )
            val stuck = gateway.execute(
                ServerCommandRequest(
                    context = "vault",
                    aggregate = "item",
                    command = "SecretPayload",
                    body = CommandBody.Value(SecretPayload("stuck-secret")),
                    caller = Caller.of("(0)", subject = "alice"),
                    aggregateId = "v-stuck",
                    requestId = "req-policy-2",
                    wait = WaitPlan.ACCEPTED,
                ),
            )
            val sub = SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION)
            eventually { ledger.parked(sub, ref("v-stuck")) != null }
            val entry = ledger.parked(sub, ref("v-stuck"))!!
            entry.skipOnly.assert().isTrue()
            entry.reason.assert().contains(stuck.commandId).contains("req-policy-2")
                .contains(FrameworkCodes.COMMAND_FAILED).doesNotContain("stuck-secret")
            gateway.close(5.seconds)
        }

    @Test
    fun `ParkedOps lists, refuses retry without queuing a request, and skips wow commands accepted entries`(): Unit =
        runBlocking {
            val ledger = InMemoryFailureLedger()
            val node = node(ledger)
            node.start()
            try {
                val cmd = bankCommand("lost-ops-1")
                node.context("bank").accepted.run(bankModel, cmd) {
                    failedBankSettlement(cmd, FrameworkCodes.COMMAND_UNDECLARED_EVENT)
                }
                val sub = SubscriptionId("bank", AcceptedCommands.SUBSCRIPTION)
                val page = node.parked.list(sub)
                page.entries.size.assert().isEqualTo(1)
                val view = page.entries.single()
                view.entry.skipOnly.assert().isTrue()
                view.status.assert().isEqualTo(ParkedView.Status.UNRECOVERABLE)
                view.nextRetryAt.assert().isNull()

                node.parked.owns(sub, cmd.ref).assert().isTrue()
                node.parked.retry(sub, cmd.ref, view.entry.failedAt - 1).assert().isEqualTo(ParkedOps.Outcome.STALE)
                node.parked.retry(sub, cmd.ref, view.entry.failedAt).assert().isEqualTo(ParkedOps.Outcome.PARKED)
                ledger.parked(sub, cmd.ref)!!.request.assert().isNull()

                node.parked.skip(sub, cmd.ref, view.entry.failedAt - 1).assert().isEqualTo(ParkedOps.Outcome.STALE)
                node.parked.skip(sub, cmd.ref, view.entry.failedAt).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
                ledger.parked(sub, cmd.ref).assert().isNull()

                // A second detached command merged in the same millisecond advances failedAt so a stale skip is refused.
                val fixedClock = java.time.Clock.fixed(
                    java.time.Instant.ofEpochMilli(1_700_000_000_000L),
                    java.time.ZoneOffset.UTC,
                )
                val accepted = AcceptedCommands("bank", { SkipLedger(ledger, 2) }, clock = fixedClock)
                val first = bankCommand("same-ms-1", aggregateId = "acct-same-ms")
                val second = bankCommand("same-ms-2", aggregateId = "acct-same-ms")
                accepted.run(bankModel, first) {
                    failedBankSettlement(first, FrameworkCodes.COMMAND_UNDECLARED_EVENT)
                }
                val firstEntry = ledger.parked(sub, first.ref)!!
                accepted.run(bankModel, second) {
                    failedBankSettlement(second, FrameworkCodes.COMMAND_UNDECLARED_EVENT)
                }
                val merged = ledger.parked(sub, first.ref)!!
                merged.parkingId.assert().isNotEqualTo(firstEntry.parkingId)
                merged.failedAt.assert().isEqualTo(firstEntry.failedAt + 1)
                node.parked.skip(sub, first.ref, firstEntry.failedAt).assert().isEqualTo(ParkedOps.Outcome.STALE)
                ledger.parked(sub, first.ref)!!.reason.assert().contains("same-ms-2")
                node.parked.skip(sub, first.ref, merged.failedAt).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
                ledger.parked(sub, first.ref).assert().isNull()
            } finally {
                node.stop()
            }
        }

    @Test
    fun `ledger outage buffers in memory, degrades executor health, and flushes on recovery`(): Unit = runBlocking {
        val ledgerDown = AtomicBoolean(true)
        val backing = InMemoryFailureLedger()
        val flakyLedger = object : FailureLedger by backing {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                if (ledgerDown.get()) throw StorageUnavailableException("ledger down")
                return backing.replace(before, after)
            }
        }
        val node = node(flakyLedger)
        node.start()
        val health = NodeHealth(node, NodeSampler(node))
        try {
            health.health().component(NodeHealth.EXECUTOR)!!.status.assert().isEqualTo(HealthStatus.UP)

            val nodeCmd = bankCommand("node-buf-1", aggregateId = "acct-health")
            val nodeJob = launch(Dispatchers.Default) {
                node.context("bank").accepted.run(bankModel, nodeCmd) {
                    failedBankSettlement(nodeCmd, FrameworkCodes.COMMAND_UNDECLARED_EVENT)
                }
            }
            eventually { node.context("bank").accepted.stats().waitingForLedger == 1 }
            val degradedExecutor = health.health().component(NodeHealth.EXECUTOR)!!
            degradedExecutor.status.assert().isEqualTo(HealthStatus.DEGRADED)
            @Suppress("UNCHECKED_CAST")
            val bankDetails = (degradedExecutor.details["contexts"] as Map<String, Map<String, Any>>)["bank"]!!
            bankDetails["accepted"].assert().isEqualTo(
                mapOf<String, Any>("retrying" to 0, "waitingForLedger" to 1, "overflow" to 0L),
            )
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)

            ledgerDown.set(false)
            withTimeout(5.seconds) { nodeJob.join() }
            val bankSub = SubscriptionId("bank", AcceptedCommands.SUBSCRIPTION)
            backing.parked(bankSub, nodeCmd.ref)!!.reason.assert().contains("node-buf-1")
            health.health().component(NodeHealth.EXECUTOR)!!.status.assert().isEqualTo(HealthStatus.UP)
        } finally {
            health.close()
            node.stop()
        }
    }

    @Test
    fun `ledger buffer overflow keeps executor health DEGRADED after buffered entries flush`(): Unit = runBlocking {
        val ledgerDown = AtomicBoolean(true)
        val backing = InMemoryFailureLedger()
        val flakyLedger = object : FailureLedger by backing {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                if (ledgerDown.get()) throw StorageUnavailableException("ledger down")
                return backing.replace(before, after)
            }
        }
        val node = node(flakyLedger)
        node.start()
        val health = NodeHealth(node, NodeSampler(node))
        try {
            val accepted = node.context("bank").accepted
            val fillers = List(AcceptedCommands.DEFAULT_MAX_WAITING) { i ->
                val c = bankCommand("ovf-$i", aggregateId = "acct-ovf-$i")
                launch(Dispatchers.Default) {
                    accepted.run(bankModel, c) { failedBankSettlement(c, FrameworkCodes.COMMAND_UNDECLARED_EVENT) }
                }
            }
            eventually { accepted.stats().waitingForLedger == AcceptedCommands.DEFAULT_MAX_WAITING }
            val dropped = bankCommand("ovf-extra", aggregateId = "acct-ovf-extra")
            accepted.run(bankModel, dropped) { failedBankSettlement(dropped, FrameworkCodes.COMMAND_UNDECLARED_EVENT) }
            accepted.stats().overflow.assert().isEqualTo(1L)

            ledgerDown.set(false)
            withTimeout(10.seconds) { fillers.forEach { it.join() } }
            val executor = health.health().component(NodeHealth.EXECUTOR)!!
            executor.status.assert().isEqualTo(HealthStatus.DEGRADED)
            @Suppress("UNCHECKED_CAST")
            val bank = (executor.details["contexts"] as Map<String, Map<String, Any>>)["bank"]!!
            bank["accepted"].assert().isEqualTo(
                mapOf<String, Any>("retrying" to 0, "waitingForLedger" to 0, "overflow" to 1L),
            )
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)
        } finally {
            health.close()
            node.stop()
        }
    }

    @Test
    fun `closing gateway during retry backoff wakes promptly and parks in ledger while stores stay open`(): Unit =
        runBlocking {
            val ledger = InMemoryFailureLedger()
            val waits = WaitRegistry()
            val accepted = AcceptedCommands(
                "vault",
                { SkipLedger(ledger, 2) },
                options = AcceptedCommands.Options(
                    retryWindow = 60.seconds,
                    initialBackoff = 30.seconds,
                    maxBackoff = 30.seconds,
                ),
            )
            val model = vaultModel()
            val coordinator = WaitCoordinator(
                Executor(Kernel(InMemoryEventLog(partitions = 2))),
                waits,
                SubscriptionDirectory.NONE,
                LocalSignalSender("n1", waits),
                Origin("svc", "n1"),
                router = CommandRouter { _, _, _, _ -> throw StorageUnavailableException("outage") },
                accepted = accepted,
            )
            val gateway = CommandGateway(
                ModelRegistry(listOf(model)),
                mapOf("vault" to coordinator),
                committed = CommittedRequests.NONE,
                policies = WritePolicies.NONE,
            )
            val req = ServerCommandRequest(
                context = "vault",
                aggregate = "item",
                command = "SecretPayload",
                body = CommandBody.Value(SecretPayload("secret")),
                caller = Caller.of("(0)", subject = "alice"),
                aggregateId = "v-close",
                requestId = "req-close",
                wait = WaitPlan.ACCEPTED,
            )
            val acceptedResult = gateway.execute(req)
            eventually { accepted.stats().retrying == 1 }
            withTimeout(2.seconds) { gateway.close(2.seconds) }
            val entry = ledger.parked(SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION), ref("v-close"))!!
            entry.skipOnly.assert().isTrue()
            entry.reason.assert().contains(acceptedResult.commandId).contains("req-close")
        }
}
