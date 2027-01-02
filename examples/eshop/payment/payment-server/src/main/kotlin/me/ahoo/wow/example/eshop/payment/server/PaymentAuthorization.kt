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

import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.example.eshop.payment.api.payment.RecordChargeback
import me.ahoo.wow.example.eshop.payment.api.payment.RefundPayment
import me.ahoo.wow.example.eshop.payment.api.payment.RequestPayment
import me.ahoo.wow.example.eshop.payment.domain.payment.ChargebackNotified
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.commandIs
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Who requests or refunds a payment, or delivers the payment gateway's chargeback callback. A payment belongs to the
 * buyer of its order, so the buyer reads it, while [paymentAuthorizer] keeps the buyer from requesting or refunding one:
 * an employee (a tenant-level caller) or a service does. The callback is the payment gateway's: it signs in as a
 * principal of its own, with the role [PAYMENT_GATEWAY], which lets it send nothing else. In development alone, the
 * anonymous caller of a service tried out does all of it. The payment sagas' own commands reach the payment on its
 * command topic, where the authorizer is not asked about them.
 */
@Configuration(proxyBeanMethods = false)
class PaymentAuthorization {
    /**
     * Wow's operational commands (a scheduled job's, the snapshot rebuild, an operator's action on a parked entry) are
     * an employee's alone, a tenant-level caller with a subject ([CommandAuthorizer.operationalTenant]).
     */
    @Bean
    fun paymentOperators(): CommandAuthorizer =
        CommandAuthorizer.operationalTenant { "Only an employee sends ${it.type.name}." }

    /**
     * A buyer requests, refunds and deletes no payment, only the payment gateway reports a chargeback, and the payment
     * gateway sends nothing else: the callback, then the command it becomes, which is authorized again as itself.
     */
    @Bean
    fun paymentAuthorizer(development: DevelopmentMode): CommandAuthorizer = CommandAuthorizer { caller, action ->
        val callback = action.commandIs<ChargebackNotified>()
        val chargeback = callback || action.commandIs<RecordChargeback>()
        val shops = action.commandIs<RequestPayment>() || action.commandIs<RefundPayment>()
        val buyer = !caller.tenantLevel
        when {
            caller.service -> Authorization.Allowed

            caller.subject == null ->
                if (development.active) {
                    Authorization.Allowed
                } else {
                    Authorization.Denied.of("Sign in to ${action.type.name}.")
                }

            caller.roles == null ->
                Authorization.Denied.of(
                    "The caller's roles are unknown; ${caller.subject} may not ${action.type.name}.",
                )

            caller.hasRole(PAYMENT_GATEWAY) == true ->
                if (chargeback) {
                    Authorization.Allowed
                } else {
                    Authorization.Denied.of("The payment gateway reports chargebacks, and may not ${action.type.name}.")
                }

            chargeback ->
                Authorization.Denied.of(
                    "Only the payment gateway sends ${action.type.name}; " +
                        "${caller.subject} may not change ${action.ref.id}."
                )

            buyer && (shops || action.commandIs<DeleteAggregate>()) ->
                Authorization.Denied.of(
                    "Only an employee or service sends ${action.type.name}; " +
                        "${caller.subject} may not change ${action.ref.id}."
                )

            else -> Authorization.Allowed
        }
    }

    companion object {
        /** The role of the principal the payment gateway calls back as. */
        const val PAYMENT_GATEWAY: String = "payment-gateway"
    }
}
