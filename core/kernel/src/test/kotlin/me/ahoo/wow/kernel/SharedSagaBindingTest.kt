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
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.spi.id.IdGenerators
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.minutes

/** Shared ordered saga bindings in `:kernel`: member dispatch, identity preservation, validation, and calls. */
class SharedSagaBindingTest {
    private data class OrderState(val id: String)
    private data class Created(val sku: String)
    private data class Cancelled(val sku: String)
    private data class Unrelated(val note: String)
    private data class Reserve(val sku: String)
    private data class Release(val sku: String)
    private data class CheckLimit(val sku: String)

    private val orderType = AggregateType("shop", "order")
    private val stockType = AggregateType("inventory", "stock")
    private val orderRef = orderType.ref("t-1", "order-1")
    private val stockRef = stockType.ref("t-1", "sku-1")

    private fun eventOf(vararg events: Any): StateEvent<OrderState> = StateEvent(
        ref = orderRef,
        version = 3,
        commandId = "cmd-1",
        requestId = "req-1",
        commandType = "shop.order.Update",
        commitTime = 1_000L,
        events = events.toList(),
        state = OrderState("order-1"),
        causation = Causation("corr-1", "cmd-1"),
    )

    private fun sampleSharedBinding(trace: MutableList<String>): ProcessorBinding<OrderState> {
        val memberA = SagaMemberBinding.of<OrderState, Created>(
            processor = "OrderSaga",
            function = "onCreated",
            eventType = Created::class.java,
            derives = listOf(Reserve::class.java),
            schedules = listOf(Release::class.java),
        ) { typed, ctx ->
            trace += "A:${typed.eventIndex}:${ctx.executionId.subscription}:${ctx.invocationKey}"
            ctx.schedule("dl", ScheduleRule.after(5.minutes), CommandRequest.to(stockRef, Release(typed.event.sku)))
            listOf(CommandRequest.to(stockRef, Reserve(typed.event.sku)))
        }
        val memberB = SagaMemberBinding.of<OrderState, Cancelled>(
            processor = "OrderSaga",
            function = "onCancelled",
            eventType = Cancelled::class.java,
            derives = listOf(Release::class.java),
        ) { typed, ctx ->
            trace += "B:${typed.eventIndex}:${ctx.executionId.subscription}:${ctx.invocationKey}"
            ctx.cancelSchedule("dl", stockRef)
            listOf(CommandRequest.to(stockRef, Release(typed.event.sku)))
        }
        return ProcessorBinding.sharedSaga(
            processor = "OrderSaga",
            subscription = "stock",
            stateType = OrderState::class.java,
            members = listOf(memberA, memberB),
            context = "shop",
        )
    }

    @Test
    fun `sharedSaga should dispatch commit events in order and members in source order with standalone identities`(): Unit =
        runBlocking {
            val trace = ArrayList<String>()
            val shared = sampleSharedBinding(trace)

            shared.name.assert().isEqualTo("OrderSaga.stock")
            shared.isShared.assert().isTrue()
            shared.eventTypes.assert().containsExactly(Created::class.java, Cancelled::class.java)
            shared.skips(listOf(Unrelated("x"))).assert().isTrue()
            shared.skips(listOf(Created("sku-1"))).assert().isFalse()
            shared.skips(listOf(Cancelled("sku-1"))).assert().isFalse()
            shared.reading(listOf("peer.order")).members.assert().hasSize(2)
            shared.members.first().toString().assert().contains("OrderSaga.onCreated")

            val commit = eventOf(Created("sku-1"), Cancelled("sku-1"))
            val derived =
                shared.invokeShared("shop", commit, IdGenerators.DEFAULT, CommandTypes.SIMPLE_NAMES, EventCodec())
            val execA = ExecutionId("shop", "OrderSaga.onCreated", orderRef, 3)
            val execB = ExecutionId("shop", "OrderSaga.onCancelled", orderRef, 3)
            trace.assert().containsExactly(
                "A:0:OrderSaga.onCreated:$execA:0",
                "B:1:OrderSaga.onCancelled:$execB:1",
            )
            derived.map { it.command.body.javaClass.simpleName }.assert().containsExactly(
                "Reserve",
                "Release",
                "SetSchedule",
                "CancelSchedule",
            )
            derived.map { it.executionId }.assert().containsExactly(execA, execB, execA, execB)
            derived[0].command.id.assert().isEqualTo(
                ExecutionSagaContext.derivedId(execA, stockRef, Reserve::class.java, eventIndex = 0),
            )
            derived[1].command.id.assert().isEqualTo(
                ExecutionSagaContext.derivedId(execB, stockRef, Release::class.java, eventIndex = 1),
            )
            derived[2].command.id.assert().isEqualTo(
                ExecutionSagaContext.scheduleId(execA, stockRef, SetSchedule::class.java, "dl", 0, eventIndex = 0),
            )
            derived[3].command.id.assert().isEqualTo(
                ExecutionSagaContext.scheduleId(execB, stockRef, CancelSchedule::class.java, "dl", 0, eventIndex = 1),
            )
            val direct = shared.invoke(
                commit,
                ExecutionSagaContext(ExecutionId("shop", "OrderSaga.stock", orderRef, 3), commit),
            )
            direct.map { it.id }.assert().isEqualTo(derived.map { it.command.id })
        }

    private fun rejectedCallHandler(): CommandCalls = CommandCalls { cmd ->
        CommandResult(
            commandId = cmd.id,
            requestId = cmd.requestId,
            correlationId = "corr-1",
            ref = cmd.ref,
            hop = Hop.committed("inventory"),
            function = FunctionInfo(FunctionKind.COMMAND, "inventory", "stock", "CheckLimit"),
            status = CommandResult.Status.REJECTED,
            error = ErrorInfo("limit.exceeded", "over limit"),
            signalTime = 1L,
        )
    }

    @Test
    fun `invokeShared should run blocking members on virtual threads, enforce per-member sends, and tag call rejections`() {
        var ranOnVirtualThread = false
        val blockingMember = SagaMemberBinding.of<OrderState, Created>(
            processor = "OrderSaga",
            function = "onCreated",
            eventType = Created::class.java,
            blocking = true,
            calls = listOf(CheckLimit::class.java),
        ) { typed, ctx ->
            ranOnVirtualThread = Thread.currentThread().isVirtual
            ctx.call(CommandRequest.to(stockRef, CheckLimit(typed.event.sku)))
            emptyList()
        }
        val undeclaredMember = SagaMemberBinding.of<OrderState, Cancelled>(
            processor = "OrderSaga",
            function = "onCancelled",
            eventType = Cancelled::class.java,
            derives = listOf(Release::class.java),
        ) { typed, _ ->
            listOf(CommandRequest.to(stockRef, Reserve(typed.event.sku)))
        }
        val shared = ProcessorBinding.sharedSaga(
            processor = "OrderSaga",
            subscription = "stock",
            stateType = OrderState::class.java,
            members = listOf(blockingMember, undeclaredMember),
        )
        shared.blocking.assert().isTrue()

        val callFailure = assertThrows<MemberCallRejectedException> {
            runBlocking {
                shared.invokeShared(
                    contextName = "shop",
                    event = eventOf(Created("sku-1")),
                    ids = IdGenerators.DEFAULT,
                    commandTypes = CommandTypes.SIMPLE_NAMES,
                    codec = EventCodec(),
                    calls = { rejectedCallHandler() },
                )
            }
        }
        ranOnVirtualThread.assert().isTrue()
        callFailure.executionId.subscription.assert().isEqualTo("OrderSaga.onCreated")
        callFailure.rejected.assert().isInstanceOf(CommandRejectedException::class.java)

        assertThrows<UndeclaredSendException> {
            runBlocking {
                shared.invokeShared(
                    "shop",
                    eventOf(Cancelled("sku-1")),
                    IdGenerators.DEFAULT,
                    CommandTypes.SIMPLE_NAMES,
                    EventCodec(),
                )
            }
        }.subscription.assert().isEqualTo("OrderSaga.onCancelled")
    }

    private fun <E : Any> noopMember(processor: String, fn: String, type: Class<E>) =
        SagaMemberBinding.of<OrderState, E>(processor, fn, type) { _, _ -> emptyList() }

    @Test
    fun `sharedSaga and SagaMemberBinding should reject invalid shapes`() {
        val m1 = noopMember("OrderSaga", "onCreated", Created::class.java)
        val m2 = noopMember("OtherSaga", "onCancelled", Cancelled::class.java)
        val dup = noopMember("OrderSaga", "onCreated", Cancelled::class.java)
        val clash = noopMember("OrderSaga", "stock", Cancelled::class.java)

        assertThrownBy<IllegalArgumentException> { noopMember("", "onCreated", Created::class.java) }
        assertThrownBy<IllegalArgumentException> { noopMember("OrderSaga", "", Created::class.java) }
        assertThrownBy<IllegalArgumentException> {
            ProcessorBinding.sharedSaga("OrderSaga", "stock", OrderState::class.java, listOf(m1))
        }
        assertThrownBy<IllegalArgumentException> {
            ProcessorBinding.sharedSaga("OrderSaga", "stock", OrderState::class.java, listOf(m1, m2))
        }
        assertThrownBy<IllegalArgumentException> {
            ProcessorBinding.sharedSaga("OrderSaga", "stock", OrderState::class.java, listOf(m1, dup))
        }
        assertThrownBy<IllegalArgumentException> {
            ProcessorBinding.sharedSaga("OrderSaga", "stock", OrderState::class.java, listOf(m1, clash))
        }
        val nonShared = ProcessorBinding.saga<OrderState>("OrderSaga", "solo", OrderState::class.java) { _, _ ->
            emptyList()
        }
        assertThrownBy<IllegalArgumentException> {
            runBlocking {
                nonShared.invokeShared(
                    "shop",
                    eventOf(Created("a")),
                    IdGenerators.DEFAULT,
                    CommandTypes.SIMPLE_NAMES,
                    EventCodec(),
                )
            }
        }
        val shared = ProcessorBinding.sharedSaga(
            "OrderSaga",
            "stock",
            OrderState::class.java,
            listOf(m1, noopMember("OrderSaga", "onCancelled", Cancelled::class.java)),
        )
        assertThrownBy<IllegalArgumentException> {
            runBlocking {
                shared.invoke(
                    eventOf(Created("a")),
                    ExecutionContext(ExecutionId("shop", "OrderSaga.stock", orderRef, 3)),
                )
            }
        }
    }
}
