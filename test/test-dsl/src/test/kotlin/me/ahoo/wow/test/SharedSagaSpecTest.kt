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
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ExecutionSagaContext
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.SagaMemberBinding
import org.junit.jupiter.api.Test

/** `sagaSpec` with shared ordered saga subscriptions (`@OnEvent(subscription = "…")`). */
class SharedSagaSpecTest {
    private data class OrderState(val id: String)
    private data class AwaitingValidation(val sku: String)
    private data class Cancelled(val sku: String)
    private data class Reserve(val sku: String)
    private data class Release(val sku: String)
    private data class Confirm(val sku: String)
    private data class CancelOrder(val reason: String)
    private data class CheckLimit(val sku: String)

    private val order = AggregateType("shop", "order").ref("t-1", "o-1")
    private val stock = AggregateType("inventory", "stock").ref("t-1", "sku-1")

    private fun handlers(): List<ProcessorBinding<*>> {
        val onRejected = RejectionBinding.of<Reserve>(
            "OrderSaga",
            "onReserveRejected",
            Reserve::class.java,
            derives = listOf(CancelOrder::class.java),
        ) { rejected, _ ->
            listOf(CommandRequest.to(rejected.source, CancelOrder(rejected.executionId.subscription)))
        }
        val onCallRejected = RejectionBinding.of<CheckLimit>(
            "OrderSaga",
            "onLimitRejected",
            CheckLimit::class.java,
            derives = listOf(CancelOrder::class.java),
        ) { rejected, _ ->
            listOf(CommandRequest.to(rejected.source, CancelOrder("call:${rejected.executionId.subscription}")))
        }
        val onCommitted = CommittedBinding.of<Reserve>(
            "OrderSaga",
            "onReserveCommitted",
            Reserve::class.java,
            derives = listOf(Confirm::class.java),
        ) { committed, _ ->
            listOf(CommandRequest.to(committed.source, Confirm(committed.executionId.subscription)))
        }
        return listOf(
            ProcessorBinding.sharedSaga(
                processor = "OrderSaga",
                subscription = "stock",
                stateType = OrderState::class.java,
                members = listOf(
                    SagaMemberBinding.of<OrderState, AwaitingValidation>(
                        "OrderSaga",
                        "onAwaiting",
                        AwaitingValidation::class.java,
                        derives = listOf(Reserve::class.java),
                        calls = listOf(CheckLimit::class.java),
                    ) { typed, ctx ->
                        if (typed.event.sku == "check") {
                            ctx.call(CommandRequest.to(stock, CheckLimit(typed.event.sku)))
                        }
                        listOf(CommandRequest.to(stock, Reserve(typed.event.sku)))
                    },
                    SagaMemberBinding.of<OrderState, Cancelled>(
                        "OrderSaga",
                        "onCancelled",
                        Cancelled::class.java,
                        derives = listOf(Release::class.java),
                    ) { typed, _ ->
                        listOf(CommandRequest.to(stock, Release(typed.event.sku)))
                    },
                ),
                rejections = listOf(onRejected, onCallRejected),
                commits = listOf(onCommitted),
                context = "shop",
            ),
        )
    }

    @Test
    fun `sagaSpec should preserve member execution identities for commands, receipts and call rejections`() {
        sagaSpec(handlers()) {
            val commit = stateEvent(order, OrderState("o-1"), AwaitingValidation("sku-1"), Cancelled("sku-1"))
            whenEvent(commit) {
                expectCommands(Reserve("sku-1"), Release("sku-1"))
                expectDeterministic()
                val reserve = commands[0]
                val release = commands[1]
                reserve.id.assert().isEqualTo(
                    ExecutionSagaContext.derivedId(
                        ExecutionId("shop", "OrderSaga.onAwaiting", order, 1),
                        stock,
                        Reserve::class.java,
                        eventIndex = 0,
                    ),
                )
                release.id.assert().isEqualTo(
                    ExecutionSagaContext.derivedId(
                        ExecutionId("shop", "OrderSaga.onCancelled", order, 1),
                        stock,
                        Release::class.java,
                        eventIndex = 1,
                    ),
                )
                whenRejected(reserve, code = "inventory.stock.short") {
                    expectCommand(CancelOrder("OrderSaga.onAwaiting"), to = order)
                }
                whenCommitted(reserve, version = 2) {
                    expectCommand(Confirm("OrderSaga.onAwaiting"), to = order)
                }
            }

            // Synchronous call rejection routes through the calling member's ExecutionId.
            answerCalls { cmd -> rejectedResult(cmd, "inventory.stock.limit", "over") }
            whenEvent(stateEvent(order, OrderState("o-1"), AwaitingValidation("check"))) {
                expectCommand(CancelOrder("call:OrderSaga.onAwaiting"), to = order)
            }
        }
    }

    @Test
    fun `handler option should invoke a single member of a shared subscription alone`() {
        sagaSpec(handlers()) {
            val commit = stateEvent(order, OrderState("o-1"), AwaitingValidation("sku-1"), Cancelled("sku-1"))

            // Selecting by member name runs only that member even when the commit matches other members too.
            whenEvent(commit, handler = "onCancelled") {
                expectHandledBy("onCancelled")
                expectCommands(Release("sku-1"))
                expectDeterministic()
                commands.single().id.assert().isEqualTo(
                    ExecutionSagaContext.derivedId(
                        ExecutionId("shop", "OrderSaga.onCancelled", order, 1),
                        stock,
                        Release::class.java,
                        eventIndex = 1,
                    ),
                )
            }

            // Qualified member name runs only that member and still routes rejections and commits.
            whenEvent(commit, handler = "OrderSaga.onAwaiting") {
                expectHandledBy("OrderSaga.onAwaiting")
                expectCommands(Reserve("sku-1"))
                whenRejected(commands.single(), code = "inventory.stock.short") {
                    expectCommand(CancelOrder("OrderSaga.onAwaiting"), to = order)
                }
                whenCommitted(commands.single(), version = 2) {
                    expectCommand(Confirm("OrderSaga.onAwaiting"), to = order)
                }
            }

            // Selecting by shared subscription name runs all matching members together.
            whenEvent(commit, handler = "stock") {
                expectHandledBy("stock")
                expectCommands(Reserve("sku-1"), Release("sku-1"))
            }

            assertThrownBy<IllegalArgumentException> {
                whenEvent(commit, handler = "missing") {}
            }.hasMessageContaining("stock").hasMessageContaining("onAwaiting").hasMessageContaining("onCancelled")
        }
    }
}
