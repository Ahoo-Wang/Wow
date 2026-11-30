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

import com.fasterxml.jackson.annotation.JsonProperty
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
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
 * A schedule refuses a command that holds a write-only value that is not null: the event log would hold it for good,
 * and every Sink would copy it. A decide function or a processor that schedules one fails with a misuse naming the
 * command's type and each value's path, never a value, and nothing is committed or recorded; a write-only value that is
 * null is stored as `null`, which is no secret.
 */
class ScheduledWriteOnlyTest {
    /** Places an order that schedules its own unlock, with the [pin] a client gave, or carries [payload]. */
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

    class Order(val id: String)

    private val model = aggregate<Order>("test", "order") {
        initial { Order(it.id) }
        decide<Place>(Creation.REQUIRED) { _, body ->
            if (body.payload != null) {
                schedule("carry", ScheduleRule.after(30.minutes), Carry(body.payload))
            } else {
                schedule("unlock", ScheduleRule.after(30.minutes), Unlock("door", body.pin))
            }
            Decision.events(Placed(0))
        }
        decide<Unlock> { _, _ -> Decision.NoOp }
        decide<Carry> { _, _ -> Decision.NoOp }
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
    fun `a write-only value that is null is scheduled, stored as null`() = runTest {
        val events = (place(Place()) as CommandOutcome.Committed).stream.events

        events.single { it.name == Schedules.SCHEDULE_SET }.body.assert()
            .contains(""""command":{"note":"door","pin":null}""")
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

    private suspend fun setSchedule(command: ObjectNode) = kernel.execute(
        model,
        Command("c-2", "r-2", ref, SetSchedule("unlock", ScheduleRule.after(30.minutes), "test.order.Unlock", command)),
    )

    @Test
    fun `a processor that schedules a write-only value fails its handling, recording no command`() {
        val execution = ExecutionId("test", "LockSaga.onPlaced", ref, 1)
        val event = StateEvent(ref, 1, "c-1", "r-1", "test.order.Place", 0L, listOf(Placed(0)), Order("o-1"))
        val names = CommandTypes { _, command -> if (command == Unlock::class.java) "test.order.Unlock" else null }
        val context = ExecutionSagaContext(execution, event, IdGenerators.DEFAULT, names)
        val request = CommandRequest.to(ref, Unlock("door", "1234"))

        assertThrownBy<Misuse.Argument> { context.schedule("unlock", ScheduleRule.after(30.minutes), request) }
            .hasMessageContaining("pin").hasMessageNotContaining("1234")
        context.commandsOf(emptyList()).assert().isEmpty()
        // One whose write-only value is null is recorded as the system command.
        context.schedule("unlock", ScheduleRule.after(30.minutes), CommandRequest.to(ref, Unlock("door", null)))
        context.commandsOf(emptyList()).single().body.assert().isInstanceOf(SetSchedule::class.java)
    }
}
