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

package me.ahoo.wow.runtime.schedule

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateIdSource.ASSIGNED
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.contract.ContractDirectory
import java.time.Instant
import kotlin.time.Duration.Companion.minutes

internal object ScheduleOpsFixtures {
    const val SHOP = "shop"
    const val SHOP_SERVICE = "shop-service"
    const val PAYMENT_GRACE_PERIOD = "payment-grace-period"
    val BASE_NOW: Instant = Instant.parse("2020-01-01T00:00:00Z")
    val orderType = AggregateType(SHOP, "order")
    val stockType = AggregateType(SHOP, "stock")

    data class PlaceOrder(val amount: Int)
    class PayOrder
    data class CancelOrder(val reason: String, val requireAfter: Long? = null)
    data class OrderPlaced(val amount: Int, val at: Long)
    class OrderPaid
    data class OrderCancelled(val reason: String, val at: Long)
    class OrderState {
        var status: String = "NEW"
        var cancelledAt: Long? = null
        var cancelReason: String? = null
        var cancelCount: Int = 0
    }

    data class ReceiveStock(val quantity: Int, val minEffectiveTime: Long? = null)
    data class StockReceived(val quantity: Int, val at: Long)
    class StockState {
        var quantity: Int = 0
        var lastReceivedAt: Long? = null
    }

    fun orderModel(recurring: Boolean = false): AggregateModel<OrderState> = aggregate(SHOP, "order") {
        initial { OrderState() }
        lifecycle()
        decide<PlaceOrder>(Creation.REQUIRED) { _, body ->
            val rule = if (recurring) {
                ScheduleRule.Cron("0 0 6 * * *")
            } else {
                ScheduleRule.after(30.minutes)
            }
            schedule(PAYMENT_GRACE_PERIOD, rule, CancelOrder("payment-timeout"))
            Decision.events(OrderPlaced(body.amount, now))
        }
        decide<PayOrder> { state, _ ->
            if (state.status != "AWAITING_PAYMENT") return@decide Decision.NoOp
            cancelSchedule(PAYMENT_GRACE_PERIOD)
            Decision.events(OrderPaid())
        }
        decide<CancelOrder> { state, body ->
            if (body.reason == "explode") {
                error("simulated decide failure")
            }
            if (state.status != "AWAITING_PAYMENT") {
                return@decide Decision.Rejected(Rejection("order.already-settled", "Order is ${state.status}."))
            }
            if (body.requireAfter != null && now < body.requireAfter) {
                return@decide Decision.Rejected(Rejection("order.not-overdue", "Not overdue at $now."))
            }
            Decision.events(OrderCancelled(body.reason, now))
        }
        evolve<OrderPlaced> { status = "AWAITING_PAYMENT" }
        evolve<OrderPaid> { status = "PAID" }
        evolve<OrderCancelled> {
            status = "CANCELLED"
            cancelledAt = it.at
            cancelReason = it.reason
            cancelCount++
        }
    }

    /** The stock, its id its owner's when [ids] says so. */
    fun stockModel(ids: AggregateIdSource = ASSIGNED): AggregateModel<StockState> = aggregate(SHOP, "stock") {
        id(ids)
        initial { StockState() }
        lifecycle()
        decide<ReceiveStock>(Creation.ALLOWED) { _, body ->
            if (body.quantity == -999) {
                error("simulated stock failure")
            }
            if (body.quantity == 0) {
                return@decide Decision.NoOp
            }
            if (body.quantity < 0) {
                return@decide Decision.Rejected(Rejection("stock.invalid-quantity", "Quantity must be positive."))
            }
            if (body.minEffectiveTime != null && now < body.minEffectiveTime) {
                return@decide Decision.Rejected(
                    Rejection("stock.too-early", "Time $now is before ${body.minEffectiveTime}."),
                )
            }
            Decision.events(StockReceived(body.quantity, now))
        }
        evolve<StockReceived> {
            quantity += it.quantity
            lastReceivedAt = it.at
        }
    }

    fun manifest(stockIds: AggregateIdSource = ASSIGNED): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                SHOP,
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(Manifest.schemaRef("OrderState")),
                        commands = listOf(
                            CommandManifest(
                                "PlaceOrder",
                                schema = Manifest.schemaRef("PlaceOrder"),
                                creation = Creation.REQUIRED,
                            ),
                            CommandManifest("PayOrder", schema = Manifest.schemaRef("PayOrder")),
                            CommandManifest("CancelOrder", schema = Manifest.schemaRef("CancelOrder")),
                        ),
                        events = listOf(
                            EventManifest("OrderPlaced", schema = Manifest.schemaRef("OrderPlaced")),
                            EventManifest("OrderPaid", schema = Manifest.schemaRef("OrderPaid")),
                            EventManifest("OrderCancelled", schema = Manifest.schemaRef("OrderCancelled")),
                        ),
                    ),
                    AggregateManifest(
                        name = "stock",
                        state = StateManifest(Manifest.schemaRef("StockState")),
                        commands = listOf(
                            CommandManifest(
                                "ReceiveStock",
                                schema = Manifest.schemaRef("ReceiveStock"),
                                creation = Creation.ALLOWED,
                            ),
                        ),
                        events = listOf(
                            EventManifest("StockReceived", schema = Manifest.schemaRef("StockReceived")),
                        ),
                        idSource = stockIds,
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "OrderState" to mapOf("type" to "object", "x-wow-class" to OrderState::class.java.name),
            "PlaceOrder" to mapOf("type" to "object", "x-wow-class" to PlaceOrder::class.java.name),
            "PayOrder" to mapOf("type" to "object", "x-wow-class" to PayOrder::class.java.name),
            "CancelOrder" to mapOf("type" to "object", "x-wow-class" to CancelOrder::class.java.name),
            "OrderPlaced" to mapOf("type" to "object", "x-wow-class" to OrderPlaced::class.java.name),
            "OrderPaid" to mapOf("type" to "object", "x-wow-class" to OrderPaid::class.java.name),
            "OrderCancelled" to mapOf("type" to "object", "x-wow-class" to OrderCancelled::class.java.name),
            "StockState" to mapOf("type" to "object", "x-wow-class" to StockState::class.java.name),
            "ReceiveStock" to mapOf("type" to "object", "x-wow-class" to ReceiveStock::class.java.name),
            "StockReceived" to mapOf("type" to "object", "x-wow-class" to StockReceived::class.java.name),
        ),
    )

    fun billingContracts(ids: AggregateIdSource = ASSIGNED): ContractDirectory = ContractDirectory(
        manifest(ids),
        listOf(
            ManifestFragment(
                "billing-api",
                Manifest(
                    contexts = listOf(
                        ContextManifest(
                            "billing",
                            aggregates = listOf(
                                AggregateManifest(
                                    name = "invoice",
                                    state = StateManifest(Manifest.schemaRef("StockState")),
                                    commands = listOf(
                                        CommandManifest(
                                            "ReceiveStock",
                                            schema = Manifest.schemaRef("ReceiveStock"),
                                            creation = Creation.ALLOWED,
                                        ),
                                    ),
                                    idSource = ids,
                                ),
                            ),
                        ),
                    ),
                    defs = manifest().defs,
                ),
            ),
        ),
    )
}
