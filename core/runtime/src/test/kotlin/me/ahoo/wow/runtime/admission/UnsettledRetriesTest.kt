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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.HeldLog
import me.ahoo.wow.runtime.wait.RemoteOwner
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Validator-refused retries while attempt 1 is in flight (#11185):
 * - A service's own `context.call` is routed through the aggregate's lane, so it waits behind the attempt in flight
 *   and is answered as its duplicate (and for an id-less creation, voids or returns the winner).
 * - An external caller's retry while attempt 1 is in flight (not yet in the log) stays refused at `ACCEPTED` (400),
 *   which external clients treat as unsettled since #10749; once attempt 1 commits, the next retry gets the duplicate.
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

    private fun called(
        wait: WaitPlan,
        command: String = "AddItem",
        body: String = """{"sku":"apple"}""",
        aggregateId: String? = "cart-1",
        requestId: String = "r-call",
    ) = request(command, body, service, aggregateId, requestId = requestId, wait = wait).copyWith(
        call = CallContext(
            commandId = "call-$requestId",
            tenantId = TENANT,
            scope = Scope("alice"),
            causation = Causation("root-1", "basket/t/alice@2"),
            operator = Operator("alice", TENANT),
        ),
    )

    private suspend fun Executor.endOverdue() {
        eventually {
            sweep()
            commandsInFlight == 0
        }
    }

    private suspend fun streams() = log.read(model.type.ref(TENANT, "cart-1")).toList()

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
    fun `an external request sent again while attempt 1 is in flight stays 400 at ACCEPTED until it commits`(): Unit =
        runBlocking {
            val gate = CompletableDeferred<Unit>().also { hold = it }
            val coordinator = coordinator(executor = Executor(Kernel(log)))
            val gateway = gateway(
                validators = listOf(RefusingLater(AddItem::class.java)),
                coordinator = coordinator,
                committed = CommittedRequests.of(log),
            )
            val adding = request(requestId = "r-1", wait = short)
            val lost = gateway.execute(adding)
            lost.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
            eventually { decided.size == 1 }

            // While attempt 1 is in flight, external retry gets 400 at ACCEPTED (unsettled for external clients).
            val inFlight = gateway.execute(adding.copyWith(wait = long))
            inFlight.assertRefused(FrameworkCodes.COMMAND_INVALID)
            inFlight.hop.stage.assert().isEqualTo(Stage.ACCEPTED)

            // Once attempt 1 commits, the next retry finds it in the log and gets the duplicate.
            gate.complete(Unit)
            coordinator.join()
            val afterCommit = gateway.execute(adding.copyWith(wait = long))
            afterCommit.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            afterCommit.duplicate.assert().isTrue()
            decided.assert().hasSize(1)
        }

    @Test
    fun `a service's own call sent again after it timed out waits in the lane and is answered by attempt 1`(): Unit =
        runBlocking {
            val answers = retried({ execute(called(short)) }, { execute(called(long)) })
            answers.first.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
            answers.assertAnsweredByTheFirst()
        }

    @Test
    fun `an own-call creation without an id voids the request if it wins before attempt 1 appends`(): Unit =
        runBlocking {
            val owner = RemoteOwner(Executor(Kernel(held)))
            val gateway = remote(owner, OpenCart::class.java)
            val opening = called(long, command = "OpenCart", body = "{}", aggregateId = null, requestId = "r-open")
            gateway.execute(opening).error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            held.reached.await()

            val retry = gateway.execute(opening)
            retry.status.assert().describedAs(retry.toString()).isEqualTo(CommandResult.Status.REJECTED)
            retry.hop.stage.assert().isEqualTo(Stage.COMMITTED)
            retry.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)

            held.gate.complete(Unit)
            // Attempt 1's append meets the void and writes nothing.
            eventually { (0 until log.partitions).sumOf { log.head(it) ?: 0L } == 0L }
        }

    @Test
    fun `a request whose only attempt failed for sure is refused`(): Unit = runBlocking {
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
