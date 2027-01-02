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

import ch.qos.logback.classic.Level
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.RepeatedWarnings
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * A stored timer whose rule the firing node cannot step through (#7537 C): everything the runner computes from the
 * rule for a send is computed before the claim, so nothing is sent while the rule cannot be read. Such a timer takes
 * the timer's bounded retries and back-off, at its slot as loaded: a node that reads the rule, owning the partition by
 * then, sends the slot with no operator, and one that never does parks it once the attempts are spent, with a reason
 * naming its schedule's key and the part that fails, never the rule's text. A readable rule fires and settles as
 * before.
 */
class UnreadableTimerRuleTest {
    private val clock = TestClock(at("2026-01-15T00:00:00Z"))
    private val store = InMemoryTimerStore()
    private val ledger = InMemoryFailureLedger()
    private val sent = CopyOnWriteArrayList<ScheduleContext>()
    private val firer = TimerFirer { timer ->
        sent += timer.context
        TimerOutcomes.COMMITTED
    }
    private val loops = CopyOnWriteArrayList<TimerLoop>()
    private val runners = CopyOnWriteArrayList<TimerRunner>()
    private val retry = RetryPolicy(maxAttempts = 3, initialBackoff = 1.seconds, maxBackoff = 1.minutes)

    @AfterEach
    fun stop(): Unit = runBlocking {
        runners.forEach { it.stop() }
        loops.forEach { it.close() }
    }

    private fun runner(
        timers: TimerStore = store,
        expiresAfter: Duration? = null,
        fatals: NodeFatals = NodeFatals.NONE,
    ): TimerRunner {
        val loop = TimerLoop(
            TimerOptions(
                pollInterval = 5.milliseconds,
                lookahead = 1.seconds,
                retry = retry,
                expiresAfter = expiresAfter,
                claimTtl = CLAIM,
            ),
            clock,
            fatals = fatals,
        ).also { loops += it }
        return TimerRunner(SHOP, timers, ledger, firer, loop).also { runners += it }
    }

    /** A timer of [rule], its first slot due at [due], stored as a node that reads the rule would store it. */
    private fun timer(rule: ScheduleRule, due: Long = clock.millis(), key: String = KEY): Timer = Timer(
        id = "${order("o-1")}#$key@1",
        owner = order("o-1"),
        key = key,
        version = 1,
        partition = 0,
        rule = rule,
        dueAt = due,
        target = order("o-1"),
        commandType = "shop.order.CancelOrder",
        body = """{"reason":"monthly"}""",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    private suspend fun held(key: String = KEY): Timer = checkNotNull(store.find(order("o-1"), key))

    private suspend fun entry(target: AggregateRef = order("o-1")) =
        ledger.parked(runners.first().parkedSubscription, target)

    /** The stored reason of a rule whose [part] this node cannot read, of the schedule [key]. */
    private fun reasonOf(part: String, key: String = KEY) =
        "me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException: schedule '$key' $part not readable"

    /** [key]'s timer once its [n]th attempt is written: no longer claimed. */
    private suspend fun afterAttempt(n: Int, key: String = KEY): Timer {
        eventually {
            held(key).let { it.attempts >= n && it.status != TimerStatus.FIRING && it.status != TimerStatus.PARKING }
        }
        return held(key)
    }

    /**
     * Holds that [key]'s timer, [loaded], failed its [n]th attempt at the clock's now on its rule's [part]: PENDING
     * at its slot as loaded, due the back-off after, the reason its outcome, no ledger entry, nothing sent.
     */
    private suspend fun retried(n: Int, part: String, loaded: Timer, key: String = KEY): Timer {
        val held = afterAttempt(n, key)
        held.status.assert().isEqualTo(TimerStatus.PENDING)
        held.attempts.assert().isEqualTo(n)
        held.dueAt.assert().isEqualTo(clock.millis() + retry.backoff(n).inWholeMilliseconds)
        held.outcome.assert().startsWith(reasonOf(part, key))
        held.slot.assert().isEqualTo(loaded.slot)
        held.slotDueAt.assert().isEqualTo(loaded.slotDueAt)
        held.skipped.assert().isEqualTo(loaded.skipped)
        entry().assert().isNull()
        sent.assert().isEmpty()
        return held
    }

    /**
     * Runs [key]'s timer, [loaded], through its attempts on a node that cannot read its rule's [part], each retried
     * after its back-off, and holds that the last one parks it: at its slot as loaded, its attempts spent, its ledger
     * entry naming the reason, nothing sent.
     */
    private suspend fun parkedOnceSpent(part: String, loaded: Timer, key: String = KEY): Timer {
        for (n in 1 until retry.maxAttempts) {
            retried(n, part, loaded, key)
            clock.advance(retry.backoff(n))
        }
        val parked = afterAttempt(retry.maxAttempts, key)
        parked.status.assert().isEqualTo(TimerStatus.PARKED)
        parked.attempts.assert().isEqualTo(retry.maxAttempts)
        parked.slot.assert().isEqualTo(loaded.slot)
        parked.slotDueAt.assert().isEqualTo(loaded.slotDueAt)
        parked.outcome.assert().startsWith(reasonOf(part, key))
        checkNotNull(entry()).reason.assert().isEqualTo("${parked.id}: ${parked.outcome}")
        sent.assert().isEmpty()
        return parked
    }

    @Test
    fun `an unreadable rule is retried after the timer's back-off and nothing is sent`(): Unit = runBlocking {
        // main: the attempt throws before the claim at every poll; nothing is written, sent or parked.
        store.put(timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE)))
        val loaded = held()
        runner().startPartition(0)
        retried(1, "time zone", loaded)
        clock.advance(retry.backoff(1))
        retried(2, "time zone", loaded)
        delay()
        held().attempts.assert().isEqualTo(2)
        sent.assert().isEmpty()
    }

    @Test
    fun `a node that reads the rule, taking the timer within its attempts, sends it with no operator`(): Unit =
        runBlocking {
            // main: the node that cannot read the zone writes nothing, and the next owner fires the timer at its next
            // poll. Here the next owner fires it when its retry is due.
            TogglingZone.known = false
            try {
                store.put(timer(ScheduleRule.Cron(MONTHLY, TogglingZone.ID), due = at(FEB)))
                clock.advance((at(FEB) - clock.millis()).milliseconds + 1.hours)
                val loaded = held()
                val old = runner()
                old.startPartition(0)
                retried(1, "time zone", loaded)
                // A rolling upgrade: the partition moves to a node whose time-zone data has the region.
                old.stopPartition(0)
                TogglingZone.known = true
                runner().startPartition(0)
                clock.advance(retry.backoff(1))
                eventually { held().slot == 2L }
                sent.assert().containsExactly(ScheduleContext(held().id, KEY, 1, at(FEB), 0))
                held().status.assert().isEqualTo(TimerStatus.PENDING)
                held().attempts.assert().isEqualTo(0)
                held().outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
                held().slotDueAt.assert().isEqualTo(at("2026-03-01T00:00:00Z"))
                entry().assert().isNull()
            } finally {
                TogglingZone.known = false
            }
        }

    @Test
    fun `an unreadable rule parks the timer once its attempts are spent, and only once`(): Unit = runBlocking {
        // main: the attempt throws before the claim at every poll, and the timer is never parked.
        val parkings = AtomicInteger()
        val counted = object : TimerStore by store {
            override suspend fun settle(changes: List<TimerChange>): List<Boolean> = store.settle(changes).also { won ->
                val parked = changes.zip(won).count { (change, took) ->
                    took && change.next.status == TimerStatus.PARKED
                }
                parkings.addAndGet(parked)
            }
        }
        store.put(timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE)))
        val loaded = held()
        val runner = runner(counted)
        runner.startPartition(0)
        parkedOnceSpent("time zone", loaded)
        clock.advance(CLAIM * 3 + retry.maxBackoff)
        delay()
        held().status.assert().isEqualTo(TimerStatus.PARKED)
        held().attempts.assert().isEqualTo(retry.maxAttempts)
        parkings.get().assert().isEqualTo(1)
        ledger.count(runner.parkedSubscription, 10).assert().isEqualTo(1)
        sent.assert().isEmpty()
    }

    @Test
    fun `a coalescing timer whose expression this node does not parse is retried, then parked, unsent`(): Unit =
        runBlocking {
            // main: the expression fails before the claim every poll, escaping the attempt; never parked.
            store.put(timer(ScheduleRule.Cron(UNPARSED)))
            val loaded = held()
            runner().startPartition(0)
            parkedOnceSpent("expression", loaded)
        }

    @Test
    fun `a catching-up timer whose time zone this node does not know is never sent before it parks`(): Unit =
        runBlocking {
            // main: the slot is claimed and sent, then stepping to the next fails after the send, the claim lapses,
            // and the slot is sent again every claim, never moving on.
            store.put(timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE, Misfire.CATCH_UP)))
            val loaded = held()
            runner().startPartition(0)
            parkedOnceSpent("time zone", loaded)
            clock.advance(CLAIM * 3)
            delay()
            sent.assert().isEmpty()
            held().status.assert().isEqualTo(TimerStatus.PARKED)
        }

    @Test
    fun `an expired slot whose rule this node cannot step through is retried, then parked, instead of moving on`(): Unit =
        runBlocking {
            // main: the expired slot's step to the next fails before anything is written; the timer stays PENDING and
            // fails again every poll.
            store.put(timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE, Misfire.CATCH_UP), due = clock.millis()))
            val loaded = held()
            clock.advance(3.hours)
            runner(expiresAfter = 1.hours).startPartition(0)
            parkedOnceSpent("time zone", loaded)
        }

    @Test
    fun `an expired slot that failed on its rule is expired by a node that reads the rule within the attempts`(): Unit =
        runBlocking {
            // #8201: unreadable-rule retries preserve expireFrom apart from dueAt, so the reading owner expires the
            // overdue slot instead of sending it.
            expiredByReader(Misfire.CATCH_UP, late = 3.hours, failures = 1, expiresAfter = 1.hours)
        }

    @Test
    fun `a coalescing slot that grows older than its expiry while its rule fails is expired by a node that reads the rule`(): Unit =
        runBlocking {
            // #8201: with no later slot due, the slot keeps its original expireFrom across unreadable-rule retries and
            // is expired once a reading owner takes the partition.
            expiredByReader(Misfire.COALESCE, late = Duration.ZERO, failures = 2, expiresAfter = 2.seconds)
        }

    @Test
    fun `an operator's retry of a slot parked on an unreadable rule expires it once past expires-after`(): Unit =
        runBlocking {
            // #8201: parking after unreadable-rule attempts preserves expireFrom through the operator's retry, so the
            // reading owner expires the overdue slot and moves on to the next one.
            TogglingZone.known = false
            try {
                val slot = clock.millis()
                store.put(timer(ScheduleRule.Cron(MONTHLY, TogglingZone.ID, Misfire.CATCH_UP), due = slot))
                val loaded = held()
                val runner = runner(expiresAfter = 1.hours)
                runner.startPartition(0)
                val parked = parkedOnceSpent("time zone", loaded)
                parked.expireFrom.assert().isEqualTo(slot)
                clock.advance(2.hours)
                TogglingZone.known = true
                runner.retry(order("o-1"), parkingId = null).assert().isEqualTo(1)
                eventually { held().slot == 2L && held().status == TimerStatus.PENDING }
                sent.assert().isEmpty()
                held().outcome.assert().isEqualTo(TimerOutcomes.EXPIRED)
                held().expireFrom.assert().isNull()
                held().slotDueAt.assert().isEqualTo(at(FEB))
                entry().assert().isNull()
            } finally {
                TogglingZone.known = false
            }
        }

    @Test
    fun `a coalescing slot retried on an unreadable rule that catches up to a later slot judges expiry from that later slot`(): Unit =
        runBlocking {
            // #8201: once a later slot of a coalescing rule is due, caughtUp clears expireFrom and judges expiry from
            // the later slot's own time, so that later slot is sent.
            TogglingZone.known = false
            try {
                store.put(timer(ScheduleRule.Cron(MONTHLY, TogglingZone.ID, Misfire.COALESCE), due = at(FEB)))
                clock.advance((at(FEB) - clock.millis()).milliseconds + 3.hours)
                val loaded = held()
                val old = runner(expiresAfter = 2.hours)
                old.startPartition(0)
                retried(1, "time zone", loaded).expireFrom.assert().isEqualTo(at(FEB))
                old.stopPartition(0)
                // Jump to 1 hour after March 1st: February's slot is expired, but March's coalesced slot is within 2h.
                clock.advance((at("2026-03-01T01:00:00Z") - clock.millis()).milliseconds)
                TogglingZone.known = true
                runner(expiresAfter = 2.hours).startPartition(0)
                eventually { held().slot == 3L }
                sent.assert().containsExactly(ScheduleContext(held().id, KEY, 2, at("2026-03-01T00:00:00Z"), 1))
                held().outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
                held().expireFrom.assert().isNull()
                held().slotDueAt.assert().isEqualTo(at("2026-04-01T00:00:00Z"))
            } finally {
                TogglingZone.known = false
            }
        }

    @Test
    fun `a send-failure retry and an operator's retry of a failed send still judge expiry from retry dueAt`(): Unit =
        runBlocking {
            // #8201: send-failure retries and parks leave expireFrom null, keeping main's behaviour that retried sends
            // are judged from the retry's dueAt rather than the original slotDueAt.
            val failSends = AtomicInteger(retry.maxAttempts)
            val failingFirer = TimerFirer { timer ->
                if (failSends.getAndDecrement() > 0) {
                    throw IllegalStateException("downstream down")
                }
                sent += timer.context
                TimerOutcomes.COMMITTED
            }
            val slot = clock.millis()
            store.put(timer(ScheduleRule.Cron(MONTHLY, misfire = Misfire.CATCH_UP), due = slot))
            val loop = TimerLoop(
                TimerOptions(
                    pollInterval = 5.milliseconds,
                    lookahead = 1.seconds,
                    retry = retry,
                    expiresAfter = 2.seconds,
                    claimTtl = CLAIM,
                ),
                clock,
            ).also { loops += it }
            val runner = TimerRunner(SHOP, store, ledger, failingFirer, loop).also { runners += it }
            runner.startPartition(0)
            for (n in 1 until retry.maxAttempts) {
                val retried = afterAttempt(n)
                retried.status.assert().isEqualTo(TimerStatus.PENDING)
                retried.expireFrom.assert().isNull()
                clock.advance(retry.backoff(n))
            }
            val parked = afterAttempt(retry.maxAttempts)
            parked.status.assert().isEqualTo(TimerStatus.PARKED)
            parked.expireFrom.assert().isNull()
            // Hours past expiresAfter, an operator retries the send failure: expiry is judged from now, so it sends.
            clock.advance(3.hours)
            runner.retry(order("o-1"), parkingId = null).assert().isEqualTo(1)
            eventually { held().slot == 2L && held().status == TimerStatus.PENDING }
            sent.assert().containsExactly(ScheduleContext(held().id, KEY, 1, slot, 0))
            held().outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
            held().expireFrom.assert().isNull()
        }

    /**
     * A timer of a monthly rule that [misfire]s as said, its slot due at the clock's now and no later time of it due,
     * first attempted [late] after it, fails [failures] attempts on a node that cannot read its zone; a node that reads
     * it, cancelling a slot sent [expiresAfter] late, then owns the partition within the attempts. Holds that the slot
     * is expired there, unsent, and moves on to the next slot with [Timer.expireFrom] cleared.
     */
    private suspend fun expiredByReader(misfire: Misfire, late: Duration, failures: Int, expiresAfter: Duration) {
        TogglingZone.known = false
        try {
            val slot = clock.millis()
            store.put(timer(ScheduleRule.Cron(MONTHLY, TogglingZone.ID, misfire), due = slot))
            val loaded = held()
            clock.advance(late)
            val old = runner(expiresAfter = expiresAfter)
            old.startPartition(0)
            for (n in 1 until failures) {
                retried(n, "time zone", loaded).expireFrom.assert().isEqualTo(slot)
                clock.advance(retry.backoff(n))
            }
            retried(failures, "time zone", loaded).expireFrom.assert().isEqualTo(slot)
            old.stopPartition(0)
            TogglingZone.known = true
            runner(expiresAfter = expiresAfter).startPartition(0)
            clock.advance(retry.backoff(failures))
            eventually { held().slot == 2L }
            (clock.millis() - slot).assert().isGreaterThan(expiresAfter.inWholeMilliseconds)
            sent.assert().isEmpty()
            held().outcome.assert().isEqualTo(TimerOutcomes.EXPIRED)
            held().expireFrom.assert().isNull()
            held().slotDueAt.assert().isEqualTo(at(FEB))
        } finally {
            TogglingZone.known = false
        }
    }

    @Test
    fun `the stored reason names the schedule and the part, never the expression or the zone`(): Unit = runBlocking {
        store.put(timer(ScheduleRule.Cron(UNPARSED, UNKNOWN_ZONE), key = "remind"))
        val loaded = held("remind")
        runner().startPartition(0)
        val parked = parkedOnceSpent("expression", loaded, key = "remind")
        val reason = checkNotNull(entry()).reason
        listOf(UNPARSED, "32", UNKNOWN_ZONE, "Mars").forEach { text ->
            reason.contains(text).assert().isFalse()
            checkNotNull(parked.outcome).contains(text).assert().isFalse()
        }
    }

    @Test
    fun `an operator's retry on a node that reads the rule sends the parked slot exactly once`(): Unit =
        runBlocking {
            // main: the timer never parks on the node that cannot read its zone, so nothing reaches the operator.
            TogglingZone.known = false
            try {
                store.put(timer(ScheduleRule.Cron(MONTHLY, TogglingZone.ID, Misfire.CATCH_UP), due = at(FEB)))
                clock.advance((at(FEB) - clock.millis()).milliseconds + 1.hours)
                val loaded = held()
                val runner = runner()
                runner.startPartition(0)
                parkedOnceSpent("time zone", loaded)
                // The zone's data reaches this node, as an upgraded node's would.
                TogglingZone.known = true
                runner.retry(order("o-1"), parkingId = null).assert().isEqualTo(1)
                eventually { held().slot == 2L && held().status == TimerStatus.PENDING }
                clock.advance(CLAIM * 3)
                delay()
                sent.assert().containsExactly(ScheduleContext(held().id, KEY, 1, at(FEB), 0))
                held().slotDueAt.assert().isEqualTo(at("2026-03-01T00:00:00Z"))
                entry().assert().isNull()
            } finally {
                TogglingZone.known = false
            }
        }

    @Test
    fun `an operator's retry after later times of a coalescing rule came coalesces the parked slot`(): Unit =
        runBlocking {
            // Not "that slot is sent once", as the guides first said: the retried slot is the slot as loaded, caught up
            // as its misfire says. Here the parked slot and the next are counted in skipped, and the latest due is sent.
            TogglingZone.known = false
            try {
                store.put(timer(ScheduleRule.Cron(MONTHLY, TogglingZone.ID), due = at(FEB)))
                clock.advance((at(FEB) - clock.millis()).milliseconds + 1.hours)
                val loaded = held()
                val runner = runner()
                runner.startPartition(0)
                parkedOnceSpent("time zone", loaded)
                // Retried after 1 March and 1 April came.
                clock.advance((at("2026-04-02T00:00:00Z") - clock.millis()).milliseconds)
                TogglingZone.known = true
                runner.retry(order("o-1"), parkingId = null).assert().isEqualTo(1)
                eventually { held().slot == 4L && held().status == TimerStatus.PENDING }
                clock.advance(CLAIM * 3)
                delay()
                sent.assert().containsExactly(ScheduleContext(held().id, KEY, 3, at("2026-04-01T00:00:00Z"), 2))
                held().slotDueAt.assert().isEqualTo(at("2026-05-01T00:00:00Z"))
                entry().assert().isNull()
            } finally {
                TogglingZone.known = false
            }
        }

    @Test
    fun `a timer cancelled after it was loaded is neither retried, parked nor entered in the ledger`(): Unit =
        runBlocking {
            // main: the rule fails before the claim; nothing is written either. Head: the claim from the row as loaded
            // fails, so nothing is written.
            val loaded = timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE))
            store.put(loaded)
            store.cancel(loaded.owner, loaded.key, loaded.version)
            val stale = object : TimerStore by store {
                override suspend fun due(partitions: Set<Int>, until: Long, perPartition: Int): List<Timer> =
                    listOf(loaded)
            }
            val loop = runner(stale)
            loop.startPartition(0)
            eventually { loops.single().rounds >= 5 }
            held().status.assert().isEqualTo(TimerStatus.CANCELLED)
            held().attempts.assert().isEqualTo(0)
            entry().assert().isNull()
            sent.assert().isEmpty()
        }

    @Test
    fun `a timer cancelled after its last retry was loaded is not parked, nor entered in the ledger`(): Unit =
        runBlocking {
            // The attempt that would spend the budget: without the claim, its ledger entry would be written first.
            val stale = AtomicReference<Timer?>()
            val timers = object : TimerStore by store {
                override suspend fun due(partitions: Set<Int>, until: Long, perPartition: Int): List<Timer> =
                    stale.get()?.let { listOf(it) } ?: store.due(partitions, until, perPartition)
            }
            store.put(timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE)))
            val loaded = held()
            runner(timers).startPartition(0)
            retried(1, "time zone", loaded)
            clock.advance(retry.backoff(1))
            val last = retried(retry.maxAttempts - 1, "time zone", loaded)
            stale.set(last)
            store.cancel(last.owner, last.key, last.version)
            clock.advance(retry.backoff(retry.maxAttempts - 1))
            delay()
            held().status.assert().isEqualTo(TimerStatus.CANCELLED)
            entry().assert().isNull()
            sent.assert().isEmpty()
        }

    @Test
    fun `when the step after a coalescing send fails, the timer moves on to the slot read before it`(): Unit =
        runBlocking {
            // A fallback no known rule reaches: the step is made to fail. The slot is sent once and never parked.
            store.put(timer(ScheduleRule.Cron(MONTHLY), due = at(FEB)))
            clock.advance((at(FEB) - clock.millis()).milliseconds + 1.hours)
            val runner = runner()
            runner.ruleReading.stepAfterSend = { _, _ -> throw IllegalStateException("a step that fails") }
            LoggedEvents.of<TimerRunner>().use { logged ->
                runner.startPartition(0)
                eventually { held().slot == 2L }
                // The failure's message may quote the rule: its class only at WARN, the throwable at DEBUG.
                val warning = logged.events.single { it.level == Level.WARN }
                warning.throwableProxy.assert().isNull()
                warning.formattedMessage.assert().contains("IllegalStateException").doesNotContain("a step that fails")
                logged.events.count { it.level == Level.DEBUG && it.throwableProxy != null }.assert().isEqualTo(1)
            }
            held().status.assert().isEqualTo(TimerStatus.PENDING)
            held().slotDueAt.assert().isEqualTo(at("2026-03-01T00:00:00Z"))
            held().outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
            clock.advance(CLAIM * 3)
            delay()
            sent.assert().containsExactly(ScheduleContext(held().id, KEY, 1, at(FEB), 0))
            entry().assert().isNull()
        }

    @Test
    fun `a fatal error while the rule is read is the node's, and the timer is neither retried nor parked`(): Unit =
        runBlocking {
            // Only the first read fails so: the guard's own check decides, not a fatal read again as the part is found.
            TogglingZone.fatalReads.set(1)
            try {
                store.put(timer(ScheduleRule.Cron(MONTHLY, TogglingZone.ID)))
                val fatals = NodeFatals("node-1")
                runner(fatals = fatals).startPartition(0)
                eventually { fatals.isFatal || held().attempts > 0 }
                fatals.isFatal.assert().isTrue()
                fatals.first!!.error.assert().contains("OutOfMemoryError")
                held().status.assert().isEqualTo(TimerStatus.PENDING)
                held().attempts.assert().isEqualTo(0)
                entry().assert().isNull()
                sent.assert().isEmpty()
            } finally {
                TogglingZone.fatalReads.set(0)
            }
        }

    @Test
    fun `a fatal error in the step after a send is the node's, not a fallback`(): Unit = runBlocking {
        store.put(timer(ScheduleRule.Cron(MONTHLY), due = at(FEB)))
        clock.advance((at(FEB) - clock.millis()).milliseconds + 1.hours)
        val fatals = NodeFatals("node-1")
        val runner = runner(fatals = fatals)
        runner.ruleReading.stepAfterSend = { _, _ -> throw OutOfMemoryError("a step that runs out of memory") }
        runner.startPartition(0)
        eventually { fatals.isFatal }
        sent.map { it.slot }.assert().containsExactly(1L)
        // Left claimed, as any fatal error leaves a timer: the next owner of the partition sends it once the claim lapses.
        held().status.assert().isEqualTo(TimerStatus.FIRING)
        entry().assert().isNull()
    }

    @Test
    fun `retries on one part of a rule log a WARN at most once a minute, a DEBUG each, and an ERROR at each park`(): Unit =
        runBlocking {
            // main: an ERROR with the throwable at every poll.
            LoggedEvents.of<TimerRunner>().use { logged ->
                val time = TestTimeSource()
                val runner = runner()
                runner.ruleReading.unreadableWarnings = RepeatedWarnings(timeSource = time)
                runner.startPartition(0)
                listOf("first", "second").forEach { key ->
                    store.put(timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE), key = key))
                    afterAttempt(1, key).status.assert().isEqualTo(TimerStatus.PENDING)
                }
                time += 1.minutes
                clock.advance(retry.backoff(1))
                listOf("first", "second").forEach { afterAttempt(2, it).status.assert().isEqualTo(TimerStatus.PENDING) }
                clock.advance(retry.backoff(2))
                listOf("first", "second").forEach { afterAttempt(3, it).status.assert().isEqualTo(TimerStatus.PARKED) }
                val warnings = logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
                warnings.size.assert().isEqualTo(2)
                warnings[0].assert().contains("The time zone of the rule of the timer").contains("#first@1")
                    .contains("(attempt 1); retrying in ${retry.backoff(1)}").doesNotContain("more retried")
                warnings[1].assert().contains("(attempt 2); retrying in ${retry.backoff(2)}")
                    .contains("(1 more retried so since the last line)")
                val errors = logged.events.filter { it.level == Level.ERROR }.map { it.formattedMessage }
                errors.size.assert().isEqualTo(2)
                listOf("#first@1", "#second@1").forEach { id ->
                    val parks = errors.count { id in it && "could not be read on this node in 3 attempts" in it }
                    parks.assert().isEqualTo(1)
                }
                logged.events.filter { it.level == Level.DEBUG && it.throwableProxy != null }
                    .map { it.formattedMessage }.filter { "cannot be stepped through" in it }.size
                    .assert().isEqualTo(2 * retry.maxAttempts)
                logged.events.filter { it.level.isGreaterOrEqual(Level.WARN) }.forEach { event ->
                    event.throwableProxy.assert().isNull()
                    event.formattedMessage.assert().doesNotContain(UNKNOWN_ZONE).doesNotContain("Mars")
                }
            }
        }

    // Readable rules fire and settle as on main.

    @Test
    fun `a timer due once fires and is done`(): Unit = runBlocking {
        val due = clock.millis()
        store.put(timer(ScheduleRule.At(due), due = due))
        runner().startPartition(0)
        eventually { held().status == TimerStatus.FIRED }
        held().slot.assert().isEqualTo(1L)
        held().dueAt.assert().isEqualTo(due)
        sent.map { it.slot }.assert().containsExactly(1L)
    }

    @Test
    fun `a cron timer whose rule names no later time fires its slot and is done`(): Unit = runBlocking {
        // 30 February never comes: stored before the check where a rule is set, its one slot fires and nothing after.
        store.put(timer(ScheduleRule.Cron("0 0 0 30 2 *")))
        runner().startPartition(0)
        eventually { held().status == TimerStatus.FIRED }
        held().attempts.assert().isEqualTo(1)
        sent.map { it.slot }.assert().containsExactly(1L)
    }

    @Test
    fun `a readable coalescing timer sends the latest slot due and moves on`(): Unit = runBlocking {
        store.put(timer(ScheduleRule.Cron(MONTHLY), due = at(FEB)))
        clock.advance((at("2026-04-02T00:00:00Z") - clock.millis()).milliseconds)
        runner().startPartition(0)
        eventually { held().slot == 4L }
        sent.single().assert().isEqualTo(ScheduleContext(held().id, KEY, 3, at("2026-04-01T00:00:00Z"), 2))
        held().slotDueAt.assert().isEqualTo(at("2026-05-01T00:00:00Z"))
        held().status.assert().isEqualTo(TimerStatus.PENDING)
    }

    @Test
    fun `a readable catching-up timer sends each slot in turn`(): Unit = runBlocking {
        store.put(timer(ScheduleRule.Cron(MONTHLY, misfire = Misfire.CATCH_UP), due = at(FEB)))
        clock.advance((at("2026-04-02T00:00:00Z") - clock.millis()).milliseconds)
        runner().startPartition(0)
        eventually { held().slot == 4L }
        sent.map { it.slot to it.due }.assert().containsExactly(
            1L to at(FEB),
            2L to at("2026-03-01T00:00:00Z"),
            3L to at("2026-04-01T00:00:00Z"),
        )
        held().status.assert().isEqualTo(TimerStatus.PENDING)
    }

    /** Lets the loop run a few rounds on the clock as the test left it. */
    private suspend fun delay() {
        val from = loops.first().rounds
        eventually { loops.first().rounds >= from + 5 }
    }

    private companion object {
        const val KEY = "invoice"
        const val MONTHLY = "0 0 0 1 * *"
        const val UNPARSED = "0 0 0 32 * *"
        const val UNKNOWN_ZONE = "Mars/Olympus"
        const val FEB = "2026-02-01T00:00:00Z"
        val CLAIM = 2.seconds

        fun at(text: String): Long = Instant.parse(text).toEpochMilli()
    }
}
