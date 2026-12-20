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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.QueryKeywords
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.nio.charset.Charset
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/** A state that holds a card through an atomic reference. */
class CardReferenceState(val sku: String, val card: AtomicReference<ExtraCard>)

/** A state that holds a sensitive value type through an atomic reference. */
class IbanReferenceState(val sku: String, val iban: AtomicReference<ExtraIban>)

/** A state that holds a card through an atomic reference whose referent may be null. */
class NullableCardReferenceState(val sku: String, val card: AtomicReference<ExtraCard?>)

/** A state that holds atomic references of cards in a list and as a map's values. */
class CardReferencesState(
    val sku: String,
    val cards: List<AtomicReference<ExtraCard>>,
    val byName: Map<String, AtomicReference<ExtraCard>>,
)

/** A state that holds a platform class Wow's JSON writes as no object, through atomic references in a list. */
class CharsetReferenceState(val sku: String, val charsets: List<AtomicReference<Charset>>)

/** A state that holds `Optional`s of cards in a list and of strings as a map's values. */
class CardOptionalsState(
    val sku: String,
    val cards: List<Optional<ExtraCard>>,
    val byName: Map<String, Optional<String>>
)

/** A state that holds a card through an `Optional`, the reference type the generator flattened before. */
class CardOptionalState(val sku: String, val card: Optional<ExtraCard>)

/**
 * A reference type Jackson writes as its referent (an `AtomicReference`, an `Optional`, as Wow's JSON sees it,
 * `JavaType.isReferenceType`) is described as its referent (#7771): an empty reference is written as `null`, so the
 * property also takes null. Before, an `AtomicReference` was described as an object of no properties, while Wow's
 * JSON writes what it refers to: a masked read answered it empty, and an any-getter's entry raw.
 */
class ReferenceTypeSchemasTest {
    private fun complete(type: Class<*>, declared: Map<String, String> = emptyMap()): Manifest =
        SchemaIntrospector(javaClass.classLoader, declared).complete(stateFragment(type))

    /** The property [name] of [type]'s schema in [manifest]. */
    @Suppress("UNCHECKED_CAST")
    private fun propertyOf(manifest: Manifest, type: Class<*>, name: String): Map<String, Any?> =
        (defOf(manifest, type)["properties"] as Map<String, Any?>)[name] as Map<String, Any?>

    /** [schema] with its reference followed and its null alternative left out: what a value that is not null is. */
    @Suppress("UNCHECKED_CAST")
    private fun valueOf(manifest: Manifest, schema: Map<String, Any?>): Map<String, Any?> {
        (schema["\$ref"] as? String)?.let {
            return valueOf(manifest, manifest.defs[Manifest.schemaKey(it)] as Map<String, Any?>)
        }
        val alternatives = (schema["anyOf"] ?: schema["oneOf"]) as? List<Map<String, Any?>>
        val value = alternatives?.singleOrNull { it["type"] != "null" }
        return value?.let { valueOf(manifest, it) } ?: schema
    }

    /** Whether [schema] takes null: a `null` type, or a `null` alternative. */
    @Suppress("UNCHECKED_CAST")
    private fun takesNull(schema: Map<String, Any?>): Boolean {
        val type = schema["type"]
        val alternatives = (schema["anyOf"] ?: schema["oneOf"]) as? List<Map<String, Any?>>
        return type == "null" || (type as? List<*>)?.contains("null") == true ||
            alternatives?.any { it["type"] == "null" } == true
    }

    /** The card's schema [schema] describes: its properties, as Wow's JSON writes a card, `number` sensitive. */
    @Suppress("UNCHECKED_CAST")
    private fun assertCard(manifest: Manifest, schema: Map<String, Any?>) {
        val card = valueOf(manifest, schema)
        val properties = card["properties"] as Map<String, Map<String, Any?>>
        val written = StateJson.mapper.valueToTree<ObjectNode>(ExtraCard("h", "N-1")).propertyNames().toSet()
        properties.keys.assert().isEqualTo(written)
        properties.getValue("number").keys.assert().contains(QueryKeywords.SENSITIVE_KEYWORD)
    }

    @Test
    fun `an atomic reference of a class is described as the class, as Wow's JSON writes it, and takes null`() {
        val written = StateJson.mapper.writeValueAsString(
            CardReferenceState("s", AtomicReference(ExtraCard("h", "N-1")))
        )
        written.assert().isEqualTo("""{"sku":"s","card":{"holder":"h","number":"N-1"}}""")
        StateJson.mapper.writeValueAsString(CardReferenceState("s", AtomicReference(null)))
            .assert().isEqualTo("""{"sku":"s","card":null}""")
        val manifest = complete(CardReferenceState::class.java)
        val card = propertyOf(manifest, CardReferenceState::class.java, "card")
        assertCard(manifest, card)
        takesNull(card).assert().isTrue()
    }

    @Test
    fun `an atomic reference of a sensitive value type is a sensitive string where the value type is declared`() {
        val declared = mapOf(ExtraIban::class.java.name to """{"type":"string"}""")
        val manifest = complete(IbanReferenceState::class.java, declared)
        val iban = propertyOf(manifest, IbanReferenceState::class.java, "iban")
        iban.keys.assert().contains(QueryKeywords.SENSITIVE_KEYWORD)
        valueOf(manifest, iban)["type"].assert().isEqualTo(listOf("string", "null"))
        takesNull(iban).assert().isTrue()
    }

    @Test
    fun `an atomic reference of a value class with no declared schema stops as the value class does`() {
        assertThrows<IllegalStateException> { complete(IbanReferenceState::class.java) }.message.orEmpty()
            .assert().contains("Jackson does not write ${ExtraIban::class.java.name} as an object")
    }

    @Test
    fun `a nullable referent is described as the class, the reference taking null`() {
        val manifest = complete(NullableCardReferenceState::class.java)
        val card = propertyOf(manifest, NullableCardReferenceState::class.java, "card")
        assertCard(manifest, card)
        takesNull(card).assert().isTrue()
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `an atomic reference in a list and as a map's value is described as its referent, taking null`() {
        val manifest = complete(CardReferencesState::class.java)
        val items = propertyOf(manifest, CardReferencesState::class.java, "cards")["items"] as Map<String, Any?>
        assertCard(manifest, items)
        takesNull(items).assert().isTrue()
        val values = propertyOf(manifest, CardReferencesState::class.java, "byName")["additionalProperties"]
            as Map<String, Any?>
        assertCard(manifest, values)
        takesNull(values).assert().isTrue()
    }

    @Test
    fun `references in a list to a platform class Wow's JSON writes as no object stop as the class does`() {
        assertThrows<IllegalStateException> { complete(CharsetReferenceState::class.java) }.message.orEmpty()
            .assert().contains("Wow's JSON does not write java.nio.charset.Charset")
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `an Optional in a list and as a map's value is described as its referent, no definition of its own`() {
        val manifest = complete(CardOptionalsState::class.java)
        val items = propertyOf(manifest, CardOptionalsState::class.java, "cards")["items"] as Map<String, Any?>
        assertCard(manifest, items)
        takesNull(items).assert().isTrue()
        val values = propertyOf(manifest, CardOptionalsState::class.java, "byName")["additionalProperties"]
            as Map<String, Any?>
        values["type"].assert().isEqualTo(listOf("string", "null"))
        manifest.defs.keys.filter { it.startsWith(Optional::class.java.name) }.assert().isEmpty()
    }

    @Test
    fun `an Optional is described as its referent, taking null, as before`() {
        val manifest = complete(CardOptionalState::class.java)
        val card = propertyOf(manifest, CardOptionalState::class.java, "card")
        assertCard(manifest, card)
        takesNull(card).assert().isTrue()
    }
}
