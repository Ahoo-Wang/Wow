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
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_WRITE
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode

/** A command holding a class with a write-only PIN as a property. */
class PinProperty(val sku: String, val inner: FieldPin)

/** A state holding a class whose PIN's mark Wow's JSON does not take, as a property. */
class MixedPinProperty(val sku: String, val inner: ReadWriteGetterPin)

/** A command holding a class with a write-only PIN as a list's elements. */
class PinElements(val sku: String, val items: List<FieldPin>)

/** A state holding a class whose PIN's mark Wow's JSON does not take, as a list's elements. */
class MixedPinElements(val sku: String, val items: List<ReadWriteGetterPin>)

/** A write-only PIN, the member a state unwraps. */
class UnwrappedPinBody {
    @field:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** A PIN whose mark Wow's JSON does not take, the member a state unwraps. */
class UnwrappedMixedBody {
    @get:JsonProperty(access = READ_WRITE)
    @field:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** A command unwrapping a member with a write-only PIN. */
class PinUnwrapped(val sku: String) {
    @field:JsonUnwrapped
    var body: UnwrappedPinBody = UnwrappedPinBody()
}

/** A state unwrapping a member whose PIN's mark Wow's JSON does not take. */
class MixedPinUnwrapped(val sku: String) {
    @field:JsonUnwrapped
    var body: UnwrappedMixedBody = UnwrappedMixedBody()
}

/** A payment method, polymorphic by its kind. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface PinMethod

/** A payment method with a write-only PIN. */
@JsonTypeName("card")
class CardPin(val sku: String) : PinMethod {
    @field:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** A payment method, polymorphic by its kind, whose subtype's PIN carries a mark Wow's JSON does not take. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface MixedPinMethod

/** A payment method whose PIN's mark Wow's JSON does not take. */
@JsonTypeName("card")
class MixedCardPin(val sku: String) : MixedPinMethod {
    @get:JsonProperty(access = READ_WRITE)
    @field:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** A state whose any-getter's values are a class whose PIN's mark Wow's JSON does not take. */
class UntakenPinExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ReadWriteGetterPin> = mapOf("a" to ReadWriteGetterPin("v").apply { pin = "p" })
}

/** A command paying by a method with a write-only PIN. */
class PayPin(val sku: String, val method: PinMethod)

/** A command paying by a method whose PIN's mark Wow's JSON does not take. */
class PayMixedPin(val sku: String, val method: MixedPinMethod)

/**
 * The PIN of [WriteOnlySitesTest] reached otherwise than as a payload's own property (#7835): a property's type and a
 * list's element, a member the payload unwraps, a polymorphic subtype a command holds, and an any-getter's value. A
 * write-only PIN is held by a command, whose body carries it, a mark Wow's JSON does not take by a state (#9143). A write-only PIN is
 * `writeOnly` where its class is described, and one whose mark Wow's JSON does not take stops the generation, naming
 * the class that holds it. What Wow's JSON does is run: a body read in, the object written back.
 */
class WriteOnlyPlacesTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("places")
    fun `a PIN held below a payload is write-only, or refused, as where it stands at the top`(place: Place) {
        val instance = WowJson.mapper.readValue(place.body, place.holder)
        val owner = place.owner(instance)
        val pin = owner.javaClass.getDeclaredField("pin").apply { isAccessible = true }
        pin.get(owner).assert().describedAs("$place: read").isEqualTo("p")
        val written = place.written(WowJson.mapper.valueToTree(instance)).has("pin")
        written.assert().describedAs("$place: written").isEqualTo(place.refused)
        if (place.refused) {
            val pin = place.described.name + ".pin"
            assertThrownBy<IllegalStateException> { complete(place) }
                .hasMessageContaining("Write-only marks Wow's JSON does not take:")
                .hasMessageContaining("$pin, marked WRITE_ONLY on the field $pin")
        } else {
            val ownerName = if (place.holder == PinUnwrapped::class.java) place.holder.name else place.described.name
            val described = find(complete(place).defs, ownerName)
            described.assert().describedAs("$place: described").isNotNull()
            ((described!!["properties"] as Map<*, *>)["pin"] as Map<*, *>)["writeOnly"].assert().isEqualTo(true)
        }
    }

    @Test
    fun `an any-getter's value whose mark Wow's JSON does not take stops the generation`() {
        // Wow's JSON writes the value's PIN under the any-getter's key, and its class is described for the build.
        WowJson.mapper.valueToTree<JsonNode>(UntakenPinExtras("s"))["a"]["pin"].asString().assert().isEqualTo("p")
        val pin = ReadWriteGetterPin::class.java.name + ".pin"
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(UntakenPinExtras::class.java))
        }.hasMessageContaining("Write-only marks Wow's JSON does not take:")
            .hasMessageContaining("$pin, marked WRITE_ONLY on the field $pin")
    }

    /**
     * A place: the payload class [holder] as a state or a command, a [body] of it holding the PIN, the object holding
     * the PIN ([owner]) and the node it is written into ([written]), the class whose schema describes the PIN
     * ([described]), and whether the generation refuses its mark.
     */
    class Place(
        private val name: String,
        val holder: Class<*>,
        val command: Boolean,
        val body: String,
        val owner: (Any) -> Any,
        val written: (JsonNode) -> JsonNode,
        val described: Class<*>,
        val refused: Boolean,
    ) {
        override fun toString(): String = name
    }

    private fun complete(place: Place): Manifest {
        val fragment = if (!place.command) {
            stateFragment(place.holder)
        } else {
            val aggregate = AggregateManifest(
                "plan",
                state = StateManifest(schemaRef(ExtraPlain::class.java.name)),
                commands = listOf(CommandManifest("Pay", schema = schemaRef(place.holder.name))),
            )
            Manifest(contexts = listOf(ContextManifest("shop", aggregates = listOf(aggregate))))
        }
        return SchemaIntrospector(javaClass.classLoader).complete(fragment)
    }

    /**
     * The object schema anywhere below [node] that names the class [name] (`x-wow-class`) and describes the PIN; null
     * for none. An unwrapped member's properties are a part (`allOf`) naming its class, and a polymorphic subtype is
     * named by the alternative that wraps its object too.
     */
    private fun find(node: Any?, name: String): Map<*, *>? = when (node) {
        is Map<*, *> -> node.takeIf { it["x-wow-class"] == name && (it["properties"] as? Map<*, *>)?.get(PIN) != null }
            ?: node.values.firstNotNullOfOrNull { find(it, name) }
        is List<*> -> node.firstNotNullOfOrNull { find(it, name) }
        else -> null
    }

    companion object {
        private const val PIN = "pin"
        private const val INNER = """{"sku":"i","pin":"p"}"""

        @JvmStatic
        fun places(): List<Place> = listOf(false, true).flatMap { mixed ->
            val marked = if (mixed) "a mark Wow's JSON does not take" else "write-only"
            listOf(
                Place(
                    "a property's type, $marked",
                    if (mixed) MixedPinProperty::class.java else PinProperty::class.java,
                    command = !mixed,
                    body = """{"sku":"s","inner":$INNER}""",
                    owner = { (it as? PinProperty)?.inner ?: (it as MixedPinProperty).inner },
                    written = { it["inner"] },
                    described = if (mixed) ReadWriteGetterPin::class.java else FieldPin::class.java,
                    refused = mixed,
                ),
                Place(
                    "a list's element, $marked",
                    if (mixed) MixedPinElements::class.java else PinElements::class.java,
                    command = !mixed,
                    body = """{"sku":"s","items":[$INNER]}""",
                    owner = { (it as? PinElements)?.items?.single() ?: (it as MixedPinElements).items.single() },
                    written = { it["items"][0] },
                    described = if (mixed) ReadWriteGetterPin::class.java else FieldPin::class.java,
                    refused = mixed,
                ),
                Place(
                    "a member it unwraps, $marked",
                    if (mixed) MixedPinUnwrapped::class.java else PinUnwrapped::class.java,
                    command = !mixed,
                    body = """{"sku":"s","pin":"p"}""",
                    owner = { (it as? PinUnwrapped)?.body ?: (it as MixedPinUnwrapped).body },
                    written = { it },
                    described = if (mixed) UnwrappedMixedBody::class.java else UnwrappedPinBody::class.java,
                    refused = mixed,
                ),
                Place(
                    "a command's polymorphic subtype, $marked",
                    if (mixed) PayMixedPin::class.java else PayPin::class.java,
                    command = true,
                    body = """{"sku":"s","method":{"kind":"card","sku":"c","pin":"p"}}""",
                    owner = { (it as? PayPin)?.method ?: (it as PayMixedPin).method },
                    written = { it["method"] },
                    described = if (mixed) MixedCardPin::class.java else CardPin::class.java,
                    refused = mixed,
                ),
            )
        }
    }
}
