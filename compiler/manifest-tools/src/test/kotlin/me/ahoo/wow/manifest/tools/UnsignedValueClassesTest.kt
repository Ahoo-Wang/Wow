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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * A value class over an unsigned Kotlin number (#7724): its property's JVM type is the signed carrier, so Wow's JSON
 * writes `UInt.MAX_VALUE` as `-1`, and its nullable form does not read back. The Manifest's generation refuses such a
 * property, nullable or not, wherever a command, an event or a state reaches its class, before any schema override is
 * consulted, naming the class, the property and the width.
 */
class UnsignedValueClassesTest {
    @JvmInline
    value class Units(val value: UInt)

    @JvmInline
    value class Totals(val value: ULong)

    @JvmInline
    value class Shorts(val value: UShort)

    @JvmInline
    value class Bytes(val value: UByte)

    @JvmInline
    value class Cents(val value: Long)

    data class Account(val balance: Int)

    data class OfUInt(val count: Units)

    data class OfNullableUInt(val count: Units? = null)

    data class OfULong(val count: Totals)

    data class OfNullableULong(val count: Totals? = null)

    data class OfUShort(val count: Shorts)

    data class OfNullableUShort(val count: Shorts? = null)

    data class OfUByte(val count: Bytes)

    data class OfNullableUByte(val count: Bytes? = null)

    /** A value that holds one, which the payload reaches. */
    data class Holder(val of: OfUInt)

    /** A generic holder, whose argument the property names. */
    data class Page<T>(val item: T)

    data class InList(val items: List<Units>)

    data class InMap(val items: Map<String, Units>)

    class InArray(val items: Array<Units>)

    data class InPage(val page: Page<Units>)

    data class InNestedList(val items: List<List<Units>>)

    data class InNestedMap(val items: Map<String, List<Totals>>)

    /** A map's key. */
    data class InMapKey(val items: Map<Units, String>)

    /** An abstract class whose property is its type parameter: Kotlin declares `T`, Jackson resolves the argument. */
    abstract class PagedBase<T>(val item: T)

    class PagedUnits(item: Units) : PagedBase<Units>(item)

    /** An interface's property of its type parameter, implemented by a generic base. */
    interface Holding<T> {
        val item: T
    }

    open class HoldingBase<T>(override val item: T) : Holding<T>

    class HeldUnits(item: Units) : HoldingBase<Units>(item)

    /** The argument bound by the supertype, itself holding the value class. */
    class PagedList(item: List<Units>) : PagedBase<List<Units>>(item)

    /** Read and not written: its read is as wrong as its writing. */
    data class WriteOnly(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val count: Units)

    /** Written and not read: the mark on its getter. */
    data class ReadOnly(@get:JsonProperty(access = JsonProperty.Access.READ_ONLY) val count: Units = Units(0u))

    /** The unsigned number itself, which Wow's JSON writes and reads as unsigned. */
    data class PlainUInt(val count: UInt)

    /** A value class over a signed number. */
    data class OfCents(val count: Cents)

    /** Ignored, with the default its class gives: neither written nor read. */
    data class Ignored(val note: String, @JsonIgnore val count: Units = Units(0u))

    private fun reserve(type: Class<*>) = CommandManifest("Reserve", schema = schemaRef(type.name))

    private fun reserved(type: Class<*>) = EventManifest("Reserved", schema = schemaRef(type.name))

    private fun fragment(command: Class<*>? = null, event: Class<*>? = null, state: Class<*> = Account::class.java) =
        Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "stock",
                            state = StateManifest(schemaRef(state.name)),
                            commands = listOfNotNull(command).map(::reserve),
                            events = listOfNotNull(event).map(::reserved),
                        ),
                    ),
                ),
            ),
        )

    private fun refusal(fragment: Manifest, overrides: Map<String, String> = emptyMap()): String =
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, overrides).complete(fragment)
        }.message.orEmpty()

    companion object {
        private const val REFUSED = "Properties whose type is a value class over an unsigned number"

        @JvmStatic
        fun widths(): List<Arguments> = listOf(
            Arguments.of(OfUInt::class.java, "UInt"),
            Arguments.of(OfNullableUInt::class.java, "UInt"),
            Arguments.of(OfULong::class.java, "ULong"),
            Arguments.of(OfNullableULong::class.java, "ULong"),
            Arguments.of(OfUShort::class.java, "UShort"),
            Arguments.of(OfNullableUShort::class.java, "UShort"),
            Arguments.of(OfUByte::class.java, "UByte"),
            Arguments.of(OfNullableUByte::class.java, "UByte"),
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("widths")
    fun `a value class over an unsigned number should fail the generation in a command, an event and a state`(
        type: Class<*>,
        width: String,
    ) {
        val line = "${type.name}#count, a value class over $width"
        listOf(fragment(command = type), fragment(event = type), fragment(state = type)).forEach { fragment ->
            refusal(fragment).assert().describedAs(type.name).contains(
                REFUSED,
                line,
                "Hold the unsigned number itself, or a value class over a Long or a String",
            )
        }
    }

    @Test
    fun `an element or a type argument should fail the generation, through nested ones`() {
        val units = Units::class.qualifiedName
        listOf(
            Triple(InList::class.java, "items", "kotlin.collections.List<$units>"),
            Triple(InMap::class.java, "items", "kotlin.collections.Map<kotlin.String, $units>"),
            Triple(InArray::class.java, "items", "kotlin.Array<$units>"),
            Triple(InPage::class.java, "page", "${Page::class.qualifiedName}<$units>"),
            Triple(InNestedList::class.java, "items", "kotlin.collections.List<kotlin.collections.List<$units>>"),
        ).forEach { (type, property, declared) ->
            refusal(fragment(command = type)).assert().describedAs(type.name)
                .contains(REFUSED, "${type.name}#$property, a value class over UInt in its type $declared")
        }
        refusal(fragment(event = InNestedMap::class.java)).assert().contains(
            "${InNestedMap::class.java.name}#items, a value class over ULong in its type",
        )
    }

    @Test
    fun `a map's key, and a type argument a supertype binds, should fail the generation too`() {
        refusal(fragment(command = InMapKey::class.java)).assert()
            .contains(REFUSED, "${InMapKey::class.java.name}#items, a value class over UInt in its type")
        // Kotlin reflection gives a subclass's inherited property its bound type; a Java subclass has no Kotlin
        // metadata, and Jackson resolves it.
        listOf(
            PagedUnits::class.java,
            HeldUnits::class.java,
            PagedList::class.java,
            JavaPagedUnits::class.java
        ).forEach { type ->
            refusal(fragment(command = type)).assert().describedAs(type.name)
                .contains(REFUSED, "${type.name}#item, a value class over UInt")
        }
    }

    @Test
    fun `a property only read or only written should fail the generation too`() {
        listOf(WriteOnly::class.java, ReadOnly::class.java).forEach { type ->
            refusal(fragment(command = type)).assert().describedAs(type.name)
                .contains(REFUSED, "${type.name}#count, a value class over UInt")
        }
    }

    @Test
    fun `a schema override should not let it through, nor a value that holds it`() {
        val override = mapOf(Units::class.java.name to """{"type":"integer","format":"int32"}""")
        refusal(fragment(command = OfUInt::class.java), override).assert()
            .contains(REFUSED, "${OfUInt::class.java.name}#count, a value class over UInt")
        refusal(fragment(command = Holder::class.java), override).assert()
            .contains("${OfUInt::class.java.name}#count, a value class over UInt")
    }

    @Test
    fun `the unsigned number itself, a value class over a signed one and an ignored property should pass`() {
        listOf(PlainUInt::class.java, OfCents::class.java, Ignored::class.java).forEach { type ->
            val completed = SchemaIntrospector(javaClass.classLoader).complete(fragment(command = type))
            SchemaIntrospectorFixtures.defOf(completed, type).assert().describedAs(type.name).isNotEmpty()
        }
    }
}
