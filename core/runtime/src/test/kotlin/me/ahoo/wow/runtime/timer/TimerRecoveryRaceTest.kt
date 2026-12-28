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

package me.ahoo.wow.runtime.timer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * An operator's retry or skip of a target and a parking of one of its timers, at once: the target keeps its ledger
 * entry while a timer of it is PARKED, whichever of the two writes last. Each interleaving is held at the store's or the
 * ledger's call by a gate, with the real runner, loop, store and ledger.
 */
class TimerRecoveryRaceTest : TimerRunnerFixtures() {
    private val parkedId = SubscriptionId(SHOP, TimerOptions.PARKED_SUBSCRIPTION)

    /** Reached by an operator's resolve of the ledger entry, which then waits for [resolving]. */
    private val atResolve = CompletableDeferred<Unit>()
    private val resolving = CompletableDeferred<Unit>()

    /** The ledger, its operator's resolve held at [resolving]. */
    private val heldResolve = object : FailureLedger by ledger {
        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            if (before != null && after == null) {
                atResolve.complete(Unit)
                resolving.await()
            }
            return ledger.replace(before, after)
        }
    }

    /** Reached by a parking's PARKED write, which then waits for [parkingWrite]. */
    private val atParking = CompletableDeferred<Unit>()
    private val parkingWrite = CompletableDeferred<Unit>()

    /** Whether the next PARKED write's answer is lost: the write lands, then the call throws. */
    private var replyLost = false

    /** The store, its PARKED writes held at [parkingWrite]. */
    private val heldParking = object : TimerStore by store {
        override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
            val parking = changes.any { it.next.status == TimerStatus.PARKED }
            if (parking) {
                atParking.complete(Unit)
                parkingWrite.await()
            }
            return store.settle(changes).also {
                if (parking && replyLost) {
                    replyLost = false
                    throw IllegalStateException("The reply was lost.")
                }
            }
        }
    }

    /** While set, the ledger answers no parking: the outage that a broken connection may be the first sign of. */
    private var ledgerDown = false

    /** How often a parking asked the ledger to keep its entry, down or not. */
    private var keeping = 0

    /** The ledger as a parking's owner reaches it, down while [ledgerDown]. */
    private val failingLedger = object : FailureLedger by ledger {
        private fun up(): FailureLedger = if (ledgerDown) error("The ledger is down.") else ledger

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
            up().replace(before, after)

        override suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean {
            keeping++
            return up().hold(subscription, ref, through)
        }
    }

    private suspend fun entry(): ParkedAggregate? = ledger.parked(parkedId, order("o-1"))

    /** The target's timer [key] PARKED with its ledger entry, as a parking leaves it. */
    private suspend fun parked(key: String) {
        val timer = timer(key)
        store.put(timer)
        val parked = timer.copyWith(status = TimerStatus.PARKED, attempts = 1, outcome = "down")
        store.settle(listOf(TimerChange(timer, parked))).single().assert().isTrue()
        ParkedAggregates(ledger).park(
            ParkedAggregate.of(parkedId, order("o-1"), 0, 1, "${timer.id}: down", clock.millis()),
        )
    }

    private fun recoveryWhileParking(skip: Boolean): Unit = runTimerTest {
        // What makes it certain: the operator's call has settled the PARKED timer it read (old) and waits at its
        // resolve until the new timer is PARKED in the store, by the real parking of the partition's owner; then the
        // resolve runs. Only the operator's call is left to write the ledger after that.
        parked("old")
        val runner = TimerRunner(SHOP, store, heldResolve, firer, loop(maxAttempts = 1)).also { runners += it }
        val operator = async { if (skip) runner.skip(order("o-1")) else runner.retry(order("o-1"), parkingId = null) }
        withTimeout(10.seconds) { atResolve.await() }
        answers["new"] = IllegalStateException("down")
        store.put(timer("new"))
        runner.startPartition(0)
        awaitUntil { status("new").status == TimerStatus.PARKED }
        resolving.complete(Unit)
        withTimeout(10.seconds) { operator.await() }.assert().isEqualTo(1)
        store.parked(order("o-1")).map { it.key }.assert().containsExactly("new")
        entry().assert().isNotNull()
    }

    @Test
    fun `a retry that resolves the target after another timer of it parked leaves the entry for that one`(): Unit =
        recoveryWhileParking(skip = false)

    @Test
    fun `a skip that resolves the target after another timer of it parked leaves the entry for that one`(): Unit =
        recoveryWhileParking(skip = true)

    private fun retryWhileParking(outage: Boolean = false): Unit =
        runTimerTest {
            // What makes it certain: the parking recorded its entry and waits at its PARKED write while the
            // operator's retry finds no PARKED timer (it is still FIRING) and resolves the entry; then the PARKED
            // write runs. The parking records the entry again after that write, however long the ledger is down then
            // and whoever owns the partition by the time it is not.
            answers["new"] = IllegalStateException("down")
            store.put(timer("new"))
            val runner =
                TimerRunner(SHOP, heldParking, failingLedger, firer, loop(maxAttempts = 1)).also { runners += it }
            runner.startPartition(0)
            withTimeout(10.seconds) { atParking.await() }
            val resolved = checkNotNull(entry())
            status("new").status.assert().isEqualTo(TimerStatus.FIRING)
            runner.retry(order("o-1"), parkingId = null).assert().isEqualTo(0)
            entry().assert().isNull()
            ledgerDown = outage
            parkingWrite.complete(Unit)
            if (outage) {
                awaitUntil { status("new").status == TimerStatus.PARKED }
                runner.stopPartition(0)
                testScheduler.runCurrent()
                val idleRounds = loops.single().rounds
                clock.advance(1.hours)
                testScheduler.advanceTimeBy(1.hours)
                // Idle loop suspends until a partition arrives instead of polling every pollInterval (#11354).
                loops.single().rounds.assert().isEqualTo(idleRounds)
                entry().assert().isNull()
                ledgerDown = false
            }
            awaitUntil(step = 1.seconds) { status("new").status == TimerStatus.PARKED && entry() != null }
            val reRecorded = checkNotNull(entry())
            reRecorded.parkingId.assert().isNotEqualTo(resolved.parkingId)
            reRecorded.failedAt.assert().isEqualTo(maxOf(clock.millis(), resolved.failedAt + 1))
        }

    @Test
    fun `a retry that reads again a PARKED timer with no outcome records its entry with an empty reason`(): Unit =
        runTimerTest {
            // What makes it certain: as the retry settles the PARKED timer it read (old), a PARKED row with no outcome,
            // one this runner did not write, is put in the store; the retry then reads that row.
            parked("old")
            val before = checkNotNull(entry())
            val bare = timer("bare")
            store.put(bare)
            val meanwhile = object : TimerStore by store {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> = store.settle(changes).also {
                    val parked = bare.copyWith(status = TimerStatus.PARKED, attempts = 1, outcome = null)
                    store.settle(listOf(TimerChange(bare, parked))).single().assert().isTrue()
                }
            }
            val runner = TimerRunner(SHOP, meanwhile, ledger, firer, loop(maxAttempts = 1)).also { runners += it }
            runner.retry(order("o-1"), parkingId = null).assert().isEqualTo(1)
            // The clock stands still: the entry is another parking with strictly later failedAt all the same.
            val anew = checkNotNull(entry())
            anew.reason.assert().isEqualTo("${bare.id}: ")
            anew.parkingId.assert().isNotEqualTo(before.parkingId)
            anew.failedAt.assert().isEqualTo(before.failedAt + 1)
        }

    @Test
    fun `a retry that resolves the target while a timer of it is parking leaves the entry for that one`(): Unit =
        retryWhileParking()

    @Test
    fun `a parking whose PARKED write landed but whose answer was lost records the entry again`() {
        replyLost = true
        retryWhileParking()
    }

    @Test
    fun `#10898 a parking whose partition is handed off as its PARKED write lands records the entry again`(): Unit =
        runTimerTest {
            // What makes it certain: the operator's retry found no PARKED timer and took the entry before the PARKED
            // write, whose answer waits until the hand-off has cancelled the partition's firings.
            val landing = object : TimerStore by store {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (changes.none { it.next.status == TimerStatus.PARKED }) return store.settle(changes)
                    ParkedAggregates(ledger).resolve(ledger.parked(parkedId, order("o-1"))!!.token)
                        .removedOrNull.assert().isNotNull()
                    return store.settle(changes).also {
                        atParking.complete(Unit)
                        parkingWrite.await()
                    }
                }
            }
            answers["new"] = IllegalStateException("down")
            store.put(timer("new"))
            val runner = TimerRunner(SHOP, landing, ledger, firer, loop(maxAttempts = 1)).also { runners += it }
            runner.startPartition(0)
            withTimeout(10.seconds) { atParking.await() }
            val handingOff = async { runner.stopPartition(0) }
            testScheduler.runCurrent()
            parkingWrite.complete(Unit)
            withTimeout(10.seconds) { handingOff.await() }
            status("new").status.assert().isEqualTo(TimerStatus.PARKED)
            entry().assert().isNotNull()
        }

    @Test
    fun `#10898 a parking whose PARKED write lands only after its answer was lost has its entry by then`(): Unit =
        runTimerTest {
            var landing: List<TimerChange>? = null
            val late = object : TimerStore by store {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (changes.none { it.next.status == TimerStatus.PARKED }) return store.settle(changes)
                    // An operator's retry found nothing parked, and took the entry.
                    ParkedAggregates(ledger).resolve(ledger.parked(parkedId, order("o-1"))!!.token)
                        .removedOrNull.assert().isNotNull()
                    landing = changes
                    error("The connection broke before the store wrote.")
                }
            }
            answers["new"] = IllegalStateException("down")
            store.put(timer("new"))
            val runner = TimerRunner(SHOP, late, ledger, firer, loop(maxAttempts = 1)).also { runners += it }
            runner.startPartition(0)
            awaitUntil { landing != null }
            store.settle(checkNotNull(landing)).single().assert().isTrue()
            entry().assert().isNotNull()
        }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `#10898 a timer parked while the ledger goes down has its entry recorded again once it is back`(lost: Boolean) {
        replyLost = lost
        retryWhileParking(outage = true)
    }

    @Test
    fun `#10898 an entry an operator settled once the ledger was back is not recorded again`(): Unit = runTimerTest {
        // What makes it certain: the outage takes the PARKED write's answer and the first tries to keep the entry; the
        // operator skips the target before the next one.
        answers["new"] = IllegalStateException("down")
        store.put(timer("new"))
        val runner = TimerRunner(SHOP, heldParking, failingLedger, firer, loop(maxAttempts = 1)).also { runners += it }
        runner.startPartition(0)
        withTimeout(10.seconds) { atParking.await() }
        ledgerDown = true
        replyLost = true
        parkingWrite.complete(Unit)
        awaitUntil { keeping > 1 }
        runner.stopPartition(0)
        val tried = keeping
        ledgerDown = false
        runner.skip(order("o-1")).assert().isEqualTo(1)
        entry().assert().isNull()

        testScheduler.advanceTimeBy(1.hours)
        testScheduler.runCurrent()
        keeping.assert().isGreaterThan(tried)
        status("new").status.assert().isEqualTo(TimerStatus.CANCELLED)
        entry().assert().isNull()
    }

    @Test
    fun `#10958 a re-record that was resolved and lost its answer records again with a distinct parkingId`(): Unit = runTimerTest {
        val resolvedIds = mutableListOf<String>()
        var failNextPark = false
        val dropping = object : FailureLedger by ledger {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
                ledger.replace(before, after).also { ok ->
                    if (before == null && after != null && ok) {
                        if (failNextPark) {
                            failNextPark = false
                            resolvedIds += checkNotNull(
                                ParkedAggregates(ledger).resolve(after.token).removedOrNull,
                            ).parkingId
                            error("The connection broke before the answer.")
                        }
                    }
                }
        }
        answers["new"] = IllegalStateException("down")
        store.put(timer("new"))
        val runner = TimerRunner(SHOP, heldParking, dropping, firer, loop(maxAttempts = 1)).also { runners += it }
        runner.startPartition(0)
        withTimeout(10.seconds) { atParking.await() }
        val first = checkNotNull(entry()).parkingId
        runner.retry(order("o-1"), parkingId = null).assert().isEqualTo(0)
        resolvedIds += first
        failNextPark = true
        parkingWrite.complete(Unit)

        awaitUntil(step = 1.seconds) { status("new").status == TimerStatus.PARKED && entry() != null }
        val finalEntry = checkNotNull(entry())
        (resolvedIds + finalEntry.parkingId).distinct().assert().hasSize(3)
        finalEntry.failedAt.assert().isEqualTo(clock.millis() + 2)
    }

    @Test
    fun `#10958 a parking after an earlier timer entry ahead of the clock was resolved records a new parkingId`(): Unit =
        runTimerTest {
            parked("old")
            val old = checkNotNull(entry())
            val ahead = clock.millis() + 1.hours.inWholeMilliseconds
            ParkedAggregates(ledger).repark(old.token, old.copyWith(failedAt = ahead)).changed
                .assert().isTrue()
            answers["new"] = IllegalStateException("down")
            store.put(timer("new"))
            val runner = TimerRunner(SHOP, heldParking, ledger, firer, loop(maxAttempts = 1)).also { runners += it }
            runner.startPartition(0)
            withTimeout(10.seconds) { atParking.await() }
            runner.skip(order("o-1")).assert().isEqualTo(1)
            entry().assert().isNull()
            parkingWrite.complete(Unit)

            awaitUntil(step = 1.seconds) { status("new").status == TimerStatus.PARKED && entry() != null }
            val reParked = checkNotNull(entry())
            reParked.parkingId.assert().isNotEqualTo(old.parkingId)
            reParked.failedAt.assert().isEqualTo(ahead + 1)
        }

    @Test
    fun `#10958 a later keepEntry try writes PARKED again before asking whether a timer is left`(): Unit =
        runTimerTest {
            var landing: List<TimerChange>? = null
            val late = object : TimerStore by store {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (landing == null && changes.any { it.next.status == TimerStatus.PARKED }) {
                        landing = changes
                        ledgerDown = true
                        error("The connection broke before the store wrote.")
                    }
                    return store.settle(changes)
                }
            }
            answers["new"] = IllegalStateException("down")
            store.put(timer("new"))
            val runner = TimerRunner(SHOP, late, failingLedger, firer, loop(maxAttempts = 1)).also { runners += it }
            runner.startPartition(0)
            awaitUntil { landing != null && keeping > 1 }
            val resolved = checkNotNull(entry())
            val tried = keeping
            ledgerDown = false
            // Finds no PARKED timer (the first PARKED write did not land yet) and resolves the entry.
            runner.retry(order("o-1"), parkingId = null).assert().isEqualTo(0)
            entry().assert().isNull()
            awaitUntil(step = 1.seconds) { keeping > tried && entry() != null }
            // The delayed first PARKED write lands at last: the timer is PARKED and already has its later entry.
            store.settle(checkNotNull(landing))
            status("new").status.assert().isEqualTo(TimerStatus.PARKED)
            val reParked = checkNotNull(entry())
            reParked.parkingId.assert().isNotEqualTo(resolved.parkingId)
            reParked.failedAt.assert().isEqualTo(resolved.failedAt + 1)
        }
}
