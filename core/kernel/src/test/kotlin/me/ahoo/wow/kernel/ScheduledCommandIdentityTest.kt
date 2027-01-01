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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendIds
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.Timers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.hours

/**
 * The request ids a schedule's commands are sent with: a firing's names the schedule and the time it is due, never the
 * slot it was counted as, which a rebuild counts differently; and a saga's schedule requests name the stored position of
 * the event their handler was called for, which no retired event shifts.
 */
class ScheduledCommandIdentityTest {
    class FireCommand
    data class BoxState(val id: String)
    data class FirstEvent(val note: String)
    data class SecondEvent(val note: String)

    private val boxType = AggregateType("shop", "box")
    private val tenant = "t1"
    private val ref = boxType.ref(tenant, "b-1")
    private val execution = ExecutionId("shop", "BoxSaga.on", ref, 3)

    /** The timer a minute's schedule of the commit at [CREATED] makes. */
    private fun everyMinute(): Timer {
        val set = ScheduleSet.of(
            key = "tick",
            rule = ScheduleRule.cron("0 * * * * *", misfire = Misfire.COALESCE),
            target = ref,
            commandType = "shop.box.FireCommand",
            command = WowJson.mapper.createObjectNode(),
        )
        val stream = EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "cmd-1",
            requestId = "req-1",
            commandType = "shop.box.Start",
            commitTime = CREATED,
            events = listOf(EventRecord("shop.box.Started", 1, "{}")),
            scope = Scope.NONE,
            appendId = "append-1",
        )
        return ScheduleSlots.timerOf(stream, set, partitions = 1)
    }

    @Test
    fun `a timer stepped before a long outage and one rebuilt after it count other slots, and send one request`() {
        val first = everyMinute()
        // The live timer fired for a while before the outage; the rebuilt one starts from the commit that set it.
        val stepped = generateSequence(first) { ScheduleSlots.afterFired(it, it.slotDueAt) }.elementAt(STEPPED)
        val afterOutage = first.slotDueAt + MISSED * MINUTE

        val live = ScheduleSlots.caughtUp(stepped, afterOutage)
        val rebuilt = ScheduleSlots.caughtUp(first, afterOutage)

        live.slotDueAt.assert().isEqualTo(afterOutage)
        rebuilt.slotDueAt.assert().isEqualTo(afterOutage)
        // The control: past the slots counted one by one the two disagree, which the request id once named.
        rebuilt.slot.assert().isNotEqualTo(live.slot)
        rebuilt.requestId.assert().isEqualTo(live.requestId)
        // Each time due is a request of its own.
        ScheduleSlots.afterFired(live, live.slotDueAt)!!.requestId.assert().isNotEqualTo(live.requestId)
    }

    @Test
    fun `rebuilt recurring timer after more than 100000 missed occurrences keeps the same firing request id`() {
        val rule = ScheduleRule.cron("0 * * * * *", misfire = Misfire.COALESCE)
        val createdAt = 1_760_950_800_000L
        val afterOutage = createdAt + 120_000L * 60_000L
        val event = ScheduleSet.of(
            key = "tick",
            rule = rule,
            target = ref,
            commandType = "shop.box.FireCommand",
            command = WowJson.mapper.createObjectNode(),
        )
        val stream = EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "cmd-1",
            requestId = "req-1",
            commandType = "shop.box.Start",
            commitTime = createdAt,
            events = listOf(EventRecord("shop.box.Started", 1, "{}")),
            scope = Scope.NONE,
            appendId = AppendIds.next(),
        )
        val liveBase = Timers.of(stream, event, partitions = 1)
        val liveAfter = liveBase.copyWith(slot = 120_001L, slotDueAt = afterOutage, dueAt = afterOutage)
        val rebuilt = liveBase.copyWith(slot = 100_001L, slotDueAt = afterOutage, dueAt = afterOutage)

        rebuilt.slotDueAt.assert().isEqualTo(liveAfter.slotDueAt)
        rebuilt.requestId.assert().isEqualTo(liveAfter.requestId)
    }

    @Test
    fun `eachEvent schedule and cancel request ids use stored event index so retiring event 0 does not shift event 1`() =
        runTest {
            val fullModel = aggregate<BoxState>("shop", "box") {
                initial { BoxState(it.id) }
                evolve<FirstEvent> { }
                evolve<SecondEvent> { }
            }
            val retiredModel = aggregate<BoxState>("shop", "box") {
                initial { BoxState(it.id) }
                evolve<SecondEvent> { }
                retired("shop.box.FirstEvent")
            }
            val codec = EventCodec()
            val storedRecords = listOf(
                EventRecord("shop.box.FirstEvent", 1, """{"note":"first"}"""),
                EventRecord("shop.box.SecondEvent", 1, """{"note":"second"}"""),
            )
            val fullStream = StateEvent.deferred(
                ref = ref,
                version = 3,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "shop.box.Act",
                commitTime = 0L,
                events = codec.decodeEvents(fullModel, storedRecords),
                positions = codec.positionsOf(fullModel, storedRecords),
            ) { BoxState("b-1") }
            val retiredStream = StateEvent.deferred(
                ref = ref,
                version = 3,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "shop.box.Act",
                commitTime = 0L,
                events = codec.decodeEvents(retiredModel, storedRecords),
                positions = codec.positionsOf(retiredModel, storedRecords),
            ) { BoxState("b-1") }

            suspend fun runSaga(stream: StateEvent<BoxState>): List<String> {
                val context = ExecutionSagaContext(execution, stream, IdGenerators.DEFAULT)
                eachEvent<BoxState, SecondEvent, SagaContext, Unit>(
                    stream,
                    SecondEvent::class.java,
                    context,
                ) { _, ctx ->
                    ctx.schedule("k", ScheduleRule.after(1.hours), CommandRequest.to(ref, FireCommand()))
                    ctx.cancelSchedule("k", ref)
                }
                return context.commandsOf(emptyList()).map { it.requestId }
            }

            val beforeRetirement = runSaga(fullStream)
            beforeRetirement.toSet().assert().describedAs("a set and a cancel are two requests").hasSize(2)
            val afterRetirement = runSaga(retiredStream)

            // Stored index 1 must differ from whole-stream / index-0 schedule id AND remain invariant under retirement.
            val wholeStreamContext = ExecutionSagaContext(execution, fullStream, IdGenerators.DEFAULT)
            wholeStreamContext.schedule("k", ScheduleRule.after(1.hours), CommandRequest.to(ref, FireCommand()))
            val wholeStreamId = wholeStreamContext.commandsOf(emptyList()).single().requestId

            beforeRetirement.first().assert().isNotEqualTo(wholeStreamId)
            afterRetirement.assert().isEqualTo(beforeRetirement)
            beforeRetirement.first().assert()
                .isEqualTo(
                    ExecutionSagaContext.scheduleId(execution, ref, SetSchedule::class.java, "k", eventIndex = 1)
                )
            beforeRetirement.last().assert()
                .isEqualTo(
                    ExecutionSagaContext.scheduleId(execution, ref, CancelSchedule::class.java, "k", eventIndex = 1)
                )
        }

    @Test
    fun `a handler of each event counts the requests of one key within its event alone`() = runTest {
        val stream = StateEvent(
            ref = ref,
            version = 3,
            commandId = "c-1",
            requestId = "r-1",
            commandType = "shop.box.Act",
            commitTime = 0L,
            events = listOf(SecondEvent("a"), SecondEvent("b")),
            state = BoxState("b-1"),
        )
        val context = ExecutionSagaContext(execution, stream, IdGenerators.DEFAULT)
        eachEvent<BoxState, SecondEvent, SagaContext, Unit>(stream, SecondEvent::class.java, context) { _, ctx ->
            repeat(2) { ctx.schedule("k", ScheduleRule.after(1.hours), CommandRequest.to(ref, FireCommand())) }
        }

        context.commandsOf(emptyList()).map { it.requestId }.assert().isEqualTo(
            listOf(0, 1).flatMap { event ->
                listOf(0, 1).map { occurrence ->
                    ExecutionSagaContext
                        .scheduleId(execution, ref, SetSchedule::class.java, "k", occurrence, eventIndex = event)
                }
            },
        )
        assertThrows<IllegalArgumentException> {
            ExecutionSagaContext.scheduleId(execution, ref, SetSchedule::class.java, "k", eventIndex = -1)
        }
    }

    private companion object {
        const val CREATED = 1_760_950_800_000L
        const val MINUTE = 60_000L

        /** More than the slots a catch-up counts one by one ([ScheduleSlots.MAX_COUNTED]), by less than [STEPPED]. */
        const val MISSED = 100_500L
        const val STEPPED = 600
    }
}
