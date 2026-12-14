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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test

/** The parking of a worker's aggregates: what it holds back, and the retry or skip running on each. */
class ParkStatesTest {
    private val x = cart("x")
    private val y = cart("y")

    /** The ledger entry of [ref] parked from version [ordinal], a log's ordinal. */
    private fun entry(ref: AggregateRef, ordinal: Int) =
        ParkedAggregate(SubscriptionId("shop", "parking"), ref, 0, ordinal, "failed", 0)

    private fun parking(vararg parked: Pair<AggregateRef, Long>) =
        ParkStates(parked.associate { (ref, ordinal) -> ref to entry(ref, ordinal.toInt()) }) {
            it.fromVersion.toLong()
        }

    @Test
    fun `a parked aggregate is held from its parked ordinal on, an earlier parking keeping the earlier one`() {
        val parking = parking(x to 3L)
        parking.holds(x, 2).assert().isFalse()
        parking.holds(x, 3).assert().isTrue()
        parking.holds(y, 1).assert().isFalse()
        parking.park(x, 5, entry(x, 5))
        parking.holds(x, 3).assert().isTrue()
        parking.park(x, 2, entry(x, 2))
        parking.holds(x, 2).assert().isTrue()
        parking.park(y, 4, entry(y, 4))
        parking.holds(y, 4).assert().isTrue()
        parking.holds(y, 3).assert().isFalse()
    }

    @Test
    fun `an aggregate that held back an entry is due at the next check, then every RECHECK checks while parked`() {
        val parking = parking(x to 3L, y to 1L)
        parking.heldBack().assert().isEmpty()
        parking.holds(x, 4).assert().isTrue()
        parking.heldBack().map { it.ref }.assert().containsExactly(x)
        // Checked: not due again until RECHECK checks later, unless it holds back another entry.
        repeat((ParkStates.RECHECK - 1).toInt()) { parking.heldBack().assert().isEmpty() }
        parking.heldBack().map { it.ref }.assert().containsExactly(x)
        parking.holds(x, 5)
        parking.heldBack().map { it.ref }.assert().containsExactly(x)
        // A retry running keeps its turn, which comes once it fails and the aggregate is parked again.
        val retry = CompletableDeferred<RetryOutcome>()
        parking.retrying(x, retry)
        repeat(ParkStates.RECHECK.toInt()) { parking.heldBack().assert().isEmpty() }
        parking.parkedAgain(x, retry, 3, entry(x, 3))
        parking.heldBack().map { it.ref }.assert().containsExactly(x)
        // Resolved, it is dropped: parked again later, it is due only once it holds back an entry again.
        parking.resolved(x)
        repeat(ParkStates.RECHECK.toInt() + 1) { parking.heldBack().assert().isEmpty() }
        parking.park(x, 3, entry(x, 3))
        parking.heldBack().assert().isEmpty()
    }

    @Test
    fun `a retry holds nothing back, is answered by the one running, and a failed one parks again`(): Unit =
        runBlocking {
            val parking = parking(x to 3L)
            parking.running(x).assert().isNull()
            val result = CompletableDeferred<RetryOutcome>()
            parking.retrying(x, result, failedAt = 100L)
            parking.running(x).assert().isSameAs(result)
            parking.running(x, failedAt = 100L).assert().isSameAs(result)
            parking.running(x, hasLedgerEntry = false, failedAt = 200L)!!.await().assert().isEqualTo(RetryOutcome.STALE)
            parking.running(x, hasLedgerEntry = true, failedAt = 200L)!!.await().assert().isEqualTo(RetryOutcome.PARKED)
            // New entries queue behind the retry instead of being skipped; a park meanwhile is the retry's to settle.
            parking.holds(x, 9).assert().isFalse()
            parking.park(x, 1, entry(x, 1))
            parking.holds(x, 1).assert().isFalse()
            // Another retry's result does not restore it.
            parking.parkedAgain(x, CompletableDeferred(), 4, entry(x, 4))
            parking.holds(x, 9).assert().isFalse()
            parking.parkedAgain(x, result, 4, entry(x, 4))
            parking.holds(x, 4).assert().isTrue()
            parking.holds(x, 3).assert().isFalse()
        }

    @Test
    fun `a resolved retry skips later copies of what it handled, until a newer entry arrives in the lane`() {
        val parking = parking(x to 3L)
        parking.retrying(x, CompletableDeferred())
        parking.resolved(x)
        parking.retried(x, null)
        parking.retriedCopy(x, 1).assert().isFalse()
        parking.retried(x, 5)
        parking.retriedCopy(x, 5).assert().isTrue()
        parking.retriedCopy(x, 6).assert().isFalse()
        parking.retriedCopyInLane(x, 4).assert().isTrue()
        parking.retriedCopyInLane(x, 6).assert().isFalse()
        // Every later entry is newer than what the retry read: no copy any more.
        parking.retriedCopy(x, 5).assert().isFalse()
        parking.retriedCopyInLane(y, 1).assert().isFalse()
    }

    @Test
    fun `a retry's copies are not skipped on admission while the aggregate is parked again`() {
        val parking = parking()
        parking.retried(x, 5)
        parking.park(x, 7, entry(x, 7))
        parking.retriedCopy(x, 4).assert().isFalse()
        parking.holds(x, 7).assert().isTrue()
    }

    @Test
    fun `a retry and a skip of one aggregate exclude each other`(): Unit = runBlocking {
        val parking = parking(x to 3L)
        parking.skipping(x).assert().isTrue()
        // The parked entries stay skipped while it runs; a retry meanwhile answers PARKED, a second skip is refused.
        parking.holds(x, 3).assert().isTrue()
        parking.running(x)!!.await().assert().isEqualTo(RetryOutcome.PARKED)
        parking.skipping(x).assert().isFalse()
        // A parking while it runs is kept for its end (#7412): from the earlier ordinal, 1, the entries stay skipped.
        parking.park(x, 1, entry(x, 1))
        parking.holds(x, 1).assert().isTrue()
        parking.park(x, 2, entry(x, 2))
        parking.holds(x, 1).assert().isTrue()
        parking.skipped(x, resolved = true)
        parking.holds(x, 3).assert().isFalse()
        parking.running(x).assert().isNull()

        parking.retrying(y, CompletableDeferred())
        parking.skipping(y).assert().isFalse()
    }

    @Test
    fun `a skip whose ledger write failed leaves the aggregate as it found it`() {
        val parking = parking(x to 3L)
        parking.skipping(x).assert().isTrue()
        parking.skipped(x, resolved = false)
        parking.holds(x, 3).assert().isTrue()
        // An aggregate the worker did not hold, skipped by its ledger entry alone: nothing to restore.
        parking.skipping(y).assert().isTrue()
        parking.holds(y, 1).assert().isFalse()
        parking.skipped(y, resolved = false)
        parking.holds(y, 1).assert().isFalse()
        parking.running(y).assert().isNull()
        // Ending a skip that does not run changes nothing.
        parking.skipped(x, resolved = true)
        parking.holds(x, 3).assert().isTrue()
    }

    @Test
    fun `a skip that resolves nothing leaves the aggregate parked by the parking made while it ran`() {
        // Claimed with no parking held, as after a retry resolved it; the entry its lane ran before it then parked.
        val parking = parking()
        parking.skipping(x).assert().isTrue()
        parking.park(x, 5, entry(x, 5))
        parking.skipped(x, resolved = false)
        parking.holds(x, 4).assert().isFalse()
        parking.holds(x, 5).assert().isTrue()
        parking.heldOf(x)!!.entry.fromVersion.assert().isEqualTo(5)
    }

    @Test
    fun `retrying and replaying keep holding already-popped lane items from the parked ordinal while admission queues behind them`() {
        val parking = parking(x to 3L)
        val result = CompletableDeferred<RetryOutcome>()
        parking.retrying(x, result, fromOrdinal = 3L)
        // Admission sees holds == false so newly admitted entries queue behind the retry.
        parking.holds(x, 3).assert().isFalse()
        // Already-popped live items in the lane at or above the parked ordinal stay held back (#8231).
        parking.holdsInLane(x, 2).assert().isFalse()
        parking.holdsInLane(x, 3).assert().isTrue()
        parking.holdsInLane(x, 4).assert().isTrue()
        // An earlier park while retrying lowers the in-lane hold without making holds true.
        parking.park(x, 2, entry(x, 2))
        parking.holds(x, 2).assert().isFalse()
        parking.holdsInLane(x, 2).assert().isTrue()
        parking.holdsInLane(x, 1).assert().isFalse()
        // Resolved clears the in-lane hold.
        parking.resolved(x)
        parking.holdsInLane(x, 3).assert().isFalse()

        // Same for replaying a parking resolved elsewhere.
        parking.park(y, 4, entry(y, 4))
        val held = checkNotNull(parking.heldOf(y))
        parking.replaying(held, CompletableDeferred()).assert().isTrue()
        parking.holds(y, 4).assert().isFalse()
        parking.holdsInLane(y, 3).assert().isFalse()
        parking.holdsInLane(y, 4).assert().isTrue()

        // Even when not parked in memory yet, retrying with an explicit fromOrdinal protects already-popped items.
        val z = cart("z")
        parking.retrying(z, CompletableDeferred(), fromOrdinal = 5L)
        parking.holds(z, 5).assert().isFalse()
        parking.holdsInLane(z, 4).assert().isFalse()
        parking.holdsInLane(z, 5).assert().isTrue()
    }

    @Test
    fun `retriedInRun marks handled copies during an active retry and preserves them across a park (#8967)`() {
        val parking = parking(x to 3L)
        // Ignored when not retrying.
        parking.retriedInRun(x, 3L, 4L)
        parking.retriedCopy(x, 3L).assert().isFalse()

        val result = CompletableDeferred<RetryOutcome>()
        parking.retrying(x, result, fromOrdinal = 3L)
        parking.retriedCopy(x, 3L).assert().isFalse()

        parking.retriedInRun(x, 3L, 4L)
        parking.retriedCopy(x, 2L).assert().isFalse()
        parking.retriedCopy(x, 3L).assert().isTrue()
        parking.retriedCopy(x, 4L).assert().isTrue()
        parking.retriedCopy(x, 5L).assert().isFalse()

        // Widening the range and lowering heldInLaneFrom via park() preserves the handled range.
        parking.retriedInRun(x, 2L, 6L)
        parking.park(x, 1L, entry(x, 1))
        parking.retriedCopy(x, 1L).assert().isFalse()
        parking.retriedCopy(x, 2L).assert().isTrue()
        parking.retriedCopy(x, 6L).assert().isTrue()
        parking.retriedCopy(x, 7L).assert().isFalse()

        // Restoring parked clears the active retry range.
        parking.parkedAgain(x, result, 4L, entry(x, 4))
        parking.retriedCopy(x, 3L).assert().isFalse()
    }
}
