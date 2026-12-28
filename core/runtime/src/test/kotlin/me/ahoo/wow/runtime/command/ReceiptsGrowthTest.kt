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
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A receipt goes to the partition its command's reply names, its saga aggregate's in the log of the context that sent
 * the command: a receipts topic that grows moves none, so one aggregate's receipts keep their order, and one parked
 * before the growth is retried after it as any other.
 */
class ReceiptsGrowthTest : CommandIntakeFixtures() {
    /** A log of fewer partitions than the stock's; the receipts topic starts with as many. */
    override val salesBackends = InMemoryBackends(LOG)
    private val ledger get() = salesBackends.backends(SALES).ledger

    @Volatile
    private var failing = false
    private val handled = CopyOnWriteArrayList<String>()

    /** The order saga whose rejection handler fails while [failing], and records each command it handled the receipt of. */
    private fun saga(): ProcessorBinding<*> = ProcessorBinding.saga(
        "OrderSaga",
        "onOrderPlaced",
        OrderState::class.java,
        rejections = listOf(
            RejectionBinding.of("OrderSaga", "onReserveRejected", Reserve::class.java) { rejected, _ ->
                check(!failing) { "The handler is down." }
                rejected.accept(INSUFFICIENT)
                handled += rejected.commandId
                emptyList()
            },
        ),
        derives = listOf(Reserve::class.java),
    ) { event, _ ->
        event.events.filterIsInstance<OrderPlaced>().map {
            CommandRequest.to(ITEM.ref(event.ref.tenantId, event.ref.id), Reserve(it.quantity))
        }
    }

    @Test
    fun `receipts of one aggregate should keep their partition and order over the topic's growth, a parked one retriable`():
        Unit = runBlocking {
        topics.create(RECEIPTS, LOG)
        stockNode().start()
        val before = salesNode(saga = saga()).also { it.start() }
        val order = ORDER.ref(TENANT, "o-grow")
        before.place(order.id, AVAILABLE + 1)
        eventually { handled.size == 1 }

        // The reply the saga itself wrote with its command, which the commands below ask for again.
        val sent = CommandMessages.commandOf(EnvelopeCodec.decode(topics.messages(COMMANDS).single().value))
        val replyTo = checkNotNull(sent.replyTo)
        replyTo.partition.assert().isEqualTo(Partitioner.partitionOf(order, LOG))
        fun rejected(id: String) = Command(id, "r-$id", ITEM.ref(TENANT, "i-$id"), Reserve(AVAILABLE + 1))

        failing = true
        sender.send(rejected("c-parked"), replyTo = replyTo)
        eventually { ledger.parked(RECEIPTS_SUBSCRIPTION, order) != null }
        before.stop()
        channel.unbind(before.address)
        nodes.remove(before)

        topics.grow(RECEIPTS, 2 * LOG)
        val after = salesNode(saga = saga()).also { it.start() }
        sender.send(rejected("c-grown"), replyTo = replyTo)
        eventually { topics.messages(RECEIPTS).size == 3 }
        topics.offsets(RECEIPTS, replyTo.partition).end.assert().isEqualTo(3L)

        // Wait until the restarted node owns the partition and has read through c-grown (holding it back behind the
        // parked entry), so the retry runs immediately on the worker rather than queueing a scan request.
        receiptsRead(topics, RECEIPTS, salesBackends.backends(SALES).checkpoints, SALES_SERVICE, SALES)
        eventually { after.parked.owns(RECEIPTS_SUBSCRIPTION, order) }

        // The parked one is where it was, and may still be retried: no start on the grown topic moved it.
        val parked = checkNotNull(ledger.parked(RECEIPTS_SUBSCRIPTION, order))
        parked.partition.assert().isEqualTo(replyTo.partition)
        parked.skipOnly.assert().isFalse()
        handled.assert().containsExactly(sent.id)

        failing = false
        after.parked.retry(RECEIPTS_SUBSCRIPTION, order).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        eventually { ledger.parked(RECEIPTS_SUBSCRIPTION, order) == null && handled.size == 3 }
        handled.assert().containsExactly(sent.id, "c-parked", "c-grown")
    }

    private companion object {
        const val LOG = 2
        val RECEIPTS_SUBSCRIPTION = SubscriptionId(SALES, Receipts.nameOf(SALES))
    }
}
