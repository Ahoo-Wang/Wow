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

import java.math.BigDecimal

/**
 * The payment gateway the payment context charges: an outside system, a domain service of [PaymentGatewaySaga]. The
 * server binds one; the eShop has only the [SimulatedPaymentGateway].
 */
interface PaymentGateway {
    /**
     * Charges [amount] for the payment [paymentId], for what [description] says (the buyer's statement line). A
     * gateway charges once per [idempotencyKey]: the saga's execution, the same each time it handles the same commit,
     * so a retried charge is not charged twice.
     */
    suspend fun charge(
        paymentId: String,
        amount: BigDecimal,
        description: String,
        idempotencyKey: String
    ): GatewayOutcome

    /**
     * Returns [amount] of the transaction [transactionId], which charged the payment [paymentId], for [reason]. A
     * gateway refunds once per [idempotencyKey], as it charges once. A refund the gateway does not make fails, so that
     * nobody takes the money for returned: the saga retries it, then parks the payment for an operator.
     */
    suspend fun refund(
        paymentId: String,
        transactionId: String,
        amount: BigDecimal,
        reason: String,
        idempotencyKey: String,
    )
}

/** What the gateway answers a charge. */
sealed interface GatewayOutcome {
    /** The gateway charged the amount, under its [transactionId]. */
    data class Approved(val transactionId: String) : GatewayOutcome

    /** The gateway refused the charge, for [reason]. */
    data class Declined(val reason: String) : GatewayOutcome
}

/**
 * A gateway for trying the eShop out and for its tests, after the classic eShop's `PaymentProcessor`, which approves
 * or declines by a setting. Its answer is a function of the amount, so a test chooses the outcome by the order's total:
 * it approves an amount up to [limit] and declines one above it. Its transaction id is the charge's idempotency key.
 *
 * While [down] says so, the gateway is unreachable: a charge or a refund fails with a [PaymentGatewayUnreachableException], which
 * the saga retries and then parks the payment for (the failure ledger's end-to-end test).
 */
class SimulatedPaymentGateway(val limit: BigDecimal, private val down: () -> Boolean = { false }) : PaymentGateway {
    init {
        require(limit.signum() >= 0) { "A gateway's limit is not negative, not $limit." }
    }

    override suspend fun charge(
        paymentId: String,
        amount: BigDecimal,
        description: String,
        idempotencyKey: String,
    ): GatewayOutcome =
        if (down()) {
            throw PaymentGatewayUnreachableException("The payment gateway is unreachable: $paymentId is not charged.")
        } else if (amount <= limit) {
            GatewayOutcome.Approved("simulated-$idempotencyKey")
        } else {
            GatewayOutcome.Declined(
                "The gateway declined $amount for $paymentId ($description): it is over the limit of $limit.",
            )
        }

    /** Returns the money it never took: nothing to do, once it is reachable. */
    override suspend fun refund(
        paymentId: String,
        transactionId: String,
        amount: BigDecimal,
        reason: String,
        idempotencyKey: String,
    ) {
        if (down()) {
            throw PaymentGatewayUnreachableException("The payment gateway is unreachable: $paymentId is not refunded.")
        }
    }
}

// region unreachable
/**
 * The payment gateway could not be reached: a technical failure, which a retry may get past. A parked payment's reason
 * records a failure of the application's own by its class name alone, never its message, which names the payment; so
 * the class says what failed, and the message stays in the node's log.
 */
class PaymentGatewayUnreachableException(message: String) : IllegalStateException(message)
// endregion
