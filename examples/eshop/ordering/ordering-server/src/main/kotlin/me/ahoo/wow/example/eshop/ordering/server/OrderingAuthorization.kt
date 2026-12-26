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

package me.ahoo.wow.example.eshop.ordering.server

import me.ahoo.wow.example.eshop.ordering.api.order.AwaitStockValidation
import me.ahoo.wow.example.eshop.ordering.api.order.ConfirmOrderStock
import me.ahoo.wow.example.eshop.ordering.api.order.PayOrder
import me.ahoo.wow.example.eshop.ordering.api.order.ShipOrder
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.commandIs
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Who pays or ships an order, or advances its stock validation. An order is its buyer's: the buyer reads it, and the
 * kernel keeps every other buyer from it. The [orderingAuthorizer] keeps the buyer from declaring it paid ([PayOrder]),
 * shipping it or sending the saga-driven stock-validation commands ([AwaitStockValidation], [ConfirmOrderStock]),
 * which only an employee (a tenant-level caller: in development, a `Wow-User` without a `Wow-Owner`; behind the CoSec
 * gateway, a principal of the role `employee`), a service, or, in development alone, the anonymous caller of a service
 * tried out does. The order process's and the payment's commands reach the order on the context's command topic,
 * where the authorizer is not asked about them, and a service's call on the internal port is a service identity's,
 * which it does not refuse.
 */
@Configuration(proxyBeanMethods = false)
class OrderingAuthorization {
    /**
     * Wow's operational commands (a scheduled job's, the snapshot rebuild, an operator's action on a parked entry) are
     * an employee's alone, a tenant-level caller with a subject: this authorizer decides them, so the public port and
     * the operator's routes serve them ([CommandAuthorizer.operationalTenant]).
     */
    @Bean
    fun orderingOperators(): CommandAuthorizer =
        CommandAuthorizer.operationalTenant { "Only an employee sends ${it.type.name}." }

    /**
     * A buyer may not pay its order by saying so ([PayOrder]: the payment context sends it once the gateway took the
     * money), ship it or advance stock validation ([AwaitStockValidation], [ConfirmOrderStock]), and outside
     * [development] an anonymous caller sends nothing. Every other command, a buyer's cancel or transfer of its own
     * order among them, is the kernel's to keep in the caller's scope; Wow's operational commands are
     * [orderingOperators]'.
     */
    @Bean
    fun orderingAuthorizer(development: DevelopmentMode): CommandAuthorizer = CommandAuthorizer { caller, action ->
        val buyer = !caller.service && !caller.tenantLevel && caller.subject != null
        when {
            caller.subject == null && !development.active ->
                Authorization.Denied.of("Sign in to ${action.type.name}.")

            buyer && action.commandIs<PayOrder>() ->
                Authorization.Denied.of(
                    "A payment the gateway took pays an order; ${caller.subject} may not pay ${action.ref.id}."
                )

            buyer && action.commandIs<ShipOrder>() ->
                Authorization.Denied.of(
                    "Only an employee ships an order; ${caller.subject} may not ship ${action.ref.id}."
                )

            buyer && (action.commandIs<AwaitStockValidation>() || action.commandIs<ConfirmOrderStock>()) ->
                Authorization.Denied.of(
                    "Only an employee or service sends ${action.type.name}; " +
                        "${caller.subject} may not change ${action.ref.id}."
                )

            else -> Authorization.Allowed
        }
    }
}
