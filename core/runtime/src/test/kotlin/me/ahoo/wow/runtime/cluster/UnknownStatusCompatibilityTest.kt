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

package me.ahoo.wow.runtime.cluster

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.CommandTypes
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.DerivedCommands
import me.ahoo.wow.runtime.call.SagaCalls
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.health.LoopReport
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.schedule.ScheduleJobRuntime
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.runtime.wait.WaitState
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Adjacent-minor runtime compatibility tests (#8637):
 * - M1: unknown [CommandResult.Status] from a newer owner is never success or terminal failure across all runtime
 *   command sources (`Settlement`, `DerivedCommands`, `CommandIntake`, `ContextTimerFirer`, `ScheduleJobRuntime`,
 *   `SagaCalls`, `WaitState`, `PartitionedRouter`).
 * - M2 & T1: [InProcessCommandClient] answers `wow.command.unknown` on unknown status with no error and 500
 *   non-retryable on unknown framework error codes.
 * - T2: unknown forward refusal degrades locally before deadline; forwarded system commands ignore unknown null
 *   members and safely refuse unknown non-null members.
 */
class UnknownStatusCompatibilityTest : ClusterTestCase() {
    init {
        cluster = TestCluster(options = fastOptions(forwardTimeout = 10.seconds), leaseClock = FROZEN_LEASES)
    }

    private val accountRef = TestNode.ref("acc-1")
    private val depositModel = aggregate<Account>(CONTEXT, "account") {
        initial { Account() }
        decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
        evolve<Deposited> { balance += it.amount }
    }

    private val depositTimer = Timer(
        id = "t-1",
        owner = accountRef,
        key = "deposit",
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(0),
        dueAt = 0,
        target = accountRef,
        commandType = "bank.account.Deposit",
        body = """{"amount":5}""",
        sourceRequestId = "req-t-1",
        sourceAppendId = "append-1",
    )

    private fun unknownStatusResult(command: Command<*>, error: ErrorInfo? = null): CommandResult = CommandResult(
        commandId = command.id,
        requestId = command.requestId,
        correlationId = command.causation?.correlationId ?: command.id,
        ref = command.ref,
        hop = Hop.committed(command.ref.type.context),
        function = FunctionInfo(FunctionKind.COMMAND, command.ref.type.context, command.ref.type.name, "Deposit"),
        status = CommandResult.Status.UNKNOWN,
        error = error,
        signalTime = 100L,
    )

    private fun coordinatorAnsweringUnknown(
        node: TestNode,
        signals: SignalSender = SignalSender.NONE,
        error: ErrorInfo? = null,
    ): WaitCoordinator = WaitCoordinator(
        Executor(Kernel(cluster.log)),
        WaitRegistry(),
        SubscriptionDirectory.NONE,
        signals,
        Origin("bank-service", node.name),
        router = CommandRouter { _, command, _, _ -> Settlement(unknownStatusResult(command, error)) },
    )

    // --- 1. M1: Unknown CommandResult.Status from a newer owner ---

    @Test
    fun `Settlement treats an unknown status as failed, never as a success or a business rejection (M1)`() {
        val command = Command("c-1", "r-1", accountRef, Deposit(1))
        val settlement = Settlement(unknownStatusResult(command))

        settlement.failed.assert().isTrue()
        settlement.rejection.assert().isNull()
    }

    @Test
    fun `DerivedCommands fails with wow-command-unknown on an unknown status instead of recording committed (M1)`():
        Unit = runBlocking {
        val (node) = cluster.start("node-1")
        val signalled = CopyOnWriteArrayList<WaitSignal>()
        val coordinator = coordinatorAnsweringUnknown(node, { _, signal, _ -> signalled += signal })
        val derived = DerivedCommands(listOf(depositModel), coordinator, admission = admissionOf())
        val command = Command("c-1", "r-1", accountRef, Deposit(5), causation = Causation("root", "bank.order/t1/o@1"))
        val wait = WaitContext("w-1", Origin("bank-service", "node-1"), listOf(Hop.committed("bank")), Long.MAX_VALUE)

        val failure = assertThrows<WowProblemException> {
            derived.execute(listOf(command), acting = "t1", wait = wait)
        }
        failure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        failure.status.assert().isEqualTo(503)
        failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        // InheritedWaits must not signal the waiting node when the owner answered an unknown status.
        signalled.assert().isEmpty()
    }

    @Test
    fun `CommandIntake fails with wow-command-unknown on an unknown status and sends no receipt (M1)`(): Unit =
        runBlocking {
            val (node) = cluster.start("node-1")
            val topics = InMemoryTopics(1)
            val coordinator = coordinatorAnsweringUnknown(node)
            val intake = CommandIntake(
                CONTEXT,
                listOf(depositModel),
                coordinator,
                SourceTopics(topics, "", topics, intake = true),
                admissionOf(),
            )
            val wire = ClusterCodec.wire(
                "bank.account.Deposit",
                Command("c-1", "r-1", accountRef, Deposit(5), causation = Causation("root", "sales.order/t1/o@1")),
                replyTo = ReplyTo.of(
                    "sales",
                    "OrderSaga.onPlaced",
                    AggregateType("sales", "order").ref("t1", "o"),
                    1,
                    partition = 0,
                    committed = true,
                ),
            )

            val failure = assertThrows<WowProblemException> {
                intake.execute(wire, null)
            }
            failure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            failure.status.assert().isEqualTo(503)
            failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
            // Neither a success receipt nor a rejection receipt was sent.
            topics.offsets("wow.sales.receipts", 0).end.assert().isEqualTo(0L)
        }

    @Test
    fun `ContextTimerFirer fails with wow-command-unknown on an unknown status instead of counting committed (M1)`():
        Unit = runBlocking {
        val (node) = cluster.start("node-1")
        val firer = ContextTimerFirer(listOf(depositModel), coordinatorAnsweringUnknown(node), admissionOf())

        val failure = assertThrows<WowProblemException> {
            firer.fire(depositTimer)
        }
        failure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        failure.status.assert().isEqualTo(503)
        failure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
    }

    @Test
    fun `a manual run and a manual fire should report an unknown status as an unknown outcome (#10379)`(): Unit =
        runBlocking {
            val (node) = cluster.start("node-1")
            val command = Command("c-1", "r-1", accountRef, Deposit(5))
            // The error a newer owner sends with its status explains that status, which this node does not know: not
            // even a busy node's says that the command was not taken.
            listOf(
                null,
                ErrorInfo("wow.command.deferred", "Deferred."),
                ErrorInfo(FrameworkCodes.COMMAND_BUSY, "Throttled."),
            ).forEach { error ->
                val coordinator = coordinatorAnsweringUnknown(node, error = error)
                val run = DerivedCommands(listOf(depositModel), coordinator, admission = admissionOf())
                    .executeDetailed(listOf(command), acting = "t1").commands.single()
                val fired = ContextTimerFirer(listOf(depositModel), coordinator, admissionOf())
                    .fireDetailed(depositTimer, null, 100L).command

                listOf(run, fired).forEach {
                    it.status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
                    it.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
                    it.error.message.assert().contains("whether it committed is unknown")
                }
            }
        }

    @Test
    fun `ScheduleJobRuntime retries on an unknown status instead of counting the job in line (M1)`(): Unit =
        runBlocking {
            val attempts = AtomicInteger()
            val logged = LoggedEvents.of<LoopReport>()
            ScheduleJobRuntime.send(
                model = depositModel,
                commands = listOf(accountRef to Deposit(1)),
                retry = RetryPolicy(maxAttempts = 3, initialBackoff = 1.milliseconds, maxBackoff = 2.milliseconds),
                ids = { "id-${attempts.get() + 1}" },
            ) { _, command ->
                if (attempts.incrementAndGet() == 1) {
                    Settlement(unknownStatusResult(command))
                } else {
                    Settlement(
                        CommandResult.succeeded(
                            command.id,
                            command.requestId,
                            command.id,
                            command.ref,
                            Hop.committed("bank"),
                            FunctionInfo(FunctionKind.COMMAND, "bank", "account", "Deposit"),
                            1,
                            100L,
                        ),
                    )
                }
            }
            attempts.get().assert().isEqualTo(2)
            val lines = logged.use { it.messages }.filter { "job bank." in it }
            lines.size.assert().isEqualTo(2)
            lines.first().assert().contains("failed to bring the instance $accountRef in line: UNKNOWN; it tries again")
            lines.last().assert().contains("works again")
        }

    @Test
    fun `SagaCalls does not record a call answered with unknown status as answered (M1)`(): Unit = runBlocking {
        val command = Command(
            "c-1",
            "r-1",
            AggregateType("mail", "box").ref("t1", "b-1"),
            Deposit(1),
            causation = Causation("root", "bank.account/t1/acc-1@1"),
        )
        val caller = object : CommandCaller {
            override fun reaches(context: String): Boolean = true
            override suspend fun call(call: OutgoingCall): CommandResult = unknownStatusResult(call.command)
        }
        val calls = SagaCalls(
            caller = caller,
            contexts = setOf("bank"),
            commandTypes = object : CommandTypes {
                override fun nameOf(target: AggregateType, command: Class<*>): String = "mail.box.Deposit"
                override fun aggregatesOf(command: Class<*>): List<AggregateType> = emptyList()
            },
            wait = null,
            acting = "t1",
        )

        calls.call(command).status.assert().isEqualTo(CommandResult.Status.UNKNOWN)
        calls.called.assert().isEmpty()
    }

    @Test
    fun `WaitState ends with the unknown status result instead of treating it as succeeded (M1)`() {
        val state = WaitState(listOf(Hop.committed("bank")), "c-1")
        val unknown = unknownStatusResult(Command("c-1", "r-1", accountRef, Deposit(1)))

        val completed = state.offer(unknown)
        completed.assert().containsExactly(unknown)
        state.outcome.assert().isEqualTo(unknown)
    }

    @Test
    fun `PartitionedRouter treats an unknown status in a forward reply as failed settlement for runtime sources (M1)`():
        Unit = runBlocking {
        val (one, _) = cluster.start("node-1", "node-2")
        cluster.awaitStable()
        val id = (0 until 64).map { "acc-$it" }.first { ownerOf(it) == "node-2" }
        val router = PartitionedRouter(
            listOf(one.ownership),
            { _, req ->
                val raw = """
                    {
                      "format": 1,
                      "result": {
                        "format": 1,
                        "commandId": "${req.command.id}",
                        "requestId": "${req.command.requestId}",
                        "correlationId": "${req.command.id}",
                        "ref": {"type": {"context": "$CONTEXT", "name": "account"}, "tenantId": "t1", "id": "$id"},
                        "hop": {"stage": "committed", "context": "$CONTEXT"},
                        "function": {"kind": "command", "context": "$CONTEXT", "processor": "account", "name": "Deposit"},
                        "status": "deferred",
                        "signalTime": 100
                      }
                    }
                """.trimIndent()
                ClusterCodec.decodeReply(raw.toByteArray())
            },
            cluster.options,
        )
        val command = one.command(id)

        val settlement = router.route(one.model, command, null) {
            error("Should not degrade locally when the owner replied with an unknown status.")
        }

        settlement.committed.status.assert().isEqualTo(CommandResult.Status.UNKNOWN)
        settlement.failed.assert().isTrue()
        settlement.rejection.assert().isNull()
    }

    // --- 2. M2 & T1: InProcessCommandClient unknown status and unknown framework code ---

    @Test
    fun `InProcessCommandClient should say that the outcome is unknown on an unknown status, as HttpCommandClient does (#10379)`() {
        val unknown = unknownStatusResult(Command("c-1", "r-1", accountRef, Deposit(1)))

        val settledFailure = assertThrows<WowProblemException> { InProcessCommandClient.settled(unknown) }
        settledFailure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        settledFailure.status.assert().isEqualTo(503)
        settledFailure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        settledFailure.retryAfter.assert().isEqualTo(1.seconds)
        settledFailure.message.assert().contains("a peer is newer than this node")
        settledFailure.result.assert().isEqualTo(unknown)
        // The status the host sets for the code, as the edge answers it.
        InProcessCommandClient.problemOf(unknown) { code, _ -> 520.takeIf { code == FrameworkCodes.COMMAND_UNKNOWN } }
            .status.assert().isEqualTo(520)

        // Internal problemOf used by DerivedCommands and CommandIntake maps unknown status to wow.command.unknown.
        val internalFailure = InProcessCommandClient.problemOf(unknown, "outcome unknown")
        internalFailure.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        internalFailure.status.assert().isEqualTo(503)
        internalFailure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)

        // T1: an unknown framework code falls back to 500 with no retry advice.
        val futureCode = CommandResult.failed(
            "c-2",
            "r-2",
            "c-2",
            accountRef,
            Hop.committed("bank"),
            FunctionInfo(FunctionKind.COMMAND, "bank", "account", "Deposit"),
            null,
            ErrorInfo("wow.future.code", "Added in 10.1"),
            100L,
        )
        val t1 = InProcessCommandClient.problemOf(futureCode)
        t1.code.assert().isEqualTo("wow.future.code")
        t1.status.assert().isEqualTo(500)
        t1.retry.assert().isEqualTo(RetryAdvice.NONE)
    }

    // --- 3. T2: Forward refusals & system command body compatibility ---

    @Test
    fun `an unknown refusal code in ForwardReply degrades to running on the sender before deadline (T2)`(): Unit =
        runBlocking {
            val (one, two) = cluster.start("node-1", "node-2")
            cluster.awaitStable()
            val id = (0 until 64).map { "acc-$it" }.first { ownerOf(it) == "node-2" }
            val router = PartitionedRouter(
                listOf(one.ownership),
                { _, _ -> ClusterCodec.decodeReply("""{"format":1,"refused":"future-refusal"}""".toByteArray()) },
                cluster.options,
            )
            val command = one.command(id)

            val settlement = router.route(one.model, command, null) {
                one.coordinator.executeHere(one.model, command, null)
            }

            settlement.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            one.decided.assert().containsExactly(command.id)
            two.decided.assert().isEmpty()
        }

    @Test
    fun `a forwarded system command tolerates an unknown null member and safely refuses an unknown non-null member (T2)`():
        Unit = runBlocking {
        val (owner) = cluster.start("node-1")
        cluster.awaitStable()
        val model = aggregate<Account>(CONTEXT, "account") {
            initial { Account() }
            decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
            evolve<Deposited> { balance += it.amount }
        }
        val ref = TestNode.ref("acc-del")
        // Create the aggregate first so DeleteAggregate can decide on it.
        owner.coordinator.executeHere(model, Command("c-create", "r-create", ref, Deposit(1)), null)
            .committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        val endpoint = ForwardEndpoint(owner.coordinator, listOf(model), listOf(owner.ownership))
        val later = System.currentTimeMillis() + 10_000

        // System command with a non-null member added in a later minor: refused as malformed, never run without it.
        val nonNullWire = CommandWire(
            type = Lifecycle.DELETE_AGGREGATE,
            id = "c-del-bad",
            requestId = "r-del-bad",
            ref = ref,
            body = ClusterCodec.mapper.readTree("""{"futureReason":"cleanup"}"""),
        )
        val refused = endpoint.forward(ForwardCommand(command = nonNullWire, deadline = later))
        refused.result!!.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        refused.result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)

        // System command with a nullable member left null: ignored by 10.0 owner and commits cleanly.
        val nullWire = CommandWire(
            type = Lifecycle.DELETE_AGGREGATE,
            id = "c-del-ok",
            requestId = "r-del-ok",
            ref = ref,
            body = ClusterCodec.mapper.readTree("""{"futureReason":null}"""),
        )
        val committed = endpoint.forward(ForwardCommand(command = nullWire, deadline = later))
        committed.result!!.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        // Confirm the DeleteAggregate command class is indeed what was decoded.
        (ClusterCodec.command(model, nullWire) as WireCommand.Of).command.body.assert()
            .isInstanceOf(DeleteAggregate::class.java)
    }
}
