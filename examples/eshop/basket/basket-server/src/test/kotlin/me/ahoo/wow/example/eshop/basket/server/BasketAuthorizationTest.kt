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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.example.eshop.basket.api.basket.AddBasketItem
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import org.junit.jupiter.api.Test

/** The basket's authorizer: who names nobody changes no basket outside development. */
class BasketAuthorizationTest {
    private val add = CommandType.of("eshop-basket.basket.AddBasketItem", AddBasketItem::class.java)
    private val callers = listOf(Caller.ANONYMOUS, Caller.owner("alice"), Caller.ofService("eshop-ordering"))

    private fun allowed(development: DevelopmentMode): List<Caller> {
        val authorizer = BasketAuthorization().basketAuthorizer(development)
        val basket = AggregateType("eshop-basket", "basket").ref(Caller.DEFAULT_TENANT, "alice")
        return callers.filter { caller ->
            val action = CommandAction.of(add, basket, caller.scope, Creation.ALLOWED)
            runBlocking { authorizer.authorize(caller, action) } is Authorization.Allowed
        }
    }

    @Test
    fun `an anonymous caller changes a basket in development alone`() {
        allowed(DevelopmentMode("the profile dev", listOf("dev"))).assert().isEqualTo(callers)
        allowed(DevelopmentMode(reason = null)).assert().isEqualTo(callers - Caller.ANONYMOUS)
    }
}
