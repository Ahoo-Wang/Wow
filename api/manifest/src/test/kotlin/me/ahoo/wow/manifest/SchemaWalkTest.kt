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

class SchemaWalkTest {
    @Test
    fun `children skips value keywords, unwraps named schema maps, and preserves other values`() {
        SchemaWalk.children("const", mapOf("\$ref" to Manifest.schemaRef("a"))).assert().isEmpty()
        SchemaWalk.children("example", mapOf("\$ref" to Manifest.schemaRef("a"))).assert().isEmpty()
        SchemaWalk.children("x-wow-custom", mapOf("\$ref" to Manifest.schemaRef("a"))).assert().isEmpty()

        val propSchema = Manifest.refSchema("sample.Prop")
        SchemaWalk.children("properties", mapOf("default" to propSchema)).assert().isEqualTo(listOf(propSchema))
        SchemaWalk.namedChildren("properties", mapOf("default" to propSchema))
            .assert().isEqualTo(listOf(".default" to propSchema))
        SchemaWalk.children("properties", "not-a-map").assert().isEqualTo(listOf("not-a-map"))
        SchemaWalk.children("items", propSchema).assert().isEqualTo(listOf(propSchema))
        SchemaWalk.namedChildren("items", propSchema).assert().isEqualTo(listOf("" to propSchema))
    }

    @Test
    fun `schemaRefs and refKeys collect reference keywords, ignore values and non-local refs, and visit keyword-named properties`() {
        val schema = mapOf(
            "type" to "object",
            "description" to Manifest.schemaRef("sample.BareString"),
            "\$ref" to 42,
            "allOf" to listOf(
                mapOf("\$ref" to "https://example.com/external.json"),
                mapOf("\$ref" to Manifest.schemaRef("sample.Direct")),
                mapOf("\$dynamicRef" to Manifest.schemaRef("sample.Dynamic")),
                mapOf("\$recursiveRef" to Manifest.schemaRef("sample.Recursive")),
            ),
            "const" to mapOf("\$ref" to Manifest.schemaRef("sample.InConst")),
            "enum" to listOf(mapOf("\$ref" to Manifest.schemaRef("sample.InEnum"))),
            "default" to mapOf("\$ref" to Manifest.schemaRef("sample.InDefault")),
            "examples" to listOf(mapOf("\$ref" to Manifest.schemaRef("sample.InExamples"))),
            "example" to mapOf("\$ref" to Manifest.schemaRef("sample.InExample")),
            "dependentRequired" to mapOf("a" to listOf(Manifest.schemaRef("sample.InDepReq"))),
            "x-wow-meta" to mapOf("\$ref" to Manifest.schemaRef("sample.InExtension")),
            "properties" to mapOf(
                "default" to Manifest.refSchema("sample.DefaultProp"),
                "enum" to Manifest.refSchema("sample.EnumProp"),
                "\$ref" to Manifest.refSchema("sample.RefProp"),
            ),
        )

        val expectedKeys = linkedSetOf(
            "sample.Direct",
            "sample.Dynamic",
            "sample.Recursive",
            "sample.DefaultProp",
            "sample.EnumProp",
            "sample.RefProp",
        )
        SchemaWalk.refKeys(schema).assert().isEqualTo(expectedKeys)
        SchemaWalk.schemaRefs(schema).assert().isEqualTo(expectedKeys.map(Manifest::schemaRef))
    }

    @Test
    fun `reachable follows transitive refs through cycles and ignores missing defs or values`() {
        val defs = mapOf(
            "sample.Root" to mapOf(
                "properties" to mapOf(
                    "a" to Manifest.refSchema("sample.A"),
                    "b" to Manifest.refSchema("sample.A"),
                    "missing" to Manifest.refSchema("sample.Missing"),
                ),
                "default" to mapOf("\$ref" to Manifest.schemaRef("sample.Hidden")),
            ),
            "sample.A" to mapOf(
                "properties" to mapOf(
                    "back" to Manifest.refSchema("sample.Root"),
                    "leaf" to Manifest.refSchema("sample.Leaf"),
                ),
            ),
            "sample.Leaf" to mapOf("type" to "string"),
            "sample.Hidden" to mapOf("type" to "string"),
        )

        SchemaWalk.reachable(listOf("sample.Root", "sample.Root", "sample.Unknown"), defs)
            .keys
            .assert()
            .isEqualTo(setOf("sample.A", "sample.Leaf", "sample.Root"))
    }

    @Test
    fun `anySchema matches inline subschemas, follows defs through cycles, and ignores value keywords`() {
        val isMarked: (Map<*, *>) -> Boolean = { it["readOnly"] == true }

        SchemaWalk.anySchema("primitive", predicate = isMarked).assert().isFalse()
        SchemaWalk.anySchema(listOf("x", mapOf("readOnly" to true)), predicate = isMarked).assert().isTrue()
        SchemaWalk.anySchema(
            mapOf(
                "default" to mapOf("readOnly" to true),
                "example" to mapOf("readOnly" to true),
                "const" to mapOf("\$ref" to Manifest.schemaRef("sample.Marked")),
            ),
            defs = mapOf("sample.Marked" to mapOf("readOnly" to true)),
            predicate = isMarked,
        ).assert().isFalse()

        SchemaWalk.anySchema(
            mapOf(
                "properties" to mapOf(
                    "enum" to mapOf("readOnly" to true),
                ),
            ),
            predicate = isMarked,
        ).assert().isTrue()

        val defs = mapOf(
            "sample.CycleA" to mapOf(
                "allOf" to listOf(
                    mapOf("\$ref" to 123),
                    mapOf("\$ref" to "https://example.com/other"),
                    mapOf("\$ref" to Manifest.schemaRef("sample.Missing")),
                    mapOf("\$ref" to Manifest.schemaRef("sample.CycleB")),
                ),
            ),
            "sample.CycleB" to mapOf(
                "\$ref" to Manifest.schemaRef("sample.CycleA"),
            ),
            "sample.Marked" to mapOf("type" to "string", "readOnly" to true),
        )

        SchemaWalk.anySchema(
            mapOf("\$ref" to Manifest.schemaRef("sample.CycleA")),
            defs = defs,
            predicate = isMarked,
        ).assert().isFalse()

        SchemaWalk.anySchema(
            mapOf(
                "allOf" to listOf(
                    mapOf("\$ref" to Manifest.schemaRef("sample.CycleA")),
                    mapOf("\$dynamicRef" to Manifest.schemaRef("sample.Marked")),
                ),
            ),
            defs = defs,
            predicate = isMarked,
        ).assert().isTrue()
    }
}
