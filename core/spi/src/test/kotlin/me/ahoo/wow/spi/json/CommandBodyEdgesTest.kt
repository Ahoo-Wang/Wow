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
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonNaming
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.databind.exc.UnrecognizedPropertyException
import tools.jackson.databind.util.StdConverter

/**
 * The contract of [CommandBodyJson] (#7534) at its edges: a type id its class's annotation makes external, a creator
 * Jackson resolves as delegating, a property its own deserializer or converter reads, a read-only type id under a naming
 * strategy; and what its KDoc says of a class written whole, of `@JsonInclude`, of an any-getter, of a read-only
 * identity, and of the text and bytes a value written whole is written as.
 */
class CommandBodyEdgesTest {
    /** A type whose type id its holder writes beside it, by its class's annotation, which the holder computes. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Bill::class, name = "bill"))
    interface Tender

    data class Bill(val cents: Int) : Tender

    data class Settle(val a: String, val tender: Tender) {
        val kind: String get() = "bill"
    }

    /** A class Jackson reads through a creator it resolves as delegating: one argument, no mode, no property of it. */
    class Bag @JsonCreator constructor(private val entries: Map<String, String>) {
        val name: String get() = entries.getValue("name")

        override fun equals(other: Any?): Boolean = other is Bag && other.entries == entries

        override fun hashCode(): Int = entries.hashCode()
    }

    data class Carry(val a: String, val bag: Bag)

    /** A class Jackson reads property by property, its delegating factory taking a value of another shape. */
    data class Code(val value: String) {
        val upper: String get() = value.uppercase()

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(text: Int): Code = Code(text.toString())
        }
    }

    data class Label(val a: String, val code: Code)

    /** A property its holder reads as the one class it names (`@JsonDeserialize(as)`), by that class's own reader. */
    interface Weighed {
        val grams: Int
    }

    data class Parcel(override val grams: Int) : Weighed {
        val kilos: Int get() = grams / 1000
    }

    data class Post(val a: String, @param:JsonDeserialize(`as` = Parcel::class) val parcel: Weighed)

    /** A class written from its getters, which a property's own deserializer or converter reads. */
    class Crate(private val v: Int) {
        val value: Int get() = v

        override fun equals(other: Any?): Boolean = other is Crate && other.v == v

        override fun hashCode(): Int = v
    }

    class CrateReader : ValueDeserializer<Crate>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Crate =
            Crate(ctxt.readTree(p).get("value").asInt())
    }

    class CrateConverter : StdConverter<Map<String, Int>, Crate>() {
        override fun convert(value: Map<String, Int>): Crate = Crate(value.getValue("value"))
    }

    data class Load(val a: String, @param:JsonDeserialize(using = CrateReader::class) val crate: Crate)

    data class Haul(val a: String, @param:JsonDeserialize(converter = CrateConverter::class) val crate: Crate)

    data class Rack(val a: String, @param:JsonDeserialize(contentUsing = CrateReader::class) val crates: List<Crate>)

    /** Converts a crate read as a tree: a map's converter would be asked of the map's own contents too. */
    class CrateTreeConverter : StdConverter<JsonNode, Crate>() {
        override fun convert(value: JsonNode): Crate = Crate(value.get("value").asInt())
    }

    data class Pallet(
        val a: String,
        @param:JsonDeserialize(contentConverter = CrateTreeConverter::class) val crates: List<Crate>,
    )

    /** A map key a key deserializer of its own reads, from the text its class's `toString` writes. */
    class Bin(val row: Int) {
        override fun toString(): String = "bin-$row"

        override fun equals(other: Any?): Boolean = other is Bin && other.row == row

        override fun hashCode(): Int = row
    }

    class BinReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any =
            Bin(key.removePrefix("bin-").toInt())
    }

    data class Stock(val a: String, @param:JsonDeserialize(keyUsing = BinReader::class) val counts: Map<Bin, Int>)

    /** A class its own converter reads, from a value of another shape. */
    @JsonDeserialize(converter = TagConverter::class)
    class Tag(private val v: String) {
        val text: String get() = v

        override fun equals(other: Any?): Boolean = other is Tag && other.v == v

        override fun hashCode(): Int = v.hashCode()
    }

    class TagConverter : StdConverter<Map<String, String>, Tag>() {
        override fun convert(value: Map<String, String>): Tag = Tag(value.getValue("text"))
    }

    data class Tagged(val a: String, val tag: Tag)

    /** A sealed type whose read-only type id getter a naming strategy renames. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type_name")
    @JsonSubTypes(JsonSubTypes.Type(Dart::class))
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
    sealed interface Missile {
        @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        val typeName: String
    }

    @JsonTypeName("dart")
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
    data class Dart(val weightGrams: Int) : Missile {
        override val typeName: String get() = "dart"
    }

    data class Toss(val a: String, val missile: Missile)

    /** A sealed type whose read-only type id is a field each subtype holds, which a naming strategy renames. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind_name")
    @JsonSubTypes(JsonSubTypes.Type(Pellet::class))
    sealed interface Ammo

    @JsonTypeName("pellet")
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
    data class Pellet(val sizeMm: Int) : Ammo {
        @field:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        val kindName: String = "pellet"
    }

    data class Fire(val a: String, val ammo: Ammo)

    /** A sealed type whose read-only type id is a constructor's parameter, which a naming strategy renames. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "shot_kind")
    @JsonSubTypes(JsonSubTypes.Type(Slug::class))
    sealed interface Round

    @JsonTypeName("slug")
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
    data class Slug(
        val weightG: Int,
        @param:JsonProperty(access = JsonProperty.Access.READ_ONLY) val shotKind: String = "slug",
    ) : Round

    data class Shoot(val a: String, val round: Round)

    /** A class written whole, its builder reading it, with a read-only property its builder does not read. */
    @JsonDeserialize(builder = Stamped.Builder::class)
    class Stamped private constructor(private val n: String) {
        val name: String get() = n

        @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        val stamp: String get() = "s-$n"

        override fun equals(other: Any?): Boolean = other is Stamped && other.n == n

        override fun hashCode(): Int = n.hashCode()

        @JsonPOJOBuilder(withPrefix = "with")
        class Builder {
            private var name: String = ""

            fun withName(name: String): Builder = apply { this.name = name }

            fun build(): Stamped = Stamped(name)
        }
    }

    data class Stamp(val a: String, val stamped: Stamped)

    /** A nullable property whose default is not null, left out when it is null as its class says. */
    data class Memo(val a: String, @param:JsonInclude(JsonInclude.Include.NON_NULL) val note: String? = "n/a")

    /** A class whose any-getter's entries no any-setter reads. */
    class Tags(val a: String) {
        @JsonAnyGetter
        fun extra(): Map<String, String> = mapOf("color" to "red")
    }

    /** A class whose identity is a read-only property it computes. */
    @JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator::class, property = "id")
    data class Seat(val name: String) {
        @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        val id: String get() = "s-$name"
    }

    data class Booking(val a: String, val seat: Seat)

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a body is written as its class reads it and reads back equal`(row: BodyRow) = assertCarries(row)

    @Test
    fun `an any-getter's entries no any-setter reads are written, and a node refuses them`() {
        val tree = CommandBodyJson.tree(Tags("a"))

        tree.toString().assert().isEqualTo("""{"a":"a","color":"red"}""")
        assertThrows<UnrecognizedPropertyException> {
            WowJson.mapper.readerFor(Tags::class.java).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue<Tags>(tree)
        }
    }

    @Test
    fun `a read-only identity is written, as its reader reads it, and no reader of Jackson's reads it back`() {
        val written = CommandBodyJson.text(Booking("a", Seat("x")))

        written.assert().isEqualTo("""{"a":"a","seat":{"id":"s-x","name":"x"}}""")
        // Jackson reads an identity into a property it sets, never a read-only one's: no node reads such a body back,
        // as at the base; a command decided where it was built, never read, is admitted as written.
        assertThrows<InvalidDefinitionException> { WowJson.mapper.readValue(written, Booking::class.java) }
    }

    @Test
    fun `a null its class leaves out reads back as the default it has instead`() {
        val written = CommandBodyJson.text(Memo("a", null))

        written.assert().isEqualTo("""{"a":"a"}""")
        WowJson.mapper.readValue(written, Memo::class.java).assert().isEqualTo(Memo("a", "n/a"))
    }

    @Test
    fun `a value written whole is the same text and bytes as its tree`() {
        val body = CommandBodyReadersTest.Assemble("a", CommandBodyReadersTest.Leaf(2))
        val written = CommandBodyJson.tree(body).toString()

        written.assert().isEqualTo("""{"a":"a","part":{"width":2,"kind":"leaf"}}""")
        CommandBodyJson.text(body).assert().isEqualTo(written)
        CommandBodyJson.text(body, WowJson.mapper.constructType(body.javaClass)).assert().isEqualTo(written)
        String(CommandBodyJson.bytes(body)).assert().isEqualTo(written)
    }

    /** A body whose read property getter throws while writing under an explicit JavaType. */
    class FailingTypedBody {
        @Suppress("unused")
        var broken: String
            get() = error("boom")
            set(_) {}
    }

    @Test
    fun `typed text clears caches when serialization fails and keeps subsequent writes healthy`() {
        assertThrows<Throwable> {
            CommandBodyJson.text(FailingTypedBody(), WowJson.mapper.constructType(FailingTypedBody::class.java))
        }
        val body = Settle("a", Bill(5))
        CommandBodyJson.text(body, WowJson.mapper.constructType(Settle::class.java)).assert()
            .isEqualTo("""{"a":"a","tender":{"kind":"bill","cents":5}}""")
    }

    companion object {
        @JvmStatic
        fun rows(): List<BodyRow> = readers() + typeIds()

        /** A value its creators, deserializers or converters read, and one whose class declares its type id external. */
        private fun readers(): List<BodyRow> = listOf(
            // Jackson takes EXTERNAL_PROPERTY on a class as PROPERTY: the id is written inside the value, and the
            // holder's computed getter of its name is a computed getter, which no reader needs.
            BodyRow(
                "a polymorphic value whose class declares its type id external, which its holder computes",
                Settle("a", Bill(5)),
                """{"a":"a","tender":{"kind":"bill","cents":5}}""",
            ),
            BodyRow(
                "a value Jackson reads through a creator it resolves as delegating",
                Carry("a", Bag(mapOf("name" to "x"))),
                """{"a":"a","bag":{"name":"x"}}""",
            ),
            BodyRow(
                "a value Jackson reads property by property, a delegating factory beside its constructor",
                Label("a", Code("x")),
                """{"a":"a","code":{"value":"x"}}""",
            ),
            BodyRow(
                "a value its property reads as the one class it names, by that class's reader",
                Post("a", Parcel(2000)),
                """{"a":"a","parcel":{"grams":2000}}""",
            ),
            BodyRow(
                "a value its property's own deserializer reads",
                Load("a", Crate(3)),
                """{"a":"a","crate":{"value":3}}""",
            ),
            BodyRow(
                "values their property's own content deserializer reads",
                Rack("a", listOf(Crate(5))),
                """{"a":"a","crates":[{"value":5}]}""",
            ),
            BodyRow(
                "values their property's content converter reads",
                Pallet("a", listOf(Crate(6))),
                """{"a":"a","crates":[{"value":6}]}""",
            ),
            BodyRow(
                "a map whose keys a key deserializer of its own reads",
                Stock("a", mapOf(Bin(1) to 2)),
                """{"a":"a","counts":{"bin-1":2}}""",
            ),
            BodyRow(
                "a value its class's own converter reads",
                Tagged("a", Tag("x")),
                """{"a":"a","tag":{"text":"x"}}""",
            ),
            BodyRow(
                "a value its property's converter reads",
                Haul("a", Crate(4)),
                """{"a":"a","crate":{"value":4}}""",
            ),
        )

        /** A type id, renamed or external, and a value written whole that leaves its read-only property out. */
        private fun typeIds(): List<BodyRow> = listOf(
            BodyRow(
                "a polymorphic value whose read-only type id a naming strategy renames",
                Toss("a", Dart(2)),
                """{"a":"a","missile":{"type_name":"dart","weight_grams":2}}""",
            ),
            BodyRow(
                "a polymorphic value whose read-only type id field a naming strategy renames",
                Fire("a", Pellet(4)),
                """{"a":"a","ammo":{"size_mm":4,"kind_name":"pellet"}}""",
            ),
            BodyRow(
                "a polymorphic value whose read-only type id parameter a naming strategy renames",
                Shoot("a", Slug(2)),
                """{"a":"a","round":{"weight_g":2,"shot_kind":"slug"}}""",
            ),
            BodyRow(
                "a value written whole leaves out its read-only property",
                Stamp("a", Stamped.Builder().withName("x").build()),
                """{"a":"a","stamped":{"name":"x"}}""",
            ),
        )
    }
}
