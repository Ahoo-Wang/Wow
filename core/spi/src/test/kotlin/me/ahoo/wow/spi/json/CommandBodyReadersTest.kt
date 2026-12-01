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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonMerge
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import com.fasterxml.jackson.annotation.OptBoolean
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.databind.jsontype.TypeSerializer

/**
 * The contract of [CommandBodyJson] (#7534) for a property its class reads as something other than a field, and for a
 * class read otherwise than property by property: a type id, of the class or of a property, held by a getter its class
 * computes or marks read-only, an external type id its holder computes, a getter its class merges into, and an identity
 * property are written, since the reader reads each (an identity a getter computes, which Jackson reads into nothing, is
 * written as Wow's JSON writes it); a class read by a builder, a delegating creator or a deserializer
 * of its own is written whole, since the writer cannot tell what it reads. A Kotlin `private val` marked write-only is
 * written from its field.
 */
class CommandBodyReadersTest {
    /** A sealed type whose type id is a getter each subtype computes, marked read-only. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Pin::class))
    sealed interface Badge {
        @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        val kind: String
    }

    @JsonTypeName("pin")
    data class Pin(val size: Int) : Badge {
        override val kind: String get() = "pin"
    }

    data class Award(val a: String, val badge: Badge)

    /** A sealed type whose type id is a read-only getter named apart from its property, `sort`. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "sort")
    @JsonSubTypes(JsonSubTypes.Type(Star::class))
    sealed interface Medal {
        @get:JsonProperty("sort", access = JsonProperty.Access.READ_ONLY)
        val sortName: String
    }

    @JsonTypeName("star")
    data class Star(val points: Int) : Medal {
        override val sortName: String get() = "star"
    }

    data class Honor(val a: String, val medal: Medal)

    /** A sealed type whose type id is a stored field of each subtype, marked read-only. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Ribbon::class))
    sealed interface Prize

    @JsonTypeName("ribbon")
    data class Ribbon(val color: String) : Prize {
        @field:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        val kind: String = "ribbon"
    }

    data class Win(val a: String, val prize: Prize)

    /** A type whose type id its property declares, a getter each subtype computes. */
    @JsonSubTypes(JsonSubTypes.Type(Leaf::class, name = "leaf"))
    interface Part {
        val kind: String
    }

    data class Leaf(val width: Int) : Part {
        override val kind: String get() = "leaf"
    }

    data class Assemble(
        val a: String,
        @param:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
        val part: Part,
    )

    /** A type whose type id its property declares, a getter each subtype marks read-only. */
    @JsonSubTypes(JsonSubTypes.Type(Sheet::class, name = "sheet"), JsonSubTypes.Type(Plate::class, name = "plate"))
    interface Panel

    data class Sheet(val height: Int) : Panel {
        @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        val kind: String get() = "sheet"
    }

    /** A panel with a write-only code, which its holder's whole writing carries too. */
    data class Plate(
        val height: Int,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val code: String,
    ) : Panel {
        @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        val kind: String get() = "plate"
    }

    data class Clad(
        val a: String,
        @param:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
        val panel: Panel,
    )

    /** Writes a part as its class writes it whole, the type id among its properties. */
    class PartWriter : ValueSerializer<Part>() {
        override fun serialize(value: Part, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeStringProperty("kind", value.kind)
            gen.writeNumberProperty("width", (value as Leaf).width)
            gen.writeEndObject()
        }

        override fun serializeWithType(
            value: Part,
            gen: JsonGenerator,
            ctxt: SerializationContext,
            typeSer: TypeSerializer,
        ) = serialize(value, gen, ctxt)
    }

    /** A property whose type id is an existing property of its value, which a serializer of its own writes. */
    data class Mount(
        val a: String,
        @param:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
        @param:JsonSerialize(using = PartWriter::class)
        val part: Part,
    )

    /** A type whose type id its holder writes beside it, by a getter the holder computes. */
    @JsonSubTypes(JsonSubTypes.Type(Coin::class, name = "coin"))
    interface Token

    data class Coin(val cents: Int) : Token

    data class Tip(
        val a: String,
        @param:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "kind")
        val token: Token,
    ) {
        val kind: String get() = "coin"
    }

    /** A class its builder reads: its getter has no field, setter or creator parameter of its name. */
    @JsonDeserialize(builder = Built.Builder::class)
    class Built private constructor(private val n: String) {
        val name: String get() = n

        override fun equals(other: Any?): Boolean = other is Built && other.n == n

        override fun hashCode(): Int = n.hashCode()

        @JsonPOJOBuilder(withPrefix = "with")
        class Builder {
            private var name: String = ""

            fun withName(name: String): Builder = apply { this.name = name }

            fun build(): Built = Built(name)
        }
    }

    data class Build(val a: String, val built: Built)

    /** A class its delegating creator reads, the whole object as a map. */
    class Tagged
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(
        private val entries: Map<String, String>
    ) {
        val name: String get() = entries.getValue("name")

        override fun equals(other: Any?): Boolean = other is Tagged && other.entries == entries

        override fun hashCode(): Int = entries.hashCode()
    }

    data class Tag(val a: String, val tagged: Tagged)

    /** A class a deserializer of its own reads. */
    @JsonDeserialize(using = BoxReader::class)
    class Box(private val v: Int) {
        val value: Int get() = v

        override fun equals(other: Any?): Boolean = other is Box && other.v == v

        override fun hashCode(): Int = v
    }

    class BoxReader : ValueDeserializer<Box>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Box =
            Box(ctxt.readTree(p).get("value").asInt())
    }

    data class Ship(val a: String, val box: Box)

    /** A polymorphic type, its type id a property its class's annotation names. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
    @JsonSubTypes(JsonSubTypes.Type(Coupon::class, name = "coupon"))
    interface Voucher

    data class Coupon(val code: String) : Voucher

    /** Reads a voucher by its code alone. */
    class VoucherReader : ValueDeserializer<Voucher>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Voucher =
            Coupon(ctxt.readTree(p).get("code").asString())
    }

    /** A polymorphic value its property's own deserializer reads: written whole, its type id with it. */
    data class Redeem(val a: String, @param:JsonDeserialize(using = VoucherReader::class) val voucher: Voucher)

    /** A class that merges what it reads into the list its getter gives. */
    class Basket(private val backing: MutableList<String> = mutableListOf()) {
        @get:JsonMerge
        val items: MutableList<String> get() = backing

        override fun equals(other: Any?): Boolean = other is Basket && other.backing == backing

        override fun hashCode(): Int = backing.hashCode()
    }

    data class Fill(val a: String, val basket: Basket)

    data class Slot(var label: String = "")

    /** A class that does not merge into the value its getter gives (`@JsonMerge(FALSE)`): it reads it into nothing. */
    class Tray(private val inner: Slot = Slot()) {
        @get:JsonMerge(OptBoolean.FALSE)
        val slot: Slot get() = inner

        override fun equals(other: Any?): Boolean = other is Tray && other.inner == inner

        override fun hashCode(): Int = inner.hashCode()
    }

    data class Stack(val a: String, val tray: Tray)

    /** A type read as the one class it names (`@JsonDeserialize(as)`), which has a computed getter. */
    @JsonDeserialize(`as` = Plain::class)
    interface Plot

    data class Plain(val width: Int) : Plot {
        val area: Int get() = width * width
    }

    data class Field(val a: String, val plot: Plot)

    /** A class whose identity a sequence generates, beside its properties. */
    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class, property = "@id")
    data class Card(val name: String) {
        val label: String get() = "card $name"
    }

    data class Deal(val a: String, val card: Card)

    /** A class whose identity is a property it computes. */
    @JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator::class, property = "id")
    data class Node(val name: String) {
        val id: String get() = "n-$name"
    }

    data class Link(val a: String, val node: Node)

    /** A write-only `private val`: read into its field, written from it. */
    data class Locked(
        val a: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) private val pin: String
    )

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a body is written as its class reads it and reads back equal`(row: BodyRow) = assertCarries(row)

    @Test
    fun `a value whose identity is a property it computes is written with it, which no reader of Jackson's reads`() {
        val body = Link("a", Node("x"))

        CommandBodyJson.text(body).assert().isEqualTo("""{"a":"a","node":{"id":"n-x","name":"x"}}""")
        // Jackson reads an identity into a property it sets, never a getter's: as at the base, no node reads such a body,
        // and a command decided where it was built, never read, is admitted as Wow's JSON wrote it then.
        assertThrows<InvalidDefinitionException> {
            WowJson.mapper.readValue(WowJson.mapper.writeValueAsString(body), Link::class.java)
        }
    }

    companion object {
        @JvmStatic
        fun rows(): List<BodyRow> = typeIds() + readers()

        /** A type id or an external one, each a property its reader reads as the type. */
        private fun typeIds(): List<BodyRow> = listOf(
            BodyRow(
                "a polymorphic value whose type id is a read-only getter it reads as its type",
                Award("a", Pin(1)),
                """{"a":"a","badge":{"kind":"pin","size":1}}""",
            ),
            BodyRow(
                "a polymorphic value whose type id is a read-only getter named apart from its property",
                Honor("a", Star(3)),
                """{"a":"a","medal":{"sort":"star","points":3}}""",
            ),
            BodyRow(
                "a polymorphic value whose type id is a read-only field",
                Win("a", Ribbon("red")),
                """{"a":"a","prize":{"kind":"ribbon","color":"red"}}""",
            ),
            BodyRow(
                "a polymorphic value whose type id its property declares, written by a serializer of its own",
                Mount("a", Leaf(4)),
                """{"a":"a","part":{"kind":"leaf","width":4}}""",
            ),
            BodyRow(
                "a polymorphic value whose type id its property declares, a computed getter of its subtype",
                Assemble("a", Leaf(2)),
                """{"a":"a","part":{"kind":"leaf","width":2}}""",
            ),
            BodyRow(
                "a polymorphic value whose type id its holder declares, a read-only getter of each subtype",
                Clad("a", Sheet(3)),
                """{"a":"a","panel":{"height":3,"kind":"sheet"}}""",
            ),
            BodyRow(
                "a polymorphic value whose type id its holder declares, holding a write-only value",
                Clad("a", Plate(3, "c-1")),
                """{"a":"a","panel":{"height":3,"code":"c-1","kind":"plate"}}""",
            ),
            BodyRow(
                "a polymorphic value its property's own deserializer reads, written whole with its type id",
                Redeem("a", Coupon("c-2")),
                """{"a":"a","voucher":{"type":"coupon","code":"c-2"}}""",
            ),
            BodyRow(
                "a polymorphic value whose external type id its holder computes",
                Tip("a", Coin(5)),
                """{"a":"a","token":{"cents":5},"kind":"coin"}""",
            ),
        )

        /** A class read otherwise than property by property, a merged getter, an identity, a write-only private val. */
        private fun readers(): List<BodyRow> = listOf(
            BodyRow(
                "a value its builder reads",
                Build("a", Built.Builder().withName("x").build()),
                """{"a":"a","built":{"name":"x"}}"""
            ),
            BodyRow(
                "a value its delegating creator reads",
                Tag("a", Tagged(mapOf("name" to "x"))),
                """{"a":"a","tagged":{"name":"x"}}"""
            ),
            BodyRow("a value a deserializer of its own reads", Ship("a", Box(3)), """{"a":"a","box":{"value":3}}"""),
            BodyRow(
                "a value merged into the list its getter gives",
                Fill("a", Basket(mutableListOf("x"))),
                """{"a":"a","basket":{"items":["x"]}}""",
            ),
            BodyRow(
                "a value its class does not merge into, given a value in code",
                Stack("a", Tray(Slot("x"))),
                """{"a":"a","tray":{}}""",
                carried = false,
                why = "Its class reads the getter's value into nothing (@JsonMerge(FALSE)): it stays where it was set.",
            ),
            BodyRow(
                "a value read as the one class its type names",
                Field("a", Plain(2)),
                """{"a":"a","plot":{"width":2}}"""
            ),
            BodyRow(
                "a value whose identity a sequence generates",
                Deal("a", Card("c")),
                """{"a":"a","card":{"@id":1,"name":"c"}}"""
            ),
            BodyRow("a write-only private val", Locked("a", "1234"), """{"a":"a","pin":"1234"}"""),
        )
    }
}
