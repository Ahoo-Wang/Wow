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

package me.ahoo.wow.example.eshop.payment.server

import me.ahoo.wow.example.eshop.payment.api.payment.RefundPayment
import me.ahoo.wow.example.eshop.payment.api.payment.RequestPayment
import me.ahoo.wow.example.eshop.payment.domain.payment.ChargebackNotified
import me.ahoo.wow.runtime.admission.Authorization
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.commandIs
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Who requests or refunds a payment, or delivers a gateway chargeback callback. A payment belongs to the buyer of its
 * order so the buyer reads it, while [paymentAuthorizer] keeps a buyer from requesting payments, triggering refunds
 * ([RefundPayment]), or forging gateway callbacks ([ChargebackNotified]). Only an employee (a tenant-level caller), a
 * service, or the anonymous caller of a service tried out in development may send those commands over HTTP; the
 * payment sagas' own commands reach the payment on its command topic, outside admission.
 */
@Configuration(proxyBeanMethods = false)
class PaymentAuthorization {
    /**
     * Wow's operational commands (a scheduled job's, the snapshot rebuild, an operator's action on a parked entry) are
     * an employee's alone, a tenant-level caller with a subject ([CommandAuthorizer.operational]).
     */
    @Bean
    fun paymentOperators(): CommandAuthorizer = CommandAuthorizer.operational { caller, action ->
        if (caller.subject != null && caller.scope.ownerId == null) {
            Authorization.Allowed
        } else {
            Authorization.Denied.of("Only an employee sends ${action.type.name}.")
        }
    }

    /**
     * A buyer may not request a payment, refund one, or post a gateway chargeback callback.
     */
    @Bean
    fun paymentAuthorizer(): CommandAuthorizer = CommandAuthorizer { caller, action ->
        val buyer = !caller.service && caller.scope.ownerId != null
        val restricted = action.commandIs<RequestPayment>() ||
            action.commandIs<RefundPayment>() ||
            action.commandIs<ChargebackNotified>()
        if (buyer && restricted) {
            Authorization.Denied.of(
                "Only an employee or service sends ${action.type.name}; " +
                    "${caller.subject} may not change ${action.ref.id}."
            )
        } else {
            Authorization.Allowed
        }
    }
}
