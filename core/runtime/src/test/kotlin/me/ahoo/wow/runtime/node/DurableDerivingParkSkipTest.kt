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
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.command.AVAILABLE
import me.ahoo.wow.runtime.command.CancelOrder
import me.ahoo.wow.runtime.command.ConfirmOrder
import me.ahoo.wow.runtime.command.ORDER
import me.ahoo.wow.runtime.command.SALES
import me.ahoo.wow.runtime.command.TENANT
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Interaction between operator skips and cross-context rejection parking ([DerivingPark],
 * [me.ahoo.wow.runtime.subscription.ParkedSkipRun], [me.ahoo.wow.spi.ledger.RemainsTransitionsKt]): seven-day retention
 * on log sagas, absorbing duplicate and sibling rejections of a skipped execution, preserving an earlier version's
 * awaited retry budget across a later version's skip, and parking a rejected version that was handled though it lies
 * in the range skipped.
 */
internal class DurableDerivingParkSkipTest : DurableDerivingParkFixtures() {
    @Test
    fun `(13) what was skipped should be passed over by the retry of a rejection that comes long after, for seven days`():
        Unit = runBlocking {
        stockNode().start()
        val sales = startedSales()
        val gate = closeGate()
        failingVersions += 2
        sales.place(order.id, AVAILABLE + 1)
        sales.commit("confirm-2", ConfirmOrder())
        sales.commit("confirm-3", ConfirmOrder())
        val range = SkippedRange.of(2, sequenceOf(3))
        eventually { row()?.heldThrough == range.through }
        sales.skipOrder().let {
            it.skipped.assert().isEqualTo(range)
            it.nextAttemptAt.assert().isEqualTo(inSevenDays())
        }
        failingVersions.clear()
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
        failingVersions += listOf(2, 3)
        sales.place(order.id, AVAILABLE + 1)
        sales.commit("confirm-2", ConfirmOrder())
        eventually { row()?.parked == true }
        val range = checkNotNull(sales.skipOrder().skipped)
        range.assert().isEqualTo(SkippedRange.of(2, sequenceOf(2)))

        // A version whose handling sends nothing: its retry leaves nothing awaited.
        sales.commit("cancel-3", CancelOrder())
        eventually { row()?.parked == true }
        failingVersions.clear()
        sales.parked.retry(SAGA, order).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        row()!!.let {
            it.parked.assert().isFalse()
            it.awaited!!.commands.assert().isEmpty()
            it.awaited!!.skippedVersions.assert().isEqualTo(setOf(2))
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
            it.skippedVersions.assert().isEqualTo(setOf(1))
        }
        val commandId = sent().single().id
        LoggedEvents.of<DerivingPark>().use { logged ->
            fun saysSkipped() = logged.messages.count { "an operator skipped that version" in it }
            // Told by the mark, it says nothing.
            elsewhere.parkRejectionOf(commandId, mark).assert().isTrue()
            row().assert().isEqualTo(remains)
            saysSkipped().assert().isEqualTo(0)
            // Written to the topic twice, it comes past the mark: the execution was skipped all the same, as a node
            // whose log does not hold the order tells too.
            listOf(sales.derivingPark(), elsewhere).forEach { park ->
                val copy = ReceiptMark(mark.partition, mark.position + 1, mark.incarnation)
                park.parkRejectionOf(commandId, copy).assert().isTrue()
                row().assert().isEqualTo(remains)
            }
            saysSkipped().assert().isEqualTo(2)
        }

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

            failingVersions += 2
            sales.commit("confirm-2", ConfirmOrder())
            eventually { row()?.parked == true }
            row()!!.fromVersion.assert().isEqualTo(2)
            val range = SkippedRange.of(2, sequenceOf(2))
            sales.skipOrder().let {
                it.skipped.assert().isEqualTo(range)
                it.awaited.assert().isEqualTo(awaited.copyWith(skippedVersions = setOf(2)))
                it.nextAttemptAt.assert().isEqualTo(inSevenDays())
            }
            failingVersions.clear()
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

    @Test
    fun `(18) a version handled between two skips should go on with the retries it made once rejected again`(): Unit =
        runBlocking {
            stockNode().start()
            val sales = startedSales()
            sales.firstSkipped()
            // The second is handled, and what it sent is rejected: it parks beside what was skipped.
            stock.available = 0
            sales.commit("confirm-2", ConfirmOrder())
            eventually { row()?.let { it.parked && it.nextAttemptAt != null } == true }
            row()!!.fromVersion.assert().isEqualTo(2)
            val gate = closeGate(CONFIRMED_ITEM)
            val awaited = checkNotNull(handedOver().awaited)
            awaited.version.assert().isEqualTo(2)
            awaited.retries.assert().isEqualTo(1)
            awaited.commands.assert().hasSize(1)
            awaited.skippedVersions.assert().isEqualTo(setOf(1))

            failingVersions += 3
            sales.commit("confirm-3", ConfirmOrder())
            eventually { row()?.parked == true }
            row()!!.fromVersion.assert().isEqualTo(3)
            val range = SkippedRange.of(1, sequenceOf(3))
            sales.skipOrder().let {
                it.skipped.assert().isEqualTo(range)
                it.awaited.assert().isEqualTo(awaited.copyWith(skippedVersions = setOf(1, 3)))
                it.nextAttemptAt.assert().isEqualTo(inSevenDays())
            }

            secondParksAndIsRetried(gate, range, skippedVersions = setOf(1, 3), retries = 1)
        }

    @Test
    fun `(19) a version handled before the parking skipped was made should park once it is rejected`(): Unit =
        runBlocking {
            stock.available = 0
            val first = closeGate()
            val second = closeGate(CONFIRMED_ITEM)
            stockNode().start()
            val sales = startedSales()
            sales.place(order.id, 1)
            sales.commit("confirm-2", ConfirmOrder())
            eventually { handled.size == 2 }

            first.complete(Unit)
            // Scheduled once its worker is told of it: the third is held back behind it.
            eventually { row()?.let { it.parked && it.nextAttemptAt != null } == true }
            row()!!.fromVersion.assert().isEqualTo(1)
            sales.commit("confirm-3", ConfirmOrder())
            val range = SkippedRange.of(1, sequenceOf(3))
            eventually { row()?.heldThrough == range.through }
            sales.skipOrder().let {
                it.skipped.assert().isEqualTo(range)
                it.awaited!!.skippedVersions.assert().isEqualTo(setOf(1))
            }
            handled.assert().containsExactly(1, 2)

            // The skip discarded the third, held back, and the first: the second was handled, and still is to be.
            secondParksAndIsRetried(second, range, skippedVersions = setOf(1), retries = 0)
        }

    @Test
    fun `(20) a first attempt between two skips should park once it is rejected after the second`(): Unit =
        runBlocking {
            stockNode().start()
            val sales = startedSales()
            sales.firstSkipped()
            stock.available = 0
            val gate = closeGate(CONFIRMED_ITEM)
            failingVersions += 3
            sales.commit("confirm-2", ConfirmOrder())
            sales.commit("confirm-3", ConfirmOrder())
            eventually { row()?.parked == true }
            row()!!.fromVersion.assert().isEqualTo(3)
            val range = SkippedRange.of(1, sequenceOf(3))
            sales.skipOrder().skipped.assert().isEqualTo(range)

            secondParksAndIsRetried(gate, range, skippedVersions = setOf(1, 3), retries = 0)
        }

    @Test
    fun `(21) skipping a parking moved back from version 2 to version 1 should absorb a late rejection from version 2`():
        Unit = runBlocking {
        stock.available = 0
        alsoConfirmed = listOf(SECOND_ITEM)
        val firstGate = closeGate()
        val secondLateGate = closeGate(SECOND_ITEM)
        stockNode().start()
        val sales = startedSales()

        // Version 1 sends c1 (gated). Version 2 sends CONFIRMED_ITEM (rejects immediately -> parks at v2) and
        // SECOND_ITEM (gated).
        sales.place(order.id, 1)
        sales.commit("confirm-2", ConfirmOrder())
        eventually { row()?.let { it.parked && it.fromVersion == 2 } == true }

        // Now c1 (from v1) is rejected -> moves the parking back from v2 to v1, covering displaced v2.
        firstGate.complete(Unit)
        eventually { row()?.let { it.parked && it.fromVersion == 1 } == true }
        row()!!.awaited!!.coveredVersions.assert().isEqualTo(setOf(2))

        // Operator skips the parking at v1: skippedVersions captures both 1 and displaced 2.
        val remains = sales.skipOrder()
        remains.awaited!!.skippedVersions.assert().isEqualTo(setOf(1, 2))
        remains.awaited!!.coveredVersions.assert().isEmpty()
        sales.storedPast(version = 2)
        handled.clear()

        // Late rejection of SECOND_ITEM from discarded v2 arrives: absorbed, v2 is never parked or handled again.
        secondLateGate.complete(Unit)
        eventually { topics.messages(RECEIPTS).size == 3 }
        receiptsHandled()
        row().assert().isEqualTo(remains)
        clock.advance(1.minutes)
        scanned()
        row().assert().isEqualTo(remains)
        handled.assert().isEmpty()
    }

    @Test
    fun `(22) skipping a parking at version 1 that absorbed version 2's rejection should absorb a later rejection from version 2`():
        Unit = runBlocking {
        stock.available = 0
        alsoConfirmed = listOf(SECOND_ITEM)
        val firstGate = closeGate()
        val confirmedGate = closeGate(CONFIRMED_ITEM)
        val secondLateGate = closeGate(SECOND_ITEM)
        stockNode().start()
        val sales = startedSales()

        // Version 1 sends c1 (gated); version 2 sends CONFIRMED_ITEM and SECOND_ITEM (both gated).
        sales.place(order.id, 1)
        sales.commit("confirm-2", ConfirmOrder())
        eventually { handled.size == 2 }

        // Swapped order vs (21): c1 (v1) rejects FIRST -> parks at v1.
        firstGate.complete(Unit)
        eventually { row()?.let { it.parked && it.fromVersion == 1 } == true }

        // Next CONFIRMED_ITEM (v2) rejects SECOND -> absorbed into coveredVersions while parking stays at v1.
        confirmedGate.complete(Unit)
        eventually { row()?.awaited?.coveredVersions == setOf(2) }
        row()!!.fromVersion.assert().isEqualTo(1)

        // Operator skips: skippedVersions captures both 1 and covered 2.
        val remains = sales.skipOrder()
        remains.awaited!!.skippedVersions.assert().isEqualTo(setOf(1, 2))
        remains.awaited!!.coveredVersions.assert().isEmpty()
        sales.storedPast(version = 2)
        handled.clear()

        // Late rejection of SECOND_ITEM from discarded v2 arrives: absorbed, v2 is never parked or handled again.
        secondLateGate.complete(Unit)
        eventually { topics.messages(RECEIPTS).size == 3 }
        receiptsHandled()
        row().assert().isEqualTo(remains)
        clock.advance(1.minutes)
        scanned()
        row().assert().isEqualTo(remains)
        handled.assert().isEmpty()
    }

    @Test
    fun `(23) a rejection absorbed inside a skipped range should be retried`(): Unit =
        rejectedInsideSkippedRange(heldBehind = true, reversedArrival = false)

    @Test
    fun `(24) a rejection displaced inside a skipped range should be retried`(): Unit =
        rejectedInsideSkippedRange(heldBehind = true, reversedArrival = true)

    @Test
    fun `(25) two rejections after a skip with nothing held behind should both be retried`(): Unit =
        rejectedInsideSkippedRange(heldBehind = false, reversedArrival = false)

    private fun rejectedInsideSkippedRange(heldBehind: Boolean, reversedArrival: Boolean): Unit = runBlocking {
        stock.available = 0
        confirmedItemOf = { "o-1-confirmed-$it" }
        val gate1 = closeGate()
        val gate2 = closeGate("o-1-confirmed-2")
        val gate3 = closeGate("o-1-confirmed-3")
        stockNode().start()
        val sales = startedSales()

        sales.place(order.id, 1)
        sales.commit("confirm-2", ConfirmOrder())
        sales.commit("confirm-3", ConfirmOrder())
        eventually { handled.size == 3 }

        gate1.complete(Unit)
        eventually { row()?.let { it.parked && it.nextAttemptAt != null } == true }
        if (heldBehind) {
            sales.commit("confirm-4", ConfirmOrder())
            eventually { row()?.heldThrough == sequenceOf(4) }
        }
        val expectedRange = SkippedRange.of(1, sequenceOf(if (heldBehind) 4 else 1))
        sales.skipOrder().let {
            it.skipped.assert().isEqualTo(expectedRange)
            it.awaited!!.skippedVersions.assert().isEqualTo(setOf(1))
        }
        handled.clear()

        if (reversedArrival) {
            gate3.complete(Unit)
            eventually { row()?.let { it.parked && it.fromVersion == 3 } == true }
            gate2.complete(Unit)
        } else {
            gate2.complete(Unit)
            eventually { row()?.let { it.parked && it.fromVersion == 2 } == true }
            gate3.complete(Unit)
        }
        eventually { row()?.let { it.parked && it.fromVersion == 2 && it.awaited?.coveredVersions == setOf(3) } == true }
        receiptsHandled()

        stock.available = AVAILABLE
        retriedAndSettled()
        scanned()
        handled.assert().containsExactly(2, 3)
        committedOf("o-1-confirmed-2").assert().isEqualTo(1)
        committedOf("o-1-confirmed-3").assert().isEqualTo(1)
        committedOf("o-1-confirmed-4").assert().isEqualTo(0)
    }

    @Test
    fun `(26) a retry from an earlier version should pass over a covered version an operator skipped`(): Unit =
        runBlocking {
            stock.available = 0
            confirmedItemOf = { "o-1-confirmed-$it" }
            val gate1 = closeGate()
            val gate2 = closeGate("o-1-confirmed-2")
            val gate3 = closeGate("o-1-confirmed-3")
            stockNode().start()
            val sales = startedSales()

            sales.place(order.id, 1)
            sales.commit("confirm-2", ConfirmOrder())
            sales.commit("confirm-3", ConfirmOrder())
            eventually { handled.size == 3 }

            gate2.complete(Unit)
            eventually { row()?.let { it.parked && it.fromVersion == 2 } == true }
            gate3.complete(Unit)
            eventually { row()?.let { it.parked && it.awaited?.coveredVersions == setOf(3) } == true }

            val skipped = sales.skipOrder()
            skipped.skipped.assert().isEqualTo(SkippedRange.of(2, sequenceOf(3)))
            skipped.awaited!!.skippedVersions.assert().isEqualTo(setOf(2, 3))
            handled.clear()

            gate1.complete(Unit)
            eventually { row()?.let { it.parked && it.fromVersion == 1 } == true }
            stock.available = AVAILABLE
            retriedAndSettled()
            handled.assert().containsExactly(1)
            committedOf(order.id).assert().isEqualTo(1)
            committedOf("o-1-confirmed-2").assert().isEqualTo(0)
            committedOf("o-1-confirmed-3").assert().isEqualTo(0)
        }

    @Test
    fun `(27) a restart below a skipped covered version should not handle the covered version again`(): Unit =
        runBlocking {
            stock.available = 0
            confirmedItemOf = { "o-1-confirmed-$it" }
            val partition = Partitioner.partitionOf(order, PARTITIONS)
            val blocker = (2..1_000).map { ORDER.ref(TENANT, "o-$it") }
                .first { Partitioner.partitionOf(it, PARTITIONS) == partition }
            val blockerEntered = CompletableDeferred<Unit>()
            val releaseBlocker = CompletableDeferred<Unit>()
            beforeHandle = { ref, _ ->
                if (ref == blocker) {
                    blockerEntered.complete(Unit)
                    releaseBlocker.await()
                }
            }
            val gate1 = closeGate()
            val gate2 = closeGate("o-1-confirmed-2")
            stockNode().start()
            val first = startedSales("sales-1")

            // Blocker sits below order in the same partition, keeping the stored checkpoint at 0 across the skip.
            first.place(blocker.id, 1)
            blockerEntered.await()

            first.place(order.id, 1)
            first.commit("confirm-2", ConfirmOrder())
            eventually { handled.size == 2 }

            gate2.complete(Unit)
            eventually { row()?.let { it.parked && it.fromVersion == 2 } == true }
            gate1.complete(Unit)
            eventually {
                row()?.let { it.parked && it.fromVersion == 1 && it.awaited?.coveredVersions == setOf(2) } == true
            }

            val skipped = first.skipOrder()
            skipped.skipped.assert().isEqualTo(SkippedRange.of(1, sequenceOf(2)))
            skipped.awaited!!.skippedVersions.assert().isEqualTo(setOf(1, 2))
            val group = first.sagas().group
            first.stop()
            releaseBlocker.complete(Unit)

            // Stored checkpoint never passed order's version 1: sales-2 restarts below both v1 and covered v2.
            val stored = salesBackends.backends(SALES).checkpoints.loadCheckpoint(group, SAGA.name, partition)
            (stored == null || stored.position < sequenceOf(1)).assert().isTrue()
            beforeHandle = { _, _ -> }
            handled.clear()
            stock.available = AVAILABLE

            val second = startedSales("sales-2")
            second.commit("confirm-3", ConfirmOrder())
            eventually { committedOf("o-1-confirmed-3") == 1 }
            handled.assert().containsExactly(3)
            committedOf(order.id).assert().isEqualTo(0)
            committedOf("o-1-confirmed-2").assert().isEqualTo(0)
        }

    /** Places the order, whose handling fails, and skips that. */
    private suspend fun ServiceNode.firstSkipped() {
        failingVersions += 1
        place(order.id, 1)
        eventually { row()?.parked == true }
        skipOrder().let {
            it.skipped.assert().isEqualTo(SkippedRange.of(1, sequenceOf(1)))
            it.awaited!!.skippedVersions.assert().isEqualTo(setOf(1))
        }
        failingVersions.clear()
    }

    /**
     * Opens [gate], behind which stock rejects what the order's second version sent, though that version lies in the
     * [range] skipped: it parks the order with its [retries], and its retry handles it alone.
     */
    private suspend fun secondParksAndIsRetried(
        gate: CompletableDeferred<Unit>,
        range: SkippedRange,
        skippedVersions: Set<Int>,
        retries: Int,
    ) {
        failingVersions.clear()
        handled.clear()
        gate.complete(Unit)
        eventually { row()?.parked == true }
        row()!!.let {
            it.fromVersion.assert().isEqualTo(2)
            it.retries.assert().isEqualTo(retries)
            it.skipped.assert().isEqualTo(range)
            it.awaited!!.skippedVersions.assert().isEqualTo(skippedVersions)
        }

        stock.available = AVAILABLE
        retriedAndSettled()
        handled.assert().containsExactly(2)
        committedOf(CONFIRMED_ITEM).assert().isEqualTo(1)
        row()!!.let {
            it.skipped.assert().isEqualTo(range)
            it.awaited!!.skippedVersions.assert().isEqualTo(skippedVersions)
        }
    }
}
