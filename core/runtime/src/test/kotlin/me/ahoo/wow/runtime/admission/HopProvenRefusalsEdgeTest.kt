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

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.CommandTypes
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.InFlightLimit
import me.ahoo.wow.runtime.binding.DerivedCommands
import me.ahoo.wow.runtime.call.SagaCalls
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ClusterStream
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.cluster.ForwardEndpoint
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.PartitionOwnership
import me.ahoo.wow.runtime.cluster.PartitionedRouter
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.wait.HeldLog
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Edge-case regressions for #11185 and #11059:
 * - Call deadline propagation into `PartitionedRouter` / `ForwardCommand.deadline` / `Executor` lane queue (`F1`).
 * - Refused id-less creation voids permanently; addressed creation parks unvoided and succeeds on fix-and-retry (`F2`).
 * - Moving `CommandTransformer` target and `CommandTransformer` `RejectedException` stay at `ACCEPTED` (`F3`/`N2`).
 * - Oversized server-owned `requestId` settles `Known` without calling `voidRequest` (`F10`), plus unlocatable
 *   `RefusalProofs` and voided timer coverage.
 */
class HopProvenRefusalsEdgeTest {
    data class Reserve(val quantity: Int)
    data class Adjust(val delta: Int)
    data class LookupReserve(val quantity: Int)
    data class Reserved(val quantity: Int)
    class ItemState {
        var reserved: Int = 0
    }

    private val item = AggregateType("stock", "item")
    private val service = Caller(subject = "service:sales", service = true)

    private fun model(
        decided: MutableList<String> = CopyOnWriteArrayList(),
        mounted: Boolean = false,
    ) = aggregate<ItemState>("stock", "item") {
        initial { ItemState() }
        decide<Reserve>(Creation.ALLOWED) { _, body ->
            decided += command.id
            Decision.events(Reserved(body.quantity))
        }
        decide<Adjust> { _, body ->
            decided += command.id
            Decision.events(Reserved(body.delta))
        }
        if (mounted) mount<LookupReserve>()
        evolve<Reserved> { reserved += it.quantity }
    }

    private fun callRequest(
        id: String? = "i-1",
        command: String = "Reserve",
        requestId: String = "r-call-1",
        wait: WaitPlan = WaitPlan.COMMITTED.within(10.seconds),
    ): ServerCommandRequest = ServerCommandRequest.of(
        context = "stock",
        aggregate = "item",
        command = command,
        body = CommandBody.Bytes("""{"quantity":1}""".toByteArray()),
        aggregateId = id,
        caller = service,
        requestId = requestId,
        wait = wait,
    ).copyWith(
        call = CallContext(
            commandId = "call-$requestId",
            tenantId = "acme",
            scope = Scope("alice"),
            causation = Causation("root-1", "sales.order/acme/o-1@1"),
            operator = Operator("alice", "acme"),
            actingTenant = "acme",
        ),
    )

    private fun sagaCallsOf(result: CommandResult) = SagaCalls(
        CommandCaller { result },
        setOf("sales"),
        CommandTypes { _, type ->
            if (type == LookupReserve::class.java) "stock.item.LookupReserve" else "stock.item.Reserve"
        },
        null,
        "acme",
    )

    private suspend fun awaitOwnership(owner1: PartitionOwnership, owner2: PartitionOwnership) {
        val expected = Hrw.assignment(listOf("node-1", "node-2"), 4)
        eventually(15.seconds) {
            owner1.owned == Hrw.partitionsOf("node-1", listOf("node-1", "node-2"), 4) &&
                owner2.owned == Hrw.partitionsOf("node-2", listOf("node-1", "node-2"), 4) &&
                owner1.routes.owners.mapValues { it.value.node } == expected &&
                owner2.routes.owners.mapValues { it.value.node } == expected
        }
    }

    private fun gatedReserveChannel(
        loopback: LoopbackClusterChannel,
        entered: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>,
    ): ClusterChannel = object : ClusterChannel {
        override val answerGrace: Duration get() = loopback.answerGrace
        override fun isConnected(address: String): Boolean = loopback.isConnected(address)
        override suspend fun connect(address: String) = loopback.connect(address)
        override fun tryReserve(address: String): ClusterStream? = null
        override suspend fun reserve(address: String): ClusterStream {
            entered.complete(Unit)
            release.await()
            return loopback.reserve(address)
        }

        override suspend fun forward(address: String, request: ForwardCommand): ForwardReply =
            loopback.forward(address, request)
    }

    private fun gatewayOn(
        itemModel: me.ahoo.wow.kernel.AggregateModel<ItemState>,
        coordinator: WaitCoordinator,
        log: EventLog,
        validators: List<CommandValidator> = emptyList(),
    ) = CommandGateway(
        ModelRegistry(listOf(itemModel)),
        mapOf("stock" to coordinator),
        validators = validators,
        committed = CommittedRequests.of(log),
        policies = WritePolicies.NONE,
    )

    private fun coordinatorOn(
        log: EventLog,
        name: String,
        ownership: PartitionOwnership,
        channel: ClusterChannel,
    ): WaitCoordinator = WaitCoordinator(
        Executor(Kernel(log)),
        WaitRegistry(),
        SubscriptionDirectory.NONE,
        { _, _, _ -> },
        Origin("stock-service", name),
        WaitOptions(defaultTimeout = 10.seconds, maxTimeout = 15.seconds),
        router = PartitionedRouter(listOf(ownership), channel, fastOptions(forwardTimeout = 10.seconds)),
    )

    @Test
    fun `F1 - call held in ClusterChannel reserve past its timeout is withdrawn and never commits after retry refusal`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 4)
        val decided = CopyOnWriteArrayList<String>()
        val itemModel = model(decided)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val leases = InMemoryLeaseStore()
        val options = fastOptions(forwardTimeout = 10.seconds)
        val group = LeaseGroup("stock-service", "stock")
        val loopback = LoopbackClusterChannel(scope)
        val reserveEntered = CompletableDeferred<Unit>()
        val reserveRelease = CompletableDeferred<Unit>()
        val gatedChannel = gatedReserveChannel(loopback, reserveEntered, reserveRelease)
        val owner1 = PartitionOwnership(group, "node-1", "http://node-1:8080", 4, leases, options)
        val owner2 = PartitionOwnership(group, "node-2", "http://node-2:8080", 4, leases, options)
        val ownerCoordinator = coordinatorOn(log, "node-1", owner1, loopback)
        val senderCoordinator = coordinatorOn(log, "node-2", owner2, gatedChannel)
        val ownerGateway = gatewayOn(itemModel, ownerCoordinator, log, listOf(RefusingLater(Reserve::class.java, 0)))
        val senderGateway = gatewayOn(itemModel, senderCoordinator, log)
        try {
            loopback.bind("http://node-1:8080", ForwardEndpoint(ownerCoordinator, listOf(itemModel), listOf(owner1)))
            loopback.bind("http://node-2:8080", ForwardEndpoint(senderCoordinator, listOf(itemModel), listOf(owner2)))
            owner1.start()
            owner2.start()
            awaitOwnership(owner1, owner2)

            val id = generateSequence(0) { it + 1 }.map { "item-$it" }
                .first { Partitioner.partitionOf(item.ref("acme", it), 4) in owner1.owned }
            val firstAsync = async(Dispatchers.Default) {
                senderGateway.execute(callRequest(id = id, wait = WaitPlan.COMMITTED.within(250.milliseconds)))
            }
            withTimeout(10.seconds) { reserveEntered.await() }
            val first = firstAsync.await()
            first.status.assert().isEqualTo(CommandResult.Status.FAILED)
            first.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)

            val retry = ownerGateway.execute(callRequest(id = id))
            retry.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            retry.hop.stage.assert().isEqualTo(Stage.COMMITTED)
            retry.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)

            reserveRelease.complete(Unit)
            senderCoordinator.join()
            decided.assert().isEmpty()
            log.findByRequestId(item.ref("acme", id), "r-call-1").assert().isNull()
        } finally {
            reserveRelease.complete(Unit)
            owner1.stop()
            owner2.stop()
            loopback.unbind("http://node-1:8080")
            loopback.unbind("http://node-2:8080")
            senderCoordinator.join()
            ownerCoordinator.join()
            senderCoordinator.close()
            ownerCoordinator.close()
            scope.cancel()
        }
    }

    @Test
    fun `F1 - call queued in local aggregate lane past its timeout is withdrawn before entering kernel`():
        Unit = runBlocking {
        val baseLog = InMemoryEventLog()
        val held = HeldLog(baseLog)
        val limit = InFlightLimit()
        val decided = CopyOnWriteArrayList<String>()
        val itemModel = model(decided)
        val coordinator = WaitCoordinator(
            Executor(Kernel(held), limit = limit),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("stock-service", "node-1"),
            WaitOptions(defaultTimeout = 10.seconds, maxTimeout = 15.seconds),
        )
        val gateway = CommandGateway(
            ModelRegistry(listOf(itemModel)),
            mapOf("stock" to coordinator),
            committed = CommittedRequests.of(held),
            policies = WritePolicies.NONE,
        )
        try {
            val blocker = async(Dispatchers.Default) {
                gateway.execute(callRequest(id = "item-lane", requestId = "r-blocker"))
            }
            withTimeout(10.seconds) { held.reached.await() }

            val queued = gateway.execute(
                callRequest(
                    id = "item-lane",
                    requestId = "r-queued",
                    wait = WaitPlan.COMMITTED.within(200.milliseconds),
                ),
            )
            queued.status.assert().isEqualTo(CommandResult.Status.FAILED)
            queued.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)

            // Wait until the queued call's ExecutionDeadline expires and withdraws it from the lane before unblocking.
            eventually(5.seconds) { limit.inFlight == 1 }
            held.gate.complete(Unit)
            blocker.await().status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            coordinator.join()

            decided.assert().containsExactly("call-r-blocker")
            baseLog.findByRequestId(item.ref("acme", "item-lane"), "r-queued").assert().isNull()
        } finally {
            held.gate.complete(Unit)
            coordinator.join()
            coordinator.close()
        }
    }

    @Test
    fun `F2 - refused id-less creation voids permanently while addressed creation succeeds on fix-and-retry`():
        Unit = runBlocking {
        val log = InMemoryEventLog()
        val decided = CopyOnWriteArrayList<String>()
        val itemModel = model(decided)
        val buggy = AtomicBoolean(true)
        val validator = CommandValidator {
            if (buggy.get()) listOf(Violation.of("quantity", "Buggy", "buggy validator")) else emptyList()
        }
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("stock-service", "node-1"),
        )
        try {
            val derived = DerivedCommands(
                listOf(itemModel),
                coordinator,
                admission = admissionOf(
                    creations = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)),
                    validators = listOf(validator),
                ),
            )
            val idless = Command(
                id = "c-idless-1",
                requestId = "r-idless-voided",
                ref = item.unassigned("acme"),
                body = Reserve(1),
                causation = Causation("root-1", "sales.order/acme/o-1@1"),
            )
            val addressed = Command(
                id = "c-addr-1",
                requestId = "r-addr-retryable",
                ref = item.ref("acme", "item-det-1"),
                body = Reserve(1),
                causation = Causation("root-1", "sales.order/acme/o-1@1"),
            )

            // Id-less creation refused by validator voids permanently (protects against ghost commits).
            val firstIdless = derived.execute(listOf(idless), "acme", null)
            firstIdless.rejected.single().rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            log.findByRequestId(item, "acme", "r-idless-voided").assert().isEqualTo(RequestLookup.Voided.of(null))

            // Addressed creation refused by validator does NOT void its request id.
            val firstAddr = derived.execute(listOf(addressed), "acme", null)
            firstAddr.rejected.single().rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            log.findByRequestId(item.ref("acme", "item-det-1"), "r-addr-retryable").assert().isNull()

            // Operator fixes the buggy validator and retries: addressed succeeds; id-less sees request-voided.
            buggy.set(false)
            val retriedAddr = derived.execute(listOf(addressed), "acme", null)
            retriedAddr.committed.assert().hasSize(1)
            retriedAddr.rejected.assert().isEmpty()
            decided.assert().containsExactly("c-addr-1")

            val retriedIdless = derived.execute(listOf(idless), "acme", null)
            retriedIdless.rejected.single().rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        } finally {
            coordinator.join()
            coordinator.close()
        }
    }

    @Test
    fun `F3 - moving CommandTransformer target stays at ACCEPTED and retries to duplicate once attempt 1 commits`():
        Unit = runBlocking {
        val baseLog = InMemoryEventLog()
        val held = HeldLog(baseLog)
        val decided = CopyOnWriteArrayList<String>()
        val itemModel = model(decided)
        val coordinator = WaitCoordinator(
            Executor(Kernel(held)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("stock-service", "node-1"),
            WaitOptions(defaultTimeout = 10.seconds, maxTimeout = 15.seconds),
        )
        val attempt = AtomicInteger()
        val moving = object : CommandTransformer {
            override val input: CommandType = itemModel.commandType(Reserve::class.java)
            override suspend fun transform(input: CommandInput): CommandTarget {
                val targetId = if (attempt.incrementAndGet() == 1) "item-a" else "item-b"
                return CommandTarget(this.input, input.body, aggregateId = targetId)
            }
        }
        val refuseB = CommandValidator { command ->
            if (command.ref.id == "item-b") listOf(Violation.of("quantity", "Closed", "b closed")) else emptyList()
        }
        val gateway = CommandGateway(
            ModelRegistry(listOf(itemModel)),
            mapOf("stock" to coordinator),
            transformers = listOf(moving),
            validators = listOf(refuseB),
            committed = CommittedRequests.of(held),
            policies = WritePolicies.NONE,
        )
        try {
            val movedWait = WaitPlan.COMMITTED.within(250.milliseconds)
            val firstAsync = async(Dispatchers.Default) {
                gateway.execute(callRequest(id = "item-a", requestId = "r-moved", wait = movedWait))
            }
            withTimeout(10.seconds) { held.reached.await() }
            firstAsync.await().error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)

            val second = gateway.execute(callRequest(id = "item-a", requestId = "r-moved"))
            second.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            second.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            second.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)

            val root = Causation("root-1", "sales.order/acme/o-1@1")
            val moved = Command("c-1", "r-moved", item.ref("acme", "item-a"), Reserve(1), causation = root)
            assertThrows<WowProblemException> { runBlocking { sagaCallsOf(second).call(moved) } }
                .code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)

            held.gate.complete(Unit)
            coordinator.join()
            val third = gateway.execute(callRequest(id = "item-a", requestId = "r-moved"))
            third.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            third.duplicate.assert().isTrue()
            third.ref.id.assert().isEqualTo("item-a")
        } finally {
            held.gate.complete(Unit)
            coordinator.join()
            coordinator.close()
        }
    }

    @Test
    fun `N1 - call ignores expired upstream WaitContext deadline and commits`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        val itemModel = model()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("stock-service", "node-1"),
            WaitOptions(defaultTimeout = 10.seconds, maxTimeout = 15.seconds),
        )
        try {
            val expiredWait = WaitContext(
                "w-exp",
                Origin("sales", "n-1"),
                listOf(Hop.committed("stock")),
                System.currentTimeMillis() - 10_000,
            )
            val c1 = Command("c-exp-w", "r-exp-w", item.ref("acme", "i-1"), Reserve(1))
            coordinator.call(itemModel, c1, expiredWait).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        } finally {
            coordinator.join()
            coordinator.close()
        }
    }

    @Test
    fun `N1 - queued call stays alive past shorter live upstream WaitContext deadline`(): Unit = runBlocking {
        val baseLog = InMemoryEventLog()
        val held = HeldLog(baseLog)
        val limit = InFlightLimit()
        val itemModel = model()
        val coordinator = WaitCoordinator(
            Executor(Kernel(held), limit = limit),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("stock-service", "node-1"),
            WaitOptions(defaultTimeout = 10.seconds, maxTimeout = 15.seconds),
        )
        try {
            val blocker = async(Dispatchers.Default) {
                coordinator.call(itemModel, Command("c-blk", "r-blk", item.ref("acme", "i-q"), Reserve(1)), null)
            }
            withTimeout(10.seconds) { held.reached.await() }
            val shortWait = WaitContext(
                "w-short",
                Origin("sales", "n-1"),
                listOf(Hop.committed("stock")),
                System.currentTimeMillis() + 50,
            )
            val queued = async(Dispatchers.Default) {
                coordinator.call(
                    itemModel,
                    Command("c-short-w", "r-short-w", item.ref("acme", "i-q"), Reserve(1)),
                    shortWait,
                )
            }
            eventually(5.seconds) { limit.inFlight >= 2 }
            delay(120.milliseconds)
            held.gate.complete(Unit)
            blocker.await().status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            queued.await().status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        } finally {
            held.gate.complete(Unit)
            coordinator.join()
            coordinator.close()
        }
    }

    @Test
    fun `F4 and N2 - CommandTransformer RejectedException stays at ACCEPTED and retries as unknown on own calls`():
        Unit = runBlocking {
        val log = InMemoryEventLog()
        val itemModel = model(mounted = true)
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("stock-service", "node-1"),
        )
        val rejectingAddressed = object : CommandTransformer {
            override val input: CommandType = itemModel.commandType(Reserve::class.java)
            override suspend fun transform(input: CommandInput): CommandTarget =
                throw RejectedException(Rejection("closed", "Closed for maintenance."))
        }
        val rejectingMounted = object : CommandTransformer {
            override val input: CommandType = itemModel.mountedCommandTypes.single()
            override suspend fun transform(input: CommandInput): CommandTarget =
                throw RejectedException(Rejection("lookup-missed", "No target found."))
        }
        val gateway = CommandGateway(
            ModelRegistry(listOf(itemModel)),
            mapOf("stock" to coordinator),
            transformers = listOf(rejectingAddressed, rejectingMounted),
            committed = CommittedRequests.of(log),
            policies = WritePolicies.NONE,
        )
        try {
            val root = Causation("root-1", "sales.order/acme/o-1@1")
            // Addressed transformer RejectedException stays at ACCEPTED -> SagaCalls treats as COMMAND_UNKNOWN.
            val addressed = gateway.execute(callRequest(id = "item-x", requestId = "r-tx-addr"))
            addressed.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            addressed.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            addressed.error!!.code.assert().isEqualTo("stock.item.closed")
            val addrCmd = Command("c-1", "r-tx-addr", item.ref("acme", "item-x"), Reserve(1), causation = root)
            assertThrows<WowProblemException> { runBlocking { sagaCallsOf(addressed).call(addrCmd) } }
                .code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)

            // Mounted transformer RejectedException stays at ACCEPTED -> SagaCalls treats as COMMAND_UNKNOWN.
            val unlocatable = gateway.execute(
                callRequest(id = null, command = "LookupReserve", requestId = "r-tx-unloc"),
            )
            unlocatable.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            unlocatable.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            unlocatable.error!!.code.assert().isEqualTo("stock.item.lookup-missed")
            val mountCmd = Command("c-2", "r-tx-unloc", item.unassigned("acme"), LookupReserve(1), causation = root)
            assertThrows<WowProblemException> { runBlocking { sagaCallsOf(unlocatable).call(mountCmd) } }
                .code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        } finally {
            coordinator.join()
            coordinator.close()
        }
    }

    @Test
    fun `F10 and RefusalProofs unlocatable paths`(): Unit = runBlocking {
        val base = InMemoryEventLog()
        val voids = AtomicInteger()
        val tracking = object : EventLog by base {
            override suspend fun voidRequest(
                ref: AggregateRef,
                requestId: String,
                sourceAppendId: String?
            ): RequestLookup {
                voids.incrementAndGet()
                return base.voidRequest(ref, requestId, sourceAppendId)
            }
        }
        val itemModel = model()
        val proofs = RefusalProofs(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(tracking)))
        val error = ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, "refused")

        val oversized = Command(
            id = "c-over",
            requestId = "r-" + "x".repeat(300),
            ref = item.unassigned("acme"),
            body = Reserve(1),
            causation = Causation("root-1", "sales.order/acme/o-1@1"),
        )
        proofs.prove(itemModel, "stock.item.Reserve", oversized, error, creation = Creation.ALLOWED)
            .assert().isInstanceOf(RefusalProof.Known::class.java)
        voids.get().assert().isEqualTo(0)

        val unloc = Command(
            id = "c-unloc",
            requestId = "r-unloc-none",
            ref = item.unassigned("acme"),
            body = Adjust(1),
            causation = Causation("root-1", "sales.order/acme/o-1@1"),
        )
        assertThrows<UnprovenRefusalException> {
            runBlocking { proofs.prove(itemModel, "stock.item.Adjust", unloc, error, creation = Creation.NONE) }
        }

        Kernel(base).execute(itemModel, Command("c-hit", "r-unloc-hit", item.ref("acme", "i-hit"), Reserve(1)))
        val routed = proofs.prove(
            itemModel,
            "stock.item.Adjust",
            unloc.copyWith(requestId = "r-unloc-hit"),
            error,
            creation = Creation.NONE,
        )
        routed.assert().isInstanceOf(RefusalProof.Routed::class.java)
        (routed as RefusalProof.Routed).command.ref.id.assert().isEqualTo("i-hit")

        base.voidRequest(item.ref("acme", "i-v"), "r-unloc-void", null)
        proofs.prove(
            itemModel,
            "stock.item.Adjust",
            unloc.copyWith(requestId = "r-unloc-void"),
            error,
            creation = Creation.NONE,
        ).assert().isInstanceOf(RefusalProof.Known::class.java)
    }

    @Test
    fun `voided timer id-less creation settles REJECTED`(): Unit = runBlocking {
        val baseLog = InMemoryEventLog()
        val itemModel = model()
        val coordinator = WaitCoordinator(
            Executor(Kernel(baseLog)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("stock-service", "node-1"),
        )
        try {
            val firer = ContextTimerFirer(
                listOf(itemModel),
                coordinator,
                admissionOf(creations = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(baseLog))),
            )
            val timer = Timer(
                id = "t-voided",
                owner = item.ref("acme", "owner"),
                key = "k-v",
                version = 1,
                partition = 0,
                rule = ScheduleRule.At(0),
                dueAt = 0,
                target = item.unassigned("acme"),
                commandType = "stock.item.Reserve",
                body = """{"quantity":1}""",
                sourceRequestId = "req-t-voided",
                sourceAppendId = "append-1",
            )
            baseLog.voidRequest(item.ref("acme", "i-tv"), timer.requestId, timer.sourceAppendId)
            firer.fire(timer).assert().isEqualTo(TimerOutcomes.REJECTED)
        } finally {
            coordinator.join()
            coordinator.close()
        }
    }

    @Test
    fun `non-server-owned intake record with tenant conflict and no replyTo is refused at ACCEPTED`(): Unit =
        runBlocking {
            val baseLog = InMemoryEventLog()
            val reads = AdmissionReads(baseLog)
            val itemModel = model()
            val signalled = CopyOnWriteArrayList<WaitSignal>()
            val coordinator = WaitCoordinator(
                Executor(Kernel(reads)),
                WaitRegistry(),
                SubscriptionDirectory.NONE,
                { _, signal, _ -> signalled += signal },
                Origin("stock-service", "node-1"),
            )
            try {
                val topics = InMemoryTopics(1)
                val sourceTopics = SourceTopics(topics, "", topics, intake = true)
                val receiptsTopic = sourceTopics.receiptsOf("sales")
                topics.create(receiptsTopic, 1)
                val intake = CommandIntake(
                    "stock",
                    listOf(itemModel),
                    coordinator,
                    sourceTopics,
                    admissionOf(
                        creations = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads)),
                        tenants = TenantPolicy.fixed(mapOf(item to "fixed")),
                    ),
                )
                val wrongTenant = ClusterCodec.wire(
                    "stock.item.Reserve",
                    Command("c-tenant", "r-tenant", item.ref("other", "i-1"), Reserve(1)),
                )
                val wait = WaitContext(
                    "w-tenant",
                    Origin("desk-service", "desk-1"),
                    listOf(Hop.accepted("stock"), Hop.committed("stock")),
                    System.currentTimeMillis() + 60_000L,
                )
                intake.execute(wrongTenant, wait)

                signalled.assert().hasSize(1)
                val result = signalled.single().result
                result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
                result.hop.assert().isEqualTo(Hop.accepted("stock"))
                result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
                reads.lookups.assert().isEmpty()
                topics.messages(receiptsTopic).assert().isEmpty()
            } finally {
                coordinator.join()
                coordinator.close()
            }
        }
}
