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
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.api.Test

/**
 * A request whose command's Java record takes a primitive the body leaves out (#7760) is refused at the port, as a
 * left-out required property is: 400 `wow.command.malformed`, its violation naming the property, on every Jackson
 * minor Wow runs on.
 */
class LeftOutPrimitiveRoutesTest {
    data class Stocked(val quantity: Int)

    class Bin {
        var quantity = 0
    }

    private val binModel = aggregate<Bin>(CONTEXT, "bin") {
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
        )
        val context = manifest.contexts.single()
        manifest.copyWith(
            contexts = listOf(context.copyWith(aggregates = context.aggregates + bin)),
            defs = manifest.defs + ("Bin" to mapOf("type" to "object")),
        )
    }

    private val node = HttpNode(manifest = manifest, aggregates = listOf(binModel))

    @Test
    fun `a body that leaves out a primitive its command's record takes is malformed`() {
        val refused = node.post("/shop/bin/java-stock", """{"sku":"mug"}""")

        refused.status.assert().describedAs(refused.body.toString()).isEqualTo(400)
        val problem = refused.body!!
        problem["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        problem["violations"].size().assert().isEqualTo(1)
        problem["violations"][0]["path"].asString().assert().isEqualTo("quantity")
        problem["violations"][0]["code"].asString().assert().isEqualTo("wrong-kind")
        problem["violations"][0]["message"].asString().assert().isEqualTo("A value is required, given none.")
        // The body that gives it is decided.
        node.post("/shop/bin/java-stock", """{"sku":"mug","quantity":2}""").status.assert().isEqualTo(200)
    }
}
