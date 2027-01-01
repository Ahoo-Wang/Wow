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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * A fatal error below what a timer's work failed with is the node's, as one thrown bare is (#11233): never a failed
 * attempt, a skipped read or a failed manual fire. A stack overflow below a failure, and a cancellation a fatal error
 * caused, stay what they were.
 */
class NestedFatalTimersTest : TimerRunnerFixtures() {
    private val fatal = OutOfMemoryError("heap")
    private val harmless = listOf(overflown(), cancelledByFatal())

    @AfterEach
    fun forgetFailures() = TogglingZone.failures.clear()

    /** A timer of its own [partition], so a runner of another one never sends it, by [zone]'s monthly rule. */
    private fun monthly(partition: Int, zone: String = TogglingZone.ID): Timer = Timer(
        id = "${order("o-1")}#monthly-$partition@1",
        owner = order("o-1"),
        key = "monthly-$partition",
        version = 1,
        partition = partition,
        rule = ScheduleRule.Cron("0 0 0 1 * *", zone),
        dueAt = clock.millis(),
        target = order("o-1"),
        commandType = "shop.order.CancelOrder",
        body = """{"reason":"monthly"}""",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    /** Sends [timer] over [timers] until its first attempt is written or the node is fatal: whether it is. */
    private suspend fun TestScope.isFatal(timer: Timer, timers: TimerStore = store): Boolean {
        val fatals = NodeFatals("node-1")
        store.put(timer)
        val runner = runner(timers = timers, loop = loop(fatals = fatals))
        runner.startPartition(timer.partition)
        awaitUntil { fatals.isFatal || status(timer.key).attempts > 0 }
        runner.stopPartition(timer.partition)
        fatals.first?.let { it.component.assert().isEqualTo(Component.TIMER) }
        return fatals.isFatal
    }

    /** The test's store, the first settling of which, a claim, throws [failure]. */
    private fun claimingFails(failure: Throwable): TimerStore = object : TimerStore by store {
        private val pending = AtomicReference<Throwable?>(failure)

        override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
            pending.getAndSet(null)?.let { throw it }
            return store.settle(changes)
        }
    }

    /** The test's store, the first reading of which throws [failure]. */
    private fun readingFails(failure: Throwable): TimerStore = object : TimerStore by store {
        private val pending = AtomicReference<Throwable?>(failure)

        override suspend fun due(partitions: Set<Int>, until: Long, perPartition: Int): List<Timer> {
            pending.getAndSet(null)?.let { throw it }
            return store.due(partitions, until, perPartition)
        }
    }

    @Test
    fun `below what a send failed with`(): Unit = runTimerTest {
        carrying(fatal).forEachIndexed { partition, failure ->
            val timer = timer("fatal-$partition", partition = partition)
            answers[timer.key] = failure
            isFatal(timer).assert().describedAs(failure.toString()).isTrue()
            status(timer.key).status.assert().isEqualTo(TimerStatus.FIRING)
            status(timer.key).attempts.assert().isEqualTo(0)
        }
        harmless.forEachIndexed { partition, failure ->
            val timer = timer("harmless-$partition", partition = 2 + partition)
            answers[timer.key] = failure
            isFatal(timer).assert().describedAs(failure.toString()).isFalse()
            status(timer.key).status.assert().isEqualTo(TimerStatus.PENDING)
        }
    }

    @Test
    fun `below what claiming a timer failed with`(): Unit = runTimerTest {
        carrying(fatal).forEachIndexed { partition, failure ->
            val timer = timer("fatal-$partition", partition = partition)
            isFatal(timer, claimingFails(failure)).assert().describedAs(failure.toString()).isTrue()
            status(timer.key).status.assert().isEqualTo(TimerStatus.PENDING)
        }
        harmless.forEachIndexed { partition, failure ->
            val timer = timer("harmless-$partition", partition = 2 + partition)
            isFatal(timer, claimingFails(failure)).assert().describedAs(failure.toString()).isFalse()
            status(timer.key).status.assert().isEqualTo(TimerStatus.FIRED)
        }
    }

    @Test
    fun `below what reading the timers due failed with`(): Unit = runTimerTest {
        carrying(fatal).forEachIndexed { partition, failure ->
            val timer = timer("fatal-$partition", partition = partition)
            isFatal(timer, readingFails(failure)).assert().describedAs(failure.toString()).isTrue()
            status(timer.key).status.assert().isEqualTo(TimerStatus.PENDING)
        }
        val timer = timer("overflown", partition = 2)
        isFatal(timer, readingFails(overflown())).assert().isFalse()
        status(timer.key).status.assert().isEqualTo(TimerStatus.FIRED)
    }

    @Test
    fun `below what reading a timer's rule failed with`(): Unit = runTimerTest {
        carrying(fatal).forEachIndexed { partition, failure ->
            TogglingZone.failures += failure
            isFatal(monthly(partition)).assert().describedAs(failure.toString()).isTrue()
            status("monthly-$partition").attempts.assert().isEqualTo(0)
        }
        harmless.forEachIndexed { index, failure ->
            TogglingZone.failures += failure
            isFatal(monthly(2 + index)).assert().describedAs(failure.toString()).isFalse()
            status("monthly-${2 + index}").attempts.assert().isEqualTo(1)
        }
        fired.assert().isEmpty()
    }

    @Test
    fun `below what stepping a rule after its send failed with`() {
        val reading = TimerRuleReading(loop())
        val timer = monthly(0, zone = "UTC")
        val probe = timer("probe")
        carrying(fatal).forEach { failure ->
            reading.stepAfterSend = { _, _ -> throw failure }
            runCatching { reading.nextOf(timer, clock.millis(), probe) }.exceptionOrNull().assert().isSameAs(fatal)
        }
        harmless.forEach { failure ->
            reading.stepAfterSend = { _, _ -> throw failure }
            reading.nextOf(timer, clock.millis(), probe).assert().isSameAs(probe)
        }
    }

    @Test
    fun `below what a write of the runner failed with`(): Unit = runBlocking {
        val runner = runner()
        suspend fun written(failure: Throwable): Result<String?> =
            runCatching { runner.writes.attempt<String>("write") { throw failure } }
        carrying(fatal).forEach { written(it).exceptionOrNull().assert().isSameAs(fatal) }
        written(overflown()).getOrThrow().assert().isNull()
        val cancelled = cancelledByFatal()
        written(cancelled).exceptionOrNull().assert().isSameAs(cancelled)
    }

    @Test
    fun `below what an operator's fire failed with`(): Unit = runBlocking {
        val runner = runner()
        suspend fun fire(key: String, failure: Throwable) = runCatching {
            answers[key] = failure
            store.put(timer(key))
            runner.fireNow(order("o-1"), key).status
        }
        carrying(fatal).forEachIndexed { index, failure ->
            fire("fatal-$index", failure).exceptionOrNull().assert().isSameAs(fatal)
            status("fatal-$index").status.assert().isEqualTo(TimerStatus.FIRING)
        }
        fire("overflown", overflown()).getOrThrow().assert().isEqualTo(TriggerStatus.FAILED)
        status("overflown").status.assert().isEqualTo(TimerStatus.PENDING)
        val cancelled = cancelledByFatal()
        fire("cancelled", cancelled).exceptionOrNull().assert().isSameAs(cancelled)
        status("cancelled").status.assert().isEqualTo(TimerStatus.PENDING)
    }

    @Test
    fun `below what putting back the timer of a failed fire failed with`(): Unit = runBlocking {
        // The send throws the one, and putting its timer back then the other.
        suspend fun fire(key: String, sending: Exception, failure: Throwable) = runCatching {
            answers[key] = sending
            store.put(timer(key))
            val unsettled = object : TimerStore by store {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> =
                    if (changes.single().loaded.status == TimerStatus.FIRING) throw failure else store.settle(changes)
            }
            runner(timers = unsettled).fireNow(order("o-1"), key).status
        }
        val failed = IllegalStateException("The send failed.")
        val cancelled = CancellationException("The send was cancelled.")
        carrying(fatal).forEachIndexed { index, failure ->
            fire("failed-$index", failed, failure).exceptionOrNull().assert()
                .isInstanceOf(OutOfMemoryError::class.java).hasMessage("heap")
            fire("cancelled-$index", cancelled, failure).exceptionOrNull().assert()
                .isInstanceOf(OutOfMemoryError::class.java).hasMessage("heap")
        }
        fire("failed", failed, overflown()).getOrThrow().assert().isEqualTo(TriggerStatus.FAILED)
        fire("cancelled", cancelled, overflown()).exceptionOrNull().assert().isSameAs(cancelled)
    }

    @Test
    fun `below what reading the rule of an operator's fire failed with`(): Unit = runBlocking {
        val runner = runner()
        suspend fun fire(partition: Int, failure: Throwable) = runCatching {
            TogglingZone.failures += failure
            store.put(monthly(partition))
            runner.fireNow(order("o-1"), "monthly-$partition").status
        }
        carrying(fatal).forEachIndexed { partition, failure ->
            fire(partition, failure).exceptionOrNull().assert().isSameAs(fatal)
        }
        harmless.forEachIndexed { index, failure ->
            fire(2 + index, failure).getOrThrow().assert().isEqualTo(TriggerStatus.FAILED)
        }
        fired.assert().isEmpty()
    }
}
