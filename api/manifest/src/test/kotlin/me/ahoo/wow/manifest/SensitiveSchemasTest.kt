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

/** What a read masks of a sensitive schema, and where alternatives give one path two rules ([SensitiveSchemas]). */
class SensitiveSchemasTest {
    private val rule = mapOf(SensitiveSchemas.SENSITIVE to mapOf("level" to "confidential"))
    private val string = mapOf("type" to "string")
    private val defs = mapOf(
        "Code" to string,
        "Pin" to mapOf("type" to "integer"),
        "Tree" to mapOf("type" to "object", "properties" to mapOf("child" to mapOf("\$ref" to Manifest.schemaRef("Tree")))),
        "Nested" to mapOf("type" to "array", "items" to mapOf("\$ref" to Manifest.schemaRef("Nested"))),
    )

    private fun ref(key: String) = mapOf("\$ref" to Manifest.schemaRef(key))

    private fun unmaskable(schema: Map<String, Any?>) = SensitiveSchemas.unmaskable(schema + rule, defs)

    @Test
    fun `strings, arrays and maps of them and alternatives of them should be masked`() {
        listOf(
            string,
            mapOf("type" to listOf("string", "null")),
            mapOf("enum" to listOf("a", "b")),
            mapOf("allOf" to listOf(string, mapOf("const" to "a"))),
            mapOf("allOf" to listOf(string, mapOf("const" to null))),
            ref("Code"),
            mapOf("type" to "array", "items" to mapOf("type" to "array", "items" to ref("Code"))),
            mapOf("prefixItems" to listOf(string), "items" to string),
            mapOf("type" to "object", "additionalProperties" to mapOf("type" to "array", "items" to string)),
            mapOf("anyOf" to listOf(mapOf("type" to "null"), ref("Code"))),
            mapOf("oneOf" to listOf(string, mapOf("type" to "array", "items" to string))),
            mapOf("anyOf" to listOf(string, mapOf("type" to "object", "additionalProperties" to string))),
            mapOf("prefixItems" to listOf(string)),
            mapOf("additionalProperties" to string),
            mapOf("allOf" to listOf(mapOf("type" to listOf("string", "integer")), mapOf("const" to "a"))),
            mapOf("allOf" to listOf(mapOf("type" to "array", "items" to string), mapOf("items" to ref("Code")))),
            mapOf("allOf" to listOf(mapOf("type" to "object"), mapOf("additionalProperties" to string))),
            mapOf("allOf" to listOf(mapOf("type" to "null"), string)),
            mapOf("allOf" to listOf(string, mapOf("type" to "null"))),
            mapOf("allOf" to listOf(emptyMap<String, Any?>(), string)),
            mapOf("allOf" to listOf(string, emptyMap<String, Any?>())),
            mapOf("items" to string),
            // Without type, of both kinds: an array of strings or a map of them.
            mapOf("items" to string, "additionalProperties" to string),
        ).forEach { schema -> unmaskable(schema).assert().describedAs("$schema").isNull() }
    }

    @Test
    fun `any other value should be refused, saying what it holds`() {
        mapOf(
            ref("Pin") to "integer values",
            mapOf("type" to listOf("string", "integer")) to "string or integer values",
            mapOf("enum" to listOf("a", 1)) to "string or integer values",
            mapOf("type" to "array", "items" to mapOf("type" to "object", "additionalProperties" to string)) to
                "an array of a map of string values",
            mapOf("type" to "object", "properties" to mapOf("a" to string)) to "objects",
            mapOf("type" to "object", "additionalProperties" to true) to "a map of values of no known type",
            ref("Tree") to "objects",
            mapOf("allOf" to listOf(string, mapOf("type" to "array", "items" to string))) to "values of no known type",
            mapOf("anyOf" to listOf(string, mapOf("type" to "number"))) to "alternatives of string values and number values",
            mapOf("type" to "array") to "an array of values of no known type",
            mapOf("allOf" to listOf(mapOf("type" to "array", "items" to string), string)) to "values of no known type",
            mapOf("allOf" to listOf(mapOf("additionalProperties" to string), string)) to "values of no known type",
            mapOf("type" to "null") to "nulls",
            mapOf("enum" to listOf(true, 1.5, null)) to "boolean or number or null values",
            ref("Missing") to "values of no known type",
            mapOf("\$ref" to "https://example.com/Code") to "values of no known type",
            ref("Nested") to "an array of values of no known type",
            emptyMap<String, Any?>() to "values of no known type",
            mapOf("items" to string, "properties" to mapOf("a" to string)) to
                "alternatives of objects and an array of string values",
            mapOf("type" to "array", "prefixItems" to listOf(string), "items" to false) to
                "an array of alternatives of string values and values of no known type",
            mapOf("type" to "array", "prefixItems" to listOf(string), "items" to true) to
                "an array of alternatives of string values and values of no known type",
            mapOf("anyOf" to listOf(string, true)) to
                "alternatives of string values and values of no known type",
        ).forEach { (schema, held) ->
            unmaskable(schema).assert().describedAs("$schema")
                .isEqualTo("is sensitive but holds $held, which no read masks as a string")
        }
    }

    @Test
    fun `alternatives should mask each path by one rule, where the rule lands`() {
        fun holding(name: String, schema: Map<String, Any?>) =
            mapOf("type" to "object", "properties" to mapOf(name to schema))
        val display = mapOf(SensitiveSchemas.SENSITIVE to mapOf("level" to "display"))
        SensitiveSchemas.conflict(listOf(holding("code", string + rule), holding("code", string + rule)), defs)
            .assert().isNull()
        SensitiveSchemas.conflict(listOf(holding("code", string + rule), holding("code", string + display)), defs)
            .assert().isEqualTo(
                "mask code by two rules, {level=confidential} and {level=display}, while a value takes one",
            )
        val map = mapOf("type" to "object", "additionalProperties" to ref("Code"))
        SensitiveSchemas.conflict(
            listOf(
                holding("tags", mapOf("type" to "array", "items" to holding("code", string + rule))),
                holding("tags", mapOf("type" to "array", "items" to holding("code", string + display))),
            ),
            defs,
        ).assert().contains("mask tags[].code by two rules")
        SensitiveSchemas.conflict(listOf(holding("byName", map + rule), holding("byName", map + display)), defs)
            .assert().contains("mask byName{} by two rules")
        SensitiveSchemas.conflict(listOf(string + rule, string + display), defs).assert()
            .contains("mask the value by two rules")
        SensitiveSchemas.conflict(listOf(ref("Tree"), ref("Tree")), defs).assert().isNull()
        val objects = mapOf("type" to "object", "properties" to mapOf("a" to string))
        SensitiveSchemas.conflict(listOf(holding("o", objects + rule), holding("o", objects + display)), defs)
            .assert().contains("mask o by two rules")
        val either = mapOf("anyOf" to listOf(string, mapOf("type" to "array", "items" to string)))
        SensitiveSchemas.conflict(listOf(holding("e", either + rule), holding("e", either + display)), defs)
            .assert().contains("mask e by two rules")
        // An enclosing x-wow-sensitive rule governs its referenced/contained value type without conflicting with it.
        val defsWithSensitive = defs + ("MaskedText" to (string + display))
        val maskedMap = mapOf("type" to "object", "additionalProperties" to ref("MaskedText"))
        SensitiveSchemas.conflict(
            listOf(holding("params", maskedMap + rule), holding("other", string)),
            defsWithSensitive,
        ).assert().isNull()
        SensitiveSchemas.conflict(
            listOf(holding("params", maskedMap + rule), holding("params", maskedMap + display)),
            defsWithSensitive,
        ).assert().contains("mask params{} by two rules")
    }
}
