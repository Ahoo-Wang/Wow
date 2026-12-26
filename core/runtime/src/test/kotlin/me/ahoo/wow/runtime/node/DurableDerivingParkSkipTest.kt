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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.command.AVAILABLE
import me.ahoo.wow.runtime.command.CancelOrder
import me.ahoo.wow.runtime.command.ConfirmOrder
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.ledger.SkippedRange
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Interaction between operator skips and cross-context rejection parking ([DerivingPark],
 * [me.ahoo.wow.runtime.subscription.ParkedSkipRun], [me.ahoo.wow.spi.ledger.RemainsTransitionsKt]): seven-day retention
 * on log sagas, absorbing duplicate and sibling rejections of a skipped execution, and preserving an earlier version's
 * awaited retry budget across a later version's skip.
 */
internal class DurableDerivingParkSkipTest : DurableDerivingParkFixtures() {
    @Test
    fun `(13) what was skipped should be passed over by the retry of a rejection that comes long after, for seven days`():
        Unit = runBlocking {
        stockNode().start()
        val sales = startedSales()
        val gate = closeGate()
        failing += 2
        sales.place(order.id, AVAILABLE + 1)
        sales.commit("confirm-2", ConfirmOrder())
        sales.commit("confirm-3", ConfirmOrder())
        val range = SkippedRange.of(2, sequenceOf(3))
        eventually { row()?.heldThrough == range.through }
        sales.skipOrder().let {
            it.skipped.assert().isEqualTo(range)
            it.nextAttemptAt.assert().isEqualTo(inSevenDays())
        }
        failing.clear()
        handled.clear()
        // No restart reads them again, and still a retry from below them would.
        sales.storedPast(version = 3)
        row()!!.skipped.assert().isEqualTo(range)

        gate.complete(Unit)
        eventually { row()?.parked == true }
        row()!!.let {
            it.fromVersion.assert().isEqualTo(1)
            it.skipped.assert().isEqualTo(range)
        }
        stock.available = AVAILABLE + 1
        retriedAndSettled()
        sales.commit("confirm-4", ConfirmOrder())
        eventually { handled.size == 2 }
        handled.assert().containsExactly(1, 4)

        // The retry's own commands are answered; another of the first version's may still be.
        row()!!.let {
            it.skipped.assert().isEqualTo(range)
            it.nextAttemptAt.assert().isEqualTo(inSevenDays())
        }
        sales.storedPast(version = 4)
        clock.advance(7.days - 1.milliseconds)
        scanned()
        row()!!.skipped.assert().isEqualTo(range)
        clock.advance(1.milliseconds)
        eventually { row() == null }
        handled.assert().containsExactly(1, 4)
    }

    @Test
    fun `(14) a later parking retried meanwhile should not end how long what was skipped is kept`(): Unit = runBlocking {
        stockNode().start()
        val sales = startedSales()
        val gate = closeGate()
        failing += listOf(2, 3)
        sales.place(order.id, AVAILABLE + 1)
        sales.commit("confirm-2", ConfirmOrder())
        eventually { row()?.parked == true }
        val range = checkNotNull(sales.skipOrder().skipped)
        range.assert().isEqualTo(SkippedRange.of(2, sequenceOf(2)))

        // A version whose handling sends nothing: its retry leaves nothing awaited.
        sales.commit("cancel-3", CancelOrder())
        eventually { row()?.parked == true }
        failing.clear()
        sales.parked.retry(SAGA, order).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        row()!!.let {
            it.parked.assert().isFalse()
            it.awaited.assert().isNull()
            it.nextAttemptAt.assert().isEqualTo(inSevenDays())
        }
        sales.storedPast(version = 3)
        row()!!.skipped.assert().isEqualTo(range)

        handled.clear()
        gate.complete(Unit)
        eventually { row()?.parked == true }
        stock.available = AVAILABLE + 1
        retriedAndSettled()
        // The third again, as whatever a retry reads past the version it is parked from; the second never.
        handled.assert().containsExactly(1, 3)
    }

    @Test
    fun `(15) a rejection read again after its execution was skipped should park nothing`(): Unit = runBlocking {
        val elsewhere = parkElsewhere()
        stockNode().start()
        val sales = startedSales()
        val mark = sales.parkedOrder().awaited!!.receipt!!
        val remains = sales.skipOrder()
        remains.skipped.assert().isEqualTo(SkippedRange.of(1, sequenceOf(1)))
        remains.awaited!!.let {
            it.commands.assert().isEmpty()
            it.receipt.assert().isEqualTo(mark)
        }
        val commandId = sent().single().id
        // By the mark alone, on a node whose log does not hold the order.
        elsewhere.parkRejectionOf(commandId, mark).assert().isTrue()
        row().assert().isEqualTo(remains)
        // Written to the topic twice, it comes past the mark: the execution was skipped all the same.
        val copy = ReceiptMark(mark.partition, mark.position + 1, mark.incarnation)
        sales.derivingPark().parkRejectionOf(commandId, copy).assert().isTrue()
        row().assert().isEqualTo(remains)

        clock.advance(1.minutes)
        scanned()
        row().assert().isEqualTo(remains)
        handled.assert().containsExactly(1)
        kinds().assert().containsExactly(ParkedNotice.Kind.PARKED)
    }

    @Test
    fun `(16) another command of a skipped execution rejected later should park nothing, and a new version's still does`():
        Unit = runBlocking {
        alsoReserved = listOf(SECOND_ITEM)
        val second = CompletableDeferred<Unit>().also { stock.gates[SECOND_ITEM] = it }
        stockNode().start()
        val sales = startedSales()
        sales.parkedOrder()
        val remains = sales.skipOrder()
        sales.storedPast(version = 1)
        handled.clear()

        second.complete(Unit)
        eventually { topics.messages(RECEIPTS).size == 2 }
        receiptsHandled()
        row().assert().isEqualTo(remains)
        clock.advance(1.minutes)
        scanned()
        row().assert().isEqualTo(remains)
        handled.assert().isEmpty()

        stock.available = 0
        sales.commit("confirm-2", ConfirmOrder())
        eventually { row()?.parked == true }
        row()!!.let {
            it.fromVersion.assert().isEqualTo(2)
            it.skipped.assert().isEqualTo(remains.skipped)
        }
        clock.advance(1.minutes)
        eventually { handled.size == 2 }
        handled.assert().containsExactly(2, 2)
    }

    @Test
    fun `(17) an earlier version should go on with the retries it made though a later one was skipped`(): Unit =
        runBlocking {
            stockNode().start()
            val sales = startedSales()
            sales.parkedOrder()
            val gate = closeGate()
            val awaited = checkNotNull(handedOver().awaited)
            awaited.retries.assert().isEqualTo(1)

            failing += 2
            sales.commit("confirm-2", ConfirmOrder())
            eventually { row()?.parked == true }
            row()!!.fromVersion.assert().isEqualTo(2)
            val range = SkippedRange.of(2, sequenceOf(2))
            sales.skipOrder().let {
                it.skipped.assert().isEqualTo(range)
                it.awaited.assert().isEqualTo(awaited)
                it.nextAttemptAt.assert().isEqualTo(inSevenDays())
            }
            failing.clear()
            handled.clear()

            gate.complete(Unit)
            eventually { row()?.parked == true }
            row()!!.let {
                it.fromVersion.assert().isEqualTo(1)
                it.retries.assert().isEqualTo(1)
                it.skipped.assert().isEqualTo(range)
            }
            stock.available = AVAILABLE + 1
            retriedAndSettled()
            handled.assert().containsExactly(1)
        }
}
