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

package me.ahoo.wow.example.eshop.inventory.server

import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Who changes the stock. A stock belongs to the tenant: every caller reads it, and the [inventoryAuthorizer] keeps
 * the buyers, owner-level callers, from changing it, as the catalog keeps them from changing a product. An employee,
 * a tenant-level caller, receives stock: in development, a `Wow-User` without a `Wow-Owner`; behind the CoSec gateway,
 * a principal of the role `employee`. The order process's reservations reach the stock on the context's command
 * topic, where the authorizer is not asked about them, and a service's call on the internal port is a service
 * identity's, which it does not refuse.
 */
@Configuration(proxyBeanMethods = false)
class InventoryAuthorization {
    /**
     * Wow's operational commands (a scheduled job's, the snapshot rebuild, an operator's action on a parked entry) are
     * an employee's alone, a tenant-level caller with a subject: this authorizer decides them, so the public port and
     * the operator's routes serve them ([CommandAuthorizer.operationalTenant]).
     */
    @Bean
    fun inventoryOperators(): CommandAuthorizer =
        CommandAuthorizer.operationalTenant { "Only an employee sends ${it.type.name}." }

    /**
     * Only an employee or a service changes the stock, or, in [development] alone, the anonymous caller of a service
     * tried out: a buyer reads it. Wow's operational commands (a scheduled job's, the snapshot rebuild, an operator's
     * action on a parked entry) are [inventoryOperators]'.
     */
    @Bean
    fun inventoryAuthorizer(development: DevelopmentMode): CommandAuthorizer = CommandAuthorizer { caller, action ->
        when {
            caller.subject == null && !development.active ->
                Authorization.Denied.of("Only an employee changes the stock; sign in to ${action.type.name}.")

            caller.service || caller.tenantLevel || caller.subject == null -> Authorization.Allowed
            else -> Authorization.Denied.of(
                "Only an employee changes the stock; ${caller.subject} may not ${action.type.name}."
            )
        }
    }
}
