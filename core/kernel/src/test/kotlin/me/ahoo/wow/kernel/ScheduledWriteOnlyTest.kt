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

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonPropertyOrder
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.id.IdGenerators
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.minutes

/**
 * A schedule stores its command as Wow's JSON writes the command's object, on every path: no write-only value, no
 * property the class does not read. It refuses a command that holds a write-only value that is not null, or a value
 * the two writings cannot pair, which it would lose: a decide function or a processor that schedules one fails with a
 * misuse naming the command's type and each value's path, never a value, and nothing is committed or recorded; a
 * `SetSchedule` carrying one, a schedule's of a schedule's included, is rejected by its target and stores nothing.
 */
class ScheduledWriteOnlyTest {
    /**
     * Places an order that schedules its own unlock, with the [pin] a client gave, or carries [payload], or schedules
     * [payload] itself when it is a schedule.
     */
    data class Place(
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String? = null,
        val payload: Any? = null,
    )

    data class Placed(val at: Long)

    /** Unlocks the order's locker with a write-only PIN. */
    data class Unlock(val note: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String?)

    /** A command whose value is of a shape no type declares. */
    data class Carry(val payload: Any)

    /** A value with a write-only code, held where the command's type says nothing of it. */
    data class Secret(val label: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val code: String)

    /** A command whose write-only PIN its class reads in its constructor and keeps no property of. */
    class Knock(val note: String, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) pin: String?) {
        init {
            require(pin == null || pin.isNotEmpty()) { "A PIN is not empty." }
        }
    }

    /** A command with a write-only code of a number. */
    data class Dial(val note: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val code: Int?)

    /** A command with codes, an item of which may not read. */
    data class Batch(val codes: List<Int>)

    /** A command whose computed text cannot be written. */
    data class Fragile(val note: String) {
        @Suppress("unused")
        val shown: String get() = error("not shown")
    }

    /** A value written as an array, its write-only PIN an item of it. */
    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    @JsonPropertyOrder("note", "pin")
    data class Tap(val note: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String?)

    /** A value written as an array with a computed item, as many items as its writing with the write-only PIN. */
    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    @JsonPropertyOrder("note", "pin", "length")
    data class LongTap(
        val note: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String?,
    ) {
        @Suppress("unused")
        val length: Int get() = note.length
    }

    class Order(val id: String)

    private val model = aggregate<Order>("test", "order") {
        initial { Order(it.id) }
        decide<Place>(Creation.REQUIRED) { _, body ->
            when (val payload = body.payload) {
                is SetSchedule -> schedule("outer", ScheduleRule.after(30.minutes), payload)
                null -> schedule("unlock", ScheduleRule.after(30.minutes), Unlock("door", body.pin))
                else -> schedule("carry", ScheduleRule.after(30.minutes), Carry(payload))
            }
            Decision.events(Placed(0))
        }
        decide<Unlock> { _, _ -> Decision.NoOp }
        decide<Carry> { _, _ -> Decision.NoOp }
        decide<Knock> { _, _ -> Decision.NoOp }
        decide<Dial> { _, _ -> Decision.NoOp }
        decide<Fragile> { _, _ -> Decision.NoOp }
        decide<Batch> { _, _ -> Decision.NoOp }
        evolve<Placed> { }
    }
    private val log = InMemoryEventLog(partitions = 1)
    private val kernel = Kernel(log)
    private val ref = model.type.ref("t", "o-1")

    private suspend fun place(body: Place) = kernel.execute(model, Command("c-1", "r-1", ref, body))

    @Test
    fun `a decide function that schedules a write-only value fails, naming the type and the path, committing nothing`() =
        runTest {
            val failure = runCatching { place(Place(pin = "1234")) }.exceptionOrNull()

            failure.assert().isInstanceOf(Misuse.Argument::class.java)
            failure!!.message.assert().contains("test.order.Unlock", "pin").doesNotContain("1234")
            log.read(ref).toList().assert().isEmpty()
        }

    @Test
    fun `a write-only value held where the type says nothing of it is refused too`() = runTest {
        val failure = runCatching { place(Place(payload = Secret("vault", "4711"))) }.exceptionOrNull()

        failure.assert().isInstanceOf(Misuse.Argument::class.java)
        failure!!.message.assert().contains("test.order.Carry", "payload.code").doesNotContain("4711")
        log.read(ref).toList().assert().isEmpty()
    }

    @Test
    fun `a write-only value that is null is scheduled, stored as the constant null`() = runTest {
        val events = (place(Place()) as CommandOutcome.Committed).stream.events

        events.single { it.name == Schedules.SCHEDULE_SET }.body.assert()
            .contains(""""command":{"note":"door","pin":null}""")
    }

    @Test
    fun `a value written as an array, a write-only item in it, is refused, whether or not its items pair by count`() =
        runTest {
            for (payload in listOf(Tap("door", "1234"), LongTap("door", "1234"))) {
                val failure = runCatching { place(Place(payload = payload)) }.exceptionOrNull()

                failure.assert().describedAs("$payload").isInstanceOf(Misuse.Argument::class.java)
                failure!!.message.assert().contains("test.order.Carry", "payload").doesNotContain("1234")
            }
            log.read(ref).toList().assert().isEmpty()
        }

    @Test
    fun `a decide function's schedule of a schedule runs the inner command through the same check`() = runTest {
        val inner = JsonNodeFactory.instance.objectNode().put("note", "door").put("pin", "1234")
        val failure = runCatching {
            place(Place(payload = SetSchedule("inner", ScheduleRule.after(30.minutes), "test.order.Unlock", inner)))
        }.exceptionOrNull()

        failure.assert().isInstanceOf(Misuse.Argument::class.java)
        failure!!.message.assert().contains("test.order.Unlock", "pin").doesNotContain("1234")
        log.read(ref).toList().assert().isEmpty()
    }

    @Test
    fun `a SetSchedule whose command holds a write-only value is rejected, storing no schedule`() = runTest {
        place(Place())
        val before = log.read(ref).toList()
        val command = JsonNodeFactory.instance.objectNode().put("note", "door").put("pin", "1234")

        val rejected = setSchedule(command) as CommandOutcome.Rejected

        rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        rejected.rejection.message.assert().contains("test.order.Unlock", "pin").doesNotContain("1234")
        // No ScheduleSet, so no timer: a timer is set from the event alone.
        log.read(ref).toList().assert().isEqualTo(before)
    }

    @Test
    fun `a SetSchedule whose command does not read as its class is rejected when it is set, storing no schedule`() =
        runTest {
            place(Place())
            val before = log.read(ref).toList()

            // No note, which Unlock requires: it would be stored, and fail only when it fired.
            val rejected = setSchedule(JsonNodeFactory.instance.objectNode().put("pin", null as String?))
                as CommandOutcome.Rejected

            rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            rejected.rejection.message.assert().contains("test.order.Unlock")
            log.read(ref).toList().assert().isEqualTo(before)
        }

    @Test
    fun `a SetSchedule's stored command is its class's object as Wow's JSON writes it, nothing else of the request`() =
        runTest {
            place(Place())
            // A property Knock lacks, and the write-only PIN it reads in its constructor and keeps no property of.
            val command = JsonNodeFactory.instance.objectNode().put("note", "door").put("pin", "1234").put("extra", 1)

            val committed = setSchedule(command, "test.order.Knock") as CommandOutcome.Committed

            committed.stream.events.single { it.name == Schedules.SCHEDULE_SET }.body.assert()
                .endsWith(""""commandType":"test.order.Knock","command":{"note":"door"}}""")
        }

    @Test
    fun `a SetSchedule whose command is a schedule holding a write-only value is rejected, storing no schedule`() =
        runTest {
            place(Place())
            val before = log.read(ref).toList()

            val rejected = setSchedule(
                scheduleOf("test.order.Unlock"),
                Schedules.SET_SCHEDULE
            ) as CommandOutcome.Rejected

            rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            rejected.rejection.message.assert().contains("test.order.Unlock", "pin").doesNotContain("1234")
            log.read(ref).toList().assert().isEqualTo(before)
        }

    @Test
    fun `a SetSchedule whose command is a schedule of a command type the aggregate does not decide is rejected`() =
        runTest {
            place(Place())
            val before = log.read(ref).toList()

            val rejected = setSchedule(scheduleOf("test.order.Lost"), Schedules.SET_SCHEDULE) as CommandOutcome.Rejected

            rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            rejected.rejection.message.assert().contains("test.order.Lost")
            log.read(ref).toList().assert().isEqualTo(before)
        }

    @Test
    fun `a SetSchedule whose command does not read names its type and Jackson's path, not the value`() = runTest {
        place(Place())

        val command = JsonNodeFactory.instance.objectNode().put("note", "door").put("code", "98x76")
        val rejected = setSchedule(command, "test.order.Dial") as CommandOutcome.Rejected

        rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        rejected.rejection.message.assert().contains("test.order.Dial", "code").doesNotContain("98x76")
    }

    @Test
    fun `a SetSchedule whose command cannot be written is rejected, never a failure`() = runTest {
        place(Place())
        val before = log.read(ref).toList()

        val outcome = setSchedule(JsonNodeFactory.instance.objectNode().put("note", "door"), "test.order.Fragile")

        outcome.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        (outcome as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        outcome.rejection.message.assert().contains("test.order.Fragile")
        log.read(ref).toList().assert().isEqualTo(before)
    }

    @Test
    fun `a SetSchedule whose command is a schedule stores its inner command as the object its class reads`() = runTest {
        place(Place())
        val inner = JsonNodeFactory.instance.objectNode()
            .put("note", "door").put("pin", null as String?).put("extra", 1)

        val committed = setSchedule(scheduleOf("test.order.Unlock", inner), Schedules.SET_SCHEDULE)
            as CommandOutcome.Committed

        committed.stream.events.single { it.name == Schedules.SCHEDULE_SET }.body.assert()
            .contains(""""commandType":"test.order.Unlock","command":{"note":"door","pin":null}}""")
    }

    @Test
    fun `a malformed command's text names an item's path, or none where Jackson reports none, never a value`() =
        runTest {
            place(Place())
            val codes = JsonNodeFactory.instance.objectNode().apply { putArray("codes").add(1).add("x7y") }
            // Knock's constructor refuses an empty PIN: Jackson reports no path in it.
            val knock = JsonNodeFactory.instance.objectNode().put("note", "door").put("pin", "")

            val item = setSchedule(codes, "test.order.Batch") as CommandOutcome.Rejected
            val refused = setSchedule(knock, "test.order.Knock") as CommandOutcome.Rejected

            item.rejection.message.assert()
                .isEqualTo("The command of the schedule unlock is not a test.order.Batch: at codes[1].")
            refused.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            refused.rejection.message.assert().isEqualTo(
                "The command of the schedule unlock is not a test.order.Knock."
            )
        }

    /** A SetSchedule, as a tree, of [command], an Unlock holding a PIN unless given, of the command type [type]. */
    private fun scheduleOf(
        type: String,
        command: ObjectNode = JsonNodeFactory.instance.objectNode().put("note", "door").put("pin", "1234"),
    ): ObjectNode = JsonNodeFactory.instance.objectNode().apply {
        put("key", "inner")
        putObject("rule").put("type", "after").put("millis", 1_800_000)
        put("commandType", type)
        set("command", command)
    }

    private suspend fun setSchedule(command: ObjectNode, type: String = "test.order.Unlock") = kernel.execute(
        model,
        Command("c-2", "r-2", ref, SetSchedule("unlock", ScheduleRule.after(30.minutes), type, command)),
    )

    @Test
    fun `a processor that schedules a write-only value fails its handling, recording no command`() {
        val execution = ExecutionId("test", "LockSaga.onPlaced", ref, 1)
        val event = StateEvent(ref, 1, "c-1", "r-1", "test.order.Place", 0L, listOf(Placed(0)), Order("o-1"))
        val names = CommandTypes { _, command -> if (command == Unlock::class.java) "test.order.Unlock" else null }
        val context = ExecutionSagaContext(execution, event, IdGenerators.DEFAULT, names, EventCodec())
        val request = CommandRequest.to(ref, Unlock("door", "1234"))

        assertThrownBy<Misuse.Argument> { context.schedule("unlock", ScheduleRule.after(30.minutes), request) }
            .hasMessageContaining("pin").hasMessageNotContaining("1234")
        context.commandsOf(emptyList()).assert().isEmpty()
        // One whose write-only value is null is recorded as the system command.
        context.schedule("unlock", ScheduleRule.after(30.minutes), CommandRequest.to(ref, Unlock("door", null)))
        context.commandsOf(emptyList()).single().body.assert().isInstanceOf(SetSchedule::class.java)
    }

    /** Names an Unlock and a SetSchedule on any aggregate type, and knows Unlock's class there. */
    private val anywhere = object : CommandTypes {
        override fun nameOf(target: AggregateType, command: Class<*>): String? = when (command) {
            Unlock::class.java -> "$target.Unlock"
            SetSchedule::class.java -> Schedules.SET_SCHEDULE
            else -> null
        }

        override fun classOf(target: AggregateType, name: String): Class<*>? =
            Unlock::class.java.takeIf { name == "$target.Unlock" }
    }

    @Test
    fun `a decide function's schedule of a schedule for another aggregate type reads it by that type's class`() =
        runTest {
            val outer = lockScheduler()
            val naming = Kernel(log, commandTypes = anywhere)

            val failure = runCatching { naming.execute(outer, Command("c-1", "r-1", ref, Place(pin = "1234"))) }
                .exceptionOrNull()
            val committed = naming.execute(outer, Command("c-2", "r-2", model.type.ref("t", "o-2"), Place()))

            failure.assert().isInstanceOf(Misuse.Argument::class.java)
            failure!!.message.assert().contains("test.lock.Unlock", "pin").doesNotContain("1234")
            (committed as CommandOutcome.Committed).stream.events.single { it.name == Schedules.SCHEDULE_SET }.body
                .assert().contains(""""command":{"note":"door","pin":null}""")
        }

    @Test
    fun `a decide function's schedule of a schedule whose command type no model decides is refused`() = runTest {
        // A lock's type named, its classes unknown (no classOf), as a node knows a peer's; and the order's own type.
        val names = CommandTypes { _, command -> Schedules.SET_SCHEDULE.takeIf { command == SetSchedule::class.java } }
        val unknownClass = runCatching {
            Kernel(log, commandTypes = names).execute(lockScheduler(), Command("c-1", "r-1", ref, Place()))
        }.exceptionOrNull()
        val lost = SetSchedule("inner", ScheduleRule.after(30.minutes), "test.order.Lost", unlockWith(null))
        val unknownType = runCatching { place(Place(payload = lost)) }.exceptionOrNull()

        unknownClass.assert().isInstanceOf(Misuse.Argument::class.java)
        unknownClass!!.message.assert()
            .isEqualTo(
                "test.lock has no command type test.lock.Unlock that this node can read, which the schedule inner would " +
                    "send.",
            )
        unknownType.assert().isInstanceOf(Misuse.Argument::class.java)
        unknownType!!.message.assert()
            .isEqualTo(
                "test.order has no command type test.order.Lost that this node can read, which the schedule inner would " +
                    "send.",
            )
        log.read(ref).toList().assert().isEmpty()
    }

    /** An order that schedules, for a lock, a schedule of the lock's Unlock with the PIN its Place gives. */
    private fun lockScheduler(): AggregateModel<Order> = aggregate("test", "order") {
        initial { Order(it.id) }
        decide<Place>(Creation.REQUIRED) { _, body ->
            val inner = SetSchedule("inner", ScheduleRule.after(30.minutes), "test.lock.Unlock", unlockWith(body.pin))
            schedule("outer", ScheduleRule.after(30.minutes), inner, AggregateType("test", "lock").ref("t", "l-1"))
            Decision.events(Placed(0))
        }
        evolve<Placed> { }
    }

    private fun unlockWith(pin: String?): ObjectNode =
        JsonNodeFactory.instance.objectNode().put("note", "door").put("pin", pin)
}
