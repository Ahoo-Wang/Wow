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

import me.ahoo.wow.api.annotation.Summary
import java.math.BigDecimal

@Summary("A payment was requested")
data class PaymentRequested(
    val orderId: String,
    val amount: BigDecimal,
)

@Summary("The gateway approved a payment")
data class PaymentSucceeded(
    val transactionId: String,
)

@Summary("The gateway declined a payment")
data class PaymentFailed(
    val reason: String,
)

/** The payment was refunded, for [reason]: by the gateway's dispute [disputeId], or, without one, by the shop. */
@Summary("A payment was refunded")
data class PaymentRefunded(
    val reason: String,
    val disputeId: String? = null,
)

/** Where a payment is: requested, then succeeded or failed; a succeeded one may be refunded. */
enum class PaymentStatus {
    REQUESTED,
    SUCCEEDED,
    FAILED,
    REFUNDED,
}
