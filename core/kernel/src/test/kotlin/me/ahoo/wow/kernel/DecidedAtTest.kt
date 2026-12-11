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
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.observation.Observer
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

class DecidedAtTest {
    data class Open(val occurredAt: Long? = null)
    data class Stamp(val note: String = "")
    data class Opened(val at: Long)
    data class Stamped(val at: Long, val note: String)
    class Record {
        var lastAt: Long = 0
        var notes: MutableList<String> = mutableListOf()
    }

    private val model = aggregate<Record>("test", "record") {
        initial { Record() }
        occurredAt<Open> { it.occurredAt }
        decide<Open>(Creation.REQUIRED) { _, _ -> Decision.events(Opened(now)) }
        decide<Stamp> { _, body -> Decision.events(Stamped(now, body.note)) }
        evolve<Opened> { lastAt = it.at }
        evolve<Stamped> {
            lastAt = it.at
            notes += it.note
        }
    }

    @Test
    fun `decidedAt should override DecideScope now for that command alone without changing the kernel clock`(): Unit = runBlocking {
        val realClock = AtomicLong(Instant.parse("2026-10-01T00:00:00Z").toEpochMilli())
        val kernel = Kernel(InMemoryEventLog(), clock = realClock::get)
        val ref = AggregateType("test", "record").ref("t1", "r-1")
        val customNow = Instant.parse("2026-10-20T06:00:00Z").toEpochMilli()

        val created = kernel.execute(model, Command("c-1", "req-1", ref, Open(), decidedAt = customNow))
        val committed = created as CommandOutcome.Committed
        committed.stream.commitTime.assert().isEqualTo(customNow)
        (committed.state as Record).lastAt.assert().isEqualTo(customNow)

        // Subsequent normal command still sees the untouched kernel clock.
        val next = kernel.execute(model, Command("c-2", "req-2", ref, Stamp("real")))
        val nextCommitted = next as CommandOutcome.Committed
        nextCommitted.stream.commitTime.assert().isEqualTo(realClock.get())
        (nextCommitted.state as Record).lastAt.assert().isEqualTo(realClock.get())
    }

    @Test
    fun `scheduled command with decidedAt should honor decidedAt in slot due checks`(): Unit = runBlocking {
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
        committed.stream.commitTime.assert().isEqualTo(futureDue)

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
    fun `decidedAt should be preserved when executed through executeBatch and accept occurredAt up to decidedAt`(): Unit = runBlocking {
        val realClock = Instant.parse("2026-10-01T00:00:00Z").toEpochMilli()
        val kernel = Kernel(InMemoryEventLog(), clock = { realClock })
        val ref = AggregateType("test", "record").ref("t1", "r-3")
        val futureNow = Instant.parse("2026-10-20T06:00:00Z").toEpochMilli()
        val declared = Instant.parse("2026-10-19T12:00:00Z").toEpochMilli()

        // Creation with @OccurredAt in the future relative to realClock, but <= decidedAt, succeeds.
        val created = kernel.execute(model, Command("c-1", "req-1", ref, Open(declared), decidedAt = futureNow))
        val createdCommitted = created as CommandOutcome.Committed
        createdCommitted.stream.commitTime.assert().isEqualTo(declared)

        // Batch containing a command with decidedAt does not batch it with real-clock commands.
        val c1 = QueuedCommand(Command("c-2", "req-2", ref, Stamp("real")))
        val c2 = QueuedCommand(Command("c-3", "req-3", ref, Stamp("custom"), decidedAt = futureNow))
        val firstBatch = kernel.executeBatch(model, listOf(c1, c2))
        firstBatch[0].assert().isInstanceOf(BatchOutcome.Done::class.java)
        firstBatch[1].assert().isInstanceOf(BatchOutcome.Again::class.java)

        val secondBatch = kernel.executeBatch(model, listOf(c2))
        val settled = secondBatch.single() as BatchOutcome.Done
        val committed = settled.outcome as CommandOutcome.Committed
        committed.stream.commitTime.assert().isEqualTo(futureNow)
    }

    @Test
    fun `SlotWaits awaitLate and AttemptScopes open should honor command decidedAt directly`(): Unit = runBlocking {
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
            observer = Observer.NONE,
            commandTypes = CommandTypes.NONE,
            codec = EventCodec(),
        )
        val cached = CachedState(Record(), 0)
        val encode = scopes.encoder(model)

        val overrideAttempt = scopes.open(onTime, cached, wait = null, encode = encode)
        overrideAttempt.now.assert().isEqualTo(futureDue)
        overrideAttempt.writtenAt.assert().isEqualTo(futureDue)

        val defaultClockCmd = Command("c-3", "req-3", ref, Stamp("real"))
        val realAttempt = scopes.open(defaultClockCmd, cached, wait = null, encode = encode)
        realAttempt.now.assert().isEqualTo(realClock)
        realAttempt.writtenAt.assert().isEqualTo(realClock)
    }
}
