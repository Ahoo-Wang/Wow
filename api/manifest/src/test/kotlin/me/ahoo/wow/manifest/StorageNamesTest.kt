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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * Reading a Manifest refuses the declarations whose aggregate names break `NameRules.isAggregateName` (#8991) or
 * whose storage names would be one (#8632): every store names an aggregate's tables, collections and indices
 * `<kind>__<context>__<aggregate>`, each part lower-cased with `-` read as `_` (`NameRules.storagePart`), so an
 * aggregate name starting with a separator or non-letter, two aggregates of a context whose names fold to one, and a
 * name whose fold holds the `__` that joins the parts, would share them.
 */
class StorageNamesTest {
    companion object {
        @JvmStatic
        fun refused(): List<Arguments> = listOf(
            // Case and separators: one context's two aggregates of one storage name.
            Arguments.of(
                "shop",
                listOf("Order-Item", "order_item"),
                "manifest.contexts[0].aggregates[1].name: the aggregate shop.order_item takes the storage name " +
                    "\"order_item\" of the aggregate shop.Order-Item: the names of storage are lower-cased and read " +
                    "'-' as '_', so the two would share their tables, collections and indices; rename one.",
            ),
            Arguments.of(
                "shop",
                listOf("order", "cart", "ORDER"),
                "manifest.contexts[0].aggregates[2].name: the aggregate shop.ORDER takes the storage name \"order\" " +
                    "of the aggregate shop.order:",
            ),
            Arguments.of(
                "shop",
                listOf("order-item", "Order_Item"),
                "manifest.contexts[0].aggregates[1].name: the aggregate shop.Order_Item takes the storage name " +
                    "\"order_item\" of the aggregate shop.order-item:",
            ),
            // The joiner: context a--b with aggregate c, and context a with aggregate b__c, are both a__b__c.
            Arguments.of(
                "a--b",
                listOf("c"),
                "manifest.contexts[0].name: context name \"a--b\" is not valid: a context name is lower-case " +
                    "letters, digits and hyphens, starting with a letter, each hyphen between two letters or digits",
            ),
            Arguments.of(
                "a",
                listOf("b__c"),
                "manifest.contexts[0].aggregates[0].name: the aggregate a.b__c has two separators in a row " +
                    "(\"__\"), which fold to the \"__\" that joins the context and the aggregate",
            ),
            Arguments.of("x-", listOf("order"), "context name \"x-\" is not valid"),
            Arguments.of("a", listOf("b--c"), "the aggregate a.b--c has two separators in a row (\"--\")"),
            Arguments.of("a", listOf("b-_c"), "the aggregate a.b-_c has two separators in a row (\"-_\")"),
            Arguments.of("a", listOf("b_-c"), "the aggregate a.b_-c has two separators in a row (\"_-\")"),
        ) + invalidAggregateNames()

        private fun invalidAggregateNames(): List<Arguments> = listOf(
            // Trailing double separators fold to `__` too.
            Arguments.of("a", listOf("b__"), "the aggregate a.b__ has two separators in a row (\"__\")"),
            Arguments.of("a", listOf("b--"), "the aggregate a.b-- has two separators in a row (\"--\")"),
            Arguments.of("a", listOf("b-_"), "the aggregate a.b-_ has two separators in a row (\"-_\")"),
            Arguments.of("a", listOf("b_-"), "the aggregate a.b_- has two separators in a row (\"_-\")"),
            // Leading separators and other non-names (#8991): a._b_ would fold to a__b__ on ClickHouse's former tables.
            Arguments.of(
                "a",
                listOf("_b_"),
                "manifest.contexts[0].aggregates[0].name: the aggregate a._b_ is not a name: a name starts with a letter",
            ),
            Arguments.of(
                "a",
                listOf("-b-"),
                "manifest.contexts[0].aggregates[0].name: the aggregate a.-b- is not a name: a name starts with a letter",
            ),
            Arguments.of("a", listOf("_b"), "the aggregate a._b is not a name: a name starts with a letter"),
            Arguments.of("a", listOf("-b"), "the aggregate a.-b is not a name: a name starts with a letter"),
            Arguments.of("a", listOf("__b"), "the aggregate a.__b is not a name: a name starts with a letter"),
            Arguments.of("a", listOf(""), "the aggregate a. is not a name: a name starts with a letter"),
            Arguments.of("a", listOf("1cart"), "the aggregate a.1cart is not a name: a name starts with a letter"),
            // A shortened storage name ends in `__0` and its hash: no whole one does while no part starts with a digit.
            Arguments.of(
                "a",
                listOf("0a1b2c3d"),
                "the aggregate a.0a1b2c3d is not a name: a name starts with a letter",
            ),
            Arguments.of("0shop", listOf("order"), "context name \"0shop\" is not valid"),
            Arguments.of("a", listOf("cart.v1"), "the aggregate a.cart.v1 is not a name: a name starts with a letter"),
            Arguments.of("a", listOf("my cart"), "the aggregate a.my cart is not a name: a name starts with a letter"),
            Arguments.of(
                "a",
                listOf("b", "_b_"),
                "manifest.contexts[0].aggregates[1].name: the aggregate a._b_ is not a name",
            ),
        )

        @JvmStatic
        fun accepted(): List<Arguments> = listOf(
            Arguments.of("shop", listOf("order", "orders", "order-items", "OrderItem")),
            Arguments.of("a-b", listOf("c", "b-c", "x_", "y-", "a1_b2-c3")),
        )
    }

    private fun manifest(context: String, aggregates: List<String>): Manifest =
        Manifests.fragment(context, aggregates.map { Manifests.cart(context, it) })

    @ParameterizedTest
    @MethodSource("refused")
    fun `reading a Manifest should refuse names whose storage would be one`(
        context: String,
        aggregates: List<String>,
        message: String,
    ) {
        assertThrows<IllegalArgumentException> {
            ManifestTree.read(ManifestTree.write(manifest(context, aggregates)), ManifestTree.ReadMode.Strict)
        }.message.assert().contains(message)
    }

    @ParameterizedTest
    @MethodSource("accepted")
    fun `reading a Manifest should take names whose storage stays apart`(context: String, aggregates: List<String>) {
        val manifest = manifest(context, aggregates)
        ManifestTree.read(ManifestTree.write(manifest), ManifestTree.ReadMode.Strict).assert().isEqualTo(manifest)
    }

    @Test
    fun `a lenient read should still refuse an invalid aggregate name even when the aggregate would be left out`() {
        val tree = ManifestTree.write(manifest("a", listOf("_b_"))).let { root ->
            val context = (root["contexts"] as List<*>).single() as Map<*, *>
            val aggregates = (context["aggregates"] as List<*>).map {
                (it as Map<*, *>) + ("ownership" to "nobody")
            }
            root + ("contexts" to listOf(context + ("aggregates" to aggregates)))
        }
        assertThrows<IllegalArgumentException> {
            ManifestTree.read(tree, ManifestTree.ReadMode.Lenient {})
        }.message.assert()
            .contains("manifest.contexts[0].aggregates[0].name: the aggregate a._b_ is not a name")
    }
}
