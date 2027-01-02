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

package me.ahoo.wow.kernel

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.api.subscribe.call
import me.ahoo.wow.api.subscribe.schedule
import me.ahoo.wow.spi.id.IdGenerators
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes

/** Decision D193: a saga's synchronous call goes through the context's [CommandCalls], its failures typed. */
class SagaCallTest {
    private val order = AggregateType("shop", "order")
    private val stock = AggregateType("inventory", "stock")
    private val event = StateEvent(
        order.ref("t", "o-1"),
        3,
        "c-3",
        "r-3",
        "shop.order.Place",
        1L,
        listOf("placed"),
        "state",
        scope = Scope("alice"),
        causation = Causation("root", "shop.order/t/o-0@1"),
        operator = Operator("alice", "t"),
    )
    private val execution = ExecutionId(event.ref.type.context, "OrderSaga.onPlaced", event.ref, 3)

    private fun result(command: Command<*>, status: CommandResult.Status) = CommandResult(
        commandId = command.id,
        requestId = command.requestId,
        correlationId = "root",
        ref = command.ref,
        hop = Hop.committed("inventory"),
        function = FunctionInfo(FunctionKind.COMMAND, "inventory", "stock", "Reserve"),
        status = status,
        version = 2,
        error = if (status == CommandResult.Status.SUCCEEDED) null else ErrorInfo("inventory.stock.short", "Short."),
        signalTime = 1L,
    )

    private inline fun <reified T : Throwable> thrown(block: () -> Unit): T {
        val failure = runCatching(block).exceptionOrNull()
        return failure as? T ?: throw AssertionError("Expected a ${T::class.simpleName} but got $failure.", failure)
    }

    @Test
    fun `a call should return the target's result when it succeeded`(): Unit = runBlocking {
        val called = mutableListOf<Command<*>>()
        val context = contextOf(
            FunctionKind.SAGA,
            execution.context,
            execution.subscription,
            event,
            calls = CommandCalls {
                called += it
                result(it, CommandResult.Status.SUCCEEDED)
            },
            codec = EventCodec(),
        ) as SagaContext
        val answer = context.call(CommandRequest.to(stock.ref("t", "mug"), "reserve"))
        answer.version.assert().isEqualTo(2)
        val command = called.single()
        // The call is a derived command of the execution: deterministic, the commit's operator and scope.
        command.id.assert().isEqualTo(
            ExecutionSagaContext.derivedId(execution, stock.ref("t", "mug"), String::class.java)
        )
        command.operator.assert().isEqualTo(Operator("alice", "t"))
        command.scope.assert().isEqualTo(Scope("alice"))
    }

    @Test
    fun `a call to a ref should go to the aggregate it names, as the request of that ref`(): Unit = runBlocking {
        val called = mutableListOf<Command<*>>()
        val context = contextOf(
            FunctionKind.SAGA,
            execution.context,
            execution.subscription,
            event,
            calls = CommandCalls {
                called += it
                result(it, CommandResult.Status.SUCCEEDED)
            },
            codec = EventCodec(),
        ) as SagaContext
        context.call("reserve", to = stock.ref("t", "mug")).version.assert().isEqualTo(2)
        called.single().ref.assert().isEqualTo(stock.ref("t", "mug"))
    }

    data class Remind(val sku: String)

    @Test
    fun `a schedule naming a target scope should derive its command in that scope`() {
        val context = ExecutionSagaContext(
            execution,
            event,
            IdGenerators.DEFAULT,
            CommandTypes.SIMPLE_NAMES,
            EventCodec()
        )
        context.schedule(
            "remind",
            ScheduleRule.after(5.minutes),
            CommandRequest.builder(stock.ref("t", "mug"), Remind("mug"))
                .targetScope(TargetScope.of("t", Scope("bob")))
                .build(),
        )
        // A schedule of a creation names no id, in the commit's scope.
        context.schedule("later", ScheduleRule.after(5.minutes), Remind("cup")) { type(stock) }
        context.commandsOf(emptyList()).map { it.ref to it.scope }.assert().containsExactly(
            stock.ref("t", "mug") to Scope("bob"),
            stock.unassigned("t") to event.scope,
        )
    }

    @Test
    fun `a call the target refused should be a typed rejection`(): Unit = runBlocking {
        val context = ExecutionSagaContext(
            execution,
            event,
            IdGenerators.DEFAULT,
            CommandTypes.SIMPLE_NAMES,
            EventCodec(),
            calls = CommandCalls { result(it, CommandResult.Status.REJECTED) },
        )
        val request = CommandRequest.to(stock.ref("t", "mug"), "reserve")
        val rejected = thrown<CommandRejectedException> { runBlocking { context.call(request) } }
        rejected.result.ref.assert().isEqualTo(stock.ref("t", "mug"))
        rejected.code.assert().isEqualTo("inventory.stock.short")
        rejected.message!!.assert().contains("inventory.stock.short")
    }

    @Test
    fun `a call that failed at the target or reached no result should be a typed failure`(): Unit = runBlocking {
        val failing = ExecutionSagaContext(
            execution,
            event,
            IdGenerators.DEFAULT,
            CommandTypes.SIMPLE_NAMES,
            EventCodec(),
            calls = CommandCalls { result(it, CommandResult.Status.FAILED) },
        )
        val failed = thrown<WowProblemException> {
            runBlocking { failing.call(CommandRequest.to(stock.ref("t", "mug"), "reserve")) }
        }
        failed.result!!.status.assert().isEqualTo(CommandResult.Status.FAILED)
        failed.code.assert().isEqualTo("inventory.stock.short")
        failed.status.assert().isEqualTo(CommandCalls.FAILED_STATUS)
        failed.retryable.assert().isTrue()
        failed.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        // A newer target's status this node does not know says neither that it succeeded nor that it failed: retried.
        val newer = ExecutionSagaContext(
            execution,
            event,
            IdGenerators.DEFAULT,
            CommandTypes.SIMPLE_NAMES,
            EventCodec(),
            calls = CommandCalls { result(it, CommandResult.Status.UNKNOWN) },
        )
        val unknown = thrown<WowProblemException> {
            runBlocking { newer.call(CommandRequest.to(stock.ref("t", "mug"), "reserve")) }
        }
        unknown.result!!.status.assert().isEqualTo(CommandResult.Status.UNKNOWN)
        unknown.message!!.assert().contains("a status this node does not know: whether it committed is unknown")
        unknown.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        unknown.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        // Without a client, a call names the configuration it lacks.
        val unconfigured = ExecutionSagaContext(execution, event)
        val missing = thrown<WowProblemException> {
            runBlocking { unconfigured.call(CommandRequest.to(stock.ref("t", "mug"), "reserve")) }
        }
        missing.message!!.assert().contains("wow.peers.inventory.url")
        missing.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
        missing.result.assert().isNull()
        val dotted = thrown<WowProblemException> {
            runBlocking {
                unconfigured.call(CommandRequest.to(AggregateType("acme.billing", "invoice").ref("t", "i-1"), "charge"))
            }
        }
        dotted.message!!.assert().contains("wow.peers.[acme.billing].url")
        // A call waits for its commit, nothing else.
        assertThrownBy<InvalidDerivedRequestException> {
            runBlocking {
                unconfigured.call(
                    CommandRequest.builder(stock.ref("t", "mug"), "reserve").wait(WaitPlan.COMMITTED).build(),
                )
            }
        }.hasMessageContaining("with a wait (CommandRequest.wait)")
    }

    @Test
    fun `a rejected call result should need a REJECTED status`() {
        val command = Command("c", "r", stock.ref("t", "mug"), "reserve")
        assertThrownBy<IllegalArgumentException> {
            CommandRejectedException(result(command, CommandResult.Status.FAILED))
        }
    }
}
