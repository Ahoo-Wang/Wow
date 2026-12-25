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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.HeldLog
import me.ahoo.wow.runtime.wait.RemoteOwner
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * What a refused command must not tell, nor take over (#11058): that a request id it names is another's, still in
 * flight. Whoever is not the sender of the very command in flight gets the validators' refusal, the one an unused
 * request id gets, compared whole but for the ids and the time of its own request; and it is not sent on.
 */
class UnsettledRetriesSecurityTest : CommandGatewayFixtures() {
    private val held = HeldLog(log)
    private val owner = RemoteOwner(Executor(Kernel(held)))
    private val wait = WaitPlan.COMMITTED.within(20.seconds)

    @Volatile
    private var refusing = false

    @Volatile
    private var denying = false
    private val gateway = gateway(
        authorizer = { _, _ -> if (denying) Authorization.Denied("Not any more.") else Authorization.Allowed },
        validators = listOf(CommandValidator { if (refusing) listOf(RefusingLater.VIOLATION) else emptyList() }),
        coordinator = RemoteOwner.coordinatorOf("node-1", executor, owner),
        committed = CommittedRequests.of(log),
    )

    @AfterEach
    fun release() {
        held.gate.complete(Unit)
    }

    /** Leaves [first] in flight on its owner, its answer lost, and has the validators refuse from then on. */
    private suspend fun inFlight(first: ServerCommandRequest = request(requestId = USED, wait = wait)) {
        gateway.execute(first).error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        held.reached.await()
        refusing = true
    }

    /** What this result tells, whichever request it answers. */
    private fun CommandResult.told() = copyWith(commandId = "c", requestId = "r", correlationId = "c", signalTime = 0L)

    /** [request] is answered under [USED], in flight, word for word what it is under an unused id, and sent nowhere. */
    private suspend fun toldNothing(request: (String) -> ServerCommandRequest) {
        val before = owner.received.size
        val unused = gateway.execute(request("r-unused"))
        unused.assertRefused(FrameworkCodes.COMMAND_INVALID)
        gateway.execute(request(USED)).told().assert().isEqualTo(unused.told())
        owner.received.assert().hasSize(before)
    }

    private val clerk = Caller.of(TENANT, Scope("alice", "home"), "alice", roles = listOf("clerk"))

    private fun strangers(): List<(String) -> ServerCommandRequest> = listOf(
        // Another owner, another space, another subject in the same scope, and one without a subject.
        { request(caller = bob, requestId = it) },
        { request(caller = Caller(TENANT, Scope("alice", "office"), subject = "alice"), requestId = it) },
        { request(caller = Caller(TENANT, Scope("alice", "home"), subject = "mallory"), requestId = it) },
        { request(caller = Caller(TENANT, Scope("alice", "home")), requestId = it) },
        // Alice with other claims: an access policy may tell the two apart.
        { request(caller = clerk, requestId = it) },
        // Another tenant's.
        { request(caller = Caller("globex", Scope("alice", "home"), subject = "alice"), requestId = it) },
        // The same caller, with another command, to another aggregate, or to one admission is to choose.
        { request("OpenCart", "{}", requestId = it) },
        { request(aggregateId = "cart-2", requestId = it) },
        { request(aggregateId = null, requestId = it) },
    )

    @Test
    fun `whoever is not the sender of the command in flight is told it is invalid, and nothing of it`(): Unit =
        runBlocking {
            inFlight()
            strangers().forEach { toldNothing(it) }
            decided.assert().hasSize(1)
        }

    /** Moved to where they act, the two callers are equal: the operator alone says whose tenant each is of. */
    @Test
    fun `an operator of another tenant acting where the command in flight acts is told nothing of it`(): Unit =
        runBlocking {
            val target = TargetScope(TENANT, Scope("alice"))
            fun acting(tenant: String, id: String) = request(
                caller = Caller(tenant, Scope("root"), subject = "root", crossScope = true),
                target = target,
                requestId = id,
                wait = wait,
            )
            inFlight(acting("ops", USED))
            toldNothing { acting("support", it) }
        }

    @Test
    fun `an anonymous caller is told nothing of a service's call in flight, nor another call of the service's`(): Unit =
        runBlocking {
            val service = Caller(TENANT, subject = "service:basket", service = true)
            fun called(id: String, from: String) = request(caller = service, requestId = id, wait = wait).copyWith(
                call = CallContext("call-1", TENANT, Scope.NONE, Causation("root-1", from), Operator("alice", TENANT)),
            )
            inFlight(called(USED, "basket/t/alice@2"))
            toldNothing { request(caller = Caller(TENANT), requestId = it) }
            toldNothing { called(it, "basket/t/alice@3") }
        }

    @Test
    fun `a command to the aggregate admission chose is told nothing, unless the sender's own`(): Unit = runBlocking {
        inFlight(request(aggregateId = null, requestId = USED, wait = wait))
        val chosen = owner.received.single().ref.id
        toldNothing { request(caller = bob, aggregateId = chosen, requestId = it) }
        toldNothing { request(caller = bob, aggregateId = null, requestId = it) }
        toldNothing { request(aggregateId = "cart-2", requestId = it) }
    }

    /** Authorized before it is validated: its own command in flight is no way around an authorizer that says no by now. */
    @Test
    fun `the sender of the command in flight whom the authorizer denies by now is denied, and nothing is sent`(): Unit =
        runBlocking {
            inFlight()
            denying = true
            val unused = gateway.execute(request(requestId = "r-unused", wait = wait))
            unused.assertRefused(FrameworkCodes.AUTH_FORBIDDEN)
            gateway.execute(request(requestId = USED, wait = wait)).told().assert().isEqualTo(unused.told())
            owner.received.assert().hasSize(1)

            // The control: allowed again, it is answered by the command in flight.
            denying = false
            held.gate.complete(Unit)
            gateway.execute(request(requestId = USED, wait = wait)).duplicate.assert().isTrue()
        }

    /** What they send under its request id, refused or run, neither takes its place nor ends its memory. */
    @Test
    fun `the sender of the command in flight is answered by it whatever strangers sent under its request id`(): Unit =
        runBlocking {
            inFlight()
            strangers().forEach { gateway.execute(it(USED)) }
            // One the owner decides and that commits nothing: a commit would take the request id from alice for good.
            refusing = false
            gateway.execute(request("Checkout", "{}", bob, "cart-2", requestId = USED, wait = wait))
            owner.received.assert().hasSize(2)
            refusing = true

            val retry = async(Dispatchers.Default) { gateway.execute(request(requestId = USED, wait = wait)) }
            eventually { retry.isCompleted || owner.received.size == 3 }
            held.gate.complete(Unit)

            val answer = retry.await()
            answer.status.assert().describedAs(answer.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            answer.duplicate.assert().isTrue()
        }

    private companion object {
        const val USED = "r-used"
    }
}
