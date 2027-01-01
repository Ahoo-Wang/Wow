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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** Manual `fireNow` when post-send settle loses a race to another writer (#9780). */
class TimerRunnerFireNowSettleTest {
    private val orderType = AggregateType("shop", "order")
    private val baseNow = Instant.parse("2020-01-01T00:00:00Z")

    private fun newTimer(id: String): Timer = Timer(
        id = id,
        owner = orderType.ref("t1", id),
        key = "k",
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(baseNow.toEpochMilli() + 60_000),
        dueAt = baseNow.toEpochMilli() + 60_000,
        target = orderType.ref("t1", id),
        commandType = "shop.order.CancelOrder",
        body = """{"reason":"t"}""",
        sourceRequestId = "req-$id",
        sourceAppendId = "append-1",
    )

    private fun racingStore(
        backing: InMemoryTimerStore,
        calls: AtomicInteger,
        onPostSend: suspend (Timer) -> Unit,
        hideAfterPostSend: Boolean = false,
    ): TimerStore = object : TimerStore by backing {
        override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
            val change = changes.single()
            if (change.loaded.status == TimerStatus.FIRING) {
                calls.incrementAndGet()
                onPostSend(change.loaded)
                return listOf(false)
            }
            return backing.settle(changes)
        }

        override suspend fun find(owner: AggregateRef, key: String): Timer? =
            if (hideAfterPostSend && calls.get() > 0) null else backing.find(owner, key)
    }

    private suspend fun withLoop(block: suspend (TimerLoop) -> Unit) {
        val loop = TimerLoop(
            options = TimerOptions(pollInterval = 60.seconds, claimTtl = 5.seconds),
            clock = Clock.fixed(baseNow, ZoneOffset.UTC),
        )
        try {
            block(loop)
        } finally {
            loop.close()
        }
    }

    @Test
    fun `fireNow should answer from the store's fired or cancelled row with the sent command (#9780)`(): Unit =
        runBlocking {
            withLoop { loop ->
                val backing = InMemoryTimerStore()
                var concurrentStatus = TimerStatus.FIRED
                val calls = AtomicInteger(0)
                val store = racingStore(backing, calls, onPostSend = { claimed ->
                    val next = claimed.copyWith(status = concurrentStatus)
                    backing.settle(listOf(TimerChange(claimed, next)))
                })
                val runner = TimerRunner(
                    "shop",
                    store,
                    InMemoryFailureLedger(),
                    TimerFirer { TimerOutcomes.COMMITTED },
                    loop,
                )

                val fired = newTimer("post-settle-fired").also { backing.put(it) }
                val firedRes = runner.fireNow(fired.owner, "k")
                firedRes.status.assert().isEqualTo(TriggerStatus.NOT_FOUND)
                firedRes.timerStatus.assert().isEqualTo(TimerStatus.FIRED)
                firedRes.commands.single().commandId.assert().isEqualTo(fired.requestId)
                firedRes.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)

                concurrentStatus = TimerStatus.CANCELLED
                val cancelled = newTimer("post-settle-cancelled").also { backing.put(it) }
                val cancelledRes = runner.fireNow(cancelled.owner, "k")
                cancelledRes.status.assert().isEqualTo(TriggerStatus.NOT_FOUND)
                cancelledRes.timerStatus.assert().isEqualTo(TimerStatus.CANCELLED)
                cancelledRes.commands.single().commandId.assert().isEqualTo(cancelled.requestId)
                calls.get().assert().isEqualTo(2)
            }
        }

    @Test
    fun `fireNow should answer from a replaced or deleted row without putting the lost claim back (#9780)`(): Unit =
        runBlocking {
            withLoop { loop ->
                val backing = InMemoryTimerStore()
                val replacedCalls = AtomicInteger(0)
                val replacedStore = racingStore(backing, replacedCalls, onPostSend = { claimed ->
                    val next = claimed.copyWith(
                        status = TimerStatus.PENDING,
                        dueAt = baseNow.toEpochMilli() + 120_000,
                    )
                    backing.settle(listOf(TimerChange(claimed, next)))
                })
                val replacedRunner = TimerRunner(
                    "shop",
                    replacedStore,
                    InMemoryFailureLedger(),
                    TimerFirer { TimerOutcomes.COMMITTED },
                    loop,
                )
                val replaced = newTimer("post-settle-replaced").also { backing.put(it) }
                val replacedRes = replacedRunner.fireNow(replaced.owner, "k")
                replacedRes.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
                replacedRes.timerStatus.assert().isEqualTo(TimerStatus.PENDING)
                replacedRes.reason.assert().isNotNull().contains("settled")
                replacedRes.commands.single().commandId.assert().isEqualTo(replaced.requestId)
                replacedCalls.get().assert().isEqualTo(1)

                val deletedCalls = AtomicInteger(0)
                val deletedStore = racingStore(backing, deletedCalls, onPostSend = {}, hideAfterPostSend = true)
                val deletedRunner = TimerRunner(
                    "shop",
                    deletedStore,
                    InMemoryFailureLedger(),
                    TimerFirer { TimerOutcomes.COMMITTED },
                    loop,
                )
                val deleted = newTimer("post-settle-deleted").also { backing.put(it) }
                val deletedRes = deletedRunner.fireNow(deleted.owner, "k")
                deletedRes.status.assert().isEqualTo(TriggerStatus.NOT_FOUND)
                deletedRes.timerId.assert().isNull()
                deletedRes.commands.single().commandId.assert().isEqualTo(deleted.requestId)
                deletedCalls.get().assert().isEqualTo(1)
            }
        }
}
