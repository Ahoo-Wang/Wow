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
 * A `@Sensitive` value a declared schema holds where no walk reads (#7691): below a key a walk does not read in the
 * shape it holds, or behind a reference no walk follows. The build refuses each, by kind and wherever it sits (at the
 * payload's root, below a property, behind a `$ref`), naming the payload, the path and the key; a key that holds values
 * and no schema (`const`, `enum`, `default`, `examples`, `x-wow-*`) passes whatever it holds.
 */
class UnreadKeysTest {
    private val card = """{"type":"object","properties":{"number":{"type":"string",""" +
        """"x-wow-sensitive":{"level":"confidential"}}}}"""

    /** Each kind of key no walk reads, with a schema that holds a sensitive value below it. */
    private val kinds = mapOf(
        // One the specification knows.
        "patternProperties" to """{"type":"object","patternProperties":{"^.+$":$card}}""",
        "contentSchema" to """{"type":"string","contentMediaType":"application/json","contentSchema":$card}""",
        "if" to """{"type":"object","if":$card}""",
        "then" to """{"type":"object","if":{"required":["label"]},"then":$card}""",
        "dependentSchemas" to """{"type":"object","dependentSchemas":{"label":$card}}""",
        "unevaluatedProperties" to """{"type":"object","unevaluatedProperties":$card}""",
        "contains" to """{"type":"array","contains":$card}""",
        "propertyNames" to """{"type":"object","propertyNames":$card}""",
        "${'$'}defs" to """{"type":"object","${'$'}defs":{"inner":$card}}""",
        // One it does not.
        "x-vendor-cards" to """{"type":"object","x-vendor-cards":$card}""",
        // A walked key in another shape.
        "allOf" to """{"allOf":$card}""",
        "items" to """{"type":"array","items":[$card]}""",
    )

    private fun refusal(overrides: Map<String, String>, type: Class<*>): String = assertThrows<IllegalStateException> {
        SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(type))
    }.message.orEmpty()

    @Test
    fun `a sensitive value below a key no walk reads should fail the generation, at the root and below a property`() {
        kinds.forEach { (key, schema) ->
            refusal(mapOf("${UnreadWallet::class.java.name}#cards" to schema), UnreadWallet::class.java).assert()
                .describedAs(key).contains("shop.plan state: state.cards holds a @Sensitive value below $key")
            val root = """{"type":"object","properties":{"label":{"type":"string"}},""" + schema.drop(1)
            refusal(mapOf(UnreadWallet::class.java.name to root), UnreadWallet::class.java).assert()
                .describedAs("$key at the root").contains("shop.plan state: state holds a @Sensitive value below $key")
        }
    }

    @Test
    fun `a sensitive value below a key no walk reads should fail the generation behind a reference`() {
        kinds.forEach { (key, schema) ->
            refusal(mapOf(UnreadCards::class.java.name to schema), ReferringWallet::class.java).assert()
                .describedAs(key).contains("shop.plan state: state.cards holds a @Sensitive value below $key")
        }
    }

    @Test
    fun `a reference no walk follows should fail the generation wherever it sits`() {
        val references = mapOf(
            "\$dynamicRef" to """{"${'$'}dynamicRef":"#/${'$'}defs/${UnreadCards::class.java.name}"}""",
            "\$recursiveRef" to """{"${'$'}recursiveRef":"#"}""",
            "\$ref" to """{"${'$'}ref":"#card"}""",
        )
        references.forEach { (keyword, reference) ->
            // Below a property, and below a key no walk reads, holding nothing sensitive.
            listOf(
                """{"type":"object","additionalProperties":$reference}""",
                """{"type":"object","patternProperties":{"^.+$":$reference}}""",
            ).forEach { schema ->
                refusal(mapOf("${UnreadWallet::class.java.name}#cards" to schema), UnreadWallet::class.java).assert()
                    .describedAs("$keyword in $schema").contains("refer where no walk follows", keyword)
            }
        }
    }

    @Test
    fun `a property named as a keyword that holds values is a name, a sensitive value below it fails the generation`() {
        val pan = """{"type":"string","x-wow-sensitive":{"level":"confidential"}}"""
        listOf("default", "const", "enum", "examples", "x-wow-note").forEach { name ->
            val schema = """{"type":"object","if":{"properties":{"$name":$pan}}}"""
            refusal(mapOf("${UnreadWallet::class.java.name}#cards" to schema), UnreadWallet::class.java).assert()
                .describedAs(name).contains("shop.plan state: state.cards holds a @Sensitive value below if")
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
            """"x-wow-note":$card}"""
        SchemaIntrospector(javaClass.classLoader, mapOf("${UnreadWallet::class.java.name}#cards" to values))
            .complete(stateFragment(UnreadWallet::class.java)).defs.assert().isNotEmpty()
    }
}
