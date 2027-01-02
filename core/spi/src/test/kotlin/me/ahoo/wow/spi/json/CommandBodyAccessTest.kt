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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize

/**
 * The contract of [CommandBodyJson] (#7534) for which properties are written: every one the class reads, a write-only
 * one among them (#7574), and none it does not read: a computed getter, annotated or not, a lazy property, a read-only
 * or ignored one, and an attribute a writer appends. A property the class reads into a field, an any-setter's
 * entries, an unwrapped value's properties and a `@JsonValue` are written as they are read.
 */
class CommandBodyAccessTest {
    data class Computed(val a: Int, val b: Int) {
        val sum: Int get() = a + b
    }

    data class Annotated(val a: String) {
        @get:JsonProperty
        val upper: String get() = a.uppercase()
    }

    class Lazy(val a: String) {
        val upper: String by lazy { a.uppercase() }

        override fun equals(other: Any?): Boolean = other is Lazy && other.a == a

        override fun hashCode(): Int = a.hashCode()
    }

    data class WriteOnly(
        val a: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String = "none",
    )

    data class WriteOnlyRequired(
        val a: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String,
    )

    data class ReadOnlyGetter(val a: String) {
        @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        val upper: String get() = a.uppercase()
    }

    data class ReadOnly(
        val a: String,
        @param:JsonProperty(access = JsonProperty.Access.READ_ONLY) val stamp: String = "unset",
    )

    data class Ignored(val a: String, @get:JsonIgnore val stamp: String = "unset")

    data class Private(val a: String, private val secret: String = "none")

    @JsonIgnoreProperties(value = ["stamp"], allowGetters = true)
    data class IgnoredAllowingGetters(val a: String, val stamp: String = "unset")

    /** Conflicting WRITE_ONLY getter and READ_ONLY field: Wow's JSON neither reads nor writes it (#7852). */
    data class WriteOnlyGetterReadOnlyField(val a: String) {
        @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @field:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        var pin: String = "unset"
    }

    /** Conflicting WRITE_ONLY field and READ_ONLY setter: Wow's JSON neither reads nor writes it (#7852). */
    data class WriteOnlyFieldReadOnlySetter(val a: String) {
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @set:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        var pin: String = "unset"
    }

    /** Only `a` is included: Wow's JSON ignores `pin` for both reading and writing (#7852). */
    @JsonIncludeProperties("a")
    data class IncludedOnly(val a: String) {
        @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var pin: String = "unset"
    }

    /** A body whose `val` collection its sender fills after building it. */
    class Basket(val a: String) {
        val items: MutableList<String> = mutableListOf()

        override fun equals(other: Any?): Boolean = other is Basket && other.a == a && other.items == items

        override fun hashCode(): Int = a.hashCode()
    }

    data class Labelled(val a: String) {
        val label: String = "fixed"
    }

    class Extras(val a: String) {
        private val extras = linkedMapOf<String, Any?>()

        @JsonAnyGetter
        fun extras(): Map<String, Any?> = extras

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            extras[name] = value
        }

        override fun equals(other: Any?): Boolean = other is Extras && other.a == a && other.extras == extras

        override fun hashCode(): Int = a.hashCode()
    }

    data class Address(val street: String, val city: String) {
        val line: String get() = "$street, $city"
    }

    data class Shipping(val a: String, @get:JsonUnwrapped val address: Address)

    data class Code
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: String)

    data class Coded(val a: String, val code: Code)

    @JsonAppend(attrs = [JsonAppend.Attr(value = "appended")])
    data class Appended(val a: String)

    @JsonSerialize(using = CentsWriter::class)
    @JsonDeserialize(using = CentsReader::class)
    data class Money(val cents: Long) {
        val euros: Long get() = cents / 100
    }

    class CentsWriter : ValueSerializer<Money>() {
        override fun serialize(value: Money, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("${value.cents}c")
        }
    }

    class CentsReader : ValueDeserializer<Money>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Money =
            Money(p.string.removeSuffix("c").toLong())
    }

    data class Priced(val a: String, val price: Money)

    /** A body whose getter-only collection/map has no backing field of its own name (Jackson setterless getter). */
    class GetterOnlyContainers(
        private val backingList: MutableList<String> = mutableListOf(),
        private val backingMap: MutableMap<String, Int> = linkedMapOf(),
    ) {
        val items: MutableList<String> get() = backingList
        val counts: MutableMap<String, Int> get() = backingMap
    }

    /** A body whose getter-only list is computed (immutable). */
    data class ComputedList(val a: String) {
        val tags: List<String> get() = listOf(a)
    }

    @Test
    fun `getter-only containers are read only when USE_GETTERS_AS_SETTERS is enabled`() {
        val json = """{"items":["apple"],"counts":{"k":1}}"""
        // Jackson 3 disables USE_GETTERS_AS_SETTERS by default: neither WowJson, CommandBodyJson nor JsonNames reads them.
        val defaultDecoded = WowJson.mapper.readValue(json, GetterOnlyContainers::class.java)
        defaultDecoded.items.assert().isEmpty()
        defaultDecoded.counts.assert().isEmpty()
        CommandBodyJson.text(GetterOnlyContainers(mutableListOf("apple"), linkedMapOf("k" to 1)))
            .assert().isEqualTo("{}")
        CommandBodyJson.text(ComputedList("a")).assert().isEqualTo("""{"a":"a"}""")
        JsonNames(WowJson.mapper).of(GetterOnlyContainers::class.java).assert()
            .doesNotContain("items", "counts")
        JsonNames(WowJson.mapper).of(ComputedList::class.java).assert()
            .contains("a").doesNotContain("tags")

        // When a custom mapper enables USE_GETTERS_AS_SETTERS, Jackson reads getter-only collections/maps and JsonNames agrees.
        val getterSetterMapper = WowJson.builder().enable(MapperFeature.USE_GETTERS_AS_SETTERS).build()
        val enabledDecoded = getterSetterMapper.readValue(json, GetterOnlyContainers::class.java)
        enabledDecoded.items.assert().containsExactly("apple")
        enabledDecoded.counts.assert().isEqualTo(mapOf("k" to 1))
        JsonNames(getterSetterMapper).of(GetterOnlyContainers::class.java).assert()
            .contains("items", "counts")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a body is written with what its class reads and nothing else`(row: BodyRow) = assertCarries(row)

    @Test
    fun `conflicting access marks and JsonIncludeProperties omit unread properties`() {
        listOf(
            BodyRow(
                "a WRITE_ONLY getter over a READ_ONLY field given a value in code",
                WriteOnlyGetterReadOnlyField("a").also { it.pin = "1234" },
                """{"a":"a"}""",
                carried = true,
                why = "Its class neither reads nor writes pin: the body leaves it out.",
            ),
            BodyRow(
                "a WRITE_ONLY field with a READ_ONLY setter given a value in code",
                WriteOnlyFieldReadOnlySetter("a").also { it.pin = "1234" },
                """{"a":"a"}""",
                carried = true,
                why = "Its class neither reads nor writes pin: the body leaves it out.",
            ),
            BodyRow(
                "a WRITE_ONLY property excluded by @JsonIncludeProperties",
                IncludedOnly("a").also { it.pin = "1234" },
                """{"a":"a"}""",
                carried = true,
                why = "Its class only includes a: the body leaves pin out.",
            ),
        ).forEach(::assertCarries)
    }

    companion object {
        private val basket = Basket("a").also { it.items += "apple" }
        private val extras = Extras("a").also { it.put("gift", true) }

        @JvmStatic
        fun rows(): List<BodyRow> = listOf(
            BodyRow("a computed getter", Computed(1, 2), """{"a":1,"b":2}"""),
            BodyRow("a computed getter annotated as a property", Annotated("a"), """{"a":"a"}"""),
            BodyRow("a lazy property", Lazy("a"), """{"a":"a"}"""),
            BodyRow("a write-only property with a default", WriteOnly("a", "1234"), """{"a":"a","pin":"1234"}"""),
            BodyRow(
                "a write-only property without a default",
                WriteOnlyRequired("a", "1234"),
                """{"a":"a","pin":"1234"}""",
            ),
            BodyRow("a read-only computed getter", ReadOnlyGetter("a"), """{"a":"a"}"""),
            BodyRow(
                "a property in a field its class fills after building it",
                basket,
                """{"a":"a","items":["apple"]}""",
            ),
            BodyRow("a property in a field with its initial value", Labelled("a"), """{"a":"a","label":"fixed"}"""),
            BodyRow("an any-setter's entries", extras, """{"a":"a","gift":true}"""),
            BodyRow(
                "an unwrapped value with a computed getter",
                Shipping("a", Address("1 Main St", "Springfield")),
                """{"a":"a","street":"1 Main St","city":"Springfield"}""",
            ),
            BodyRow("a value written as its @JsonValue", Coded("a", Code("X-1")), """{"a":"a","code":"X-1"}"""),
            BodyRow("an attribute a writer appends", Appended("a"), """{"a":"a"}"""),
            BodyRow(
                "a value with a serializer of its own, written as it writes it",
                Priced("a", Money(250)),
                """{"a":"a","price":"250c"}""",
            ),
            BodyRow(
                "a read-only constructor property given a value in code",
                ReadOnly("a", "set in code"),
                """{"a":"a"}""",
                carried = false,
                why = "Its class does not read it, so no reader takes it from a body: it stays where it was set.",
            ),
            BodyRow(
                "an ignored constructor property given a value in code",
                Ignored("a", "set in code"),
                """{"a":"a"}""",
                carried = false,
                why = "Its class ignores it in JSON, both ways: it stays where it was set.",
            ),
            BodyRow(
                "a constructor property its class ignores when it reads, given a value in code",
                IgnoredAllowingGetters("a", "set in code"),
                """{"a":"a"}""",
                carried = false,
                why = "Its class writes it for other readers and does not read it: no body carries it to the class.",
            ),
            BodyRow(
                "a private constructor property given a value in code",
                Private("a", "1234"),
                """{"a":"a"}""",
                carried = false,
                why = "Its class reads it, but it has no getter to write it from: it stays where it was set.",
            ),
        )
    }
}
