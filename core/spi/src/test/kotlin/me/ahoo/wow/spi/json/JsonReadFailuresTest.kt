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

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonMerge
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.json.JsonReadFailure.Reason
import me.ahoo.wow.spi.json.JsonReadFailuresTest.Item
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.exc.StreamConstraintsException
import tools.jackson.core.exc.StreamReadException
import tools.jackson.core.util.JsonParserDelegate
import tools.jackson.databind.DatabindException
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.util.StdConverter
import java.io.DataInput
import java.io.DataInputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.util.Optional
import kotlin.time.Duration

/**
 * Where a refusal is and why ([JsonReadFailures]): the path, the code and the kind given, always; the kind expected
 * only for a scalar class Wow's JSON describes or an enumeration, never for a class whose form is its own.
 */
class JsonReadFailuresTest {
    private val failures = JsonReadFailures(WowJson.mapper)

    data class Item(val sku: String, val quantity: Int)

    data class Order(val items: List<Item>, val tags: Map<String, Int> = emptyMap(), val at: Instant? = null)

    /** Written as its amount, read from a value of its own. */
    class Money(@get:JsonValue val amount: String)

    class Sku
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(val value: Map<String, String>)

    @JvmInline
    value class Code(val value: String)

    /** Read by a reader of its own, from text alone. */
    @JsonDeserialize(using = Badge.Reader::class)
    class Badge(val text: String) {
        class Reader : ValueDeserializer<Badge>() {
            override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Badge =
                if (p.currentToken() == JsonToken.VALUE_STRING) {
                    Badge(p.string)
                } else {
                    ctxt.handleUnexpectedToken(Badge::class.java, p) as Badge
                }
        }
    }

    data class Shelf(
        val anything: Any,
        val pair: Pair<String, Int>? = null,
        val money: Money? = null,
        val sku: Sku? = null,
        val code: Code? = null,
        val badge: Badge? = null,
        val ints: IntArray? = null,
        val counts: Map<String, Int> = emptyMap(),
        val item: Item? = null,
    )

    private inline fun <reified T> failureOf(json: String): JsonReadFailure {
        val failure = runCatching { WowJson.mapper.readValue(json, T::class.java) }.exceptionOrNull()
        return failures.of(WowJson.mapper.readTree(json), T::class.java, failure as JacksonException)!!
    }

    @Test
    fun `a refusal should name the property by its path in the JSON`() {
        failureOf<Order>("""{"items":[{"sku":"a","quantity":1.5}]}""").run {
            path.assert().isEqualTo("items[0].quantity")
            message.assert().isEqualTo("Expected an integer, given a number.")
        }
        failureOf<Order>("""{"items":[{"sku":"a","quantity":1},{"sku":"b","quantity":3000000000}]}""").run {
            path.assert().isEqualTo("items[1].quantity")
            reason.assert().isEqualTo(Reason.OUT_OF_RANGE)
        }
        failureOf<Order>("""{"items":[],"tags":{"a":"x"}}""").run {
            path.assert().isEqualTo("tags.{key}")
            message.assert().isEqualTo("Expected an integer, given a string.")
        }
        failureOf<Order>("""{"items":[],"at":[2026]}""").run {
            path.assert().isEqualTo("at")
            message.assert().isEqualTo("Expected a string, given an array.")
        }
    }

    @Test
    fun `a property left out or null should be required, with no type claimed`() {
        failureOf<Order>("""{"items":[{"quantity":1}]}""").run {
            path.assert().isEqualTo("items[0].sku")
            reason.assert().isEqualTo(Reason.WRONG_KIND)
            message.assert().isEqualTo("A value is required, given none.")
        }
        failureOf<Order>("""{"items":[{"sku":null,"quantity":1}]}""").message.assert()
            .isEqualTo("A value is required, given null.")
        failureOf<Shelf>("{}").run {
            path.assert().isEqualTo("anything")
            message.assert().isEqualTo("A value is required, given none.")
        }
    }

    @Test
    fun `a class that is no scalar of Wow's JSON should be given the kind given alone`() {
        mapOf(
            """{"items":{}}""" to ("items" to "an object"),
            "[1]" to ("" to "an array"),
        ).forEach { (json, expected) ->
            failureOf<Order>(json).run {
                path.assert().describedAs(json).isEqualTo(expected.first)
                reason.assert().describedAs(json).isEqualTo(Reason.INVALID_FORMAT)
                message.assert().describedAs(json).isEqualTo("Not a valid value of its type, given ${expected.second}.")
            }
        }
        // A value class, one written by @JsonValue, one read by a reader of its own, a platform class and a container:
        // none is taken for an object.
        mapOf(
            "pair" to "[1]",
            "money" to "[1]",
            "sku" to "[1]",
            "badge" to "1",
            "ints" to "{}",
            "counts" to "[]",
            "item" to "\"x\"",
        ).forEach { (property, value) ->
            failureOf<Shelf>("""{"anything":1,"$property":$value}""").run {
                path.assert().describedAs(property).isEqualTo(property)
                reason.assert().describedAs(property).isEqualTo(Reason.INVALID_FORMAT)
                message.assert().describedAs(property).startsWith("Not a valid value of its type, given ")
            }
        }
        // A value class over text reads as its text: a number for it is a number for a String.
        failureOf<Shelf>("""{"anything":1,"code":5}""").run {
            path.assert().isEqualTo("code")
            message.assert().isEqualTo("Expected a string, given an integer.")
        }
    }

    @Test
    fun `a failure that is not about a value should be described as none`() {
        val syntax = runCatching { WowJson.mapper.readTree("{not json") }.exceptionOrNull() as JacksonException
        failures.of(WowJson.mapper.readTree("{}"), Order::class.java, syntax).assert().isNull()
    }

    @Test
    fun `a property given twice should be found by its path, and none in JSON that gives none`() {
        fun duplicate(json: String) = failures.duplicateIn(json.toByteArray(), Order::class.java)
        duplicate("""{"items":[{"sku":"a"},{"sku":"b","quantity":1,"sku":"c"}]}""")!!.run {
            path.assert().isEqualTo("items[1].sku")
            reason.assert().isEqualTo(Reason.DUPLICATE_PROPERTY)
            message.assert().isEqualTo("Given more than once in its object.")
        }
        duplicate("""{"tags":{"a":1,"a":2}}""")!!.path.assert().isEqualTo("tags.{key}")
        duplicate("""{"items":[{"sku":"a"},{"sku":"a"}]}""").assert().isNull()
        duplicate("""{"sku":"a",""").assert().isNull()
        duplicate("").assert().isNull()
        duplicate("7").assert().isNull()
    }

    @Test
    fun `a property given twice should be named where any of the types read declares it, or it is told beside them`() {
        fun duplicate(json: String, vararg types: Class<*>): String =
            failures.duplicateIn(json.toByteArray(), types.toList(), extraNames = setOf("Kind"))!!.path
        duplicate("""{"sku":"a","sku":"b"}""", Order::class.java, Shelf::class.java).assert().isEqualTo("sku")
        duplicate("""{"badge":1,"badge":2}""", Order::class.java, Shelf::class.java).assert().isEqualTo("badge")
        duplicate("""{"badge":1,"badge":2}""", Order::class.java).assert().isEqualTo("{key}")
        duplicate("""{"kind":1,"kind":2}""", Order::class.java).assert().isEqualTo("kind")
        // Of JSON read as no type, no name is known.
        duplicate("""{"sku":"a","sku":"b"}""").assert().isEqualTo("{key}")
        failures.duplicateIn("""{"sku":"a","sku":"b"}""".toByteArray())!!.path.assert().isEqualTo("{key}")
    }

    @JvmInline
    value class Labels(val all: Map<String, Int>)

    /** Every place a name that is data may stand in, beside properties of their own. */
    class Board(
        val tags: Map<String, Int> = emptyMap(),
        val nested: Map<String, Map<String, Int>> = emptyMap(),
        val lines: Map<String, Item> = emptyMap(),
        val rows: List<Map<String, Int>> = emptyList(),
        val items: Array<Item> = emptyArray(),
        val tree: JsonNode? = null,
        val any: Any? = null,
        val maybe: Optional<Map<String, Item>> = Optional.empty(),
        val labels: Labels = Labels(emptyMap()),
    )

    /** Takes any name it has none of, as a number. */
    class Extras(val sku: String, @JsonAlias("count") val quantity: Int = 0) {
        private val more = mutableMapOf<String, Int>()

        @JsonAnySetter
        fun put(name: String, value: Int) = more.set(name, value)
    }

    /** Takes any name it has none of, as an [Item]. */
    class Catalog(val id: String) {
        private val more = mutableMapOf<String, Item>()

        @JsonAnySetter
        fun put(name: String, value: Item) = more.set(name, value)
    }

    /** As [Catalog], into a map that its constructor takes. */
    data class Shelved(val id: String, @param:JsonAnySetter @get:JsonAnyGetter val more: Map<String, Item> = emptyMap())

    /** As [Catalog], into a map of its own. */
    class FieldAnyBag(val sku: String = "") {
        @field:JsonAnySetter
        val more: MutableMap<String, Item> = mutableMapOf()
    }

    /** A class whose mutable map is populated through its getter, as mutable aggregate states are. */
    class MutableLedger(val id: String) {
        val items = mutableMapOf<String, Int>()
    }

    @Test
    fun `a map's key should be no part of a path, and its value should be looked at under that key all the same`() {
        failureOf<MutableLedger>("""{"id":"1","items":"$SECRET"}""").path.assert().isEqualTo("items")
        failureOf<MutableLedger>("""{"id":"1","items":{"$SECRET":"x"}}""").path.assert().isEqualTo("items.{key}")
        failureOf<Board>("""{"tags":{"$SECRET":"x"}}""").run {
            path.assert().isEqualTo("tags.{key}")
            reason.assert().isEqualTo(Reason.WRONG_KIND)
            message.assert().isEqualTo("Expected an integer, given a string.")
        }
        failureOf<Board>("""{"tags":{"$SECRET":null}}""").run {
            path.assert().isEqualTo("tags.{key}")
            message.assert().isEqualTo("A value is required, given null.")
        }
        failureOf<Board>("""{"tags":{"$SECRET":3000000000}}""").run {
            path.assert().isEqualTo("tags.{key}")
            message.assert().isEqualTo("Out of range: -2147483648 to 2147483647.")
        }
        failureOf<Board>("""{"nested":{"$SECRET":{"$SECRET":"x"}}}""").run {
            path.assert().isEqualTo("nested.{key}.{key}")
            message.assert().isEqualTo("Expected an integer, given a string.")
        }
        failureOf<Board>("""{"lines":{"$SECRET":{"sku":"a","quantity":"x"}}}""").run {
            path.assert().isEqualTo("lines.{key}.quantity")
            message.assert().isEqualTo("Expected an integer, given a string.")
        }
        failureOf<Board>("""{"lines":{"$SECRET":{"sku":null,"quantity":1}}}""").run {
            path.assert().isEqualTo("lines.{key}.sku")
            message.assert().isEqualTo("A value is required, given null.")
        }
        failureOf<Board>("""{"rows":[{},{"$SECRET":"x"}]}""").path.assert().isEqualTo("rows[1].{key}")
        failureOf<Board>("""{"labels":{"$SECRET":"x"}}""").path.assert().isEqualTo("labels.{key}")
    }

    @Test
    fun `a name a JsonAnySetter takes should be no part of a path, a property's own staying`() {
        failureOf<Extras>("""{"sku":"a","$SECRET":"x"}""").run {
            path.assert().isEqualTo("{key}")
            message.assert().isEqualTo("Expected an integer, given a string.")
        }
        failureOf<Extras>("""{"sku":"a","quantity":"x"}""").run {
            path.assert().isEqualTo("quantity")
            message.assert().isEqualTo("Expected an integer, given a string.")
        }
        failureOf<Catalog>("""{"id":"a","$SECRET":{"sku":"a","quantity":"x"}}""").path.assert()
            .isEqualTo("{key}.quantity")
    }

    /** A failure at [steps], each an object read into, or its class, and a name in it. */
    private fun failureAt(vararg steps: Pair<Any?, String>): DatabindException =
        DatabindException.from(null as JsonParser?, "bad").apply {
            steps.reversed().forEach { (owner, name) -> prependPath(JacksonException.Reference(owner, name)) }
        }

    private fun pathOf(vararg steps: Pair<Any?, String>): String =
        failures.format(failures.stepsOf(failureAt(*steps)))

    @Test
    fun `a step should be named where what is read into declares it, a value or its class`() {
        listOf("sku", "quantity", "count").forEach { name ->
            pathOf(Extras("a") to name).assert().isEqualTo(name)
            pathOf(Extras::class.java to name).assert().isEqualTo(name)
        }
        pathOf(Extras("a") to SECRET).assert().isEqualTo("{key}")
        pathOf(Item::class.java to "qty").assert().isEqualTo("{key}")
        pathOf(mapOf(SECRET to 1) to SECRET, Item::class.java to "sku").assert().isEqualTo("{key}.sku")
        pathOf(Board::class.java to "tree", JsonNode::class.java to SECRET).assert().isEqualTo("tree.{key}")
        // None of these declares a name, and of what a failure does not tell, none is known.
        listOf(
            WowJson.mapper.createObjectNode(),
            Map.Entry::class.java,
            Any::class.java,
            Labels::class.java,
            Labels(emptyMap()),
            EmptyPayload::class.java,
            null,
        ).forEach { owner -> pathOf(owner to "sku").assert().describedAs("$owner").isEqualTo("{key}") }
        // A blank key is a key as any other; a reference that tells neither an object nor a name is no step.
        pathOf(mapOf(" " to 1) to " ").assert().isEqualTo("{key}")
        failures.stepsOf(failureAt(null to " ")).single().name.assert().isNull()
    }

    @Test
    fun `an unknown property that is refused should keep its name, and a name on the way to it should not for that`() {
        val json = """{"id":"a","qty":{"sku":"a","quantity":1,"qty":2}}"""
        val failure = assertThrows<JacksonException> { strict(Catalog::class.java).readValue<Any>(json) }
        failures.of(WowJson.mapper.readTree(json), Catalog::class.java, failure)!!.run {
            path.assert().isEqualTo("{key}.qty")
            reason.assert().isEqualTo(Reason.UNKNOWN_PROPERTY)
        }
    }

    @Test
    fun `a tree's key should be no part of a path, and its value should be looked at under that key all the same`() {
        val json = """{"tree":{"$SECRET":null}}"""
        val failure = DatabindException.from(null as JsonParser?, "bad").apply {
            prependPath(JacksonException.Reference(WowJson.mapper.createObjectNode(), SECRET))
            prependPath(JacksonException.Reference(Board::class.java, "tree"))
        }
        failures.of(WowJson.mapper.readTree(json), Board::class.java, failure)!!.run {
            path.assert().isEqualTo("tree.{key}")
            message.assert().isEqualTo("A value is required, given null.")
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Pay {
        @JsonTypeName("card")
        data class Card(val number: String, val marks: Map<String, Int> = emptyMap()) : Pay

        @JsonTypeName("cash")
        data object Cash : Pay
    }

    /** One of its subtypes takes any name. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface OpenPay {
        @JsonTypeName("card")
        data class Card(val number: String, val item: Item? = null) : OpenPay

        @JsonTypeName("other")
        class Other : OpenPay {
            private val more = mutableMapOf<String, Int>()

            @JsonAnySetter
            fun put(name: String, value: Int) = more.set(name, value)
        }
    }

    interface Figure

    data class Circle(val radius: Int, val marks: Map<String, Int> = emptyMap()) : Figure

    /** Its figures' type id is where each property says; [single] is a circle where it has none. */
    class Drawing(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
        @field:JsonSubTypes(JsonSubTypes.Type(Circle::class, name = "circle"))
        val figures: List<Figure> = emptyList(),
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "shape", defaultImpl = Circle::class)
        val single: Figure? = null,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val item: Item? = null,
    )

    class TreeNode(val next: TreeNode? = null, val tags: Map<String, Int> = emptyMap())

    object EmptyPayload

    @JsonDeserialize(`as` = ConcreteSpec::class)
    interface AbstractSpec {
        val code: String
    }

    class ConcreteSpec(override val code: String) : AbstractSpec

    enum class Mode {
        FAST,
    }

    class ModeHolder(val span: Duration? = null, val mode: Mode = Mode.FAST, val at: Pair<Instant, Int>? = null)

    /** Its properties are read into the private fields beside their getters. */
    class Cabinet {
        val label = ""
        val top = Item("", 0)
        var last: Item? = null
            private set
    }

    /** Its item is read into the one that its getter gives. */
    class Merging {
        private val kept = Item("", 0)

        @get:JsonMerge
        val item: Item get() = kept
    }

    class Feed(val entries: Iterable<Item>)

    class Labelled(val line: Map.Entry<String, Item>)

    /** Read by its creator, from a list of items. */
    @JvmInline
    value class Sorted(val all: List<Item>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(all: List<Item>): Sorted = Sorted(all)
        }
    }

    /** It reads a property that it never writes. */
    class Login {
        @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val pin: Int = 0
    }

    @Test
    fun `a property that is read and never written should be named`() {
        failureOf<Login>("""{"pin":"x"}""").path.assert().isEqualTo("pin")
    }

    @TestFactory
    fun `a property given twice should be found by its path, a name that no type read declares left out`() = listOf(
        // A map's keys, whatever the map is in, and the properties of what it holds.
        Triple(Board::class.java, """{"tags":{"a":1,"a":2}}""", "tags.{key}"),
        Triple(Board::class.java, """{"nested":{"a":{"b":1,"b":2}}}""", "nested.{key}.{key}"),
        Triple(Board::class.java, """{"rows":[{"a":1},{"a":1,"a":2}]}""", "rows[1].{key}"),
        Triple(Board::class.java, """{"lines":{"a":1,"a":2}}""", "lines.{key}"),
        Triple(Board::class.java, """{"lines":{"a":{"sku":"x","sku":"y"}}}""", "lines.{key}.sku"),
        Triple(Board::class.java, """{"maybe":{"a":{"sku":"x","sku":"y"}}}""", "maybe.{key}.sku"),
        Triple(Board::class.java, """{"labels":{"a":1,"a":2}}""", "labels.{key}"),
        Triple(Labels::class.java, """{"a":1,"a":2}""", "{key}"),
        // A tree and an untyped value, data all the way down, and an object given for a scalar.
        Triple(Board::class.java, """{"tree":{"a":[{"b":1,"b":2}]}}""", "tree.{key}[0].{key}"),
        Triple(Board::class.java, """{"any":[{"a":{"b":1,"b":2}}]}""", "any[0].{key}.{key}"),
        Triple(Item::class.java, """{"sku":{"a":1,"a":2}}""", "sku.{key}"),
        Triple(ModeHolder::class.java, """{"span":{"a":1,"a":2}}""", "span.{key}"),
        Triple(ModeHolder::class.java, """{"mode":{"a":1,"a":2}}""", "mode.{key}"),
        Triple(ModeHolder::class.java, """{"at":{"second":1,"second":2}}""", "at.second"),
        // A class's own names, in any case of their letters, and one it does not have, or computes alone.
        Triple(Board::class.java, """{"tags":{},"tags":{}}""", "tags"),
        Triple(Board::class.java, """{"items":[{"sku":"a"},{"sku":"b","sku":"c"}]}""", "items[1].sku"),
        Triple(Item::class.java, """{"SKU":1,"SKU":2}""", "SKU"),
        Triple(Item::class.java, """{"qty":1,"qty":2}""", "{key}"),
        Triple(Item::class.java, """{"extra":{"a":1,"a":2}}""", "{key}.{key}"),
        Triple(EmptyPayload::class.java, """{"a":1,"a":2}""", "{key}"),
        Triple(Priced::class.java, """{"note":"a","note":"b"}""", "note"),
        Triple(Priced::class.java, """{"total":1,"total":2}""", "{key}"),
        Triple(Celsius::class.java, """{"degrees":1,"degrees":2}""", "degrees"),
        Triple(Celsius::class.java, """{"offset":1,"offset":2}""", "offset"),
        Triple(TreeNode::class.java, """{"next":{"next":{"tags":{"a":1,"a":2}}}}""", "next.next.tags.{key}"),
        Triple(AbstractSpec::class.java, """{"code":"a","code":"b"}""", "code"),
        // A property of the class's body, read into its field or merged into its value, and a name it does not have.
        Triple(Cabinet::class.java, """{"label":"a","label":"b"}""", "label"),
        Triple(Cabinet::class.java, """{"top":{"sku":"a","sku":"b"}}""", "top.sku"),
        Triple(Cabinet::class.java, """{"last":{"quantity":1,"quantity":2}}""", "last.quantity"),
        Triple(Cabinet::class.java, """{"nick":1,"nick":2}""", "{key}"),
        Triple(Merging::class.java, """{"item":{"sku":"a","sku":"b"}}""", "item.sku"),
        // What an `Iterable`, a `Map.Entry` and a value class's creator read, an entry's key left out.
        Triple(Feed::class.java, """{"entries":[{"sku":"a","sku":"b"}]}""", "entries[0].sku"),
        Triple(Labelled::class.java, """{"line":{"a":{"sku":"x","sku":"y"}}}""", "line.{key}.sku"),
        Triple(Labelled::class.java, """{"line":{"a":1,"a":2}}""", "line.{key}"),
        Triple(Sorted::class.java, """[{"sku":"a","sku":"b"}]""", "[0].sku"),
        // What a @JsonAnySetter takes, beside a property and an alias.
        Triple(Extras::class.java, """{"sku":"a","b":1,"b":2}""", "{key}"),
        Triple(Extras::class.java, """{"sku":"a","sku":"b"}""", "sku"),
        Triple(Extras::class.java, """{"count":1,"count":2}""", "count"),
        Triple(Catalog::class.java, """{"a":{"sku":"x","sku":"y"}}""", "{key}.sku"),
        Triple(Shelved::class.java, """{"a":{"sku":"x","sku":"y"}}""", "{key}.sku"),
        Triple(Shelved::class.java, """{"more":1,"more":2}""", "{key}"),
        Triple(FieldAnyBag::class.java, """{"a":{"sku":"x","sku":"y"}}""", "{key}.sku"),
        // The property of a type id, and the names of each subtype.
        Triple(Pay::class.java, """{"kind":"card","kind":"card"}""", "kind"),
        Triple(Pay::class.java, """{"kind":"card","number":"1","number":"2"}""", "number"),
        Triple(Pay::class.java, """{"kind":"card","marks":{"a":1,"a":2}}""", "marks.{key}"),
        Triple(Pay::class.java, """{"kind":"card","nick":1,"nick":2}""", "{key}"),
        Triple(Pay.Card::class.java, """{"kind":"card","kind":"card"}""", "kind"),
        Triple(OpenPay::class.java, """{"item":{"sku":"x","sku":"y"},"kind":"card"}""", "item.sku"),
        Triple(OpenPay::class.java, """{"kind":"other","a":1,"a":2}""", "{key}"),
        Triple(Drawing::class.java, """{"figures":[{"radius":1,"radius":2}]}""", "figures[0].radius"),
        Triple(Drawing::class.java, """{"figures":[{"type":"circle","type":"circle"}]}""", "figures[0].type"),
        Triple(Drawing::class.java, """{"single":{"marks":{"a":1,"a":2}}}""", "single.marks.{key}"),
        Triple(Drawing::class.java, """{"item":{"sku":"x","sku":"y"}}""", "item.sku"),
    ).map { (type, json, path) ->
        dynamicTest("${type.simpleName} $json") {
            // The second time, the type's names are those found the first.
            repeat(2) { failures.duplicateIn(json.toByteArray(), type)!!.path.assert().isEqualTo(path) }
        }
    }

    class Paged<T>(val items: List<T>)

    @Test
    fun `a name should be told by the type arguments of what is read`() {
        val types = WowJson.mapper.typeFactory
        val rows = types.constructCollectionType(List::class.java, Extras::class.java)
        failures.duplicateIn("""[{"sku":"a"},{"sku":"a","b":1,"b":2}]""".toByteArray(), rows)!!.path.assert()
            .isEqualTo("[1].{key}")
        failures.duplicateIn("""[{"sku":"a"},{"sku":"b"}]""".toByteArray(), rows).assert().isNull()
        val page = types.constructParametricType(Paged::class.java, Item::class.java)
        failures.duplicateIn("""{"items":[{"sku":"a","sku":"b"}]}""".toByteArray(), page)!!.path.assert()
            .isEqualTo("items[0].sku")
        // A failure tells the class of each object on the way, which needs no type argument.
        val failure = assertThrows<JacksonException> {
            WowJson.mapper.readValue<Any>("""{"items":[{"sku":"a","quantity":"x"}]}""", page)
        }
        failures.format(failures.stepsOf(failure)).assert().isEqualTo("items[0].quantity")
    }

    /** Counts how often [Item] is looked at. */
    private class CountingIntrospector : JacksonAnnotationIntrospector() {
        var looks = 0
            private set

        override fun findPolymorphicTypeInfo(config: MapperConfig<*>, annotated: Annotated): JsonTypeInfo.Value? {
            if (annotated.rawType == Item::class.java) looks++
            return super.findPolymorphicTypeInfo(config, annotated)
        }
    }

    @Test
    fun `a type that a reader of another configuration reads should be looked at once for all its failures`() {
        val counting = CountingIntrospector()
        val reader = WowJson.builder().annotationIntrospector(counting).build().readerFor(Item::class.java)
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        // Both failures come before either is described: reading a class looks at it too.
        val read = List(2) {
            assertThrows<JacksonException> { reader.readValue<Item>("""{"sku":"a","quantity":"x"}""") }
        }
        val looks = read.map { failure ->
            val before = counting.looks
            failures.format(failures.stepsOf(failure)).assert().isEqualTo("quantity")
            counting.looks - before
        }
        looks.first().assert().isGreaterThan(0)
        looks.last().assert().isEqualTo(0)
    }

    data class Link(val target: AggregateRef)

    @Test
    fun `declared names of a class with its own reader should stay shown, including AggregateRef`() {
        val dupTenant =
            """{"target":{"type":{"context":"shop","name":"cart"},"tenantId":"a","tenantId":"b","id":"1"}}"""
        failures.duplicateIn(dupTenant.toByteArray(), Link::class.java)!!.path.assert().isEqualTo("target.tenantId")
        val dupContext =
            """{"target":{"type":{"context":"shop","context":"crm","name":"cart"},"tenantId":"a","id":"1"}}"""
        failures.duplicateIn(dupContext.toByteArray(), Link::class.java)!!.path.assert()
            .isEqualTo("target.type.context")
        listOf("type", "tenantId", "id").forEach { name ->
            val refStep = JacksonException.wrapWithPath(
                StreamReadException(null, "bad"),
                AggregateRef::class.java,
                name,
            )
            failures.format(failures.stepsOf(refStep)).assert().describedAs(name).isEqualTo(name)
        }
        val refSecret = JacksonException.wrapWithPath(
            StreamReadException(null, "bad"),
            AggregateRef::class.java,
            "alice",
        )
        failures.format(failures.stepsOf(refSecret)).assert().isEqualTo("{key}")
        val typeStep = JacksonException.wrapWithPath(
            StreamReadException(null, "bad"),
            AggregateType::class.java,
            "context",
        )
        failures.format(failures.stepsOf(typeStep)).assert().isEqualTo("context")
        // An application class with @JsonDeserialize(using = ...) keeps its declared property name and hides keys.
        failures.duplicateIn("""{"text":"a","text":"b"}""".toByteArray(), Badge::class.java)!!.path.assert()
            .isEqualTo("text")
        failures.duplicateIn("""{"alice":"a","alice":"b"}""".toByteArray(), Badge::class.java)!!.path.assert()
            .isEqualTo("{key}")
        val badgeOwn = JacksonException.wrapWithPath(StreamReadException(null, "bad"), Badge::class.java, "text")
        failures.format(failures.stepsOf(badgeOwn)).assert().isEqualTo("text")
        val badgeKey = JacksonException.wrapWithPath(StreamReadException(null, "bad"), Badge::class.java, "alice")
        failures.format(failures.stepsOf(badgeKey)).assert().isEqualTo("{key}")
    }

    @Test
    fun `the request reader should refuse a property given twice`() {
        val reader = failures.requestReader.forType(Item::class.java)
        assertThrows<JacksonException> { reader.readValue<Item>("""{"sku":"a","sku":"b","quantity":1}""") }
        WowJson.mapper.readValue("""{"sku":"a","sku":"b","quantity":1}""", Item::class.java).sku.assert().isEqualTo("b")
    }

    data class Priced(val price: Int, val quantity: Int) {
        val total: Int get() = price * quantity
        val isFree: Boolean get() = price == 0
        var note: String = ""
    }

    /**
     * A getter alone whose value a creator's parameter of its name gives is a property read, not a computed one; a
     * creator's parameter with no getter (`offset`) is read too.
     */
    class Celsius(degrees: Double, offset: Double = 0.0) {
        private val value = degrees + offset
        val degrees: Double get() = value
    }

    @Test
    fun `a reader refusing an unknown property should name it, and read what Wow writes of a computed one`() {
        val reader = failures.requestReader.forType(Priced::class.java)
            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        val text = WowJson.mapper.writeValueAsString(Priced(2, 3))
        val written = WowJson.mapper.readTree(text).propertyNames()
        written.assert().containsExactlyInAnyOrder("price", "quantity", "total", "isFree", "note")
        reader.readValue<Priced>(text).assert().isEqualTo(Priced(2, 3))
        reader.readValue<Priced>("""{"price":2,"quantity":3,"total":99,"note":"gift"}""").run {
            total.assert().isEqualTo(6)
            note.assert().isEqualTo("gift")
        }
        failures.requestReader.forType(Celsius::class.java).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .readValue<Celsius>("""{"degrees":21.0,"offset":0.5}""").degrees.assert().isEqualTo(21.5)
        val json = """{"price":2,"quantity":3,"Quantity":5}"""
        val failure = assertThrows<JacksonException> { reader.readValue<Priced>(json) }
        failures.of(WowJson.mapper.readTree(json), Priced::class.java, failure)!!.run {
            path.assert().isEqualTo("Quantity")
            reason.assert().isEqualTo(Reason.UNKNOWN_PROPERTY)
            message.assert().isEqualTo("Not a property of its type.")
        }
    }

    /** Gives `note` up for the stored events that hold it, and `total`, which it computes now. */
    @JsonIgnoreProperties(value = ["note", "total"], allowGetters = true)
    data class GivingUp(val price: Int) {
        val total: Int get() = price
    }

    @Test
    fun `a name a class gives up should be one it does not have to a request alone, a computed one known`() {
        val json = """{"price":2,"note":"gift"}"""
        val reader = failures.requestReader.forType(GivingUp::class.java)
            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        val failure = assertThrows<JacksonException> { reader.readValue<GivingUp>(json) }
        failures.of(WowJson.mapper.readTree(json), GivingUp::class.java, failure)!!.run {
            path.assert().isEqualTo("note")
            reason.assert().isEqualTo(Reason.UNKNOWN_PROPERTY)
        }
        reader.readValue<GivingUp>("""{"price":2,"total":9}""").assert().isEqualTo(GivingUp(2))
        WowJson.mapper.readerFor(GivingUp::class.java).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .readValue<GivingUp>(json).assert().isEqualTo(GivingUp(2))
    }

    @JsonIgnoreProperties("role", "tenantId")
    data class AnyGivingUp(
        val sku: String,
        @param:JsonAnySetter @get:JsonAnyGetter val more: Map<String, Any?> = emptyMap(),
    )

    @JsonIgnoreProperties("role")
    class AnySetterGivingUp(val sku: String) {
        private val more = mutableMapOf<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) = more.set(name, value)
    }

    @JsonIgnoreProperties("note")
    data class AliasGivingUp(val sku: String, @JsonAlias("note") val remark: String = "")

    data class Payment(val status: String = "", val amount: Int = 0)

    @JsonIgnoreProperties("status", "note")
    data class UnwrappingGivingUp(val sku: String, @get:JsonUnwrapped val pay: Payment)

    @JsonIgnoreProperties("note")
    data class PaymentGivingUp(val status: String = "")
    data class UnwrappingGivenUp(val sku: String, @get:JsonUnwrapped(prefix = "pay_") val pay: PaymentGivingUp)

    data class Holding(@field:JsonIgnoreProperties("extra") val held: GivingUp)

    data class HoldingAnyCase(
        @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_PROPERTIES]) val held: GivingUp,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind", visible = true)
    @JsonIgnoreProperties("kind", "note")
    sealed interface Told {
        @JsonTypeName("card")
        data class Card(val number: String) : Told
    }

    data class HoldingTold(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind", visible = true) val pay: ToldByHolder,
    )

    @JsonTypeName("card")
    @JsonIgnoreProperties("kind", "note")
    data class ToldByHolder(val number: String)

    @JsonIgnoreProperties("note")
    interface NoteGivenUp

    data class InheritedGivingUp(val sku: String, @JsonAlias("note") val remark: String = "") : NoteGivenUp

    private fun strict(type: Class<*>) =
        failures.requestReader.forType(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    @TestFactory
    fun `a name a class gives up should be refused, not read into what else would take it`(): List<DynamicTest> = listOf(
        Triple(AnyGivingUp::class.java, """{"sku":"a","role":"admin","color":"red"}""", "role"),
        Triple(AnySetterGivingUp::class.java, """{"sku":"a","role":"admin"}""", "role"),
        Triple(AliasGivingUp::class.java, """{"sku":"a","note":"n"}""", "note"),
        Triple(UnwrappingGivingUp::class.java, """{"sku":"a","amount":1,"note":"n"}""", "note"),
        Triple(UnwrappingGivenUp::class.java, """{"sku":"a","pay_status":"paid","note":"n"}""", "note"),
        Triple(Holding::class.java, """{"held":{"price":2,"note":"n"}}""", "held.note"),
        Triple(HoldingAnyCase::class.java, """{"held":{"price":2,"note":"n"}}""", "held.note"),
        Triple(Told::class.java, """{"kind":"card","number":"1","note":"n"}""", "note"),
        Triple(HoldingTold::class.java, """{"pay":{"kind":"card","number":"1","note":"n"}}""", "pay.note"),
        Triple(InheritedGivingUp::class.java, """{"sku":"a","note":"n"}""", "note"),
    ).map { (type, json, path) ->
        dynamicTest(type.simpleName) {
            val failure = assertThrows<JacksonException> { strict(type).readValue<Any>(json) }
            failures.of(WowJson.mapper.readTree(json), type, failure)!!.run {
                this.path.assert().isEqualTo(path)
                reason.assert().isEqualTo(Reason.UNKNOWN_PROPERTY)
            }
        }
    }

    @TestFactory
    fun `a name a class lists should be read as Wow's JSON reads it where a member of the class or its type has it`() =
        listOf(
            UnwrappingGivingUp::class.java to """{"sku":"a","status":"paid","amount":1}""",
            UnwrappingGivenUp::class.java to """{"sku":"a","pay_status":"paid"}""",
            Told::class.java to """{"kind":"card","number":"1"}""",
            HoldingTold::class.java to """{"pay":{"kind":"card","number":"1"}}""",
            AnyGivingUp::class.java to """{"sku":"a","color":"red"}""",
            Holding::class.java to """{"held":{"price":2,"extra":1}}""",
        ).map { (type, json) ->
            dynamicTest(type.simpleName) {
                strict(type).readValue<Any>(json).assert().isEqualTo(WowJson.mapper.readValue(json, type))
            }
        }

    data class Amount(val value: BigDecimal)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface QuotedAmount {
        @JsonTypeName("amount")
        data class Fixed(val value: BigDecimal) : QuotedAmount
    }

    data class UnwrappedAmount(val sku: String, @get:JsonUnwrapped val amount: Amount)

    @Test
    fun `internal mappers should read stored wide numbers while the request reader keeps the 1000-digit limit`() {
        val digits1000 = "1" + "0".repeat(999)
        val digits1001 = "1" + "0".repeat(1000)
        val wideDecimal = "-" + "9".repeat(131_072) + "." + "9".repeat(16_383)
        val wideInteger = "1" + "0".repeat(2000)

        // Internal mappers read numbers up to the widest stored exact decimal (131,072 integer + 16,383 fractional).
        WowJson.mapper.readValue("""{"value":$digits1001}""", Amount::class.java).value.assert()
            .isEqualTo(BigDecimal(digits1001))
        WowJson.mapper.readValue("""{"value":$wideDecimal}""", Amount::class.java).value.assert()
            .isEqualTo(BigDecimal(wideDecimal))
        WowJson.mapper.readTree("""{"count":$wideInteger}""")["count"].bigIntegerValue().assert()
            .isEqualTo(BigInteger(wideInteger))
        WowJson.reader.readValue("""{"value":$digits1001}""", Amount::class.java).value.assert()
            .isEqualTo(BigDecimal(digits1001))

        // External request bodies stay bound by Jackson's default 1,000-digit limit.
        val reader = failures.requestReader.forType(Amount::class.java)
        reader.readValue<Amount>("""{"value":$digits1000}""").value.assert().isEqualTo(BigDecimal(digits1000))
        failures.readRequestTree("""{"value":$digits1000}""".toByteArray()).assert().isNotNull()
        assertThrows<StreamConstraintsException> { reader.readValue<Amount>("""{"value":$digits1001}""") }
        assertThrows<StreamConstraintsException> { failures.requestReader.readTree("""{"value":$digits1001}""") }
        failures.readRequestTree("""{"value":$digits1001}""".toByteArray()).assert().isNull()
        // duplicateIn must not throw when a request body exceeds the 1,000-digit constraint.
        failures.duplicateIn("""{"value":$digits1001}""".toByteArray()).assert().isNull()

        // Custom mappers built from WowJson.builder() keep their configuration and still enforce 1,000 digits on requests.
        val custom = WowJson.builder().build()
        val customFailures = JsonReadFailures(custom)
        custom.readTree("""{"value":$digits1001}""")["value"].bigIntegerValue().assert()
            .isEqualTo(BigInteger(digits1001))
        assertThrows<StreamConstraintsException> { customFailures.requestReader.readTree("""{"value":$digits1001}""") }
        customFailures.duplicateIn("""{"value":$digits1001}""".toByteArray()).assert().isNull()

        // A mapper already capped at or below Jackson's default 1,000-digit limit is reused as-is.
        val alreadyCapped = WowJson.withRequestReadConstraints(WowJson.mapper)
        WowJson.withRequestReadConstraints(alreadyCapped).assert().isSameAs(alreadyCapped)
        assertThrows<StreamConstraintsException> {
            JsonReadFailures(alreadyCapped).requestReader.readTree("""{"value":$digits1001}""")
        }
    }

    @Test
    fun `exponent exceeding Int MAX_VALUE fails as StreamReadException rather than leaking NumberFormatException`() {
        val plainFailures = JsonReadFailures(
            JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build(),
        )
        listOf(
            """{"value":1e2147483648}""",
            """{"value":-1e2147483648}""",
            """{"value":1e-2147483648}""",
            """{"value":1e999999999999}""",
        ).forEach { json ->
            val bytes = json.toByteArray()
            assertThrows<StreamReadException>(json) { failures.requestReader.readTree(bytes) }
            assertThrows<StreamReadException>(json) {
                failures.requestReader.forType(Amount::class.java).readValue<Amount>(bytes)
            }
            assertThrows<StreamReadException>(json) {
                failures.requestReader.forType(Map::class.java).readValue<Map<*, *>>(bytes)
            }
            assertThrows<StreamReadException>(json) { plainFailures.requestReader.readTree(bytes) }
            failures.readRequestTree(bytes).assert().describedAs(json).isNull()
            failures.duplicateIn(bytes).assert().describedAs(json).isNull()
        }
        // Buffered replay (@JsonTypeInfo with type property after the number, and @JsonUnwrapped) must also fail as
        // JacksonException rather than leaking raw NumberFormatException from TokenBuffer.Parser.
        assertThrows<JacksonException> {
            failures.requestReader.forType(QuotedAmount::class.java)
                .readValue<QuotedAmount>("""{"value":1e2147483648,"kind":"amount"}""")
        }
        assertThrows<JacksonException> {
            failures.requestReader.forType(UnwrappedAmount::class.java)
                .readValue<UnwrappedAmount>("""{"sku":"a","value":1e2147483648}""")
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(CustomDecimalAmount::class, name = "decimal"),
        JsonSubTypes.Type(BuggyStringAmount::class, name = "buggy"),
    )
    sealed interface CustomPoly

    @JsonDeserialize(using = CustomDecimalAmountDeserializer::class)
    data class CustomDecimalAmount(val value: BigDecimal) : CustomPoly

    @JsonDeserialize(using = BuggyStringAmountDeserializer::class)
    data class BuggyStringAmount(val value: Int) : CustomPoly

    class CustomDecimalAmountDeserializer : ValueDeserializer<CustomDecimalAmount>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomDecimalAmount {
            var value = BigDecimal.ZERO
            var token = if (p.currentToken() == JsonToken.START_OBJECT) p.nextToken() else p.currentToken()
            while (token != null && token != JsonToken.END_OBJECT) {
                val field = p.currentName()
                p.nextToken()
                if (field == "value") value = p.decimalValue else p.skipChildren()
                token = p.nextToken()
            }
            return CustomDecimalAmount(value)
        }
    }

    class BuggyStringAmountDeserializer : ValueDeserializer<BuggyStringAmount>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): BuggyStringAmount {
            var value = 0
            var token = if (p.currentToken() == JsonToken.START_OBJECT) p.nextToken() else p.currentToken()
            while (token != null && token != JsonToken.END_OBJECT) {
                val field = p.currentName()
                p.nextToken()
                if (field == "value") value = p.string.toInt() else p.skipChildren()
                token = p.nextToken()
            }
            return BuggyStringAmount(value)
        }
    }

    @Test
    fun `readRequest turns TokenBuffer NumberFormatException into StreamReadException without masking user bugs`() {
        val plainFailures = JsonReadFailures(JsonMapper.builder().build())
        val bad = """{"value":1e2147483648,"kind":"decimal"}""".toByteArray()
        val error = assertThrows<StreamReadException> {
            failures.readRequest<CustomPoly>(failures.requestReader.forType(CustomPoly::class.java), bad)
        }
        error.suppressed.single().assert().isInstanceOf(NumberFormatException::class.java)
        assertThrows<StreamReadException> {
            plainFailures.readRequest<CustomPoly>(plainFailures.requestReader.forType(CustomPoly::class.java), bad)
        }
        val good = """{"value":12.5,"kind":"decimal"}""".toByteArray()
        failures.readRequest<CustomPoly>(failures.requestReader.forType(CustomPoly::class.java), good)
            .assert().isEqualTo(CustomDecimalAmount(BigDecimal("12.5")))
        val buggy = """{"value":"abc","kind":"buggy"}""".toByteArray()
        assertThrows<NumberFormatException> {
            failures.readRequest<CustomPoly>(failures.requestReader.forType(CustomPoly::class.java), buggy)
        }
    }

    @Test
    fun `SafeNumberJsonFactory and SafeNumberParser wrap every parser source and number read`() {
        val factory = WowJson.withRequestReadConstraints(WowJson.mapper).tokenStreamFactory() as SafeNumberJsonFactory
        factory.copy().assert().isInstanceOf(SafeNumberJsonFactory::class.java)
        factory.snapshot().assert().isSameAs(factory)
        val payload = """{"value":1}"""
        val bytes = payload.toByteArray()
        val reader = failures.requestReader
        reader.createParser(bytes).use { it.assert().isInstanceOf(SafeNumberParser::class.java) }
        reader.createParser(bytes.inputStream()).use { it.assert().isInstanceOf(SafeNumberParser::class.java) }
        reader.createParser(payload.reader()).use { it.assert().isInstanceOf(SafeNumberParser::class.java) }
        reader.createParser(payload.toCharArray()).use { it.assert().isInstanceOf(SafeNumberParser::class.java) }
        reader.createParser(DataInputStream(bytes.inputStream()) as DataInput)
            .use { it.assert().isInstanceOf(SafeNumberParser::class.java) }

        reader.createParser("1").use { parser ->
            parser.nextToken()
            numberReads(parser).forEach { read -> read().assert().isNotNull() }
        }

        val boom = NumberFormatException("exponent overflow")
        val backing = WowJson.mapper.createParser(bytes)
        backing.use { raw ->
            val wrapped = SafeNumberParser(FailingNumberParser(raw, boom))
            numberReads(wrapped).forEach { call ->
                val error = assertThrows<StreamReadException> { call() }
                error.cause.assert().isSameAs(boom)
                error.originalMessage.assert().isEqualTo("Malformed numeric value")
            }
        }
    }

    private fun numberReads(parser: JsonParser): List<() -> Any?> = listOf(
        { parser.decimalValue },
        { parser.numberValue },
        { parser.numberValueExact },
        { parser.numberValueDeferred },
        { parser.numberType },
        { parser.bigIntegerValue },
        { parser.doubleValue },
        { parser.floatValue },
        { parser.intValue },
        { parser.longValue },
        { parser.shortValue },
        { parser.byteValue },
        { parser.valueAsInt },
        { parser.getValueAsInt(0) },
        { parser.valueAsLong },
        { parser.getValueAsLong(0L) },
        { parser.valueAsDouble },
        { parser.getValueAsDouble(0.0) },
    )

    private class FailingNumberParser(delegate: JsonParser, private val failure: NumberFormatException) :
        JsonParserDelegate(delegate) {
        override fun getDecimalValue(): BigDecimal = throw failure
        override fun getNumberValue(): Number = throw failure
        override fun getNumberValueExact(): Number = throw failure
        override fun getNumberValueDeferred(): Any = throw failure
        override fun getNumberType(): NumberType = throw failure
        override fun getBigIntegerValue(): BigInteger = throw failure
        override fun getDoubleValue(): Double = throw failure
        override fun getFloatValue(): Float = throw failure
        override fun getIntValue(): Int = throw failure
        override fun getLongValue(): Long = throw failure
        override fun getShortValue(): Short = throw failure
        override fun getByteValue(): Byte = throw failure
        override fun getValueAsInt(): Int = throw failure
        override fun getValueAsInt(defaultValue: Int): Int = throw failure
        override fun getValueAsLong(): Long = throw failure
        override fun getValueAsLong(defaultValue: Long): Long = throw failure
        override fun getValueAsDouble(): Double = throw failure
        override fun getValueAsDouble(defaultValue: Double): Double = throw failure
    }
}

/** A key of a request's data, which no path may hold. */
private const val SECRET = "secret-key-9f8e"

/**
 * That no error shows a caller's key, whichever of Jackson's rarer ways a class is read by ([JsonNames]). How well such
 * a class's own names are told is not held here: some are `{key}`, as the names that a `@JsonUnwrapped` member has
 * under a prefix, and those that only a builder has.
 */
class JsonNamesTest {
    private val failures = JsonReadFailures(WowJson.mapper)

    /** Takes any name it has none of, as a number. */
    open class Open {
        private val more = mutableMapOf<String, Int>()

        @JsonAnySetter
        fun put(name: String, value: Int) = more.set(name, value)
    }

    /** Read by its properties from an object, and from a list of its items. */
    class Basket
    @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
    constructor(@param:JsonProperty("id") val id: String) : Open() {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(items: List<Item>): Basket = Basket(items.first().sku)
        }
    }

    /** Read from a list of its items alone. */
    class Listing
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(val items: List<Item>)

    /** A class Jackson refuses to describe: two creators both say they read its properties. */
    class TwoCreators
    @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
    constructor(@param:JsonProperty("a") val a: String) {
        @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
        constructor(@JsonProperty("b") b: Int) : this(b.toString())
    }

    /** Its child's names are its own, under a prefix. */
    class Person : Open() {
        var name: String = ""

        @field:JsonUnwrapped(prefix = "child.")
        var child: Person? = null
    }

    /** Its twin's names are its own, under no prefix. */
    class Twin : Open() {
        @field:JsonUnwrapped
        var twin: Twin? = null
    }

    /** It has the names of its [Tail], which has its. */
    class Head : Open() {
        @field:JsonUnwrapped(prefix = "tail.")
        var tail: Tail? = null
    }

    class Tail {
        @field:JsonUnwrapped(prefix = "head.")
        var head: Head? = null
    }

    class Purchase(val sku: String = "", @get:JsonUnwrapped(prefix = "pay_") val item: Item? = null) : Open()

    class Purchases(val one: Purchase)

    /** Its builder takes a map, and a [Tally] by a reader that the builder's method names. */
    @JsonDeserialize(builder = Built.Builder::class)
    class Built(val payload: Item) {
        class Builder {
            private var payload = emptyMap<String, Int>()

            fun withPayload(payload: Map<String, Int>): Builder = apply { this.payload = payload }

            @JsonDeserialize(using = Tally.Reader::class)
            fun withTally(tally: Tally): Builder = withPayload(tally.entries)

            fun build(): Built = Built(Item(payload.keys.joinToString(), payload.size))
        }
    }

    class Site(val built: Built? = null)

    /** Its reader tells the entry that it could not read. */
    @JsonDeserialize(using = Tally.Reader::class)
    class Tally(val entries: Map<String, Int> = emptyMap()) {
        class Reader : ValueDeserializer<Tally>() {
            override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Tally {
                val entries = HashMap<String, Int>()
                while (p.nextToken() == JsonToken.PROPERTY_NAME) {
                    val name = p.currentName()
                    p.nextToken()
                    entries[name] = try {
                        ctxt.readValue(p, Int::class.java)
                    } catch (failure: JacksonException) {
                        throw JacksonException.wrapWithPath(failure, Tally::class.java, name)
                    }
                }
                return Tally(entries)
            }
        }
    }

    class OfTally : StdConverter<Tally, Converted>() {
        override fun convert(value: Tally): Converted = Converted(value.entries.size)
    }

    class OfMap : StdConverter<Map<String, Int>, Converted>() {
        override fun convert(value: Map<String, Int>): Converted = Converted(value.size)
    }

    @JsonDeserialize(converter = OfMap::class)
    class Converted(val size: Int)

    /** Its properties have readers and converters of their own, for the value or for what the value contains. */
    class ReadByHolder(
        @field:JsonDeserialize(using = Tally.Reader::class) val own: Any? = null,
        @field:JsonDeserialize(contentUsing = Tally.Reader::class) val owns: List<Any> = emptyList(),
        @field:JsonDeserialize(converter = OfTally::class) val converted: Any? = null,
        @field:JsonDeserialize(contentConverter = OfTally::class) val all: List<Any> = emptyList(),
    )

    /** It gives `role` up as it is written alone: read, the name is as any other. */
    @JsonIgnoreProperties(value = ["role"], allowSetters = true)
    class Settable(val sku: String = "") : Open()

    @JsonFormat(with = [JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_PROPERTIES])
    class AnyCase(val sku: String = "") : Open()

    /** What holds a value says whether its names are read in any case, whatever its class says. */
    class Cases(
        @field:JsonFormat(without = [JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_PROPERTIES]) val held: AnyCase? = null,
        @field:JsonFormat(with = [JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_PROPERTIES]) val loose: Settable? = null,
    )

    @JvmInline
    value class Boxed(val counts: Map<String, Int>) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DISABLED)
            fun of(sku: String): Boxed = Boxed(mapOf(sku to 1))
        }
    }

    @JvmInline
    value class Made(val item: Item) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(counts: Map<String, Int>): Made = Made(Item("made", counts.size))
        }
    }

    class Boxes(val boxed: Boxed = Boxed(emptyMap()), val made: Made = Made(Item("a", 1)))

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface Wrapped {
        @JsonTypeName("card")
        data class Card(val marks: Map<String, Int> = emptyMap()) : Wrapped

        @JsonTypeName("open")
        class Other : Open(), Wrapped
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    sealed interface InArray {
        @JsonTypeName("open")
        class Other : Open(), InArray
    }

    /** Its type id may name a class that nothing lists. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
    sealed interface ByClass {
        class Other : Open(), ByClass
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.DEDUCTION)
    sealed interface ByDeduction {
        class Card(val number: String) : Open(), ByDeduction

        class Cash(val amount: Int) : ByDeduction
    }

    /** The type id of what it holds is beside it. */
    class Beside(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "as")
        @field:JsonSubTypes(JsonSubTypes.Type(Settable::class, name = "open"))
        val held: Open? = null,
    )

    /** It has a property of its body, read into the private field beside its getter. */
    class Tagged : Open() {
        val label = ""
    }

    class Lined(val line: Map.Entry<String, Int>)

    /** Each class with JSON in which `"@":0` stands for an entry of the caller's own. */
    @TestFactory
    fun `a caller's key should be in no path, whichever way the class that is given it is read`() = listOf(
        Basket::class.java to """{"id":"a","@":0}""",
        Listing::class.java to """{"@":0}""",
        Listing::class.java to """[{"@":0}]""",
        TwoCreators::class.java to """{"@":0}""",
        Person::class.java to """{"name":"a","@":0}""",
        Person::class.java to """{"child.@":0}""",
        Twin::class.java to """{"@":0}""",
        Head::class.java to """{"@":0}""",
        Head::class.java to """{"tail.@":0}""",
        Purchase::class.java to """{"sku":"a","@":0}""",
        Purchase::class.java to """{"sku":"a","pay_@":0}""",
        Purchases::class.java to """{"one":{"sku":"a","pay_@":0}}""",
        Built::class.java to """{"payload":{"@":0}}""",
        Site::class.java to """{"built":{"payload":{"@":0}}}""",
        Site::class.java to """{"built":{"tally":{"@":0}}}""",
        Tally::class.java to """{"@":0}""",
        Converted::class.java to """{"@":0}""",
        ReadByHolder::class.java to """{"own":{"@":0}}""",
        ReadByHolder::class.java to """{"owns":[{},{"@":0}]}""",
        ReadByHolder::class.java to """{"converted":{"@":0}}""",
        ReadByHolder::class.java to """{"all":[{"@":0}]}""",
        Settable::class.java to """{"@":0}""",
        Cases::class.java to """{"held":{"@":0}}""",
        Cases::class.java to """{"loose":{"@":0}}""",
        Boxes::class.java to """{"boxed":{"@":0}}""",
        Boxes::class.java to """{"made":{"@":0}}""",
        Wrapped::class.java to """{"@":0}""",
        Wrapped::class.java to """{"open":{"@":0}}""",
        Wrapped::class.java to """{"card":{"marks":{"@":0}}}""",
        InArray::class.java to """["open",{"@":0}]""",
        ByClass::class.java to """{"@class":"${ByClass.Other::class.java.name}","@":0}""",
        ByDeduction::class.java to """{"number":"1","@":0}""",
        Beside::class.java to """{"held":{"@":0},"as":"open"}""",
        Tagged::class.java to """{"label":"a","@":0}""",
        Lined::class.java to """{"line":{"@":0}}""",
    ).map { (type, json) ->
        dynamicTest("${type.simpleName} $json") {
            val twice = json.replace(ENTRY, "\"$1$SECRET\":1,\"$1$SECRET\":2")
            val misread = json.replace(ENTRY, "\"$1$SECRET\":\"x\"")
            val failure = assertThrows<JacksonException> { WowJson.mapper.readValue(misread, type) }
            listOf(
                failures.duplicateIn(twice.toByteArray(), type)!!.path,
                failures.of(WowJson.mapper.readTree(misread), type, failure)!!.path,
                failures.format(failures.stepsOf(failure)),
            ).toString().assert().doesNotContain(SECRET)
        }
    }

    @Test
    fun `a type past the most that are looked at should declare no name`() {
        val types = WowJson.mapper.typeFactory
        fun pathIn(depth: Int): String {
            val nested = generateSequence(types.constructType(Item::class.java)) {
                types.constructCollectionType(List::class.java, it)
            }.elementAt(depth)
            val json = "[".repeat(depth) + """{"sku":"a","sku":"b"}""" + "]".repeat(depth)
            return failures.duplicateIn(json.toByteArray(), nested)!!.path
        }
        pathIn(200).assert().isEqualTo("[0]".repeat(200) + ".sku")
        pathIn(300).assert().isEqualTo("[0]".repeat(300) + ".{key}")
    }

    @Test
    fun `a name should be told past the types that are kept too`() {
        val types = WowJson.mapper.typeFactory
        val arrays = generateSequence<Class<*>>(String::class.java) { it.arrayType() }.take(65).toList()
        arrays.forEach { key ->
            arrays.forEach { value ->
                val keys = types.constructMapType(Map::class.java, key, value)
                val type = types.constructMapType(Map::class.java, keys, types.constructType(Item::class.java))
                failures.duplicateIn("""{"a":{"sku":"a","sku":"b"}}""".toByteArray(), type)!!.path.assert()
                    .isEqualTo("{key}.sku")
            }
        }
    }

    private companion object {
        /** An entry of the caller's own in the JSON of a test, and what its key starts with. */
        val ENTRY = Regex("""\"([^"]*)@":0""")
    }
}
