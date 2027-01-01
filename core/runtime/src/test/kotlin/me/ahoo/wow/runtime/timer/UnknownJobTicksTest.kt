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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.TickJob
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.kernel.schedule.UnknownScheduleJobException
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [UnknownJobTicks] and [TimerRunner] handling of ticks whose non-sharded job this node does not declare (#10420):
 * retries on backoff without incrementing [Timer.attempts] or parking, preserves `misfire`/`skipped`/`expireFrom`,
 * reports unknown jobs in health only when decided locally, and clears health on success, cancellation, settle loss,
 * and partition hand-off.
 */
class UnknownJobTicksTest {
    private val clock = TestClock(at("2026-01-15T00:00:00Z"))
    private val store = InMemoryTimerStore()
    private val ledger = InMemoryFailureLedger()
    private val loops = CopyOnWriteArrayList<TimerLoop>()
    private val runners = CopyOnWriteArrayList<TimerRunner>()
    private val retry = RetryPolicy(maxAttempts = 2, initialBackoff = 1.seconds, maxBackoff = 4.seconds)

    @AfterEach
    fun stop(): Unit = runBlocking {
        runners.forEach { it.stop() }
        loops.forEach { it.close() }
    }

    private fun runner(
        firer: TimerFirer,
        timers: TimerStore = store,
        expiresAfter: Duration? = null,
    ): TimerRunner {
        val loop = TimerLoop(
            TimerOptions(
                pollInterval = 5.milliseconds,
                lookahead = 1.seconds,
                retry = retry,
                expiresAfter = expiresAfter,
                claimTtl = 10.seconds,
            ),
            clock,
        ).also { loops += it }
        return TimerRunner(SHOP, timers, ledger, firer, loop).also { runners += it }
    }

    private fun tickTimer(
        ref: AggregateRef,
        rule: ScheduleRule.Cron,
        due: Long = clock.millis() + 1_000L,
    ): Timer = Timer(
        id = "$ref#${ScheduleJobs.TICK_KEY}@1",
        owner = ref,
        key = ScheduleJobs.TICK_KEY,
        version = 1,
        partition = 0,
        rule = rule,
        dueAt = due,
        target = ref,
        commandType = ScheduleJobs.TICK_JOB,
        body = "{}",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    @Test
    fun `COALESCE unknown job retries past maxAttempts without parking, preserves skipped, and keeps attempt budget`():
        Unit = runBlocking {
        val ref = ScheduleJobModel.refOf(SHOP, "report", "acme")
        val mode = AtomicReference("unknown")
        val sent = CopyOnWriteArrayList<ScheduleContext>()
        val calls = AtomicInteger()
        val runner = runner(
            TimerFirer { timer ->
                calls.incrementAndGet()
                when (mode.get()) {
                    "unknown" -> throw UnknownJobTickException(ref, "report", decidedHere = true, "No job report.")
                    "transient" -> error("Transient store error")
                    else -> {
                        sent += timer.context
                        TimerOutcomes.COMMITTED
                    }
                }
            },
        )
        store.put(tickTimer(ref, ScheduleRule.Cron("* * * * * *", misfire = Misfire.COALESCE)))
        runner.startPartition(0)

        // Try 1 at t=1s -> backoff 1s (dueAt = 2s), attempts stays 0.
        clock.advance(1.seconds)
        eventually { calls.get() == 1 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
        val after1 = checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY))
        after1.attempts.assert().isEqualTo(0)
        after1.dueAt.assert().isEqualTo(at("2026-01-15T00:00:02Z"))
        after1.outcome.assert().isEqualTo("${FrameworkCodes.SCHEDULE_JOB_INVALID}: unknown job report")
        runner.unknownJobNames().assert().containsExactly("report")

        // Try 2 at t=2s -> backoff 2s (dueAt = 4s).
        clock.advance(1.seconds)
        eventually { calls.get() == 2 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
        checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY)).dueAt.assert().isEqualTo(at("2026-01-15T00:00:04Z"))

        // Try 3 at t=4s (past maxAttempts = 2) -> backoff 4s (dueAt = 8s), still PENDING and never parked.
        clock.advance(2.seconds)
        eventually { calls.get() == 3 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
        val after3 = checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY))
        after3.attempts.assert().isEqualTo(0)
        after3.dueAt.assert().isEqualTo(at("2026-01-15T00:00:08Z"))
        ledger.parked(runner.parkedSubscription, ref).assert().isNull()

        // An ordinary failure right after still has its full attempt budget (1 < maxAttempts = 2 -> PENDING, not PARKED).
        mode.set("transient")
        clock.advance(4.seconds)
        eventually { calls.get() == 4 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
        val afterTransient = checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY))
        afterTransient.attempts.assert().isEqualTo(1)
        ledger.parked(runner.parkedSubscription, ref).assert().isNull()
        // Ordinary failure leaves the unknown-job health entry untouched until a tick succeeds or is cancelled.
        runner.unknownJobNames().assert().containsExactly("report")

        // Job returns at t=9s: coalesces to slot 9 with 8 slots skipped, and clears health.
        mode.set("ok")
        clock.advance(1.seconds)
        eventually { sent.size == 1 && runner.unknownJobNames().isEmpty() }
        sent.single().slot.assert().isEqualTo(9L)
        sent.single().skipped.assert().isEqualTo(8L)
    }

    @Test
    fun `CATCH_UP unknown job preserves expireFrom across retries so overdue slots expire once the job returns`():
        Unit = runBlocking {
        val ref = ScheduleJobModel.refOf(SHOP, "catchup", "acme")
        val known = AtomicBoolean(false)
        val calls = AtomicInteger()
        val sent = CopyOnWriteArrayList<ScheduleContext>()
        val runner = runner(
            firer = TimerFirer { timer ->
                calls.incrementAndGet()
                if (!known.get()) {
                    throw UnknownJobTickException(ref, "catchup", decidedHere = true, "No job catchup.")
                }
                sent += timer.context
                TimerOutcomes.COMMITTED
            },
            expiresAfter = 5.seconds,
        )
        store.put(tickTimer(ref, ScheduleRule.Cron("* * * * * *", misfire = Misfire.CATCH_UP)))
        runner.startPartition(0)

        // Try 1 at t=1s, Try 2 at t=2s, Try 3 at t=4s: expireFrom stays anchored at slot 1's due time (t=1s).
        clock.advance(1.seconds)
        eventually { calls.get() == 1 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
        checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY)).expireFrom.assert().isEqualTo(at("2026-01-15T00:00:01Z"))

        clock.advance(1.seconds)
        eventually { calls.get() == 2 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
        checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY)).expireFrom.assert().isEqualTo(at("2026-01-15T00:00:01Z"))

        clock.advance(2.seconds)
        eventually { calls.get() == 3 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
        checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY)).expireFrom.assert().isEqualTo(at("2026-01-15T00:00:01Z"))

        // At t=8s the job returns: slots 1 (7s old) and 2 (6s old) expire (> 5s), slot 3 (5s old) fires first.
        known.set(true)
        clock.advance(4.seconds)
        eventually { sent.isNotEmpty() }
        sent.first().slot.assert().isEqualTo(3L)
        sent.first().due.assert().isEqualTo(at("2026-01-15T00:00:03Z"))
    }

    @Test
    fun `health tracks local unknown jobs per instance, ignores forwarded ones, and clears on cancel, hand-off, and lost settle`():
        Unit = runBlocking {
        val acme = ScheduleJobModel.refOf(SHOP, "report", "acme")
        val globex = ScheduleJobModel.refOf(SHOP, "report", "globex")
        val remote = ScheduleJobModel.refOf(SHOP, "remote", "acme")
        val raced = ScheduleJobModel.refOf(SHOP, "raced", "acme")
        val loseRacedSettle = AtomicBoolean(false)
        val racingStore = object : TimerStore by store {
            override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                val retryWrite = changes.singleOrNull()?.takeIf {
                    it.loaded.owner == raced &&
                        it.loaded.status == TimerStatus.FIRING &&
                        it.next.status == TimerStatus.PENDING
                }
                if (retryWrite != null && loseRacedSettle.compareAndSet(true, false)) {
                    // Simulate a concurrent DisableJob cancelling the timer while the tick was in flight.
                    store.cancel(retryWrite.loaded.owner, retryWrite.loaded.key, 2)
                    return listOf(false)
                }
                return store.settle(changes)
            }
        }
        val calls = AtomicInteger()
        val runner = runner(
            firer = TimerFirer { timer ->
                calls.incrementAndGet()
                val local = timer.owner != remote
                throw UnknownJobTickException(timer.owner, timer.owner.id, decidedHere = local, "No job.")
            },
            timers = racingStore,
        )
        store.put(tickTimer(acme, ScheduleRule.Cron("* * * * * *")))
        store.put(tickTimer(globex, ScheduleRule.Cron("* * * * * *")))
        store.put(tickTimer(remote, ScheduleRule.Cron("* * * * * *")))
        runner.startPartition(0)

        clock.advance(1.seconds)
        eventually {
            calls.get() >= 3 &&
                listOf(acme, globex, remote).all { store.find(it, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
        }
        // Only locally decided unknown jobs enter health; remote (forwarded) does not.
        runner.unknownJobNames().assert().containsExactly("report")

        // Cancelling a non-tick key does not clear it; cancelling one of two tenants keeps the job in health.
        runner.cancelled(acme, "other")
        runner.unknownJobNames().assert().containsExactly("report")
        runner.cancelled(acme, ScheduleJobs.TICK_KEY)
        runner.unknownJobNames().assert().containsExactly("report")
        runner.cancelled(globex, ScheduleJobs.TICK_KEY)
        runner.unknownJobNames().assert().isEmpty()

        // A lost settle (concurrent DisableJob racing the tick) clears health instead of leaving a stale entry.
        store.put(tickTimer(raced, ScheduleRule.Cron("* * * * * *"), due = clock.millis() + 1_000L))
        loseRacedSettle.set(true)
        clock.advance(1.seconds)
        eventually {
            store.find(raced, ScheduleJobs.TICK_KEY)?.status == TimerStatus.CANCELLED &&
                "raced" !in runner.unknownJobNames()
        }

        // Partition hand-off drops all unknown-job entries of that partition.
        val handoff = ScheduleJobModel.refOf(SHOP, "handoff", "acme")
        store.put(tickTimer(handoff, ScheduleRule.Cron("* * * * * *"), due = clock.millis() + 1_000L))
        clock.advance(1.seconds)
        eventually { "handoff" in runner.unknownJobNames() }
        runner.stopPartition(0)
        runner.unknownJobNames().assert().isEmpty()
    }

    @Test
    fun `fireNow on an unknown job puts the timer back pending without parking or polluting health`(): Unit =
        runBlocking {
            val ref = ScheduleJobModel.refOf(SHOP, "report", "acme")
            val runner = runner(
                TimerFirer {
                    throw UnknownJobTickException(ref, "report", decidedHere = true, "No job report.")
                },
            )
            store.put(tickTimer(ref, ScheduleRule.Cron("* * * * * *"), due = clock.millis() + 60_000L))
            val result = runner.fireNow(ref, ScheduleJobs.TICK_KEY)
            result.status.assert().isEqualTo(TriggerStatus.FAILED)
            val after = checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY))
            after.status.assert().isEqualTo(TimerStatus.PENDING)
            after.attempts.assert().isEqualTo(0)
            ledger.parked(runner.parkedSubscription, ref).assert().isNull()
            runner.unknownJobNames().assert().isEmpty()
        }

    @Test
    fun `claim preserves expireFrom across retries while busy, ordinary retry, and ordinary park clear it`(): Unit =
        runBlocking {
            val ref = ScheduleJobModel.refOf(SHOP, "expiry", "acme")
            val actions = CopyOnWriteArrayList(
                listOf("unknown", "busy", "unknown", "ordinary", "unknown", "ordinary"),
            )
            val seenClaimExpiry = CopyOnWriteArrayList<Long?>()
            val calls = AtomicInteger()
            val runner = runner(
                firer = TimerFirer { timer ->
                    seenClaimExpiry += store.find(timer.owner, ScheduleJobs.TICK_KEY)?.expireFrom
                    val step = actions[calls.getAndIncrement()]
                    when (step) {
                        "unknown" -> throw UnknownJobTickException(ref, "expiry", decidedHere = true, "No job expiry.")
                        "busy" -> throw CommandBusyException(ref, timer.requestId, "Busy")
                        else -> error("Ordinary failure")
                    }
                },
                expiresAfter = 30.seconds,
            )
            val t1 = at("2026-01-15T00:00:01Z")
            store.put(tickTimer(ref, ScheduleRule.Cron("* * * * * *", misfire = Misfire.CATCH_UP)))
            runner.startPartition(0)

            // 1) Unknown job sets expireFrom = t1.
            clock.advance(1.seconds)
            eventually { calls.get() == 1 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
            checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY)).expireFrom.assert().isEqualTo(t1)

            // 2) Next claim preserves expireFrom = t1 on the FIRING row; CommandBusyException clears it on PENDING.
            clock.advance(1.seconds)
            eventually { calls.get() == 2 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
            seenClaimExpiry[1].assert().isEqualTo(t1)
            checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY)).expireFrom.assert().isNull()

            // 3) Unknown job sets expireFrom again (now anchored at the retry's dueAt), then ordinary retry clears it.
            val afterBusyDue = checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY)).dueAt
            clock.advance(1.seconds)
            eventually { calls.get() == 3 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
            checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY)).expireFrom.assert().isEqualTo(afterBusyDue)

            clock.advance(2.seconds)
            eventually { calls.get() == 4 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
            seenClaimExpiry[3].assert().isEqualTo(afterBusyDue)
            val afterOrdinary = checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY))
            afterOrdinary.attempts.assert().isEqualTo(1)
            afterOrdinary.expireFrom.assert().isNull()

            // 4) Unknown job sets expireFrom again at attempts = 1, then final ordinary failure parks with expireFrom = null.
            val afterOrdinaryDue = afterOrdinary.dueAt
            clock.advance(1.seconds)
            eventually { calls.get() == 5 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PENDING }
            checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY)).expireFrom.assert().isEqualTo(afterOrdinaryDue)

            clock.advance(4.seconds)
            eventually { calls.get() == 6 && store.find(ref, ScheduleJobs.TICK_KEY)?.status == TimerStatus.PARKED }
            seenClaimExpiry[5].assert().isEqualTo(afterOrdinaryDue)
            checkNotNull(store.find(ref, ScheduleJobs.TICK_KEY)).expireFrom.assert().isNull()
        }

    @Test
    fun `unknownJobOf distinguishes local vs forwarded failures and ignores rejected, unknown, and other error codes`() {
        val ref = ScheduleJobModel.refOf(SHOP, "report", "acme")
        val command = Command("c-1", "r-1", ref, TickJob())
        val fn = FunctionInfo(FunctionKind.COMMAND, SHOP, ScheduleJobs.AGGREGATE, "TickJob")
        fun settlement(status: CommandResult.Status, code: String, cause: Throwable? = null): Settlement = Settlement(
            committed = CommandResult(
                commandId = command.id,
                requestId = command.requestId,
                correlationId = command.id,
                ref = ref,
                hop = Hop.committed(SHOP),
                function = fn,
                status = status,
                error = ErrorInfo(code, "No job report in $SHOP."),
                signalTime = 1L,
            ),
            cause = cause,
        )

        val localCause = UnknownScheduleJobException(ref, "report")
        val local = settlement(CommandResult.Status.FAILED, FrameworkCodes.SCHEDULE_JOB_INVALID, localCause)
            .unknownJobOf(command)
        local.assert().isNotNull()
        local!!.decidedHere.assert().isTrue()
        local.job.assert().isEqualTo("report")

        val forwarded = settlement(CommandResult.Status.FAILED, FrameworkCodes.SCHEDULE_JOB_INVALID)
            .unknownJobOf(command)
        forwarded.assert().isNotNull()
        forwarded!!.decidedHere.assert().isFalse()
        forwarded.job.assert().isEqualTo("report")

        settlement(CommandResult.Status.REJECTED, FrameworkCodes.SCHEDULE_JOB_INVALID).unknownJobOf(command)
            .assert().isNull()
        settlement(CommandResult.Status.UNKNOWN, FrameworkCodes.SCHEDULE_JOB_INVALID).unknownJobOf(command)
            .assert().isNull()
        settlement(CommandResult.Status.FAILED, FrameworkCodes.COMMAND_FAILED).unknownJobOf(command)
            .assert().isNull()
    }

    private fun at(iso: String): Long = Instant.parse(iso).toEpochMilli()
}
