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

package me.ahoo.wow.runtime.reservation

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.junit.jupiter.api.Test

/** Each type's reservations in its log group's store (decision D307). */
class ReservationRouterTest {
    private val default = InMemoryReservationStore()
    private val invoices = InMemoryReservationStore()

    @Test
    fun `each call goes to the store of the scope's type`(): Unit = runBlocking {
        val router = ReservationRouter.of(default, mapOf(INVOICE to invoices))!!
        router.replace(INVOICES, NUMBER, null, "{\"n\":1}").assert().isTrue()
        router.replace(ORDERS, NUMBER, null, "{\"n\":2}").assert().isTrue()
        invoices.rows().assert().isEqualTo(mapOf((INVOICES to NUMBER) to "{\"n\":1}"))
        default.rows().assert().isEqualTo(mapOf((ORDERS to NUMBER) to "{\"n\":2}"))
        router.read(INVOICES, NUMBER).assert().isEqualTo("{\"n\":1}")
        router.replace(INVOICES, NUMBER, "{\"n\":2}", null).assert().isFalse()
        router.replace(INVOICES, NUMBER, "{\"n\":1}", null).assert().isTrue()
        router.read(INVOICES, NUMBER).assert().isNull()
        router.toString().assert().contains("ReservationRouter")
    }

    @Test
    fun `a read of what a majority holds is one for the store too`(): Unit = runBlocking {
        val asked = mutableListOf<Boolean>()
        val told = object : ReservationStore by invoices {
            override suspend fun read(scope: ReservationScope, digest: String, majority: Boolean): String? {
                asked += majority
                return invoices.read(scope, digest, majority)
            }
        }
        val router = ReservationRouter.of(default, mapOf(INVOICE to told))!!
        router.read(INVOICES, NUMBER)
        router.read(INVOICES, NUMBER, majority = true)
        asked.assert().containsExactly(false, true)
    }

    @Test
    fun `without a group's own store the default is used as it is, and a type with none is refused`(): Unit =
        runBlocking {
            ReservationRouter.of(default, emptyMap()).assert().isSameAs(default)
            ReservationRouter.of(default, mapOf(INVOICE to default)).assert().isSameAs(default)
            ReservationRouter.of(null, emptyMap()).assert().isNull()
            val router = ReservationRouter.of(null, mapOf(INVOICE to invoices))!!
            assertThrownBy<IllegalStateException> { runBlocking { router.read(ORDERS, NUMBER) } }
            router.read(INVOICES, NUMBER).assert().isNull()
        }

    private companion object {
        val ORDER = AggregateType("sales", "order")
        val INVOICE = AggregateType("sales", "invoice")
        val ORDERS = ReservationScope.of(ORDER, "t", "number")
        val INVOICES = ReservationScope.of(INVOICE, "t", "number")

        /** One digest for the scopes of both types: the router tells them apart by the type. */
        val NUMBER = INVOICES.digestOf("n-1")
    }
}
