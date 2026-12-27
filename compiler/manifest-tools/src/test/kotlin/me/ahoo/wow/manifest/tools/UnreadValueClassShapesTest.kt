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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.tools.ValueClassPayloads.ANY_OBJECT
import me.ahoo.wow.manifest.tools.ValueClassPayloads.NOT_OVERRIDABLE
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.ValueClassPayloads.propertiesOf
import me.ahoo.wow.manifest.tools.ValueClassPayloads.requireReadBack
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.ser.std.StdSerializer
import java.util.Optional

/**
 * The shapes in which a value class is written or read by another way than by its own class (#11049): assigned in a
 * class's body, itself a collection or a map, holding itself, a subtype that holds nothing, or held by another. The
 * Manifest's generation refuses those that do not read back, whatever schema is declared, and lets their like build
 * that do. What a value class holds and its type arguments are [UnreadValueClassesTest]'s and [ErasedValueClassesTest]'s.
 */
class UnreadValueClassShapesTest {
    data class Item(val sku: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment

    @JsonTypeName("card")
    data class Card(val number: String? = null) : Payment

    @JvmInline
    value class Box<T>(val value: T)

    /** Written as its function says, and read by it. */
    @JvmInline
    value class ReadCode(val text: String) {
        @JsonValue
        fun json(): String = "c-$text"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): ReadCode = ReadCode(json.removePrefix("c-"))
        }
    }

    /** Written as its function says, and not read by it. */
    @JvmInline
    value class Code(val text: String) {
        @JsonValue
        fun json(): String = "c-$text"
    }

    /** The same over a number, which its function writes as text. */
    @JvmInline
    value class NumberCode(val number: Int) {
        @JsonValue
        fun json(): String = "n$number"
    }

    @JvmInline
    value class ReadNumberCode(val number: Int) {
        @JsonValue
        fun json(): String = "n$number"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): ReadNumberCode = ReadNumberCode(json.removePrefix("n").toInt())
        }
    }

    // Assigned in a class's body.

    class OwnCodeReader : StdDeserializer<OwnCode>(OwnCode::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): OwnCode =
            OwnCode(p.string.removePrefix("c-"))
    }

    class OwnCodeWriter : StdSerializer<OwnCode>(OwnCode::class.java) {
        override fun serialize(value: OwnCode, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("c-${value.text}")
        }
    }

    @JvmInline
    @JsonSerialize(using = OwnCodeWriter::class)
    @JsonDeserialize(using = OwnCodeReader::class)
    value class OwnCode(val text: String)

    /** Its creator takes another text than it holds. */
    @JvmInline
    value class Trimmed(val text: String) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): Trimmed = Trimmed(raw.trim())
        }
    }

    /** Its creator is its constructor: what Kotlin makes it by. */
    @JvmInline
    value class Plain @JsonCreator constructor(val text: String)

    @JvmInline
    value class ItemBox<T>(val value: T) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(item: Item): ItemBox<Item> = ItemBox(item)
        }
    }

    data class OfBodyRead(val note: String) {
        var v: ReadCode = ReadCode("none")
    }

    data class OfBodyNullable(val note: String) {
        var v: ReadCode? = null
    }

    data class OfBodyPrivate(val note: String) {
        var v: ReadCode = ReadCode("none")
            private set
    }

    data class OfBodyOwn(val note: String) {
        var v: OwnCode = OwnCode("none")
    }

    data class OfBodyCode(val note: String) {
        var v: Code = Code("none")
    }

    data class OfBodyTrimmed(val note: String) {
        var v: Trimmed = Trimmed("none")
    }

    data class OfBodyItemBox(val note: String) {
        var v: ItemBox<Item> = ItemBox(Item("none"))
    }

    class OfBodyPlain {
        var v: Plain = Plain("none")
    }

    /** A setter of a value class over a primitive that may be null takes the value class itself. */
    class OfBodyBoxed {
        var v: ReadNumberCode? = null
    }

    class HeldTextReader : StdDeserializer<String>(String::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String = p.string.removePrefix("c-")
    }

    /** Its property says itself how what the value class holds is read. */
    class OfBodyOwnProperty {
        @field:JsonDeserialize(using = HeldTextReader::class)
        var v: OwnCode = OwnCode("none")
    }

    // Itself a collection or a map.

    @JvmInline
    value class Items(val all: List<Item>) : List<Item> by all

    @JvmInline
    value class Payments(val all: Set<Payment>) : Set<Payment> by all

    @JvmInline
    value class ByName(val all: Map<String, Item>) : Map<String, Item> by all

    interface Shown<T> : Collection<T> {
        fun shown(): List<T>
        override val size: Int get() = shown().size
        override fun isEmpty() = shown().isEmpty()
        override fun iterator() = shown().iterator()
        override fun containsAll(elements: Collection<T>) = shown().containsAll(elements)
        override fun contains(element: T) = element in shown()
    }

    interface ShownMap<V> : Map<String, V> {
        fun shown(): Map<String, V>
        override val size: Int get() = shown().size
        override val entries get() = shown().entries
        override val keys get() = shown().keys
        override val values get() = shown().values
        override fun isEmpty() = shown().isEmpty()
        override fun get(key: String) = shown()[key]
        override fun containsValue(value: V) = shown().containsValue(value)
        override fun containsKey(key: String) = shown().containsKey(key)
    }

    @JvmInline
    value class Words(val text: String) : Shown<String> {
        override fun shown() = text.split(' ')
    }

    @JvmInline
    value class Pairs(val all: List<Item>) : ShownMap<Item> {
        override fun shown() = all.associateBy { it.sku }
    }

    @JvmInline
    value class MaybeItems(val all: List<Item>?) : Shown<Item> {
        override fun shown() = all.orEmpty()
    }

    @JvmInline
    value class Joined(val all: List<String>) : List<String> by all {
        @JsonValue
        fun json(): String = all.joinToString(" ")

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): Joined = Joined(json.split(' '))
        }
    }

    data class OfItems(val v: Items, val maybe: Items?, val a: List<Items>)
    data class OfItemsByKey(val v: Map<String, Items>)
    data class OfPayments(val v: Payments, val a: Optional<Payments>)
    data class OfByName(val v: ByName, val a: List<ByName>)
    data class OfByNameOnly(val v: ByName, val a: ByName)
    class OfBodyItems {
        var v: Items = Items(emptyList())
    }
    data class OfWords(val v: Words)
    data class OfWordsList(val v: List<Words>)
    data class OfPairs(val v: Pairs)
    data class OfPairsList(val v: List<Pairs>)
    data class OfMaybeItems(val v: MaybeItems)
    data class OfJoined(val v: Joined)
    data class OfJoinedList(val v: List<Joined>)

    // One that holds itself.

    @JvmInline
    value class Grow<T>(val all: List<Grow<List<T>>>)

    /** It grows through a class that is none. */
    data class Bean<T>(val held: List<Grown<T>>)

    @JvmInline
    value class Grown<T>(val bean: Bean<List<T>>?)

    /** The same, held unboxed. */
    @JvmInline
    value class Growing<T>(val bean: Between<T>)
    data class Between<T>(val next: Growing<List<T>>?)

    @JvmInline
    value class OverGrow<T>(val all: List<Grow<T>>)

    @JvmInline
    value class GrowOptional<T>(val next: Optional<GrowOptional<List<T>>>)

    /** Its arguments grow and it is no value class, but one holds it. */
    open class Deep<T> {
        var next: Deep<List<T>>? = null
    }

    @JvmInline
    value class OverDeep(val deep: Deep<String>)

    /** It grows by what its function gives, of a class that is none. */
    @JvmInline
    value class GrowByFunction<T>(val id: String) {
        @JsonValue
        fun json(): List<GrowByFunction<List<T>>> = emptyList()
    }

    /** The same where the JVM keeps nothing of what the function gives. */
    @JvmInline
    value class GrowInBox<T>(val id: String) {
        @JsonValue
        fun json(): Box<GrowInBox<List<T>>?> = Box(null)
    }

    /** No value class: it grows by its member. */
    data class GrowByMember<T>(@get:JsonValue val all: List<GrowByMember<List<T>>>)

    /** It grows by a computed property, of which the JVM keeps no type argument. */
    class GrowByComputed<T>(val id: String) {
        val more: Box<GrowByComputed<List<T>>?> get() = Box(null)
    }

    /** What grows is within what its function gives. */
    @JvmInline
    value class StartsGrowing(val id: String) {
        @JsonValue
        fun json(): GrowByMember<String> = GrowByMember(emptyList())
    }

    @JvmInline
    value class StartsGrowingValues(val id: String) {
        @JsonValue
        fun json(): List<GrowByFunction<String>> = emptyList()
    }

    /** What its creator takes grows. */
    @JvmInline
    value class ReadGrowing(val id: String) {
        @JsonValue
        fun json(): List<String> = emptyList()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: GrowByMember<String>): ReadGrowing = ReadGrowing("${json.all.size}")
        }
    }

    class OfComputedGrow(val id: String) {
        val v: GrowByFunction<String> get() = GrowByFunction(id)
    }

    class OfComputedBoxedGrow(val id: String) {
        val v: Box<GrowByMember<String>> get() = Box(GrowByMember(emptyList()))
    }

    class OfComputedInBox(val id: String) {
        val v: GrowInBox<String> get() = GrowInBox(id)
    }

    data class OfGrowByFunction(val v: List<GrowByFunction<String>>)
    data class OfGrowByMember(val v: GrowByMember<String>)
    data class OfGrowByComputed(val v: GrowByComputed<String>)
    data class OfStartsGrowing(val v: StartsGrowing)
    data class OfStartsGrowingValues(val v: StartsGrowingValues)
    data class OfReadGrowing(val v: ReadGrowing)

    data class OfGrow(val v: Grow<String>)
    data class OfGrows(val v: List<Grow<String>>)
    data class OfBean(val v: Bean<String>)
    data class OfGrowing(val v: Growing<String>)
    data class OfOverGrow(val v: OverGrow<String>)
    data class OfGrowOptional(val v: List<GrowOptional<String>>)
    data class OfDeep(val v: Deep<String>)
    data class OfOverDeep(val v: List<OverDeep>)

    /** Only written, and the JVM keeps nothing of its type argument. */
    class OfBoxedGrow(val id: String) {
        val v: Box<Grow<String>> get() = Box(Grow(emptyList()))
    }

    /** Its type arguments stay the same. */
    @JvmInline
    value class Tree<T>(val children: List<Tree<T>>)

    @JvmInline
    value class Next(val next: Optional<Next>)
    data class OfTree(val v: Tree<String>, val a: List<Tree<Item>>)
    data class OfNext(val v: List<Next>)

    // A subtype that may hold nothing.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Part

    @JvmInline
    @JsonTypeName("maybe")
    value class MaybePart(val item: Item?) : Part

    @JvmInline
    value class MaybeItem(val item: Item?)

    @JvmInline
    @JsonTypeName("nested")
    value class NestedPart(val maybe: MaybeItem) : Part

    @JvmInline
    @JsonTypeName("optional")
    value class OptionalPart(val item: Optional<Item>) : Part

    @JvmInline
    @JsonTypeName("list")
    value class MaybeListPart(val items: List<Item>?) : Part

    /** It holds itself through a reference. */
    @JvmInline
    @JsonTypeName("self")
    value class SelfPart(val next: Optional<SelfPart>) : Part

    @JvmInline
    @JsonTypeName("whole")
    value class WholePart(val item: Item) : Part
    data class OfPart(val v: Part)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "outcome")
    sealed interface Outcome<out T>

    @JvmInline
    @JsonTypeName("ok")
    value class Ok<T>(val value: T) : Outcome<T>
    data class OfMaybeOutcome(val v: Outcome<MaybeItem>)
    data class OfItemOutcome(val v: Outcome<Item>)

    // One held by another.

    @JvmInline
    value class OverRead(val code: ReadCode)

    @JvmInline
    value class OverCode(val code: Code)

    @JvmInline
    value class OverMaybeCode(val code: Code?)

    @JvmInline
    value class OverNumber(val code: NumberCode)

    @JvmInline
    value class OverOver(val over: OverNumber)

    /** What it holds is boxed, a primitive that may be null. */
    @JvmInline
    value class OverMaybeNumber(val code: NumberCode?)

    @JvmInline
    value class OverMaybeReadNumber(val code: ReadNumberCode?)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "medium")
    sealed interface Medium

    @JvmInline
    @JsonTypeName("text")
    value class TextMedium(val text: String) : Medium

    @JvmInline
    value class OverMedium(val medium: TextMedium)

    data class OfOverRead(val v: OverRead)
    data class OfOverCode(val v: OverCode)
    data class OfOverCodes(val v: List<OverCode>)
    data class OfOverMaybeCode(val v: OverMaybeCode)
    data class OfOverNumber(val v: OverNumber)
    data class OfOverOver(val v: OverOver)
    data class OfOverMedium(val v: OverMedium)
    data class OfOverMaybeNumber(val v: OverMaybeNumber)
    data class OfOverMaybeReadNumber(val v: OverMaybeReadNumber)

    // One within what a member writes, or a creator takes.

    data class HasCode(val c: Code)

    /** No value class: Jackson writes it as its member. */
    class ByMember @JsonCreator constructor(@get:JsonValue val held: HasCode)

    data class HasPayment(val id: String) {
        val b: Box<Payment> get() = Box(Card(id))
    }

    @JvmInline
    value class ByFunction(val id: String) {
        @JsonValue
        fun json(): HasPayment = HasPayment(id)
    }

    data class HasBox(val b: Box<Item>)

    @JvmInline
    value class ByCreator(val sku: String) {
        @JsonValue
        fun json(): String = sku

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: HasBox): ByCreator = ByCreator(json.b.value.sku)
        }
    }

    data class OfByMember(val v: ByMember)
    data class OfByFunction(val v: List<ByFunction>)
    data class OfByCreator(val v: ByCreator)

    /**
     * A [type] refused as [place] has a value class [of], [because] of it: on each of [payloads], whether or not a schema
     * is declared of it, of its property or of any of [declared].
     */
    private class Refused(
        val type: Class<*>,
        val of: Class<*>,
        val because: String,
        val payloads: List<ValueClassPayload> = ValueClassPayload.entries,
        val place: String = "${type.name}#v",
        val declared: List<Class<*>> = emptyList(),
    )

    private fun tests(rows: List<Refused>): List<DynamicTest> = rows.flatMap { row ->
        row.payloads.map { payload ->
            DynamicTest.dynamicTest("${row.type.simpleName}, ${row.of.simpleName}, ${payload.name.lowercase()}") {
                listOf(
                    emptyMap(),
                    (row.declared + row.of).associate { it.name to ANY_OBJECT },
                    mapOf(row.place to ANY_OBJECT),
                ).forEach { overrides ->
                    outcomeOf(row.type, payload, overrides).orEmpty().assert().describedAs("$overrides")
                        .contains(row.place, row.of.name, row.because, NOT_OVERRIDABLE)
                }
            }
        }
    }

    private val read = ValueClassPayload.entries - ValueClassPayload.RESPONSE

    @TestFactory
    fun `one assigned in a class's body that says how it is read is refused, since nothing asks it there`() = tests(
        listOf(
            Refused(OfBodyRead::class.java, ReadCode::class.java, BY_CONSTRUCTOR, read),
            Refused(OfBodyNullable::class.java, ReadCode::class.java, BY_CONSTRUCTOR, read),
            Refused(OfBodyPrivate::class.java, ReadCode::class.java, BY_CONSTRUCTOR, read),
            Refused(OfBodyOwn::class.java, OwnCode::class.java, BY_CONSTRUCTOR, read),
            Refused(OfBodyCode::class.java, Code::class.java, BY_CONSTRUCTOR, read),
            Refused(OfBodyTrimmed::class.java, Trimmed::class.java, BY_CONSTRUCTOR, read),
            Refused(OfBodyItemBox::class.java, ItemBox::class.java, BY_CONSTRUCTOR, read),
            // Its caller reads the item as a map as well.
            Refused(
                OfBodyItemBox::class.java,
                ItemBox::class.java,
                "the JVM keeps a java.lang.Object",
                listOf(ValueClassPayload.RESPONSE),
            ),
        ),
    )

    @TestFactory
    fun `one that is itself a collection or a map and holds none, or has a function, is refused`() = tests(
        listOf(
            Refused(OfWords::class.java, Words::class.java, "is itself a collection"),
            Refused(OfWordsList::class.java, Words::class.java, "is itself a collection"),
            Refused(OfPairs::class.java, Pairs::class.java, "is itself a map"),
            Refused(OfPairsList::class.java, Pairs::class.java, "is itself a map"),
            Refused(OfMaybeItems::class.java, MaybeItems::class.java, "is itself a collection"),
            Refused(OfJoined::class.java, Joined::class.java, "its @JsonValue function json() is not asked"),
            Refused(OfJoinedList::class.java, Joined::class.java, "its @JsonValue function json() is not asked"),
        ),
    )

    @TestFactory
    fun `one whose type arguments grow at each level is refused, and does not end the stack`() = tests(
        listOf(
            growing(OfGrow::class.java, Grow::class.java),
            growing(OfGrows::class.java, Grow::class.java, "[]"),
            growing(OfBean::class.java, Bean::class.java, declared = listOf(Grown::class.java)),
            growing(OfGrowing::class.java, Between::class.java, declared = listOf(Growing::class.java)),
            growing(OfOverGrow::class.java, Grow::class.java, declared = listOf(OverGrow::class.java)),
            growing(OfGrowOptional::class.java, GrowOptional::class.java, "[]"),
            // No value class, whose own schema did not end the walk of it either.
            growing(OfDeep::class.java, Deep::class.java),
            growing(OfOverDeep::class.java, Deep::class.java, "[]", listOf(OverDeep::class.java)),
            Refused(OfBoxedGrow::class.java, Grow::class.java, GROWS),
            // By what a @JsonValue gives, or a computed property is declared as.
            growing(OfGrowByFunction::class.java, GrowByFunction::class.java, "[]"),
            growing(OfGrowByMember::class.java, GrowByMember::class.java),
            growing(OfGrowByComputed::class.java, GrowByComputed::class.java),
            Refused(OfComputedGrow::class.java, GrowByFunction::class.java, GROWS),
            Refused(OfComputedInBox::class.java, GrowInBox::class.java, GROWS),
            Refused(OfComputedBoxedGrow::class.java, GrowByMember::class.java, GROWS),
            Refused(OfStartsGrowing::class.java, GrowByMember::class.java, GROWS),
            Refused(OfStartsGrowingValues::class.java, GrowByFunction::class.java, GROWS),
            Refused(OfReadGrowing::class.java, GrowByMember::class.java, GROWS, read),
        ),
    )

    private fun growing(type: Class<*>, of: Class<*>, at: String = "", declared: List<Class<*>> = emptyList()) =
        Refused(type, of, "Jackson would build ever deeper types", place = "${type.name}.v$at", declared = declared)

    @TestFactory
    fun `a subtype that may be written as null is refused, since its type id has no place there`() = tests(
        listOf(
            Refused(OfPart::class.java, MaybePart::class.java, MAY_BE_NULL),
            Refused(OfPart::class.java, NestedPart::class.java, MAY_BE_NULL),
            Refused(OfPart::class.java, OptionalPart::class.java, MAY_BE_NULL),
            Refused(OfPart::class.java, MaybeListPart::class.java, MAY_BE_NULL),
            Refused(OfPart::class.java, SelfPart::class.java, MAY_BE_NULL),
            Refused(OfMaybeOutcome::class.java, Ok::class.java, MAY_BE_NULL),
        ),
    )

    @TestFactory
    fun `one that another holds boxed is asked for its own JSON, and refused as itself`() = tests(
        listOf(
            Refused(OfOverMaybeNumber::class.java, NumberCode::class.java, AS_FUNCTION, read),
        ),
    )

    @TestFactory
    fun `one within what a @JsonValue writes, or a @JsonCreator takes, is refused`() = tests(
        listOf(
            Refused(
                OfByMember::class.java,
                Code::class.java,
                AS_FUNCTION,
                read,
                "${HasCode::class.java.name}#c",
                listOf(ByMember::class.java),
            ),
            Refused(
                OfByFunction::class.java,
                Box::class.java,
                "the JVM keeps a java.lang.Object",
                listOf(ValueClassPayload.RESPONSE),
                "${HasPayment::class.java.name}#b",
                listOf(ByFunction::class.java),
            ),
            Refused(
                OfByCreator::class.java,
                Box::class.java,
                "the JVM keeps a java.lang.Object",
                place = "${HasBox::class.java.name}#b",
                declared = listOf(ByCreator::class.java),
            ),
        ),
    )

    /** A [value] that builds once each of [declared] has a schema, and reads back. */
    private class Kept(val value: Any, vararg val declared: Class<*>)

    @TestFactory
    fun `its like that reads back builds`() = listOf(
        // Assigned in a class's body.
        Kept(OfBodyPlain().also { it.v = Plain("a") }),
        Kept(OfBodyBoxed().also { it.v = ReadNumberCode(1) }, ReadNumberCode::class.java),
        Kept(OfBodyOwnProperty().also { it.v = OwnCode("a") }, OwnCode::class.java),
        Kept(OfBodyItems().also { it.v = Items(listOf(Item("s"))) }),
        // Itself a collection or a map.
        Kept(Items(listOf(Item("s"))).let { OfItems(it, it, listOf(it)) }),
        Kept(OfItemsByKey(mapOf("a" to Items(listOf(Item("s"))))), Items::class.java),
        Kept(Payments(setOf(Card("4111"))).let { OfPayments(it, Optional.of(it)) }),
        Kept(ByName(mapOf("a" to Item("s"))).let { OfByName(it, listOf(it)) }, ByName::class.java),
        // One that holds itself, its type arguments the same.
        Kept(OfTree(Tree(listOf(Tree(emptyList()))), listOf(Tree(emptyList()))), Tree::class.java),
        // A subtype that never holds null.
        Kept(OfItemOutcome(Ok(Item("s"))), Ok::class.java),
        // One held by another, of which nothing is asked.
        Kept(OfOverRead(OverRead(ReadCode("a")))),
        Kept(OfOverCode(OverCode(Code("a")))),
        Kept(OfOverCodes(listOf(OverCode(Code("a")))), OverCode::class.java),
        Kept(OfOverMaybeCode(OverMaybeCode(Code("a")))),
        Kept(OfOverNumber(OverNumber(NumberCode(1)))),
        Kept(OfOverOver(OverOver(OverNumber(NumberCode(1))))),
        Kept(OfOverMedium(OverMedium(TextMedium("a")))),
        Kept(OfOverMaybeReadNumber(OverMaybeReadNumber(ReadNumberCode(1))), ReadNumberCode::class.java),
    ).flatMap { row ->
        val overrides = row.declared.associate { it.name to ANY_OBJECT }
        val type = row.value.javaClass
        ValueClassPayload.entries.map { payload ->
            DynamicTest.dynamicTest("${type.simpleName}, ${payload.name.lowercase()}") {
                outcomeOf(type, payload, overrides).assert().describedAs("refused").isNull()
            }
        } + DynamicTest.dynamicTest("${type.simpleName}, read back") { requireReadBack(row.value) }
    }

    @Test
    fun `one that is itself a collection or a map is described as what it holds`() {
        val item = mapOf("\$ref" to schemaRef("shop.UnreadValueClassShapesTest.Item"))
        val items = mapOf("type" to "array", "items" to item)
        propertiesOf(OfItems::class.java).assert().isEqualTo(
            mapOf(
                "v" to items,
                "maybe" to items + ("type" to listOf("array", "null")),
                "a" to mapOf("type" to "array", "items" to items),
            ),
        )
        val byName =
            mapOf("type" to "object", "propertyNames" to mapOf("type" to "string"), "additionalProperties" to item)
        propertiesOf(OfByNameOnly::class.java).assert().isEqualTo(mapOf("v" to byName, "a" to byName))
    }

    // One whose interface names what it contains by a wider type than it holds.

    data class Contact(val name: String, @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val phone: String)

    interface Named {
        val name: String
    }

    data class Person(
        override val name: String,
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val phone: String,
    ) : Named

    @JvmInline
    value class Contacts(val all: List<Contact>) : Collection<Any> by all

    @JvmInline
    value class MaybeContacts(val all: List<Contact?>) : Collection<Any?> by all

    @JvmInline
    value class People(val all: List<Person>) : Collection<Named> by all

    @JvmInline
    value class ContactByName(val all: Map<String, Contact>) : Map<String, Any> by all

    @JvmInline
    value class Each<T>(val all: List<T>) : Collection<Any?> by all

    data class OfContacts(
        val v: Contacts,
        val a: List<Contacts>,
        val o: Optional<Contacts>,
        val n: List<Contacts?>,
        val p: Page<Contacts>,
    )

    data class OfWider(
        val maybe: Optional<MaybeContacts>,
        val people: List<People>,
        val byName: List<ContactByName>,
        val byNameOnly: Optional<ContactByName>,
        val each: List<Each<Contact>>,
    )

    @Test
    fun `one whose interface is of a wider type is described as what it holds, wherever it is held`() {
        fun ref(type: String) = mapOf("\$ref" to schemaRef("shop.UnreadValueClassShapesTest.$type"))
        fun arrayOf(items: Any?) = mapOf("type" to "array", "items" to items)
        fun nullable(schema: Map<String, Any?>) = schema + ("type" to listOf(schema["type"], "null"))
        val contacts = arrayOf(ref("Contact"))
        val properties = propertiesOf(OfContacts::class.java)
        properties["v"].assert().isEqualTo(contacts)
        properties["a"].assert().isEqualTo(arrayOf(contacts))
        properties["o"].assert().isEqualTo(nullable(contacts))
        properties["n"].assert().isEqualTo(arrayOf(nullable(contacts)))
        val pRef = properties.inner("p")["\$ref"] as String
        val pDef = me.ahoo.wow.manifest.tools.schema.SchemaIntrospector(
            javaClass.classLoader,
            emptyMap(),
            me.ahoo.wow.manifest.tools.model.WrittenModels(),
        ).complete(SchemaIntrospectorFixtures.stateFragment(OfContacts::class.java))
            .defs.getValue(me.ahoo.wow.manifest.Manifest.schemaKey(pRef)) as Map<*, *>
        (pDef["properties"] as Map<*, *>)["head"].assert().isEqualTo(contacts)

        val wider = propertiesOf(OfWider::class.java)
        val byName = mapOf(
            "type" to "object",
            "propertyNames" to mapOf("type" to "string"),
            "additionalProperties" to ref("Contact"),
        )
        wider["maybe"].assert()
            .isEqualTo(nullable(arrayOf(mapOf("anyOf" to listOf(mapOf("type" to "null"), ref("Contact"))))))
        wider["byName"].assert().isEqualTo(arrayOf(byName))
        wider["byNameOnly"].assert().isEqualTo(nullable(byName))
        wider["each"].assert().isEqualTo(arrayOf(contacts))
    }

    @Test
    fun `one whose interface is of a wider type keeps what is marked within it, and reads back`() {
        val phones = listOf(
            propertiesOf(OfContacts::class.java, Contact::class.java).inner("phone"),
            propertiesOf(OfWider::class.java, Contact::class.java).inner("phone"),
            propertiesOf(OfWider::class.java, Person::class.java).inner("phone"),
        )
        phones.forEach { it.keys.assert().contains("x-wow-sensitive", "x-wow-mask") }
        val contact = Contact("a", "1")
        val contacts = Contacts(listOf(contact))
        val maybe = listOf(contacts, null)
        requireReadBack(OfContacts(contacts, listOf(contacts), Optional.of(contacts), maybe, Page(contacts)))
        requireReadBack(
            OfWider(
                Optional.of(MaybeContacts(listOf(contact, null))),
                listOf(People(listOf(Person("a", "1")))),
                listOf(ContactByName(mapOf("a" to contact))),
                Optional.of(ContactByName(mapOf("a" to contact))),
                listOf(Each(listOf(contact))),
            ),
        )
    }

    /** Its function writes text, which another value class that holds it does not ask for. */
    @Test
    fun `one held by another is described as what it holds, not as its function writes it`() {
        listOf(
            OfOverNumber(OverNumber(NumberCode(1))),
            OfOverOver(OverOver(OverNumber(NumberCode(1)))),
        ).forEach { value ->
            StateJson.mapper.writeValueAsString(value).assert().isEqualTo("""{"v":1}""")
            val v = propertiesOf(value.javaClass).inner("v")
            v["type"].assert().describedAs("$value").isEqualTo("integer")
        }
    }

    @JvmInline
    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    value class SecretNames(val all: List<String>) : List<String> by all

    @JvmInline
    value class NamesOfSecret(
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val all: List<String>,
    ) : List<String> by all

    @JvmInline
    value class SecretByName(
        @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val all: Map<String, String>,
    ) : Map<String, String> by all

    data class Page<T>(val head: T)
    data class OfSecretNames(val v: SecretNames, val maybe: Optional<SecretNames>)
    data class OfNamesOfSecret(val v: NamesOfSecret, val a: List<NamesOfSecret>, val maybe: Optional<NamesOfSecret>)
    data class OfSecretByName(val v: SecretByName)
    data class OfPage(val v: Page<NamesOfSecret>)

    /** Its mark is of the value it is, as any value class's: one that Jackson took for its elements would lose it. */
    @Test
    fun `one that is itself a collection or a map keeps its @Sensitive mark wherever it is held`() {
        val properties = listOf(
            OfSecretNames::class.java,
            OfNamesOfSecret::class.java,
            OfSecretByName::class.java,
        ).flatMap { type -> propertiesOf(type).map { (name, schema) -> "${type.simpleName}.$name" to schema } } +
            (
                "Page.head" to run {
                    val pageManifest = me.ahoo.wow.manifest.tools.schema.SchemaIntrospector(
                        javaClass.classLoader,
                        emptyMap(),
                        me.ahoo.wow.manifest.tools.model.WrittenModels(),
                    ).complete(SchemaIntrospectorFixtures.stateFragment(OfPage::class.java))
                    val vRef = ((SchemaIntrospectorFixtures.defOf(pageManifest, OfPage::class.java)["properties"] as Map<*, *>)["v"] as Map<*, *>)["\$ref"] as String
                    ((pageManifest.defs.getValue(me.ahoo.wow.manifest.Manifest.schemaKey(vRef)) as Map<*, *>)["properties"] as Map<*, *>)["head"]
                }
                )
        properties.assert().hasSize(7)
        properties.forEach { (place, schema) ->
            (schema as Map<*, *>).keys.assert().describedAs(place).contains("x-wow-sensitive", "x-wow-mask")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.inner(name: String): Map<String, Any?> = getValue(name) as Map<String, Any?>

    /** It says nothing but null, which its reader refuses: no more than that it does not end the stack is asked. */
    @TestFactory
    fun `one that holds itself through a reference does not end the stack`() = ValueClassPayload.entries.map { payload ->
        DynamicTest.dynamicTest(payload.name.lowercase()) {
            outcomeOf(OfNext::class.java, payload, mapOf(Next::class.java.name to ANY_OBJECT)).assert().isNull()
        }
    }

    // One that holds itself through a value class, or as what its member gives.

    @JvmInline
    value class Ring(val next: Box<Ring>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "ring")
    sealed interface OfRings

    @JvmInline
    @JsonTypeName("ring")
    value class RingPart(val ring: Ring) : OfRings
    data class OfRing(val v: OfRings)

    data class Selves(@get:JsonValue val all: List<Selves>)

    class OfSelves(val id: String) {
        val v: Box<Selves> get() = Box(Selves(emptyList()))
    }

    /** No value of the first ends, so why it is refused matters to none, but that the build says so. */
    @TestFactory
    fun `one that holds itself through another, or by its member, does not end the stack`() =
        ValueClassPayload.entries.map { payload ->
            DynamicTest.dynamicTest(payload.name.lowercase()) {
                outcomeOf(OfRing::class.java, payload).assert().isNotNull().contains(RingPart::class.java.name)
                outcomeOf(OfSelves::class.java, payload).assert().isNull()
            }
        }

    class OwnGrownWriter : StdSerializer<Any>(Any::class.java) {
        override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("grown")
        }
    }

    /** Its property says itself how what would grow is written. */
    class OwnComputed<T>(val id: String) {
        @get:JsonSerialize(using = OwnGrownWriter::class)
        val more: Box<OwnComputed<List<T>>?> get() = Box(null)
    }

    data class OfOwnComputed(val v: OwnComputed<String>)

    @TestFactory
    fun `one whose property writes itself what would grow builds`() = ValueClassPayload.entries.map { payload ->
        DynamicTest.dynamicTest(payload.name.lowercase()) {
            val more = "${OwnComputed::class.java.name}#more"
            outcomeOf(OfOwnComputed::class.java, payload, mapOf(more to """{"type":"string"}""")).assert().isNull()
        }
    }

    private companion object {
        const val GROWS = "holds a type whose arguments grow at each level"
        const val AS_FUNCTION = "is written as its @JsonValue function"
        const val BY_CONSTRUCTOR = "take it by the constructor"
        const val MAY_BE_NULL = "may be written as null, beside which its type id cannot stand"
    }
}
