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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.id.Ids
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test

class DeterministicSagaIdSpecTest {
    data class PlaceOrder(val warehouse: String)
    data class OrderPlaced(val warehouse: String)
    data class CreateShipment(val orderId: String, val warehouse: String)
    data class OrderState(val warehouse: String = "")

    private val shipment = AggregateType("shop", "shipment")

    private val orderModel = aggregate<OrderState>("shop", "order") {
        initial { OrderState() }
        decide<PlaceOrder>(Creation.REQUIRED) { _, body -> Decision.events(OrderPlaced(body.warehouse)) }
        evolve<OrderPlaced> { copy(warehouse = it.warehouse) }
    }

    private val deterministicShipping = ProcessorBinding.saga(
        "ShippingSaga",
        "onOrderPlaced",
        OrderState::class.java,
        derives = listOf(CreateShipment::class.java),
    ) { event, context ->
        val placed = event.events.filterIsInstance<OrderPlaced>().single()
        val id = context.ids.deterministic(shipment, event.ref.id, placed.warehouse)
        listOf(CommandRequest.to(shipment.ref(event.ref.tenantId, id), CreateShipment(event.ref.id, placed.warehouse)))
    }

    private val randomShipping = ProcessorBinding.saga(
        "ShippingSaga",
        "onOrderPlacedRandom",
        OrderState::class.java,
        derives = listOf(CreateShipment::class.java),
    ) { event, context ->
        val placed = event.events.filterIsInstance<OrderPlaced>().single()
        val id = context.ids.next(shipment)
        listOf(CommandRequest.to(shipment.ref(event.ref.tenantId, id), CreateShipment(event.ref.id, placed.warehouse)))
    }

    @Test
    fun `a saga targeting a deterministic business-key id passes expectDeterministic and redelivery`() =
        sagaSpec(listOf(deterministicShipping)) {
            val expectedId = Ids.deterministic(shipment, "order-1", "wh-east")
            lateinit var first: Command<*>
            whenEvent(OrderPlaced("wh-east"), on = givenAggregate(orderModel, "order-1")) {
                first = commands.single()
                first.ref.id.assert().isEqualTo(expectedId)
                expectDeterministic()
            }
            whenRedelivered {
                val redelivered = commands.single()
                redelivered.ref.id.assert().isEqualTo(expectedId)
                redelivered.requestId.assert().isEqualTo(first.requestId)
            }
            fork("other-warehouse") {
                val westId = Ids.deterministic(shipment, "order-1", "wh-west")
                whenEvent(OrderPlaced("wh-west")) {
                    commands.single().ref.id.assert().isEqualTo(westId)
                    expectDeterministic()
                }
            }
        }

    @Test
    fun `a saga targeting context ids next still parks unrecoverably in sagaSpec`() =
        sagaSpec(listOf(randomShipping)) {
            whenEvent(OrderPlaced("wh-east"), on = givenAggregate(orderModel, "order-2")) {
                expectParked().message.assert().contains("SagaContext.ids.deterministic")
            }
        }
}
