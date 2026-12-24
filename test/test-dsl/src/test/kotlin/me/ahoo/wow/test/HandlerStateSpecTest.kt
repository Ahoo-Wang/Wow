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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.ExecutionSagaContext
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.exc.InvalidDefinitionException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A processor spec's handler reads what a node's does (#6964, #9863): the state and the events decoded from their JSON,
 * a copy of its own, in the context it is bound in.
 */
class HandlerStateSpecTest {
    data class Placed(val total: Int)
    data class Paid(val amount: Int)
    data class CreateShipment(val orderId: String)

    /** An event with what its JSON does not keep: a note set in memory only. */
    class Noted(val total: Int) {
        @get:JsonIgnore
        var note: String = ""
    }

    class Order(val id: String) : OrderSummary {
        override var total = 0
        var paid = 0

        /** What is left to ship: kept in memory only, so a state decoded from its JSON has none. */
        @get:JsonIgnore
        var unshipped = 0
    }

    /** An interface without polymorphic type info, implemented by [Order] and [ConcreteSummary]. */
    interface OrderSummary {
        val total: Int
    }

    data class ConcreteSummary(override val total: Int) : OrderSummary

    /** A polymorphic interface whose JSON carries its subtype, so a node can decode it. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(PolymorphicOrderSummary::class, name = "order"))
    sealed interface PolymorphicSummary {
        val total: Int
    }

    data class PolymorphicOrderSummary(override val total: Int) : PolymorphicSummary

    /** A concrete supertype and its subtype: decoding into the supertype drops the subtype. */
    open class BaseSummary(val total: Int)

    class DetailedSummary(total: Int, val note: String) : BaseSummary(total)

    private val orderModel: AggregateModel<Order> = aggregate("shop", "order") {
        initial { Order(it.id) }
        evolve<Placed> {
            total = it.total
            unshipped = it.total
        }
        evolve<Paid> { paid += it.amount }
        evolve<Noted> { }
    }

    private val shipment = AggregateType("logistics", "shipment")

    @Test
    fun `a handler should read the state decoded from its JSON, without what the JSON does not keep`() {
        // As a node hands each handler a state decoded from the view's JSON (SubscriptionBindings.stateEventOf).
        // Moved from review/r1-testkit (DslReviewR1Test), where the spec handed the state object it replayed.
        val shipping = ProcessorBinding.saga(
            "ShippingSaga",
            "onOrder",
            Order::class.java,
            derives = listOf(CreateShipment::class.java),
        ) { event: StateEvent<Order>, _ ->
            val target = shipment.ref(event.ref.tenantId, "shipment-1")
            listOf(CommandRequest.to(target, CreateShipment(event.ref.id))).filter { event.state.unshipped > 0 }
        }
        sagaSpec(listOf(shipping)) {
            val order = givenAggregate(orderModel, "order-1", Placed(10))
            // The state as a node's view decodes it, with the kernel's codec.
            val codec = EventCodec()
            codec.decodeState(orderModel, codec.stateText(order.state)).unshipped.assert().isEqualTo(0)
            whenEvent(Paid(1)) { expectNoCommand() }
        }
    }

    @Test
    fun `a handler should read the events decoded from their JSON, without what the JSON does not keep (#9863)`() {
        // As a node hands each handler the events decoded from the log's records.
        val noting = ProcessorBinding.saga(
            "NotingSaga",
            "onOrder",
            Order::class.java,
            derives = listOf(CreateShipment::class.java),
        ) { event: StateEvent<Order>, _ ->
            val target = shipment.ref(event.ref.tenantId, "shipment-1")
            event.events.filterIsInstance<Noted>().filter { it.note.isNotEmpty() }
                .map { CommandRequest.to(target, CreateShipment(it.note)) }
        }
        sagaSpec(listOf(noting)) {
            givenAggregate(orderModel, "order-1", Placed(10))
            whenEvent(Noted(1).apply { note = "kept in memory" }) { expectNoCommand() }
        }
    }

    /** An event no given model declares, of another context's stream: a set kept in the order it was written. */
    data class Tagged(val tags: MutableSet<String>)

    /** A view of another context's stream no given model is of. */
    data class PeerView(val tags: Set<String>)

    private val peer = AggregateType("peer", "order")

    @Test
    fun `a commit without a state should still hand each handler the events decoded from their JSON (#9863)`() {
        // As a node decodes a published stream's events for each subscription (PeerEvents.decode), state or none.
        val seen = CopyOnWriteArrayList<String>()
        val any = ProcessorBinding.project<Any>("AnyView", "onAny", null) { event, _ ->
            event.events.filterIsInstance<Noted>().forEach { seen += it.note }
        }
        projectionSpec(listOf(any)) {
            whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), null, Noted(1).apply { note = "kept in memory" }))
        }
        // Of a given aggregate's type, decoded by its model.
        projectionSpec(listOf(any)) {
            givenAggregate(orderModel, "order-1", Placed(10))
            whenEvent(stateEvent(orderModel.type.ref(DEFAULT_TENANT, "order-2"), null, Noted(1).apply { note = "x" }))
        }
        seen.assert().containsExactly("", "")
    }

    @Test
    fun `each handler should read events of its own, as each decodes them (#9863)`() {
        // What one handler changes on an event another never reads: each subscription decodes the record itself.
        val seen = CopyOnWriteArrayList<Set<String>>()
        val first = ProcessorBinding.project<Any>("PeerView", "first", null) { event, _ ->
            event.events.filterIsInstance<Tagged>().forEach { it.tags.clear() }
        }
        val second = ProcessorBinding.project<Any>("PeerView", "second", null) { event, _ ->
            event.events.filterIsInstance<Tagged>().forEach { seen += it.tags.toSet() }
        }
        projectionSpec(listOf(first, second)) {
            whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), null, Tagged(linkedSetOf("b", "a"))))
        }
        seen.assert().containsExactly(setOf("b", "a"))
    }

    @Test
    fun `an event and a state no given model is of should be decoded as a node's codec decodes them (#9863)`() {
        // A node reads another context's event and view with its codec's mapper, which keeps a set in the order it was
        // written (StateJson); the Wow mapper reads a set back in its hash order.
        val firsts = CopyOnWriteArrayList<String>()
        val view = ProcessorBinding.project("PeerView", "on", PeerView::class.java) { event: StateEvent<PeerView>, _ ->
            firsts += event.state.tags.first()
            event.events.filterIsInstance<Tagged>().forEach { firsts += it.tags.first() }
        }
        val written = linkedSetOf("b", "a")
        projectionSpec(listOf(view)) {
            whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), PeerView(written), Tagged(written)))
        }
        // A given model of the commit's type whose state the commit's is not: decoded as its class all the same.
        projectionSpec(listOf(view)) {
            givenAggregate(orderModel, "order-1", Placed(10))
            whenEvent(stateEvent(orderModel.type.ref(DEFAULT_TENANT, "order-2"), PeerView(written), Tagged(written)))
        }
        firsts.assert().containsExactly("b", "b", "b", "b")
    }

    /** A member its JSON cannot give back: written without the value its constructor requires. */
    class Sealed(@get:JsonIgnore val secret: String)

    data class Wrapped(val sealed: Sealed)

    data class Listed(val items: List<Wrapped>)

    /** An event written as one string, which no creator reads back. */
    class Opaque {
        @get:JsonValue
        val value: String get() = "opaque"
    }

    @Test
    fun `an event that does not survive its JSON should fail the spec, naming the event and the member (#9863)`() {
        val any = ProcessorBinding.project<Any>("AnyView", "onAny", null) { _, _ -> }
        val failure = assertThrows<AssertionError> {
            projectionSpec(listOf(any)) {
                whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), null, Wrapped(Sealed("x"))))
            }
        }
        failure.message.assert().contains(Wrapped::class.java.name, "at sealed", "decoded from its JSON")
    }

    /** An event and a view of untyped values: their JSON keeps a number's value, not its class. */
    data class Counted(val counts: Map<String, Any>)

    data class CountView(val counts: Map<String, Any>)

    @Test
    fun `an untyped number no given model is of should be read back as its JSON text reads (#9863)`() {
        // A node reads another context's stream from its text, where 5 is an Int and 0.1 the decimal written.
        val read = CopyOnWriteArrayList<Any>()
        val view = ProcessorBinding.project("Counts", "on", CountView::class.java) { event: StateEvent<CountView>, _ ->
            read.addAll(event.state.counts.values)
            event.events.filterIsInstance<Counted>().forEach { read.addAll(it.counts.values) }
        }
        val counts = mapOf<String, Any>("long" to 5L, "float" to 0.1f)
        projectionSpec(listOf(view)) {
            whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), CountView(counts), Counted(counts)))
        }
        read.map { it.javaClass.simpleName to it.toString() }.assert().containsExactly(
            "Integer" to "5",
            "BigDecimal" to "0.1",
            "Integer" to "5",
            "BigDecimal" to "0.1",
        )
    }

    /** A state whose JSON cannot be written: a member that throws. */
    class Exploding {
        val boom: Int get() = error("not written")
    }

    private val sealedModel: AggregateModel<Order> = aggregate("shop", "sealed") {
        initial { Order(it.id) }
        evolve<Placed> { }
        evolve<Wrapped> { }
    }

    @Test
    fun `a state, a declared event or a whole event that does not survive its JSON should fail the spec (#9863)`() {
        val any = ProcessorBinding.project<Any>("AnyView", "onAny", null) { _, _ -> }
        // A state that cannot be written: named, not handed to the handler as its own failure.
        assertThrows<AssertionError> {
            projectionSpec(listOf(any)) {
                whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), Exploding(), Paid(1)))
            }
        }.message.assert().contains("The state ${Exploding::class.java.name}", "at boom")
        // An event its aggregate's model declares, decoded by the model.
        assertThrows<AssertionError> {
            projectionSpec(listOf(any)) {
                givenAggregate(sealedModel, "sealed-1", Placed(1))
                whenEvent(stateEvent(sealedModel.type.ref(DEFAULT_TENANT, "sealed-2"), null, Wrapped(Sealed("x"))))
            }
        }.message.assert().contains("The event ${Wrapped::class.java.name}", "at sealed")
        // A member of a list's element, by its index.
        assertThrows<AssertionError> {
            projectionSpec(listOf(any)) {
                whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), null, Listed(listOf(Wrapped(Sealed("x"))))))
            }
        }.message.assert().contains("The event ${Listed::class.java.name}", "at items[0].sealed")
        // The event itself, not one of its members.
        assertThrows<AssertionError> {
            projectionSpec(listOf(any)) {
                whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), null, Opaque()))
            }
        }.message.assert().contains("The event ${Opaque::class.java.name}", "at (the event)")
    }

    data class Reserve(val orderId: String, val quantity: Int)

    private val stock = AggregateType("inventory", "stock")

    @Test
    fun `a handler of another context's stream should derive its ids in the context it is bound in`() {
        // As the runtime names a handler's execution by the context it binds the handler in, which every derived id
        // encodes (SubscriptionBindings.executionOf), and the compiler gives every binding it generates. PaymentSaga is
        // bound in a payment context, as the eShop's OrderPaymentSaga is. Moved from review/r1-testkit (DslReviewR1Test),
        // where the spec named the execution by the commit's context.
        fun payment(context: String?) = ProcessorBinding.saga(
            "PaymentSaga",
            "onOrder",
            Order::class.java,
            aggregates = listOf("shop.order"),
            derives = listOf(Reserve::class.java),
            context = context,
        ) { event: StateEvent<Order>, _ ->
            listOf(CommandRequest.to(stock.ref(event.ref.tenantId, "mug"), Reserve(event.ref.id, 1)))
        }
        val target = stock.ref(DEFAULT_TENANT, "mug")
        fun derivedIn(context: String, saga: ProcessorBinding<*>, order: GivenAggregate<*>) =
            ExecutionSagaContext.derivedId(ExecutionId(context, saga.name, order.ref, 2), target, Reserve::class.java)
        val bound = payment("payment")
        sagaSpec(listOf(bound)) {
            val order = givenAggregate(orderModel, "order-1", Placed(10))
            whenEvent(Paid(1)) {
                commands.single().id.assert().isEqualTo(derivedIn("payment", bound, order))
                commands.single().id.assert().isNotEqualTo(derivedIn("shop", bound, order))
            }
        }
        // A binding written by hand that names no context runs in the context of the commit.
        val unbound = payment(null)
        sagaSpec(listOf(unbound)) {
            val order = givenAggregate(orderModel, "order-1", Placed(10))
            whenEvent(Paid(1)) { commands.single().id.assert().isEqualTo(derivedIn("shop", unbound, order)) }
        }
    }

    @Test
    fun `a commit without a state should be handed over as it is`() {
        val seen = CopyOnWriteArrayList<Any?>()
        val any = ProcessorBinding.project<Any>("AnyView", "onAny", null) { event, _ -> seen += event.state }
        projectionSpec(listOf(any)) {
            whenEvent(stateEvent(orderModel.type.ref(DEFAULT_TENANT, "order-1"), null, Paid(1)))
        }
        seen.assert().containsExactly(null)
    }

    @Test
    fun `each handler should read a state of its own, as each decodes it`() {
        // A node decodes the state for each handler, so what one handler changes on it another never reads.
        val seen = CopyOnWriteArrayList<Int>()
        val first = ProcessorBinding.project("OrderView", "first", Order::class.java) { event: StateEvent<Order>, _ ->
            event.state.paid = -1
        }
        val second = ProcessorBinding.project("OrderView", "second", Order::class.java) { event: StateEvent<Order>, _ ->
            seen += event.state.paid
        }
        projectionSpec(listOf(first, second)) {
            givenAggregate(orderModel, "order-1", Placed(10))
            whenEvent(Paid(1))
        }
        seen.assert().containsExactly(1)
    }

    @Test
    fun `a state no given model is of should decode into the handler's state type, not the spec's class (#10046)`() {
        // An unannotated interface fails on read, as on a node, rather than receiving the concrete class.
        val iface = ProcessorBinding.project(
            "PeerSummary",
            "onSummary",
            OrderSummary::class.java,
            context = "billing",
        ) { event: StateEvent<OrderSummary>, _ ->
            event.state.total
        }
        projectionSpec(listOf(iface)) {
            whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), ConcreteSummary(10), Paid(1))) {
                expectError<InvalidDefinitionException>()
            }
        }
        // With polymorphic type info on the handler's state type, the node and spec both rebuild the subtype.
        val polySeen = CopyOnWriteArrayList<PolymorphicSummary>()
        val poly = ProcessorBinding.project(
            "PolyView",
            "onSummary",
            PolymorphicSummary::class.java,
            context = "billing",
        ) { event: StateEvent<PolymorphicSummary>, _ ->
            polySeen += event.state
        }
        projectionSpec(listOf(poly)) {
            whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), PolymorphicOrderSummary(25), Paid(1)))
        }
        polySeen.single().assert().isEqualTo(PolymorphicOrderSummary(25))

        // A concrete supertype decodes as that supertype, not the concrete subclass the test passed.
        val superSeen = CopyOnWriteArrayList<BaseSummary>()
        val superHandler = ProcessorBinding.project(
            "SuperView",
            "onSummary",
            BaseSummary::class.java,
        ) { event: StateEvent<BaseSummary>, _ ->
            superSeen += event.state
        }
        projectionSpec(listOf(superHandler)) {
            whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), DetailedSummary(30, "extra"), Paid(1)))
        }
        superSeen.single().javaClass.assert().isEqualTo(BaseSummary::class.java)
        superSeen.single().total.assert().isEqualTo(30)
    }

    @Test
    fun `a foreign handler should ignore a given model of the producer, while an own-context handler uses it (#10046)`() {
        // Even when the producer's model is given in the spec, a foreign handler decodes into its own state type.
        val foreignIface = ProcessorBinding.project(
            "ForeignSummary",
            "onOrder",
            OrderSummary::class.java,
            aggregates = listOf("shop.order"),
            context = "billing",
        ) { event: StateEvent<OrderSummary>, _ ->
            event.state.total
        }
        projectionSpec(listOf(foreignIface)) {
            givenAggregate(orderModel, "order-1", Placed(10))
            whenEvent(Paid(1)) {
                expectError<InvalidDefinitionException>()
            }
        }
        // An own-context handler reading a given model's aggregate still decodes by that model into Order.
        val ownIfaceSeen = CopyOnWriteArrayList<OrderSummary>()
        val ownIface = ProcessorBinding.project(
            "OwnSummary",
            "onOrder",
            OrderSummary::class.java,
            context = "shop",
        ) { event: StateEvent<OrderSummary>, _ ->
            ownIfaceSeen += event.state
        }
        projectionSpec(listOf(ownIface)) {
            givenAggregate(orderModel, "order-1", Placed(10))
            whenEvent(Paid(1))
        }
        ownIfaceSeen.single().assert().isInstanceOf(Order::class.java)
        ownIfaceSeen.single().total.assert().isEqualTo(10)
    }

    @Test
    fun `a foreign StateEvent wildcard handler should get the state as a JsonNode tree (#10046)`() {
        // Foreign context without a given model: JsonNode tree.
        val foreignSeen = CopyOnWriteArrayList<Any?>()
        val foreignAny = ProcessorBinding.project<Any>(
            "ForeignAny",
            "onPeer",
            null,
            aggregates = listOf("peer.order"),
            context = "billing",
        ) { event, _ ->
            foreignSeen += event.state
        }
        projectionSpec(listOf(foreignAny)) {
            whenEvent(stateEvent(peer.ref(DEFAULT_TENANT, "order-1"), PeerView(linkedSetOf("b", "a")), Paid(1)))
        }
        val foreignTree = foreignSeen.single()
        foreignTree.assert().isInstanceOf(JsonNode::class.java)
        (foreignTree as JsonNode).path("tags").toString().assert().isEqualTo("""["b","a"]""")

        // Foreign context even when the spec gave the producer's aggregate model: still JsonNode tree.
        val foreignModelSeen = CopyOnWriteArrayList<Any?>()
        val foreignModelAny = ProcessorBinding.project<Any>(
            "ForeignOrderAny",
            "onOrder",
            null,
            aggregates = listOf("shop.order"),
            context = "billing",
        ) { event, _ ->
            foreignModelSeen += event.state
        }
        projectionSpec(listOf(foreignModelAny)) {
            givenAggregate(orderModel, "order-1", Placed(10))
            whenEvent(Paid(3))
        }
        val foreignModelTree = foreignModelSeen.single()
        foreignModelTree.assert().isInstanceOf(JsonNode::class.java)
        (foreignModelTree as JsonNode).path("paid").asInt().assert().isEqualTo(3)
    }

    @Test
    fun `an own-context StateEvent wildcard handler should get the aggregate state, not a JsonNode (#10046)`() {
        // Own context with a given model: decoded by its model into Order, even for StateEvent<*>.
        val ownModelSeen = CopyOnWriteArrayList<Any?>()
        val ownAny = ProcessorBinding.project<Any>(
            "OwnAny",
            "onAny",
            null,
            context = "shop",
        ) { event, _ ->
            ownModelSeen += event.state
        }
        projectionSpec(listOf(ownAny)) {
            givenAggregate(orderModel, "order-1", Placed(10))
            whenEvent(Paid(2))
        }
        val ownModelState = ownModelSeen.single()
        ownModelState.assert().isInstanceOf(Order::class.java)
        (ownModelState as Order).paid.assert().isEqualTo(2)

        // Own context without a given model: decoded as Order, not JsonNode.
        val ownNoModelSeen = CopyOnWriteArrayList<Any?>()
        val ownNoModelAny = ProcessorBinding.project<Any>(
            "OwnNoModel",
            "onAny",
            null,
            context = "shop",
        ) { event, _ ->
            ownNoModelSeen += event.state
        }
        val orderRef = orderModel.type.ref(DEFAULT_TENANT, "order-2")
        val orderState = Order("order-2").apply { total = 7 }
        projectionSpec(listOf(ownNoModelAny)) {
            whenEvent(stateEvent(orderRef, orderState, Paid(1)))
        }
        ownNoModelSeen.single().assert().isInstanceOf(Order::class.java)
        (ownNoModelSeen.single() as Order).total.assert().isEqualTo(7)
    }
}
