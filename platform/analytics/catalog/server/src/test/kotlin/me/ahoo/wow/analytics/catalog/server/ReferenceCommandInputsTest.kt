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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.manifest.Manifest
import org.junit.jupiter.api.Test

/** The inputs a row's form asks for follow a command's body, however its schema spells the body's properties. */
class ReferenceCommandInputsTest {
    private val level = mapOf(
        "type" to "string",
        "enum" to listOf("GOLD", "SILVER"),
        "description" to "How the member is ranked.",
    )
    private val points = mapOf("type" to "integer", "format" to "int64")
    private val properties = linkedMapOf<String, Any?>("level" to level, "points" to points)
    private val expected = listOf(
        CommandInput(
            "level",
            "string",
            required = true,
            options = listOf("GOLD", "SILVER"),
            description = "How the member is ranked.",
        ),
        CommandInput("points", "integer", required = false, format = "int64"),
    )

    private fun ref(key: String) = mapOf("\$ref" to "#/\$defs/$key")

    private fun nullable(schema: Map<String, Any?>) = mapOf("anyOf" to listOf(mapOf("type" to "null"), schema))

    private fun bodyOf(properties: Map<String, Any?>) =
        mapOf("type" to "object", "properties" to properties, "required" to listOf("level"))

    private fun manifestOf(body: Map<String, Any?>): Manifest = manifest(
        contexts = listOf(
            context(
                name = "crm",
                aggregates = listOf(
                    aggregate(
                        name = "member",
                        state = "#/\$defs/crm.State",
                        commands = listOf(command(name = "Rank", schema = "#/\$defs/crm.Rank")),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "crm.Rank" to body,
            "crm.Level" to level,
            "crm.Points" to points,
            "crm.Terms" to bodyOf(properties),
            "crm.Address" to mapOf("type" to "object", "properties" to mapOf("city" to mapOf("type" to "string"))),
        ),
    )

    private fun inputsOf(body: Map<String, Any?>) =
        DatasetReferenceActions.inputsOf(manifestOf(body), "#/\$defs/crm.Rank")

    @Test
    fun `an enumeration a module uses twice should be the input it is written in place`() {
        inputsOf(bodyOf(properties)).assert().isEqualTo(expected)
        val referred = bodyOf(linkedMapOf("level" to ref("crm.Level"), "points" to ref("crm.Points")))
        inputsOf(referred).assert().isEqualTo(expected)
        // So the row offers the command.
        DatasetReferenceActions.offered(manifestOf(referred), DatasetReference("crm", "member")).map { it.first.name }
            .assert().containsExactly("Rank")
    }

    @Test
    fun `what a use says of its type should come before what the type says`() {
        val told =
            bodyOf(linkedMapOf("level" to ref("crm.Level") + ("description" to "The new rank."), "points" to points))
        inputsOf(told).assert()
            .isEqualTo(listOf(expected.first().copy(description = "The new rank."), expected.last()))
    }

    @Test
    fun `a nullable reference should be a nullable input`() {
        inputsOf(bodyOf(linkedMapOf("level" to nullable(ref("crm.Level")), "points" to nullable(ref("crm.Points")))))
            .assert().isEqualTo(expected.map { it.copy(nullable = true) })
    }

    @Test
    fun `the properties of an unwrapped member should be inputs of the body`() {
        val own = mapOf("type" to "object", "properties" to emptyMap<String, Any?>())
        inputsOf(own + ("allOf" to listOf(bodyOf(properties)))).assert().isEqualTo(expected)
        inputsOf(own + ("allOf" to listOf(ref("crm.Terms")))).assert().isEqualTo(expected)
    }

    @Test
    fun `an enumeration of one value should offer it`() {
        inputsOf(bodyOf(mapOf("level" to mapOf("const" to "GOLD")))).assert()
            .isEqualTo(listOf(CommandInput("level", "string", required = true, options = listOf("GOLD"))))
    }

    @Test
    fun `a reference to an object, or a union, should leave the body without a form`() {
        inputsOf(bodyOf(mapOf("level" to level, "address" to ref("crm.Address")))).assert().isNull()
        inputsOf(bodyOf(mapOf("level" to mapOf("anyOf" to listOf(level, points))))).assert().isNull()
        inputsOf(mapOf("anyOf" to listOf(ref("crm.Terms"), ref("crm.Address")))).assert().isNull()
    }
}
