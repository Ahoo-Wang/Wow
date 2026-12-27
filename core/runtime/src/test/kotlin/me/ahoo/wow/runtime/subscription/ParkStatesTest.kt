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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean

/** The parking of a worker's aggregates: what it holds back, and the retry or skip running on each. */
class ParkStatesTest {
    private val x = cart("x")
    private val y = cart("y")

    /** The ledger entry of [ref] parked from version [ordinal], a log's ordinal. */
    private fun entry(ref: AggregateRef, ordinal: Int) =
        ParkedAggregate.of(SubscriptionId("shop", "parking"), ref, 0, ordinal, "failed", 0)

    private fun parking(vararg parked: Pair<AggregateRef, Long>) =
        ParkStates(
            parked.associate { (ref, ordinal) -> ref to entry(ref, ordinal.toInt()) },
            { it.fromVersion.toLong() },
        )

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
            parking.retrying(x, result, parkingId = "p-1")
            parking.running(x).assert().isSameAs(result)
            parking.running(x, parkingId = "p-1").assert().isSameAs(result)
            parking.running(
                x,
                hasLedgerEntry = false,
                parkingId = "p-2"
            )!!.await().assert().isEqualTo(RetryOutcome.STALE)
            parking.running(
                x,
                hasLedgerEntry = true,
                parkingId = "p-2"
            )!!.await().assert().isEqualTo(RetryOutcome.PARKED)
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
        parking.retriedCopy(x, 1).assert().isFalse()
        parking.retried(x, 5, throughSequence = 10)
        parking.retriedCount.assert().isEqualTo(1)
        parking.retriedCopy(x, 5).assert().isTrue()
        parking.retriedCopy(x, 6).assert().isFalse()
        parking.retriedCopyInLane(x, 4).assert().isTrue()
        parking.retriedCopyInLane(x, 6).assert().isFalse()
        // Every later entry is newer than what the retry read: no copy any more.
        parking.retriedCopy(x, 5).assert().isFalse()
        parking.retriedCount.assert().isEqualTo(0)
        // Advancing past the old sequence does not fail when the entry was already dropped in-lane.
        parking.advanceWatermark(10)
        parking.retriedCount.assert().isEqualTo(0)
        parking.retriedCopyInLane(y, 1).assert().isFalse()
    }

    @Test
    fun `retriedThrough drops entries once the watermark reaches their sequence (#8426)`() {
        val parking = ParkStates(emptyMap(), { it.fromVersion.toLong() }, watermark = 5L)
        // Already at or below the current watermark: never inserted.
        parking.retried(x, last = 2, throughSequence = 5)
        parking.retriedCount.assert().isEqualTo(0)
        parking.retriedCopy(x, 2).assert().isFalse()

        // Tracked while watermark is below their sequences, dropped in sequence order as watermark moves.
        parking.retried(x, last = 3, throughSequence = 10)
        parking.retried(y, last = 4, throughSequence = 20)
        // A second retry of x replaces its entry with a higher sequence: expiring 10 must keep 15.
        parking.retried(x, last = 5, throughSequence = 15)
        parking.retriedCount.assert().isEqualTo(2)

        parking.advanceWatermark(10)
        parking.retriedCount.assert().isEqualTo(2)
        parking.retriedCopy(x, 5).assert().isTrue()

        parking.advanceWatermark(15)
        parking.retriedCount.assert().isEqualTo(1)
        parking.retriedCopy(x, 5).assert().isFalse()
        parking.retriedCopy(y, 4).assert().isTrue()

        parking.advanceWatermark(25)
        parking.retriedCount.assert().isEqualTo(0)
        parking.retriedCopy(y, 4).assert().isFalse()
    }

    @Test
    fun `a worker drops retriedThrough entries once its watermark passes the retried sequence (#8426)`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val appender = Appender(log)
            val ledger = InMemoryFailureLedger()
            val fail = AtomicBoolean(true)
            val handled = Handled()
            val subscription = Subscription(
                "retried-bound",
                SubscriptionFilter("shop", events = setOf(ADDED)),
            ) { entry ->
                if (fail.get()) error("boom")
                handled.record(entry)
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val worker = SubscriptionWorker(
                    testGroup("group"),
                    subscription,
                    partition = 0,
                    LogSource(log),
                    ledger,
                    testOptions(maxAttempts = 1),
                    Clock.systemUTC(),
                    scope,
                    SignalSender.NONE,
                    checkpoint = 0L,
                    parked = emptyMap(),
                )
                // Append v1 of x and let it park at seq 1, then v2 (filtered out) and v3 (taken).
                appender.append("x")
                worker.accept(SourcedEntry(log.tail(0, null).first()))
                eventually { worker.watermark == 1L }
                appender.append("x", events = listOf(EventRecord("shop.cart.Ignored", 1, "{}")))
                appender.append("x")

                // Retry x while watermark is still 1: handles v1 and v3, records throughSequence = 3.
                fail.set(false)
                worker.retry(x, acceptGaps = false).assert().isEqualTo(RetryOutcome.RESOLVED)
                worker.retriedCount.assert().isEqualTo(1)
                handled.versionsOf("x").assert().containsExactly(1, 3)

                // Deliver seq 2 (filtered out) and seq 3 (retried copy): watermark passes 3 and drops x.
                worker.accept(SourcedEntry(log.tail(0, 1L).first()))
                eventually { worker.watermark == 2L }
                worker.retriedCount.assert().isEqualTo(1)
                worker.accept(SourcedEntry(log.tail(0, 2L).first()))
                eventually { worker.watermark == 3L }
                worker.retriedCount.assert().isEqualTo(0)
                handled.versionsOf("x").assert().containsExactly(1, 3)

                // Retrying an aggregate whose entries are already below the watermark leaves retriedThrough empty.
                fail.set(true)
                appender.append("y")
                worker.accept(SourcedEntry(log.tail(0, 3L).first()))
                eventually { worker.watermark == 4L }
                fail.set(false)
                worker.retry(y, acceptGaps = false).assert().isEqualTo(RetryOutcome.RESOLVED)
                worker.retriedCount.assert().isEqualTo(0)
                handled.versionsOf("y").assert().containsExactly(1)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a retry's copies are not skipped on admission while the aggregate is parked again`() {
        val parking = parking()
        parking.retried(x, 5, throughSequence = 10)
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
    fun `what skips discarded is passed over until the watermark is past all of it (#10763)`() {
        val parking = parking()
        parking.discard(x, null)
        parking.discarded(x, 1, 1).assert().isFalse()
        parking.discard(x, SkippedRange.of(5, 20))
        parking.discard(y, SkippedRange.of(1, 8))
        // From its ordinal on, and through its sequence: what comes before it, or was written after it, is handled.
        parking.discarded(x, 4, 19).assert().isFalse()
        parking.discarded(x, 5, 20).assert().isTrue()
        parking.discarded(x, 6, 21).assert().isFalse()
        parking.discarded(y, 1, 8).assert().isTrue()
        parking.discarded(cart("z"), 5, 20).assert().isFalse()
        // Another skip of the aggregate adds to it, and a parking that comes and goes takes nothing off.
        parking.discard(x, SkippedRange.of(2, 12))
        parking.park(x, 7, entry(x, 7))
        parking.resolved(x)
        parking.discarded(x, 2, 20).assert().isTrue()

        parking.advanceWatermark(19)
        parking.discarded(x, 2, 20).assert().isTrue()
        parking.advanceWatermark(20)
        parking.discarded(x, 2, 20).assert().isFalse()
        // Complete already, so nothing of it can arrive.
        parking.discard(x, SkippedRange.of(1, 20))
        parking.discarded(x, 1, 20).assert().isFalse()
    }

    @Test
    fun `an entry that only keeps what was skipped parks nothing, one that parks keeps both (#10763)`() {
        val range = SkippedRange.of(1, 9)
        val parking = ParkStates(
            mapOf(
                x to entry(x, 1).copyWith(parked = false, skipped = range),
                y to entry(y, 4).copyWith(skipped = range),
            ),
            { it.fromVersion.toLong() },
        )
        parking.tracks(x).assert().isFalse()
        parking.holds(x, 1).assert().isFalse()
        parking.discarded(x, 1, 9).assert().isTrue()
        parking.holds(y, 4).assert().isTrue()
        parking.discarded(y, 1, 9).assert().isTrue()
    }

    @Test
    fun `how far a parking holds entries back is known until it ends (#10763)`() {
        val parking = parking(x to 3L)
        parking.heldAt(y, 5L)
        parking.heldThrough(y).assert().isEqualTo(0L)
        parking.heldAt(x, 7L, told = true)
        parking.heldAt(x, 9L)
        parking.heldAt(x, 8L)
        fun known() = parking.heldThrough(x) to parking.toldThrough(x)
        known().assert().isEqualTo(9L to 7L)

        // Neither a skip the ledger did not take nor a retry that failed ends the parking.
        parking.skipping(x).assert().isTrue()
        parking.skipped(x, resolved = false)
        known().assert().isEqualTo(9L to 7L)
        val result = CompletableDeferred<RetryOutcome>()
        parking.retrying(x, result)
        parking.parkedAgain(x, result, 3L, entry(x, 3))
        known().assert().isEqualTo(9L to 7L)

        // A skip, a retry that resolves it, or the ledger having none of it any more does.
        parking.skipping(x).assert().isTrue()
        parking.skipped(x, resolved = true)
        known().assert().isEqualTo(0L to 0L)
        listOf({ parking.resolved(x) }, { parking.cleared(parking.heldOf(x)!!).assert().isTrue() }).forEach { end ->
            parking.park(x, 10L, entry(x, 10))
            parking.heldAt(x, 12L, told = true)
            known().assert().isEqualTo(12L to 12L)
            end()
            known().assert().isEqualTo(0L to 0L)
        }
    }

    @Test
    fun `a retry that changed nothing of its parking leaves it put back as it was queued (#10877)`() {
        val parked = entry(x, 2)
        fun retried(entry: ParkedAggregate, unchanged: Boolean = true): ParkStates.Held {
            val parking = parking(x to 2L)
            parking.putBack(parking.heldOf(x)!!, parked)
            val result = CompletableDeferred<RetryOutcome>()
            parking.retrying(x, result)
            parking.parkedAgain(x, result, 2L, entry, unchanged)
            return parking.heldOf(x)!!
        }

        retried(parked).putBack.assert().isTrue()
        // Handled again from there, or another parking of the aggregate.
        retried(parked, unchanged = false).putBack.assert().isFalse()
        retried(entry(x, 2)).putBack.assert().isFalse()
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
    fun `retrying keeps holding already-popped lane items from the parked ordinal while admission queues behind them`() {
        val parking = parking(x to 3L)
        val result = CompletableDeferred<RetryOutcome>()
        parking.retrying(x, result, fromOrdinal = 3L)
        // Queued, it holds nothing; running from a ledger entry, it holds its new entries from the parked ordinal, and
        // reads on past the last (#9782).
        parking.holds(x, 4).assert().isFalse()
        parking.holding(x, CompletableDeferred(), 3L) { entry(x, 3) }
        parking.holds(x, 4).assert().isFalse()
        parking.holding(x, result, 3L) { entry(x, 3) }
        parking.holds(x, 2).assert().isFalse()
        parking.holds(x, 4).assert().isTrue()
        parking.readsOn(x, CompletableDeferred(), handled = 3).assert().isFalse()
        parking.holds(x, 5).assert().isTrue()
        parking.readsOn(x, result, handled = 3).assert().isTrue()
        parking.readsOn(x, result, handled = null).assert().isTrue()
        // Once it has read on to them, it holds no more: newly admitted entries queue behind the retry.
        parking.readsOn(x, result, handled = 5).assert().isFalse()
        parking.holds(x, 6).assert().isFalse()
        parking.readsOn(x, result, handled = 5).assert().isFalse()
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

        // Even when not parked in memory yet, retrying with an explicit fromOrdinal protects already-popped items.
        val z = cart("z")
        parking.retrying(z, CompletableDeferred(), fromOrdinal = 5L)
        parking.holds(z, 5).assert().isFalse()
        parking.holdsInLane(z, 4).assert().isFalse()
        parking.holdsInLane(z, 5).assert().isTrue()
    }

    @Test
    fun `a parking put back is due at the next check until it is retried, and only while its holder stands (#10760)`() {
        val parking = parking(x to 3L)
        val holder = checkNotNull(parking.holderOf(x))
        parking.puttingBack(holder, CompletableDeferred()).assert().isTrue()
        parking.putBack(holder, entry(x, 3).copyWith(failedAt = 9))
        // It holds back what it did, by the entry stored, and the holder before is none any more.
        parking.holds(x, 3).assert().isTrue()
        parking.puttingBack(holder, CompletableDeferred()).assert().isFalse()
        parking.putBack(holder, entry(x, 3))
        val due = parking.heldBack().single()
        due.putBack.assert().isTrue()
        due.entry.failedAt.assert().isEqualTo(9)

        // A retry holds nothing until it runs; then it goes on from what is put back meanwhile, and holds on.
        val result = CompletableDeferred<RetryOutcome>()
        parking.retrying(x, result, fromOrdinal = 3L)
        parking.holderOf(x).assert().isNull()
        parking.holding(x, result, 3L) { due.entry }
        val running = checkNotNull(parking.holderOf(x))
        running.entry.assert().isEqualTo(due.entry)
        running.putBack.assert().isFalse()
        val put = CompletableDeferred<ParkedAggregate?>()
        parking.puttingBack(running, put).assert().isTrue()
        parking.putBack(running, entry(x, 3))
        parking.holds(x, 4).assert().isTrue()
        parking.putBackOf(x, CompletableDeferred()).assert().isNull()
        parking.putBackOf(x, result).assert().isSameAs(put)
        // Once it has read past what it held, its end resolves the parking: nothing puts that back any more.
        parking.readsOn(x, result, handled = 4).assert().isFalse()
        parking.puttingBack(running, CompletableDeferred()).assert().isFalse()
        parking.tracks(x).assert().isTrue()
        parking.resolved(x)
        parking.tracks(x).assert().isFalse()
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

    @Test
    fun `SubscriptionWorker records a wrapped fatal error escaping a lane with its partition`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        val fatals = me.ahoo.wow.runtime.health.NodeFatals("node-nested")
        val failingObserver = object : me.ahoo.wow.spi.observation.Observer {
            override fun handling(
                group: me.ahoo.wow.spi.subscription.CheckpointGroup,
                subscription: String,
                context: String,
                stream: me.ahoo.wow.spi.log.EventStreamRecord,
                trace: Map<String, String>,
                topic: String?,
            ): me.ahoo.wow.spi.observation.Observation =
                throw IllegalStateException("wrapped", OutOfMemoryError("worker-oom"))
        }
        val subscription = Subscription("nested-fatal", SubscriptionFilter("shop", events = setOf(ADDED))) {}
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + fatals.handler)
        try {
            val worker = SubscriptionWorker(
                testGroup("group"),
                subscription,
                partition = 3,
                LogSource(log),
                InMemoryFailureLedger(),
                testOptions(maxAttempts = 1),
                Clock.systemUTC(),
                scope,
                SignalSender.NONE,
                checkpoint = 0L,
                parked = emptyMap(),
                observer = failingObserver,
                fatals = fatals,
            )
            appender.append("x")
            worker.accept(SourcedEntry(log.tail(0, null).first()))
            eventually { fatals.isFatal }
            val expected = me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component.SUBSCRIPTION
            fatals.first!!.component.assert().isEqualTo(expected)
            fatals.first!!.partition.assert().isEqualTo(3)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `retryForever rethrows a wrapped fatal error instead of retrying forever`(): Unit = runBlocking {
        val ledgerClass = me.ahoo.wow.spi.ledger.FailureLedger::class.java
        val failingLedger = java.lang.reflect.Proxy.newProxyInstance(
            ledgerClass.classLoader,
            arrayOf(ledgerClass),
        ) { _, _, _ -> throw IllegalStateException("wrapped", OutOfMemoryError("ledger-oom")) }
            as me.ahoo.wow.spi.ledger.FailureLedger
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        val fatals = me.ahoo.wow.runtime.health.NodeFatals("node-retry")
        val subscription = Subscription("retry-fatal", SubscriptionFilter("shop", events = setOf(ADDED))) {
            error("trigger-park")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + fatals.handler)
        try {
            val worker = SubscriptionWorker(
                testGroup("group"),
                subscription,
                partition = 4,
                LogSource(log),
                failingLedger,
                testOptions(maxAttempts = 1),
                Clock.systemUTC(),
                scope,
                SignalSender.NONE,
                checkpoint = 0L,
                parked = emptyMap(),
                fatals = fatals,
            )
            appender.append("x")
            worker.accept(SourcedEntry(log.tail(0, null).first()))
            eventually { fatals.isFatal }
            val expected = me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component.SUBSCRIPTION
            fatals.first!!.component.assert().isEqualTo(expected)
            fatals.first!!.partition.assert().isEqualTo(4)
        } finally {
            scope.cancel()
        }
    }
}
