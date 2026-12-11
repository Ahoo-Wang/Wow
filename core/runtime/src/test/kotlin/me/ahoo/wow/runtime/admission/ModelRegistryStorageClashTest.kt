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

package me.ahoo.wow.runtime.admission

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Decision D572 (#8759): two aggregates of one context whose names fold to one storage part ([NameRules.storagePart])
 * would share tables, collections and indices, so [ModelRegistry] refuses them as `ManifestTree` and the compiler do.
 */
class ModelRegistryStorageClashTest {
    private data class Ping(val value: Int)

    private fun model(context: String, name: String): AggregateModel<Any> = aggregate<Any>(context, name) {
        initial { Any() }
        decide<Ping>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
    }

    @Test
    fun `same-context models whose aggregate names fold to one storage name are refused`() {
        val hyphen = model("shop", "order-item")
        val underscore = model("shop", "order_item")
        val message = assertThrows<IllegalArgumentException> {
            ModelRegistry(listOf(hyphen, underscore))
        }.message!!
        message.assert().isEqualTo(
            "The aggregate shop.order_item ${NameRules.storageClashProblem("order_item", "shop.order-item")}.",
        )
        message.assert().contains("takes the storage name \"order_item\" of the aggregate shop.order-item")
        message.assert().contains("so the two would share their tables, collections and indices")

        // ASCII letter case folds to the same storage name too.
        val upper = model("shop", "OrderItem")
        val lower = model("shop", "orderitem")
        val caseMessage = assertThrows<IllegalArgumentException> {
            ModelRegistry(listOf(upper, lower))
        }.message!!
        caseMessage.assert().contains("takes the storage name \"orderitem\" of the aggregate shop.OrderItem")
    }

    @Test
    fun `exact duplicate aggregate types keep their own refusal`() {
        val first = model("shop", "order-item")
        val second = model("shop", "order-item")
        assertThrows<IllegalArgumentException> {
            ModelRegistry(listOf(first, second))
        }.message.assert().isEqualTo("Two models share an aggregate type.")
    }

    @Test
    fun `distinct folded names in one context and same folded name across contexts are accepted`() {
        val hyphen = model("sales", "order-item")
        val plural = model("sales", "order-items")
        val otherContext = model("billing", "order_item")

        val registry = ModelRegistry(listOf(hyphen, plural, otherContext))
        registry.contexts.assert().containsExactlyInAnyOrder("sales", "billing")
        registry.find(AggregateType("sales", "order-item")).assert().isNotNull()
        registry.find(AggregateType("sales", "order-items")).assert().isNotNull()
        registry.find(AggregateType("billing", "order_item")).assert().isNotNull()
    }
}
