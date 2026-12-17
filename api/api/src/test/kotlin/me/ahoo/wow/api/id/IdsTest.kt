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

package me.ahoo.wow.api.id

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdLimits
import me.ahoo.wow.api.aggregate.AggregateType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class IdsTest {
    private val shipment = AggregateType("shop", "shipment")
    private val invoice = AggregateType("shop", "invoice")

    private val instance: Ids = object : Ids {
        override fun next(): String = "next"
        override fun next(type: AggregateType): String = "next-${type.name}"
    }

    @Test
    fun `deterministic returns the same UUID across calls and between instance and companion`() {
        val first = Ids.deterministic(shipment, "order-1")
        val second = Ids.deterministic(shipment, "order-1")
        val viaInstance = instance.deterministic(shipment, "order-1")

        first.assert().isEqualTo(second)
        first.assert().isEqualTo(viaInstance)
        first.startsWith("wow:").assert().isFalse()
        first.length.assert().isEqualTo(36)
        (first.length <= AggregateIdLimits.MAX_LENGTH).assert().isTrue()
        (AggregateIdLimits.utf8Length(first) <= AggregateIdLimits.MAX_BYTES).assert().isTrue()
        UUID.fromString(first).version().assert().isEqualTo(3)
    }

    @Test
    fun `deterministic supports composite and unicode business keys deterministically`() {
        val a = Ids.deterministic(shipment, "订单-1", "warehouse-north", "line-2")
        val b = instance.deterministic(shipment, "订单-1", "warehouse-north", "line-2")

        a.assert().isEqualTo(b)
        UUID.fromString(a).version().assert().isEqualTo(3)
    }

    @Test
    fun `length-prefixed encoding prevents boundary collisions across key parts and aggregate types`() {
        Ids.deterministic(shipment, "ab", "c").assert().isNotEqualTo(Ids.deterministic(shipment, "a", "bc"))
        Ids.deterministic(shipment, "a:1", "b").assert().isNotEqualTo(Ids.deterministic(shipment, "a", "1:b"))
        Ids.deterministic(shipment, "1:a", "b").assert().isNotEqualTo(Ids.deterministic(shipment, "a", "1:b"))
        Ids.deterministic(shipment, "a", "b").assert().isNotEqualTo(Ids.deterministic(shipment, "b", "a"))
        Ids.deterministic(shipment, "order-1").assert().isNotEqualTo(Ids.deterministic(shipment, "order-1", "1"))

        val typeA = AggregateType("a.b", "c")
        val typeB = AggregateType("a", "b.c")
        Ids.deterministic(typeA, "k").assert().isNotEqualTo(Ids.deterministic(typeB, "k"))
    }

    @Test
    fun `distinct aggregate types or contexts produce distinct ids for the same business key`() {
        val otherContext = AggregateType("warehouse", "shipment")

        Ids.deterministic(shipment, "order-1").assert().isNotEqualTo(Ids.deterministic(invoice, "order-1"))
        Ids.deterministic(shipment, "order-1").assert().isNotEqualTo(Ids.deterministic(otherContext, "order-1"))
    }

    @Test
    fun `blank business key or key part is rejected`() {
        assertThrows<IllegalArgumentException> { Ids.deterministic(shipment, "") }
        assertThrows<IllegalArgumentException> { Ids.deterministic(shipment, "   ") }
        assertThrows<IllegalArgumentException> { Ids.deterministic(shipment, "order-1", "") }
        assertThrows<IllegalArgumentException> { Ids.deterministic(shipment, "order-1", "\t ") }
        assertThrows<IllegalArgumentException> { instance.deterministic(shipment, "order-1", "ok", " ") }
    }
}
