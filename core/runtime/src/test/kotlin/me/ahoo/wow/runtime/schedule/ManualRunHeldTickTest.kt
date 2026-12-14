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
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.runtime.node.FireTimerRequest
import me.ahoo.wow.runtime.node.JobTriggerResult
import me.ahoo.wow.runtime.node.PriorTicks
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.ITEM
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.JOB
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.JOB_REF
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.PARTITIONS
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.SLOT_DUE
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.jobSubscriptions
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.parked
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.received
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.slotOne
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.stillOwns
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.tick
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.ticked
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.timers
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.HoldingStore
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Inside
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Probe
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.ReceiveStock
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockType
import me.ahoo.wow.runtime.subscription.StreamHandling
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * #9014: what holds a manual run-job behind the tick before it, besides a handler still in it: a handler retrying it,
 * the instance parked under a handler, a checkpoint not saved yet; and what does not: no tick sent yet.
 */
class ManualRunHeldTickTest {
    private val fixture = ManualRunOverlapFixture()

    @AfterEach
    fun tearDown(): Unit = runBlocking { fixture.close() }

    private val full = RunJobRequest(SHOP, JOB.name)

    /** Of [nodes], the one owning the stock the handlers' commands go to: no forward of it can time out at start. */
    private fun local(vararg nodes: ServiceNode): ServiceNode {
        val stock = stockType.ref(Caller.DEFAULT_TENANT, ITEM)
        return nodes.first { Partitioner.partitionOf(stock, PARTITIONS) in it.context(SHOP).ownership.owned }
    }

    /** The first answer to [request] whose reason says [reason], asking again while an answer does not. */
    private suspend fun ServiceNode.waitedOut(reason: String, request: RunJobRequest = full): JobTriggerResult {
        var answer = schedules.runJob(request)
        eventually {
            if (!answer.reason.orEmpty().contains(reason)) {
                answer = schedules.runJob(request)
            }
            answer.reason.orEmpty().contains(reason)
        }
        return answer
    }

    @Test
    fun `a handler retrying the tick before holds a run on either node`(): Unit = runBlocking {
        val clock = TestClock(SLOT_DUE + 5_000)
        val probe = Probe(failFirst = 1, retry = HandlerRetry(maxAttempts = 3, initialBackoff = 10.minutes))
        val (owner, other) = fixture.cluster(listOf(probe.handler), clock)
        owner.slotOne(dueAt = SLOT_DUE)
        eventually { probe.runs.get() == 1 && owner.tick().slot == 2L }

        // Between two attempts the owner's gate is free: the check holds the run there as well.
        listOf(other, owner).forEach { node ->
            val waiting = node.schedules.runJob(full)
            waiting.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            waiting.reason.assert().contains("handler '${probe.handler.name}' has not handled the instance's last tick")
        }

        probe.runs.get().assert().isEqualTo(1)
        owner.parked(probe.handler).assert().isFalse()
        owner.stillOwns()
    }

    @Test
    fun `an instance parked under a handler holds a run, naming what to do, until the entry is skipped`(): Unit =
        runBlocking {
            val clock = TestClock(SLOT_DUE + 5_000)
            val probe = Probe(failFirst = 1, retry = HandlerRetry(maxAttempts = 1))
            val (owner, other) = fixture.cluster(listOf(probe.handler), clock)
            owner.slotOne(dueAt = SLOT_DUE)
            eventually { owner.parked(probe.handler) }

            // Told parked once the checkpoint past the parked tick is saved; an answer before that runs nothing either.
            val waiting = other.waitedOut("is parked under handler '${probe.handler.name}'")

            waiting.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            waiting.reason.assert().contains("/wow/ops/parked")
            probe.runs.get().assert().isEqualTo(1)

            owner.jobSubscriptions().skip(probe.handler.name, JOB_REF).assert().isTrue()
            eventually { !owner.parked(probe.handler) }
            eventually { other.schedules.runJob(full).status == TriggerStatus.EXECUTED }
            probe.runs.get().assert().isEqualTo(2)
            eventually { owner.received() == 1 }
            owner.stillOwns()
        }

    @Test
    fun `an instance parked under a handler holds a run until a retry handles the tick`(): Unit = runBlocking {
        val clock = TestClock(SLOT_DUE + 5_000)
        val probe = Probe(failFirst = 1, retry = HandlerRetry(maxAttempts = 1))
        val (owner, other) = fixture.cluster(listOf(probe.handler), clock)
        owner.slotOne(dueAt = SLOT_DUE)
        eventually { owner.parked(probe.handler) }
        other.schedules.runJob(full).status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)

        owner.jobSubscriptions().retry(probe.handler.name, JOB_REF)
        eventually { !owner.parked(probe.handler) && owner.received() == 1 }
        eventually { other.schedules.runJob(full).status == TriggerStatus.EXECUTED }

        probe.runs.get().assert().isEqualTo(3)
        probe.slots.toList().assert().containsExactly(1L, 1L, 2L)
        eventually { owner.received() == 2 }
        owner.stillOwns()
    }

    @Test
    fun `a run of a job of two handlers waits for the second, parked, though the first has handled the tick`(): Unit =
        runBlocking {
            val clock = TestClock(SLOT_DUE + 5_000)
            val inside = Inside()
            val first = Probe("first", shared = inside)
            val second = Probe("second", failFirst = 1, retry = HandlerRetry(maxAttempts = 1), shared = inside)
            val (owner, other) = fixture.cluster(listOf(first.handler, second.handler), clock)
            owner.slotOne(dueAt = SLOT_DUE)
            eventually { first.runs.get() == 1 && owner.parked(second.handler) }
            val request = full.copy(now = Instant.ofEpochMilli(SLOT_DUE))

            // The first is told handled once its checkpoint is saved; an answer before that names it, and runs nothing.
            val waiting = other.waitedOut("is parked under handler '${second.handler.name}'", request)

            waiting.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            waiting.reason.assert().contains("Retry or skip")
            first.runs.get().assert().isEqualTo(1)
            second.runs.get().assert().isEqualTo(1)
            owner.stillOwns()
        }

    @Test
    fun `a node not running the partition waits until the handled tick's checkpoint is saved, the owner not`(): Unit =
        runBlocking {
            val clock = TestClock(SLOT_DUE + 5_000)
            val probe = Probe()
            // No checkpoint save within the row: the other node reads the checkpoint as it was before the tick.
            val (owner, other) = fixture.cluster(listOf(probe.handler), clock, checkpointInterval = 1.hours)
            owner.slotOne(dueAt = SLOT_DUE)
            eventually { probe.runs.get() == 1 && owner.received() == 1 && owner.tick().slot == 2L }

            // The owner reads its worker's watermark, past the tick once its handling completes.
            eventually { owner.schedules.runJob(full).status == TriggerStatus.EXECUTED }
            val stale = other.schedules.runJob(full)

            stale.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            stale.reason.assert().contains("has not handled the instance's last tick")
            probe.runs.get().assert().isEqualTo(2)
            owner.stillOwns()
        }

    @Test
    fun `with no tick sent yet a run of the due slot runs as before, and advances the slot`(): Unit = runBlocking {
        val clock = TestClock(SLOT_DUE + 5_000)
        val probe = Probe()
        val (owner, other) = fixture.cluster(listOf(probe.handler), clock)
        // Due, but not within the loop's lookahead: no tick of it is sent.
        owner.slotOne(dueAt = SLOT_DUE + 60_000)
        // At once: the instance's own stream, written as its job was enabled, holds no tick for a handler to run.
        val result = local(owner, other).schedules.runJob(full)

        result.status.assert().describedAs(result.reason).isEqualTo(TriggerStatus.DISPATCHED)
        result.commands.single().commandType.assert().isEqualTo(ScheduleJobs.TICK_JOB)
        owner.tick().slot.assert().isEqualTo(2L)
        eventually { probe.runs.get() == 1 && owner.received() == 1 }
        probe.slots.toList().assert().containsExactly(1L)
        owner.stillOwns()
    }

    @Test
    fun `a run that waited and finds its claim lost at its release still answers that it waited, nothing run`(): Unit =
        runBlocking {
            val clock = TestClock(SLOT_DUE + 5_000)
            val probe = Probe(holdRun = 1).also { fixture.opened(it.gate) }
            val store = HoldingStore()
            val (owner, other) = fixture.cluster(listOf(probe.handler), clock, store)
            owner.slotOne(dueAt = SLOT_DUE)
            probe.held.await()
            eventually { owner.tick().slot == 2L && owner.tick().status == TimerStatus.PENDING }
            store.takeOverRelease = true

            val waiting = other.schedules.runJob(full)

            // Not "lost the claim of its tick timer while it ran": it ran nothing.
            waiting.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            waiting.reason.assert().contains("has not handled the instance's last tick")
            store.takeOverRelease.assert().isFalse()
            owner.tick().status.assert().isEqualTo(TimerStatus.FIRING)
            probe.runs.get().assert().isEqualTo(1)
        }

    @Test
    fun `a tick committed after the run read the instance's state still holds it`(): Unit = runBlocking {
        val clock = TestClock(SLOT_DUE + 5_000)
        val probe = Probe(holdRun = 1).also { fixture.opened(it.gate) }
        val (owner, other) = fixture.cluster(listOf(probe.handler), clock)
        owner.slotOne(dueAt = SLOT_DUE)
        probe.held.await()

        // As read before slot 1's tick committed: at the instance's first version, never ticked.
        val reason = PriorTicks.waitReason(other.context(SHOP), listOf(probe.handler), JOB, JOB_REF, 1, 0)

        reason.assert().contains("handler '${probe.handler.name}' has not handled the instance's last tick")
        probe.gate.complete(Unit)
        owner.stillOwns()
    }

    @Test
    fun `a fire-timer whose forward got no reply leaves the slot on its way, and a run waits until it moves on`(): Unit =
        runBlocking {
            val clock = TestClock(SLOT_DUE + 5_000)
            val probe = Probe()
            val (owner, other) = fixture.cluster(listOf(probe.handler), clock)
            // Due, but not within the loop's lookahead: only the fire-timer sends it, from the node not owning it.
            owner.slotOne(dueAt = SLOT_DUE + 60_000)
            val slotId = owner.tick().requestId
            fixture.holdNextReply = true

            val fired = other.schedules.fireTimer(FireTimerRequest(JOB_REF, ScheduleJobs.TICK_KEY))

            // The owner committed the tick; its reply never came, so whether it did is unknown to the sender.
            fired.status.assert().isEqualTo(TriggerStatus.FAILED)
            owner.tick().slot.assert().isEqualTo(1L)
            owner.tick().status.assert().isEqualTo(TimerStatus.PENDING)
            owner.tick().outcome.assert().isNotNull()
            eventually { probe.runs.get() == 1 }

            val waiting = other.schedules.runJob(full)

            waiting.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            waiting.reason.assert().contains("ended with its outcome unknown")
            probe.runs.get().assert().isEqualTo(1)
            fixture.replyRelease.complete(Unit)
            // The loop sends the slot again at its time, under its own id: a duplicate, and the timer moves on.
            clock.advance(60.seconds)
            eventually { owner.tick().slot == 2L }
            eventually { other.schedules.runJob(full).status == TriggerStatus.EXECUTED }
            probe.slots.toList().assert().containsExactly(1L, 2L)
            owner.ticked(slotId).assert().isTrue()
            eventually { owner.received() == 2 }
            owner.stillOwns()
        }

    @Test
    fun `a slot whose loop send failed waits for the resend, then for its handling, then runs`(): Unit = runBlocking {
        val clock = TestClock(SLOT_DUE + 5_000)
        val probe = Probe(holdRun = 1).also { fixture.opened(it.gate) }
        val (owner, other) = fixture.cluster(listOf(probe.handler), clock)
        owner.slotOne(dueAt = SLOT_DUE + 60_000)
        // As the loop leaves a send whose append's result is unknown: the same slot, one attempt spent, its reason.
        val loaded = owner.tick()
        val failed = loaded.copyWith(attempts = 1, outcome = "The append's result is unknown.")
        owner.timers().settle(listOf(TimerChange(loaded, failed))).single().assert().isTrue()

        // Bounded: a run that went ahead in-process would wait in the held handler for good.
        val onItsWay = withTimeout(WEDGED) { other.schedules.runJob(full) }

        onItsWay.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
        onItsWay.reason.assert().contains("sends the slot again under its own id")
        probe.runs.get().assert().isEqualTo(0)
        // The loop's resend commits; its handling holds the run as any tick does.
        clock.advance(60.seconds)
        probe.held.await()
        eventually { owner.tick().slot == 2L }
        other.schedules.runJob(full).reason.assert().contains("has not handled the instance's last tick")
        probe.gate.complete(Unit)
        eventually { other.schedules.runJob(full).status == TriggerStatus.EXECUTED }
        probe.slots.toList().assert().containsExactly(1L, 2L)
        probe.maxInside.assert().isEqualTo(1)
        owner.stillOwns()
    }

    @Test
    fun `a parked tick timer holds nothing to claim, and a run runs its slot in-process`(): Unit = runBlocking {
        val clock = TestClock(SLOT_DUE + 5_000)
        val probe = Probe()
        val (owner, other) = fixture.cluster(listOf(probe.handler), clock)
        owner.slotOne(dueAt = SLOT_DUE + 60_000)
        val loaded = owner.tick()
        val parked = loaded.copyWith(status = TimerStatus.PARKED, attempts = 10, outcome = "The sends failed.")
        owner.timers().settle(listOf(TimerChange(loaded, parked))).single().assert().isTrue()

        val result = local(owner, other).schedules.runJob(full)

        // No claim and no tick committed: nothing to wait for. An operator's later retry of the parked timer sends the
        // slot again under the tick's id, which no claim of this run keeps apart from it.
        result.status.assert().describedAs(result.reason).isEqualTo(TriggerStatus.EXECUTED)
        probe.slots.toList().assert().containsExactly(1L)
        owner.tick().status.assert().isEqualTo(TimerStatus.PARKED)
        owner.stillOwns()
    }

    @Test
    fun `a handler whose subscription this node does not know holds the run, as it cannot be told handled`(): Unit =
        runBlocking {
            val clock = TestClock(SLOT_DUE + 5_000)
            val probe = Probe()
            val (owner, _) = fixture.cluster(listOf(probe.handler), clock)
            owner.slotOne(dueAt = SLOT_DUE)
            eventually { probe.runs.get() == 1 }
            val unbound = ProcessorBinding.schedule("Jobs", "unbound", JOB) { tick, _ ->
                listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, ITEM)))
            }

            owner.jobSubscriptions().progressOf.handlingOf(unbound.name, JOB_REF, 1)
                .assert().isEqualTo(StreamHandling.UNKNOWN)
            val reason = PriorTicks.waitReason(owner.context(SHOP), listOf(unbound), JOB, JOB_REF, 0, 1)

            reason.assert().contains("cannot tell whether handler '${unbound.name}' has handled")
        }

    private companion object {
        val WEDGED = 30.seconds
    }
}
