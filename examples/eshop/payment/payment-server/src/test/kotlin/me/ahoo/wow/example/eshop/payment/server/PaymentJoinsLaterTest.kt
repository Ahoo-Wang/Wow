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

package me.ahoo.wow.example.eshop.payment.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.example.eshop.ordering.api.order.EshopOrderingContract
import me.ahoo.wow.example.eshop.ordering.api.order.OrderItem
import me.ahoo.wow.example.eshop.ordering.api.order.OrderStateView
import me.ahoo.wow.example.eshop.ordering.api.order.OrderStatus
import me.ahoo.wow.example.eshop.ordering.api.order.OrderStockConfirmed
import me.ahoo.wow.example.eshop.payment.api.payment.PaymentStatus
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.test.server.eventually
import me.ahoo.wow.test.server.publishStateEvent
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import java.math.BigDecimal

/**
 * The ordering's order stream as it is before the payment service first starts: the stock of an order was already
 * confirmed, so the order waits for its payment. The payment service is given these topics.
 */
object ConfirmedBeforeTopics {
    fun topics(): InMemoryTopics = InMemoryTopics(1).apply {
        val order = PaymentJoinsLaterTest.ORDER
        publishStateEvent(
            ref = order,
            events = listOf(OrderStockConfirmed),
            state = OrderStateView(
                items = listOf(OrderItem("kite", BigDecimal("21.00"), 2)),
                confirmedProducts = setOf("kite"),
                status = OrderStatus.STOCK_CONFIRMED,
                totalAmount = BigDecimal("42.00"),
            ),
            version = 5,
            commandType = EshopOrderingContract.Order.Commands.CONFIRM_ORDER_STOCK,
            commandId = "command-${order.id}",
            requestId = "request-${order.id}",
        )
    }
}

/**
 * Decision D194 (#4419), with the payment service joining the eShop after the ordering published an order whose
 * stock was confirmed: the order-payment saga reads the ordering's order stream, another context's, from its
 * beginning without any configuration, so the order is not skipped and its payment is requested and charged. Starting
 * at the end, as a subscription of the service's own context does, it would never have seen it.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentJoinsLaterTest {
    private val payment = PaymentNode(topics = ConfirmedBeforeTopics.topics())

    @AfterAll
    fun close() {
        payment.close()
    }

    @Test
    fun `an order confirmed before the payment service first started should still have its payment requested`() {
        // The server's configuration says nothing of this saga, so no start either: its default for another context's stream is the beginning.
        Binder.get(
            payment.context.environment
        ).bind("wow.subscriptions", Bindable.mapOf(String::class.java, Any::class.java))
            .orElse(emptyMap())!!.keys.filter { "OrderPaymentSaga" in it }.assert().isEmpty()
        // No command of the test's causes the payment: it waits for the saga's, which no wait plan sees.
        eventually("the order confirmed before the service started paid") {
            payment.streams(ORDER.id).any { stream -> stream.events.any { it.name.endsWith("PaymentSucceeded") } }
        }
        payment.payment(ORDER.id)!!.let { state ->
            state.orderId.assert().isEqualTo(ORDER.id)
            state.amount.assert().isEqualByComparingTo("42.00")
            state.status.assert().isEqualTo(PaymentStatus.SUCCEEDED)
        }
    }

    companion object {
        val ORDER = EshopOrderingContract.Order.ref(Caller.DEFAULT_TENANT, "order-early")
    }
}
