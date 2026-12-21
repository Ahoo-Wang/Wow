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

package me.ahoo.wow.example.eshop.payment.api.payment

import jakarta.validation.constraints.Positive
import me.ahoo.wow.api.annotation.CreateAggregate
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.annotation.Summary
import java.math.BigDecimal

/*
 * A payment's id is its order's: one payment per order, so the commands a saga derives for an order name the same
 * payment however often they are derived. No command carries an identity field.
 */

/**
 * Requests the payment of [amount] for the order [orderId]. The order-payment saga sends it once the ordering context
 * confirms the order's stock.
 */
@CreateAggregate
@Summary("Request a payment")
data class RequestPayment(
    val orderId: String,
    @field:Positive val amount: BigDecimal,
)

// region internal
/**
 * Records that the gateway approved the payment, under its [transactionId]. The gateway saga sends it, and only it:
 * the command is internal, so the public port serves no route of it, and a client cannot confirm a payment the gateway
 * never charged.
 */
@InternalCommand
@Summary("Confirm a payment")
data class ConfirmPayment(
    val transactionId: String,
)
// endregion

/** Records that the gateway declined the payment, for [reason]. The gateway saga sends it, and only it: internal too. */
@InternalCommand
@Summary("Fail a payment")
data class FailPayment(
    val reason: String,
)

/**
 * Refunds a confirmed payment, for [reason]. The order-payment saga sends it when the ordering context refuses the
 * payment: the order was cancelled meanwhile, when its grace period passed, say. The gateway saga then returns the
 * money through the gateway.
 */
@Summary("Refund a payment")
data class RefundPayment(
    val reason: String,
)

/**
 * Records that the buyer's bank took the payment's money back by the gateway's dispute [disputeId], for [reason]. Only
 * the gateway's chargeback callback becomes it: it is internal, so no client says of a payment that its money is back.
 */
@InternalCommand
@Summary("Record a chargeback")
data class RecordChargeback(
    val disputeId: String,
    val reason: String,
)
