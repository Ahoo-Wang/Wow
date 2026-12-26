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

package me.ahoo.wow.kernel

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class DecidedAtTest {
    data class Open(val occurredAt: Long? = null, val scheduleFollowUp: Boolean = false)
    data class Stamp(val note: String = "")
    data class Opened(val at: Long)
    data class Stamped(val at: Long, val note: String)
    class Record {
        var lastAt: Long = 0
        var lastCommitTime: Long = 0
        var notes: MutableList<String> = mutableListOf()
    }

    private val model = aggregate<Record>("test", "record") {
        initial { Record() }
        occurredAt<Open> { it.occurredAt }
        decide<Open>(Creation.REQUIRED) { _, body ->
            if (body.scheduleFollowUp) {
                schedule("follow-up", ScheduleRule.after(30.minutes), Stamp("scheduled"))
            }
            Decision.events(Opened(now))
        }
        decide<Stamp> { _, body -> Decision.events(Stamped(now, body.note)) }
        evolve<Opened> { event, commit ->
            lastAt = event.at
            lastCommitTime = commit.commitTime
        }
        evolve<Stamped> { event, commit ->
            lastAt = event.at
            lastCommitTime = commit.commitTime
            notes += event.note
        }
    }

    @Test
    fun `decidedAt should override DecideScope now while keeping physical commitTime and writtenAt on the kernel clock`(): Unit = runBlocking {
        val realClock = AtomicLong(Instant.parse("2026-10-01T00:00:00Z").toEpochMilli())
        val kernel = Kernel(InMemoryEventLog(), clock = realClock::get)
        val ref = AggregateType("test", "record").ref("t1", "r-1")
        val customNow = Instant.parse("2026-10-20T06:00:00Z").toEpochMilli()

        val created = kernel.execute(
            model,
            Command("c-1", "req-1", ref, Open(scheduleFollowUp = true), decidedAt = customNow),
        )
        val committed = created as CommandOutcome.Committed
        committed.stream.commitTime.assert().isEqualTo(realClock.get())
        committed.stream.writtenAt.assert().isEqualTo(realClock.get())
        committed.stream.headers.assert().doesNotContainKey(EventStreamRecord.WRITTEN_AT)
        committed.first!!.eventTime.assert().isEqualTo(realClock.get())
        val createdState = committed.state as Record
        createdState.lastAt.assert().isEqualTo(customNow)
        createdState.lastCommitTime.assert().isEqualTo(realClock.get())

        // Relative schedules count from physical writtenAt (realClock), not the simulated future decidedAt.
        val scheduleSet = EventCodec().decodeEvents(model, committed.stream.events)
            .filterIsInstance<ScheduleSet>()
            .single()
        ScheduleSlots.timerOf(committed.stream, scheduleSet, 4).dueAt
            .assert().isEqualTo(realClock.get() + 30.minutes.inWholeMilliseconds)

        // Subsequent normal command still sees the untouched kernel clock and preserves firstEventTime <= lastEventTime.
        val next = kernel.execute(model, Command("c-2", "req-2", ref, Stamp("real")))
        val nextCommitted = next as CommandOutcome.Committed
        nextCommitted.stream.commitTime.assert().isEqualTo(realClock.get())
        (committed.first!!.eventTime <= nextCommitted.stream.commitTime).assert().isTrue()
        val nextState = nextCommitted.state as Record
        nextState.lastAt.assert().isEqualTo(realClock.get())
        nextState.lastCommitTime.assert().isEqualTo(realClock.get())

        // Replay observes the same commitTime as initial execution.
        val replayed = kernel.stateAt(model, ref, 1)!!.state as Record
        replayed.lastAt.assert().isEqualTo(customNow)
        replayed.lastCommitTime.assert().isEqualTo(realClock.get())
    }

    @Test
    fun `scheduled command with decidedAt should honor decidedAt in slot due checks while committing at the real clock`(): Unit = runBlocking {
        val realClock = Instant.parse("2026-10-01T00:00:00Z").toEpochMilli()
        val kernel = Kernel(InMemoryEventLog(), clock = { realClock })
        val ref = AggregateType("test", "record").ref("t1", "r-2")
        kernel.execute(model, Command("c-1", "req-1", ref, Open()))

        val futureDue = Instant.parse("2026-10-20T06:00:00Z").toEpochMilli()
        val schedule = ScheduleContext("t#k@1", "k", 1L, futureDue)

        // decidedAt == due passes immediately even though realClock is 19 days earlier.
        val onTime = Command("c-2", "req-2", ref, Stamp("due"), headers = schedule.headers(), decidedAt = futureDue)
        val outcome = kernel.execute(model, onTime)
        val committed = outcome as CommandOutcome.Committed
        committed.stream.commitTime.assert().isEqualTo(realClock)
        (committed.state as Record).lastAt.assert().isEqualTo(futureDue)

        // decidedAt < due fails immediately with ScheduleNotDueException instead of waiting.
        val earlySchedule = ScheduleContext("t#k@2", "k", 2L, futureDue)
        val tooEarly =
            Command("c-3", "req-3", ref, Stamp("early"), headers = earlySchedule.headers(), decidedAt = futureDue - 1)
        assertThrownBy(ScheduleNotDueException::class.java) {
            runBlocking { kernel.execute(model, tooEarly) }
        }
        Unit
    }

    @Test
    fun `decidedAt should be preserved through executeBatch while enforcing occurredAt against the real clock`(): Unit = runBlocking {
        val realClock = Instant.parse("2026-10-01T00:00:00Z").toEpochMilli()
        val kernel = Kernel(InMemoryEventLog(), clock = { realClock })
        val ref = AggregateType("test", "record").ref("t1", "r-3")
        val futureNow = Instant.parse("2026-10-20T06:00:00Z").toEpochMilli()
        val futureDeclared = Instant.parse("2026-10-19T12:00:00Z").toEpochMilli()
        val pastDeclared = Instant.parse("2026-09-25T12:00:00Z").toEpochMilli()

        // @OccurredAt later than realClock is refused even when <= future decidedAt so firstEventTime stays <= realClock.
        val rejectedFuture =
            kernel.execute(model, Command("c-0", "req-0", ref, Open(futureDeclared), decidedAt = futureNow))
        (rejectedFuture as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)

        // Creation with @OccurredAt <= realClock succeeds, committing at occurredAt with writtenAt = realClock.
        val created = kernel.execute(model, Command("c-1", "req-1", ref, Open(pastDeclared), decidedAt = futureNow))
        val createdCommitted = created as CommandOutcome.Committed
        createdCommitted.stream.commitTime.assert().isEqualTo(pastDeclared)
        createdCommitted.stream.writtenAt.assert().isEqualTo(realClock)
        createdCommitted.stream.headers[EventStreamRecord.WRITTEN_AT].assert().isEqualTo(realClock.toString())
        (createdCommitted.state as Record).lastAt.assert().isEqualTo(pastDeclared)

        // Batch containing a command with decidedAt does not batch it with real-clock commands.
        val c1 = QueuedCommand(Command("c-2", "req-2", ref, Stamp("real")))
        val c2 = QueuedCommand(Command("c-3", "req-3", ref, Stamp("custom"), decidedAt = futureNow))
        val firstBatch = kernel.executeBatch(model, listOf(c1, c2))
        firstBatch[0].assert().isInstanceOf(BatchOutcome.Done::class.java)
        firstBatch[1].assert().isInstanceOf(BatchOutcome.Again::class.java)

        val secondBatch = kernel.executeBatch(model, listOf(c2))
        val settled = secondBatch.single() as BatchOutcome.Done
        val committed = settled.outcome as CommandOutcome.Committed
        committed.stream.commitTime.assert().isEqualTo(realClock)
        (committed.state as Record).lastAt.assert().isEqualTo(futureNow)
    }

    @Test
    fun `SlotWaits awaitLate and AttemptScopes open should honor command decidedAt while keeping writtenAt on the real clock`(): Unit = runBlocking {
        val realClock = Instant.parse("2026-10-01T00:00:00Z").toEpochMilli()
        val futureDue = Instant.parse("2026-10-20T06:00:00Z").toEpochMilli()
        val ref = AggregateType("test", "record").ref("t1", "r-4")
        val slotWaits = SlotWaits(clock = { realClock }, maxEarlyWait = 5.seconds)

        val dueSchedule = ScheduleContext("t#k@1", "k", 1L, futureDue)
        val onTime = Command("c-1", "req-1", ref, Stamp("due"), headers = dueSchedule.headers(), decidedAt = futureDue)
        slotWaits.awaitLate(onTime).assert().isNull()

        val early =
            Command("c-2", "req-2", ref, Stamp("early"), headers = dueSchedule.headers(), decidedAt = futureDue - 1)
        assertThrownBy(ScheduleNotDueException::class.java) {
            runBlocking { slotWaits.awaitLate(early) }
        }

        val log = InMemoryEventLog()
        val scopes = AttemptScopes(
            ids = IdGenerators.DEFAULT,
            clock = { realClock },
            reservations = null,
            log = log,
            options = KernelOptions(),
            commandTypes = CommandTypes.NONE,
            codec = EventCodec(),
        )
        val cached = CachedState(Record(), 0)
        val encode = scopes.encoder(model)

        val overrideAttempt = scopes.open(onTime, cached, wait = null, encode = encode)
        overrideAttempt.now.assert().isEqualTo(futureDue)
        overrideAttempt.writtenAt.assert().isEqualTo(realClock)
        overrideAttempt.commitTime.assert().isEqualTo(realClock)

        val defaultClockCmd = Command("c-3", "req-3", ref, Stamp("real"))
        val realAttempt = scopes.open(defaultClockCmd, cached, wait = null, encode = encode)
        realAttempt.now.assert().isEqualTo(realClock)
        realAttempt.writtenAt.assert().isEqualTo(realClock)
        realAttempt.commitTime.assert().isEqualTo(realClock)
    }
}
