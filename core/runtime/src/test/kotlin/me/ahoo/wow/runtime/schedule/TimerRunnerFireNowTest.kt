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

package me.ahoo.wow.runtime.schedule

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.TriggeredCommand
import me.ahoo.wow.runtime.timer.DetailedTimerFirer
import me.ahoo.wow.runtime.timer.ManualTimerClaim
import me.ahoo.wow.runtime.timer.TimerFireResult
import me.ahoo.wow.runtime.timer.TimerFirer
import me.ahoo.wow.runtime.timer.TimerLoop
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.runtime.timer.TimerRunner
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class TimerRunnerFireNowTest {
    private val orderType = AggregateType("shop", "order")
    private val baseNow = Instant.parse("2020-01-01T00:00:00Z")

    private fun newTimer(
        id: String,
        key: String = "k",
        rule: ScheduleRule = ScheduleRule.At(baseNow.toEpochMilli() + 60_000),
    ): Timer = Timer(
        id = id,
        owner = orderType.ref("t1", id),
        key = key,
        version = 1,
        partition = 0,
        rule = rule,
        dueAt = baseNow.toEpochMilli() + 60_000,
        target = orderType.ref("t1", id),
        commandType = "shop.order.CancelOrder",
        body = """{"reason":"t"}""",
        sourceRequestId = "req-$id",
        sourceAppendId = "append-1",
    )

    @Test
    fun `fireNow should map plain TimerFirer outcomes, release claims on throw, and reject unreadable rules`(): Unit =
        runBlocking {
            val store = InMemoryTimerStore()
            val loop = TimerLoop(
                options = TimerOptions(pollInterval = 60.seconds, claimTtl = 5.seconds),
                clock = Clock.fixed(baseNow, ZoneOffset.UTC),
            )
            try {
                var mode = TimerOutcomes.COMMITTED
                val firer = TimerFirer { if (mode == "THROW") error("transport down") else mode }
                val runner = TimerRunner("shop", store, InMemoryFailureLedger(), firer, loop)
                runner.startPartition(0)

                listOf(
                    TimerOutcomes.COMMITTED to CommandOutcomeStatus.COMMITTED,
                    TimerOutcomes.REJECTED to CommandOutcomeStatus.REJECTED,
                    TimerOutcomes.DUPLICATE to CommandOutcomeStatus.DUPLICATE,
                    TimerOutcomes.UNCHANGED to CommandOutcomeStatus.UNCHANGED,
                    TimerOutcomes.SENT to CommandOutcomeStatus.SENT,
                    "unrecognized-outcome" to CommandOutcomeStatus.COMMITTED,
                ).forEachIndexed { idx, (outcome, expected) ->
                    mode = outcome
                    val timer = newTimer("plain-$idx").also { store.put(it) }
                    val res = runner.fireNow(timer.owner, "k")
                    res.status.assert().isEqualTo(TriggerStatus.EXECUTED)
                    res.commands.single().status.assert().isEqualTo(expected)
                }

                mode = "THROW"
                val throwing = newTimer("throw-1").also { store.put(it) }
                runner.fireNow(throwing.owner, "k").status.assert().isEqualTo(TriggerStatus.FAILED)
                store.find(throwing.owner, "k")!!.status.assert().isEqualTo(TimerStatus.PENDING)

                val badRule = newTimer("bad-rule", rule = ScheduleRule.Cron("0 0 0 30 2 *", "Invalid/Zone"))
                    .also { store.put(it) }
                runner.fireNow(badRule.owner, "k").status.assert().isEqualTo(TriggerStatus.FAILED)
                runner.stop()
            } finally {
                loop.close()
            }
        }

    @Test
    fun `fireNow and claimForManualJob should detect local contention and CAS settle races`(): Unit = runBlocking {
        val store = InMemoryTimerStore()
        val loop = TimerLoop(
            options = TimerOptions(pollInterval = 60.seconds, claimTtl = 5.seconds),
            clock = Clock.fixed(baseNow, ZoneOffset.UTC),
        )
        try {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val blockingFirer = TimerFirer {
                entered.complete(Unit)
                release.await()
                TimerOutcomes.COMMITTED
            }
            val runner = TimerRunner("shop", store, InMemoryFailureLedger(), blockingFirer, loop)
            runner.startPartition(0)

            val slow = newTimer("slow-1").also { store.put(it) }
            val inflight = async { runner.fireNow(slow.owner, "k") }
            entered.await()
            runner.fireNow(slow.owner, "k").status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            runner.manualJobs.claim(slow.owner, "k")
                .assert().isEqualTo(ManualTimerClaim.InProgress)
            release.complete(Unit)
            inflight.await().status.assert().isEqualTo(TriggerStatus.EXECUTED)

            runner.manualJobs.claim(orderType.ref("t1", "absent"), "k")
                .assert().isEqualTo(ManualTimerClaim.None)

            val raceStore = object : TimerStore by store {
                var loseNext = true
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (loseNext) {
                        loseNext = false
                        return changes.map { false }
                    }
                    return store.settle(changes)
                }
            }
            val raceRunner = TimerRunner("shop", raceStore, InMemoryFailureLedger(), blockingFirer, loop)
            val raced = newTimer("race-1").also { store.put(it) }
            raceRunner.fireNow(raced.owner, "k").status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            raceStore.loseNext = true
            raceRunner.manualJobs.claim(raced.owner, "k")
                .assert().isEqualTo(ManualTimerClaim.InProgress)
            runner.stop()
        } finally {
            loop.close()
        }
    }

    @Test
    fun `fireNow and claimForManualJob should detect local reservation contention before store settle completes`(): Unit =
        runBlocking {
            val store = InMemoryTimerStore()
            val loop = TimerLoop(
                options = TimerOptions(pollInterval = 60.seconds, claimTtl = 5.seconds),
                clock = Clock.fixed(baseNow, ZoneOffset.UTC),
            )
            try {
                val settleEntered = CompletableDeferred<Unit>()
                val settleRelease = CompletableDeferred<Unit>()
                val slowSettleStore = object : TimerStore by store {
                    var blockOnce = true
                    override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                        if (blockOnce) {
                            blockOnce = false
                            settleEntered.complete(Unit)
                            settleRelease.await()
                        }
                        return store.settle(changes)
                    }
                }
                val runner = TimerRunner(
                    "shop",
                    slowSettleStore,
                    InMemoryFailureLedger(),
                    TimerFirer { TimerOutcomes.COMMITTED },
                    loop,
                )
                runner.startPartition(0)

                val timer = newTimer("local-contention").also { store.put(it) }
                val first = async { runner.fireNow(timer.owner, "k") }
                settleEntered.await()

                // Timer is still PENDING in store, so contention is caught by local part.sending reservation.
                val concurrentFire = runner.fireNow(timer.owner, "k")
                concurrentFire.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
                concurrentFire.timerStatus.assert().isEqualTo(TimerStatus.FIRING)

                val concurrentClaim = runner.manualJobs.claim(timer.owner, "k")
                concurrentClaim.assert().isEqualTo(ManualTimerClaim.InProgress)

                settleRelease.complete(Unit)
                first.await().status.assert().isEqualTo(TriggerStatus.EXECUTED)
                runner.stop()
            } finally {
                loop.close()
            }
        }

    @Test
    fun `fireNow should restore claim on cancellation, store errors, and detailed firer failures`(): Unit = runBlocking {
        val store = InMemoryTimerStore()
        val loop = TimerLoop(
            options = TimerOptions(pollInterval = 60.seconds, claimTtl = 5.seconds),
            clock = Clock.fixed(baseNow, ZoneOffset.UTC),
        )
        try {
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            var detailedMode = "HOLD"
            val detailedFirer = object : DetailedTimerFirer {
                override suspend fun fire(timer: Timer): String = TimerOutcomes.COMMITTED
                override suspend fun fireDetailed(timer: Timer, effectiveNow: Long?, realNow: Long): TimerFireResult {
                    return when (detailedMode) {
                        "HOLD" -> {
                            entered.complete(Unit)
                            hold.await()
                            TimerFireResult(
                                outcome = ObservedOutcome.COMMITTED,
                                command = TriggeredCommand(
                                    timer.requestId,
                                    timer.commandType,
                                    timer.target,
                                    CommandOutcomeStatus.COMMITTED,
                                ),
                            )
                        }

                        "FAILED_NO_ERROR" -> TimerFireResult(
                            command = TriggeredCommand(
                                timer.requestId,
                                timer.commandType,
                                timer.target,
                                CommandOutcomeStatus.FAILED,
                                error = null,
                            ),
                            failed = IllegalStateException("downstream unreachable"),
                        )

                        "NULL_OUTCOME" -> TimerFireResult(
                            outcome = null,
                            command = TriggeredCommand(
                                timer.requestId,
                                timer.commandType,
                                timer.target,
                                CommandOutcomeStatus.COMMITTED,
                            ),
                        )

                        else -> TimerFireResult(
                            outcome = ObservedOutcome.COMMITTED,
                            command = TriggeredCommand(
                                timer.requestId,
                                timer.commandType,
                                timer.target,
                                CommandOutcomeStatus.COMMITTED,
                            ),
                        )
                    }
                }
            }

            // Exercise default effectiveNow parameter on DetailedTimerFirer directly.
            detailedMode = "OK"
            val probeTimer = newTimer("probe")
            detailedFirer.fireDetailed(probeTimer, realNow = baseNow.toEpochMilli())
                .outcome.assert().isEqualTo(ObservedOutcome.COMMITTED)

            // 1. Cancellation after claim restores timer to PENDING and propagates CancellationException.
            detailedMode = "HOLD"
            val runner = TimerRunner("shop", store, InMemoryFailureLedger(), detailedFirer, loop)
            runner.startPartition(0)
            val cancelTimer = newTimer("cancel-after-claim").also { store.put(it) }
            val job = launch { runner.fireNow(cancelTimer.owner, "k") }
            entered.await()
            job.cancelAndJoin()
            store.find(cancelTimer.owner, "k")!!.status.assert().isEqualTo(TimerStatus.PENDING)

            // 2. DetailedTimerFirer returns failed != null with null command error -> falls back to failure reason.
            detailedMode = "FAILED_NO_ERROR"
            val noErrTimer = newTimer("failed-no-error").also { store.put(it) }
            val noErrResult = runner.fireNow(noErrTimer.owner, "k")
            noErrResult.status.assert().isEqualTo(TriggerStatus.FAILED)
            noErrResult.reason.assert().isNotNull().contains("IllegalStateException")
            store.find(noErrTimer.owner, "k")!!.status.assert().isEqualTo(TimerStatus.PENDING)

            // 3. DetailedTimerFirer returns null outcome without failed -> caught, restored, returns FAILED.
            detailedMode = "NULL_OUTCOME"
            val nullOutTimer = newTimer("null-outcome").also { store.put(it) }
            runner.fireNow(nullOutTimer.owner, "k").status.assert().isEqualTo(TriggerStatus.FAILED)
            store.find(nullOutTimer.owner, "k")!!.status.assert().isEqualTo(TimerStatus.PENDING)

            // 4. Store settle throws or cancels before claim is assigned (claimed == null path).
            val preClaimEntered = CompletableDeferred<Unit>()
            val preClaimHold = CompletableDeferred<Unit>()
            var storeMode = "THROW"
            val failingStore = object : TimerStore by store {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> = when (storeMode) {
                    "THROW" -> throw IllegalStateException("timer store down")
                    "CANCEL" -> {
                        preClaimEntered.complete(Unit)
                        preClaimHold.await()
                        store.settle(changes)
                    }

                    else -> store.settle(changes)
                }
            }
            val failingRunner = TimerRunner("shop", failingStore, InMemoryFailureLedger(), detailedFirer, loop)
            val storeErrTimer = newTimer("store-throw").also { store.put(it) }
            failingRunner.fireNow(storeErrTimer.owner, "k").status.assert().isEqualTo(TriggerStatus.FAILED)

            storeMode = "CANCEL"
            val preCancelJob = launch { failingRunner.fireNow(storeErrTimer.owner, "k") }
            preClaimEntered.await()
            preCancelJob.cancelAndJoin()

            runner.stop()
        } finally {
            loop.close()
        }
    }

    private suspend fun putSettled(
        store: InMemoryTimerStore,
        id: String,
        status: TimerStatus,
        dueAt: Long = baseNow.toEpochMilli() + 60_000,
        slotDueAt: Long = baseNow.toEpochMilli() + 60_000,
    ): Timer {
        val base = newTimer(id).copyWith(slotDueAt = slotDueAt)
        store.put(base)
        store.settle(listOf(TimerChange(base, base.copyWith(status = status, dueAt = dueAt, outcome = null))))
            .single().assert().isTrue()
        return base
    }

    @Test
    fun `fireNow should reclaim expired FIRING timers, a manual claim leave them, and both refuse non-claimable statuses`(): Unit =
        runBlocking {
            val store = InMemoryTimerStore()
            // The loop reads the store once, at its first round, and again only a poll interval later on its time
            // source, which never moves here: once that read has answered, the loop holds none of the rows put below.
            // A lapsed FIRING row it read would be its to send, and `fireNow` would find it reserved (#9073).
            val polled = CompletableDeferred<Unit>()
            val polledStore = object : TimerStore by store {
                override suspend fun due(partitions: Set<Int>, until: Long, perPartition: Int): List<Timer> =
                    store.due(partitions, until, perPartition).also { polled.complete(Unit) }
            }
            val loop = TimerLoop(
                options = TimerOptions(pollInterval = 60.seconds, claimTtl = 5.seconds),
                clock = Clock.fixed(baseNow, ZoneOffset.UTC),
                timeSource = TestTimeSource(),
            )
            try {
                val runner = TimerRunner(
                    "shop",
                    polledStore,
                    InMemoryFailureLedger(),
                    TimerFirer { error("simulated fire error") },
                    loop,
                )
                runner.startPartition(0)
                polled.await()

                val expiredSlotDue = baseNow.toEpochMilli() + 30_000
                val expiredFire = putSettled(
                    store,
                    "expired-fire",
                    TimerStatus.FIRING,
                    baseNow.toEpochMilli() - 1_000,
                    expiredSlotDue
                )
                runner.fireNow(expiredFire.owner, "k").status.assert().isEqualTo(TriggerStatus.FAILED)
                val restoredAfterFail = store.find(expiredFire.owner, "k")!!
                restoredAfterFail.status.assert().isEqualTo(TimerStatus.PENDING)
                restoredAfterFail.dueAt.assert().isEqualTo(expiredSlotDue)

                val expiredManual = putSettled(
                    store,
                    "expired-manual",
                    TimerStatus.FIRING,
                    baseNow.toEpochMilli() - 1_000,
                    expiredSlotDue
                )
                // A manual run never takes over a lapsed claim, whose slot may still be being sent (#9014): the
                // owner of the partition sends it again or puts it back.
                runner.manualJobs.claim(expiredManual.owner, "k").assert().isEqualTo(ManualTimerClaim.Lapsed)
                val leftManual = store.find(expiredManual.owner, "k")!!
                leftManual.status.assert().isEqualTo(TimerStatus.FIRING)
                leftManual.dueAt.assert().isEqualTo(baseNow.toEpochMilli() - 1_000)

                listOf(TimerStatus.CANCELLED, TimerStatus.FIRED, TimerStatus.PARKING, TimerStatus.PARKED)
                    .forEachIndexed { idx, status ->
                        val base = putSettled(store, "status-$idx", status)
                        runner.manualJobs.claim(base.owner, "k").assert().isEqualTo(ManualTimerClaim.None)
                        if (status == TimerStatus.PARKED || status == TimerStatus.PARKING) {
                            val res = runner.fireNow(base.owner, "k")
                            res.status.assert().isEqualTo(TriggerStatus.PARKED)
                            res.timerStatus.assert().isEqualTo(status)
                            res.reason.assert().isNotNull().contains("${status.name.lowercase()} ()")
                        }
                    }
                runner.stop()
            } finally {
                loop.close()
            }
        }

    @Test
    fun `releaseManualJob advance fallbacks and fireNow CAS race outcomes should report accurately`(): Unit =
        runBlocking {
            val store = InMemoryTimerStore()
            val loop = TimerLoop(
                options = TimerOptions(pollInterval = 60.seconds, claimTtl = 5.seconds),
                clock = Clock.fixed(baseNow, ZoneOffset.UTC),
            )
            try {
                val runner = TimerRunner(
                    "shop",
                    store,
                    InMemoryFailureLedger(),
                    TimerFirer { TimerOutcomes.COMMITTED },
                    loop,
                )
                runner.startPartition(0)

                val oneShot = newTimer("oneshot-release", rule = ScheduleRule.At(baseNow.toEpochMilli() + 60_000))
                    .also { store.put(it) }
                val oneShotHeld = runner.manualJobs.claim(oneShot.owner, "k")
                    as ManualTimerClaim.Held
                runner.manualJobs.release(oneShotHeld, advance = true, realNow = baseNow.toEpochMilli())
                store.find(oneShot.owner, "k")!!.status.assert().isEqualTo(TimerStatus.PENDING)

                val badRule = newTimer("bad-release", rule = ScheduleRule.Cron("0 0 0 30 2 *", "Invalid/Zone"))
                    .also { store.put(it) }
                val badHeld = runner.manualJobs.claim(badRule.owner, "k")
                    as ManualTimerClaim.Held
                runner.manualJobs.release(badHeld, advance = true, realNow = baseNow.toEpochMilli())
                store.find(badRule.owner, "k")!!.status.assert().isEqualTo(TimerStatus.PENDING)

                var raceMode = "GONE"
                val raceStore = object : TimerStore by store {
                    override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                        if (raceMode == "FIRED") {
                            val existing = changes.single().loaded
                            store.settle(listOf(TimerChange(existing, existing.copyWith(status = TimerStatus.FIRED))))
                        }
                        return changes.map { false }
                    }

                    override suspend fun find(owner: me.ahoo.wow.api.aggregate.AggregateRef, key: String): Timer? {
                        val found = store.find(owner, key)
                        if (raceMode == "GONE" && found?.id == "race-gone") {
                            raceMode = "GONE_AFTER_FIRST"
                            return found
                        }
                        if (raceMode == "GONE_AFTER_FIRST" && found?.id == "race-gone") return null
                        return found
                    }
                }
                val raceRunner = TimerRunner(
                    "shop",
                    raceStore,
                    InMemoryFailureLedger(),
                    TimerFirer { TimerOutcomes.COMMITTED },
                    loop,
                )
                raceRunner.startPartition(0)

                val goneTimer = newTimer("race-gone").also { store.put(it) }
                raceMode = "GONE"
                val goneRes = raceRunner.fireNow(goneTimer.owner, "k")
                goneRes.status.assert().isEqualTo(TriggerStatus.NOT_FOUND)
                goneRes.timerId.assert().isNull()

                val firedRaceTimer = newTimer("race-fired").also { store.put(it) }
                raceMode = "FIRED"
                val firedRes = raceRunner.fireNow(firedRaceTimer.owner, "k")
                firedRes.status.assert().isEqualTo(TriggerStatus.NOT_FOUND)
                firedRes.timerStatus.assert().isEqualTo(TimerStatus.FIRED)

                val claimLossTimer = newTimer("claim-loss-part").also { store.put(it) }
                raceMode = "SIMPLE_LOSS"
                raceRunner.manualJobs.claim(claimLossTimer.owner, "k")
                    .assert().isEqualTo(ManualTimerClaim.InProgress)

                raceRunner.stop()
                runner.stop()
            } finally {
                loop.close()
            }
        }

    @Test
    fun `fireNow should list the sent command when post-send settle fails (#9427)`(): Unit = runBlocking {
        val backing = InMemoryTimerStore()
        val loop = TimerLoop(
            options = TimerOptions(pollInterval = 60.seconds, claimTtl = 5.seconds),
            clock = Clock.fixed(baseNow, ZoneOffset.UTC),
        )
        try {
            val settleFailures = AtomicInteger(0)
            val store = object : TimerStore by backing {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    val change = changes.single()
                    if (change.loaded.status == TimerStatus.FIRING && settleFailures.incrementAndGet() == 1) {
                        throw StorageUnavailableException("the settle write of the fired state is down once")
                    }
                    return backing.settle(changes)
                }
            }
            val runner = TimerRunner(
                "shop",
                store,
                InMemoryFailureLedger(),
                TimerFirer { TimerOutcomes.COMMITTED },
                loop,
            )
            val oneShot = newTimer("once-post-send-settle-fail").also { backing.put(it) }
            val result = runner.fireNow(oneShot.owner, "k")

            result.status.assert().isEqualTo(TriggerStatus.FAILED)
            result.reason.assert().isNotNull().contains("StorageUnavailableException")
            val command = result.commands.single()
            command.commandId.assert().isEqualTo(oneShot.requestId)
            command.commandType.assert().isEqualTo(oneShot.commandType)
            command.ref.assert().isEqualTo(oneShot.target)
            command.status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)

            val stored = backing.find(oneShot.owner, "k")!!
            stored.status.assert().isEqualTo(TimerStatus.PENDING)
            stored.outcome.assert().isNotNull().contains("StorageUnavailableException")
        } finally {
            loop.close()
        }
    }
}
