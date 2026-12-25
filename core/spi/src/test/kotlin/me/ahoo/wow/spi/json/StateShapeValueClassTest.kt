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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.util.StdConverter
import java.util.Optional

/**
 * How [StateJson.shape] describes a value class that the JVM boxes, as what holds it types it: as the value it is
 * written as (#11157), so that what changes behind it changes the fingerprint. The texts are pinned, for the reason
 * [StateShapePolymorphicTest] gives; where a property's annotations have a say, the JSON written is shown beside them.
 */
class StateShapeValueClassTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Typed {
        @JsonTypeName("one")
        class One(val x: Int) : Typed

        @JsonTypeName("two")
        class Two(val y: Int) : Typed
    }

    @JvmInline
    value class Tender(val payment: Typed)

    @JvmInline
    value class Perhaps(val payment: Typed?)

    @JvmInline
    value class Wrapped(val tender: Tender)

    @JvmInline
    value class Several(val payments: List<Typed>)

    @JvmInline
    value class Box<T>(val value: T)

    class Page<T>(val head: T, val rest: List<T>)

    class InList(val held: List<Tender>)
    class InSet(val held: Set<Tender>)
    class InMap(val held: Map<String, Tender>)
    class InArray(val held: Array<Tender>)
    class InOptional(val held: Optional<Tender>)
    class InLists(val held: Map<String, List<Tender>>)
    class InPair(val held: Pair<Tender, Int>)
    class InPage(val held: Page<Tender>)
    class AsKey(val held: Map<Tender, Int>)
    class Nullable(val held: Perhaps?)

    @Test
    fun `one over a polymorphic value is that value wherever it is held, but as a map's key`() = shapes(
        InList::class.java to "{held:java.util.List<$TYPED>}",
        InSet::class.java to "{held:java.util.Set<$TYPED>}",
        InMap::class.java to "{held:java.util.Map<java.lang.String,$TYPED>}",
        InArray::class.java to "{held:$TYPED[]}",
        InOptional::class.java to "{held:java.util.Optional<$TYPED>}",
        InLists::class.java to "{held:java.util.Map<java.lang.String,java.util.List<$TYPED>>}",
        InPair::class.java to "{held:kotlin.Pair<$TYPED,java.lang.Integer>}",
        InPage::class.java to "{held:{head:$TYPED,rest:java.util.List<#1>}}",
        // The JVM boxes one over a value that may be null where it may be null itself.
        Nullable::class.java to "{held:$TYPED}",
        // Written as a name, with neither the type id nor the fields of the subtype.
        AsKey::class.java to "{held:java.util.Map<{},java.lang.Integer>}",
        // The value itself.
        Tender::class.java to TYPED,
    )

    class Wrappeds(val held: List<Wrapped>)
    class Severals(val held: List<Several>)
    class PerhapsAll(val held: List<Perhaps>)
    class Boxes(val held: List<Box<Typed>>)
    class BoxesOfLists(val held: List<Box<List<Typed>>>)
    class BoxesOfBoxes(val held: List<Box<Box<Tender>>>)

    @Test
    fun `one over another, over a container or of a type argument is what is written in the end`() = shapes(
        Wrappeds::class.java to "{held:java.util.List<$TYPED>}",
        Severals::class.java to "{held:java.util.List<java.util.List<$TYPED>>}",
        PerhapsAll::class.java to "{held:java.util.List<$TYPED>}",
        Boxes::class.java to "{held:java.util.List<$TYPED>}",
        BoxesOfLists::class.java to "{held:java.util.List<java.util.List<$TYPED>>}",
        BoxesOfBoxes::class.java to "{held:java.util.List<$TYPED>}",
    )

    @JvmInline
    value class Lines(val all: List<Typed>) : List<Typed> by all

    @JvmInline
    value class ByName(val all: Map<String, Typed>) : Map<String, Typed> by all

    @JvmInline
    value class Each<T>(val all: List<T>) : List<T> by all

    class HoldsLines(val held: Lines)
    class LinesAll(val held: List<Lines>)
    class ByNames(val held: List<ByName>)
    class Eaches(val held: List<Each<Typed>>)
    class WordsAll(val held: List<ValueClassContainersTest.Words>)

    @Test
    fun `one that is itself a container is the one it holds, and none that holds no container`() = shapes(
        HoldsLines::class.java to "{held:java.util.List<$TYPED>}",
        LinesAll::class.java to "{held:java.util.List<java.util.List<$TYPED>>}",
        ByNames::class.java to "{held:java.util.List<java.util.Map<java.lang.String,$TYPED>>}",
        Eaches::class.java to "{held:java.util.List<java.util.List<$TYPED>>}",
        // Jackson writes what it contains (a list of strings), which is not what it holds.
        WordsAll::class.java to
            "{held:java.util.List<${ValueClassContainersTest.Words::class.java.name}<java.lang.String>>}",
    )

    // One that is a subtype.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Outcome<out T>

    @JvmInline
    @JsonTypeName("ok")
    value class Ok<T>(val value: T) : Outcome<T>

    @JsonTypeName("err")
    class Err(val why: String) : Outcome<Nothing>

    class OfTyped(val held: Outcome<Typed>)
    class OfTypeds(val held: List<Outcome<Typed>>)
    class OfTender(val held: Outcome<Tender>)
    class OfList(val held: Outcome<List<Typed>>)
    class OfLists(val held: List<Outcome<List<Typed>>>)
    class OfInt(val held: Outcome<Int>)
    class OksAlone(val held: List<Ok<List<Typed>>>)

    /** It holds its own type, and another of its kind. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Figure {
        @JvmInline
        @JsonTypeName("group")
        value class Group(val all: List<Figure>) : Figure

        @JvmInline
        @JsonTypeName("framed")
        value class Framed(val figure: Figure) : Figure

        @JsonTypeName("dot")
        class Dot(val size: Int) : Figure
    }

    class Drawing(val held: Figure)

    /** The same without type ids, whose alternatives are told apart by their texts alone. */
    sealed interface Loose {
        @JvmInline
        value class Group(val all: List<Loose>) : Loose
        class Leaf(val size: Int) : Loose
    }

    @Test
    fun `one that is a subtype is what it holds, under its own type id`() {
        val ofTyped = "oneOf(PROPERTY kind;err:{why:java.lang.String},ok:$TYPED)"
        val ofList = "oneOf(PROPERTY kind;err:{why:java.lang.String},ok:java.util.List<$TYPED>)"
        shapes(
            OfTyped::class.java to "{held:$ofTyped}",
            OfTypeds::class.java to "{held:java.util.List<$ofTyped>}",
            OfTender::class.java to "{held:$ofTyped}",
            OfList::class.java to "{held:$ofList}",
            OfLists::class.java to "{held:java.util.List<$ofList>}",
            OfInt::class.java to "{held:oneOf(PROPERTY kind;err:{why:java.lang.String},ok:java.lang.Integer)}",
            // Boxed in a list, a value-class subtype still carries its own type id (#11249).
            OksAlone::class.java to "{held:java.util.List<oneOf(PROPERTY kind;ok:java.util.List<$TYPED>)>}",
            Drawing::class.java to "{held:oneOf(PROPERTY kind;dot:{size:int},framed:#1,group:java.util.List<#1>)}",
            Loose::class.java to "oneOf(java.util.List<#1>,{size:int})",
        )
    }

    // Under a property's own annotations.

    interface Bare
    class Small(val a: Int) : Bare
    class Large(val b: Int) : Bare

    @JvmInline
    value class Listed(val all: List<Typed>) : Bare

    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
    @JsonSubTypes(
        JsonSubTypes.Type(Small::class, name = "small"),
        JsonSubTypes.Type(Large::class, name = "large"),
        JsonSubTypes.Type(Listed::class, name = "listed"),
    )
    annotation class Sized

    @JvmInline
    value class BareTender(val bare: Bare)

    @JvmInline
    value class OverBareTender(val tender: BareTender)

    @JvmInline
    value class BareSeveral(val all: List<Bare>)

    @JvmInline
    value class BareTenders(val all: List<BareTender>)

    @JvmInline
    value class BareLines(val all: List<Bare>) : List<Bare> by all

    @JvmInline
    value class BareNested(val all: List<List<Bare>>)

    @JvmInline
    value class BarePerhaps(val all: List<Bare>?)

    class OnTender(@field:Sized val held: BareTender)
    class OnTenders(@field:Sized val held: List<BareTender>)
    class OnTendersByName(@field:Sized val held: Map<String, BareTender>)
    class OnOverTenders(@field:Sized val held: List<OverBareTender>)
    class OnBoxes(@field:Sized val held: List<Box<Bare>>)
    class OnSeveral(@field:Sized val held: BareSeveral)
    class OnSeverals(@field:Sized val held: List<BareSeveral>)
    class OnSeveralOptional(@field:Sized val held: Optional<BareSeveral>)
    class OnTendersAll(@field:Sized val held: List<BareTenders>)
    class OnLines(@field:Sized val held: List<BareLines>)
    class OnPerhaps(@field:Sized val held: BarePerhaps?)
    class OnListedAlone(@field:Sized val held: List<Listed>)
    class OnNestedTenders(@field:Sized val held: List<List<BareTender>>)
    class OnNested(@field:Sized val held: List<BareNested>)
    class OnPair(@field:Sized val held: Pair<BareTender, Int>)
    class OnArray(@field:Sized val held: Array<BareTender>)

    private val sized = "oneOf(PROPERTY k;large:{b:int},listed:java.util.List<$TYPED>,small:{a:int})"
    private val small = Small(1)

    /** Of the property's value, or its content one level down, where a value class is no level (`ValueClasses`). */
    @Test
    fun `a property's type id and subtypes are of what the value class holds, as it is written`() {
        val json = """{"k":"small","a":1}"""
        written(
            Row(OnTender(BareTender(small)), sized, json),
            Row(OnTenders(listOf(BareTender(small))), "java.util.List<$sized>", "[$json]"),
            Row(
                OnTendersByName(mapOf("n" to BareTender(small))),
                "java.util.Map<java.lang.String,$sized>",
                """{"n":$json}""",
            ),
            Row(OnOverTenders(listOf(OverBareTender(BareTender(small)))), "java.util.List<$sized>", "[$json]"),
            Row(OnBoxes(listOf(Box(small))), "java.util.List<$sized>", "[$json]"),
            Row(OnSeveral(BareSeveral(listOf(small))), "java.util.List<$sized>", "[$json]"),
            // The list within is the value class's, which is no level of its own: its elements have the type id.
            Row(
                OnSeverals(listOf(BareSeveral(listOf(small)))),
                "java.util.List<java.util.List<$sized>>",
                "[[$json]]",
            ),
            Row(
                OnSeveralOptional(Optional.of(BareSeveral(listOf(small)))),
                "java.util.Optional<java.util.List<$sized>>",
                "[$json]",
            ),
            Row(
                OnTendersAll(listOf(BareTenders(listOf(BareTender(small))))),
                "java.util.List<java.util.List<$sized>>",
                "[[$json]]",
            ),
            Row(OnLines(listOf(BareLines(listOf(small)))), "java.util.List<java.util.List<$sized>>", "[[$json]]"),
            Row(OnPerhaps(BarePerhaps(listOf(small))), "java.util.List<$sized>", "[$json]"),
        )
        // As an array of the interface itself is: Jackson leaves the type id out of this one alone (#11200).
        shapes(OnArray::class.java to "{held:$sized[]}")
    }

    @Test
    fun `a property's type id and subtypes end at a subtype, at a container within one and at another class`() =
        written(
            // A subtype under its own type id: what it holds is not the property's, and keeps its own.
            Row(
                OnTenders(listOf(BareTender(Listed(listOf(Typed.One(1)))))),
                "java.util.List<$sized>",
                """[["listed",[{"type":"one","x":1}]]]""",
            ),
            // Declared as itself, the same class is the property's, and so is the type id of what it holds.
            Row(
                OnListedAlone(listOf(Listed(listOf(Typed.One(1))))),
                "java.util.List<java.util.List<oneOf(PROPERTY k;one:{x:int},two:{y:int})>>",
                """[[{"k":"one","x":1}]]""",
            ),
            // A list within a list has the type id for itself, and its elements none, whichever of them is boxed.
            Row(
                OnNestedTenders(listOf(arrayListOf(BareTender(small)))),
                "java.util.List<java.util.List<{}>>",
                """[["ArrayList",[{"a":1}]]]""",
            ),
            Row(
                OnNested(listOf(BareNested(listOf(arrayListOf(small))))),
                "java.util.List<java.util.List<java.util.List<{}>>>",
                """[[["ArrayList",[{"a":1}]]]]""",
            ),
            // The type id is the pair's.
            Row(
                OnPair(BareTender(small) to 1),
                "kotlin.Pair<{},java.lang.Integer>",
                """{"k":"Pair","first":{"a":1},"second":1}""",
            ),
        )

    class TenderAsText : StdConverter<Tender, String>() {
        override fun convert(value: Tender): String = "tender"
    }

    class Serialized(@get:JsonSerialize(using = ToStringSerializer::class) val held: List<Tender>)
    class SerializedNullable(@get:JsonSerialize(using = ToStringSerializer::class) val held: Perhaps?)
    class SerializedContent(@get:JsonSerialize(contentUsing = ToStringSerializer::class) val held: List<Tender>)
    class ConvertedContent(@get:JsonSerialize(contentConverter = TenderAsText::class) val held: List<Tender>)
    class SerializedWithin(@get:JsonSerialize(contentUsing = ToStringSerializer::class) val held: BarePerhaps?)

    @JvmInline
    value class ByFunction(val payment: Typed) {
        @JsonValue
        fun json(): String = "function:${payment.javaClass.simpleName}"
    }

    @JvmInline
    value class ByDisabledFunction(val payment: Typed) {
        @JsonValue(false)
        fun json(): String = "function:${payment.javaClass.simpleName}"
    }

    @JvmInline
    value class ByGetter(@get:JsonValue val payment: Typed)

    @JvmInline
    @JsonSerialize(using = ToStringSerializer::class)
    value class BySerializer(val payment: Typed)

    class AsText : StdConverter<ByConverter, String>() {
        override fun convert(value: ByConverter): String = "converter"
    }

    @JvmInline
    @JsonSerialize(converter = AsText::class)
    value class ByConverter(val payment: Typed)

    class ByFunctions(val held: List<ByFunction>)
    class ByDisabledFunctions(val held: List<ByDisabledFunction>)
    class ByGetters(val held: List<ByGetter>)
    class BySerializers(val held: List<BySerializer>)
    class ByConverters(val held: List<ByConverter>)

    @Test
    fun `one that a serializer, a converter or a function writes is not what it holds`() {
        val one = Typed.One(1)
        written(
            // The property's own: the declared type alone.
            Row(SerializedContent(listOf(Tender(one))), "java.util.List<{}>", null),
            Row(ConvertedContent(listOf(Tender(one))), "java.util.List<{}>", """["tender"]"""),
            Row(SerializedWithin(BarePerhaps(listOf(Small(1)))), "java.util.List<{}>", null),
            // The class's own: its name, as of any scalar.
            Row(
                ByFunctions(listOf(ByFunction(one))),
                "java.util.List<${ByFunction::class.java.name}>",
                """["function:One"]""",
            ),
            Row(BySerializers(listOf(BySerializer(one))), "java.util.List<${BySerializer::class.java.name}>", null),
            Row(
                ByConverters(listOf(ByConverter(one))),
                "java.util.List<${ByConverter::class.java.name}>",
                """["converter"]""",
            ),
            // A mark that says nothing of the class.
            Row(
                ByDisabledFunctions(listOf(ByDisabledFunction(one))),
                "java.util.List<$TYPED>",
                """[{"type":"one","x":1}]""",
            ),
            Row(ByGetters(listOf(ByGetter(one))), "java.util.List<$TYPED>", """[{"type":"one","x":1}]"""),
        )
        shapes(
            Serialized::class.java to "{held:java.util.List<{}>}",
            SerializedNullable::class.java to "{held:{}}",
        )
    }

    // One that holds itself, always within a container: Kotlin compiles no other.

    @JvmInline
    value class Tree(val children: List<Tree>)

    @JvmInline
    value class Named(val children: Map<String, Named>)

    @JvmInline
    value class Arrayed(val children: Array<List<Arrayed>>)

    @JvmInline
    value class Ping(val pongs: Map<String, Pong>)

    @JvmInline
    value class Pong(val pings: List<Ping>)

    @JvmInline
    value class Turning<A, B>(val next: List<Pair<A, Turning<B, A>>>)

    @JvmInline
    value class Cycle(val node: Node)
    interface Node {
        val name: String
        val cycles: List<Cycle>
    }

    @JvmInline
    value class Steps(val step: Step)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Step {
        @JsonTypeName("end")
        class End(val x: Int) : Step

        @JsonTypeName("fork")
        class Fork(val to: Map<String, Steps>, val or: Step) : Step
    }

    class Nexts(val held: List<ValueClassContainersTest.Next>)
    class NextAlone(val held: ValueClassContainersTest.Next)
    class NextKeys(val held: Map<ValueClassContainersTest.Next, Int>)
    class Trees(val held: List<Tree>, val one: Tree)
    class SizedTrees(@field:Sized val held: List<Tree>)
    class Nameds(val held: List<Named>)
    class Arrayeds(val held: List<Arrayed>)
    class Pings(val held: List<Ping>, val pong: Pong)
    class Turnings(val held: List<Turning<Int, String>>)
    class Cycles(val held: List<Cycle>)
    class AllSteps(val held: List<Steps>)

    @Test
    fun `one that holds itself is a level up, or the number of its polymorphic value`() = shapes(
        // An Optional, whose value is such an Optional.
        Nexts::class.java to "{held:java.util.List<java.util.Optional<^1>>}",
        NextAlone::class.java to "{held:java.util.Optional<^1>}",
        // A list of trees is a list of such lists, as one tree is.
        Trees::class.java to "{held:java.util.List<^1>,one:java.util.List<^1>}",
        // Of a value that is none of its subtypes, the property's annotations tell nothing.
        SizedTrees::class.java to "{held:java.util.List<^1>}",
        Nameds::class.java to "{held:java.util.List<java.util.Map<java.lang.String,^1>>}",
        // An array is a level as well.
        Arrayeds::class.java to "{held:java.util.List<^2[]>}",
        // Through another value class, met from either.
        Pings::class.java to "{held:java.util.List<java.util.Map<java.lang.String,^2>>," +
            "pong:java.util.List<java.util.Map<java.lang.String,^2>>}",
        // Its type arguments are the same again every second time.
        Turnings::class.java to "{held:java.util.List<java.util.List<kotlin.Pair<java.lang.Integer," +
            "java.util.List<kotlin.Pair<java.lang.String,^4>>>>>}",
        // Through a class.
        Cycles::class.java to "{held:java.util.List<{cycles:^2,name:java.lang.String}>}",
        AllSteps::class.java to "{held:java.util.List<oneOf(PROPERTY type;end:{x:int}," +
            "fork:{or:#1,to:java.util.Map<java.lang.String,#1>})>}",
        // A key is its class, within which nothing is asked.
        NextKeys::class.java to "{held:java.util.Map<${ValueClassContainersTest.Next::class.java.name},java.lang.Integer>}",
    )

    // What the Kotlin module writes, a scalar that the JVM holds as it is declared, is known by the class as before.

    enum class Color { RED, BLUE }

    @JvmInline
    value class Tint(val color: Color)

    @JvmInline
    value class Code(val text: String)

    @JvmInline
    value class Count(val number: Int)

    @JvmInline
    value class PerhapsCount(val count: Count?)

    @JvmInline
    value class Codes(val all: List<Code>)

    class Tints(val held: List<Tint>)
    class CodesAll(val held: List<Codes>)
    class PerhapsCounts(val held: List<PerhapsCount>)
    class BoxesOfInt(val held: List<Box<Int>>)
    class BoxesOfCode(val held: List<Box<Code>>)

    @Test
    fun `one over a scalar is its class, and one over that or of a scalar type argument what it holds`() = shapes(
        Tints::class.java to "{held:java.util.List<enum(BLUE,RED)>}",
        CodesAll::class.java to "{held:java.util.List<java.util.List<${Code::class.java.name}>>}",
        PerhapsCounts::class.java to "{held:java.util.List<${Count::class.java.name}>}",
        BoxesOfInt::class.java to "{held:java.util.List<java.lang.Integer>}",
        BoxesOfCode::class.java to "{held:java.util.List<${Code::class.java.name}>}",
    )

    class Mixed(val a: Typed, val b: List<Tender>, val c: Tender, val d: List<Wrapped>, val e: List<Typed>)
    class TenderFirst(val a: List<Tender>, val b: Typed)

    @Test
    fun `one over a polymorphic value met before is that value's number`() = shapes(
        Mixed::class.java to "{a:$TYPED,b:java.util.List<#1>,c:#1,d:java.util.List<#1>,e:java.util.List<#1>}",
        TenderFirst::class.java to "{a:java.util.List<$TYPED>,b:#1}",
    )

    object FieldAdded {
        class InList(val held: List<Offer>)

        /** Named otherwise than [Tender], which no JSON tells. */
        @JvmInline
        value class Offer(val means: Typed)

        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
        sealed interface Typed {
            @JsonTypeName("one")
            class One(val x: Int, val added: String?) : Typed

            @JsonTypeName("two")
            class Two(val y: Int) : Typed
        }
    }

    @JvmInline
    value class Offer(val means: Typed)

    class Renamed(val held: List<Offer>)
    class Unwrapped(val held: List<Typed>)

    @JvmInline
    value class SelfBox(val next: Box<SelfBox>?)

    class OfSelfBox(val held: List<SelfBox>)

    @Test
    fun `a value class cycling through a generic value class terminates without stack overflow`() {
        StateJson.shape(OfSelfBox::class.java).assert().isEqualTo("{held:java.util.List<${SelfBox::class.java.name}>}")
        StateJson.fingerprint(OfSelfBox::class.java).assert().hasSize(16)
    }

    @Test
    fun `a field added behind one changes the fingerprint, and neither its name nor itself does`() {
        val fingerprint = StateJson.fingerprint(InList::class.java)
        StateJson.fingerprint(FieldAdded.InList::class.java).assert().isNotEqualTo(fingerprint)
        StateJson.fingerprint(Renamed::class.java).assert().isEqualTo(fingerprint)
        StateJson.fingerprint(Unwrapped::class.java).assert().isEqualTo(fingerprint)
    }

    private fun shapes(vararg expected: Pair<Class<*>, String>) =
        expected.forEach { (type, shape) -> StateJson.shape(type).assert().isEqualTo(shape) }

    /** A [state] whose property `held` has the [shape], and is written as [json] unless that is null. */
    private class Row(val state: Any, val shape: String, val json: String?)

    private fun written(vararg rows: Row) = rows.forEach { row ->
        StateJson.shape(row.state.javaClass).assert().isEqualTo("{held:${row.shape}}")
        row.json?.let { StateJson.mapper.writeValueAsString(row.state).assert().isEqualTo("""{"held":$it}""") }
    }

    private companion object {
        const val TYPED = "oneOf(PROPERTY type;one:{x:int},two:{y:int})"
    }
}
