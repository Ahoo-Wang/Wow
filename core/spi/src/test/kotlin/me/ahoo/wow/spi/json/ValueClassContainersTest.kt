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
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.module.kotlin.jacksonTypeRef
import tools.jackson.module.kotlin.readValue
import java.util.Optional

/**
 * A value class that is itself a collection or a map (`value class Lines(val all: List<Line>) : List<Line> by all`),
 * which Jackson asks for by another way than any other class (#11049): it is written as the one it holds and reads back
 * as itself, wherever it is held, and one that contains anything else than it holds is refused as it is written. Beside
 * these stand the two shapes that no JSON tells: a subtype that holds `null`, and one that holds itself.
 */
class ValueClassContainersTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment

    @JsonTypeName("card")
    data class Card(val number: String? = null) : Payment

    data class Item(val sku: String)

    @JvmInline
    value class Items(val all: List<Item>) : List<Item> by all

    @JvmInline
    value class Payments(val all: List<Payment>) : List<Payment> by all

    @JvmInline
    value class PaymentSet(val all: Set<Payment>) : Set<Payment> by all

    @JvmInline
    value class PaymentCollection(val all: Collection<Payment>) : Collection<Payment> by all

    @JvmInline
    value class PaymentMap(val all: Map<String, Payment>) : Map<String, Payment> by all

    @JvmInline
    value class Each<T>(val all: List<T>) : List<T> by all

    @JvmInline
    value class OverPayments(val payments: Payments)

    /** Made by its author's own function, which takes what it holds. */
    @JvmInline
    value class Sorted private constructor(val all: List<String>) : List<String> by all {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(all: List<String>): Sorted = Sorted(all.sorted())
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Medium

    @JvmInline
    @JsonTypeName("items")
    value class ItemsMedium(val items: List<Item>) : Medium, List<Item> by items

    /** Equal by what its fields hold: no data class, for the reason [ValueClassesTest.Holder] gives. */
    class OfItems(val v: Items) : ValueClassesTest.Holder()
    class OfPayments(val v: Payments) : ValueClassesTest.Holder()
    class OfPaymentSet(val v: PaymentSet) : ValueClassesTest.Holder()
    class OfPaymentCollection(val v: PaymentCollection) : ValueClassesTest.Holder()
    class OfPaymentMap(val v: PaymentMap) : ValueClassesTest.Holder()
    class OfNullable(val v: Payments?) : ValueClassesTest.Holder()
    class OfList(val v: List<Payments>) : ValueClassesTest.Holder()
    class OfMap(val v: Map<String, PaymentMap>) : ValueClassesTest.Holder()
    class OfOptional(val v: Optional<Payments>) : ValueClassesTest.Holder()
    class OfEach(val v: List<Each<Payment>>) : ValueClassesTest.Holder()
    class OfOver(val v: OverPayments) : ValueClassesTest.Holder()
    class OfSorted(val v: Sorted) : ValueClassesTest.Holder()
    class OfMediums(val v: Medium, val l: List<Medium>) : ValueClassesTest.Holder()
    class OfPlainList(val v: List<Payment>) : ValueClassesTest.Holder()
    class OfBody : ValueClassesTest.Holder() {
        var v: Payments = Payments(emptyList())
    }

    private class Trip(val name: String, val value: Any, val type: JavaType, val json: String)

    private inline fun <reified T : Any> trip(name: String, value: T, json: String) =
        Trip(name, value, mapper.constructType(jacksonTypeRef<T>().type), json)

    private val card = Card("4111")
    private val cardJson = """{"type":"card","number":"4111"}"""
    private val payments = Payments(listOf(card))

    @TestFactory
    fun `a value class that is itself a collection or a map reads back as itself, wherever it is held`() = listOf(
        trip("a list", OfItems(Items(listOf(Item("s")))), """{"v":[{"sku":"s"}]}"""),
        trip("a list of a polymorphic type", OfPayments(payments), """{"v":[$cardJson]}"""),
        trip("an empty list", OfPayments(Payments(emptyList())), """{"v":[]}"""),
        trip("a set", OfPaymentSet(PaymentSet(setOf(card))), """{"v":[$cardJson]}"""),
        trip("a collection", OfPaymentCollection(PaymentCollection(listOf(card))), """{"v":[$cardJson]}"""),
        trip("a map", OfPaymentMap(PaymentMap(mapOf("a" to card))), """{"v":{"a":$cardJson}}"""),
        trip("nullable", OfNullable(payments), """{"v":[$cardJson]}"""),
        trip("nullable, null", OfNullable(null), """{"v":null}"""),
        trip("a list's element", OfList(listOf(payments)), """{"v":[[$cardJson]]}"""),
        trip("a map's value", OfMap(mapOf("k" to PaymentMap(mapOf("a" to card)))), """{"v":{"k":{"a":$cardJson}}}"""),
        trip("an Optional's value", OfOptional(Optional.of(payments)), """{"v":[$cardJson]}"""),
        trip("a generic one, boxed", OfEach(listOf(Each(listOf(card)))), """{"v":[[$cardJson]]}"""),
        trip("held by a value class", OfOver(OverPayments(payments)), """{"v":[$cardJson]}"""),
        trip("made by a @JsonCreator", OfSorted(Sorted.of(listOf("b", "a"))), """{"v":["a","b"]}"""),
        trip("assigned in a class's body", OfBody().also { it.v = payments }, """{"v":[$cardJson]}"""),
        trip("the value itself", payments, "[$cardJson]"),
        trip(
            "a subtype",
            OfMediums(ItemsMedium(listOf(Item("s"))), listOf(ItemsMedium(listOf(Item("s"))))),
            """{"v":["items",[{"sku":"s"}]],"l":[["items",[{"sku":"s"}]]]}""",
        ),
    ).map { trip ->
        DynamicTest.dynamicTest(trip.name) {
            val written = mapper.writeValueAsString(trip.value)
            mapper.readValue<Any>(written, trip.type).assert().describedAs("read back from $written")
                .isEqualTo(trip.value)
            mapper.readTree(written).assert().isEqualTo(mapper.readTree(trip.json))
        }
    }

    @Test
    fun `where a list is declared, one is written as the list it is`() {
        mapper.writeValueAsString(OfPlainList(payments)).assert().isEqualTo("""{"v":[$cardJson]}""")
        mapper.readValue<OfPlainList>("""{"v":[$cardJson]}""").assert().isEqualTo(OfPlainList(listOf(card)))
    }

    // One that contains something else than it holds.

    /** A collection written by hand, of what [shown] gives. */
    interface Shown<T> : Collection<T> {
        fun shown(): List<T>
        override val size: Int get() = shown().size
        override fun isEmpty() = shown().isEmpty()
        override fun iterator() = shown().iterator()
        override fun containsAll(elements: Collection<T>) = shown().containsAll(elements)
        override fun contains(element: T) = element in shown()
    }

    /** A map written by hand, of what [shown] gives. */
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
    value class Evens(val all: List<Int>) : Shown<Int> {
        override fun shown() = all.filter { it % 2 == 0 }
    }

    @JvmInline
    value class Padded(val all: List<Int>) : Shown<Int> {
        override fun shown() = all + 0
    }

    @JvmInline
    value class Doubled(val all: Map<String, Int>) : ShownMap<Int> {
        override fun shown() = all.mapValues { it.value * 2 }
    }

    @JvmInline
    value class OrEmpty(val all: List<Int>?) : Shown<Int> {
        override fun shown() = all.orEmpty()
    }

    @JvmInline
    value class MapOrEmpty(val all: Map<String, Int>?) : ShownMap<Int> {
        override fun shown() = all.orEmpty()
    }

    class OfEvens(val v: Evens)

    @Test
    fun `one that contains something else than it holds is refused as it is written, never written as either`() {
        listOf(
            OfEvens(Evens(listOf(1, 2, 3))),
            Evens(listOf(1, 2)),
            Padded(listOf(1)),
            Doubled(mapOf("a" to 1)),
            OrEmpty(null),
            MapOrEmpty(null),
        ).forEach { value ->
            assertThrows<DatabindException>(value.toString()) { mapper.writeValueAsString(value) }.message.assert()
                .contains("Implement the interface by delegation")
        }
        // The same class, where it does contain what it holds.
        mapper.readValue<Evens>(mapper.writeValueAsString(Evens(listOf(2, 4)))).assert().isEqualTo(Evens(listOf(2, 4)))
        mapper.readValue<OrEmpty>(mapper.writeValueAsString(OrEmpty(listOf(1)))).assert().isEqualTo(OrEmpty(listOf(1)))
    }

    // One that Jackson is left to write as what it contains, and refuses to read.

    @JvmInline
    value class Words(val text: String) : Shown<String> {
        override fun shown() = text.split(' ')
    }

    @JvmInline
    value class ByName(val all: List<Pair<String, Int>>) : ShownMap<Int> {
        override fun shown() = all.toMap()
    }

    @JvmInline
    value class Joined(val all: List<String>) : List<String> by all {
        @JsonValue
        fun json(): String = all.joinToString()
    }

    @Test
    fun `one that holds no value of its kind, or has a function of its own, is never read as another`() {
        mapper.writeValueAsString(Words("a b")).assert().isEqualTo("""["a","b"]""")
        assertThrows<InvalidDefinitionException> { mapper.readValue<Words>("""["a","b"]""") }
        mapper.writeValueAsString(ByName(listOf("a" to 1))).assert().isEqualTo("""{"a":1}""")
        assertThrows<InvalidDefinitionException> { mapper.readValue<ByName>("""{"a":1}""") }
        mapper.writeValueAsString(Joined(listOf("a", "b"))).assert().isEqualTo("""["a","b"]""")
    }

    // A subtype that holds null.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Outcome<out T>

    @JvmInline
    @JsonTypeName("ok")
    value class Ok<T>(val value: T) : Outcome<T>

    data class OfOutcome(val v: Outcome<Item?>?)

    @Test
    fun `a subtype that holds null is refused as it is written, not written as null without its type id`() {
        assertThrows<DatabindException> { mapper.writeValueAsString(OfOutcome(Ok(null))) }.message.assert()
            .contains("beside which its type id cannot be written")
        mapper.readValue<OfOutcome>(mapper.writeValueAsString(OfOutcome(Ok(Item("s"))))).assert()
            .isEqualTo(OfOutcome(Ok(Item("s"))))
        mapper.readValue<OfOutcome>(mapper.writeValueAsString(OfOutcome(null))).assert().isEqualTo(OfOutcome(null))
    }

    // One that holds itself.

    @JvmInline
    value class Next(val next: Optional<Next>)

    @JvmInline
    value class Tree(val children: List<Tree>)

    data class OfNext(val v: List<Next>)
    data class OfNextKeys(val v: Map<Next, Int>)
    data class OfTree(val v: Tree, val l: List<Tree>)

    @Test
    fun `the fingerprint of one that holds itself is told, and does not end the stack`() {
        // An Optional, whose value is such an Optional: the one a level up.
        StateJson.shape(OfNext::class.java).assert().isEqualTo("{v:java.util.List<java.util.Optional<^1>>}")
        // A key is written by its class alone, which a visitor is asked of. Told again of the same mapper: the mark of
        // what a visitor is within is taken back.
        val byKey = "{v:java.util.Map<${Next::class.java.name},java.lang.Integer>}"
        StateJson.shape(OfNextKeys::class.java).assert().isEqualTo(byKey)
        StateJson.shape(OfNextKeys::class.java).assert().isEqualTo(byKey)
        StateJson.fingerprint(OfTree::class.java).assert().hasSize(16)
        val tree = Tree(listOf(Tree(emptyList()), Tree(listOf(Tree(emptyList())))))
        mapper.readValue<OfTree>(mapper.writeValueAsString(OfTree(tree, listOf(tree)))).assert()
            .isEqualTo(OfTree(tree, listOf(tree)))
    }

    // One held directly by another is held by the JVM as what it holds: nothing of its own is asked.

    @JvmInline
    value class Code(val text: String) {
        init {
            require(text.isNotEmpty()) { "a code has a text" }
        }

        @JsonValue
        fun json(): String = "c-$text"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): Code = Code(json.removePrefix("c-"))
        }
    }

    @JvmInline
    value class Outer(val code: Code)

    data class OfOuter(val v: Outer, val l: List<Outer>, val c: Code)

    @Test
    fun `one held directly by another is written and read as what it holds, none of its own functions asked`() {
        val value = OfOuter(Outer(Code("d")), listOf(Outer(Code("d"))), Code("d"))
        val written = mapper.writeValueAsString(value)
        written.assert().isEqualTo("""{"v":"d","l":["d"],"c":"c-d"}""")
        mapper.readValue<OfOuter>(written).assert().isEqualTo(value)
        mapper.readValue<OfOuter>("""{"v":"","l":[],"c":"c-d"}""").v.code.text.assert().isEmpty()
    }

    private companion object {
        val mapper = WowJson.mapper
    }
}
