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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Concurrency and crash-recovery races between operator retry/skip and the `FIRING -> PARKING -> ledger -> PARKED`
 * lifecycle: the target keeps its ledger entry whenever any timer is `PARKING` or `PARKED`, and a stray entry is
 * never left behind when an operator settles a `PARKING` timer before `PARKED` lands.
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

    /** Reached by a parking's PARKED write, which then waits for [parkedWrite]. */
    private val atParkedWrite = CompletableDeferred<Unit>()
    private val parkedWrite = CompletableDeferred<Unit>()

    /** The store, its PARKED writes held at [parkedWrite]. */
    private val heldParkedWrite = object : TimerStore by store {
        override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
            val settlingParked = changes.any { it.next.status == TimerStatus.PARKED }
            if (settlingParked) {
                atParkedWrite.complete(Unit)
                parkedWrite.await()
            }
            return store.settle(changes)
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
        // Operator settled old PARKED timer, found no others, and waits at resolve(before, null) while a new timer
        // transitions FIRING -> PARKING and bumps the standing entry's revision via hold(). The revision-fenced
        // resolve fails, retries, observes the new timer in PARKING/PARKED, and keeps the ledger entry.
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
    fun `a retry that resolves the target after another timer enters PARKING leaves the entry for that one`(): Unit =
        recoveryWhileParking(skip = false)

    @Test
    fun `a skip that resolves the target after another timer enters PARKING leaves the entry for that one`(): Unit =
        recoveryWhileParking(skip = true)

    @Test
    fun `a retry that reads again a PARKED timer with no outcome records its entry with an empty reason`(): Unit =
        runTimerTest {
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
            val anew = checkNotNull(entry())
            anew.reason.assert().isEqualTo("${bare.id}: ")
            anew.parkingId.assert().isNotEqualTo(before.parkingId)
            anew.failedAt.assert().isEqualTo(before.failedAt + 1)
        }

    @Test
    fun `an operator skip during PARKING settles the timer and prevents stale PARKED or stray ledger entries`():
        Unit = runTimerTest {
        // Timer enters PARKING, inserts ledger entry, and pauses before settling PARKING -> PARKED.
        // Operator skips the target: store.parked() includes PARKING, cancels the timer, and resolves the ledger entry.
        answers["new"] = IllegalStateException("down")
        store.put(timer("new"))
        val runner = TimerRunner(SHOP, heldParkedWrite, ledger, firer, loop(maxAttempts = 1)).also { runners += it }
        runner.startPartition(0)
        withTimeout(10.seconds) { atParkedWrite.await() }
        status("new").status.assert().isEqualTo(TimerStatus.PARKING)
        entry().assert().isNotNull()

        runner.skip(order("o-1")).assert().isEqualTo(1)
        status("new").status.assert().isEqualTo(TimerStatus.CANCELLED)
        entry().assert().isNull()

        parkedWrite.complete(Unit)
        advanceRounds(2)
        status("new").status.assert().isEqualTo(TimerStatus.CANCELLED)
        entry().assert().isNull()
    }

    @Test
    fun `an operator skip before ledger insert causes finishParking to release its freshly inserted stray entry`():
        Unit = runTimerTest {
        // Timer enters PARKING and pauses before its ledger write; operator skips it (via store.parked()),
        // then the paused worker resumes, inserts a ledger entry, loses PARKING -> PARKED, and releases that entry.
        val atLedger = CompletableDeferred<Unit>()
        val resumeLedger = CompletableDeferred<Unit>()
        val gatedLedger = object : FailureLedger by ledger {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                if (before == null && after != null) {
                    atLedger.complete(Unit)
                    resumeLedger.await()
                }
                return ledger.replace(before, after)
            }
        }
        answers["new"] = IllegalStateException("down")
        store.put(timer("new"))
        val runner = TimerRunner(SHOP, store, gatedLedger, firer, loop(maxAttempts = 1)).also { runners += it }
        runner.startPartition(0)
        withTimeout(10.seconds) { atLedger.await() }
        status("new").status.assert().isEqualTo(TimerStatus.PARKING)

        runner.skip(order("o-1")).assert().isEqualTo(1)
        status("new").status.assert().isEqualTo(TimerStatus.CANCELLED)

        resumeLedger.complete(Unit)
        awaitUntil { entry() == null }
        advanceRounds(2)
        status("new").status.assert().isEqualTo(TimerStatus.CANCELLED)
        entry().assert().isNull()
    }

    @Test
    fun `a standing entry resolved between park refusal and hold loops to insert a fresh entry`(): Unit =
        runTimerTest {
            parked("old")
            val old = checkNotNull(entry())
            val ahead = clock.millis() + 1.hours.inWholeMilliseconds
            ParkedAggregates(ledger).repark(old.token, old.copyWith(failedAt = ahead)).changed.assert().isTrue()
            var resolvedBetween = false
            val racingLedger = object : FailureLedger by ledger {
                override suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean {
                    if (!resolvedBetween) {
                        resolvedBetween = true
                        // Operator settled "old" and resolved the standing entry right before hold() ran.
                        ParkedAggregates(ledger).resolve(checkNotNull(entry()).token).removedOrNull.assert().isNotNull()
                    }
                    return ledger.hold(subscription, ref, through)
                }
            }
            answers["new"] = IllegalStateException("down")
            store.put(timer("new"))
            val runner = TimerRunner(SHOP, store, racingLedger, firer, loop(maxAttempts = 1)).also { runners += it }
            runner.startPartition(0)
            awaitUntil { status("new").status == TimerStatus.PARKED }

            val reParked = checkNotNull(entry())
            reParked.parkingId.assert().isNotEqualTo(old.parkingId)
            reParked.failedAt.assert().isEqualTo(ahead + 1)
        }

    @Test
    fun `a timer left PARKING during a ledger outage is excluded from overdue and finished by the next owner`():
        Unit = runTimerTest {
        var ledgerDown = true
        val flakyLedger = object : FailureLedger by ledger {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                if (ledgerDown) error("The ledger is down.")
                return ledger.replace(before, after)
            }
        }
        answers["new"] = IllegalStateException("down")
        store.put(timer("new"))
        val first = TimerRunner(SHOP, store, flakyLedger, firer, loop(maxAttempts = 1)).also { runners += it }
        first.startPartition(0)
        awaitUntil { status("new").status == TimerStatus.PARKING }
        first.overdue().assert().isEqualTo(Duration.ZERO)

        // Hand off partition while ledger is still down; once ledger recovers and claimTtl lapses, new owner finishes.
        first.stopPartition(0)
        ledgerDown = false
        val second = runner(loop = loop(maxAttempts = 1))
        second.startPartition(0)
        clock.advance(CLAIM)
        awaitUntil { status("new").status == TimerStatus.PARKED }
        fired.size.assert().isEqualTo(1)
        entry().assert().isNotNull()
    }

    @Test
    fun `a PARKING timer whose reclaim loses its race to a cancel does not touch the ledger`(): Unit =
        runTimerTest {
            val t = timer("pay")
            store.put(t)
            val lapsedParking = t.copyWith(
                status = TimerStatus.PARKING,
                attempts = 1,
                outcome = "down",
                dueAt = clock.millis(),
            )
            store.settle(listOf(TimerChange(t, lapsedParking))).single().assert().isTrue()

            val cancellingBeforeReclaim = object : TimerStore by store {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (changes.any { it.loaded.status == TimerStatus.PARKING }) {
                        store.cancel(t.owner, t.key, t.version)
                    }
                    return store.settle(changes)
                }
            }
            val runner = runner(timers = cancellingBeforeReclaim, loop = loop(maxAttempts = 1))
            runner.startPartition(0)
            awaitUntil { status("pay").status == TimerStatus.CANCELLED }
            advanceRounds(2)
            entry().assert().isNull()
            fired.assert().isEmpty()
        }

    @Test
    fun `a parkingId-fenced skip whose settle races with PARKING to PARKED still settles and resolves`(): Unit =
        runTimerTest {
            answers["new"] = IllegalStateException("down")
            store.put(timer("new"))
            val worker = TimerRunner(SHOP, heldParkedWrite, ledger, firer, loop(maxAttempts = 1)).also { runners += it }
            worker.startPartition(0)
            withTimeout(10.seconds) { atParkedWrite.await() }
            val standing = checkNotNull(entry())
            status("new").status.assert().isEqualTo(TimerStatus.PARKING)

            // Operator reads the PARKING row, then worker finishes PARKING -> PARKED right before operator settles.
            val operatorStore = object : TimerStore by store {
                var released = false
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (!released && changes.any { it.loaded.status == TimerStatus.PARKING }) {
                        released = true
                        parkedWrite.complete(Unit)
                        awaitUntil { status("new").status == TimerStatus.PARKED }
                    }
                    return store.settle(changes)
                }
            }
            val operator = runner(timers = operatorStore, loop = loop(maxAttempts = 1))
            operator.skip(order("o-1"), standing.parkingId).assert().isEqualTo(1)
            status("new").status.assert().isEqualTo(TimerStatus.CANCELLED)
            entry().assert().isNull()
        }

    @Test
    fun `a parkingId-fenced action that settles nothing and hands over to a newly parked timer returns null`(): Unit =
        runTimerTest {
            // Entry stands with no timer initially loaded, while a new timer parks before release runs:
            // release hands over (reparks) rather than resolving, so a parkingId-fenced call must return null (stale).
            val standing = ParkedAggregate.of(parkedId, order("o-1"), 0, 1, "old: down", clock.millis())
            ParkedAggregates(ledger).park(standing).changed.assert().isTrue()
            val t = timer("fresh")
            store.put(t)
            val racingStore = object : TimerStore by store {
                var reads = 0
                override suspend fun parked(target: AggregateRef): List<me.ahoo.wow.spi.timer.Timer> {
                    if (++reads == 2) {
                        val parked = t.copyWith(status = TimerStatus.PARKED, attempts = 1, outcome = "down")
                        store.settle(listOf(TimerChange(t, parked))).single().assert().isTrue()
                    }
                    return store.parked(target)
                }
            }
            val operator = runner(timers = racingStore, loop = loop(maxAttempts = 1))
            operator.skip(order("o-1"), standing.parkingId).assert().isNull()
            status("fresh").status.assert().isEqualTo(TimerStatus.PARKED)
            checkNotNull(entry()).parkingId.assert().isNotEqualTo(standing.parkingId)
        }
}
