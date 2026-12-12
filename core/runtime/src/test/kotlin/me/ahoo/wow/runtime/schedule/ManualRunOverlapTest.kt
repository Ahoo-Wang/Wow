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

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.runtime.node.FireTimerRequest
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.CLAIM
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.ITEM
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.JOB
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.JOB_REF
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.SLOT_DUE
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.received
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.rounds
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.slotOne
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.stillOwns
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.tick
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Companion.ticked
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.HoldingStore
import me.ahoo.wow.runtime.schedule.ManualRunOverlapFixture.Probe
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

/**
 * #9014: a manual run-job does not run a job's handlers while a subscription of the job, on any node, is still
 * handling an earlier tick of the same instance, and never takes over a claim of the instance's tick timer that lapsed
 * while its slot may still be being sent. On two nodes sharing one timer store and one clock.
 */
class ManualRunOverlapTest {
    private val fixture = ManualRunOverlapFixture()

    @AfterEach
    fun tearDown(): Unit = runBlocking { fixture.close() }

    private val full = RunJobRequest(SHOP, JOB.name)

    @Test
    fun `a run-job on the other node waits while the owner's subscription is still in the tick before, then runs`(): Unit =
        runBlocking {
            val clock = TestClock(SLOT_DUE + 5_000)
            val probe = Probe(holdRun = 1).also { fixture.opened(it.gate) }
            val (owner, other) = fixture.cluster(listOf(probe.handler), clock)
            // The regular tick: the owner's loop sends slot 1, which settles the timer to slot 2 at its commit.
            owner.slotOne(dueAt = SLOT_DUE)
            probe.held.await()
            eventually { owner.tick().slot == 2L && owner.tick().status == TimerStatus.PENDING }

            val waiting = other.schedules.runJob(full)

            waiting.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            waiting.reason.assert().contains("handler '${probe.handler.name}' has not handled the instance's last tick")
            waiting.commands.assert().isEmpty()
            probe.runs.get().assert().isEqualTo(1)
            // The claim was given back as loaded.
            owner.tick().status.assert().isEqualTo(TimerStatus.PENDING)
            owner.tick().slot.assert().isEqualTo(2L)

            probe.gate.complete(Unit)
            eventually { owner.received() == 1 }
            // Once the subscription has handled slot 1, the same request runs.
            eventually { other.schedules.runJob(full).status == TriggerStatus.EXECUTED }
            probe.runs.get().assert().isEqualTo(2)
            probe.maxInside.assert().isEqualTo(1)
            probe.slots.toList().assert().containsExactly(1L, 2L)
            eventually { owner.received() == 2 }
            owner.tick().slot.assert().isEqualTo(2L)
            owner.stillOwns()
        }

    @Test
    fun `a run with now, or with a filter, waits for the tick before as a full run does`(): Unit = runBlocking {
        val clock = TestClock(SLOT_DUE + 5_000)
        val probe = Probe(holdRun = 1).also { fixture.opened(it.gate) }
        val (owner, other) = fixture.cluster(listOf(probe.handler), clock)
        owner.slotOne(dueAt = SLOT_DUE)
        probe.held.await()
        eventually { owner.tick().slot == 2L && owner.tick().status == TimerStatus.PENDING }

        val requests = listOf(
            full.copy(now = Instant.ofEpochMilli(SLOT_DUE)),
            full.copy(aggregateIds = setOf(ITEM)),
            full.copy(tenantId = "(0)"),
        )
        requests.forEach { request ->
            val waiting = other.schedules.runJob(request)
            waiting.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            waiting.reason.assert().contains("has not handled the instance's last tick")
        }

        probe.runs.get().assert().isEqualTo(1)
        probe.gate.complete(Unit)
        eventually { owner.received() == 1 }
        probe.maxInside.assert().isEqualTo(1)
        owner.stillOwns()
    }

    @Test
    fun `the same run-job on the owner waits behind its node's gate and answers in-progress`(): Unit = runBlocking {
        val clock = TestClock(SLOT_DUE + 5_000)
        val probe = Probe(holdRun = 1).also { fixture.opened(it.gate) }
        val (owner, _) = fixture.cluster(listOf(probe.handler), clock)
        owner.slotOne(dueAt = SLOT_DUE)
        probe.held.await()
        eventually { owner.tick().slot == 2L }

        val manual = owner.schedules.runJob(full)

        manual.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
        manual.reason.assert().contains("is already running")
        probe.runs.get().assert().isEqualTo(1)
        probe.gate.complete(Unit)
        eventually { owner.received() == 1 }
        owner.stillOwns()
    }

    @Test
    fun `a fire-timer's claim that lapsed while it sends is not taken over, and slot 1 runs once under its own id`(): Unit =
        runBlocking {
            val clock = TestClock(SLOT_DUE + 5_000)
            val probe = Probe()
            val store = HoldingStore().also { fixture.opened(it.release) }
            val (owner, other) = fixture.cluster(listOf(probe.handler), clock, store)
            // Due, but not within the loop's lookahead: only the fire-timer sends it. On the owner, so the owner's loop
            // keeps off the timer while it is being sent.
            owner.slotOne(dueAt = SLOT_DUE + 60_000)
            val slotId = owner.tick().requestId
            store.armed = true

            coroutineScope {
                val fired = async { owner.schedules.fireTimer(FireTimerRequest(JOB_REF, ScheduleJobs.TICK_KEY)) }
                store.reached.await()
                clock.advance(CLAIM + 1.seconds)

                val manual = other.schedules.runJob(full)

                manual.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
                manual.reason.assert().contains("the claim of its tick timer lapsed")
                probe.runs.get().assert().isEqualTo(0)
                owner.tick().status.assert().isEqualTo(TimerStatus.FIRING)
                owner.tick().slot.assert().isEqualTo(1L)
                store.release.complete(Unit)
                fired.await().status.assert().isEqualTo(TriggerStatus.EXECUTED)
            }
            eventually { probe.runs.get() == 1 && owner.received() == 1 }
            listOf(owner, other).rounds(5)
            probe.slots.toList().assert().containsExactly(1L)
            owner.received().assert().isEqualTo(1)
            owner.ticked(slotId).assert().isTrue()
            owner.tick().slot.assert().isEqualTo(2L)
            owner.stillOwns()
        }

    @Test
    fun `the loop's claim that lapsed while it sends is not taken over, and slot 1 runs once under its own id`(): Unit =
        runBlocking {
            val clock = TestClock(SLOT_DUE + 5_000)
            val probe = Probe()
            val store = HoldingStore().also { fixture.opened(it.release) }
            val (owner, other) = fixture.cluster(listOf(probe.handler), clock, store)
            store.armed = true
            owner.slotOne(dueAt = SLOT_DUE)
            store.reached.await()
            val slotId = owner.tick().requestId
            clock.advance(CLAIM + 1.seconds)

            val manual = other.schedules.runJob(full)

            manual.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            manual.reason.assert().contains("the claim of its tick timer lapsed")
            probe.runs.get().assert().isEqualTo(0)
            store.release.complete(Unit)
            eventually { probe.runs.get() == 1 && owner.received() == 1 }
            listOf(owner, other).rounds(5)
            probe.slots.toList().assert().containsExactly(1L)
            owner.received().assert().isEqualTo(1)
            owner.ticked(slotId).assert().isTrue()
            owner.stillOwns()
        }

    @Test
    fun `fire-timer of the next slot while the owner's subscription is in the slot before runs it after, never beside it`(): Unit =
        runBlocking {
            val clock = TestClock(SLOT_DUE + 5_000)
            val probe = Probe(holdRun = 1).also { fixture.opened(it.gate) }
            val (owner, other) = fixture.cluster(listOf(probe.handler), clock)
            owner.slotOne(dueAt = SLOT_DUE)
            probe.held.await()
            eventually { owner.tick().slot == 2L && owner.tick().status == TimerStatus.PENDING }

            val fired = other.schedules.fireTimer(FireTimerRequest(JOB_REF, ScheduleJobs.TICK_KEY))

            fired.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            owner.tick().slot.assert().isEqualTo(3L)
            probe.gate.complete(Unit)
            eventually { probe.runs.get() == 2 && owner.received() == 2 }
            probe.maxInside.assert().isEqualTo(1)
            probe.slots.toList().assert().containsExactly(1L, 2L)
            owner.stillOwns()
        }
}
