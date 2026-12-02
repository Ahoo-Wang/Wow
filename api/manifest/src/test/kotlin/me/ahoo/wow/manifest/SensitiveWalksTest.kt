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

/**
 * The one statement of what a walk of a schema reads ([SensitiveSchemas]), which the build, the compatibility gate and
 * the reader each call (#7691): which keys it reads, of which kind of schema, which keys hold values, which of an
 * object's keys are names, and the references it follows.
 */
class SensitiveWalksTest {
    private val pan = mapOf("type" to "string", SensitiveSchemas.SENSITIVE to mapOf("level" to "confidential"))
    private val string = mapOf("type" to "string")

    @Test
    fun `a schema is of the kinds its type names, or without one of those its keywords say`() {
        mapOf(
            mapOf("type" to "object") to setOf("object"),
            mapOf("type" to listOf("array", "null"), "properties" to emptyMap<String, Any?>()) to setOf("array"),
            mapOf("type" to listOf("object", "array")) to setOf("object", "array"),
            mapOf("type" to "string", "items" to string) to emptySet(),
            mapOf("properties" to emptyMap<String, Any?>()) to setOf("object"),
            mapOf("additionalProperties" to false) to setOf("object"),
            mapOf("items" to string) to setOf("array"),
            mapOf("prefixItems" to listOf(string)) to setOf("array"),
            mapOf("prefixItems" to listOf(string), "additionalProperties" to string) to setOf("object", "array"),
            mapOf("enum" to listOf("a")) to emptySet(),
        ).forEach { (schema, kinds) ->
            SensitiveSchemas.structures(schema).assert().describedAs("$schema").isEqualTo(kinds)
        }
    }

    @Test
    fun `a walk reads each walked key in its shape and of its kind, and no other key`() {
        val read = listOf(
            mapOf("\$ref" to Manifest.schemaRef("a.Card")) to "\$ref",
            mapOf("type" to "object", "properties" to emptyMap<String, Any?>()) to "properties",
            mapOf("properties" to emptyMap<String, Any?>()) to "properties",
            mapOf("type" to "object", "additionalProperties" to string) to "additionalProperties",
            mapOf("type" to "object", "additionalProperties" to true) to "additionalProperties",
            mapOf("type" to "array", "items" to string) to "items",
            mapOf("items" to string, "properties" to emptyMap<String, Any?>()) to "properties",
            mapOf("items" to string, "properties" to emptyMap<String, Any?>()) to "items",
            mapOf("type" to "array", "prefixItems" to listOf(string)) to "prefixItems",
            mapOf("allOf" to listOf(string)) to "allOf",
            mapOf("anyOf" to listOf(string)) to "anyOf",
            mapOf("oneOf" to listOf(string)) to "oneOf",
        )
        read.forEach { (schema, key) ->
            SensitiveSchemas.reads(schema, key).assert().describedAs("$key of $schema").isTrue()
        }
        read.map { it.second }.toSet().assert().isEqualTo(SensitiveSchemas.WALKED)
        listOf(
            mapOf("\$ref" to "#card") to "\$ref",
            mapOf("\$ref" to 7) to "\$ref",
            mapOf("type" to "object", "properties" to listOf(string)) to "properties",
            mapOf("type" to "array", "items" to string, "properties" to emptyMap<String, Any?>()) to "properties",
            mapOf("type" to "array", "additionalProperties" to string) to "additionalProperties",
            mapOf("type" to "object", "additionalProperties" to listOf(string)) to "additionalProperties",
            mapOf("type" to "object", "items" to string) to "items",
            mapOf("type" to "array", "items" to listOf(string)) to "items",
            mapOf("type" to "object", "prefixItems" to listOf(string)) to "prefixItems",
            mapOf("type" to "array", "prefixItems" to string) to "prefixItems",
            mapOf("allOf" to string) to "allOf",
            mapOf("not" to string) to "not",
            mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to string)) to "patternProperties",
            mapOf("x-wow-note" to string) to "x-wow-note",
        ).forEach { (schema, key) ->
            SensitiveSchemas.reads(schema, key).assert().describedAs("$key of $schema").isFalse()
        }
    }

    @Test
    fun `a key holds values when it is a value's keyword or Wow's own`() {
        listOf("const", "enum", "default", "examples", "dependentRequired", "x-wow-sensitive", "x-wow-note").forEach {
            SensitiveSchemas.holdsValues(it).assert().describedAs(it).isTrue()
        }
        listOf("properties", "if", "x-vendor-note", "\$defs").forEach {
            SensitiveSchemas.holdsValues(it).assert().describedAs(it).isFalse()
        }
    }

    @Test
    fun `a sensitive value below an unread key is named by the key, a name taken as a name and a value passed`() {
        val defs = mapOf("a.Card" to mapOf("type" to "object", "properties" to mapOf("default" to pan)))
        mapOf(
            mapOf("type" to "object", "if" to mapOf("properties" to mapOf("default" to pan))) to listOf("if"),
            mapOf("type" to "object", "patternProperties" to mapOf("x-wow-sensitive" to string)) to emptyList(),
            mapOf("type" to "object", "patternProperties" to mapOf("const" to pan)) to listOf("patternProperties"),
            mapOf("type" to "object", "not" to mapOf("\$ref" to Manifest.schemaRef("a.Card"))) to listOf("not"),
            mapOf("type" to "array", "items" to string, "properties" to mapOf("pan" to pan)) to listOf("properties"),
            mapOf("type" to "object", "default" to pan, "x-wow-note" to pan) to emptyList(),
            mapOf("type" to "object", "if" to mapOf("default" to pan, "examples" to listOf(pan))) to emptyList(),
            mapOf("type" to "object", "properties" to mapOf("pan" to pan)) to emptyList(),
            mapOf("type" to "object", "properties" to listOf(pan)) to listOf("properties"),
        ).forEach { (schema, keys) ->
            SensitiveSchemas.unread(schema, defs).assert().describedAs("$schema").isEqualTo(keys)
        }
    }

    @Test
    fun `a reference no walk follows is named by its keyword and its place, below names and keywords alike`() {
        SensitiveSchemas.unfollowed(
            mapOf(
                "properties" to mapOf(
                    "\$ref" to mapOf("type" to "string"),
                    "default" to mapOf("\$dynamicRef" to "#"),
                ),
                "allOf" to listOf(mapOf("\$recursiveRef" to "#")),
                "if" to mapOf("\$ref" to "#card"),
                "default" to mapOf("\$ref" to "#card"),
                "additionalProperties" to mapOf("\$ref" to Manifest.schemaRef("a.Missing")),
            ),
        ).assert().containsExactly(
            "\$dynamicRef # at properties.default",
            "\$recursiveRef # at allOf[0]",
            "\$ref #card at if",
        )
    }

    @Test
    fun `a name a dependentRequired lists is no reference`() {
        SensitiveSchemas.unfollowed(mapOf("dependentRequired" to mapOf("\$ref" to listOf("a")))).assert().isEmpty()
    }

    @Test
    fun `from a schema, the definitions it reaches are asked too, and a reference to none is one no walk follows`() {
        val defs = mapOf(
            "a.Holder" to mapOf("type" to "object", "additionalProperties" to mapOf("\$dynamicRef" to "#")),
            "a.Named" to mapOf("type" to "object", "properties" to mapOf("default" to Manifest.refSchema("a.Holder"))),
            "a.Loop" to mapOf("type" to "object", "properties" to mapOf("next" to Manifest.refSchema("a.Loop"))),
            "a.Unreached" to mapOf("\$dynamicRef" to "#"),
        )
        SensitiveSchemas.unfollowedFrom(Manifest.refSchema("a.Named"), defs).assert()
            .containsExactly("\$dynamicRef # at additionalProperties in a.Holder")
        SensitiveSchemas.unfollowedFrom(Manifest.refSchema("a.Loop"), defs).assert().isEmpty()
        val missing = mapOf("properties" to mapOf("card" to Manifest.refSchema("a.Card/properties/number")))
        SensitiveSchemas.unfollowedFrom(missing, defs).assert()
            .containsExactly("\$ref #/\$defs/a.Card/properties/number at properties.card, which names no definition")
    }

    @Test
    fun `a reference to a definition that is no object says which it is (#7725)`() {
        val kinds = listOf(
            "oops" to "a string",
            7 to "a number",
            listOf(1) to "a list",
            null to "null",
            true to "true",
            false to "false",
        )
        kinds.forEach { (definition, kind) ->
            SensitiveSchemas.unfollowedFrom(Manifest.refSchema("a.Card"), mapOf("a.Card" to definition)).assert()
                .containsExactly("\$ref #/\$defs/a.Card at the root, whose definition is $kind, not a schema object")
        }
    }
}
