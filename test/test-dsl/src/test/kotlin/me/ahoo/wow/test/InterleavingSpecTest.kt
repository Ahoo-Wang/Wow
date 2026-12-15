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

package me.ahoo.wow.test

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.api.subscribe.StateTypedEvent
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.SagaMemberBinding
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes

/** Interleaving checks for a saga's separate subscriptions (#7455). */
class InterleavingSpecTest {
    private data class OrderState(val id: String)
    private data class OrderAwaitingValidation(val sku: String)
    private data class OrderCancelled(val sku: String)
    private data class OrderConfirmed(val sku: String)
    private data class OrderUnrelated(val note: String)

    private data class ReserveStock(val orderId: String, val sku: String)
    private data class ReleaseReservation(val orderId: String, val sku: String)
    private data class CommitReservation(val orderId: String, val sku: String)
    private data class AdjustStock(val delta: Int)
    private data class RefreshView(val orderId: String)
    private data class CancelOrder(val reason: String)
    private data class RefundPayment(val orderId: String)

    private val orderType = AggregateType("eshop-ordering", "order")
    private val stockType = AggregateType("eshop-inventory", "stock")
    private val paymentType = AggregateType("eshop-payment", "payment")
    private val order = orderType.ref("t-1", "o-1")
    private val stock = stockType.ref("t-1", "p-1")
    private val otherStock = stockType.ref("t-1", "p-2")
    private val payment = paymentType.ref("t-1", "pay-1")

    private val orderModel: AggregateModel<OrderState> = aggregate("eshop-ordering", "order") {
        initial { OrderState(it.id) }
        decide<CancelOrder> { _, _ -> Decision.events(OrderCancelled("p-1")) }
        evolve<OrderCancelled> { }
    }

    private fun racingHandlers(): List<ProcessorBinding<*>> = listOf(
        ProcessorBinding.saga<OrderState>(
            processor = "OrderSaga",
            function = "onAwaiting",
            stateType = OrderState::class.java,
            eventType = OrderAwaitingValidation::class.java,
            derives = listOf(ReserveStock::class.java),
            context = "eshop-ordering",
        ) { event, _ ->
            event.events.filterIsInstance<OrderAwaitingValidation>().map {
                CommandRequest.to(stockType.ref(event.ref.tenantId, it.sku), ReserveStock(event.ref.id, it.sku))
            }
        },
        ProcessorBinding.saga<OrderState>(
            processor = "OrderSaga",
            function = "onCancelled",
            stateType = OrderState::class.java,
            eventType = OrderCancelled::class.java,
            derives = listOf(ReleaseReservation::class.java),
            context = "eshop-ordering",
        ) { event, _ ->
            event.events.filterIsInstance<OrderCancelled>().map {
                CommandRequest.to(stockType.ref(event.ref.tenantId, it.sku), ReleaseReservation(event.ref.id, it.sku))
            }
        },
    )

    private fun sharedHandlers(): List<ProcessorBinding<*>> = listOf(
        ProcessorBinding.sharedSaga(
            processor = "OrderSaga",
            subscription = "stock",
            stateType = OrderState::class.java,
            members = listOf(
                SagaMemberBinding.of<OrderState, OrderAwaitingValidation>(
                    processor = "OrderSaga",
                    function = "onAwaiting",
                    eventType = OrderAwaitingValidation::class.java,
                    derives = listOf(ReserveStock::class.java),
                ) { typed: StateTypedEvent<OrderState, OrderAwaitingValidation>, _ ->
                    listOf(
                        CommandRequest.to(
                            stockType.ref(typed.ref.tenantId, typed.event.sku),
                            ReserveStock(typed.ref.id, typed.event.sku),
                        ),
                    )
                },
                SagaMemberBinding.of<OrderState, OrderCancelled>(
                    processor = "OrderSaga",
                    function = "onCancelled",
                    eventType = OrderCancelled::class.java,
                    derives = listOf(ReleaseReservation::class.java),
                ) { typed: StateTypedEvent<OrderState, OrderCancelled>, _ ->
                    listOf(
                        CommandRequest.to(
                            stockType.ref(typed.ref.tenantId, typed.event.sku),
                            ReleaseReservation(typed.ref.id, typed.event.sku),
                        ),
                    )
                },
            ),
            context = "eshop-ordering",
        ),
    )

    @Test
    fun `separate subscriptions sending to one target should fail expectSameOrderAtEachTarget`() {
        val v1 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 1)
        val v2 = stateEvent(order, OrderState("o-1"), OrderCancelled("p-1"), version = 2)
        sagaSpec(racingHandlers()) {
            whenCommitsInterleaved(v1, v2) {
                targets.assert().containsExactly(stock)
                inOrder[stock]!!.map { it.body }.assert().containsExactly(
                    ReserveStock("o-1", "p-1"),
                    ReleaseReservation("o-1", "p-1"),
                )
                sequencesAt(stock).map { seq -> seq.map { it.body.javaClass.simpleName } }.assert().containsExactly(
                    listOf("ReserveStock", "ReleaseReservation"),
                    listOf("ReleaseReservation", "ReserveStock"),
                )
                assertThrownBy<AssertionError> { expectSameOrderAtEachTarget() }
                    .hasMessage(
                        "Separate subscriptions can interleave commands out of order:\n" +
                            "  $stock can receive [ReleaseReservation, ReserveStock] " +
                            "(in order: [ReserveStock, ReleaseReservation])",
                    )
                assertThrownBy<AssertionError> { expectSameOrderAt(stock) }
                    .hasMessageContaining("$stock can receive [ReleaseReservation, ReserveStock]")
                // Untouched targets have no commands and pass cleanly.
                sequencesAt(otherStock).assert().isEmpty()
                expectSameOrderAt(otherStock)
            }
        }
    }

    @Test
    fun `a shared ordered subscription should pass expectSameOrderAtEachTarget`() {
        val v1 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 1)
        val v2 = stateEvent(order, OrderState("o-1"), OrderCancelled("p-1"), version = 2)
        sagaSpec(sharedHandlers()) {
            whenCommitsInterleaved(v1, v2) {
                targets.assert().containsExactly(stock)
                sequencesAt(stock).assert().hasSize(1)
                expectSameOrderAtEachTarget()
                expectSameOrderAt(stock)
            }
        }
    }

    @Test
    fun `separate subscriptions targeting distinct aggregates should pass expectSameOrderAtEachTarget`() {
        val handlers = listOf(
            ProcessorBinding.saga<OrderState>(
                "OrderSaga",
                "onAwaiting",
                OrderState::class.java,
                eventType = OrderAwaitingValidation::class.java,
                derives = listOf(ReserveStock::class.java),
            ) { event, _ ->
                listOf(CommandRequest.to(stock, ReserveStock(event.ref.id, "p-1")))
            },
            ProcessorBinding.saga<OrderState>(
                "OrderSaga",
                "onCancelled",
                OrderState::class.java,
                eventType = OrderCancelled::class.java,
                derives = listOf(RefundPayment::class.java),
            ) { event, _ ->
                listOf(CommandRequest.to(payment, RefundPayment(event.ref.id)))
            },
        )
        val v1 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 1)
        val v2 = stateEvent(order, OrderState("o-1"), OrderCancelled("p-1"), version = 2)
        sagaSpec(handlers) {
            whenCommitsInterleaved(v1, v2) {
                targets.assert().containsExactly(stock, payment)
                expectSameOrderAtEachTarget()
            }
        }
    }

    @Test
    fun `three separate subscriptions racing on one target and two commits on one subscription should report all races`() {
        val threeHandlers = racingHandlers() + ProcessorBinding.saga<OrderState>(
            processor = "OrderSaga",
            function = "onConfirmed",
            stateType = OrderState::class.java,
            eventType = OrderConfirmed::class.java,
            derives = listOf(CommitReservation::class.java),
            context = "eshop-ordering",
        ) { event, _ ->
            event.events.filterIsInstance<OrderConfirmed>().map {
                CommandRequest.to(stockType.ref(event.ref.tenantId, it.sku), CommitReservation(event.ref.id, it.sku))
            }
        }
        val v1 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 1)
        val v2 = stateEvent(order, OrderState("o-1"), OrderCancelled("p-1"), version = 2)
        val v3 = stateEvent(order, OrderState("o-1"), OrderConfirmed("p-1"), version = 3)
        sagaSpec(threeHandlers) {
            whenCommitsInterleaved(v1, v2, v3) {
                sequencesAt(stock).assert().hasSize(6)
                assertThrownBy<AssertionError> { expectSameOrderAtEachTarget() }
                    .hasMessageContaining("$stock can receive [CommitReservation, ReleaseReservation, ReserveStock]")
                    .hasMessageContaining("and 4 more differing orders")
            }
        }

        // Two commands from one subscription + one from another = 3 interleavings (1 baseline + 2 differing -> "1 more differing order").
        val c1 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 1)
        val c2 = stateEvent(order, OrderState("o-1"), OrderCancelled("p-1"), version = 2)
        val c3 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 3)
        sagaSpec(racingHandlers()) {
            whenCommitsInterleaved(c1, c2, c3) {
                sequencesAt(stock).assert().hasSize(3)
                assertThrownBy<AssertionError> { expectSameOrderAtEachTarget() }
                    .hasMessageContaining("and 1 more differing order")
            }
        }
    }

    @Test
    fun `same command class with differing bodies should be detected and shown with bodies`() {
        val handlers = listOf(
            ProcessorBinding.saga<OrderState>(
                "OrderSaga",
                "onAwaiting",
                OrderState::class.java,
                eventType = OrderAwaitingValidation::class.java,
                derives = listOf(AdjustStock::class.java),
            ) { _, _ -> listOf(CommandRequest.to(stock, AdjustStock(10))) },
            ProcessorBinding.saga<OrderState>(
                "OrderSaga",
                "onCancelled",
                OrderState::class.java,
                eventType = OrderCancelled::class.java,
                derives = listOf(AdjustStock::class.java),
            ) { _, _ -> listOf(CommandRequest.to(stock, AdjustStock(-5))) },
        )
        val v1 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 1)
        val v2 = stateEvent(order, OrderState("o-1"), OrderCancelled("p-1"), version = 2)
        sagaSpec(handlers) {
            whenCommitsInterleaved(v1, v2) {
                assertThrownBy<AssertionError> { expectSameOrderAtEachTarget() }
                    .hasMessageContaining("AdjustStock {\"delta\":-5}")
                    .hasMessageContaining("AdjustStock {\"delta\":10}")
            }
        }
    }

    @Test
    fun `separate subscriptions deriving identical command bodies should pass expectSameOrderAtEachTarget`() {
        val handlers = listOf(
            ProcessorBinding.saga<OrderState>(
                "OrderSaga",
                "onAwaiting",
                OrderState::class.java,
                eventType = OrderAwaitingValidation::class.java,
                derives = listOf(RefreshView::class.java),
            ) { event, _ -> listOf(CommandRequest.to(stock, RefreshView(event.ref.id))) },
            ProcessorBinding.saga<OrderState>(
                "OrderSaga",
                "onCancelled",
                OrderState::class.java,
                eventType = OrderCancelled::class.java,
                derives = listOf(RefreshView::class.java),
            ) { event, _ -> listOf(CommandRequest.to(stock, RefreshView(event.ref.id))) },
        )
        val v1 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 1)
        val v2 = stateEvent(order, OrderState("o-1"), OrderCancelled("p-1"), version = 2)
        sagaSpec(handlers) {
            whenCommitsInterleaved(v1, v2) {
                sequencesAt(stock).assert().hasSize(1)
                expectSameOrderAtEachTarget()
            }
        }
    }

    @Test
    fun `schedule and cancel across separate subscriptions should be checked for interleaving`() {
        val scheduleHandlers = listOf(
            ProcessorBinding.saga<OrderState>(
                "OrderSaga",
                "onAwaiting",
                OrderState::class.java,
                eventType = OrderAwaitingValidation::class.java,
                schedules = listOf(CancelOrder::class.java),
                context = "eshop-ordering",
            ) { event, context ->
                context.schedule(
                    "expire",
                    ScheduleRule.after(15.minutes),
                    CommandRequest.to(event.ref, CancelOrder("timeout")),
                )
                emptyList()
            },
            ProcessorBinding.saga<OrderState>(
                "OrderSaga",
                "onCancelled",
                OrderState::class.java,
                eventType = OrderCancelled::class.java,
                context = "eshop-ordering",
            ) { event, context ->
                context.cancelSchedule("expire", event.ref)
                emptyList()
            },
        )
        val v1 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 1)
        val v2 = stateEvent(order, OrderState("o-1"), OrderCancelled("p-1"), version = 2)
        sagaSpec(scheduleHandlers) {
            givenAggregate(orderModel, order)
            whenCommitsInterleaved(v1, v2) {
                assertThrownBy<AssertionError> { expectSameOrderAtEachTarget() }
                    .hasMessageContaining("can receive [CancelSchedule, SetSchedule]")
            }
        }
    }

    @Test
    fun `synchronous calls racing with derived commands should be checked for interleaving`() {
        val callHandlers = listOf(
            ProcessorBinding.saga<OrderState>(
                "OrderSaga",
                "onAwaiting",
                OrderState::class.java,
                eventType = OrderAwaitingValidation::class.java,
                calls = listOf(ReserveStock::class.java),
            ) { event, context ->
                context.call(CommandRequest.to(stock, ReserveStock(event.ref.id, "p-1")))
                emptyList()
            },
            ProcessorBinding.saga<OrderState>(
                "OrderSaga",
                "onCancelled",
                OrderState::class.java,
                eventType = OrderCancelled::class.java,
                derives = listOf(ReleaseReservation::class.java),
            ) { event, _ ->
                listOf(CommandRequest.to(stock, ReleaseReservation(event.ref.id, "p-1")))
            },
        )
        val v1 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 1)
        val v2 = stateEvent(order, OrderState("o-1"), OrderCancelled("p-1"), version = 2)
        sagaSpec(callHandlers) {
            whenCommitsInterleaved(v1, v2) {
                assertThrownBy<AssertionError> { expectSameOrderAtEachTarget() }
                    .hasMessageContaining("$stock can receive [ReleaseReservation, ReserveStock]")
            }
        }
    }

    @Test
    fun `whenCommitsInterleaved should work inside sagaSpecTests and handle skipped commits`() {
        val v1 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 1)
        val v2 = stateEvent(order, OrderState("o-1"), OrderUnrelated("noop"), version = 2)
        val v3 = stateEvent(order, OrderState("o-1"), OrderCancelled("p-1"), version = 3)
        val nodes = sagaSpecTests(racingHandlers()) {
            whenCommitsInterleaved(v1, v2, v3) {
                expectSameOrderAtEachTarget()
            }
        }.toList()
        val test = nodes.single() as DynamicTest
        test.displayName.assert().isEqualTo(
            "whenCommitsInterleaved(OrderAwaitingValidation, OrderUnrelated, OrderCancelled)"
        )
        assertThrownBy<AssertionError> { test.executable.execute() }
            .hasMessageContaining("$stock can receive [ReleaseReservation, ReserveStock]")
    }

    @Test
    fun `whenCommitsInterleaved should validate processor kind, commits, versions and subscribers`() {
        val v1 = stateEvent(order, OrderState("o-1"), OrderAwaitingValidation("p-1"), version = 1)
        val v1Again = stateEvent(order, OrderState("o-1"), OrderCancelled("p-1"), version = 1)
        val projection = ProcessorBinding.project(
            "OrderView",
            "onOrder",
            OrderState::class.java
        ) { _: StateEvent<OrderState>, _ -> }

        assertThrownBy<IllegalArgumentException> {
            projectionSpec(listOf(projection)) { whenCommitsInterleaved(v1) { expectSameOrderAtEachTarget() } }
        }.hasMessageContaining("Only a saga")

        assertThrownBy<IllegalArgumentException> {
            sagaSpec(racingHandlers()) { whenCommitsInterleaved(emptyList()) { expectSameOrderAtEachTarget() } }
        }.hasMessageContaining("at least one commit")

        assertThrownBy<IllegalArgumentException> {
            sagaSpec(racingHandlers()) { whenCommitsInterleaved(v1, v1Again) { expectSameOrderAtEachTarget() } }
        }.hasMessageContaining("strictly increasing version order")

        val foreign = stateEvent(payment, "not-an-order-state", OrderAwaitingValidation("p-1"), version = 1)
        assertThrownBy<AssertionError> {
            sagaSpec(racingHandlers()) { whenCommitsInterleaved(foreign) { expectSameOrderAtEachTarget() } }
        }.hasMessageContaining("No handler of OrderSaga reads")
    }
}
