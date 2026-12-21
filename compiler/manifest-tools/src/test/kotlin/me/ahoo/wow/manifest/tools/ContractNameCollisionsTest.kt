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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.codegen.ContractSources
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path

/**
 * D484 ⑧: names that each are a name can still give one identifier of the contract. Two aggregates of one object
 * (`order-item`, `order_item`) and two commands of one constant (`PlaceOrder`, `place-order`) were written twice, and
 * the contract did not compile (`Conflicting declarations`), with nothing saying which names met. The generation is
 * refused instead, naming the context, both entries and what they share. The pairs of aggregates are those the
 * TypeScript generator refuses too, by the table of cases a test of each reads.
 */
class ContractNameCollisionsTest {
    private fun aggregate(name: String, vararg commands: CommandManifest) = AggregateManifest(
        name,
        state = StateManifest(Manifest.schemaRef("shop.OrderState")),
        commands = commands.toList(),
    )

    private fun command(name: String, mounted: Boolean = false, system: Boolean = false) =
        CommandManifest(name, schema = Manifest.schemaRef("shop.PlaceOrder"), system = system, mounted = mounted)

    private fun generate(vararg aggregates: AggregateManifest): String = ContractSources.of(
        ContextManifest("shop", aggregates = aggregates.toList()),
        emptyMap(),
        mapOf("shop" to "shop.api"),
        queryFields = false,
    ).text

    /** The message the generation of the [aggregates] is refused with. */
    private fun refusal(vararg aggregates: AggregateManifest): String =
        assertThrows<IllegalStateException> { generate(*aggregates) }.message!!

    @Test
    fun `two aggregates of one object should be refused naming the context, both and the object`() {
        refusal(aggregate("order-item"), aggregate("order_item")).assert().isEqualTo(
            "The aggregates order-item and order_item of the context shop are both ShopContract.OrderItem: name " +
                "one of them otherwise (@Name), so that each object is one aggregate's.",
        )
    }

    @Test
    fun `an aggregate named as a member of the contract and one named as its object should be refused`() {
        // `errors` is the object `ErrorsAggregate`, apart from the context's `Errors` (#6945).
        refusal(aggregate("errors"), aggregate("errors-aggregate")).assert().startsWith(
            "The aggregates errors and errors-aggregate of the context shop are both ShopContract.ErrorsAggregate:",
        )
    }

    @Test
    fun `the pairs of aggregates the shared table says collide should be refused, and those it says are apart generated`() {
        pairs("collide").assert().isNotEmpty()
        pairs("collide").forEach { (first, second) ->
            refusal(aggregate(first), aggregate(second)).assert().describedAs("$first, $second")
                .startsWith("The aggregates $first and $second of the context shop are both ShopContract.")
        }
        pairs("apart").assert().isNotEmpty()
        pairs("apart").forEach { (first, second) ->
            generate(aggregate(first), aggregate(second)).assert().describedAs("$first, $second").contains(
                "public const val NAME: kotlin.String = \"$first\"",
                "public const val NAME: kotlin.String = \"$second\"",
            )
        }
    }

    @Test
    fun `two commands of one constant should be refused naming the aggregate, both and the constant`() {
        refusal(aggregate("order-item", command("PlaceOrder"), command("place-order"))).assert().isEqualTo(
            "The commands PlaceOrder and place-order of the aggregate order-item of the context shop are both " +
                "ShopContract.OrderItem.Commands.PLACE_ORDER: name one of them otherwise (@Name), so that each " +
                "constant is one command's.",
        )
        refusal(aggregate("order"), aggregate("log", command("HTTPLog"), command("HttpLog"))).assert().startsWith(
            "The commands HTTPLog and HttpLog of the aggregate log of the context shop are both " +
                "ShopContract.Log.Commands.HTTP_LOG:",
        )
    }

    @Test
    fun `commands of one constant should generate where the contract holds a constant for one of them at most`() {
        // A mounted command and one of the framework's own have no constant; another aggregate's is another object's.
        val text = generate(
            aggregate(
                "order",
                command("PlaceOrder"),
                command("place-order", mounted = true),
                command("Place_Order", system = true),
            ),
            aggregate("cart", command("PlaceOrder")),
        )
        text.assert().contains(
            "public const val PLACE_ORDER: kotlin.String = \"shop.order.PlaceOrder\"",
            "public const val PLACE_ORDER: kotlin.String = \"shop.cart.PlaceOrder\"",
        )
        Regex("const val PLACE_ORDER").findAll(text).count().assert().isEqualTo(2)
    }

    private companion object {
        private val TABLE: JsonNode = ObjectMapper().readTree(
            Path.of(System.getProperty("wow-test.repository.root"))
                .resolve("typescript/wow-generator/test/fixtures/name-rules.json").toFile(),
        ).get("aggregatesOfOneName")

        /** The pairs of aggregate names the shared table gives the [verdict] `collide` or `apart`. */
        private fun pairs(verdict: String): List<Pair<String, String>> =
            TABLE.path(verdict).values().map { it.get(0).asString() to it.get(1).asString() }
    }
}
