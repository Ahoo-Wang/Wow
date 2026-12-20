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
import me.ahoo.wow.manifest.tools.schema.MalformedSchemaException
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Direct behavioral coverage for [SchemaShapes] schema inspection, validation, and default-location helpers (#7797). */
class SchemaShapesTest {
    @Test
    fun `jsonTypeName describes every JSON value type and arbitrary JVM types`() {
        SchemaShapes.jsonTypeName(null).assert().isEqualTo("null")
        SchemaShapes.jsonTypeName(emptyMap<String, Any?>()).assert().isEqualTo("object")
        SchemaShapes.jsonTypeName(emptyList<Any?>()).assert().isEqualTo("array")
        SchemaShapes.jsonTypeName("abc").assert().isEqualTo("string")
        SchemaShapes.jsonTypeName(true).assert().isEqualTo("boolean")
        SchemaShapes.jsonTypeName(42).assert().isEqualTo("number")
        SchemaShapes.jsonTypeName(Any()).assert().isEqualTo("Object")
    }

    @Test
    fun `requireList, requireObject, and cyclic ref format locations with and without source and path`() {
        assertThrows<MalformedSchemaException> {
            SchemaShapes.requireList(mapOf("required" to true), "required")
        }.message.assert().contains("at required", "expected a JSON array", "boolean")

        assertThrows<MalformedSchemaException> {
            SchemaShapes.requireObject(mapOf("properties" to 123), "properties")
        }.message.assert().contains("at properties", "expected a JSON object", "number")

        val cyclic = mapOf("A" to mapOf("\$ref" to "#/\$defs/A"))
        assertThrows<MalformedSchemaException> {
            SchemaShapes.resolve(mapOf("\$ref" to "#/\$defs/A"), cyclic)
        }.message.assert().contains("Cyclic \$ref in schema:")

        assertThrows<MalformedSchemaException> {
            SchemaShapes.resolve(mapOf("\$ref" to "#/\$defs/A"), cyclic, source = "baseline.json")
        }.message.assert().contains("Cyclic \$ref in baseline.json:")
    }

    @Test
    fun `resolve merges sibling allOf, conflicting keywords, and nullable oneOf alternatives`() {
        val defs = mapOf(
            "Base" to mapOf(
                "type" to "string",
                "minLength" to 2,
                "pattern" to "^[a-z]+$",
                "allOf" to listOf(mapOf("maxLength" to 10)),
            ),
            "Union" to mapOf(
                "oneOf" to listOf(mapOf("type" to "string"), mapOf("type" to "integer")),
            ),
            "Free" to mapOf("description" to "untyped"),
        )
        val merged = SchemaShapes.resolve(
            mapOf(
                "\$ref" to "#/\$defs/Base",
                "minLength" to 4,
                "pattern" to "^[a-z]{4}$",
                "allOf" to listOf(mapOf("maxLength" to 8)),
            ),
            defs,
        )
        merged["minLength"].assert().isEqualTo(4)
        merged["pattern"].assert().isEqualTo("^[a-z]+$")
        (merged["allOf"] as List<*>).size.assert().isEqualTo(3)

        val nullableOneOf = SchemaShapes.resolve(
            mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/Union"))),
            defs,
        )
        (nullableOneOf["oneOf"] as List<*>).size.assert().isEqualTo(3)

        val nullableFree = SchemaShapes.resolve(
            mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/Free"))),
            defs,
        )
        (nullableFree["anyOf"] as List<*>).size.assert().isEqualTo(2)
    }

    @Test
    fun `schema structure helpers work with default source and path arguments`() {
        val defs = mapOf(
            "Inner" to mapOf(
                "type" to "object",
                "properties" to mapOf("sku" to mapOf("type" to "string", "x-wow-alias" to listOf("state.code"))),
                "required" to listOf("sku"),
                "additionalProperties" to mapOf("type" to "string"),
            ),
            "ReadOnlyStr" to mapOf("type" to "string", "readOnly" to true),
        )
        val obj = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "kind" to mapOf("type" to "string", "const" to "card"),
                "id" to mapOf("type" to "string", "x-wow-alias" to listOf("state.ref")),
            ),
            "required" to listOf("kind"),
            "allOf" to listOf(mapOf("\$ref" to "#/\$defs/Inner")),
        )
        SchemaShapes.properties(obj).keys.assert().containsExactlyInAnyOrder("kind", "id")
        SchemaShapes.required(obj).assert().containsExactly("kind")
        SchemaShapes.aliases(SchemaShapes.properties(obj)["id"]).assert().containsExactly("state.ref")
        SchemaShapes.discriminators(obj, defs).assert().isEqualTo(mapOf("kind" to setOf<Any?>("card")))
        SchemaShapes.effectiveTypes(obj, defs).assert().isEqualTo(setOf("object"))
        SchemaShapes.ownOrObjectTypes(mapOf("allOf" to listOf(mapOf("\$ref" to "#/\$defs/Inner"))), defs)
            .assert().isEqualTo(setOf("object"))
        SchemaShapes.admitsObject(obj, defs).assert().isTrue()
        SchemaShapes.parts(obj, defs).mapNotNull { (it["properties"] as? Map<*, *>)?.keys }.flatten()
            .assert().containsExactlyInAnyOrder("kind", "id", "sku")
        SchemaShapes.partsWithSeen(obj, defs).map { it.second }.assert().contains(setOf("Inner"))
        val cyclicDefs = mapOf(
            "Loop" to mapOf(
                "allOf" to listOf(mapOf("\$ref" to "#/\$defs/Loop"), mapOf("\$ref" to "#/\$defs/Missing")),
                "properties" to mapOf("v" to mapOf("type" to "string")),
            ),
        )
        SchemaShapes.parts(cyclicDefs["Loop"]!!, cyclicDefs, setOf("Loop"))
            .mapNotNull { (it["properties"] as? Map<*, *>)?.keys }
            .flatten()
            .assert().containsExactly("v")
        SchemaShapes.additionalPropertiesOf(obj, defs).assert().isEqualTo(mapOf("type" to "string"))
        SchemaShapes.additionalPairOf(obj, mapOf("type" to "object", "additionalProperties" to false), defs, defs)
            .assert().isNotNull()
        SchemaShapes.objectProperties(obj, defs).keys.assert().containsExactlyInAnyOrder("kind", "id", "sku")
        SchemaShapes.objectRequired(obj, defs).assert().containsExactlyInAnyOrder("kind", "sku")
        SchemaShapes.isReadOnly(mapOf("\$ref" to "#/\$defs/ReadOnlyStr"), defs).assert().isTrue()
        SchemaShapes.hasUnwrappedMember(obj, defs).assert().isTrue()
        SchemaShapes.residualMembers(obj, defs).assert().isEmpty()
    }
}
