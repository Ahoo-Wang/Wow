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
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * #8127 (D518): a record on a context's command or receipts topic that decodes but cannot be built into an entry is an
 * undecodable record, as one that does not decode is: parked by its key, passed over without one. It never throws out
 * of the topic's read, which would stall every aggregate of its partition.
 */
class UnbuildableTopicRecordsTest : CommandIntakeFixtures() {
    @Test
    fun `a command record with a blank type should leave its partition's other aggregates running`(): Unit =
        runBlocking {
            stockNode().also { it.start() }
            val ref = ITEM.ref(TENANT, "i-blank")
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            topics.send(COMMANDS, blankTyped(ref, partition))
            val other = reserve("c-other", 1, item = itemIn(partition, except = ref))
            eventually { other.id in stock.decided }
        }

    /**
     * Parked by its key at its offset as any undecodable record: its aggregate's later command is held behind it, the
     * checkpoint passes both, and neither its waiter nor its sender is answered, since nothing of it was read.
     */
    @Test
    fun `a command record with a blank type should park its aggregate at its offset, answering no one`(): Unit =
        runBlocking {
            val node = stockNode().also { it.start() }
            val ref = ITEM.ref(TENANT, "i-blank-park")
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            val offset = topics.offsets(COMMANDS, partition).end
            val hops = listOf(Hop.committed(STOCK))
            val waiting = node.waits.register("w-blank", hops, "c-${ref.id}")!!
            val origin = node.context(STOCK).coordinator.origin
            val wait = WaitContext("w-blank", origin, hops, System.currentTimeMillis() + 30_000)
            topics.send(COMMANDS, blankTyped(ref, partition, wait = wait))
            val after = reserve("c-after-blank", 1, item = ref.id)
            val ledger = stockBackends.backends(STOCK).ledger
            eventually { ledger.parked(INTAKE, ref) != null }
            val parked = ledger.parked(INTAKE, ref)!!
            parked.fromPosition.assert().isEqualTo(offset)
            parked.reason.assert().isEqualTo(
                "me.ahoo.wow.runtime.subscription.UndecodableEntryException: not decodable by this version; caused by " +
                    "java.lang.IllegalArgumentException",
            )
            eventually { checkpoint(node, ref) == topics.offsets(COMMANDS, partition).end }
            stock.decided.assert().doesNotContain(after.id)
            withTimeoutOrNull(1.seconds) { waiting.results.receive() }.assert().isNull()
            topics.messages(RECEIPTS).assert().isEmpty()
            // Its waiter would end at its deadline; the test ends it, so the node's stop does not wait for it.
            node.waits.remove("w-blank")
        }

    /** As any undecodable park: a retry reads the record again and parks it again; a skip drops it and what it held. */
    @Test
    fun `an operator's retry of a blank-typed command record should park it again, and a skip should free its aggregate`():
        Unit = runBlocking {
        stockNode().also { it.start() }.let { node ->
            val ref = ITEM.ref(TENANT, "i-blank-ops")
            topics.send(COMMANDS, blankTyped(ref, Partitioner.partitionOf(ref, PARTITIONS)))
            val held = reserve("c-held-blank", 1, item = ref.id)
            val ledger = stockBackends.backends(STOCK).ledger
            eventually { ledger.parked(INTAKE, ref) != null }
            // The held command waits behind the parking only once read past it: the checkpoint at the end says it was.
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            eventually { checkpoint(node, ref) == topics.offsets(COMMANDS, partition).end }
            val intake = node.context(STOCK).intake!!
            intake.retry(CommandIntake.NAME, ref).assert().isEqualTo(RetryOutcome.PARKED)
            stock.decided.assert().doesNotContain(held.id)
            (ledger.parked(INTAKE, ref) != null).assert().isTrue()
            intake.skip(CommandIntake.NAME, ref).assert().isTrue()
            (ledger.parked(INTAKE, ref) != null).assert().isFalse()
            val later = reserve("c-later-blank", 1, item = ref.id)
            eventually { later.id in stock.decided }
            stock.decided.assert().doesNotContain(held.id)
        }
    }

    @Test
    fun `a command record with a blank type and no key naming an aggregate should be passed over, parking nothing`():
        Unit = runBlocking {
        val undecodable = CopyOnWriteArrayList<ObservedEvent.Undecodable>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is ObservedEvent.Undecodable) undecodable += event
            }
        }
        val node = stockNode(observer = observer).also { it.start() }
        val ref = ITEM.ref(TENANT, "i-blank-keyless")
        val partition = Partitioner.partitionOf(ref, PARTITIONS)
        topics.send(COMMANDS, blankTyped(ref, partition, key = "no aggregate"))
        val after = reserve("c-after-keyless", 1, item = ref.id)
        eventually { after.id in stock.decided }
        eventually { checkpoint(node, ref) == topics.offsets(COMMANDS, partition).end }
        (stockBackends.backends(STOCK).ledger.parked(INTAKE, ref) != null).assert().isFalse()
        undecodable.map { it.offset to it.parked }.assert().containsExactly(0L to false)
        topics.messages(RECEIPTS).assert().isEmpty()
    }

    /** A record of another kind on the command topic, as a receipt sent to the wrong topic: classified as before. */
    @Test
    fun `a receipt on the command topic should park the aggregate its key names, its partition read on`(): Unit =
        runBlocking {
            val node = stockNode().also { it.start() }
            val ref = ITEM.ref(TENANT, "i-receipt")
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            val receipt = CommandMessages.receipt(rejectionOf(ORDER.ref(TENANT, "o-receipt"), "c-receipt"), 0)
            topics.send(COMMANDS, TopicMessage.of(ref.toString(), receipt.value, partition, receipt.headers))
            val other = reserve("c-other-receipt", 1, item = itemIn(partition, except = ref))
            val ledger = stockBackends.backends(STOCK).ledger
            eventually { ledger.parked(INTAKE, ref) != null }
            ledger.parked(INTAKE, ref)!!.reason.assert().isEqualTo(
                "me.ahoo.wow.runtime.subscription.UndecodableEntryException: not decodable by this version; caused by " +
                    "java.lang.IllegalArgumentException",
            )
            eventually { other.id in stock.decided }
            eventually { checkpoint(node, ref) == topics.offsets(COMMANDS, partition).end }
        }

    /** A pin: on a receipts topic the receipt itself refuses a blank command type while it is decoded (#8127). */
    @Test
    fun `a receipt with a blank command type should park its saga's aggregate, its topic read on`(): Unit =
        runBlocking {
            salesNode().also { it.start() }
            val order = ORDER.ref(TENANT, "o-blank")
            val blank = CommandMessages.receipt(rejectionOf(order, "c-blank"), 0).let { message ->
                val tree = ClusterCodec.mapper.readTree(message.value) as ObjectNode
                (tree["payload"] as ObjectNode).put("commandType", "")
                TopicMessage.of(message.key, ClusterCodec.mapper.writeValueAsBytes(tree), 0, message.headers)
            }
            topics.send(RECEIPTS, blank)
            val next = CommandMessages.receipt(rejectionOf(ORDER.ref(TENANT, "o-next"), "c-next"), 0)
            topics.send(RECEIPTS, TopicMessage.of(next.key, next.value, 0, next.headers))
            val ledger = salesBackends.backends(SALES).ledger
            val receipts = SubscriptionId(SALES, Receipts.nameOf(SALES))
            eventually { ledger.parked(receipts, order) != null }
            ledger.parked(receipts, order)!!.reason.assert().isEqualTo(
                "me.ahoo.wow.runtime.subscription.UndecodableEntryException: not decodable by this version; caused by " +
                    "java.lang.IllegalArgumentException",
            )
            receiptsRead(topics, RECEIPTS, salesBackends.backends(SALES).checkpoints, SALES_SERVICE, SALES)
            eventually { rejections.any { it.commandId == "c-next" } }
        }

    private fun rejectionOf(order: AggregateRef, commandId: String) = CommandReceipt.Rejected<Any>(
        commandId = commandId,
        commandType = "stock.item.Reserve",
        ref = ITEM.ref(TENANT, order.id),
        error = ErrorInfo("stock.insufficient", "None left."),
        causation = Causation(commandId, commandId),
        executionId = ReplyTo(SALES, "OrderSaga.onOrderPlaced", order, 1, partition = 0).executionId(),
    )

    /** A `stock.item.Reserve` record of [ref], keyed by it, whose command's `type` a producer wrote blank. */
    private fun blankTyped(
        ref: AggregateRef,
        partition: Int,
        key: String = ref.toString(),
        wait: WaitContext? = null,
    ): TopicMessage {
        val command = Command("c-${ref.id}", "r-c-${ref.id}", ref, Reserve(1))
        val replyTo = ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-${ref.id}"), 1, partition = 0)
        val wire = ClusterCodec.wire("stock.item.Reserve", command, replyTo)
        val message = CommandMessages.command(wire, PARTITIONS, wait)
        val tree = ClusterCodec.mapper.readTree(message.value) as ObjectNode
        (tree["payload"] as ObjectNode).put("type", "")
        return TopicMessage.of(key, ClusterCodec.mapper.writeValueAsBytes(tree), partition, message.headers)
    }

    /** An item of another id than [except] whose commands are in [partition]. */
    private fun itemIn(partition: Int, except: AggregateRef): String = generateSequence(0) { it + 1 }
        .map { "i-$it" }
        .first { it != except.id && Partitioner.partitionOf(ITEM.ref(TENANT, it), PARTITIONS) == partition }
}
