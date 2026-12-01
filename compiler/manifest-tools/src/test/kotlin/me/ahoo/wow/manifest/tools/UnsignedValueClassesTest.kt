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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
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
    fun `a schema override should not let it through, nor a value that holds it`() {
        val override = mapOf(Units::class.java.name to """{"type":"integer"}""")
        refusal(fragment(command = OfUInt::class.java), override).assert()
            .contains(REFUSED, "${OfUInt::class.java.name}#count, a value class over UInt")
        refusal(fragment(command = Holder::class.java), override).assert()
            .contains("${OfUInt::class.java.name}#count, a value class over UInt")
    }

    @Test
    fun `the unsigned number itself, a value class over a signed one and an ignored property should pass`() {
        listOf(PlainUInt::class.java, OfCents::class.java, Ignored::class.java).forEach { type ->
            SchemaIntrospector(javaClass.classLoader).complete(fragment(command = type)).defs.assert()
                .describedAs(type.name).containsKey(type.name)
        }
    }
}
