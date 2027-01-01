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
import me.ahoo.wow.api.decide.Misuse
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
 * the event their handler was called for, which no retired event shifts. No two keys of a saga give one id: a key whose
 * UTF-8 is another's is refused.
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

    private fun streamOf(vararg events: Any) = StateEvent(
        ref = ref,
        version = 3,
        commandId = "c-1",
        requestId = "r-1",
        commandType = "shop.box.Act",
        commitTime = 0L,
        events = events.toList(),
        state = BoxState("b-1"),
    )

    /** A request to the box whose business key is [requestId]. */
    private fun fire(requestId: String): CommandRequest<FireCommand> =
        CommandRequest.builder(ref, FireCommand()).requestId(requestId).build()

    /** An id is derived from UTF-8, which has `?` for an unpaired surrogate: two keys would send one request. */
    @Test
    fun `in one event's call, a business key with an unpaired surrogate is refused, and every other has its own id`() =
        runTest {
            val stream = streamOf(SecondEvent("a"))
            val context = ExecutionSagaContext(execution, stream, IdGenerators.DEFAULT)
            val taken = listOf("?", "\uD83D\uDE00", "\uD83D\uDE01")
            eachEvent<BoxState, SecondEvent, SagaContext, Unit>(stream, SecondEvent::class.java, context) { _, ctx ->
                taken.forEach { ctx.schedule("k", ScheduleRule.after(1.hours), fire(it)) }
                UNPAIRED.forEach { (case, requestId) ->
                    assertThrows<Misuse.Argument> { ctx.schedule("k", ScheduleRule.after(1.hours), fire(requestId)) }
                        .message.assert().describedAs(case).isEqualTo(UNPAIRED_REQUEST_ID)
                }
            }

            // What was refused is not sent, and no two of the others are one request.
            context.commandsOf(emptyList()).map { it.requestId }.assert()
                .hasSize(taken.size)
                .doesNotHaveDuplicates()
        }

    @Test
    fun `a returned or called command's business key with an unpaired surrogate is refused, and counts for nothing`() =
        runTest {
            val context = ExecutionSagaContext(execution, streamOf(SecondEvent("a")), IdGenerators.DEFAULT)
            UNPAIRED.forEach { (case, requestId) ->
                assertThrows<Misuse.Argument> { context.commandsOf(listOf(fire(requestId))) }
                    .message.assert().describedAs(case).isEqualTo(UNPAIRED_REQUEST_ID)
                assertThrows<Misuse.Argument> { context.call(fire(requestId)) }
                    .message.assert().describedAs(case).isEqualTo(UNPAIRED_REQUEST_ID)
                assertThrows<IllegalArgumentException> {
                    ExecutionSagaContext.derivedId(execution, ref, FireCommand::class.java, requestId)
                }.message.assert().describedAs(case).isEqualTo(UNPAIRED_REQUEST_ID)
            }

            // The only request of its type to the box so far, so it needs no key.
            context.commandsOf(listOf(CommandRequest.to(ref, FireCommand()))).single().requestId.assert()
                .isEqualTo(ExecutionSagaContext.derivedId(execution, ref, FireCommand::class.java))
        }

    @Test
    fun `a saga sets and cancels no schedule whose key has an unpaired surrogate, and such a key has no id`() {
        val context = ExecutionSagaContext(execution, streamOf(SecondEvent("a")), IdGenerators.DEFAULT)
        UNPAIRED.forEach { (case, key) ->
            assertThrows<Misuse.Argument> {
                context.schedule(key, ScheduleRule.after(1.hours), CommandRequest.to(ref, FireCommand()))
            }.message.assert().describedAs(case).startsWith(UNPAIRED_KEY)
            assertThrows<Misuse.Argument> { context.cancelSchedule(key, ref) }
                .message.assert().describedAs(case).isEqualTo(UNPAIRED_KEY)
            listOf(SetSchedule::class.java, CancelSchedule::class.java).forEach { type ->
                assertThrows<IllegalArgumentException> {
                    ExecutionSagaContext.scheduleId(execution, ref, type, key, eventIndex = null)
                }.message.assert().describedAs(case).isEqualTo(UNPAIRED_KEY)
            }
        }
        context.commandsOf(emptyList()).assert().isEmpty()

        val keys = listOf("?", "\uD83D\uDE00", "\uD83D\uDE01")
        keys.forEach { context.cancelSchedule(it, ref) }
        context.commandsOf(emptyList()).map { it.requestId }.assert()
            .isEqualTo(
                keys.map {
                    ExecutionSagaContext.scheduleId(execution, ref, CancelSchedule::class.java, it, eventIndex = null)
                },
            )
            .doesNotHaveDuplicates()
    }

    private companion object {
        /** Texts with no UTF-8 of their own; a refusal says so, and never shows the text. */
        val UNPAIRED = mapOf(
            "a high one alone" to "\uD800",
            "a low one alone" to "\uDC00",
            "the two reversed" to "\uDE00\uD83D",
            "a high one before a letter" to "\uD83Dpay",
            "a low one after a pair" to "\uD83D\uDE00\uDE00",
        )
        const val UNPAIRED_REQUEST_ID =
            "A CommandRequest.requestId holds an unpaired UTF-16 surrogate, which is not valid UTF-8."
        const val UNPAIRED_KEY = "A schedule's key holds an unpaired UTF-16 surrogate, which is not valid UTF-8."

        const val CREATED = 1_760_950_800_000L
        const val MINUTE = 60_000L

        /** More than the slots a catch-up counts one by one ([ScheduleSlots.MAX_COUNTED]), by less than [STEPPED]. */
        const val MISSED = 100_500L
        const val STEPPED = 600
    }
}
