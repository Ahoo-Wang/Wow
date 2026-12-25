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

package me.ahoo.wow.test

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * A map's keys come back from PostgreSQL's `jsonb` in an order of its own (#10418), so a specification reads its events
 * and its state back in that order: one whose sourcing or decision goes by the order a map was written in fails, and
 * one that goes by the keys passes.
 */
class MapOrderSpecTest {
    data class Label(val labels: Map<String, String>)
    data class Labelled(val labels: Map<String, String>)
    data class Put(val name: String, val value: String)
    data class Added(val name: String, val value: String)
    data class Choose(val by: String)
    data class Chosen(val name: String)
    class Mark
    class Marked

    class Shelf {
        var labels: MutableMap<String, String> = LinkedHashMap()
        var first = ""
        var chosen = ""
        var total: BigDecimal = BigDecimal.ZERO
    }

    /** A shelf whose [Labelled] and [Marked] are sourced by the functions given. */
    private fun model(
        labelled: Shelf.(Labelled) -> Unit = { labels.putAll(it.labels) },
        marked: Shelf.() -> Unit = {},
    ): AggregateModel<Shelf> = aggregate("store", "shelf") {
        initial { Shelf() }
        decide<Label>(Creation.ALLOWED) { _, body -> Decision.events(Labelled(body.labels)) }
        decide<Put>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.name, body.value)) }
        decide<Choose> { state, body ->
            Decision.events(Chosen(if (body.by == "order") state.labels.keys.first() else state.labels.keys.min()))
        }
        decide<Mark> { _, _ -> Decision.events(Marked()) }
        evolve<Labelled> { labelled(it) }
        evolve<Added> { labels[it.name] = it.value }
        evolve<Chosen> { chosen = it.name }
        evolve<Marked> { marked() }
    }

    private val rebuilt = "Rebuilt from its log once the clock had moved on, the state is not the one the command left"

    @Test
    fun `a sourcing function that goes by the order of its event's map should fail, naming the way out`() {
        val ordered = model(labelled = { first = it.labels.keys.first() })
        assertThrownBy<AssertionError> {
            aggregateSpec(ordered) {
                whenCommand(Label(linkedMapOf("zeta" to "1", "a" to "2"))) { expectEventTypes(Labelled::class) }
            }
        }.hasMessageStartingWith("Label (command-2): $rebuilt")
            .hasMessageContaining("first: expected \"zeta\"")
            .hasMessageContaining("A map's keys come back in another order")
    }

    @Test
    fun `a sourcing function that goes by the order of its state's map should fail`() {
        val ordered = model(marked = { first = labels.keys.first() })
        assertThrownBy<AssertionError> {
            aggregateSpec(ordered) {
                given(Added("zeta", "1"))
                given(Added("a", "2"))
                whenCommand(Mark()) { expectEventTypes(Marked::class) }
            }
        }.hasMessageContaining(rebuilt).hasMessageContaining("first: expected \"a\", was \"zeta\"")
    }

    @Test
    fun `a decision that goes by the order its state's map was filled in should fail`() {
        assertThrownBy<AssertionError> {
            aggregateSpec(model()) {
                whenCommand(Put("zeta", "1")) { expectEventTypes(Added::class) }
                whenCommand(Put("a", "2")) { expectEventTypes(Added::class) }
                whenCommand(Choose(by = "order")) { expectEvents(Chosen("zeta")) }
            }
        }.hasMessageContaining("Choose")
    }

    @Test
    fun `a decision that goes by the order of a given state's map should fail`() {
        assertThrownBy<AssertionError> {
            aggregateSpec(model()) {
                givenState { labels = linkedMapOf("zeta" to "1", "a" to "2") }
                whenCommand(Choose(by = "order")) { expectEvents(Chosen("zeta")) }
            }
        }.hasMessageContaining("Choose")
    }

    @Test
    fun `a decision after a given state's later streams should read them in that order too`() {
        assertThrownBy<AssertionError> {
            aggregateSpec(model()) {
                givenState { labels = linkedMapOf("zeta" to "1") }
                whenCommand(Put("a", "2")) { expectEventTypes(Added::class) }
                whenCommand(Choose(by = "order")) { expectEvents(Chosen("zeta")) }
            }
        }.hasMessageContaining("Choose")
    }

    @Test
    fun `a specification that goes by the keys should pass, whatever order they were written in`() =
        aggregateSpec(model()) {
            whenCommand(Label(linkedMapOf("zeta" to "1", "a" to "2"))) {
                expectState { labels.assert().isEqualTo(mapOf("a" to "2", "zeta" to "1")) }
                expectVersion(1)
            }
            fork("given") { given(Added("mid", "3")) }
            whenCommand(Put("mid", "3")) { expectState { labels["mid"].assert().isEqualTo("3") } }
            whenCommand(Choose(by = "name")) {
                expectEvents(Chosen("a"))
                expectVersion(3)
            }
            whenCommand(Mark(), requestId = "again") { expectEventTypes(Marked::class) }
            // Decided once: what the specification reads back keeps the aggregate's recent requests.
            whenCommand(Mark(), requestId = "again") {
                outcome.assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
                attempts.assert().isEqualTo(0)
            }
        }

    @Test
    fun `a given state's map should be read by its keys, and its streams continue from its version`() =
        aggregateSpec(model()) {
            givenState(version = 7) { labels = linkedMapOf("zeta" to "1", "a" to "2") }
            whenCommand(Choose(by = "name")) {
                expectEvents(Chosen("a"))
                expectVersion(8)
                expectState { labels.assert().isEqualTo(mapOf("a" to "2", "zeta" to "1")) }
            }
        }

    /** A state its JSON does not hold whole: a list behind a getter alone, which Jackson does not fill. */
    class Basket {
        private val held = ArrayList<String>()
        val names: List<String> get() = held.toList()
        fun add(name: String) {
            held += name
        }
    }

    @Test
    fun `a state its snapshot does not hold should be decided on as its log rebuilds it, as a node does`() {
        val basket = aggregate<Basket>("store", "basket") {
            initial { Basket() }
            decide<Put>(Creation.ALLOWED) { state, body ->
                if (body.name in state.names) Decision.NoOp else Decision.events(Added(body.name, body.value))
            }
            evolve<Added> { add(it.name) }
        }
        aggregateSpec(basket) {
            whenCommand(Put("a", "1")) { expectEventTypes(Added::class) }
            whenCommand(Put("a", "1")) { expectUnchanged() }
        }
    }

    class Tray {
        var items: MutableList<String> = ArrayList()
    }

    /** A state that keeps one mutable object in two members: two objects, once read back from its JSON. */
    class Counter {
        var trays: MutableList<Tray> = ArrayList()
        var current: Tray? = null
    }

    @Test
    fun `a state that keeps one mutable object in two members should fail, its JSON giving two back`() {
        val counter = aggregate<Counter>("store", "counter") {
            initial { Counter() }
            decide<Mark>(Creation.ALLOWED) { _, _ -> Decision.events(Marked()) }
            decide<Put> { _, body -> Decision.events(Added(body.name, body.value)) }
            evolve<Marked> { current = Tray().also(trays::add) }
            evolve<Added> { checkNotNull(current).items += it.name }
        }
        assertThrownBy<AssertionError> {
            aggregateSpec(counter) {
                whenCommand(Mark()) { expectEventTypes(Marked::class) }
                whenCommand(Put("a", "1")) { expectEventTypes(Added::class) }
            }
        }.hasMessageContaining(rebuilt).hasMessageContaining("One mutable object held in two members")
    }

    data class Ship(val label: String)

    @Test
    fun `a handler should read its commit's maps in the order a store gives them back`() {
        val target = AggregateType("logistics", "shipment")
        val shipping = ProcessorBinding.saga(
            "ShippingSaga",
            "onShelf",
            Shelf::class.java,
            derives = listOf(Ship::class.java),
        ) { event: StateEvent<Shelf>, _ ->
            val inEvent = (event.events.single() as Labelled).labels.keys.joinToString()
            val inState = event.state.labels.keys.joinToString()
            listOf(CommandRequest.to(target.ref(event.ref.tenantId, "s-1"), Ship("$inEvent; $inState")))
        }
        sagaSpec(listOf(shipping)) {
            val shelf = givenAggregate(model(), "shelf-1", Added("middle", "0"))
            whenEvent(Labelled(linkedMapOf("zeta" to "1", "a" to "2"))) {
                expectCommands(target.ref(shelf.ref.tenantId, "s-1") to Ship("a, zeta; a, zeta, middle"))
            }
        }
    }
}
