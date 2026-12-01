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

package me.ahoo.wow.query.schema

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.SensitiveSchemas
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The reader refuses a `@Sensitive` value a Manifest holds where no walk reads (#7691), as the build does, so a node
 * fails closed on a Manifest that holds one anyway: below a key no walk reads in the shape it holds, at the root, below a
 * property and behind a `$ref`, and a reference no walk follows wherever it sits in the schema it reads.
 */
class UnreadKeysReaderTest {
    private fun read(defs: Map<String, Any?>, schema: Map<*, *>) =
        ManifestSchemaReader(defs, "shop", ManifestFixtures.STRATEGIES).declaration(schema, QueryField("state"))

    private val card = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "number" to mapOf("type" to "string", SensitiveSchemas.SENSITIVE to mapOf("level" to "confidential")),
        ),
    )

    /** Each kind of key no walk reads, with a schema that holds a sensitive value below it. */
    private val kinds: Map<String, Map<String, Any?>> = mapOf(
        "patternProperties" to mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to card)),
        "contentSchema" to mapOf("type" to "string", "contentSchema" to card),
        "if" to mapOf("type" to "object", "if" to card),
        "then" to mapOf("type" to "object", "if" to mapOf("required" to listOf("label")), "then" to card),
        "dependentSchemas" to mapOf("type" to "object", "dependentSchemas" to mapOf("label" to card)),
        "unevaluatedProperties" to mapOf("type" to "object", "unevaluatedProperties" to card),
        "contains" to mapOf("type" to "array", "contains" to card),
        "propertyNames" to mapOf("type" to "object", "propertyNames" to card),
        "\$defs" to mapOf("type" to "object", "\$defs" to mapOf("inner" to card)),
        "x-vendor-cards" to mapOf("type" to "object", "x-vendor-cards" to card),
        "allOf" to mapOf("allOf" to card),
        "items" to mapOf("type" to "array", "items" to listOf(card)),
    )

    @Test
    fun `a sensitive value below a key no walk reads should be refused, at the root, below a property, behind a ref`() {
        kinds.forEach { (key, schema) ->
            val below = "Masked query schema holds a @Sensitive value below $key at"
            assertThrows<QuerySchemaConflictException> { read(emptyMap(), schema) }.message.assert()
                .describedAs(key).contains("$below [state]")
            val property = mapOf("type" to "object", "properties" to mapOf("cards" to schema))
            assertThrows<QuerySchemaConflictException> { read(emptyMap(), property) }.message.assert()
                .describedAs("$key below a property").contains("$below [state.cards]")
            val reference = mapOf("\$ref" to "#/\$defs/a.Cards")
            val referred = mapOf("type" to "object", "properties" to mapOf("cards" to reference))
            assertThrows<QuerySchemaConflictException> { read(mapOf("a.Cards" to schema), referred) }.message.assert()
                .describedAs("$key behind a ref").contains("$below [state.cards]")
        }
    }

    @Test
    fun `a sensitive value behind a reference below a key no walk reads should be refused, the reference followed`() {
        val reference = mapOf("\$ref" to "#/\$defs/a.Card")
        val schema = mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to reference))
        assertThrows<QuerySchemaConflictException> { read(mapOf("a.Card" to card), schema) }.message.assert()
            .contains("below patternProperties at [state]")
    }

    @Test
    fun `a reference no walk follows should be refused in a definition the schema reaches, and a name is no keyword`() {
        val holder = mapOf("type" to "object", "additionalProperties" to mapOf("\$dynamicRef" to "#"))
        assertThrows<QuerySchemaConflictException> {
            read(mapOf("a.Holder" to holder), mapOf("\$ref" to "#/\$defs/a.Holder"))
        }.message.assert().contains("refers where no walk follows", "in a.Holder")
        // A property named as a keyword is a name: its schema is read, and no reference.
        val named = mapOf("type" to "object", "properties" to mapOf("\$ref" to mapOf("type" to "string")))
        read(emptyMap(), named).assert().isNotNull()
    }

    @Test
    fun `a reference no walk follows should be refused wherever it sits in the schema`() {
        mapOf(
            "\$dynamicRef" to mapOf("\$dynamicRef" to "#/\$defs/a.Cards"),
            "\$recursiveRef" to mapOf("\$recursiveRef" to "#"),
            "\$ref" to mapOf("\$ref" to "#card"),
        ).forEach { (keyword, reference) ->
            listOf(
                mapOf("type" to "object", "additionalProperties" to reference),
                mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to reference)),
            ).forEach { schema ->
                assertThrows<QuerySchemaConflictException> { read(mapOf("a.Cards" to card), schema) }.message
                    .assert().describedAs("$keyword in $schema").contains("refers where no walk follows", keyword)
            }
        }
    }

    @Test
    fun `the reader should read every key the one statement says a walk reads, and those alone`() {
        // A sensitive integer, which no read masks: reached below a key, the reader refuses it as unmaskable.
        val pin = mapOf("type" to "integer", SensitiveSchemas.SENSITIVE to mapOf("level" to "confidential"))
        val walked = mapOf(
            "\$ref" to mapOf("\$ref" to "#/\$defs/a.Pin"),
            "properties" to mapOf("type" to "object", "properties" to mapOf("pin" to pin)),
            "items" to mapOf("type" to "array", "items" to pin),
            "additionalProperties" to mapOf("type" to "object", "additionalProperties" to pin),
            "allOf" to mapOf("allOf" to listOf(pin)),
            "anyOf" to mapOf("anyOf" to listOf(pin, mapOf("type" to "null"))),
            "oneOf" to mapOf("oneOf" to listOf(pin, mapOf("type" to "null"))),
            "prefixItems" to mapOf("type" to "array", "prefixItems" to listOf(pin)),
        )
        walked.keys.assert().isEqualTo(SensitiveSchemas.WALKED)
        walked.forEach { (key, schema) ->
            assertThrows<QuerySchemaConflictException> { read(mapOf("a.Pin" to pin), schema) }.message.assert()
                .describedAs(key).contains("is sensitive but holds integer values")
        }
        // Any other key holding it is no key the reader walks: it is refused as one.
        assertThrows<QuerySchemaConflictException> { read(emptyMap(), mapOf("not" to pin)) }.message.assert()
            .contains("below not at [state], which no read walks")
    }

    @Test
    fun `a reference no walk follows should be refused at the root, in a list, as no string, and two references away`() {
        fun refusal(schema: Map<*, *>, defs: Map<String, Any?> = emptyMap()) =
            assertThrows<QuerySchemaConflictException> { read(defs, schema) }.message
        refusal(mapOf("\$dynamicRef" to "#")).assert().contains("\$dynamicRef # at the root")
        refusal(mapOf("allOf" to listOf(mapOf("\$recursiveRef" to "#")))).assert().contains("at allOf[0]")
        refusal(mapOf("type" to "object", "additionalProperties" to mapOf("\$ref" to 7))).assert()
            .contains("\$ref 7 at additionalProperties")
        // A definition reached through another, as far as the references a walk follows go.
        val defs = mapOf(
            "a.Outer" to mapOf(
                "type" to "object",
                "properties" to mapOf("inner" to mapOf("\$ref" to "#/\$defs/a.Holder")),
            ),
            "a.Holder" to mapOf("type" to "object", "additionalProperties" to mapOf("\$dynamicRef" to "#")),
        )
        refusal(mapOf("\$ref" to "#/\$defs/a.Outer"), defs).assert().contains("in a.Holder")
    }

    @Test
    fun `a map's values are read as a schema or a boolean, and in another shape refused as unread`() {
        val closed = mapOf(
            "type" to "object",
            "properties" to mapOf("a" to mapOf("type" to "string")),
            "additionalProperties" to false,
        )
        read(emptyMap(), closed).assert().isNotNull()
        assertThrows<QuerySchemaConflictException> {
            read(emptyMap(), mapOf("type" to "object", "additionalProperties" to listOf(card)))
        }.message.assert().contains("below additionalProperties at [state]")
    }

    @Test
    fun `below a key no walk reads, a value-holding key is no schema and a recursive reference ends`() {
        val values = mapOf("^.+$" to mapOf("type" to "string", "default" to card, "examples" to listOf(card)))
        read(emptyMap(), mapOf("type" to "object", "patternProperties" to values)).assert().isNotNull()
        val node = mapOf("type" to "object", "properties" to mapOf("next" to mapOf("\$ref" to "#/\$defs/a.Node")))
        val reference = mapOf("\$ref" to "#/\$defs/a.Node")
        val recursive = mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to reference))
        read(mapOf("a.Node" to node), recursive).assert().isNotNull()
    }

    @Test
    fun `a property named as a keyword that holds values is a name, below which a sensitive value is refused`() {
        val pan = mapOf("type" to "string", SensitiveSchemas.SENSITIVE to mapOf("level" to "confidential"))
        listOf("default", "const", "enum", "examples", "x-wow-note").forEach { name ->
            mapOf(
                "if" to mapOf("type" to "object", "if" to mapOf("properties" to mapOf(name to pan))),
                "patternProperties" to mapOf("type" to "object", "patternProperties" to mapOf(name to pan)),
                "dependentSchemas" to mapOf(
                    "type" to "object",
                    "dependentSchemas" to mapOf(name to mapOf("properties" to mapOf("pan" to pan))),
                ),
                "\$defs" to mapOf("type" to "object", "\$defs" to mapOf(name to pan)),
            ).forEach { (key, schema) ->
                assertThrows<QuerySchemaConflictException> { read(emptyMap(), schema) }.message.assert()
                    .describedAs("$name below $key").contains("below $key at [state]")
            }
        }
    }

    @Test
    fun `a definition reached only through a property named as such a keyword is followed`() {
        val holder = mapOf("type" to "object", "additionalProperties" to mapOf("\$dynamicRef" to "#"))
        val named = mapOf(
            "type" to "object",
            "properties" to mapOf("default" to mapOf("\$ref" to "#/\$defs/a.Holder")),
        )
        assertThrows<QuerySchemaConflictException> { read(mapOf("a.Holder" to holder), named) }.message.assert()
            .contains("refers where no walk follows", "in a.Holder")
    }

    @Test
    fun `a keyword of the kind a type does not name is read by no walk, below which a sensitive value is refused`() {
        // The reader reads a typed schema by its type alone: an array's `properties`, an object's `items`.
        val pan = mapOf("type" to "string", SensitiveSchemas.SENSITIVE to mapOf("level" to "confidential"))
        mapOf(
            "properties" to mapOf(
                "type" to "array",
                "items" to mapOf("type" to "string"),
                "properties" to mapOf("pan" to pan),
            ),
            "additionalProperties" to mapOf("type" to "array", "additionalProperties" to pan),
            "items" to mapOf("type" to "object", "properties" to mapOf("a" to pan), "items" to pan),
            "prefixItems" to mapOf("type" to "object", "prefixItems" to listOf(pan)),
        ).forEach { (key, schema) ->
            assertThrows<QuerySchemaConflictException> { read(emptyMap(), schema) }.message.assert()
                .describedAs(key).contains("below $key at [state]")
        }
    }

    @Test
    fun `a reference into the definitions that names none is one no walk follows, wherever it sits`() {
        val dangling = mapOf("\$ref" to "#/\$defs/a.Card/properties/number")
        val defs = mapOf(
            "a.Card" to card,
            "a.Holder" to mapOf("type" to "object", "properties" to mapOf("c" to dangling)),
        )
        listOf(
            mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to dangling)),
            mapOf("type" to "object", "properties" to mapOf("a.b" to dangling)),
            mapOf("type" to "object", "properties" to mapOf("card" to dangling)),
            mapOf("\$ref" to "#/\$defs/a.Holder"),
        ).forEach { schema ->
            assertThrows<QuerySchemaConflictException> { read(defs, schema) }.message.assert().describedAs("$schema")
                .contains("refers where no walk follows", "a.Card/properties/number", "which names no definition")
        }
    }

    @Test
    fun `an event among the variants that refers where no walk follows, or holds one below such a key, is refused`() {
        val reader = ManifestSchemaReader(emptyMap(), "shop", ManifestFixtures.STRATEGIES)
        val plain = mapOf("type" to "object", "properties" to mapOf("note" to mapOf("type" to "string")))
        mapOf(
            "refers where no walk follows" to
                mapOf("type" to "object", "additionalProperties" to mapOf("\$dynamicRef" to "#")),
            "below patternProperties" to kinds.getValue("patternProperties"),
        ).forEach { (refusal, event) ->
            assertThrows<QuerySchemaConflictException> { reader.variants(listOf(plain, event), QueryField("events")) }
                .message.assert().describedAs(refusal).contains(refusal)
        }
    }

    @Test
    fun `below a name no path takes, a name is a name, a value no schema, and a list in a list is walked`() {
        val pan = mapOf("type" to "string", SensitiveSchemas.SENSITIVE to mapOf("level" to "confidential"))
        fun hidden(schema: Map<String, Any?>) = mapOf("type" to "object", "properties" to mapOf("a.b" to schema))
        // A property named as the mark is no mark, and a value below `default` or `examples` holds no schema.
        listOf(
            mapOf("type" to "object", "properties" to mapOf(SensitiveSchemas.SENSITIVE to mapOf("type" to "string"))),
            mapOf("type" to "string", "default" to pan, "examples" to listOf(pan)),
        ).forEach { schema -> read(emptyMap(), hidden(schema)).assert().describedAs("$schema").isNotNull() }
        // A mark in a list nested in a list is one: the value would be answered as stored.
        assertThrows<QuerySchemaConflictException> {
            read(emptyMap(), hidden(mapOf("type" to "object", "x-vendor" to listOf(listOf(pan)))))
        }.message.assert().contains("is not a valid QueryField")
    }

    @Test
    fun `below a recursive reference, a property named as the mark is no mark`() {
        val node = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "next" to mapOf("\$ref" to "#/\$defs/a.Node"),
                SensitiveSchemas.SENSITIVE to mapOf("type" to "string"),
            ),
        )
        read(mapOf("a.Node" to node), mapOf("\$ref" to "#/\$defs/a.Node")).assert().isNotNull()
    }

    @Test
    fun `a dependentRequired holds names and no schema, so a name there is no reference`() {
        val schema = mapOf(
            "type" to "object",
            "properties" to mapOf("a" to mapOf("type" to "string")),
            "dependentRequired" to mapOf("\$ref" to listOf("a")),
        )
        read(emptyMap(), schema).assert().isNotNull()
    }

    @Test
    fun `a key that holds values and no schema should be read as before, whatever it holds`() {
        val values = mapOf(
            "type" to "object",
            "default" to card,
            "examples" to listOf(card),
            "x-wow-note" to card,
        )
        read(emptyMap(), values).assert().isNotNull()
    }
}
