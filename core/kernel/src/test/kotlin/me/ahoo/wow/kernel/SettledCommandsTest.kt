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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.spi.json.CommandBodyJson
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.Optional

/** Which commands built in process are read back from their JSON before they are decided ([SettledCommands], #10418). */
class SettledCommandsTest {
    @JvmInline
    value class Amount(val value: BigDecimal)

    data class Line(val price: BigDecimal, val name: String = "line")

    class Order(
        val lines: List<Line>,
        val rates: Set<BigDecimal>,
        val byName: Map<String, Line>,
        val steps: Array<BigDecimal>,
        val counts: IntArray,
        val limit: Optional<BigDecimal>,
        val range: Pair<BigDecimal, Int>,
        val amount: Amount,
        val untyped: Any?,
        val none: BigDecimal?,
    )

    class Counted(val price: BigDecimal) {
        val label: String by lazy { "price $price" }
        val double: BigDecimal = price.add(price)
    }

    /** Its items refer back to it, which its JSON leaves out and its constructor sets again. */
    class Basket(val items: List<Item>) {
        init {
            items.forEach { it.basket = this }
        }
    }

    class Item(val price: BigDecimal) {
        @JsonIgnore
        var basket: Basket? = null
    }

    /** Holds a private back-reference with no annotation, which JSON does not write and its constructor sets again. */
    class PrivateParent(val child: PrivateChild, val total: BigDecimal) {
        init {
            child.attach(this)
        }
    }

    class PrivateChild(val price: BigDecimal) {
        private var parent: PrivateParent? = null

        fun attach(owner: PrivateParent) {
            parent = owner
        }

        fun owner(): PrivateParent? = parent
    }

    data class Noted(val price: BigDecimal, val note: String? = null)

    class SharedDrop(
        val first: Noted,
        @get:JsonIgnoreProperties("note")
        val second: Noted,
    )

    class SharedKept(val first: Noted, val second: Noted)

    class Untyped(val price: BigDecimal, val value: Any?)

    class NormalizedPrice(val price: BigDecimal) {
        @get:JsonIgnore
        val normalized: BigDecimal = price.stripTrailingZeros()
    }

    class ReserveWithIterable(val price: BigDecimal, val tags: Iterable<String>)

    class Limited(@param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) private val limit: BigDecimal) {
        fun told(): String = "limit $limit"
    }

    class Secret(
        val price: BigDecimal,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String,
        @get:JsonIgnore val source: String? = null,
    )

    /** Its JSON does not read back: nothing names the class of [party]. */
    class Addressed(val price: BigDecimal, val party: Party)
    interface Party
    data class Person(val name: String) : Party

    /** Its JSON is never written: it holds itself. */
    class Endless(val price: BigDecimal) {
        val self: Endless get() = this
        var next: Endless? = this
    }

    private val codec = EventCodec()

    private fun <C : Any> command(body: C) =
        Command("c", "r", AggregateType("shop", "order").ref("t", "o-1"), body, headers = mapOf("h" to "v"))

    /** [body] as it is decided, read back from its JSON. */
    private fun <C : Any> settled(body: C): C {
        val command = command(body)
        val settled = codec.settledCommand(command)
        settled.assert().isNotSameAs(command)
        settled.id.assert().isEqualTo(command.id)
        settled.ref.assert().isEqualTo(command.ref)
        settled.headers.assert().isEqualTo(command.headers)
        settled.body.javaClass.assert().isEqualTo(body.javaClass)
        @Suppress("UNCHECKED_CAST")
        return settled.body as C
    }

    private fun decidedAsBuilt(body: Any) {
        val command = command(body)
        codec.settledCommand(command).assert().describedAs(body.javaClass.simpleName).isSameAs(command)
    }

    private fun order(price: BigDecimal, untyped: Any? = price) = Order(
        lines = listOf(Line(BigDecimal.ONE), Line(price)),
        rates = linkedSetOf(BigDecimal("2.50"), price),
        byName = linkedMapOf("zeta" to Line(price), "a" to Line(BigDecimal.TEN)),
        steps = arrayOf(price),
        counts = intArrayOf(1, 2),
        limit = Optional.of(price),
        range = price to 1,
        amount = Amount(price),
        untyped = untyped,
        none = null,
    )

    @Test
    fun `a decimal of negative scale should be settled wherever a command holds it`() {
        val order = settled(order(E3))
        order.lines.assert().containsExactly(Line(BigDecimal.ONE), Line(THOUSAND))
        order.rates.assert().containsExactly(BigDecimal("2.50"), THOUSAND)
        order.byName.toList().assert().containsExactly("zeta" to Line(THOUSAND), "a" to Line(BigDecimal.TEN))
        order.steps.toList().assert().containsExactly(THOUSAND)
        order.counts.toList().assert().containsExactly(1, 2)
        order.limit.assert().isEqualTo(Optional.of(THOUSAND))
        order.range.assert().isEqualTo(THOUSAND to 1)
        order.amount.assert().isEqualTo(Amount(THOUSAND))
        // Nothing says a decimal is meant, so it is the integer a request's body gives.
        order.untyped.assert().isEqualTo(1000)
        order.none.assert().isNull()
        decidedAsBuilt(order(THOUSAND))
    }

    @Test
    fun `what a command computes should be computed again, and what refers back to it do so again`() {
        val counted = settled(Counted(E3).also { it.label })
        counted.label.assert().isEqualTo("price 1000")
        counted.double.assert().isEqualTo(BigDecimal("2000"))
        val basket = settled(Basket(listOf(Item(BigDecimal.ONE), Item(E3))))
        basket.items.last().price.assert().isEqualTo(THOUSAND)
        basket.items.last().basket.assert().isSameAs(basket)
        val parent = settled(PrivateParent(PrivateChild(BigDecimal.ONE), E3))
        parent.total.assert().isEqualTo(THOUSAND)
        parent.child.price.assert().isEqualTo(BigDecimal.ONE)
        parent.child.owner().assert().isSameAs(parent)
    }

    @Test
    fun `a shared instance in two members should check each read copy`() {
        val shared = Noted(E3, "keep")
        val raw = codec.mapper.readValue(CommandBodyJson.text(SharedDrop(shared, shared)), SharedDrop::class.java)
        raw.first.note.assert().isEqualTo("keep")
        raw.second.note.assert().isNull()
        // Second member ignores `note`: must not pass by reusing the first member's identity match.
        decidedAsBuilt(SharedDrop(shared, shared))
        val kept = settled(SharedKept(shared, shared))
        kept.first.assert().isEqualTo(Noted(THOUSAND, "keep"))
        kept.second.assert().isEqualTo(Noted(THOUSAND, "keep"))
    }

    @Test
    fun `a write-only value should be settled as any other, and never lost`() {
        settled(Secret(E3, "1234")).pin.assert().isEqualTo("1234")
        settled(Limited(E3)).told().assert().isEqualTo("limit 1000")
        decidedAsBuilt(Limited(THOUSAND))
    }

    @Test
    fun `a command its JSON does not give back whole should be decided as it was built`() {
        decidedAsBuilt(Secret(E3, "1234", source = "import"))
        val time = Instant.EPOCH
        for (value in listOf(time, Line(BigDecimal.ONE), setOf(1), 5L, 1.5, 'c', listOf(time), mapOf(1 to "a"))) {
            decidedAsBuilt(Untyped(E3, value))
        }
        for (kept in listOf(null, 5, BigDecimal.ONE, "text", true, listOf(1, "a"), mapOf("a" to listOf(E3)))) {
            settled(Untyped(E3, kept)).price.assert().isEqualTo(THOUSAND)
        }
        settled(NormalizedPrice(E3)).price.assert().isEqualTo(THOUSAND)

        // Settling a negative-scale command beside a one-shot Iterable must not drain its iterator.
        val once = listOf("a", "b").iterator()
        decidedAsBuilt(ReserveWithIterable(E3, Iterable { once }))
        once.asSequence().toList().assert().containsExactly("a", "b")
    }

    @Test
    fun `a command whose JSON is not written or not read should be decided as it was built`() {
        decidedAsBuilt(Addressed(E3, Person("alice")))
        decidedAsBuilt(Endless(E3))
        // No store holds its digits: the event it decides is refused, not the look at it.
        decidedAsBuilt(Untyped(BigDecimal("1E+200000"), null))
    }

    private companion object {
        val E3 = BigDecimal("1E+3")
        val THOUSAND = BigDecimal("1000")
    }
}
