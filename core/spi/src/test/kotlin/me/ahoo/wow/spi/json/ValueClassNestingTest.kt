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
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.DatabindException
import tools.jackson.databind.JavaType
import tools.jackson.module.kotlin.jacksonTypeRef
import tools.jackson.module.kotlin.readValue
import java.util.Optional

/**
 * A value class that is a subtype of a polymorphic type and holds another value class, which writes in its place and
 * keeps its type id; and which `@JsonCreator` of a value class is asked (#11049).
 */
class ValueClassNestingTest {
    data class Item(val sku: String)

    @JvmInline
    value class Items(val all: List<Item>)

    /** The same, itself a list. */
    @JvmInline
    value class Lines(val all: List<Item>) : List<Item> by all

    @JvmInline
    value class ByName(val all: Map<String, Item>)

    @JvmInline
    value class Box<T>(val value: T)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Outcome<out T>

    @JvmInline
    @JsonTypeName("ok")
    value class Ok<T>(val value: T) : Outcome<T>

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface Wrapped<out T>

    @JvmInline
    @JsonTypeName("one")
    value class WrappedOne<T>(val value: T) : Wrapped<T>

    /** Equal by what its fields hold: no data class, for the reason [ValueClassesTest.Holder] gives. */
    class OfItems(val v: Outcome<Items>) : ValueClassesTest.Holder()
    class OfByNames(val v: Map<String, Outcome<ByName>>) : ValueClassesTest.Holder()
    class OfBox(val v: Optional<Outcome<Box<Item>>>) : ValueClassesTest.Holder()

    private class Trip(val name: String, val value: Any, val type: JavaType, val json: String)

    private inline fun <reified T : Any> trip(name: String, value: T, json: String) =
        Trip(name, value, mapper.constructType(jacksonTypeRef<T>().type), json)

    private val item = Item("s")

    @TestFactory
    fun `a subtype over another value class keeps its type id, whatever that one holds`() = listOf(
        trip("over a list", listOf<Outcome<Items>>(Ok(Items(listOf(item)))), """[["ok",[{"sku":"s"}]]]"""),
        trip("over one that is a list", listOf<Outcome<Lines>>(Ok(Lines(listOf(item)))), """[["ok",[{"sku":"s"}]]]"""),
        trip(
            "over a map",
            listOf<Outcome<ByName>>(Ok(ByName(mapOf("a" to item)))),
            """[{"kind":"ok","a":{"sku":"s"}}]""",
        ),
        trip("over an object", listOf<Outcome<Box<Item>>>(Ok(Box(item))), """[{"kind":"ok","sku":"s"}]"""),
        trip("over two", listOf<Outcome<Box<Box<Item>>>>(Ok(Box(Box(item)))), """[{"kind":"ok","sku":"s"}]"""),
        trip(
            "over two, a list",
            listOf<Outcome<Box<Items>>>(Ok(Box(Items(listOf(item))))),
            """[["ok",[{"sku":"s"}]]]""",
        ),
        trip("a property", OfItems(Ok(Items(listOf(item)))), """{"v":["ok",[{"sku":"s"}]]}"""),
        trip(
            "a map's value",
            OfByNames(mapOf("k" to Ok(ByName(mapOf("a" to item))))),
            """{"v":{"k":{"kind":"ok","a":{"sku":"s"}}}}""",
        ),
        trip("an Optional's value", OfBox(Optional.of(Ok(Box(item)))), """{"v":{"kind":"ok","sku":"s"}}"""),
        trip(
            "a type id around it",
            listOf<Wrapped<Items>>(WrappedOne(Items(listOf(item)))),
            """[{"one":[{"sku":"s"}]}]""",
        ),
    ).map { it.test() }

    private fun Trip.test(): DynamicTest = DynamicTest.dynamicTest(name) {
        // Of its declared type: a list itself says nothing of its elements.
        val written = mapper.writerFor(type).writeValueAsString(value)
        mapper.readValue<Any>(written, type).assert().describedAs("read back from $written").isEqualTo(value)
        mapper.readTree(written).assert().isEqualTo(mapper.readTree(json))
    }

    @Test
    fun `null within the other value class is refused beside a type id, as null itself is`() {
        assertThrows<DatabindException> {
            val outcomes = listOf(Ok(Box<Item?>(null)))
            mapper.writerFor(jacksonTypeRef<List<Outcome<Box<Item?>>>>()).writeValueAsString(outcomes)
        }.message.assert().contains("beside which its type id cannot be written")
    }

    // A function of its own.

    @JvmInline
    value class ItemByFunction(val item: Item) {
        @JsonValue
        fun json(): String = "sku:${item.sku}"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): ItemByFunction = ItemByFunction(Item(json.removePrefix("sku:")))
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Medium

    @JvmInline
    @JsonTypeName("function")
    value class FunctionMedium(val value: ItemByFunction) : Medium

    @Test
    fun `a subtype over one with a function of its own is not written where the function would be asked`() {
        // Boxed, its function is asked, and the Kotlin module writes no type id beside what one gives.
        listOf<Any>(Ok(ItemByFunction(item)), Ok(Box(ItemByFunction(item)))).forEach { value ->
            assertThrows<DatabindException> {
                mapper.writerFor(jacksonTypeRef<List<Outcome<Any>>>()).writeValueAsString(listOf(value))
            }
        }
        // Held as what it holds: the function is not asked.
        val medium: Medium = FunctionMedium(ItemByFunction(item))
        val written = mapper.writerFor(Medium::class.java).writeValueAsString(medium)
        written.assert().isEqualTo("""{"kind":"function","sku":"s"}""")
        mapper.readValue<Medium>(written).assert().isEqualTo(medium)
    }

    // Given by the `@JsonValue` member of a class that is no value class and is written under a type id.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment

    @JsonTypeName("card")
    data class Card(val number: String) : Payment

    @JvmInline
    value class Tender(val payment: Payment)

    @JvmInline
    value class Payments(val all: List<Payment>)

    /** A subtype of nothing that has a type id. */
    @JvmInline
    value class BareBox(val item: Item)

    @JvmInline
    value class MaybeBox(val item: Item?)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Res<out T>

    @JsonTypeName("done")
    data class Done<T>
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: T) : Res<T>

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface WrappedRes<out T>

    @JsonTypeName("done")
    data class WrappedDone<T>
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: T) : WrappedRes<T>

    /** With no type id but the one that a property gives. */
    data class Given<T>
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: T)

    class OfRes(val v: Res<BareBox>, val all: List<Res<Items>>) : ValueClassesTest.Holder()

    class OfGiven(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
        @field:JsonSubTypes(JsonSubTypes.Type(Given::class, name = "given"))
        val v: Given<BareBox>,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
        @field:JsonSubTypes(JsonSubTypes.Type(Given::class, name = "given"))
        val all: List<Given<Items>>,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
        @field:JsonSubTypes(JsonSubTypes.Type(Given::class, name = "given"))
        val typed: Given<Payments>,
    ) : ValueClassesTest.Holder()

    class OfGivenOutside(
        @field:JsonTypeInfo(
            use = JsonTypeInfo.Id.NAME,
            include = JsonTypeInfo.As.EXTERNAL_PROPERTY,
            property = "t",
        )
        @field:JsonSubTypes(JsonSubTypes.Type(Given::class, name = "given"))
        val v: Given<BareBox>,
    ) : ValueClassesTest.Holder()

    @TestFactory
    fun `a value class that a @JsonValue member gives is written under the type id of that member's class`() = listOf(
        trip("over an object", listOf<Res<BareBox>>(Done(BareBox(item))), """[{"kind":"done","sku":"s"}]"""),
        trip("over a list", listOf<Res<Items>>(Done(Items(listOf(item)))), """[["done",[{"sku":"s"}]]]"""),
        trip("one that is a list", listOf<Res<Lines>>(Done(Lines(listOf(item)))), """[["done",[{"sku":"s"}]]]"""),
        trip(
            "over a map",
            listOf<Res<ByName>>(Done(ByName(mapOf("a" to item)))),
            """[{"kind":"done","a":{"sku":"s"}}]""",
        ),
        trip(
            "over another",
            listOf<Res<Box<Items>>>(Done(Box(Items(listOf(item))))),
            """[["done",[{"sku":"s"}]]]""",
        ),
        trip("over a number of its type argument", listOf<Res<Box<Long>>>(Done(Box(7L))), """[["done",7]]"""),
        trip(
            "over one that may be null",
            listOf<Res<MaybeBox>>(Done(MaybeBox(item))),
            """[{"kind":"done","sku":"s"}]""",
        ),
        trip(
            "within an Optional",
            listOf<Res<Optional<BareBox>>>(Done(Optional.of(BareBox(item)))),
            """[{"kind":"done","sku":"s"}]""",
        ),
        trip(
            "a type id around it",
            listOf<WrappedRes<BareBox>>(WrappedDone(BareBox(item))),
            """[{"done":{"sku":"s"}}]""",
        ),
        trip(
            "a property and a list",
            OfRes(Done(BareBox(item)), listOf(Done(Items(listOf(item))))),
            """{"v":{"kind":"done","sku":"s"},"all":[["done",[{"sku":"s"}]]]}""",
        ),
        trip(
            "a type id that a property gives",
            OfGiven(Given(BareBox(item)), listOf(Given(Items(listOf(item)))), Given(Payments(listOf(Card("4"))))),
            """{"v":{"t":"given","sku":"s"},"all":[["given",[{"sku":"s"}]]],""" +
                """"typed":["given",[{"type":"card","number":"4"}]]}""",
        ),
        trip(
            "a type id that a property puts beside it",
            OfGivenOutside(Given(BareBox(item))),
            """{"v":{"sku":"s"},"t":"given"}""",
        ),
        trip(
            "a type id of a value class around both",
            listOf<Outcome<Given<BareBox>>>(Ok(Given(BareBox(item)))),
            """[{"kind":"ok","sku":"s"}]""",
        ),
        trip("no type id at all", listOf(Given(Tender(Card("4")))), """[{"type":"card","number":"4"}]"""),
    ).map { it.test() }

    // What a `@JsonValue` member gives, under a type id that a property gives the member's class.

    @JvmInline
    value class Values<T>(val all: List<T>)

    @JvmInline
    value class ByKey<T>(val all: Map<String, T>)

    sealed interface Bare
    data class BareOne(val n: String) : Bare

    @JvmInline
    value class BareLines(val all: List<Bare>) : List<Bare> by all

    @JvmInline
    value class Codes(val all: List<Long>)

    @JvmInline
    value class Groups(val all: List<Codes>)

    @JvmInline
    value class Tags(val all: List<Any>)

    @JvmInline
    value class TagGroups(val all: List<Tags>)

    @JvmInline
    value class GroupShape(val all: List<Codes>) : Bare

    @JvmInline
    value class Each<T>(val all: List<T>) : List<T> by all

    @Target(AnnotationTarget.FIELD, AnnotationTarget.FUNCTION)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes(
        JsonSubTypes.Type(Given::class, name = "given"),
        JsonSubTypes.Type(BareOne::class, name = "one"),
        JsonSubTypes.Type(GroupShape::class, name = "groups"),
        JsonSubTypes.Type(Lister::class, name = "lister"),
        JsonSubTypes.Type(AnyLister::class, name = "any"),
    )
    annotation class Named

    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, property = "t")
    annotation class ByClass

    class OfGivenAny(@field:Named val v: List<Given<Values<Any>>>) : ValueClassesTest.Holder()
    class OfGivenAnyByName(@field:Named val v: Map<String, Given<ByKey<Any>>>) : ValueClassesTest.Holder()
    class OfGivenAnyOptional(@field:Named val v: Optional<Given<Values<Any>>>) : ValueClassesTest.Holder()
    class OfGivenAnyLists(@field:ByClass val v: Map<String, ArrayList<Given<ByKey<Any>>>>) : ValueClassesTest.Holder()
    class OfBoxedGivenAny(@field:Named val v: List<Box<Given<Values<Any>>>>) : ValueClassesTest.Holder()
    class OfValuesGivenAny(@field:Named val v: List<Values<Given<Values<Any>>>>) : ValueClassesTest.Holder()
    class OfGivenGroups(@field:Named val v: Given<Groups>, @field:Named val all: List<Given<Groups>>) :
        ValueClassesTest.Holder()

    class OfGivenTagGroups(@field:Named val v: Given<TagGroups>) : ValueClassesTest.Holder()
    class OfGroupShape(@field:Named val v: Bare) : ValueClassesTest.Holder()
    class OfGivenBoxItems(@field:Named val v: Given<Box<Items>>) : ValueClassesTest.Holder()
    class OfBoxedEachCollection(@field:ByClass val v: List<Box<Each<Collection<String>>>>) : ValueClassesTest.Holder()
    class OfEachAny(@field:Named val v: Each<Any>) : ValueClassesTest.Holder()

    /** The JVM holds it as a list, of which the setter keeps the argument. */
    class OfBodyGivenAny : ValueClassesTest.Holder() {
        @field:Named
        var v: Values<Given<Values<Any>>> = Values(emptyList())
    }

    class OfBodyBares : ValueClassesTest.Holder() {
        @field:Named
        var v: Values<Bare> = Values(emptyList())
    }

    /** Written and read by functions, which are no property of Kotlin's. */
    class OfBaresByFunction : ValueClassesTest.Holder() {
        private var held: Values<Bare> = Values(emptyList())

        @Named
        @JsonProperty("v")
        fun shown(): Values<Bare> = held

        @JsonProperty("v")
        fun hold(v: Values<Bare>) {
            held = v
        }
    }

    class OfBareLines(@field:Named val v: BareLines, @field:Named val all: List<BareLines>) : ValueClassesTest.Holder()

    // What a value class holds that holds others of the same value class, which are not the property's own.

    data class Lister
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val all: List<Values<Item>>)

    /** Its own are of any value, as the JVM has the property's. */
    data class AnyLister
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val all: List<Values<Any>>)

    class OfBodyListers : ValueClassesTest.Holder() {
        @field:Named
        var v: Values<Lister> = Values(emptyList())
    }

    class OfBodyAnyListers : ValueClassesTest.Holder() {
        @field:Named
        var v: Values<AnyLister> = Values(emptyList())
    }

    class OfListers(
        @field:Named val v: List<Values<Lister>>,
        @field:Named val m: Map<String, Values<AnyLister>>,
    ) : ValueClassesTest.Holder()

    /** No class stands between the two, so the property's reader is asked of the inner one as well. */
    class OfContained(@field:ByClass val v: List<Values<ArrayList<Values<Any>>>>) : ValueClassesTest.Holder()

    @TestFactory
    fun `a type id that a property gives names no value class of the same type further within`(): List<DynamicTest> {
        val lister = Lister(listOf(Values(listOf(item))))
        val any = AnyLister(listOf(Values(listOf(mapOf("k" to "x"), 5000000000))))
        val listed = """["lister",[[{"sku":"s"}]]]"""
        val anyListed = """["any",[[{"k":"x"},5000000000]]]"""
        return listOf(
            trip("held unboxed", OfBodyListers().apply { v = Values(listOf(lister)) }, """{"v":[$listed]}"""),
            trip(
                "held unboxed, of any value",
                OfBodyAnyListers().apply { v = Values(listOf(any)) },
                """{"v":[$anyListed]}""",
            ),
            trip(
                "in a list and in a map",
                OfListers(listOf(Values(listOf(lister))), mapOf("m" to Values(listOf(any)))),
                """{"v":[[$listed]],"m":{"m":[$anyListed]}}""",
            ),
            trip(
                "in a list that has the type id",
                OfContained(listOf(Values(listOf(arrayListOf(Values(listOf(5000000000))))))),
                """{"v":[[["java.util.ArrayList",[[5000000000]]]]]}""",
            ),
        ).map { it.test() }
    }

    @TestFactory
    fun `a type id that a property gives names no part of what a @JsonValue member gives`(): List<DynamicTest> {
        // Of any value, whose type nothing asks for: one written with a type id would read back as another, unseen.
        val any = Given(Values<Any>(listOf(mapOf("k" to "x"), 5000000000)))
        val anyByKey = Given(ByKey<Any>(mapOf("a" to mapOf("k" to "x"), "b" to 5000000000)))
        val given = """["given",[{"k":"x"},5000000000]]"""
        val bares = listOf(BareOne("x"))
        return listOf(
            trip("in a list", OfGivenAny(listOf(any)), """{"v":[$given]}"""),
            trip(
                "in a map",
                OfGivenAnyByName(mapOf("m" to anyByKey)),
                """{"v":{"m":{"t":"given","a":{"k":"x"},"b":5000000000}}}""",
            ),
            trip("in an Optional", OfGivenAnyOptional(Optional.of(any)), """{"v":$given}"""),
            trip(
                "in lists, which the type id names",
                OfGivenAnyLists(mapOf("m" to arrayListOf(anyByKey))),
                """{"v":{"m":["java.util.ArrayList",[{"a":{"k":"x"},"b":5000000000}]]}}""",
            ),
            trip("in another value class", OfBoxedGivenAny(listOf(Box(any))), """{"v":[$given]}"""),
            trip("in one of the same", OfValuesGivenAny(listOf(Values(listOf(any)))), """{"v":[[$given]]}"""),
            trip(
                "in one of the same, held unboxed",
                OfBodyGivenAny().apply { v = Values(listOf(any)) },
                """{"v":[$given]}""",
            ),
            // And names what a value class contains that the property holds, however the JVM holds that.
            trip(
                "a value class held unboxed",
                OfBodyBares().apply { v = Values(bares) },
                """{"v":[{"t":"one","n":"x"}]}""",
            ),
            trip(
                "a value class that a function gives",
                OfBaresByFunction().apply { hold(Values(bares)) },
                """{"v":[{"t":"one","n":"x"}]}""",
            ),
            trip(
                "one that is a list",
                OfBareLines(BareLines(bares), listOf(BareLines(bares))),
                """{"v":[{"t":"one","n":"x"}],"all":[[{"t":"one","n":"x"}]]}""",
            ),
        ).map { it.test() }
    }

    @TestFactory
    fun `a type id that a property gives names no nested value class inside a @JsonValue member or subtype`():
        List<DynamicTest> {
        val groups = Groups(listOf(Codes(listOf(7L))))
        val tagGroups = TagGroups(listOf(Tags(listOf(5000000000L, "x"))))
        return listOf(
            trip(
                "nested value classes in a @JsonValue member",
                OfGivenGroups(Given(groups), listOf(Given(groups))),
                """{"v":["given",[[7]]],"all":[["given",[[7]]]]}""",
            ),
            trip(
                "nested value classes of any value in a @JsonValue member",
                OfGivenTagGroups(Given(tagGroups)),
                """{"v":["given",[[5000000000,"x"]]]}""",
            ),
            trip(
                "nested value classes in a value-class subtype",
                OfGroupShape(GroupShape(listOf(Codes(listOf(7L))))),
                """{"v":["groups",[[7]]]}""",
            ),
            trip(
                "boxed value class of items in a @JsonValue member",
                OfGivenBoxItems(Given(Box(Items(listOf(item))))),
                """{"v":["given",[{"sku":"s"}]]}""",
            ),
            trip(
                "boxed list value class whose element type is a supertype of List",
                OfBoxedEachCollection(listOf(Box(Each(listOf(linkedSetOf("a")))))),
                """{"v":[[["java.util.LinkedHashSet",["a"]]]]}""",
            ),
            trip(
                "list value class whose element type is Any",
                OfEachAny(Each(listOf(BareOne("x")))),
                """{"v":[{"t":"one","n":"x"}]}""",
            ),
        ).map { it.test() }
    }

    /** The Manifest's build refuses both: a value has one place for a type id. */
    @Test
    fun `under that type id neither a second one is written nor a null`() {
        val type = jacksonTypeRef<List<Res<Tender>>>()
        val written = mapper.writerFor(type).writeValueAsString(listOf(Done(Tender(Card("4")))))
        written.assert().isEqualTo("""[{"kind":"done","number":"4"}]""")
        assertThrows<DatabindException> { mapper.readValue(written, type) }.message.assert().contains("type id")
        assertThrows<DatabindException> {
            mapper.writerFor(jacksonTypeRef<List<Res<MaybeBox>>>()).writeValueAsString(listOf(Done(MaybeBox(null))))
        }.message.assert().contains("beside which its type id cannot be written")
    }

    // Which `@JsonCreator` is asked.

    @JvmInline
    value class Reversed<T>(val all: List<T>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun <T> of(all: List<T>): Reversed<T> = Reversed(all.reversed())
        }
    }

    /** Its creator's parameter is of a type of the creator's own. */
    @JvmInline
    value class ByOwnType<T>(val all: List<T>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun <U> of(all: List<U>): ByOwnType<U> = ByOwnType(all.reversed())
        }
    }

    @JvmInline
    value class ByOwnBounds<T>(val all: Array<Map<String, T>>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun <U> of(all: Array<Map<String, U>>): ByOwnBounds<U> = ByOwnBounds(all.reversedArray())
        }
    }

    /** Neither of two is the one to ask, and each would give another value than the constructor. */
    @JvmInline
    value class ByTwo(val all: List<Item>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun ofList(all: List<Item>): ByTwo = ByTwo(all + Item("list"))

            @JvmStatic
            @JsonCreator
            fun ofSet(all: Set<Item>): ByTwo = ByTwo(all.toList() + Item("set"))
        }
    }

    @JvmInline
    value class ByOneOfTwo(val all: List<Item>) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun ofList(all: List<Item>): ByOneOfTwo = ByOneOfTwo(all + Item("list"))

            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DISABLED)
            fun ofSet(all: Set<Item>): ByOneOfTwo = ByOneOfTwo(all.toList() + Item("set"))
        }
    }

    /** Its creator is a constructor beside the primary one. */
    @JvmInline
    value class Csv(val text: String) {
        @JsonCreator
        constructor(parts: List<String>) : this(parts.joinToString(","))

        @JsonValue
        fun json(): List<String> = text.split(',')
    }

    @Test
    fun `the one creator of a value class is asked, whose type parameter is the class's`() {
        mapper.readValue<List<Reversed<Item>>>("""[[{"sku":"a"},{"sku":"b"}]]""").assert()
            .isEqualTo(listOf(Reversed(listOf(Item("b"), Item("a")))))
        mapper.readValue<ByOneOfTwo>("""[{"sku":"a"}]""").assert()
            .isEqualTo(ByOneOfTwo(listOf(Item("a"), Item("list"))))
        mapper.writeValueAsString(Csv("a,b")).assert().isEqualTo("""["a","b"]""")
        mapper.readValue<Csv>("""["a","b"]""").assert().isEqualTo(Csv("a,b"))
    }

    @Test
    fun `no creator is asked that takes a type of its own, nor either of two`() {
        mapper.readValue<List<ByOwnType<Item>>>("""[[{"sku":"a"},{"sku":"b"}]]""").assert()
            .isEqualTo(listOf(ByOwnType(listOf(Item("a"), Item("b")))))
        mapper.readValue<List<ByOwnBounds<Item>>>("""[[{"k":{"sku":"a"}},{"k":{"sku":"b"}}]]""").single().all.toList()
            .assert().isEqualTo(listOf(mapOf("k" to Item("a")), mapOf("k" to Item("b"))))
        mapper.readValue<ByTwo>("""[{"sku":"a"}]""").assert().isEqualTo(ByTwo(listOf(Item("a"))))
    }

    private companion object {
        val mapper = WowJson.mapper
    }
}
