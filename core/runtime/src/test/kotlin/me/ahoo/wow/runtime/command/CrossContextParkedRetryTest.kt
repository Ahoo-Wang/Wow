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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A saga's command to another context, rejected with a code its `@OnRejected` handler does not accept: the receipts
 * subscription parks the saga's aggregate, and each automatic retry hands the same receipt to the handler again, which
 * parks it again. The command is not derived again: the saga's `@OnEvent` handler finished that commit once the
 * command was on the target's topic.
 */
class CrossContextParkedRetryTest : CommandIntakeFixtures() {
    private val handled = CopyOnWriteArrayList<CommandReceipt.Rejected<*>>()

    /** The order saga, whose handler of a rejected reservation accepts a missing item alone. */
    private val saga = ProcessorBinding.saga(
        "OrderSaga",
        "onOrderPlaced",
        OrderState::class.java,
        rejections = listOf(
            RejectionBinding.of("OrderSaga", "onReserveRejected", Reserve::class.java) { rejected, _ ->
                handled += rejected
                rejected.accept(FrameworkCodes.AGGREGATE_NOT_FOUND)
                emptyList()
            },
        ),
        derives = listOf(Reserve::class.java),
    ) { event, _ ->
        event.events.filterIsInstance<OrderPlaced>().map {
            CommandRequest.to(ITEM.ref(event.ref.tenantId, event.ref.id), Reserve(it.quantity))
        }
    }

    /** The sales node, whose parked entries are retried 20 ms after their failure, doubling, scanned every 10 ms. */
    private fun retryingSalesNode(): ServiceNode {
        val parked = ParkedRetryOptions(
            ParkedRetrySpec(initialBackoff = 20.milliseconds, claimTtl = Duration.ZERO),
            scanInterval = 10.milliseconds,
        )
        return ServiceNode(
            SALES_SERVICE,
            "sales-1",
            "sales-1.internal:9090",
            listOf(orderModel(cancelled)),
            salesManifest(),
            salesBackends,
            channel,
            options = fastNodeOptions().copyWith(subscription = testOptions().copyWith(parked = parked)),
            subscriptions = SubscriptionBindings(mapOf(SALES to listOf(saga))),
            contracts = ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
            topics = SourceTopics(topics, PREFIX, topics),
        ).also {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
        }
    }

    @Test
    fun `a retry should hand the receipt again and park again, never deriving the command again`(): Unit =
        runBlocking {
            stockNode().start()
            val sales = retryingSalesNode().also { it.start() }
            sales.place("o-1", AVAILABLE + 1)
            val ledger = salesBackends.backends(SALES).ledger
            val order = ORDER.ref(TENANT, "o-1")
            eventually { ledger.isParked(RECEIPTS_SUBSCRIPTION, order) }

            // Two automatic retries have run: each handed the same rejection to the handler, which parked it again.
            eventually { handled.size >= 3 }
            handled.map { it.commandId }.distinct().assert().hasSize(1)
            ledger.isParked(RECEIPTS_SUBSCRIPTION, order).assert().isTrue()
            ledger.isParked(SubscriptionId(SALES, "OrderSaga.onOrderPlaced"), order).assert().isFalse()
            // The reservation was sent once and decided once.
            topics.messages(COMMANDS).assert().hasSize(1)
            stock.decided.assert().hasSize(1)
        }

    private companion object {
        val RECEIPTS_SUBSCRIPTION = SubscriptionId(SALES, Receipts.nameOf(SALES))
    }
}
