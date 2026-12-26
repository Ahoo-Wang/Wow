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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.command.AVAILABLE
import me.ahoo.wow.runtime.command.ConfirmOrder
import me.ahoo.wow.runtime.command.INSUFFICIENT
import me.ahoo.wow.runtime.command.Receipts
import me.ahoo.wow.runtime.command.SALES
import me.ahoo.wow.runtime.command.committingOrderSaga
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * What a parked retry of a cross-context command waits for is in the failure ledger, not in a node: its retries, the
 * commands without a receipt and the last rejection answered survive a restart, a hand-off and an answer the ledger
 * lost ([DerivingPark], [me.ahoo.wow.runtime.subscription.ParkedRetryRun], [Receipts]).
 */
internal class DurableDerivingParkTest : DurableDerivingParkFixtures() {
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
        ledger.hold(SAGA, order, through = 9L).assert().isFalse()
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
