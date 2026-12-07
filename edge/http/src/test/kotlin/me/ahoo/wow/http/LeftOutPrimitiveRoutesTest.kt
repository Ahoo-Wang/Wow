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

package me.ahoo.wow.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tools.jackson.databind.node.ObjectNode

/**
 * A request whose command's Java record takes a primitive the body leaves out (#7760) is refused at the port, as a
 * left-out required property is: 400 `wow.command.malformed`, its violation naming the property, on every Jackson
 * minor Wow runs on; one that gives it `null` is refused as before, with the same problem on both.
 */
class LeftOutPrimitiveRoutesTest {
    data class Stocked(val quantity: Int)

    class Bin {
        var quantity = 0
    }

    private val binModel = aggregate<Bin>(CONTEXT, "bin") {
        lifecycle()
        initial { Bin() }
        decide<JavaStock>(Creation.REQUIRED) { _, body -> Decision.events(Stocked(body.quantity())) }
        evolve<Stocked> { quantity += it.quantity }
        aggregateId<JavaStock> { it.sku() }
    }

    private val manifest: Manifest = cartManifest().let { manifest ->
        val bin = AggregateManifest(
            name = "bin",
            state = StateManifest(Manifest.schemaRef("Bin")),
            commands = listOf(
                CommandManifest(
                    name = "JavaStock",
                    schema = Manifest.schemaRef("JavaStock"),
                    creation = Creation.REQUIRED,
                    routes = listOf(CommandRoutes.unaddressed(CONTEXT, "bin", "JavaStock")),
                    idProperty = "sku",
                ),
            ),
            events = listOf(EventManifest("Stocked", schema = Manifest.schemaRef("Stocked"))),
        )
        val context = manifest.contexts.single()
        manifest.copyWith(
            contexts = listOf(context.copyWith(aggregates = context.aggregates + bin)),
            defs = manifest.defs + ("Bin" to mapOf("type" to "object")),
        )
    }

    private val node = HttpNode(manifest = manifest, aggregates = listOf(binModel))

    /**
     * The problem a caller gets for [body], but for its result's ids and time: the same on Jackson 3.1, whose
     * exception for a primitive is now `InvalidNullException` where it was its superclass `MismatchedInputException`,
     * as on 3.2, which refused nothing here before #7760.
     */
    private fun refusal(body: String): String {
        val refused = node.post("/shop/bin/java-stock", body)
        refused.status.assert().describedAs(refused.body.toString()).isEqualTo(400)
        val problem = refused.body!! as ObjectNode
        val error = problem["result"]["error"]
        error["code"].assert().isEqualTo(problem["code"])
        error["message"].asString().assert().isEqualTo(problem["detail"].asString())
        error["violations"].assert().isEqualTo(problem["violations"])
        return problem.deepCopy().apply { remove("result") }.toString()
    }

    private fun problem(given: String): String =
        """{"type":"urn:wow:error:wow.command.malformed","title":"Malformed command","status":400,""" +
            """"detail":"The body is not a shop.bin.JavaStock.","code":"wow.command.malformed","retry":"none",""" +
            """"violations":[{"path":"quantity","code":"wrong-kind","message":"A value is required, given $given."}]}"""

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        left out   | {"sku":"mug"}                 | none
        given null | {"sku":"mug","quantity":null} | null""",
    )
    fun `a body without a primitive its command's record takes is malformed, naming the property`(
        case: String,
        body: String,
        given: String,
    ) {
        refusal(body).assert().describedAs(case).isEqualTo(problem(given))
        // The body that gives it is decided.
        node.post("/shop/bin/java-stock", """{"sku":"mug","quantity":2}""").status.assert().isEqualTo(200)
    }
}
