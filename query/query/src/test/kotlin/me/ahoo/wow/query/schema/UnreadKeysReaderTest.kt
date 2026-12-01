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
            val referred = mapOf("type" to "object", "properties" to mapOf("cards" to mapOf("\$ref" to "#/\$defs/a.Cards")))
            assertThrows<QuerySchemaConflictException> { read(mapOf("a.Cards" to schema), referred) }.message.assert()
                .describedAs("$key behind a ref").contains("$below [state.cards]")
        }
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
