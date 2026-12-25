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

package me.ahoo.wow.kernel

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.util.StdConverter
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

private typealias FiveLevels<T> = NegativeScalesTest.Level<
    NegativeScalesTest.Level<NegativeScalesTest.Level<NegativeScalesTest.Level<NegativeScalesTest.Level<T>>>>,
    >

/** Wherever Wow's JSON writes a decimal of negative scale that it reads back, [NegativeScales] finds it (#10418). */
class NegativeScalesTest {
    @JvmInline
    value class Money(val amount: BigDecimal)

    @JvmInline
    value class Hidden(private val amount: BigDecimal)

    @JvmInline
    value class Name(val text: String)

    data class Plain(val price: BigDecimal)
    data class Direct(val note: String, val price: BigDecimal?)
    data class InValueClass(val price: Money)
    data class InMaybeValueClass(val price: Money?)
    data class InHidden(val price: Hidden, val maybe: Hidden?)
    data class InList(val lines: List<Plain>)
    data class InArray(val prices: Array<BigDecimal>) {
        override fun equals(other: Any?): Boolean = other is InArray && prices.contentEquals(other.prices)
        override fun hashCode(): Int = prices.contentHashCode()
    }
    data class InMap(val rates: Map<String, Map<String, Money>>)
    data class InPair(val pair: Pair<String, Plain?>)
    data class AsNumber(val number: Number)
    data class AsAny(val anything: Any?)
    data class AsAnything(val anything: Map<String, Any?>)
    data class Renamed(@get:JsonProperty("p") @param:JsonProperty("p") val price: BigDecimal)
    data class Unwrapped(@get:JsonUnwrapped val plain: Plain)
    data class Tree(val price: BigDecimal?, val children: List<Tree> = emptyList())
    data class NetAndGross(val net: Plain, val gross: Plain)
    data class TwoLists(val a: List<BigDecimal>, val b: List<BigDecimal>)
    data class LinesAndTotal(val lines: List<Plain>, val total: Plain)
    data class Node(val left: Node? = null, val right: Node? = null, val value: BigDecimal? = null)

    /** Two classes that hold each other: whichever is looked at first, the other is met within it. */
    data class Folder(val parent: Folder? = null, val files: List<File> = emptyList(), val last: File? = null)
    data class File(val folder: Folder? = null, val copyOf: File? = null, val size: BigDecimal? = null)

    /** Each level holds the next one eight times: 2^30 ways lead to the last. */
    data class Level<T>(val a: T, val b: T, val c: T, val d: T, val e: T, val f: T, val g: T, val h: T)
    data class Deep(val top: FiveLevels<FiveLevels<Name>>?)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"), JsonSubTypes.Type(Cash::class, name = "cash"))
    sealed interface Payment
    data class Card(val number: String) : Payment
    data class Cash(val amount: BigDecimal) : Payment
    data class Polymorphic(val payment: Payment)

    class Extra {
        @get:JsonAnyGetter
        val more: MutableMap<String, Any?> = LinkedHashMap()
    }

    class AsValue(@get:JsonValue val amount: BigDecimal)

    class Doubling : StdConverter<Long, BigDecimal>() {
        override fun convert(value: Long): BigDecimal = BigDecimal.valueOf(value).scaleByPowerOfTen(1)
    }

    data class Converted(@get:JsonSerialize(converter = Doubling::class) val tens: Long)

    @JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator::class, property = "id")
    class Identified(val id: String, val price: BigDecimal)

    class Mutable {
        lateinit var name: String
        var total: BigDecimal = BigDecimal.ZERO
        private val held = ArrayList<Plain>()
        val lines: List<Plain> get() = held
        val doubled: BigDecimal get() = total.add(total)

        @get:JsonIgnore
        var ignored: BigDecimal = E3
    }

    data class NoDecimal(val id: String, val at: Instant, val names: List<Name>, val ref: AggregateRef?, val n: Double)
    data class Computed(val units: Int) {
        val price: BigDecimal get() = BigDecimal.valueOf(units.toLong(), -3)
    }

    private val scales = NegativeScales(StateJson.mapper)

    private fun found(value: Any): Boolean = scales.isIn(value)

    @Test
    fun `a decimal of negative scale should be found wherever JSON writes one it reads back`() {
        val held = listOf<(BigDecimal) -> Any>(
            { Direct("note", it) },
            { InValueClass(Money(it)) },
            { InMaybeValueClass(Money(it)) },
            { InHidden(Hidden(BigDecimal.ONE), Hidden(it)) },
            { InHidden(Hidden(it), null) },
            { InList(listOf(Plain(BigDecimal.ONE), Plain(it))) },
            { InArray(arrayOf(it)) },
            { InMap(mapOf("a" to mapOf("b" to Money(it)))) },
            { InPair("a" to Plain(it)) },
            { AsNumber(it) },
            { AsAny(it) },
            { AsAny(listOf(Plain(it))) },
            { AsAnything(mapOf("a" to listOf(1, mapOf("b" to it)))) },
            { Renamed(it) },
            { Unwrapped(Plain(it)) },
            { Tree(null, listOf(Tree(null, listOf(Tree(it))))) },
            { Polymorphic(Cash(it)) },
            { value -> Extra().apply { more["a"] = value } },
            { AsValue(it) },
            { Identified("id", it) },
            { value -> Mutable().apply { total = value }.also { it.name = "named" } },
        )
        held.forEachIndexed { index, of ->
            val value = of(E3)
            found(value).assert().describedAs("$index: ${value.javaClass.simpleName} of 1E+3").isTrue()
            val whole = of(BigDecimal("1000"))
            found(whole).assert().describedAs("$index: ${whole.javaClass.simpleName} of 1000").isFalse()
            found(of(BigDecimal("2.50"))).assert().isFalse()
        }
    }

    @Test
    fun `a decimal should be found in each member of a type its class holds more than once`() {
        val clean = Plain(BigDecimal.ONE)
        val held = listOf<(BigDecimal) -> Any>(
            { NetAndGross(clean, Plain(it)) },
            { NetAndGross(Plain(it), clean) },
            { TwoLists(emptyList(), listOf(it)) },
            { TwoLists(listOf(it), emptyList()) },
            { LinesAndTotal(emptyList(), Plain(it)) },
            { LinesAndTotal(listOf(clean, Plain(it)), clean) },
        )
        held.forEachIndexed { index, of ->
            found(of(E3)).assert().describedAs("$index: ${of(E3)}").isTrue()
            found(of(BigDecimal("1000"))).assert().describedAs("$index").isFalse()
        }
    }

    @Test
    fun `a decimal should be found wherever a type that holds itself has it`() {
        val held = listOf<(BigDecimal) -> Any>(
            { Node(value = it) },
            { Node(left = Node(value = it)) },
            { Node(right = Node(value = it)) },
            { Node(left = Node(right = Node(left = Node(value = it)))) },
            { Node(left = Node(value = BigDecimal.ONE), right = Node(left = Node(right = Node(value = it)))) },
            { Folder(last = File(size = it)) },
            { Folder(files = listOf(File(), File(copyOf = File(size = it)))) },
            { Folder(parent = Folder(last = File(folder = Folder(files = listOf(File(size = it)))))) },
            { File(copyOf = File(folder = Folder(parent = Folder(last = File(size = it))))) },
        )
        held.forEachIndexed { index, of ->
            // Each by a probe of its own: what is told of a class does not rest on the one asked before it.
            NegativeScales(StateJson.mapper).isIn(of(E3)).assert().describedAs("$index: ${of(E3)}").isTrue()
            NegativeScales(StateJson.mapper).isIn(of(BigDecimal("1000"))).assert().describedAs("$index").isFalse()
        }
    }

    @Test
    fun `a type reached in many ways should be looked at once for each member`() {
        assertTimeoutPreemptively(Duration.ofSeconds(20)) { found(Deep(null)).assert().isFalse() }
    }

    @Test
    fun `what its writer makes a decimal should be found`() {
        found(Converted(3)).assert().isTrue()
    }

    @Test
    fun `a decimal nothing reads back should not be looked at`() {
        // Its getter alone writes it, and every read computes it again: settled on it, a state would be settled anew by
        // every commit.
        found(Computed(1)).assert().isFalse()
        found(Mutable().apply { name = "named" }).assert().isFalse()
        found(NoDecimal("id", Instant.EPOCH, listOf(Name("a")), AggregateType("a", "b").ref("t", "i"), 1.0E300))
            .assert().isFalse()
        found(Polymorphic(Card("1"))).assert().isFalse()
        // A tree's number may be a double's: it keeps its form.
        found(AsAny(StateJson.mapper.readTree("""{"a":1E+3}"""))).assert().isFalse()
    }

    @Test
    fun `a value that cannot be written should hold none, whatever it met first`() {
        found(Mutable()).assert().isFalse()
    }

    private companion object {
        val E3 = BigDecimal("1E+3")
    }
}
