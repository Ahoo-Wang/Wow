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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path

/**
 * D484 ⑧, after #7265: the two places left where the contract lost an entry without saying so.
 *
 * Two rejection codes of one constant (`invalid-item`, `invalid_item`: `INVALID_ITEM`) gave one constant, the first's,
 * and the second code had none (`distinctBy`, #4642). And two aggregates whose objects are apart only by case
 * (`orderItem`, `orderitem`: `OrderItem`, `Orderitem`) compiled to two class files that are one file where the file
 * system folds case, as two state views `CartStateView` and `CartstateView` are one source file. Both are refused,
 * naming both entries. The pairs are those the TypeScript generator refuses too, where it has a file or a directory of
 * the same names, by the table of cases a test of each reads.
 */
class ContractCodesAndCaseTest {
    private fun aggregate(name: String, state: String = "shop.OrderState") = AggregateManifest(
        name,
        state = StateManifest(Manifest.schemaRef(state)),
        commands = listOf(CommandManifest("Open", schema = Manifest.schemaRef("shop.Open"))),
    )

    private fun generate(aggregates: List<AggregateManifest>, vararg codes: String): String = ContractSources.of(
        ContextManifest("shop", aggregates = aggregates, errors = codes.map { ErrorManifest(it, 422) }),
        emptyMap(),
        mapOf("shop" to "shop.api"),
        queryFields = false,
    ).text

    private fun refusal(block: () -> Unit): String = assertThrows<IllegalStateException>(block).message!!

    private val order = listOf(aggregate("order"))

    @Test
    fun `two codes of one constant of an aggregate should be refused naming both and the constant`() {
        // Before, the contract held INVALID_ITEM = "shop.order.invalid-item" alone, and compiled.
        refusal { generate(order, "shop.order.invalid-item", "shop.order.invalid_item") }.assert().isEqualTo(
            "The error codes shop.order.invalid-item and shop.order.invalid_item of the context shop are both " +
                "ShopContract.Order.Errors.INVALID_ITEM: give one of them another code, so that each constant is " +
                "one code's.",
        )
    }

    @Test
    fun `two codes of one constant the context shares should be refused naming both and the constant`() {
        refusal { generate(order, "shop.out-of-stock", "shop.outOfStock") }.assert().isEqualTo(
            "The error codes shop.out-of-stock and shop.outOfStock of the context shop are both " +
                "ShopContract.Errors.OUT_OF_STOCK: give one of them another code, so that each constant is one " +
                "code's.",
        )
    }

    @Test
    fun `the pairs of codes the shared table says collide should be refused, and those it says are apart generated`() {
        pairs("codesOfOneConstant", "collide").forEach { (first, second) ->
            refusal { generate(order, first, second) }.assert().describedAs("$first, $second")
                .startsWith("The error codes $first and $second of the context shop are both ShopContract.")
        }
        pairs("codesOfOneConstant", "apart").forEach { (first, second) ->
            generate(order, first, second).assert().describedAs("$first, $second")
                .contains(": kotlin.String = \"$first\"", ": kotlin.String = \"$second\"")
        }
        // One code listed twice is one code, and one constant.
        Regex("const val CLOSED").findAll(generate(order, "shop.order.closed", "shop.order.closed")).count()
            .assert().isEqualTo(1)
    }

    @Test
    fun `two aggregates whose objects are apart only by case should be refused naming both objects`() {
        // Before, both objects were written and compiled, to class files that are one where the file system folds case.
        refusal { generate(listOf(aggregate("orderItem"), aggregate("orderitem"))) }.assert().isEqualTo(
            "The aggregates orderItem and orderitem of the context shop are ShopContract.OrderItem and " +
                "ShopContract.Orderitem, apart only by case: their class files are one on a file system that " +
                "folds case. Name one of them otherwise (@Name).",
        )
    }

    @Test
    fun `an aggregate whose object is apart only by case from an object of the contract's own should be refused`() {
        refusal { generate(listOf(aggregate("WAIT"))) }.assert().isEqualTo(
            "The aggregate WAIT of the context shop is ShopContract.WAIT, apart only by case from the contract's " +
                "own ShopContract.Wait: their class files are one on a file system that folds case. Name it " +
                "otherwise (@Name).",
        )
        refusal { generate(listOf(aggregate("eRRORS"))) }.assert().contains("the contract's own ShopContract.Errors")
        // `wait` is the object WaitAggregate (#6945), and NAME is a constant of the contract, not a class file.
        generate(listOf(aggregate("wait"), aggregate("name"))).assert()
            .contains("public object WaitAggregate", "public object Name")
    }

    @Test
    fun `the pairs of aggregates the shared table holds apart only by case should be refused where they are class files`() {
        (pairs("apartOnlyByCase", "both") + pairs("apartOnlyByCase", "kotlinOnly")).forEach { (first, second) ->
            refusal { generate(listOf(aggregate(first), aggregate(second))) }.assert().describedAs("$first, $second")
                .startsWith("The aggregates $first and $second of the context shop are ShopContract.")
                .contains("apart only by case")
        }
        pairs("apartOnlyByCase", "typeScriptOnly").forEach { (first, second) ->
            generate(listOf(aggregate(first), aggregate(second))).assert().describedAs("$first, $second").contains(
                "public const val NAME: kotlin.String = \"$first\"",
                "public const val NAME: kotlin.String = \"$second\"",
            )
        }
    }

    @Test
    fun `two state views whose files are apart only by case should be refused naming both files`() {
        val state = mapOf("type" to "object", "properties" to mapOf("total" to mapOf("type" to "string")))
        fun contract(second: String) = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(aggregate("cart", "shop.CartState"), aggregate("basket", second)),
                ),
            ),
        ).copyWith(defs = mapOf("shop.CartState" to state, second to state, "shop.Open" to mapOf("type" to "object")))

        fun sources(second: String) =
            ContractSources.of(contract(second), mapOf("shop" to "shop.api"), queryFields = false) { false }
        refusal { sources("shop.Cartstate") }.assert().isEqualTo(
            "The generated files shop/CartStateView.kt and shop/CartstateView.kt are apart only by case, and are " +
                "one file on a file system that folds case: rename one of the classes they are named after.",
        )
        sources("shop.BasketState").map { it.path }.assert()
            .contains("shop/CartStateView.kt", "shop/BasketStateView.kt")
    }

    private companion object {
        private val TABLE: JsonNode = ObjectMapper().readTree(
            Path.of(System.getProperty("wow-test.repository.root"))
                .resolve("typescript/wow-generator/test/fixtures/name-rules.json").toFile(),
        )

        /** The pairs the shared table lists under [verdict] of its [section]; never none. */
        private fun pairs(section: String, verdict: String): List<Pair<String, String>> =
            TABLE.path(section).path(verdict).values().map { it.get(0).asString() to it.get(1).asString() }
                .also { it.assert().describedAs("$section.$verdict").isNotEmpty() }
    }
}
