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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.AcceptedCommands
import me.ahoo.wow.runtime.wait.HeldLog
import me.ahoo.wow.runtime.wait.RemoteOwner
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.StreamedWait
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.commandFunction
import me.ahoo.wow.runtime.wait.failed
import me.ahoo.wow.runtime.wait.reachedResult
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * #11058 at the gateway: a request sent again while its first attempt, admitted here, is still in flight, once a
 * validator refuses its body. The log does not hold the request yet, and "refused" would be false as soon as it does:
 * the retry waits behind the first attempt and is answered by it. Who gets no such answer is
 * [UnsettledRetriesSecurityTest]'s.
 */
class UnsettledRetriesTest : CommandGatewayFixtures() {
    private val held = HeldLog(log)
    private val short = WaitPlan.COMMITTED.within(50.milliseconds)
    private val long = WaitPlan.COMMITTED.within(20.seconds)
    private val service = Caller(subject = "service:basket", service = true)

    private fun gatewayOn(executor: Executor, body: Class<*> = AddItem::class.java) = gateway(
        validators = listOf(RefusingLater(body)),
        coordinator = coordinator(executor = executor),
        committed = CommittedRequests.of(log),
    )

    private fun remote(owner: RemoteOwner, body: Class<*> = AddItem::class.java) = gateway(
        validators = listOf(RefusingLater(body)),
        coordinator = RemoteOwner.coordinatorOf("node-1", executor, owner),
        committed = CommittedRequests.of(log),
    )

    private fun called(wait: WaitPlan) = request(caller = service, requestId = "r-call", wait = wait).copyWith(
        call = CallContext(
            commandId = "call-1",
            tenantId = TENANT,
            scope = Scope("alice"),
            causation = Causation("root-1", "basket/t/alice@2"),
            operator = Operator("alice", TENANT),
        ),
    )

    /** Ends the one decision running here once it is past its bound, as a node's watch does. */
    private suspend fun Executor.endOverdue() {
        eventually {
            sweep()
            commandsInFlight == 0
        }
    }

    private suspend fun streams() = log.read(model.type.ref(TENANT, "cart-1")).toList()

    /** Sends [first], whose wait ends before it does, then [again], and lets the first commit once [again] waits. */
    private suspend fun retried(
        first: suspend CommandGateway.() -> CommandResult,
        again: suspend CommandGateway.() -> CommandResult,
    ): Pair<CommandResult, CommandResult> = coroutineScope {
        val gate = CompletableDeferred<Unit>().also { hold = it }
        val coordinator = coordinator(executor = Executor(Kernel(log)))
        val gateway = gateway(
            validators = listOf(RefusingLater(AddItem::class.java)),
            coordinator = coordinator,
            committed = CommittedRequests.of(log),
        )
        val lost = gateway.first()
        eventually { decided.size == 1 }
        val before = coordinator.executing
        val retry = async(Dispatchers.Default) { gateway.again() }
        eventually { retry.isCompleted || coordinator.executing > before }
        gate.complete(Unit)
        lost to retry.await()
    }

    private suspend fun Pair<CommandResult, CommandResult>.assertAnsweredByTheFirst() {
        second.status.assert().describedAs(second.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        second.duplicate.assert().isTrue()
        decided.assert().hasSize(1)
        streams().single().requestId.assert().isEqualTo(second.requestId)
    }

    @Test
    fun `a request sent again after its wait timed out is answered by the attempt in flight, decided once`(): Unit =
        runBlocking {
            val adding = request(requestId = "r-1", wait = short)
            val answers = retried({ execute(adding) }, { execute(adding.copyWith(wait = long)) })
            answers.first.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
            answers.assertAnsweredByTheFirst()
            // Each attempt of a client's has a command id of its own, and its result names it.
            answers.second.commandId.assert().isNotEqualTo(answers.first.commandId)
        }

    /** An event stream's wait is not the direct one of a plan that ends at COMMITTED: it routes its command itself. */
    @Test
    fun `an event stream sent again after its wait timed out is answered by the attempt in flight`(): Unit =
        runBlocking {
            val adding = request(requestId = "r-1", wait = short)
            val streams = AtomicInteger()
            suspend fun CommandGateway.streamed(request: ServerCommandRequest) =
                withContext(StreamedWait { streams.incrementAndGet() }) { send(request).last() }

            val answers = retried({ streamed(adding) }, { streamed(adding.copyWith(wait = long)) })

            answers.first.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
            answers.assertAnsweredByTheFirst()
            streams.get().assert().isEqualTo(2)
        }

    /** The log is read before the first attempt commits, and its answer comes once that attempt has settled. */
    @Test
    fun `a request whose first attempt settles while the retry looks it up is answered by that commit`(): Unit =
        runBlocking {
            val deciding = CompletableDeferred<Unit>().also { hold = it }
            val lookedUp = CompletableDeferred<Unit>()
            val answering = CompletableDeferred<Unit>()
            val coordinator = coordinator(executor = Executor(Kernel(log)))
            val gateway = gateway(
                validators = listOf(RefusingLater(AddItem::class.java)),
                coordinator = coordinator,
                committed = object : CommittedRequests by CommittedRequests.of(log) {
                    override suspend fun find(ref: AggregateRef, requestId: String): RequestLookup? =
                        log.findByRequestId(ref, requestId).also {
                            lookedUp.complete(Unit)
                            answering.await()
                        }
                },
            )
            val adding = request(requestId = "r-1", wait = short)
            gateway.execute(adding).error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)

            val retry = async(Dispatchers.Default) { gateway.execute(adding.copyWith(wait = long)) }
            lookedUp.await()
            deciding.complete(Unit)
            coordinator.join()
            coordinator.unsettled.size.assert().isEqualTo(0)
            answering.complete(Unit)

            (retry.await() to retry.await()).assertAnsweredByTheFirst()
        }

    @Test
    fun `a request answered at accepted and sent again is answered by the attempt in flight`(): Unit = runBlocking {
        val adding = request(requestId = "r-1", wait = WaitPlan.ACCEPTED)
        retried({ execute(adding) }, { execute(adding.copyWith(wait = long)) }).assertAnsweredByTheFirst()
    }

    @Test
    fun `a service's call sent again after it timed out is answered by the attempt in flight`(): Unit = runBlocking {
        val answers = retried({ execute(called(short)) }, { execute(called(long)) })
        answers.first.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
        answers.assertAnsweredByTheFirst()
    }

    @Test
    fun `a creation without an id, its first attempt in flight on its owner, creates one aggregate`(): Unit =
        runBlocking {
            val owner = RemoteOwner(Executor(Kernel(held)))
            val gateway = remote(owner, OpenCart::class.java)
            val opening = request("OpenCart", "{}", aggregateId = null, requestId = "r-open", wait = long)
            gateway.execute(opening).error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            held.reached.await()

            val retry = async(Dispatchers.Default) { gateway.execute(opening) }
            eventually { retry.isCompleted || owner.received.size == 2 }
            held.gate.complete(Unit)

            val answer = retry.await()
            answer.status.assert().describedAs(answer.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            answer.duplicate.assert().isTrue()
            answer.ref.assert().isEqualTo(owner.received.first().ref)
            (0 until log.partitions).sumOf { log.head(it) ?: 0L }.assert().isEqualTo(1L)
        }

    /** The decision ran out of its time on the owner, whose answer was lost: nothing is in flight, nor committed. */
    @Test
    fun `an attempt that ended without a commit is run as it was admitted, not with the refused body`(): Unit =
        runBlocking {
            hold = CompletableDeferred()
            val deciding = Executor(Kernel(log), decideTimeout = { 50.milliseconds })
            val gateway = remote(RemoteOwner(deciding))
            gateway.execute(request(requestId = "r-1", wait = long))
                .error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            eventually { decided.size == 1 }
            hold = null
            deciding.endOverdue()

            val answer = gateway.execute(request(body = """{"sku":"pear"}""", requestId = "r-1", wait = long))

            answer.status.assert().describedAs(answer.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            answer.duplicate.assert().isFalse()
            commands.map { (it.body as AddItem).sku }.assert().containsExactly("apple", "apple")
            streams().single().commandId.assert().isEqualTo(answer.commandId)
        }

    /** Answered at ACCEPTED, and refused as busy since: the node tries it again itself, within its retry window. */
    @Test
    fun `a request the node is about to try again is run as it was admitted`(): Unit = runBlocking {
        val busy = AtomicBoolean(true)
        val waiting = AcceptedCommands.Options(initialBackoff = 30.seconds, maxBackoff = 30.seconds)
        val coordinator = WaitCoordinator(
            executor,
            registry,
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            origin,
            router = { model, command, _, local ->
                if (busy.getAndSet(false)) {
                    val hop = Hop.committed(CONTEXT)
                    val reached = reachedResult(command, commandFunction(model, command), hop, 0)
                    Settlement(reached.failed(ResultCodes.BUSY, "The owner is busy."))
                } else {
                    local()
                }
            },
            accepted = AcceptedCommands(CONTEXT, { null }, options = waiting),
        )
        val gateway = gateway(
            validators = listOf(RefusingLater(AddItem::class.java)),
            coordinator = coordinator,
            committed = CommittedRequests.of(log),
        )
        val adding = request(requestId = "r-1", wait = WaitPlan.ACCEPTED)
        gateway.execute(adding).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { coordinator.accepted.stats().retrying == 1 }

        val answer = gateway.execute(adding.copyWith(wait = long))

        answer.status.assert().describedAs(answer.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        streams().single().commandId.assert().isEqualTo(answer.commandId)
        coordinator.close()
    }

    @Test
    fun `a request whose only attempt failed for sure is refused as any other`(): Unit = runBlocking {
        hold = CompletableDeferred()
        val deciding = Executor(Kernel(log), decideTimeout = { 50.milliseconds })
        val gateway = gatewayOn(deciding)
        val adding = request(requestId = "r-1", wait = long)
        val first = async(Dispatchers.Default) { gateway.execute(adding) }
        eventually { decided.size == 1 }
        deciding.endOverdue()
        first.await().error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_DECIDE_TIMEOUT)

        gateway.execute(adding).assertRefused(FrameworkCodes.COMMAND_INVALID)
        streams().assert().isEmpty()
    }

    @Test
    fun `a request refused the first time is refused again beside others in flight`(): Unit = runBlocking {
        val owner = RemoteOwner(Executor(Kernel(held)))
        val gateway = gateway(
            validators = listOf(
                CommandValidator { if (it.ref.id == "cart-2") listOf(RefusingLater.VIOLATION) else emptyList() },
            ),
            coordinator = RemoteOwner.coordinatorOf("node-1", executor, owner),
            committed = CommittedRequests.of(log),
        )
        gateway.execute(request(requestId = "r-1", wait = long))
        held.reached.await()
        repeat(2) {
            gateway.execute(request(aggregateId = "cart-2", requestId = "r-2", wait = long))
                .assertRefused(FrameworkCodes.COMMAND_INVALID)
        }
        owner.received.assert().hasSize(1)
        held.gate.complete(Unit)
    }
}
