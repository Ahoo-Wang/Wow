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

package me.ahoo.wow.example.eshop.payment.domain.payment

import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.ErrorCode
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.reject
import me.ahoo.wow.example.eshop.payment.api.payment.ConfirmPayment
import me.ahoo.wow.example.eshop.payment.api.payment.FailPayment
import me.ahoo.wow.example.eshop.payment.api.payment.PaymentChargedBack
import me.ahoo.wow.example.eshop.payment.api.payment.PaymentFailed
import me.ahoo.wow.example.eshop.payment.api.payment.PaymentRefunded
import me.ahoo.wow.example.eshop.payment.api.payment.PaymentRequested
import me.ahoo.wow.example.eshop.payment.api.payment.PaymentStatus
import me.ahoo.wow.example.eshop.payment.api.payment.PaymentSucceeded
import me.ahoo.wow.example.eshop.payment.api.payment.RecordChargeback
import me.ahoo.wow.example.eshop.payment.api.payment.RefundPayment
import me.ahoo.wow.example.eshop.payment.api.payment.RequestPayment

/**
 * The payment of an order, after the classic eShop's `PaymentProcessor`; its id is the order's:
 *
 * ```text
 * REQUESTED -> SUCCEEDED -> REFUNDED
 *          \-> FAILED
 * ```
 *
 * - [RequestPayment] creates it: [OrderPaymentSaga] sends it once the ordering context confirms the order's stock.
 * - [PaymentGatewaySaga] charges the gateway for a requested payment and records the outcome: [ConfirmPayment] or
 *   [FailPayment]. [OrderPaymentSaga] then pays the order, or cancels it.
 * - [RefundPayment] refunds a confirmed payment the order refused; [RecordChargeback] records a dispute that took it
 *   back.
 *
 * Recording an outcome the payment already has changes nothing, so a command sent again is harmless; recording the
 * other outcome is a rejection.
 */
@AggregateRoot
@Description("The payment of an order through the payment gateway")
class Payment(private val state: PaymentState) {
    fun onCommand(command: Command<RequestPayment>): PaymentRequested {
        val body = command.body
        if (command.ref.id != body.orderId) {
            reject(
                Rejections.ORDER_ID_MISMATCH,
                "The payment of order ${body.orderId} is kept under its order's id, not ${command.ref.id}.",
            )
        }
        return PaymentRequested(body.orderId, body.amount)
    }

    fun onCommand(command: ConfirmPayment): PaymentSucceeded? = when (state.status) {
        PaymentStatus.REQUESTED -> PaymentSucceeded(command.transactionId)
        PaymentStatus.SUCCEEDED -> null
        else -> wrongStatus("be confirmed")
    }

    fun onCommand(command: FailPayment): PaymentFailed? = when (state.status) {
        PaymentStatus.REQUESTED -> PaymentFailed(command.reason)
        PaymentStatus.FAILED -> null
        else -> wrongStatus("fail")
    }

    fun onCommand(command: RefundPayment): PaymentRefunded? = when (state.status) {
        PaymentStatus.SUCCEEDED -> PaymentRefunded(command.reason)
        PaymentStatus.REFUNDED -> null
        else -> wrongStatus("be refunded")
    }

    /**
     * A dispute is recorded on a payment the shop refunded too: the buyer has the money twice, which an operator sees
     * in the payment's history. The last dispute reported again changes nothing.
     */
    fun onCommand(command: RecordChargeback): PaymentChargedBack? = when (state.status) {
        PaymentStatus.SUCCEEDED, PaymentStatus.REFUNDED ->
            PaymentChargedBack(command.disputeId, command.reason).takeUnless { state.disputeId == command.disputeId }

        else -> wrongStatus("be charged back")
    }

    @Suppress("NOTHING_TO_INLINE") // Inline like error(): the rejecting line is the caller's.
    private inline fun wrongStatus(action: String): Nothing =
        reject(Rejections.WRONG_STATUS, "The payment is ${state.status}: it cannot $action.")

    /**
     * The codes the aggregate rejects a command with, by their local names: the compiler and the kernel name them
     * `<context>.payment.<code>`, as its peers read them from the api's generated contract.
     */
    object Rejections {
        @ErrorCode(description = "The payment's status does not allow the command.", status = 409)
        const val WRONG_STATUS = "wrong-status"

        @ErrorCode(description = "The payment's aggregate id does not match the order id.", status = 400)
        const val ORDER_ID_MISMATCH = "order-id-mismatch"
    }
}
