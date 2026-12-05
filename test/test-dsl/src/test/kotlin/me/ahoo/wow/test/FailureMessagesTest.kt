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

package me.ahoo.wow.test

import com.fasterxml.jackson.annotation.JsonProperty
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.time.Duration.Companion.minutes

/**
 * The rule of the test DSL's failure messages: a failing check names the command it judged, by that command's own
 * id, and names every command, event, schedule and result it lists as Wow's JSON writes it ([StructuralDiff.text]),
 * so a write-only value (here the PIN `1234`, and `5678` in what a check expects) is in no message. A data class's
 * `toString` writes every property, a write-only one included, and is never a message's text. The PINs travel only in
 * commands and results: an event or a schedule never holds a write-only value, so their rows check the form alone.
 */
class FailureMessagesTest {
    data class OrderPaid(val amount: Int)

    /** A command with a write-only PIN, which a client sends and no read answers. */
    data class Unlock(val locker: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String?)

    /** A result with the PIN the locker was opened with, write-only as the command's. */
    data class Receipt(
        val locker: String,
        @param:JsonProperty(
            access = JsonProperty.Access.WRITE_ONLY
        ) val pin: String?
    )

    /** Opens [count] more lockers of a ticket. */
    data class OpenMore(val count: Int)

    /** A ticket's reminder, then its expiry: they change nothing. */
    data class Remind(val ticket: String)
    data class Expire(val ticket: String)

    data class Opened(val locker: String)

    /** A value Wow's JSON cannot write: its getter throws. */
    class Unwritable {
        @Suppress("unused")
        val broken: String get() = error("not readable")
    }

    class Order(val id: String)

    class Ticket(val id: String)

    /** A row: [check] fails, and its message holds each of [holds] and none of [hidesAny]. */
    class Row(
        private val name: String,
        val holds: List<String>,
        val hidesAny: List<String>,
        val check: () -> Unit,
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a failure message names what it judged, without a write-only value`(row: Row) {
        val failure = assertThrownBy<AssertionError> { row.check() }
        row.holds.forEach { failure.hasMessageContaining(it) }
        row.hidesAny.forEach { failure.hasMessageNotContaining(it) }
    }

    @Test
    fun `#7914 advanceTime's failing check names the last command fired by its id, of the several due`() =
        aggregateSpec(ticketModel) {
            whenCommand(Unlock("l-1", "1234")) { expectEventTypes(Opened::class) }
            val reminded = timer("remind")!!.requestId
            val expired = timer("expire")!!.requestId
            assertThrownBy<AssertionError> { advanceTime(30.minutes) { expectEventTypes(Opened::class) } }
                .hasMessageStartingWith("advanceTime(30m) ($expired): ")
                .hasMessageNotContaining(reminded)
            expired.assert().startsWith("wow:")
        }

    companion object {
        private val LOCKER = AggregateType("vault", "locker")
        private val SECRETS = listOf("1234", "5678")

        private val orderModel: AggregateModel<Order> = aggregate("shop", "order") {
            initial { Order(it.id) }
            evolve<OrderPaid> { }
        }

        /** Derives one Unlock with the PIN 1234 for every order paid. */
        private val saga = ProcessorBinding.saga(
            "UnlockSaga",
            "onOrder",
            Order::class.java,
            derives = listOf(Unlock::class.java),
        ) { event: StateEvent<Order>, _ ->
            listOf(CommandRequest.to(LOCKER.ref(event.ref.tenantId, "l-1"), Unlock("l-1", "1234")))
        }

        /**
         * A ticket that opens its locker when unlocked, answering a receipt with the PIN, and schedules its reminder
         * 10 minutes later and its expiry 30 minutes later, which change nothing; [OpenMore] opens more lockers.
         */
        private val ticketModel: AggregateModel<Ticket> = aggregate("shop", "ticket") {
            initial { Ticket(it.id) }
            decide<Unlock>(Creation.REQUIRED) { _, body ->
                putResult("receipt", Receipt(body.locker, body.pin))
                schedule("remind", ScheduleRule.after(10.minutes), Remind(body.locker))
                schedule("expire", ScheduleRule.after(30.minutes), Expire(body.locker))
                Decision.events(Opened(body.locker))
            }
            decide<OpenMore> { _, body ->
                Decision.events(*(1..body.count).map { Opened("l-${it + 1}") }.toTypedArray())
            }
            decide<Remind> { _, _ -> Decision.NoOp }
            decide<Expire> { _, _ -> Decision.NoOp }
            evolve<Opened> { }
        }

        /** [check] of the saga's handling of an order paid. */
        private fun handled(check: ProcessorExpectations.() -> Unit): () -> Unit = {
            sagaSpec(listOf(saga)) {
                givenAggregate(orderModel, "order-1", OrderPaid(1))
                whenEvent(OrderPaid(1), expect = check)
            }
        }

        /** [check] of the ticket's handling of an Unlock with the PIN 1234. */
        private fun unlocked(check: Expectations<Ticket>.() -> Unit): () -> Unit = {
            aggregateSpec(ticketModel) { whenCommand(Unlock("l-1", "1234"), expect = check) }
        }

        /** [check] of the ticket's handling of [OpenMore] of [count], once an Unlock with the PIN 1234 opened it. */
        private fun openedMore(count: Int, check: Expectations<Ticket>.() -> Unit): () -> Unit = {
            aggregateSpec(ticketModel) {
                whenCommand(Unlock("l-1", "1234")) { expectEventTypes(Opened::class) }
                whenCommand(OpenMore(count), expect = check)
            }
        }

        @JvmStatic
        fun rows(): List<Row> = commandRows() + eventRows()

        /** The commands a saga derived or a client took, named in the message (#7658). */
        private fun commandRows(): List<Row> = listOf(
            Row("#7658 expectNoCommand", listOf("Unlock {"), SECRETS, handled { expectNoCommand() }),
            Row("#7658 expectCommandCount", listOf("Unlock {"), SECRETS, handled { expectCommandCount(2) }),
            Row(
                "#7658 expectCommandEnvelope of another type",
                listOf("Unlock {"),
                SECRETS,
                handled { expectCommandEnvelope(Opened::class) },
            ),
            Row(
                "#7658 expectCommands with fewer expected",
                listOf("unexpected Unlock {"),
                SECRETS,
                handled { expectCommands(*emptyArray<Any>()) },
            ),
            Row(
                "#7658 expectCommands with one missing",
                listOf("missing Unlock {"),
                SECRETS,
                handled { expectCommands(Unlock("l-1", "1234"), Unlock("l-2", "5678")) },
            ),
            Row(
                "a missing command Wow's JSON cannot write, named by its class",
                listOf("missing Unwritable (not writable as Wow's JSON"),
                SECRETS,
                handled { expectCommands(Unlock("l-1", "1234"), Unwritable()) },
            ),
            Row("the calls an answering client took, in a check of them", listOf("command=Unlock {"), SECRETS) {
                val client = answeringCommandClient { it.committed(version = 1) }
                runBlocking { client.send(CommandRequest.to(LOCKER.ref("(0)", "l-1"), Unlock("l-1", "1234"))) }
                client.calls.assert().isEmpty()
            },
            Row(
                "a decision's results, in expectResult",
                listOf("but got {\"locker\":\"l-1\"}"),
                SECRETS,
                unlocked { expectResult("receipt", Receipt("l-2", "5678")) },
            ),
        )

        /** The events and schedules a decision committed, named in the message as Wow writes them. */
        private fun eventRows(): List<Row> = listOf(
            Row(
                "an outcome's events, in expectRejected",
                listOf("committed [Opened {\"locker\":\"l-1\"}"),
                SECRETS,
                unlocked { expectRejected("shop.ticket.refused") },
            ),
            Row(
                "the events in expectEventCount",
                listOf("[Opened {\"locker\":\"l-1\"}]"),
                SECRETS,
                unlocked { expectEventCount(2) },
            ),
            Row(
                "the events in expectEvent, of one expected",
                listOf("[Opened {\"locker\":\"l-2\"}, Opened {\"locker\":\"l-3\"}]"),
                SECRETS,
                openedMore(2) { expectEvent<Opened>() },
            ),
            Row(
                "the event in expectEvent, of another type",
                listOf("but got Opened {\"locker\":\"l-2\"}"),
                SECRETS,
                openedMore(1) { expectEvent<OrderPaid>() },
            ),
            Row(
                "the schedules in expectScheduled of another key",
                listOf("Expected a schedule close but got [ScheduleSet {\"key\":\"remind\""),
                SECRETS,
                unlocked { expectScheduled("close", Expire("l-1")) },
            ),
            Row(
                "the schedules in expectScheduleCancelled",
                listOf("cancelled but got [ScheduleSet {\"key\":\"remind\""),
                SECRETS,
                unlocked { expectScheduleCancelled("expire") },
            ),
            // #7914: advanceTime's failing check names the fired command by its id, its timer's `wow:` request id.
            Row("#7914 advanceTime's failing check", listOf("advanceTime(30m) (wow:"), listOf("(command-")) {
                aggregateSpec(ticketModel) {
                    whenCommand(Unlock("l-1", "1234")) { expectEventTypes(Opened::class) }
                    advanceTime(30.minutes) { expectEventTypes(Opened::class) }
                }
            },
        )
    }
}
