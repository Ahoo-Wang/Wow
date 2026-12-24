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

package me.ahoo.wow.api.client

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.wire.WireNames
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The values of the [CommandClient] (decisions D257, D259): plain values that check their facts. */
class CommandClientTypesTest {
    private fun result(
        status: CommandResult.Status,
        error: ErrorInfo = ErrorInfo("shop.cart.full", "Full."),
    ) = CommandResult(
        commandId = "c",
        requestId = "r",
        correlationId = "c",
        ref = AggregateType("shop", "cart").ref("t", "c-1"),
        hop = Hop.committed("shop"),
        function = FunctionInfo(FunctionKind.COMMAND, "shop", "cart", "AddItem"),
        status = status,
        error = error,
        signalTime = 0,
    )

    data class AddItem(val item: String)

    private val cart = AggregateType("shop", "cart")

    @Test
    fun `a command request is a value that checks its facts`() {
        val request = CommandRequest.of(
            AddItem("apple"),
            aggregateId = "c-1",
            type = cart,
            targetScope = TargetScope.of("t", Scope("o")),
            wait = WaitPlan.COMMITTED,
            timeout = 2.seconds,
            requestId = "r-1",
            expectedVersion = 3,
        )
        request.assert().isEqualTo(
            CommandRequest.of(
                AddItem("apple"),
                "c-1",
                cart,
                TargetScope.of("t", Scope("o")),
                WaitPlan.COMMITTED,
                2.seconds,
                "r-1",
                3
            ),
        )
        request.hashCode().assert().isEqualTo(request.toBuilder().build().hashCode())
        request.assert().isEqualTo(request)
        request.assert().isNotEqualTo(CommandRequest.of(AddItem("apple")))
        request.assert().isNotEqualTo("request")
        request.toString().assert().contains("requestId=r-1").contains("targetScope=")
        request.plan.assert().isEqualTo(WaitPlan.COMMITTED.within(2.seconds))
        CommandRequest.of(AddItem("apple")).plan.assert().isNull()
        CommandRequest.of(
            AddItem("apple"),
            timeout = 2.seconds
        ).plan.assert().isEqualTo(WaitPlan.DEFAULT.within(2.seconds))
        assertThrows<IllegalArgumentException> { CommandRequest.of(AddItem("a"), timeout = 0.seconds) }
        assertThrows<IllegalArgumentException> { CommandRequest.of(AddItem("a"), timeout = 500.microseconds) }
        assertThrows<IllegalArgumentException> { CommandRequest.of(AddItem("a"), timeout = Duration.INFINITE) }
        CommandRequest.of(AddItem("a"), timeout = 1.milliseconds).plan.assert()
            .isEqualTo(WaitPlan.DEFAULT.within(1.milliseconds))
        assertThrows<IllegalArgumentException> { CommandRequest.of(AddItem("a"), requestId = " ") }
        assertThrows<IllegalArgumentException> { CommandRequest.of(AddItem("a"), expectedVersion = -1) }
        assertThrows<IllegalArgumentException> { CommandRequest.of(AddItem("a"), targetScope = TargetScope.of("")) }
        assertThrows<IllegalArgumentException> { CommandRequest.of(AddItem("a"), aggregateId = " ") }
        assertThrows<IllegalArgumentException> {
            CommandRequest.of(
                Command("c", "r", cart.ref("t", "c-1"), AddItem("a"))
            )
        }
            .message.assert().contains("not a Command")
        assertThrows<IllegalArgumentException> { CommandRequest.of(CancelSchedule("k")) }
            .message.assert().contains("schedule command")
    }

    @Test
    fun `a builder sets each field, checks them as the constructor does, and a request keeps its own when rebuilt`() {
        val built = CommandRequest.builder(AddItem("apple")).aggregateId("c-1").type(cart)
            .targetScope(
                TargetScope.of("t", Scope("o"))
            ).wait(WaitPlan.ACCEPTED).timeout(1.seconds).requestId("r-1").expectedVersion(0)
            .build()
        built.assert().isEqualTo(
            CommandRequest.of(
                AddItem("apple"),
                "c-1",
                cart,
                TargetScope.of("t", Scope("o")),
                WaitPlan.ACCEPTED,
                1.seconds,
                "r-1",
                0
            ),
        )
        assertThrows<IllegalArgumentException> { CommandRequest.builder(AddItem("a")).requestId("").build() }
        // A request changed through its builder keeps its request id, so a retry stays the same request.
        built.toBuilder().wait(WaitPlan.COMMITTED).build().requestId.assert().isEqualTo("r-1")
    }

    @Test
    fun `a request to a ref takes its type, its id when assigned, and its tenant as the target`() {
        CommandRequest.to(cart.ref("t", "c-1"), AddItem("apple")).assert()
            .isEqualTo(
                CommandRequest.of(AddItem("apple"), aggregateId = "c-1", type = cart, targetScope = TargetScope.of("t"))
            )
        CommandRequest.to(cart.unassigned("t"), AddItem("apple")).aggregateId.assert().isNull()
        CommandRequest.builder(cart.ref("t", "c-1"), AddItem("apple")).requestId("r-1").build().requestId
            .assert().isEqualTo("r-1")
    }

    @Test
    fun `a request's type is its own, else the one type that decides its command's class`() {
        val other = AggregateType("shop", "basket")
        typeOf(CommandRequest.of(AddItem("a"), type = other)) { listOf(cart) }.assert().isEqualTo(other)
        typeOf(CommandRequest.of(AddItem("a"))) { listOf(cart, cart) }.assert().isEqualTo(cart)
        assertThrows<Misuse.Argument> { typeOf(CommandRequest.of(AddItem("a"))) { emptyList() } }
            .message.assert().contains("decided by no aggregate", "set CommandRequest.type")
        assertThrows<Misuse.Argument> { typeOf(CommandRequest.of(AddItem("a"))) { listOf(cart, other) } }
            .message.assert().contains("several aggregates", "shop.basket", "set CommandRequest.type")
        assertThrows<Misuse.Argument> { typeOf(CommandRequest.of(DeleteAggregate(), "c-1")) { listOf(cart) } }
            .message.assert().isEqualTo(
                "DeleteAggregate is a lifecycle command every aggregate takes: set CommandRequest.type."
            )
        typeOf(CommandRequest.of(DeleteAggregate(), "c-1", type = cart)) { emptyList() }.assert().isEqualTo(cart)
    }

    @Test
    fun `the shorthands send a request of the command and the id, and a builder takes a Java timeout`(): Unit =
        runBlocking {
            val sent = mutableListOf<CommandRequest<*>>()
            val client = object : CommandClient {
                override fun of(caller: Caller): CommandClient = this

                override suspend fun send(request: CommandRequest<*>): CommandResult = throw Answered(
                    request.also { sent += it }
                )

                override suspend fun wait(request: CommandRequest<*>): CommandResult = throw Answered(
                    request.also { sent += it }
                )

                override fun stream(request: CommandRequest<*>): Flow<CommandResult> = flow { sent += request }
            }
            runCatching { client.send(AddItem("a"), "c-1") }
            runCatching { client.wait(AddItem("b")) }
            client.stream(AddItem("c"), "c-3").toList()
            sent.assert().containsExactly(
                CommandRequest.of(AddItem("a"), "c-1"),
                CommandRequest.of(AddItem("b")),
                CommandRequest.of(AddItem("c"), "c-3"),
            )
            CommandRequest.builder(AddItem("d")).timeout(java.time.Duration.ofSeconds(2)).build().timeout
                .assert().isEqualTo(2.seconds)
            CommandRequest.builder(AddItem("d")).timeout(null).build().timeout.assert().isNull()
            assertThrows<IllegalArgumentException> { CommandRequest.of(CommandRequest.of(AddItem("e"))) }
        }

    private class Answered(val request: CommandRequest<*>) : RuntimeException()

    @Test
    fun `send takes a request that waits for no more than acceptance`() {
        sendable(CommandRequest.of(AddItem("a"), timeout = 2.seconds)).timeout.assert().isEqualTo(2.seconds)
        sendable(CommandRequest.of(AddItem("a"), wait = WaitPlan.ACCEPTED))
        assertThrows<Misuse.Argument> { sendable(CommandRequest.of(AddItem("a"), wait = WaitPlan.COMMITTED)) }
            .message.assert().isEqualTo("send answers on acceptance: use wait() for the plan committed.")
        // A chain of hops, even one that starts at acceptance, waits for more.
        val chain = WaitPlan.of(Hop.accepted(), Hop.committed())
        assertThrows<Misuse.Argument> { sendable(CommandRequest.of(AddItem("a"), wait = chain)) }
    }

    @Test
    fun `a hop past the commit is a handled one, or one in another context than the command's`() {
        val within = listOf(
            null,
            WaitPlan.DEFAULT,
            WaitPlan.DEFAULT.within(2.seconds),
            WaitPlan.ACCEPTED,
            WaitPlan.COMMITTED,
            WaitPlan.of(Hop.accepted("shop"), Hop.committed("shop")),
        )
        within.map { hopPastCommit(cart, it) }.assert().containsOnlyNulls()
        val past = listOf(
            WaitPlan.SNAPSHOT to Hop.snapshot(),
            WaitPlan.of(Hop.queryable("shop")) to Hop.queryable("shop"),
            WaitPlan.of(Hop.committed(), Hop.handled("Audit.onItem"), Hop.committed("stock")) to
                Hop.handled("Audit.onItem"),
            WaitPlan.of(Hop.committed("stock")) to Hop.committed("stock"),
            WaitPlan.of(Hop.accepted("stock")) to Hop.accepted("stock"),
        )
        past.map { (plan, _) -> hopPastCommit(cart, plan) }.assert().isEqualTo(past.map { (_, hop) -> hop })
    }

    @Test
    fun `a target tenant that is the caller's own changes nothing`() {
        targetTenantOf(CommandRequest.to(cart.ref("t", "c-1"), AddItem("a")), "t").assert().isNull()
        targetTenantOf(CommandRequest.to(cart.ref("t2", "c-1"), AddItem("a")), "t").assert().isEqualTo("t2")
        targetTenantOf(CommandRequest.of(AddItem("a")), "t").assert().isNull()
    }

    @Test
    fun `beside a scope a target tenant that is the caller's own stays named (#7564)`() {
        fun beside(tenant: String?) = CommandRequest.builder(AddItem("a"))
            .targetScope(TargetScope.of(tenant, Scope("(system)"))).build()
        targetTenantOf(beside("t"), "t").assert().isEqualTo("t")
        targetTenantOf(beside("t2"), "t").assert().isEqualTo("t2")
        targetTenantOf(beside(null), "t").assert().isNull()
    }

    @Test
    fun `a rejection should carry its error and violations, so a caller reads them without the result's`() {
        val blank = Violation.of("item", "not-blank", "blank")
        val invalid = ErrorInfo.of("wow.command.invalid", "Invalid.", listOf(blank))
        val rejected = CommandRejectedException(result(CommandResult.Status.REJECTED, invalid))
        rejected.error.assert().isEqualTo(invalid)
        rejected.violations.assert().containsExactly(blank)
        CommandRejectedException(result(CommandResult.Status.REJECTED)).violations.assert().isEmpty()
    }

    @Test
    fun `a rejection and a problem say what happened`() {
        val rejected = CommandRejectedException(result(CommandResult.Status.REJECTED))
        rejected.code.assert().isEqualTo("shop.cart.full")
        rejected.message.assert().contains("shop.cart/t/c-1").contains("Full.")
        rejected.requestId.assert().isNull()
        assertThrows<IllegalArgumentException> { CommandRejectedException(result(CommandResult.Status.FAILED)) }
        val problem = WowProblemException("wow.command.busy", 429, RetryAdvice.SAME_REQUEST, 1.seconds, "Busy.")
        problem.result.assert().isNull()
        problem.cause.assert().isNull()
        problem.message.assert().isEqualTo("Busy.")
        problem.retryAfter.assert().isEqualTo(1.seconds)
        problem.relayed.assert().isFalse()
        problem.requestId.assert().isNull()
        val relayed = WowProblemException(
            "wow.auth.unauthenticated",
            401,
            RetryAdvice.NONE,
            null,
            "Relayed.",
            result = null,
            cause = null,
            violations = emptyList(),
            relayed = true, challenges = emptyList(),
        )
        relayed.relayed.assert().isTrue()
    }

    @Test
    fun `a problem says what a retry may do`() {
        WowProblemException(
            "wow.command.busy",
            429,
            RetryAdvice.SAME_REQUEST,
            1.seconds,
            "Busy."
        ).retryable.assert().isTrue()
        WowProblemException(
            "wow.query.busy",
            429,
            RetryAdvice.NEW_REQUEST,
            1.seconds,
            "Busy."
        ).retryable.assert().isTrue()
        WowProblemException("wow.command.failed", 500, RetryAdvice.NONE, null, "Failed.").retryable.assert().isFalse()
        WireNames.namesOf<RetryAdvice>().assert().containsExactly("none", "same-request", "new-request")
    }
}
