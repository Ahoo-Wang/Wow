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

package me.ahoo.wow.example.eshop.basket.server

import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Who changes a basket. A basket is its buyer's, whose id it has: the kernel keeps every other buyer from it, so the
 * [basketAuthorizer] has one caller left to refuse, the one that names nobody.
 */
@Configuration(proxyBeanMethods = false)
class BasketAuthorization {
    /** Outside [development] an anonymous caller, which has no owner the kernel could check, changes no basket. */
    @Bean
    fun basketAuthorizer(development: DevelopmentMode): CommandAuthorizer = CommandAuthorizer { caller, action ->
        if (caller.subject == null && !development.active) {
            Authorization.Denied.of("Sign in to ${action.type.name}.")
        } else {
            Authorization.Allowed
        }
    }
}
