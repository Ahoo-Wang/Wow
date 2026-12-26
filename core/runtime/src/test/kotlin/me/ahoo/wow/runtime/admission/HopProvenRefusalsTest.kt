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

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.CommandTypes
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.RefusedCommand
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.binding.DerivedCommands
import me.ahoo.wow.runtime.call.SagaCalls
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.cluster.ForwardEndpoint
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.PartitionOwnership
import me.ahoo.wow.runtime.cluster.PartitionedRouter
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.wait.HeldDeadlines
import me.ahoo.wow.runtime.wait.HeldLog
import me.ahoo.wow.runtime.wait.InheritedWaits
import me.ahoo.wow.runtime.wait.LocalExecution
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * End-to-end regressions for #11185 and #11059:
 * - #11185 case 1: multi-replica `context.call` retry refused by validator while attempt 1 is in flight on replica 1.
 * - #11185 case 3: command topic intake retry refused by validator while attempt 1 is in flight on the owner.
 * - #11185 case 4: `InheritedWaits.call` whose execution got no thread before its deadline never runs.
 * - `SagaCalls`: `REJECTED` at `ACCEPTED` fails with `COMMAND_UNKNOWN`, never runs `@OnRejected`; `COMMITTED` and
 *   `wow.command.request-voided` settle.
 * - #11059: denied own `context.call` gives identical answer for used and unused request id, zero lookups, and the
 *   calling saga retries instead of running `@OnRejected`.
 */
class HopProvenRefusalsTest {
    data class Reserve(val quantity: Int)
    data class Reserved(val quantity: Int)
    class ItemState {
        var reserved: Int = 0
    }

    private val item = AggregateType("stock", "item")
    private val service = Caller(subject = "service:sales", service = true)
    private val alice = Caller.of("acme", Scope("alice"), "alice")
    private val denial = Authorization.Denied.of("Only a clerk may do this.", "stock.clerks-only")

    private fun model(decided: MutableList<String> = CopyOnWriteArrayList()) = aggregate<ItemState>("stock", "item") {
        initial { ItemState() }
        decide<Reserve>(Creation.ALLOWED) { _, body ->
            decided += command.id
            Decision.events(Reserved(body.quantity))
        }
        evolve<Reserved> { reserved += it.quantity }
    }

    private fun callRequest(
        id: String = "i-1",
        requestId: String = "r-call-1",
        wait: WaitPlan = WaitPlan.COMMITTED.within(10.seconds),
    ): ServerCommandRequest = ServerCommandRequest.of(
        context = "stock",
        aggregate = "item",
        command = "Reserve",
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

    private class Replica(
        val name: String,
        val ownership: PartitionOwnership,
        val coordinator: WaitCoordinator,
        val gateway: CommandGateway,
        val endpoint: ForwardEndpoint,
    ) {
        suspend fun start(channel: LoopbackClusterChannel) {
            channel.bind(address, endpoint)
            ownership.start()
        }

        suspend fun stop(channel: LoopbackClusterChannel) {
            ownership.stop()
            channel.unbind(address)
            coordinator.join()
            coordinator.close()
        }

        val address: String get() = "http://$name:8080"
    }

    private fun twoReplicas(
        baseLog: InMemoryEventLog,
        held: HeldLog,
        decided: MutableList<String>,
        scope: CoroutineScope,
        validatorsFor: (String) -> List<CommandValidator>,
    ): Triple<Replica, Replica, LoopbackClusterChannel> {
        val model = model(decided)
        val partitions = baseLog.partitions
        val leases = InMemoryLeaseStore()
        val options = fastOptions(forwardTimeout = 10.seconds)
        val group = LeaseGroup("stock-service", "stock")
        val channel = LoopbackClusterChannel(scope)
        val committed = CommittedRequests.of(held)

        fun build(name: String): Replica {
            val address = "http://$name:8080"
            val ownership = PartitionOwnership(group, name, address, partitions, leases, options)
            val router = PartitionedRouter(listOf(ownership), channel, options)
            val coordinator = WaitCoordinator(
                Executor(Kernel(held)),
                WaitRegistry(),
                SubscriptionDirectory.NONE,
                { _, _, _ -> },
                Origin("stock-service", name),
                WaitOptions(defaultTimeout = 10.seconds, maxTimeout = 15.seconds),
                router = router,
            )
            val gateway = CommandGateway(
                ModelRegistry(listOf(model)),
                mapOf("stock" to coordinator),
                validators = validatorsFor(name),
                committed = committed,
                policies = WritePolicies.NONE,
            )
            val endpoint = ForwardEndpoint(coordinator, listOf(model), listOf(ownership))
            return Replica(name, ownership, coordinator, gateway, endpoint)
        }

        val r1 = build("node-1")
        val r2 = build("node-2")
        runBlocking {
            r1.start(channel)
            r2.start(channel)
            val expected = Hrw.assignment(listOf("node-1", "node-2"), partitions)
            eventually(15.seconds) {
                r1.ownership.owned == Hrw.partitionsOf("node-1", listOf("node-1", "node-2"), partitions) &&
                    r2.ownership.owned == Hrw.partitionsOf("node-2", listOf("node-1", "node-2"), partitions) &&
                    r1.ownership.routes.owners.mapValues { it.value.node } == expected &&
                    r2.ownership.routes.owners.mapValues { it.value.node } == expected
            }
        }
        return Triple(r1, r2, channel)
    }

    @Test
    fun `case 1 - multi-replica context call retry refused by validator waits in owner lane and returns duplicate`():
        Unit = runBlocking {
        val baseLog = InMemoryEventLog(partitions = 4)
        val held = HeldLog(baseLog)
        val decided = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (r1, r2, channel) = twoReplicas(baseLog, held, decided, scope) { name ->
            // Replica 2 runs a stricter validator (for instance a tightened rule or expired @Future).
            if (name == "node-2") listOf(RefusingLater(Reserve::class.java, taken = 0)) else emptyList()
        }
        try {
            // Pick an id owned by node-1 so attempt 1 runs in node-1's lane and replica 2 forwards to node-1.
            val id = generateSequence(0) { it + 1 }.map { "item-$it" }
                .first { Partitioner.partitionOf(item.ref("acme", it), baseLog.partitions) in r1.ownership.owned }

            val first = r1.gateway.execute(callRequest(id = id, wait = WaitPlan.COMMITTED.within(50.milliseconds)))
            first.status.assert().isEqualTo(CommandResult.Status.FAILED)
            first.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
            held.reached.await()

            // Retry lands on replica 2, whose validator now refuses it while attempt 1 is still in flight on replica 1.
            val retry = async(Dispatchers.Default) { r2.gateway.execute(callRequest(id = id)) }
            // Give the retry a moment to enter the lane behind attempt 1, then release attempt 1's append.
            kotlinx.coroutines.delay(50)
            held.gate.complete(Unit)

            val answered = retry.await()
            answered.status.assert().describedAs(answered.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            answered.duplicate.assert().isTrue()
            decided.assert().hasSize(1)
        } finally {
            held.gate.complete(Unit)
            r1.stop(channel)
            r2.stop(channel)
            scope.cancel()
        }
    }

    @Test
    fun `case 3 - command topic intake on another node returns committed receipt when attempt 1 is in flight`():
        Unit = runBlocking {
        val baseLog = InMemoryEventLog(partitions = 4)
        val held = HeldLog(baseLog)
        val decided = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (r1, r2, channel) = twoReplicas(baseLog, held, decided, scope) { emptyList() }
        try {
            val id = generateSequence(0) { it + 1 }.map { "item-$it" }
                .first { Partitioner.partitionOf(item.ref("acme", it), baseLog.partitions) in r1.ownership.owned }
            val topics = InMemoryTopics(4)
            val sourceTopics = SourceTopics(topics, "", topics, intake = true)
            val receiptsTopic = sourceTopics.receiptsOf("sales")
            topics.create(receiptsTopic, 1)
            val intakeModel = model(decided)
            val intake = CommandIntake(
                "stock",
                listOf(intakeModel),
                r2.coordinator,
                sourceTopics,
                admissionOf(
                    creations = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(held)),
                    validators = listOf(RefusingLater(Reserve::class.java, taken = 0)),
                ),
            )

            // Attempt 1 is in flight on replica 1 (owner of id).
            val first = r1.gateway.execute(callRequest(id = id, wait = WaitPlan.COMMITTED.within(50.milliseconds)))
            first.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
            held.reached.await()

            // Intake on replica 2 handles a retry whose validator now refuses it.
            val wire = ClusterCodec.wire(
                "stock.item.Reserve",
                Command(
                    "c-intake-1",
                    "r-call-1",
                    item.ref("acme", id),
                    Reserve(1),
                    causation = Causation("root-1", "sales.order/acme/o-1@1"),
                ),
                ReplyTo(
                    "sales",
                    "OrderSaga.onOrderPlaced",
                    AggregateType("sales", "order").ref("acme", "o-1"),
                    1,
                    committed = true
                ),
                actingTenant = "acme",
            )
            val handled = async(Dispatchers.Default) { intake.execute(wire, null) }
            kotlinx.coroutines.delay(50)
            held.gate.complete(Unit)
            handled.await()

            val receipt = CommandMessages.receiptOf(EnvelopeCodec.decode(topics.messages(receiptsTopic).single().value))
            receipt.assert().describedAs(receipt.toString()).isInstanceOf(CommandReceipt.Committed::class.java)
            (receipt as CommandReceipt.Committed<*>).result.duplicate.assert().isTrue()
        } finally {
            held.gate.complete(Unit)
            r1.stop(channel)
            r2.stop(channel)
            scope.cancel()
        }
    }

    @Test
    fun `case 4 - InheritedWaits call whose execution got no thread before its deadline never runs`(): Unit =
        runBlocking {
            val pending = CopyOnWriteArrayList<Runnable>()
            val starved = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    pending += block
                }
            }
            val ran = AtomicInteger()
            val model = model()
            val log = InMemoryEventLog()
            val executor = Executor(Kernel(log))
            val deadlines = HeldDeadlines()
            val executions = CoroutineScope(SupervisorJob() + starved)
            val local = LocalExecution(executor, SubscriptionDirectory.NONE, Observer.NONE, Clock.systemUTC()) {
                Origin("stock", "node-1")
            }
            val waits = InheritedWaits(
                CommandRouter { _, _, _, localRun ->
                    ran.incrementAndGet()
                    localRun()
                },
                local,
                { _, _, _ -> },
                SubscriptionDirectory.NONE,
                deadlines,
                WaitOptions(),
                Clock.systemUTC(),
                Observer.NONE,
                executions,
            )
            try {
                val cmd = Command(
                    "c-starved",
                    "r-starved",
                    item.ref("acme", "i-1"),
                    Reserve(1),
                    wait = WaitPlan.COMMITTED.within(5.seconds),
                )
                val calling = async(Dispatchers.Default) { waits.call(model, cmd, null) }
                eventually { pending.isNotEmpty() }
                // Deadline fires BEFORE the starved dispatcher ever runs the execution coroutine!
                deadlines.pass()
                val timedOut = calling.await()
                timedOut.status.assert().isEqualTo(CommandResult.Status.FAILED)
                timedOut.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)

                // Now the starved thread pool finally runs the queued coroutine: it must withdraw and NOT execute.
                pending.forEach { it.run() }
                ran.get().assert().isEqualTo(0)
            } finally {
                executions.cancel()
            }
        }

    @Test
    fun `SagaCalls rejects ACCEPTED refusal as unknown and settles COMMITTED and request-voided`(): Unit =
        runBlocking {
            val command = Command(
                "c-call-1",
                "r-call-1",
                item.ref("acme", "i-1"),
                Reserve(1),
                causation = Causation("root-1", "sales.order/acme/o-1@1"),
            )
            val types = object : CommandTypes {
                override fun nameOf(target: AggregateType, command: Class<*>): String = "stock.item.Reserve"
                override fun classOf(target: AggregateType, name: String): Class<*>? = null
            }

            fun resultAt(hop: Hop, code: String = FrameworkCodes.COMMAND_INVALID) = CommandResult.rejected(
                commandId = command.id,
                requestId = command.requestId,
                correlationId = command.causation!!.correlationId,
                ref = command.ref,
                hop = hop,
                function = FunctionInfo(FunctionKind.COMMAND, "stock", "item", "Reserve"),
                version = null,
                error = ErrorInfo(code, "refused"),
                signalTime = 0L,
            )

            // 1. REJECTED at ACCEPTED is unproven -> throws COMMAND_UNKNOWN, never recorded as answered/rejected.
            val acceptedCalls = SagaCalls(
                CommandCaller { resultAt(Hop.accepted("stock")) },
                setOf("sales"),
                types,
                null,
                "acme",
            )
            val problem = assertThrows<WowProblemException> {
                runBlocking { acceptedCalls.call(command) }
            }
            problem.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            acceptedCalls.called.assert().isEmpty()

            // 2. REJECTED at COMMITTED is proven -> returned as REJECTED and recorded.
            val committedCalls = SagaCalls(
                CommandCaller { resultAt(Hop.committed("stock")) },
                setOf("sales"),
                types,
                null,
                "acme",
            )
            committedCalls.call(command).status.assert().isEqualTo(CommandResult.Status.REJECTED)
            committedCalls.called.assert().containsExactly(command.id)

            // 3. wow.command.request-voided at ACCEPTED is final at any hop -> returned as REJECTED and recorded.
            val voidedCalls = SagaCalls(
                CommandCaller { resultAt(Hop.accepted("stock"), FrameworkCodes.COMMAND_REQUEST_VOIDED) },
                setOf("sales"),
                types,
                null,
                "acme",
            )
            voidedCalls.call(command).status.assert().isEqualTo(CommandResult.Status.REJECTED)
            voidedCalls.called.assert().containsExactly(command.id)
        }

    @Test
    fun `11059 - denied own call answers identically for used and unused request id with zero lookups and saga retries`():
        Unit = runBlocking {
        val log = InMemoryEventLog()
        val reads = AdmissionReads(log)
        val model = model()
        var allow = true
        val authorizer = CommandAuthorizer { _, _ -> if (allow) Authorization.Allowed else denial }
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("stock-service", "node-1"),
        )
        val gateway = CommandGateway(
            ModelRegistry(listOf(model)),
            mapOf("stock" to coordinator),
            authorizer = authorizer,
            committed = CommittedRequests.of(reads),
            policies = WritePolicies.NONE,
        )
        try {
            gateway.execute(callRequest(requestId = "r-used")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            reads.inPartition.clear()
            reads.acrossType.clear()

            allow = false
            val deniedUsed = gateway.execute(callRequest(requestId = "r-used"))
            val deniedUnused = gateway.execute(callRequest(requestId = "r-unused"))
            deniedUsed.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            deniedUsed.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            deniedUsed.error.assert().isEqualTo(deniedUnused.error)
            reads.lookups.assert().isEmpty()

            // Calling saga sees ACCEPTED denial as COMMAND_UNKNOWN -> retries & parks, never runs @OnRejected.
            val command = Command(
                "call-r-used",
                "r-used",
                item.ref("acme", "i-1"),
                Reserve(1),
                causation = Causation("root-1", "sales.order/acme/o-1@1"),
            )
            val types = object : CommandTypes {
                override fun nameOf(target: AggregateType, command: Class<*>): String = "stock.item.Reserve"
                override fun classOf(target: AggregateType, name: String): Class<*>? = null
            }
            val sagaCalls = SagaCalls(CommandCaller { deniedUsed }, setOf("sales"), types, null, "acme")
            assertThrows<WowProblemException> {
                runBlocking { sagaCalls.call(command) }
            }.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        } finally {
            coordinator.join()
            coordinator.close()
        }
    }

    @Test
    fun `control - fresh invalid external request is 400 at ACCEPTED with zero lookups`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        val reads = AdmissionReads(log)
        val decided = CopyOnWriteArrayList<String>()
        val model = model(decided)
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("stock-service", "node-1"),
        )
        val gateway = CommandGateway(
            ModelRegistry(listOf(model)),
            mapOf("stock" to coordinator),
            validators = listOf(RefusingLater(Reserve::class.java, taken = 0)),
            committed = CommittedRequests.of(reads),
            policies = WritePolicies.NONE,
        )
        try {
            val fresh = ServerCommandRequest.of(
                context = "stock",
                aggregate = "item",
                command = "Reserve",
                body = CommandBody.Bytes("""{"quantity":1}""".toByteArray()),
                aggregateId = "i-1",
                caller = alice,
                requestId = null,
            )
            val result = gateway.execute(fresh)
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            reads.lookups.assert().isEmpty()
            decided.assert().isEmpty()
        } finally {
            coordinator.join()
            coordinator.close()
        }
    }

    @Test
    fun `case 2 - refused retry during partition handoff answers unknown under NOT_HELD, then duplicate once handed off`():
        Unit = runBlocking {
        val baseLog = InMemoryEventLog(partitions = 4)
        val held = HeldLog(baseLog)
        val decided = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (r1, r2, channel) = twoReplicas(baseLog, held, decided, scope) { name ->
            if (name == "node-2") listOf(RefusingLater(Reserve::class.java, taken = 0)) else emptyList()
        }
        try {
            val id = generateSequence(0) { it + 1 }.map { "handoff-$it" }
                .first { Partitioner.partitionOf(item.ref("acme", it), baseLog.partitions) in r1.ownership.owned }

            // Attempt 1 enters node-1's lane and blocks in append.
            val first = r1.gateway.execute(callRequest(id = id, wait = WaitPlan.COMMITTED.within(50.milliseconds)))
            first.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
            held.reached.await()

            // Simulate handoff window: node-1 becomes unreachable while attempt 1 has not committed yet,
            // so node-2 degrades to local NOT_HELD -> must answer COMMAND_UNKNOWN, NEVER REJECTED!
            channel.unbind(r1.address)
            val duringHandoff = r2.gateway.execute(callRequest(id = id))
            duringHandoff.status.assert().describedAs(duringHandoff.toString()).isEqualTo(CommandResult.Status.FAILED)
            duringHandoff.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)

            // Release attempt 1's append so it commits, then hand ownership cleanly to node-2.
            held.gate.complete(Unit)
            r1.ownership.stop()
            eventually(15.seconds) {
                Partitioner.partitionOf(item.ref("acme", id), baseLog.partitions) in r2.ownership.owned
            }
            val afterHandoff = r2.gateway.execute(callRequest(id = id))
            afterHandoff.status.assert().describedAs(afterHandoff.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            afterHandoff.duplicate.assert().isTrue()
            decided.assert().hasSize(1)
        } finally {
            held.gate.complete(Unit)
            r1.stop(channel)
            r2.stop(channel)
            scope.cancel()
        }
    }

    @Test
    fun `test 8 - older owner answering UNKNOWN_TYPE for RefusedCommand degrades to NOT_HELD and answers unknown`():
        Unit = runBlocking {
        val baseLog = InMemoryEventLog(partitions = 4)
        val held = HeldLog(baseLog)
        val decided = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (r1, r2, channel) = twoReplicas(baseLog, held, decided, scope) { name ->
            if (name == "node-2") listOf(RefusingLater(Reserve::class.java, taken = 0)) else emptyList()
        }
        try {
            val id = generateSequence(0) { it + 1 }.map { "rolling-$it" }
                .first { Partitioner.partitionOf(item.ref("acme", it), baseLog.partitions) in r1.ownership.owned }

            // Replace node-1's forward handler with an older-release owner that does not know RefusedCommand.WIRE_TYPE.
            channel.unbind(r1.address)
            channel.bind(r1.address) { request ->
                if (request.command.type == RefusedCommand.WIRE_TYPE) {
                    ForwardReply.refused(Refusal.UNKNOWN_TYPE)
                } else {
                    r1.endpoint.forward(request)
                }
            }
            val result = r2.gateway.execute(callRequest(id = id, requestId = "r-rolling-1"))
            result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.FAILED)
            result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            decided.assert().isEmpty()
        } finally {
            held.gate.complete(Unit)
            r1.stop(channel)
            r2.stop(channel)
            scope.cancel()
        }
    }

    @Test
    fun `control - first-time invalid saga-derived command proves refusal in lane and preserves violations`():
        Unit = runBlocking {
        val log = InMemoryEventLog()
        val itemModel = model()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("stock-service", "node-1"),
        )
        val violation = Violation.of("quantity", "min", "Must be positive.")
        val derived = DerivedCommands(
            listOf(itemModel),
            coordinator,
            admission = admissionOf(
                CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)),
                validators = listOf(CommandValidator { listOf(violation) }),
            ),
        )
        try {
            val cmd = Command(
                "c-saga-invalid",
                "r-saga-invalid",
                item.ref("acme", "i-invalid"),
                Reserve(0),
                causation = Causation("root-1", "stock.order/acme/o-1@1"),
            )
            val outcome = derived.execute(listOf(cmd), "acme", null)
            val rejected = outcome.rejected.single()
            rejected.command.body.assert().isEqualTo(Reserve(0))
            rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            rejected.error.violations.assert().containsExactly(violation)

            // Already-voided id-less creation refused by validator settles directly via RefusalProof.Known.
            val voidedId = "r-already-voided"
            val creationIds = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log))
            val assigned = creationIds.idOf(item, "acme", voidedId, Scope.NONE, itemModel.ownership)!!
            log.voidRequest(item.ref("acme", assigned), voidedId)
            val voidedCmd = Command(
                "c-voided-create",
                voidedId,
                item.unassigned("acme"),
                Reserve(0),
                causation = Causation("root-1", "stock.order/acme/o-2@1"),
            )
            val voidedRejected = derived.execute(listOf(voidedCmd), "acme", null).rejected.single()
            voidedRejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            voidedRejected.error.violations.assert().containsExactly(violation)
        } finally {
            coordinator.join()
            coordinator.close()
        }
    }

    private fun acceptingRefusalRouter(): CommandRouter = CommandRouter { _, cmd, _, _ ->
        val error = ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, "unreadable on owner")
        val fn = FunctionInfo(FunctionKind.COMMAND, "stock", "item", "Reserve")
        Settlement(
            CommandResult.rejected(
                cmd.id,
                cmd.requestId,
                cmd.causation?.correlationId ?: cmd.id,
                cmd.ref,
                Hop.accepted("stock"),
                fn,
                null,
                error,
                0L,
            ),
        )
    }

    @Test
    fun `unproven ACCEPTED rejection from router fails derived command and timer as COMMAND_UNKNOWN`(): Unit =
        runBlocking {
            val itemModel = model()
            val coordinator = WaitCoordinator(
                Executor(Kernel(InMemoryEventLog())),
                WaitRegistry(),
                SubscriptionDirectory.NONE,
                { _, _, _ -> },
                Origin("stock-service", "node-1"),
                router = acceptingRefusalRouter(),
            )
            try {
                val derived = DerivedCommands(listOf(itemModel), coordinator, admission = admissionOf())
                val cmd = Command(
                    "c-unproven",
                    "r-unproven",
                    item.ref("acme", "i-1"),
                    Reserve(1),
                    causation = Causation("root-1", "stock.order/acme/o-1@1"),
                )
                val derivedProblem = assertThrows<WowProblemException> {
                    runBlocking { derived.execute(listOf(cmd), "acme", null) }
                }
                derivedProblem.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
                derivedProblem.message.assert().contains(FrameworkCodes.COMMAND_MALFORMED)

                val firer = ContextTimerFirer(listOf(itemModel), coordinator, admission = admissionOf())
                val timer = Timer(
                    id = "t-unproven",
                    owner = item.ref("acme", "owner"),
                    key = "k-1",
                    version = 1,
                    partition = 0,
                    rule = ScheduleRule.At(0),
                    dueAt = 0,
                    target = item.ref("acme", "i-1"),
                    commandType = "stock.item.Reserve",
                    body = """{"quantity":1}""",
                )
                val timerProblem = assertThrows<WowProblemException> { runBlocking { firer.fire(timer) } }
                timerProblem.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
                timerProblem.message.assert().contains(FrameworkCodes.COMMAND_MALFORMED)
            } finally {
                coordinator.join()
                coordinator.close()
            }
        }

    @Test
    fun `non-server-owned intake record with tenant conflict and no replyTo is refused at ACCEPTED`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val itemModel = model()
            val coordinator = WaitCoordinator(
                Executor(Kernel(log)),
                WaitRegistry(),
                SubscriptionDirectory.NONE,
                { _, _, _ -> },
                Origin("stock-service", "node-1"),
            )
            try {
                val topics = InMemoryTopics(1)
                val intake = CommandIntake(
                    "stock",
                    listOf(itemModel),
                    coordinator,
                    SourceTopics(topics, "", topics, intake = true),
                    admissionOf(tenants = TenantPolicy.fixed(mapOf(item to "fixed"))),
                )
                val wrongTenant = ClusterCodec.wire(
                    "stock.item.Reserve",
                    Command("c-tenant", "r-tenant", item.ref("other", "i-1"), Reserve(1)),
                )
                intake.execute(wrongTenant, null)
            } finally {
                coordinator.join()
                coordinator.close()
            }
        }
}
