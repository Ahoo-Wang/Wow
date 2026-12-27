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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

class RsCardRefMap(val sku: String, val cards: Map<String, CardRef>)
class RsRefKeyed(val sku: String, val byIban: Map<AtomicReference<ExtraIban>, String>)
class RsNullableRefKeyed(val sku: String, val byIban: Map<AtomicReference<ExtraIban>?, String>)
data class RsBox<T>(val value: T)
class RsBoxedNullableRefKeyed(val sku: String, val boxed: RsBox<Map<Optional<String>, Int>?>)
class RsTaggedDeclaredState(val sku: String, val tagged: CardTagged<ExtraIban>)
class RsCardRefList(val sku: String, val cards: List<CardRef>)
class RsCardRefSet(val sku: String, val cards: Set<CardRef>)
class RsCardRefArray(val sku: String, val cards: Array<CardRef>)

/** A state whose computed property is a reference subclass. */
class RsComputedRef(val sku: String) {
    val bad: CardRef get() = CardRef(null)
}

/** A state whose reference subclass property is unwrapped. */
class RsUnwrappedCardRef(val sku: String, @get:JsonUnwrapped val card: CardRef)

/** A state whose reference property is unwrapped. */
class RsUnwrappedRef(val sku: String, @get:JsonUnwrapped val card: AtomicReference<ExtraCard>)

/** A state whose any-getter's map is keyed by a reference. */
class RefKeyedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<AtomicReference<ExtraIban>, String> = emptyMap()
}

/**
 * What a reference the build does not describe meets (#7771): a schema the module declares, of the class or of the
 * property, is asked first and stands; a reference as a map's key stops, as a value does; and every stop names the
 * class and the property an author changes, with the way out that fits it.
 */
class ReferenceStopsTest {
    private fun complete(type: Class<*>, declared: Map<String, String> = emptyMap()): Manifest =
        SchemaIntrospector(javaClass.classLoader, declared).complete(stateFragment(type))

    private fun stop(type: Class<*>): String =
        assertThrows<IllegalStateException> { complete(type) }.message.orEmpty()

    @Suppress("UNCHECKED_CAST")
    private fun propertyOf(manifest: Manifest, type: Class<*>, name: String): Map<String, Any?> =
        (defOf(manifest, type)["properties"] as Map<String, Any?>)[name] as Map<String, Any?>

    @Test
    fun `a schema declared for the reference's class stands, where the class would stop`() {
        val declared = mapOf(
            CardRef::class.java.name to """{"type":"object","properties":{"holder":{"type":"string"}}}"""
        )
        val manifest = complete(RsCardRef::class.java, declared)
        val prop = propertyOf(manifest, RsCardRef::class.java, "card")
        val nonNull = (prop["anyOf"] as? List<*>)?.map { it as Map<*, *> }?.single { it["type"] != "null" } ?: prop
        val card = (nonNull["\$ref"] as? String)?.let { manifest.defs.getValue(Manifest.schemaKey(it)) } ?: nonNull
        card.toString().assert().contains("holder={type=string}").doesNotContain("number")
    }

    @Test
    fun `a schema declared for the property stands, where its reference would stop`() {
        val declared = mapOf("${RsCardRef::class.java.name}#card" to """{"type":"string"}""")
        propertyOf(complete(RsCardRef::class.java, declared), RsCardRef::class.java, "card")["type"]
            .assert().isEqualTo("string")
    }

    @Test
    fun `a schema declared for a map property of references stands, where its values would stop`() {
        val declared = mapOf("${RsCardRefMap::class.java.name}#cards" to """{"type":"object"}""")
        propertyOf(complete(RsCardRefMap::class.java, declared), RsCardRefMap::class.java, "cards")["type"]
            .assert().isEqualTo("object")
    }

    @Test
    fun `a reference as a map's key stops, naming the property, a nullable one too`() {
        listOf(RsRefKeyed::class.java, RsNullableRefKeyed::class.java).forEach { type ->
            stop(type).assert().contains("${type.name}#byIban").contains("key the map by what it refers to")
        }
    }

    @Test
    fun `a reference map key inside a nullable type argument stops on states and route responses`() {
        stop(RsBoxedNullableRefKeyed::class.java).assert().contains("key the map by what it refers to")
        val responseFragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    routes = listOf(
                        ServiceRouteManifest(
                            name = "boxed",
                            route = RouteManifest("GET", "/boxed"),
                            response = Manifest.refSchema(RsBoxedNullableRefKeyed::class.java.name),
                        ),
                    ),
                ),
            ),
        )
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(responseFragment)
        }.message.orEmpty().assert().contains("key the map by what it refers to")
    }

    @Test
    fun `a reference subclass whose type parameter is not its referent does not unwrap that parameter for query keywords`() {
        val declared = mapOf(
            CardTagged::class.java.name to """{"type":"object","properties":{"holder":{"type":"string"}}}""",
        )
        val manifest = complete(RsTaggedDeclaredState::class.java, declared)
        val prop = propertyOf(manifest, RsTaggedDeclaredState::class.java, "tagged")
        prop["x-wow-sensitive"].assert().isNull()
    }

    @Test
    fun `a reference as an any-getter's key is refused`() {
        assertThrows<IllegalStateException> { complete(RefKeyedExtras::class.java) }.message.orEmpty().assert()
            .startsWith(
                "References among the entries of an any-getter, which the build does not read: " +
                    "${RefKeyedExtras::class.java.name}'s any-getter extras holds",
            )
    }

    @Test
    fun `a stop on an element of a list, a set or an array names the class and the property`() {
        listOf(RsCardRefList::class.java, RsCardRefSet::class.java, RsCardRefArray::class.java).forEach { type ->
            stop(type).assert().contains("Wow's JSON writes ${type.name}#cards, a ${CardRef::class.java.name},")
        }
    }

    @Test
    fun `a stop on a computed property names it by its property`() {
        stop(RsComputedRef::class.java).assert().contains("${RsComputedRef::class.java.name}#bad,")
    }

    @Test
    fun `a stop on an unwrapped reference subclass says to hold what it refers to`() {
        stop(RsUnwrappedCardRef::class.java).assert()
            .contains("${RsUnwrappedCardRef::class.java.name}#card")
            .contains("hold ${ExtraCard::class.java.name}, never null, instead")
    }

    @Test
    fun `a stop on an unwrapped reference names the class and the property and says to hold what it refers to`() {
        stop(RsUnwrappedRef::class.java).assert()
            .contains("${RsUnwrappedRef::class.java.name}#card")
            .contains("hold ${ExtraCard::class.java.name}, never null, instead")
            .doesNotContain("declare it as")
    }
}
