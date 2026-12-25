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
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A wallet whose schema, or whose cards' schema, the module declares (`schemaOverrides`), which may use any key. */
data class UnreadWallet(val cards: Map<String, String>, val label: String)

/** A wallet whose cards are a class of their own, whose schema the module declares: reached behind a `$ref`. */
data class ReferringWallet(val cards: UnreadCards, val label: String)

data class UnreadCards(val note: String)

/**
 * A `@Sensitive` value a declared schema holds where no walk reads (#7691, #10490): keywords outside the closed
 * dialect are refused when the declared schema is parsed (`IllegalArgumentException`), while in-dialect shapes that
 * no mask walk reads (`propertyNames`, or a keyword excluded by `type`) are refused by generation naming the payload,
 * path, and key; a key that holds values and no schema (`const`, `enum`, `default`, `examples`, `$comment`) passes.
 */
class UnreadKeysTest {
    private val card = """{"type":"object","properties":{"number":{"type":"string",""" +
        """"x-wow-sensitive":{"level":"confidential"}}}}"""

    /** Out-of-dialect keywords or shapes, refused immediately when the declared schema is validated (#10490). */
    private val outsideDialect = mapOf(
        "patternProperties" to """{"type":"object","patternProperties":{"^.+$":$card}}""",
        "contentSchema" to """{"type":"string","contentMediaType":"application/json","contentSchema":$card}""",
        "if" to """{"type":"object","if":$card}""",
        "then" to """{"type":"object","if":{"required":["label"]},"then":$card}""",
        "dependentSchemas" to """{"type":"object","dependentSchemas":{"label":$card}}""",
        "unevaluatedProperties" to """{"type":"object","unevaluatedProperties":$card}""",
        "contains" to """{"type":"array","contains":$card}""",
        "${'$'}defs" to """{"type":"object","${'$'}defs":{"inner":$card}}""",
        "x-vendor-cards" to """{"type":"object","x-vendor-cards":$card}""",
        "allOf" to """{"allOf":$card}""",
        "items" to """{"type":"array","items":[$card]}""",
    )

    private fun refusal(overrides: Map<String, String>, type: Class<*>): String = assertThrows<IllegalStateException> {
        SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(type))
    }.message.orEmpty()

    private fun dialectRefusal(overrides: Map<String, String>, type: Class<*>): String =
        assertThrows<IllegalArgumentException> {
            SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(type))
        }.message.orEmpty()

    @Test
    fun `a sensitive value below a key no walk reads should fail the generation, at the root and below a property`() {
        outsideDialect.forEach { (key, schema) ->
            dialectRefusal(mapOf("${UnreadWallet::class.java.name}#cards" to schema), UnreadWallet::class.java)
                .assert().describedAs(key).contains(key)
            val root = """{"type":"object","properties":{"label":{"type":"string"}},""" + schema.drop(1)
            dialectRefusal(mapOf(UnreadWallet::class.java.name to root), UnreadWallet::class.java)
                .assert().describedAs("$key at the root").contains(key)
        }
        val propertyNames = """{"type":"object","propertyNames":$card}"""
        refusal(mapOf("${UnreadWallet::class.java.name}#cards" to propertyNames), UnreadWallet::class.java).assert()
            .contains("shop.plan state: state.cards holds a @Sensitive value below propertyNames")
        val rootPropertyNames = """{"type":"object","properties":{"label":{"type":"string"}},""" +
            """"propertyNames":$card}"""
        refusal(mapOf(UnreadWallet::class.java.name to rootPropertyNames), UnreadWallet::class.java).assert()
            .contains("shop.plan state: state holds a @Sensitive value below propertyNames")
    }

    @Test
    fun `a sensitive value below a key no walk reads should fail the generation behind a reference`() {
        outsideDialect.forEach { (key, schema) ->
            dialectRefusal(mapOf(UnreadCards::class.java.name to schema), ReferringWallet::class.java)
                .assert().describedAs(key).contains(key)
        }
        val propertyNames = """{"type":"object","propertyNames":$card}"""
        refusal(mapOf(UnreadCards::class.java.name to propertyNames), ReferringWallet::class.java).assert()
            .contains("shop.plan state: state.cards holds a @Sensitive value below propertyNames")
    }

    @Test
    fun `a reference no walk follows should fail the generation wherever it sits`() {
        val references = mapOf(
            "\$dynamicRef" to """{"${'$'}dynamicRef":"#/${'$'}defs/${UnreadCards::class.java.name}"}""",
            "\$recursiveRef" to """{"${'$'}recursiveRef":"#"}""",
            "\$ref" to """{"${'$'}ref":"#card"}""",
        )
        references.forEach { (keyword, reference) ->
            listOf(
                """{"type":"object","additionalProperties":$reference}""",
                """{"type":"object","patternProperties":{"^.+$":$reference}}""",
            ).forEach { schema ->
                val expected = if ("patternProperties" in schema) "patternProperties" else keyword
                dialectRefusal(mapOf("${UnreadWallet::class.java.name}#cards" to schema), UnreadWallet::class.java)
                    .assert().describedAs("$keyword in $schema").contains(expected)
            }
        }
    }

    @Test
    fun `a property named as a keyword that holds values is a name, a sensitive value below it fails the generation`() {
        val pan = """{"type":"string","x-wow-sensitive":{"level":"confidential"}}"""
        listOf("default", "const", "enum", "examples", "description").forEach { name ->
            val schema = """{"type":"array","items":{"type":"string"},"properties":{"$name":$pan}}"""
            refusal(mapOf("${UnreadWallet::class.java.name}#cards" to schema), UnreadWallet::class.java).assert()
                .describedAs(name).contains("shop.plan state: state.cards holds a @Sensitive value below properties")
        }
    }

    @Test
    fun `a keyword of the kind the type does not name fails the generation, and a schema without type is either`() {
        val pan = """{"type":"string","x-wow-sensitive":{"level":"confidential"}}"""
        val typed = """{"type":"array","items":{"type":"string"},"properties":{"number":$pan}}"""
        refusal(mapOf("${UnreadWallet::class.java.name}#cards" to typed), UnreadWallet::class.java).assert()
            .contains("shop.plan state: state.cards holds a @Sensitive value below properties")
        // Without type, a schema that holds an array's keywords and an object's is read as both, each masked.
        val both = """{"items":{"type":"string"},"properties":{"number":$pan}}"""
        SchemaIntrospector(javaClass.classLoader, mapOf("${UnreadWallet::class.java.name}#cards" to both))
            .complete(stateFragment(UnreadWallet::class.java)).defs.assert().isNotEmpty()
    }

    @Test
    fun `a key that holds values and no schema should pass whatever it holds`() {
        val values = """{"type":"object","default":$card,"examples":[$card],"const":$card,"enum":[$card],""" +
            """"${'$'}comment":"x-wow-sensitive"}"""
        SchemaIntrospector(javaClass.classLoader, mapOf("${UnreadWallet::class.java.name}#cards" to values))
            .complete(stateFragment(UnreadWallet::class.java)).defs.assert().isNotEmpty()
    }
}
