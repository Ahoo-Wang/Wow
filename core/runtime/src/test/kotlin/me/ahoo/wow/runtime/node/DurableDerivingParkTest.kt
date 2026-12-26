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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.AVAILABLE
import me.ahoo.wow.runtime.command.CommandIntakeFixtures
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.ConfirmOrder
import me.ahoo.wow.runtime.command.INSUFFICIENT
import me.ahoo.wow.runtime.command.ITEM
import me.ahoo.wow.runtime.command.ORDER
import me.ahoo.wow.runtime.command.OrderConfirmed
import me.ahoo.wow.runtime.command.OrderPlaced
import me.ahoo.wow.runtime.command.OrderState
import me.ahoo.wow.runtime.command.PREFIX
import me.ahoo.wow.runtime.command.Receipts
import me.ahoo.wow.runtime.command.Reserve
import me.ahoo.wow.runtime.command.SALES
import me.ahoo.wow.runtime.command.SALES_SERVICE
import me.ahoo.wow.runtime.command.STOCK
import me.ahoo.wow.runtime.command.TENANT
import me.ahoo.wow.runtime.command.UnhandledReceiptRejectionException
import me.ahoo.wow.runtime.command.committingOrderSaga
import me.ahoo.wow.runtime.command.orderModel
import me.ahoo.wow.runtime.command.peer
import me.ahoo.wow.runtime.command.receiptsRead
import me.ahoo.wow.runtime.command.salesManifest
import me.ahoo.wow.runtime.command.stockManifest
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What a parked retry of a cross-context command waits for is in the failure ledger, not in a node: its retries, the
 * commands without a receipt and the last rejection answered survive a restart, a hand-off and an answer the ledger
 * lost ([DerivingPark], [me.ahoo.wow.runtime.subscription.ParkedRetryRun], [Receipts]).
 *
 * Stock rejects the order's reservation, which parks the order under the saga that derived it. Its retries are due by
 * a clock only the test moves, and stock decides the reservation sent again once the test opens its gate.
 */
class DurableDerivingParkTest : CommandIntakeFixtures() {
    private val clock = TestClock(System.currentTimeMillis())
    private val ledger = WatchedLedger(salesBackends.backends(SALES).ledger)
    private val notices = CopyOnWriteArrayList<ParkedNotice>()
    private val order: AggregateRef = ORDER.ref(TENANT, "o-1")

    /** The versions of the order the saga handled, each as often as its handler ran. */
    private val handled = CopyOnWriteArrayList<Int>()

    /** The rejection the saga's `@OnRejected` handler accepts, when it has one. */
    @Volatile
    private var accepted = FrameworkCodes.AGGREGATE_NOT_FOUND

    @AfterEach
    fun openGates() {
        stock.gates.values.forEach { it.complete(Unit) }
    }

    /** The order saga: it reserves the order's item as it is placed, and another one as it is confirmed. */
    private fun reservingSaga(takesRejections: Boolean = false): ProcessorBinding<*> {
        val onRejected = RejectionBinding.of("OrderSaga", "onReserveRejected", Reserve::class.java) { rejected, _ ->
            rejected.accept(accepted)
            emptyList()
        }
        return ProcessorBinding.saga(
            "OrderSaga",
            "onOrderPlaced",
            OrderState::class.java,
            rejections = if (takesRejections) listOf(onRejected) else emptyList(),
            derives = listOf(Reserve::class.java),
        ) { event, _ ->
            handled += event.version
            event.events.mapNotNull { body ->
                when (body) {
                    is OrderPlaced -> CommandRequest.to(ITEM.ref(TENANT, event.ref.id), Reserve(body.quantity))
                    is OrderConfirmed -> CommandRequest.to(ITEM.ref(TENANT, CONFIRMED_ITEM), Reserve(1))
                    else -> null
                }
            }
        }
    }

    private fun optionsOf(maxRetries: Int, scanInterval: Duration): ParkedRetryOptions = ParkedRetryOptions(
        ParkedRetrySpec(maxRetries = maxRetries, initialBackoff = 1.seconds, claimTtl = 1.seconds),
        scanInterval = scanInterval,
    )

    /** A sales node over the shared stores, which a second one named otherwise takes over from once it is stopped. */
    private suspend fun startedSales(
        name: String = "sales-1",
        saga: ProcessorBinding<*> = reservingSaga(),
        maxRetries: Int = 3,
    ): ServiceNode {
        val subscription = testOptions(stopTimeout = 100.milliseconds)
            .copyWith(parked = optionsOf(maxRetries, scanInterval = 10.milliseconds))
        val node = ServiceNode(
            SALES_SERVICE,
            name,
            "$name.internal:9090",
            listOf(orderModel(cancelled)),
            salesManifest(),
            BackendFactory { context -> salesBackends.backends(context).copyWith(ledger = ledger) },
            channel,
            options = fastNodeOptions().copyWith(subscription = subscription),
            subscriptions = SubscriptionBindings(mapOf(SALES to listOf(saga))),
            contracts = ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
            topics = SourceTopics(topics, PREFIX, topics),
            clock = clock,
            parkedNotifier = ParkedNotifier { notices += it },
        )
        nodes += node
        channel.bind(node.address, node.forwardHandler)
        node.start()
        return node
    }

    /**
     * How another sales node parks a rejection it reads while the first one runs: it has the ledger in common with it,
     * and nothing else. Started before anything is parked, it reads none of the entries itself.
     */
    private suspend fun parkElsewhere(): DerivingPark {
        val own = InMemoryBackends(PARTITIONS)
        val options = optionsOf(maxRetries = 3, scanInterval = 1.hours)
        val node = ServiceNode(
            SALES_SERVICE,
            "sales-elsewhere",
            "sales-elsewhere.internal:9090",
            listOf(orderModel()),
            salesManifest(),
            BackendFactory { context -> own.backends(context).copyWith(ledger = ledger) },
            LoopbackClusterChannel(),
            options = fastNodeOptions().copyWith(subscription = testOptions().copyWith(parked = options)),
            subscriptions = SubscriptionBindings(mapOf(SALES to listOf(reservingSaga()))),
            contracts = ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
            topics = SourceTopics(InMemoryTopics(2), PREFIX, InMemoryTopics(2)),
            clock = clock,
        )
        nodes += node
        node.start()
        return DerivingPark(
            node.context(SALES),
            options,
            RuntimeFailures.DEFAULT,
            clock,
            ParkedNotifier { notices += it },
        )
    }

    private suspend fun DerivingPark.parkRejectionOf(commandId: String, mark: ReceiptMark): Boolean {
        val rejected = CommandReceipt.Rejected<Any>(
            commandId = commandId,
            commandType = "stock.item.Reserve",
            ref = ITEM.ref(TENANT, order.id),
            error = ErrorInfo(INSUFFICIENT, "Only $AVAILABLE left."),
            causation = Causation("root", "${order.id}@1"),
            executionId = ExecutionId(SALES, SAGA.name, order, 1),
        )
        return park(rejected, UnhandledReceiptRejectionException(SALES, rejected), mark)
    }

    private fun ServiceNode.sagas(): SubscriptionRuntime =
        context(SALES).logGroups.first { order.type in it.types }.subscriptions

    /** What the ledger holds of the order, parked or not. */
    private suspend fun row(): ParkedAggregate? = ledger.inner.row(SAGA, order)

    private fun kinds(): List<ParkedNotice.Kind> = notices.map { it.kind }

    /** Places the order, which stock rejects; returns its parking, once the node's scan has seen it. */
    private suspend fun ServiceNode.parkedOrder(): ParkedAggregate {
        place(order.id, AVAILABLE + 1)
        eventually { row()?.nextAttemptAt != null }
        return checkNotNull(row())
    }

    /** Has stock decide no reservation of the order any more until the gate opens. */
    private fun closeGate(): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { stock.gates[order.id] = it }

    /** Runs the retry due next to its end, while stock's gate is closed; returns what remains of the parking. */
    private suspend fun handedOver(): ParkedAggregate {
        clock.advance(1.minutes)
        eventually { row()?.parked == false }
        return checkNotNull(row())
    }

    /** The commands sent for [item], in order. */
    private fun sent(item: String = order.id): List<CommandWire> = topics.messages(COMMANDS)
        .map { CommandMessages.commandOf(EnvelopeCodec.decode(it.value)) }
        .filter { it.ref.id == item }

    /** Whether each command sent for [item] asked for the receipt of its commit. */
    private fun askedForCommit(item: String = order.id): List<Boolean> = sent(item).map { it.replyTo!!.committed }

    private suspend fun committedOf(item: String): Int =
        stockBackends.backends(STOCK).log.read(ITEM.ref(TENANT, item)).toList().size

    /** Waits until every receipt sent by now is handled. */
    private suspend fun receiptsHandled() =
        receiptsRead(topics, RECEIPTS, salesBackends.backends(SALES).checkpoints, SALES_SERVICE, SALES)

    /** Waits until [write] has landed [times] times: a row read before says less than what the ledger was told. */
    private suspend fun landed(write: LedgerWrite, times: Int = 1) =
        eventually { ledger.landed.count { it == write } == times }

    /** Waits until whole scans, begun from now on, have acted on what is due. */
    private suspend fun scanned() {
        val before = ledger.scans.get()
        eventually { ledger.scans.get() >= before + 3 }
    }

    @Test
    fun `(1) a first attempt should write nothing to the ledger and ask for no commit receipt`(): Unit = runBlocking {
        stockNode().start()
        val sales = startedSales()
        sales.place(order.id, 2)
        eventually { committedOf(order.id) == 1 }
        sales.stop()

        handled.assert().containsExactly(1)
        askedForCommit().assert().containsExactly(false)
        topics.messages(RECEIPTS).assert().isEmpty()
        ledger.landed.assert().isEmpty()
        row().assert().isNull()
    }

    @Test
    fun `(1) a first attempt of a saga with @OnCommitted should ask for the receipt and write nothing either`(): Unit =
        runBlocking {
            val commits = CopyOnWriteArrayList<CommandReceipt.Committed<*>>()
            stockNode().start()
            val sales = startedSales(saga = committingOrderSaga(commits))
            sales.place(order.id, 2)
            eventually { commits.size == 1 }
            receiptsHandled()

            askedForCommit().assert().containsExactly(true)
            ledger.landed.assert().isEmpty()
            row().assert().isNull()
        }

    @Test
    fun `(2) a retry cut short between its send and its hand-over should be run again, and end with the commit`(): Unit =
        runBlocking {
            stockNode().start()
            val first = startedSales()
            val parked = first.parkedOrder()
            val gate = closeGate()
            stock.available = AVAILABLE + 1
            val handOver = ledger.holdUp(LedgerWrite.HAND_OVER)
            clock.advance(1.minutes)
            handOver.awaitReached()
            // Sent, and the node goes down before it ends the parking.
            first.stop()
            row()!!.let {
                it.parked.assert().isTrue()
                it.parkingId.assert().isEqualTo(parked.parkingId)
                it.awaited!!.commands.assert().isEqualTo(setOf(sent().first().id))
                it.awaited!!.retries.assert().isEqualTo(1)
                it.awaited!!.automatic.assert().isTrue()
            }

            LoggedEvents.of<Receipts>().use { logged ->
                startedSales("sales-2")
                handedOver().awaited!!.retries.assert().isEqualTo(2)
                askedForCommit().assert().containsExactly(false, true, true)
                gate.complete(Unit)
                eventually { row() == null }
                receiptsHandled()
                logged.messages.filter { "No @OnCommitted handler" in it }.assert().isEmpty()
            }
            // One command, sent three times: rejected, committed, and answered again without being decided.
            sent().map { it.id }.distinct().assert().hasSize(1)
            stock.decided.assert().hasSize(2)
            committedOf(order.id).assert().isEqualTo(1)
            kinds().assert().containsExactly(ParkedNotice.Kind.PARKED)
        }

    @Test
    fun `(3) a rejection read by the next owner should go on with the retries made, to their end`(): Unit = runBlocking {
        stockNode().start()
        val first = startedSales(maxRetries = 2)
        first.parkedOrder()
        val gate = closeGate()
        handedOver().awaited!!.retries.assert().isEqualTo(1)
        first.stop()

        val second = startedSales("sales-2", maxRetries = 2)
        gate.complete(Unit)
        eventually { row()?.parked == true }
        row()!!.let {
            it.retries.assert().isEqualTo(1)
            it.lastRetryAt.assert().isNotNull()
        }
        kinds().assert().containsExactly(ParkedNotice.Kind.PARKED)

        clock.advance(1.minutes)
        eventually { ParkedNotice.Kind.EXHAUSTED in kinds() }
        row()!!.retries.assert().isEqualTo(2)
        second.parked.get(SAGA, order)!!.status.assert().isEqualTo(ParkedView.Status.EXHAUSTED)
        // The first attempt and two retries: no scan starts another one, however late.
        clock.advance(1.hours)
        scanned()
        stock.decided.assert().hasSize(3)
        kinds().assert().containsExactly(ParkedNotice.Kind.PARKED, ParkedNotice.Kind.EXHAUSTED)
    }

    @Test
    fun `(4) a rejection another node reads while the retry runs should stand once the retry ends`(): Unit = runBlocking {
        val elsewhere = parkElsewhere()
        stockNode().start()
        val sales = startedSales()
        val parked = sales.parkedOrder()
        closeGate()
        val handOver = ledger.holdUp(LedgerWrite.HAND_OVER)
        clock.advance(1.minutes)
        handOver.awaitReached()

        val commandId = row()!!.awaited!!.commands.single()
        elsewhere.parkRejectionOf(commandId, ReceiptMark(0, 1_000)).assert().isTrue()
        val anew = row()!!
        anew.parkingId.assert().isNotEqualTo(parked.parkingId)
        handOver.release()
        sales.sagas().awaitRetry(SAGA.name, Partitioner.partitionOf(order, PARTITIONS), order)

        row()!!.let {
            it.parked.assert().isTrue()
            it.parkingId.assert().isEqualTo(anew.parkingId)
            it.retries.assert().isEqualTo(1)
            it.awaited.assert().isEqualTo(anew.awaited)
        }
        ledger.landed.assert().containsExactly(LedgerWrite.PARK, LedgerWrite.AWAIT, LedgerWrite.TAKE_OVER)
        kinds().assert().containsExactly(ParkedNotice.Kind.PARKED)
    }

    @Test
    fun `(5) a commit receipt that comes before the hand-over should leave nothing behind it`(): Unit = runBlocking {
        stockNode().start()
        val sales = startedSales()
        val parked = sales.parkedOrder()
        stock.available = AVAILABLE + 1
        val handOver = ledger.holdUp(LedgerWrite.HAND_OVER)
        LoggedEvents.of<Receipts>().use { logged ->
            clock.advance(1.minutes)
            handOver.awaitReached()
            landed(LedgerWrite.SETTLE)
            row()!!.let {
                it.parked.assert().isTrue()
                it.parkingId.assert().isEqualTo(parked.parkingId)
                it.awaited!!.commands.assert().isEmpty()
            }
            // Refused by the revision the receipt moved, the retry reads on, finds nothing more, and ends the parking.
            handOver.release()
            landed(LedgerWrite.HAND_OVER)
            row().assert().isNull()
            receiptsHandled()
            logged.messages.filter { "No @OnCommitted handler" in it }.assert().isEmpty()
        }
        ledger.landed.assert().containsExactly(
            LedgerWrite.PARK,
            LedgerWrite.AWAIT,
            LedgerWrite.SETTLE,
            LedgerWrite.HAND_OVER,
        )
        handled.assert().containsExactly(1, 1)
    }

    @Test
    fun `(6) a rejection @OnRejected takes should leave nothing awaited, however often it comes`(): Unit = runBlocking {
        stockNode().start()
        val sales = startedSales(saga = reservingSaga(takesRejections = true))
        // Its code is not one the handler accepts: it parks the order.
        sales.parkedOrder()
        val gate = closeGate()
        handedOver()
        accepted = INSUFFICIENT
        gate.complete(Unit)
        landed(LedgerWrite.SETTLE)
        row().assert().isNull()
        ledger.landed.assert().containsExactly(
            LedgerWrite.PARK,
            LedgerWrite.AWAIT,
            LedgerWrite.HAND_OVER,
            LedgerWrite.SETTLE,
        )

        // Parked again for another reason, its retry sends the same command: its rejection, a copy of one the handler
        // took, settles it all the same.
        val partition = Partitioner.partitionOf(order, PARTITIONS)
        ParkedAggregates(ledger.inner)
            .park(ParkedAggregate.of(SAGA, order, partition, 1, "parked by hand", clock.millis()))
            .changed.assert().isTrue()
        clock.advance(1.minutes)
        landed(LedgerWrite.SETTLE, times = 2)
        // Whichever of the receipt and the retry's end came last took the entry off.
        eventually { row() == null }
        sent().map { it.id }.distinct().assert().hasSize(1)
        stock.decided.assert().hasSize(3)
    }

    @Test
    fun `(7) an operator should find nothing to act on in an entry that only awaits a receipt`(): Unit = runBlocking {
        stockNode().start()
        val sales = startedSales()
        sales.parkedOrder()
        closeGate()
        val remains = handedOver()

        sales.parked.retry(SAGA, order).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        sales.parked.skip(SAGA, order, remains.failedAt).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        sales.sagas().retry(SAGA.name, order).assert().isEqualTo(RetryOutcome.NOT_PARKED)
        sales.sagas().skip(SAGA.name, order).assert().isFalse()
        sales.parked.get(SAGA, order).assert().isNull()
        sales.parked.list(SAGA).entries.assert().isEmpty()
        ledger.count(SAGA, 10).assert().isEqualTo(0)
        ledger.hold(SAGA, order).assert().isFalse()
        row().assert().isEqualTo(remains)
    }

    @Test
    fun `(8) an operator's retry should spend none of the automatic ones, and exhaust none`(): Unit = runBlocking {
        stockNode().start()
        val sales = startedSales(maxRetries = 1)
        sales.parkedOrder()
        val gate = closeGate()
        sales.parked.retry(SAGA, order).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        row()!!.let {
            it.parked.assert().isFalse()
            it.awaited!!.retries.assert().isEqualTo(0)
            it.awaited!!.automatic.assert().isFalse()
        }
        gate.complete(Unit)
        eventually { row()?.parked == true }
        row()!!.retries.assert().isEqualTo(0)

        // The one automatic retry is still there to make, and exhausts the entry.
        clock.advance(1.minutes)
        eventually { ParkedNotice.Kind.EXHAUSTED in kinds() }
        row()!!.retries.assert().isEqualTo(1)

        // Exhausted, it is retried by an operator again: rejected again, it is no more exhausted than before.
        sales.parked.retry(SAGA, order).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        eventually { topics.messages(RECEIPTS).size == 4 }
        receiptsHandled()
        row()!!.let {
            it.parked.assert().isTrue()
            it.retries.assert().isEqualTo(1)
        }
        kinds().filter { it == ParkedNotice.Kind.EXHAUSTED }.assert().hasSize(1)
    }

    @Test
    fun `(9) a rejection read again at the mark in the ledger or before it should change nothing on any node`(): Unit =
        runBlocking {
            val elsewhere = parkElsewhere()
            stockNode().start()
            val mark = startedSales().parkedOrder().awaited!!.receipt!!
            mark.partition.assert().isEqualTo(topics.partitionOf(RECEIPTS, order.toString()))
            mark.position.assert().isEqualTo(1L)
            closeGate()
            val remains = handedOver()
            remains.awaited!!.receipt.assert().isEqualTo(mark)
            val commandId = remains.awaited!!.commands.single()

            // Copies of the rejection that parked the order first, read by a node that has the ledger alone: the
            // command sent since is still awaited.
            listOf(mark, ReceiptMark(mark.partition, 0, mark.incarnation)).forEach { copy ->
                elsewhere.parkRejectionOf(commandId, copy).assert().isTrue()
            }
            row().assert().isEqualTo(remains)
            kinds().assert().containsExactly(ParkedNotice.Kind.PARKED)

            // The next one is its answer.
            elsewhere.parkRejectionOf(commandId, ReceiptMark(mark.partition, mark.position + 1, mark.incarnation))
                .assert().isTrue()
            row()!!.let {
                it.parked.assert().isTrue()
                it.retries.assert().isEqualTo(1)
            }
        }

    @Test
    fun `(10) writes whose answers are lost should neither lose a retry nor leave an entry behind`(): Unit = runBlocking {
        stockNode().start()
        val sales = startedSales()
        ledger.loseAnswersOf(LedgerWrite.PARK, LedgerWrite.AWAIT, LedgerWrite.HAND_OVER, LedgerWrite.TAKE_OVER)
        sales.parkedOrder()
        clock.advance(1.minutes)
        landed(LedgerWrite.TAKE_OVER)
        eventually { row()?.nextAttemptAt != null }
        row()!!.let {
            it.parked.assert().isTrue()
            it.retries.assert().isEqualTo(1)
        }
        // Each landed once: what was asked again found it there.
        ledger.landed.assert().containsExactly(
            LedgerWrite.PARK,
            LedgerWrite.AWAIT,
            LedgerWrite.HAND_OVER,
            LedgerWrite.TAKE_OVER,
        )
        ledger.answersToLose.assert().isEmpty()
        kinds().assert().containsExactly(ParkedNotice.Kind.PARKED)

        val gate = closeGate()
        stock.available = AVAILABLE + 1
        handedOver().awaited!!.retries.assert().isEqualTo(2)
        ledger.loseAnswersOf(LedgerWrite.SETTLE)
        gate.complete(Unit)
        landed(LedgerWrite.SETTLE)
        row().assert().isNull()
        receiptsHandled()
        ledger.answersToLose.assert().isEmpty()
        ledger.landed.last().assert().isEqualTo(LedgerWrite.SETTLE)
        stock.decided.assert().hasSize(3)
        committedOf(order.id).assert().isEqualTo(1)
        kinds().assert().containsExactly(ParkedNotice.Kind.PARKED)
    }

    @Test
    fun `(11) a receipt that never comes should be awaited for seven days, and one that comes later still park`(): Unit =
        runBlocking {
            stockNode().start()
            startedSales().parkedOrder()
            val gate = closeGate()
            val remains = handedOver()
            remains.nextAttemptAt.assert().isEqualTo(clock.millis() + 7.days.inWholeMilliseconds)

            clock.advance(7.days - 1.milliseconds)
            scanned()
            row().assert().isEqualTo(remains)
            clock.advance(1.milliseconds)
            eventually { row() == null }

            gate.complete(Unit)
            eventually { row()?.parked == true }
            row()!!.retries.assert().isEqualTo(0)
        }

    @Test
    fun `(12) a later version of the same retry should ask for no commit receipt, nor be awaited`(): Unit = runBlocking {
        stockNode().start()
        val sales = startedSales()
        sales.parkedOrder()
        sales.context(SALES).coordinator.execute(
            sales.context(SALES).models.first(),
            Command("confirm-o-1", "confirm-o-1", order, ConfirmOrder(), wait = WaitPlan.COMMITTED),
        )
        val gate = closeGate()
        stock.available = AVAILABLE + 1
        val remains = handedOver()
        eventually { committedOf(CONFIRMED_ITEM) == 1 }

        handled.assert().containsExactly(1, 1, 2)
        askedForCommit().assert().containsExactly(false, true)
        askedForCommit(CONFIRMED_ITEM).assert().containsExactly(false)
        remains.awaited!!.version.assert().isEqualTo(1)
        remains.awaited!!.commands.assert().isEqualTo(setOf(sent().first().id))
        row().assert().isEqualTo(remains)

        gate.complete(Unit)
        landed(LedgerWrite.SETTLE)
        row().assert().isNull()
        ledger.landed.assert().containsExactly(
            LedgerWrite.PARK,
            LedgerWrite.AWAIT,
            LedgerWrite.HAND_OVER,
            LedgerWrite.SETTLE,
        )
    }
}

/** The item the order saga reserves as the order is confirmed. */
private const val CONFIRMED_ITEM = "o-1-confirmed"
private val SAGA = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")

/** What a write of the failure ledger does, as far as the tests above tell them apart. */
private enum class LedgerWrite {
    /** Parks an aggregate the ledger holds nothing of. */
    PARK,

    /** Has a parking await the commands its retry is about to send. */
    AWAIT,

    /** Ends a parking, leaving what it awaits, or nothing. */
    HAND_OVER,

    /** Awaits a command no more, taking the entry off when nothing else remains. */
    SETTLE,

    /** Parks the aggregate anew, in place of the entry there. */
    TAKE_OVER,

    /** Leases, counts or schedules a retry. */
    OTHER,
    ;

    companion object {
        fun of(before: ParkedAggregate?, after: ParkedAggregate?): LedgerWrite {
            val awaited = before?.awaited?.commands.orEmpty().size
            val awaits = after?.awaited?.commands.orEmpty().size
            return when {
                before == null -> PARK
                after != null && after.parked && after.parkingId != before.parkingId -> TAKE_OVER
                before.parked && after?.parked != true -> HAND_OVER
                awaits > awaited -> AWAIT
                awaits < awaited -> SETTLE
                else -> OTHER
            }
        }
    }
}

/** A write of the ledger held up before it is made: [awaitReached] once it is about to be, until [release]. */
private class HeldWrite {
    private val reached = CompletableDeferred<Unit>()
    private val released = CompletableDeferred<Unit>()

    suspend fun awaitReached() = withTimeout(10.seconds) { reached.await() }

    fun release() {
        released.complete(Unit)
    }

    suspend fun holdUp() {
        reached.complete(Unit)
        released.await()
    }
}

/** [inner], whose writes a test sees land, holds up before they are made, or loses the answers of. */
private class WatchedLedger(val inner: FailureLedger) : FailureLedger by inner {
    /** The writes that landed, in order, but for [LedgerWrite.OTHER]. */
    val landed = CopyOnWriteArrayList<LedgerWrite>()

    /** How often the saga's due entries were read, once a scan or more. */
    val scans = AtomicInteger()

    /** The writes whose next one to land throws, its answer lost. */
    val answersToLose: MutableSet<LedgerWrite> = ConcurrentHashMap.newKeySet()
    private val held = ConcurrentHashMap<LedgerWrite, HeldWrite>()

    fun loseAnswersOf(vararg writes: LedgerWrite) {
        answersToLose.addAll(writes)
    }

    /** Holds up the next [write]. */
    fun holdUp(write: LedgerWrite): HeldWrite = HeldWrite().also { held[write] = it }

    override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
        val write = LedgerWrite.of(before, after)
        held.remove(write)?.holdUp()
        val done = inner.replace(before, after)
        if (done && write != LedgerWrite.OTHER) {
            val lost = answersToLose.remove(write)
            landed += write
            if (lost) error("The connection broke before the answer.")
        }
        return done
    }

    override suspend fun due(
        subscription: SubscriptionId,
        partitions: Collection<Int>,
        now: Long,
        after: DueCursor?,
        limit: Int,
    ): List<ParkedAggregate> = inner.due(subscription, partitions, now, after, limit).also {
        if (subscription == SAGA) scans.incrementAndGet()
    }
}
