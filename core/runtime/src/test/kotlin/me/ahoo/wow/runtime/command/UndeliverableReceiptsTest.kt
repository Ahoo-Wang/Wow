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

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.runtime.admission.RefusingLater
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SystemicFailureOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.transport.TopicAdmin
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * A receipt the stock intake cannot send because the receipts topic its command names is missing, refuses the stock
 * node's writes or has a partition that takes none, while the broker answers that node (#7804): only the commands that
 * reply there meet it, so it fails that command's entry alone, retried and then parked with a reason naming the topic,
 * however many aggregates fail so, and the partition's other commands go on; a retry, the operator's or an automatic
 * one, once the topic takes it, sends the receipt, handled once. A broker that does not answer is the node's outage: the
 * partition pauses, nothing is parked, and the receipt goes once it is back.
 */
class UndeliverableReceiptsTest : CommandIntakeFixtures() {
    /**
     * The broker as the stock node's producer and admin see it, over [topics]: it does not create a topic a send names
     * ([missing] ones are left out of what it describes, as Kafka with `auto.create.topics.enable=false`), refuses the
     * node's writes to the [refused] ones and their describe (no ACL on them, as Kafka refuses describing such a
     * topic), takes no write on the [stalled] ones while describing them (a partition without a leader), and answers
     * nothing while [down]; its admin's describe never returns while [describeHangs]. Each send it does not take is
     * counted in [failed], refused as Kafka's are, unavailable.
     */
    private inner class Broker : TopicProducer, TopicAdmin {
        val missing: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val stalled: MutableSet<String> = ConcurrentHashMap.newKeySet()

        @Volatile
        var down = false

        @Volatile
        var describeHangs = false

        val failed = AtomicInteger()

        override suspend fun send(topic: String, messages: List<TopicMessage>) {
            if (down || listOf(missing, refused, stalled).any { topic in it }) {
                failed.incrementAndGet()
                throw TransportUnavailableException("Kafka is unavailable; retry later.")
            }
            topics.send(topic, messages)
        }

        override suspend fun partitions(topics: Set<String>): Map<String, Int> {
            if (down) throw TransportUnavailableException("Kafka is unavailable; retry later.")
            if (describeHangs) awaitCancellation()
            if (topics.any { it in refused }) {
                throw TransportUnavailableException(
                    "Kafka refused the node's permissions."
                )
            }
            return this@UndeliverableReceiptsTest.topics.partitions(topics - missing)
        }

        override suspend fun create(topics: Map<String, Int>) = this@UndeliverableReceiptsTest.topics.create(topics)
    }

    private val broker = Broker()
    private val ledger get() = stockBackends.backends(STOCK).ledger

    /** A stock item whose commands share the command topic's partition of [ref]. */
    private fun neighbourOf(ref: AggregateRef): AggregateRef = generateSequence(0) { it + 1 }
        .map { ITEM.ref(TENANT, "n-$it") }
        .first { it != ref && Partitioner.partitionOf(it, PARTITIONS) == Partitioner.partitionOf(ref, PARTITIONS) }

    /** [count] stock items whose commands share one partition of the command topic. */
    private fun sharingPartition(count: Int): List<AggregateRef> {
        val items = generateSequence(0) { it + 1 }.map { ITEM.ref(TENANT, "m-$it") }
        val partition = Partitioner.partitionOf(items.first(), PARTITIONS)
        return items.filter { Partitioner.partitionOf(it, PARTITIONS) == partition }.take(count).toList()
    }

    private suspend fun end(ref: AggregateRef): Long =
        topics.offsets(COMMANDS, Partitioner.partitionOf(ref, PARTITIONS)).end

    /** Waits until the entry of [ref] is parked, then checks the partition's later command of another item goes on. */
    private suspend fun parkedAlone(node: ServiceNode, ref: AggregateRef): String {
        eventually { ledger.parked(INTAKE, ref) != null }
        // Retried within its budget first, as any failure of the entry's own.
        broker.failed.get().assert().isGreaterThanOrEqualTo(MAX_ATTEMPTS)
        val neighbour = reserve("c-${ref.id}-neighbour", 1, item = neighbourOf(ref).id)
        eventually { neighbour.id in stock.decided }
        val end = end(ref)
        eventually { checkpoint(node, ref) == end }
        return ledger.parked(INTAKE, ref)!!.reason
    }

    @Test
    fun `a rejection whose receipts topic is missing should be parked naming it, and sent once it is created`(): Unit =
        runBlocking {
            broker.missing += RECEIPTS
            val node = stockNode(producer = broker, admin = broker).also { it.start() }
            val sales = salesNode().also { it.start() }
            val item = ITEM.ref(TENANT, "o-1")
            sales.place("o-1", AVAILABLE + 1).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            parkedAlone(node, item).assert()
                .startsWith("me.ahoo.wow.runtime.command.UndeliverableReceiptException: ")
                .contains("receipts topic '$RECEIPTS' is missing while the broker answers create it then retry;")
            rejections.assert().isEmpty()
            // The operator creates the topic and retries: the command is decided again, rejected again, and its receipt
            // is sent, handled once.
            broker.missing.clear()
            node.context(STOCK).intake!!.retry(CommandIntake.NAME, item).assert().isEqualTo(RetryOutcome.RESOLVED)
            eventually { cancelled.size == 1 }
            receiptsRead(topics, RECEIPTS, salesBackends.backends(SALES).checkpoints, SALES_SERVICE, SALES)
            rejections.size.assert().isEqualTo(1)
            topics.messages(RECEIPTS).size.assert().isEqualTo(1)
            (ledger.parked(INTAKE, item) != null).assert().isFalse()
        }

    @Test
    fun `a rejection whose receipts topic refuses the node should be parked naming it`(): Unit = runBlocking {
        broker.refused += RECEIPTS
        val node = stockNode(producer = broker, admin = broker).also { it.start() }
        val sales = salesNode().also { it.start() }
        val item = ITEM.ref(TENANT, "o-2")
        sales.place("o-2", AVAILABLE + 1).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        parkedAlone(node, item).assert().contains(
            "receipts topic '$RECEIPTS' does not take writes of this node while the broker answers grant this node " +
                "write on it or wait until its partitions take writes again then retry;",
        )
        rejections.assert().isEmpty()
        // Granted, the operator's retry sends it.
        broker.refused.clear()
        node.context(STOCK).intake!!.retry(CommandIntake.NAME, item).assert().isEqualTo(RetryOutcome.RESOLVED)
        eventually { cancelled.size == 1 }
        rejections.size.assert().isEqualTo(1)
    }

    @Test
    fun `a commit whose receipts topic is missing should be parked, and its retry send the receipt without deciding it again`():
        Unit = runBlocking {
        broker.missing += RECEIPTS
        val commits = CopyOnWriteArrayList<CommandReceipt.Committed<*>>()
        val node = stockNode(producer = broker, admin = broker).also { it.start() }
        val sales = salesNode(saga = committingOrderSaga(commits, rejections)).also { it.start() }
        val item = ITEM.ref(TENANT, "o-3")
        sales.place("o-3", 2).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        parkedAlone(node, item).assert().contains("receipts topic '$RECEIPTS' is missing while the broker answers")
        // The reservation is in the log: decided once, whatever its receipt.
        val reservations = stock.decided.filterNot { it.endsWith("-neighbour") }
        reservations.size.assert().isEqualTo(1)
        commits.assert().isEmpty()
        broker.missing.clear()
        node.context(STOCK).intake!!.retry(CommandIntake.NAME, item).assert().isEqualTo(RetryOutcome.RESOLVED)
        eventually { commits.size == 1 }
        receiptsRead(topics, RECEIPTS, salesBackends.backends(SALES).checkpoints, SALES_SERVICE, SALES)
        commits.size.assert().isEqualTo(1)
        // The retry met the commit the log holds: answered as a duplicate, not decided again.
        commits.single().result.duplicate.assert().isTrue()
        stock.decided.filterNot { it.endsWith("-neighbour") }.assert().isEqualTo(reservations)
    }

    /** #10852: the retry's body no longer passes the node's validators, and the reservation is in the log all the same. */
    @Test
    fun `a commit parked for its receipt, which the validators refuse by now, should be retried as committed, not rejected`():
        Unit = runBlocking {
        broker.missing += RECEIPTS
        val commits = CopyOnWriteArrayList<CommandReceipt.Committed<*>>()
        val validators = listOf(RefusingLater(Reserve::class.java))
        val node = stockNode(producer = broker, admin = broker, admission = AdmissionPlugins(validators = validators))
            .also { it.start() }
        val sales = salesNode(saga = committingOrderSaga(commits, rejections)).also { it.start() }
        val item = ITEM.ref(TENANT, "o-6")
        sales.place("o-6", 2).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        parkedAlone(node, item).assert().contains("receipts topic '$RECEIPTS' is missing while the broker answers")
        val reservations = stock.decided.filterNot { it.endsWith("-neighbour") }
        reservations.size.assert().isEqualTo(1)
        broker.missing.clear()

        node.context(STOCK).intake!!.retry(CommandIntake.NAME, item).assert().isEqualTo(RetryOutcome.RESOLVED)

        receiptsRead(topics, RECEIPTS, salesBackends.backends(SALES).checkpoints, SALES_SERVICE, SALES)
        // The sender's saga hears of the commit: it compensates nothing, and the order is not cancelled.
        rejections.assert().isEmpty()
        cancelled.assert().isEmpty()
        commits.single().result.duplicate.assert().isTrue()
        stock.decided.filterNot { it.endsWith("-neighbour") }.assert().isEqualTo(reservations)
    }

    @Test
    fun `a receipt the broker does not answer for should pause the partition, parking nothing, and be sent once it is back`():
        Unit = runBlocking {
        broker.down = true
        // Probed every few milliseconds while paused, rather than after a second, then two, ...
        val systemic = SystemicFailureOptions(initialBackoff = 2.milliseconds, maxBackoff = 10.milliseconds)
        val options = fastNodeOptions().let {
            it.copyWith(subscription = it.subscription.copyWith(systemic = systemic))
        }
        val node = stockNode(producer = broker, admin = broker, options = options).also { it.start() }
        val sales = salesNode().also { it.start() }
        val item = ITEM.ref(TENANT, "o-4")
        sales.place("o-4", AVAILABLE + 1).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        // More attempts than the entry's budget: a failure of its own would have been parked after it.
        eventually { broker.failed.get() >= MAX_ATTEMPTS + 2 }
        (ledger.parked(INTAKE, item) != null).assert().isFalse()
        checkpoint(node, item).assert().isZero()
        rejections.assert().isEmpty()
        broker.down = false
        eventually { cancelled.size == 1 }
        eventually { checkpoint(node, item) == 1L }
        rejections.size.assert().isEqualTo(1)
        (ledger.parked(INTAKE, item) != null).assert().isFalse()
    }

    @Test
    fun `a describe that hangs past the attempt's timeout should time the attempt out, as a send that hangs does`():
        Unit = runBlocking {
        broker.missing += RECEIPTS
        broker.describeHangs = true
        val base = fastNodeOptions()
        val retry = base.subscription.retry.copyWith(timeout = 200.milliseconds)
        val options = base.copyWith(subscription = base.subscription.copyWith(retry = retry))
        val node = stockNode(producer = broker, admin = broker, options = options).also { it.start() }
        val sales = salesNode().also { it.start() }
        val item = ITEM.ref(TENANT, "o-5")
        sales.place("o-5", AVAILABLE + 1).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        // The attempt's own timeout cancels the describe: retried and parked as a timeout, never taken for the
        // broker's outage, which would pause the partition and park nothing.
        eventually { ledger.parked(INTAKE, item) != null }
        ledger.parked(INTAKE, item)!!.reason.assert().startsWith(HandlerTimeoutException::class.java.name)
        broker.failed.get().assert().isGreaterThanOrEqualTo(MAX_ATTEMPTS)
        val end = end(item)
        eventually { checkpoint(node, item) == end }
    }

    @Test
    fun `rejections of several aggregates whose receipts topic is missing should each be parked, never pausing the partition`():
        Unit = runBlocking {
        broker.missing += RECEIPTS
        val node = stockNode(producer = broker, admin = broker).also { it.start() }
        val sales = salesNode().also { it.start() }
        // More aggregates than pause a partition when they fail within the window with no success between, all in
        // one partition, nothing else running there.
        val items = sharingPartition(SystemicFailureOptions().failingAggregates + 1)
        items.forEach {
            sales.place(
                it.id,
                AVAILABLE + 1
            ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        }
        items.forEach { item -> eventually { ledger.parked(INTAKE, item) != null } }
        items.forEach {
            ledger.parked(
                INTAKE,
                it
            )!!.reason.assert().contains("is missing while the broker answers")
        }
        // A command of the partition that replies elsewhere is decided, and its receipt sent.
        topics.create(ELSEWHERE)
        val elsewhere = Command("c-elsewhere", "r-c-elsewhere", neighbourOf(items.first()), Reserve(AVAILABLE + 1))
        sender.send(elsewhere, replyTo = ReplyTo.of("elsewhere", "Elsewhere.on", ORDER.ref(TENANT, "e-1"), 1, 0))
        eventually { topics.messages(ELSEWHERE).size == 1 }
        elsewhere.id.assert().isIn(stock.decided)
        val end = end(items.first())
        eventually { checkpoint(node, items.first()) == end }
        rejections.assert().isEmpty()
    }

    @Test
    fun `a receipt whose topic lacks its partition should be parked saying so, and sent there once it has it`(): Unit =
        runBlocking {
            topics.create(ELSEWHERE, 1)
            val node = stockNode(producer = broker, admin = broker).also { it.start() }
            val item = ITEM.ref(TENANT, "i-few")
            val replyTo = ReplyTo.of("elsewhere", "Elsewhere.on", ORDER.ref(TENANT, "e-2"), 1, partition = 3)
            sender.send(Command("c-few", "r-c-few", item, Reserve(AVAILABLE + 1)), replyTo = replyTo)
            eventually { ledger.parked(INTAKE, item) != null }
            ledger.parked(INTAKE, item)!!.reason.assert()
                .contains("receipts topic '$ELSEWHERE' has too few partitions 1 while the receipt goes to partition 3")
            topics.messages(ELSEWHERE).assert().isEmpty()
            // The operator adds the partitions its context's log has, and retries: the receipt lands where it names.
            topics.grow(ELSEWHERE, 4)
            node.context(STOCK).intake!!.retry(CommandIntake.NAME, item).assert().isEqualTo(RetryOutcome.RESOLVED)
            topics.messages(ELSEWHERE).assert().hasSize(1)
            topics.offsets(ELSEWHERE, 3).end.assert().isEqualTo(1L)
        }

    @Test
    fun `a receipt whose topic takes no writes should be parked saying so, and taken by the automatic retries once it does`():
        Unit = runBlocking {
        broker.stalled += RECEIPTS
        val base = fastNodeOptions()
        val parked = ParkedRetryOptions(
            ParkedRetrySpec(initialBackoff = 50.milliseconds),
            scanInterval = 50.milliseconds
        )
        val options = base.copyWith(subscription = base.subscription.copyWith(parked = parked))
        stockNode(producer = broker, admin = broker, options = options).start()
        val sales = salesNode().also { it.start() }
        val item = ITEM.ref(TENANT, "o-7")
        sales.place("o-7", AVAILABLE + 1).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { ledger.parked(INTAKE, item) != null }
        ledger.parked(INTAKE, item)!!.reason.assert()
            .contains("does not take writes of this node while the broker answers")
            .contains("or wait until its partitions take writes again then retry")
        rejections.assert().isEmpty()
        // Its partitions take writes again: an automatic retry of the parked command sends the receipt, no operator.
        broker.stalled.clear()
        eventually { cancelled.size == 1 }
        eventually { ledger.parked(INTAKE, item) == null }
        rejections.size.assert().isEqualTo(1)
    }

    private companion object {
        /** The attempts of an entry before it is parked, `fastNodeOptions`'. */
        const val MAX_ATTEMPTS = 3

        /** The receipts topic of a context the stock intake can write to. */
        const val ELSEWHERE = PREFIX + "wow.elsewhere.receipts"
    }
}
