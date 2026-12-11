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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.timer.TimerFirer
import me.ahoo.wow.runtime.timer.TimerLoop
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.runtime.timer.TimerRunner
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds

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
            runner.claimForManualJob(slow.owner, "k", baseNow.toEpochMilli())
                .assert().isEqualTo(TimerRunner.ManualTimerClaim.InProgress)
            release.complete(Unit)
            inflight.await().status.assert().isEqualTo(TriggerStatus.EXECUTED)

            runner.claimForManualJob(orderType.ref("t1", "absent"), "k", baseNow.toEpochMilli())
                .assert().isEqualTo(TimerRunner.ManualTimerClaim.None)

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
            raceRunner.claimForManualJob(raced.owner, "k", baseNow.toEpochMilli())
                .assert().isEqualTo(TimerRunner.ManualTimerClaim.InProgress)
            runner.stop()
        } finally {
            loop.close()
        }
    }
}
