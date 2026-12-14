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

package me.ahoo.wow.openapi

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.openapi.OpenApiFixtures.MANIFEST
import me.ahoo.wow.openapi.OpenApiFixtures.components
import me.ahoo.wow.openapi.OpenApiFixtures.ref
import org.junit.jupiter.api.Test

/** The Manifest's schemas as the document's components ([SchemaComponents]), named as OpenAPI allows. */
class SchemaComponentsTest {
    private val document = ManifestOpenApi.write(MANIFEST)

    @Test
    fun `the Manifest's schemas should become components, named as OpenAPI allows`() {
        val schemas = document.components("schemas")
        schemas.keys.assert().contains("sample.Cart_State", "sample.Cart_State_2", "wow.CommandResult_2", "sample.Item")
        schemas["sample.Cart_State"].assert().isEqualTo(
            mapOf("type" to "object", "properties" to mapOf("item" to ref("schemas", "sample.Item"))),
        )
        schemas["wow.CommandResult_2"].assert().isEqualTo(mapOf("type" to "string", "minLength" to 1))
        val unresolved = SchemaComponents(emptyMap(), emptySet())
        unresolved.ref(Manifest.schemaRef("a.B\$C")).assert().isEqualTo(ref("schemas", "a.B_C"))
        // Only a reference into $defs moves: not another document's, nor a property named $ref.
        val kept = mapOf(
            "\$ref" to "https://example.com/schema",
            "properties" to mapOf("\$ref" to mapOf("type" to "string")),
        )
        SchemaComponents(mapOf("a.B" to kept), emptySet()).schemas.assert().isEqualTo(mapOf("a.B" to kept))
    }

    @Test
    fun `a property's words should stay beside its reference, and a type's on its component`() {
        // OpenAPI 3.1's schemas are JSON Schema 2020-12, which reads the keywords beside a `$ref` (#7262).
        val line = mapOf(
            "type" to "object",
            "title" to "Line",
            "description" to "A line of an order.",
            "properties" to mapOf(
                "price" to mapOf("\$ref" to Manifest.schemaRef("a.Price"), "title" to "Unit price"),
                "discount" to mapOf(
                    "anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to Manifest.schemaRef("a.Price"))),
                    "description" to "What the buyer saves.",
                ),
            ),
        )
        val price = mapOf("type" to "integer", "title" to "Price")
        val schemas = SchemaComponents(mapOf("a.Line" to line, "a.Price" to price), emptySet()).schemas
        schemas["a.Price"].assert().isEqualTo(price)
        schemas["a.Line"].assert().isEqualTo(
            line + (
                "properties" to mapOf(
                    "price" to ref("schemas", "a.Price") + ("title" to "Unit price"),
                    "discount" to mapOf(
                        "anyOf" to listOf(mapOf("type" to "null"), ref("schemas", "a.Price")),
                        "description" to "What the buyer saves.",
                    ),
                )
                ),
        )
    }

    @Test
    fun `a nullable type argument should name a component clearly apart from its non-null sibling (#8911)`() {
        val strict = "a.Box(java.lang.String)"
        val nullable = "a.Box(java.lang.String?)"
        val pair = "a.Pair(java.lang.String?,java.lang.Integer)"
        val nested = "a.Box(a.Box(java.lang.String?)?)"
        val colliding = "a.Box(java.lang.String_Nullable)"
        val empty = emptyMap<String, Any?>()
        val components = SchemaComponents(
            mapOf(
                strict to empty,
                nullable to empty,
                pair to empty,
                nested to empty,
                colliding to empty,
            ),
            emptySet(),
        )
        components.names.assert().isEqualTo(
            mapOf(
                nested to "a.Box_a.Box_java.lang.String_Nullable__Nullable_",
                strict to "a.Box_java.lang.String_",
                nullable to "a.Box_java.lang.String_Nullable_",
                colliding to "a.Box_java.lang.String_Nullable__2",
                pair to "a.Pair_java.lang.String_Nullable_java.lang.Integer_",
            ),
        )
        // Unresolved refs spell nullable type arguments the same way.
        SchemaComponents(emptyMap(), emptySet())
            .ref(Manifest.schemaRef(nullable))
            .assert().isEqualTo(ref("schemas", "a.Box_java.lang.String_Nullable_"))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `value keywords keep literal ref objects verbatim while properties named like keywords still rewrite (#7798)`() {
        val rawRef = Manifest.refSchema("a.Target")
        val target = mapOf("type" to "object")
        val payload = mapOf(
            "type" to "object",
            "default" to rawRef,
            "const" to rawRef,
            "enum" to listOf(rawRef),
            "examples" to listOf(rawRef),
            "example" to rawRef,
            "x-wow-note" to rawRef,
            "dependencies" to listOf("a"),
            "properties" to mapOf(
                "default" to rawRef,
                "enum" to mapOf("type" to "object", "properties" to mapOf("nested" to rawRef)),
            ),
        )
        val components = SchemaComponents(mapOf("a.Payload" to payload, "a.Target" to target), emptySet())
        val rewritten = components.schemas.getValue("a.Payload") as Map<String, Any?>
        rewritten["default"].assert().isEqualTo(rawRef)
        rewritten["const"].assert().isEqualTo(rawRef)
        rewritten["enum"].assert().isEqualTo(listOf(rawRef))
        rewritten["examples"].assert().isEqualTo(listOf(rawRef))
        rewritten["example"].assert().isEqualTo(rawRef)
        rewritten["x-wow-note"].assert().isEqualTo(rawRef)
        rewritten["dependencies"].assert().isEqualTo(listOf("a"))
        val props = rewritten["properties"] as Map<String, Any?>
        props["default"].assert().isEqualTo(ref("schemas", "a.Target"))
        val enumProps = (props["enum"] as Map<String, Any?>)["properties"] as Map<String, Any?>
        enumProps["nested"].assert().isEqualTo(ref("schemas", "a.Target"))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `input tracking follows properties named enum or const and ignores readOnly or refs inside values (#7798)`() {
        val rawRef = Manifest.refSchema("a.Target")
        val target = mapOf(
            "type" to "object",
            "properties" to mapOf("computed" to mapOf("type" to "string", "readOnly" to true)),
            "required" to listOf("computed"),
        )
        val payload = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "default" to rawRef,
                "enum" to mapOf("type" to "object", "properties" to mapOf("nested" to rawRef)),
                "const" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("onlyRead" to mapOf("type" to "string", "readOnly" to true)),
                    "required" to listOf("onlyRead"),
                ),
            ),
        )
        val valueOnly = mapOf(
            "type" to "object",
            "default" to mapOf("properties" to mapOf("fake" to mapOf("type" to "string", "readOnly" to true))),
            "const" to rawRef,
            "properties" to mapOf("name" to mapOf("type" to "string")),
        )
        val components = SchemaComponents(
            defs = mapOf("a.Payload" to payload, "a.ValueOnly" to valueOnly, "a.Target" to target),
            reserved = emptySet(),
            inputRoots = setOf("a.Payload", "a.ValueOnly"),
        )
        components.inputs.keys.assert().containsExactlyInAnyOrder("a.Payload", "a.Target")
        val payloadInput = components.schemas.getValue("a.PayloadInput") as Map<String, Any?>
        val inputProps = payloadInput["properties"] as Map<String, Any?>
        inputProps["default"].assert().isEqualTo(ref("schemas", "a.TargetInput"))
        (inputProps["const"] as Map<String, Any?>).assert().doesNotContainKey("required")
    }
}
