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
import me.ahoo.wow.manifest.ContextName
import me.ahoo.wow.spi.store.StorageNames
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Decision D572 (#8759): two aggregates of one context whose names fold to one storage part ([NameRules.storagePart])
 * would share tables, collections and indices, so [ModelRegistry] refuses them as `ManifestTree` and the compiler do.
 * It alone sees a node's contexts together, so it also refuses two aggregates that end at one [StorageNames] name.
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

    @Test
    fun `different contexts whose final storage names or partition counter tables collide are refused`() {
        val hyphenOrder = model("my-shop", "order")
        val underscoreOrder = model("my_shop", "order")
        assertThrows<IllegalArgumentException> {
            ModelRegistry(listOf(hyphenOrder, underscoreOrder))
        }.message!!.assert()
            .contains("my-shop.order")
            .contains("my_shop.order")
            .contains("wow_log__my_shop__order")

        // Distinct aggregates whose contexts fold to the same partition counter table.
        val underscoreCart = model("my_shop", "cart")
        assertThrows<IllegalArgumentException> {
            ModelRegistry(listOf(hyphenOrder, underscoreCart))
        }.message!!.assert()
            .contains("my-shop.order")
            .contains("my_shop.cart")
            .contains("wow_log_partition__my_shop")
    }

    @Test
    fun `an aggregate named as another's table was once shortened to is accepted, each with names of its own`() {
        val context = "very-long-bounded-context-name"
        val names = listOf("extremely_long_aggregate_root_identifier_name", "extremely_lon_fefcb381")
        ModelRegistry(names.map { model(context, it) }).models.map { it.type.name }.assert().isEqualTo(names)
        StorageNames.AGGREGATE_KINDS.forEach { kind ->
            names.map { StorageNames.of(kind, context, it) }.distinct().assert().describedAs(kind).hasSize(2)
        }
    }

    @Test
    fun `two aggregates of one context whose shortened names end in one hash are refused, naming both and the table`() {
        // Pinned 32-bit hash collision under `wow_log` so startup refusal is deterministic and fast.
        val first = "a".repeat(50) + "67146"
        val second = "a".repeat(50) + "114704"
        first.assert().isNotEqualTo(second)

        val table = StorageNames.of("wow_log", "shop", first)
        StorageNames.of("wow_log", "shop", second).assert().isEqualTo(table)
        assertThrows<IllegalArgumentException> {
            ModelRegistry(listOf(model("shop", first), model("shop", second)))
        }.message.assert().isEqualTo(
            "The aggregate shop.$second takes the storage name \"$table\" of the aggregate shop.$first: the two would " +
                "share that table, collection or index; rename one of the aggregates or of their contexts.",
        )
    }

    @Test
    fun `property - a whole storage name splits into the one valid context and aggregate, a shortened one into none`() {
        val aggregates = listOf("a", "order_", "Order-Item", "a_".repeat(30), "x".repeat(60))
        (1..60).forEach { length ->
            val context = "c0-".repeat(20).take(length).trimEnd('-')
            aggregates.forEach { aggregate ->
                StorageNames.AGGREGATE_KINDS.forEach { kind ->
                    val name = StorageNames.of(kind, context, aggregate)
                    val declared = StorageNames.part(context) to StorageNames.part(aggregate)
                    val whole = name == "${kind}__${declared.first}__${declared.second}"
                    splits(name.removePrefix("${kind}__")).assert().describedAs(name)
                        .isEqualTo(listOf(declared).filter { whole })
                }
            }
        }
    }

    /** The pairs a `__` of [rest] parts that are, as storage parts, a context's name and an aggregate's. */
    private fun splits(rest: String): List<Pair<String, String>> =
        rest.indices.filter { rest.startsWith("__", it) }
            .map { rest.take(it) to rest.drop(it + 2) }
            .filter { (context, aggregate) ->
                ContextName.isValid(context.replace('_', '-')) && NameRules.isAggregateName(aggregate)
            }
}
