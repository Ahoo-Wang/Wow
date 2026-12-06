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
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.zone.ZoneRules
import java.time.zone.ZoneRulesException
import java.time.zone.ZoneRulesProvider
import java.util.NavigableMap
import java.util.TreeMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * A stored timer whose rule the firing node cannot step through (#7537 C): everything the runner computes from the
 * rule for a send is computed before the claim, so such a timer parks once, at its slot as loaded and unsent, with a
 * reason naming its schedule's key and the part that fails, never the rule's text; a readable rule fires and settles
 * as before.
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
                retry = RetryPolicy(maxAttempts = 3, initialBackoff = 1.seconds, maxBackoff = 1.minutes),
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
    )

    private suspend fun held(key: String = KEY): Timer = checkNotNull(store.find(order("o-1"), key))

    private suspend fun entry(target: AggregateRef = order("o-1")) =
        ledger.parked(runners.first().parkedSubscription, target)

    /** Waits for [key]'s timer to be PARKED, then holds that it parked once, at [slot] as loaded, and nothing sent. */
    private suspend fun parkedUnsent(part: String, slot: Long = 1, key: String = KEY): Timer {
        eventually { held(key).status == TimerStatus.PARKED }
        val parked = held(key)
        parked.slot.assert().isEqualTo(slot)
        parked.attempts.assert().isEqualTo(1)
        sent.assert().isEmpty()
        val reason = "me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException: schedule '$key' $part not readable"
        parked.outcome.assert().startsWith(reason)
        checkNotNull(entry()).reason.assert().isEqualTo("${parked.id}: ${parked.outcome}")
        return parked
    }

    @Test
    fun `a coalescing timer whose time zone this node does not know parks once, unsent`(): Unit = runBlocking {
        // main: the slot caught up before the claim fails every poll, escaping the attempt; never parked.
        store.put(timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE)))
        runner().startPartition(0)
        parkedUnsent("time zone")
    }

    @Test
    fun `a coalescing timer whose expression this node does not parse parks once, unsent`(): Unit = runBlocking {
        // main: as for the time zone, the expression fails before the claim every poll; never parked.
        store.put(timer(ScheduleRule.Cron(UNPARSED)))
        runner().startPartition(0)
        parkedUnsent("expression")
    }

    @Test
    fun `a catching-up timer whose time zone this node does not know parks before its slot is sent`(): Unit =
        runBlocking {
            // main: the slot is claimed and sent, then stepping to the next fails after the send, the claim lapses,
            // and the slot is sent again every claim, never moving on.
            store.put(timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE, Misfire.CATCH_UP)))
            runner().startPartition(0)
            eventually { sent.isNotEmpty() || held().status == TimerStatus.PARKED }
            sent.assert().isEmpty()
            parkedUnsent("time zone")
            clock.advance(CLAIM * 3)
            delay()
            sent.assert().isEmpty()
            held().status.assert().isEqualTo(TimerStatus.PARKED)
        }

    @Test
    fun `an expired slot whose rule this node cannot step through parks instead of moving on`(): Unit = runBlocking {
        // main: the expired slot's step to the next fails before anything is written; the timer stays PENDING and
        // fails again every poll.
        store.put(timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE, Misfire.CATCH_UP), due = clock.millis()))
        clock.advance(3.hours)
        runner(expiresAfter = 1.hours).startPartition(0)
        parkedUnsent("time zone")
    }

    @Test
    fun `the stored reason names the schedule and the part, never the expression or the zone`(): Unit = runBlocking {
        store.put(timer(ScheduleRule.Cron(UNPARSED, UNKNOWN_ZONE), key = "remind"))
        runner().startPartition(0)
        val parked = parkedUnsent("expression", key = "remind")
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
                val runner = runner()
                runner.startPartition(0)
                parkedUnsent("time zone")
                // The zone's data reaches this node, as an upgraded node's would.
                TogglingZone.known = true
                runner.retry(order("o-1")).assert().isEqualTo(1)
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
    fun `a timer cancelled after it was loaded is neither parked nor entered in the ledger`(): Unit = runBlocking {
        // main: the rule fails before the claim; nothing is parked either. Head: the claim from the row as loaded
        // fails, so neither the park nor the ledger entry is written.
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
            runner.stepAfterSend = { _, _ -> throw IllegalStateException("a step that fails") }
            runner.startPartition(0)
            eventually { held().slot == 2L }
            held().status.assert().isEqualTo(TimerStatus.PENDING)
            held().slotDueAt.assert().isEqualTo(at("2026-03-01T00:00:00Z"))
            held().outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
            clock.advance(CLAIM * 3)
            delay()
            sent.assert().containsExactly(ScheduleContext(held().id, KEY, 1, at(FEB), 0))
            entry().assert().isNull()
        }

    @Test
    fun `a fatal error while the rule is read is the node's, and the timer is not parked`(): Unit = runBlocking {
        TogglingZone.fatal = true
        try {
            store.put(timer(ScheduleRule.Cron(MONTHLY, TogglingZone.ID)))
            val fatals = NodeFatals("node-1")
            runner(fatals = fatals).startPartition(0)
            eventually { fatals.isFatal }
            fatals.first!!.error.assert().contains("OutOfMemoryError")
            held().status.assert().isEqualTo(TimerStatus.PENDING)
            entry().assert().isNull()
            sent.assert().isEmpty()
        } finally {
            TogglingZone.fatal = false
        }
    }

    @Test
    fun `a fatal error in the step after a send is the node's, not a fallback`(): Unit = runBlocking {
        store.put(timer(ScheduleRule.Cron(MONTHLY), due = at(FEB)))
        clock.advance((at(FEB) - clock.millis()).milliseconds + 1.hours)
        val fatals = NodeFatals("node-1")
        val runner = runner(fatals = fatals)
        runner.stepAfterSend = { _, _ -> throw OutOfMemoryError("a step that runs out of memory") }
        runner.startPartition(0)
        eventually { fatals.isFatal }
        sent.map { it.slot }.assert().containsExactly(1L)
        // Left claimed, as any fatal error leaves a timer: the next owner of the partition sends it once the claim lapses.
        held().status.assert().isEqualTo(TimerStatus.FIRING)
        entry().assert().isNull()
    }

    @Test
    fun `parks on one part of a rule log an ERROR at most once a minute, with the count, and a DEBUG each`(): Unit =
        runBlocking {
            LoggedEvents.of<TimerRunner>().use { logged ->
                val time = TestTimeSource()
                val runner = runner()
                runner.unreadableWarnings = RepeatedWarnings(timeSource = time)
                runner.startPartition(0)
                listOf("first", "second").forEach { key ->
                    store.put(timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE), key = key))
                    eventually { held(key).status == TimerStatus.PARKED }
                }
                time += 1.minutes
                store.put(timer(ScheduleRule.Cron(MONTHLY, UNKNOWN_ZONE), key = "third"))
                eventually { held("third").status == TimerStatus.PARKED }
                val errors = logged.events.filter { it.level == Level.ERROR }.map { it.formattedMessage }
                errors.size.assert().isEqualTo(2)
                errors[0].assert().contains("The time zone of the rule of the timer").contains("#first@1")
                    .doesNotContain("more parked")
                errors[1].assert().contains("#third@1").contains("(1 more parked so since the last line)")
                logged.events.filter { it.level == Level.DEBUG && it.throwableProxy != null }
                    .map { it.formattedMessage }.filter { "cannot be stepped through" in it }.size.assert().isEqualTo(3)
                errors.forEach { it.assert().doesNotContain(UNKNOWN_ZONE) }
            }
        }

    // Readable rules fire and settle as on main: the computations before the claim are the ones main made.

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

    /** A region whose rules this JVM knows only while [known]: a node's time-zone data, before and after an update. */
    private object TogglingZone : ZoneRulesProvider() {
        @Suppress("MayBeConst") // Not inlined: reading it initializes the object, which registers the provider.
        val ID = "Wow/Test-7537"

        @Volatile
        var known = false

        /** Whether reading the rules runs out of memory, a fatal error. */
        @Volatile
        var fatal = false

        init {
            registerProvider(this)
        }

        override fun provideZoneIds(): Set<String> = setOf(ID)

        override fun provideRules(zoneId: String, forCaching: Boolean): ZoneRules {
            if (fatal) {
                throw OutOfMemoryError("Reading the rules of $zoneId ran out of memory.")
            }
            if (!known) {
                throw ZoneRulesException("The rules of $zoneId are not on this node.")
            }
            return ZoneOffset.UTC.rules
        }

        override fun provideVersions(zoneId: String): NavigableMap<String, ZoneRules> = TreeMap()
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
