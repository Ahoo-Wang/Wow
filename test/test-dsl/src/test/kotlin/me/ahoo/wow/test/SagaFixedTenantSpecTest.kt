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
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.SagaMemberBinding
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * A saga specification with fixed tenants (`sagaSpec(fixedTenants = …)`, `fixedTenant(type, tenantId)`, #9266) applies
 * the same rule as the runtime (`TenantPolicy.tenantOf`): a command or call to a fixed type that names no other tenant
 * than the execution's lands in its fixed tenant, while one naming another tenant fails as `wow.command.malformed`.
 */
class SagaFixedTenantSpecTest {
    private data class Place(val item: String)
    private data class Placed(val item: String)
    private data class MarkHandled(val note: String)
    private data class AddItem(val item: String)
    private data class RemoveItem(val item: String)
    private data class ItemAdded(val item: String)
    private data class ItemRemoved(val item: String)

    private class OrderState {
        var item: String = ""
    }

    private class CartState {
        val items = mutableListOf<String>()
    }

    private val order = aggregate<OrderState>("shop", "order") {
        initial { OrderState() }
        decide<Place>(Creation.REQUIRED) { _, body -> Decision.events(Placed(body.item)) }
        decide<MarkHandled>(Creation.NONE) { _, _ -> Decision.NoOp }
        evolve<Placed> { item = it.item }
    }

    private val cart = aggregate<CartState>("shop", "cart") {
        initial { CartState() }
        decide<AddItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemAdded(body.item)) }
        decide<RemoveItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemRemoved(body.item)) }
        evolve<ItemAdded> { items += it.item }
        evolve<ItemRemoved> { items -= it.item }
    }

    private val orderType: AggregateType = order.type
    private val cartType: AggregateType = cart.type

    private fun placedEvent(tenant: String = ACME, id: String = "o-1", item: String = "apple"): StateEvent<OrderState> =
        stateEvent(orderType.ref(tenant, id), OrderState().apply { this.item = item }, Placed(item))

    @Test
    fun `a saga command to a fixed type lands in the fixed tenant while unfixed types keep the execution tenant`() {
        val saga = ProcessorBinding.saga<OrderState>(
            "CartSaga",
            "onPlaced",
            OrderState::class.java,
            derives = listOf(AddItem::class.java, MarkHandled::class.java),
        ) { event, _ ->
            val item = event.events.filterIsInstance<Placed>().single().item
            listOf(
                CommandRequest.to(cartType.ref(event.ref.tenantId, BOB), AddItem(item)),
                CommandRequest.to(cartType.ref(SHARED, BOB), AddItem("explicit")),
                CommandRequest.to(event.ref, MarkHandled(item)),
            )
        }
        sagaSpec(listOf(saga), fixedTenants = mapOf(cartType to SHARED)) {
            whenEvent(placedEvent()) {
                expectCommands(
                    cartType.ref(SHARED, BOB) to AddItem("apple"),
                    cartType.ref(SHARED, BOB) to AddItem("explicit"),
                    orderType.ref(ACME, "o-1") to MarkHandled("apple"),
                )
                expectDeterministic()
            }
        }
    }

    @Test
    fun `a saga command to a fixed type naming another tenant fails as malformed`() {
        val saga = ProcessorBinding.saga<OrderState>(
            "CartSaga",
            "onPlaced",
            OrderState::class.java,
            derives = listOf(AddItem::class.java),
        ) { _, _ ->
            listOf(CommandRequest.to(cartType.ref(OTHER, BOB), AddItem("apple")))
        }
        sagaSpec(listOf(saga), fixedTenants = mapOf(cartType to SHARED)) {
            whenEvent(placedEvent()) {
                expectError<IllegalStateException> {
                    message.assert()
                        .contains(FrameworkCodes.COMMAND_MALFORMED)
                        .contains("The tenant of shop.cart is fixed to shared; the request names other.")
                }
            }
        }
    }

    @Test
    fun `OnRejected and OnCommitted handlers apply the fixed tenant and refuse another tenant`() {
        val onRejected = RejectionBinding.of(
            "CartSaga",
            "onAddRejected",
            AddItem::class.java,
            derives = listOf(RemoveItem::class.java),
        ) { receipt, _ ->
            val targetTenant = if (receipt.executionId.ref.id == "o-bad") OTHER else receipt.executionId.ref.tenantId
            listOf(CommandRequest.to(cartType.ref(targetTenant, BOB), RemoveItem("apple")))
        }
        val onCommitted = CommittedBinding.of(
            "CartSaga",
            "onAddCommitted",
            AddItem::class.java,
            derives = listOf(RemoveItem::class.java),
        ) { receipt, _ ->
            val targetTenant = if (receipt.executionId.ref.id == "o-bad") OTHER else receipt.executionId.ref.tenantId
            listOf(CommandRequest.to(cartType.ref(targetTenant, BOB), RemoveItem("apple")))
        }
        val saga = ProcessorBinding.saga<OrderState>(
            "CartSaga",
            "onPlaced",
            OrderState::class.java,
            rejections = listOf(onRejected),
            commits = listOf(onCommitted),
            derives = listOf(AddItem::class.java),
        ) { event, _ ->
            listOf(CommandRequest.to(cartType.ref(event.ref.tenantId, BOB), AddItem("apple")))
        }
        sagaSpec(listOf(saga), fixedTenants = mapOf(cartType to SHARED)) {
            whenEvent(placedEvent(id = "o-ok")) {
                val add = expectCommand(AddItem("apple"), to = cartType.ref(SHARED, BOB))
                whenRejected(add, FrameworkCodes.AGGREGATE_FORBIDDEN) {
                    expectCommand(RemoveItem("apple"), to = cartType.ref(SHARED, BOB))
                }
                whenCommitted(add) {
                    expectCommand(RemoveItem("apple"), to = cartType.ref(SHARED, BOB))
                }
            }
            whenEvent(placedEvent(id = "o-bad")) {
                val add = commands.single()
                whenRejected(add, FrameworkCodes.AGGREGATE_FORBIDDEN) {
                    expectError<IllegalStateException> {
                        message.assert().contains(FrameworkCodes.COMMAND_MALFORMED).contains("fixed to shared")
                    }
                }
                whenCommitted(add) {
                    expectError<IllegalStateException> {
                        message.assert().contains(FrameworkCodes.COMMAND_MALFORMED).contains("fixed to shared")
                    }
                }
            }
        }
    }

    @Test
    fun `synchronous calls and schedules apply the fixed tenant and refuse another tenant`() {
        val seenRefs = mutableListOf<String>()
        val calling = ProcessorBinding.saga<OrderState>(
            "CartSaga",
            "onPlaced",
            OrderState::class.java,
            calls = listOf(AddItem::class.java),
            schedules = listOf(RemoveItem::class.java),
        ) { event, context ->
            val targetTenant = if (event.ref.id == "o-bad") OTHER else event.ref.tenantId
            val target = cartType.ref(targetTenant, BOB)
            context.call(CommandRequest.to(target, AddItem("apple")))
            context.schedule("expire", ScheduleRule.after(10.seconds), CommandRequest.to(target, RemoveItem("apple")))
            context.cancelSchedule("old", target)
            emptyList()
        }
        sagaSpec(listOf(calling), fixedTenants = mapOf(cartType to SHARED)) {
            givenAggregate(cart, BOB)
            answerCalls { command ->
                seenRefs += command.ref.toString()
                committedResult(command)
            }
            whenEvent(placedEvent(id = "o-ok")) {
                calls.single().ref.assert().isEqualTo(cartType.ref(SHARED, BOB))
                seenRefs.assert().containsExactly(cartType.ref(SHARED, BOB).toString())
                expectScheduled(
                    "expire",
                    RemoveItem("apple"),
                    ScheduleRule.after(10.seconds),
                    cartType.ref(SHARED, BOB)
                )
                expectScheduleCancelled("old", cartType.ref(SHARED, BOB))
            }
            whenEvent(placedEvent(id = "o-bad")) {
                expectError<IllegalStateException> {
                    message.assert().contains(FrameworkCodes.COMMAND_MALFORMED).contains("fixed to shared")
                }
            }
        }
    }

    @Test
    fun `a shared saga applies the fixed tenant to each member's derived commands`() {
        val m1 = SagaMemberBinding.of<OrderState, Placed>(
            "CartSaga",
            "onPlaced",
            Placed::class.java,
            derives = listOf(AddItem::class.java),
        ) { typed, _ ->
            listOf(CommandRequest.to(cartType.ref(typed.ref.tenantId, BOB), AddItem("from-m1")))
        }
        val m2 = SagaMemberBinding.of<OrderState, Placed>(
            "CartSaga",
            "onPlaced2",
            Placed::class.java,
            derives = listOf(RemoveItem::class.java),
        ) { typed, _ ->
            listOf(CommandRequest.to(cartType.ref(typed.ref.tenantId, BOB), RemoveItem("from-m2")))
        }
        val shared = ProcessorBinding.sharedSaga(
            processor = "CartSaga",
            subscription = "shared",
            stateType = OrderState::class.java,
            members = listOf(m1, m2),
        )
        sagaSpec(listOf(shared), fixedTenants = mapOf(cartType to SHARED)) {
            whenEvent(placedEvent()) {
                expectCommands(
                    cartType.ref(SHARED, BOB) to AddItem("from-m1"),
                    cartType.ref(SHARED, BOB) to RemoveItem("from-m2"),
                )
            }
        }
    }

    @Test
    fun `fixedTenant DSL method, sagaSpecTests, fork isolation, and givenAggregate validation`() {
        val saga = ProcessorBinding.saga<OrderState>(
            "CartSaga",
            "onPlaced",
            OrderState::class.java,
            derives = listOf(AddItem::class.java),
        ) { event, _ ->
            listOf(CommandRequest.to(cartType.ref(event.ref.tenantId, BOB), AddItem("apple")))
        }
        // DSL method inside sagaSpec + fork isolation.
        sagaSpec(listOf(saga)) {
            fork("fixed in fork") {
                fixedTenant(cartType, SHARED)
                val givenCart = givenAggregate(cart, BOB)
                givenCart.ref.tenantId.assert().isEqualTo(SHARED)
                assertThrownBy<IllegalArgumentException> {
                    givenAggregate(cart, BOB, tenantId = ACME)
                }.hasMessage("The type shop.cart is fixed to tenant shared: its aggregate bob is in it, not in acme.")
                whenEvent(placedEvent()) {
                    expectCommand(AddItem("apple"), to = cartType.ref(SHARED, BOB))
                }
            }
            // Outside the fork, cart is not fixed.
            whenEvent(placedEvent()) {
                expectCommand(AddItem("apple"), to = cartType.ref(ACME, BOB))
            }
        }
        // Blank tenant rejected.
        assertThrownBy<IllegalArgumentException> {
            sagaSpec(listOf(saga), fixedTenants = mapOf(cartType to "  ")) {}
        }.hasMessage("The fixed tenant of shop.cart is blank.")
        // Non-saga rejects fixedTenant.
        val projection = ProcessorBinding.project<OrderState>(
            "OrderView",
            "onPlaced",
            OrderState::class.java
        ) { _, _ -> }
        projectionSpec(listOf(projection)) {
            assertThrownBy<IllegalArgumentException> {
                fixedTenant(cartType, SHARED)
            }
        }
        // sagaSpecTests runs cleanly with fixedTenants.
        val nodes = sagaSpecTests(listOf(saga), fixedTenants = mapOf(cartType to SHARED)) {
            whenEvent(placedEvent()) {
                expectCommand(AddItem("apple"), to = cartType.ref(SHARED, BOB))
            }
        }.toList()
        nodes.forEach(::executeNode)
    }

    private fun executeNode(node: DynamicNode) {
        when (node) {
            is DynamicTest -> node.executable.execute()
            is DynamicContainer -> node.children.forEach(::executeNode)
        }
    }

    private companion object {
        const val ACME = "acme"
        const val SHARED = "shared"
        const val OTHER = "other"
        const val BOB = "bob"
    }
}
