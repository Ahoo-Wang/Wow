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
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonPropertyOrder
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.minutes

/**
 * A schedule's stored command is read back into its class, as its timer will read it, when the schedule is set: one
 * whose stored form its class does not read is refused then, naming the path, where it would fail only when it fired.
 * A value the two writings do not pair is refused with its own cause, and a command that cannot be written is the
 * sender's mistake on every path, named by its path and never by Jackson's message.
 */
class ScheduledReadBackTest {
    /** Places an order that schedules [command] for itself. */
    data class Place(val command: Any)

    data class Placed(val at: Long)

    /** A command any schedule stores as it is. */
    data class Note(val text: String)

    /** A command whose required constructor parameter no property holds: no writing of it carries the parameter. */
    class Seal(val note: String, code: String) {
        init {
            require(code.isNotEmpty()) { "A code is not empty." }
        }
    }

    interface Means

    /** A means whose type id is its own read-only property. */
    data class Card(val last4: String) : Means {
        @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        val kind: String get() = "card"
    }

    /** A payment whose holder declares its means' type id an existing property of the means. */
    data class Pay(
        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
        @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"))
        val means: Means,
    )

    /** A ticket whose identity a generator gives at each writing. */
    @JsonIdentityInfo(generator = ObjectIdGenerators.UUIDGenerator::class)
    data class Ticket(val seat: String)

    data class Book(val ticket: Ticket)

    /** A value written as an array with a computed item: its writings have as many items, and do not pair. */
    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    @JsonPropertyOrder("note", "length")
    data class Row(val note: String) {
        @Suppress("unused")
        val length: Int get() = note.length
    }

    data class Seat(val row: Row)

    /** A command whose computed text cannot be written. */
    data class Fragile(val note: String) {
        @Suppress("unused")
        val shown: String get() = error("not shown")
    }

    class Order(val id: String)

    private val model = aggregate<Order>("test", "order") {
        initial { Order(it.id) }
        decide<Place>(Creation.REQUIRED) { _, body ->
            schedule("direct", ScheduleRule.after(30.minutes), body.command)
            Decision.events(Placed(0))
        }
        decide<Note> { _, _ -> Decision.NoOp }
        decide<Seal> { _, _ -> Decision.NoOp }
        decide<Pay> { _, _ -> Decision.NoOp }
        decide<Book> { _, _ -> Decision.NoOp }
        decide<Seat> { _, _ -> Decision.NoOp }
        decide<Fragile> { _, _ -> Decision.NoOp }
        evolve<Placed> { }
    }
    private val log = InMemoryEventLog(partitions = 1)
    private val kernel = Kernel(log)
    private val ref = model.type.ref("t", "o-1")

    /** What placing an order that schedules [command] threw; its log holds nothing then. */
    private suspend fun misuseOf(command: Any): Throwable? {
        val failure = runCatching { kernel.execute(model, Command("c-1", "r-1", ref, Place(command))) }
            .exceptionOrNull()
        log.read(ref).toList().assert().describedAs("$command").isEmpty()
        return failure
    }

    /** Sets, on the order, the schedule of [command] of the command type [type], by the request [request]. */
    private suspend fun setSchedule(request: String, type: String, command: ObjectNode): CommandOutcome =
        kernel.execute(
            model,
            Command(request, request, ref, SetSchedule("later", ScheduleRule.after(30.minutes), type, command)),
        )

    @Test
    fun `a decide function's schedule whose stored command does not read back is refused, by the path`() = runTest {
        val seal = misuseOf(Seal("door", "1234"))

        seal.assert().isInstanceOf(Misuse.Argument::class.java)
        seal!!.message.assert().contains("test.order.Seal", "at code").doesNotContain("1234")
    }

    @Test
    fun `a SetSchedule whose stored command does not read back is rejected, storing no schedule`() = runTest {
        val seal = JsonNodeFactory.instance.objectNode().put("note", "door").put("code", "1234")
        kernel.execute(model, Command("c-0", "r-0", ref, Place(Note("placed"))))
        val before = log.read(ref).toList()

        val sealed = setSchedule("r-1", "test.order.Seal", seal) as CommandOutcome.Rejected

        sealed.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        sealed.rejection.message.assert().contains("test.order.Seal", "at code").doesNotContain("1234")
        log.read(ref).toList().assert().isEqualTo(before)
    }

    @Test
    fun `a value whose type id its holder declares on a read-only property is stored with it, and reads back`() =
        runTest {
            val placed = kernel.execute(model, Command("c-1", "r-1", ref, Place(Pay(Card("4242")))))
            val pay = JsonNodeFactory.instance.objectNode()
                .apply { putObject("means").put("last4", "4242").put("kind", "card") }
            val set = setSchedule("r-2", "test.order.Pay", pay)

            for (outcome in listOf(placed, set)) {
                (outcome as CommandOutcome.Committed).stream.events.single { it.name == Schedules.SCHEDULE_SET }.body
                    .assert().contains(""""command":{"means":{"last4":"4242","kind":"card"}}""")
            }
        }

    @Test
    fun `a value the two writings do not pair is refused with its own cause, no write-only value named`() = runTest {
        val book = misuseOf(Book(Ticket("A1")))
        val seat = misuseOf(Seat(Row("A")))

        for ((failure, path) in listOf(book to "ticket", seat to "row")) {
            failure.assert().isInstanceOf(Misuse.Argument::class.java)
            failure!!.message.assert().contains("at $path").doesNotContain("write-only")
        }
    }

    @Test
    fun `a decide function's command that cannot be written is its mistake, named by the path, not Jackson's message`() =
        runTest {
            val failure = misuseOf(Fragile("door"))

            failure.assert().isInstanceOf(Misuse.Argument::class.java)
            failure!!.message.assert().contains("test.order.Fragile", "at shown").doesNotContain("not shown")
        }

    @Test
    fun `a SetSchedule carrying a property the command class does not know commits without it (#10339)`() = runTest {
        kernel.execute(model, Command("c-0", "r-0", ref, Place(Note("placed"))))
        val newer = JsonNodeFactory.instance.objectNode().put("text", "hi").put("extra", "newer-node-value")

        val committed = setSchedule("r-1", "test.order.Note", newer) as CommandOutcome.Committed

        committed.stream.events.single { it.name == Schedules.SCHEDULE_SET }.body.assert()
            .contains(""""command":{"text":"hi"}""")
            .doesNotContain("extra")
            .doesNotContain("newer-node-value")
    }
}
