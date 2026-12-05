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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.time.Duration.Companion.minutes

/**
 * The rule of the test DSL's failure messages: a failing check names the command it judged, by that command's own
 * id, and names every command and event it lists as Wow's JSON writes it ([StructuralDiff.text]), so a write-only
 * value (here the PIN `1234`, and `5678` in what a check expects) is in no message. A data class's `toString` writes
 * every property, a write-only one included, and is never a message's text.
 */
class FailureMessagesTest {
    data class OrderPaid(val amount: Int)

    /** A command with a write-only PIN, which a client sends and no read answers. */
    data class Unlock(val locker: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String?)

    data class Opened(val locker: String)

    class Order(val id: String)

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
         * A ticket that opens its locker when submitted and expires 30 minutes later (an order that paid nothing,
         * which changes nothing); an order paid opens as many other lockers as it paid.
         */
        private val ticketModel: AggregateModel<Order> = aggregate("shop", "ticket") {
            initial { Order(it.id) }
            decide<Unlock>(Creation.REQUIRED) { _, body ->
                schedule("expire", ScheduleRule.after(30.minutes), OrderPaid(0))
                Decision.events(Opened(body.locker))
            }
            decide<OrderPaid> { _, body ->
                val opened = (1..body.amount).map { Opened("l-${it + 1}") }
                if (opened.isEmpty()) Decision.NoOp else Decision.events(*opened.toTypedArray())
            }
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
        private fun decided(check: Expectations<Order>.() -> Unit): () -> Unit = {
            aggregateSpec(ticketModel) { whenCommand(Unlock("l-1", "1234"), expect = check) }
        }

        /** [check] of the ticket's handling of an order paid [amount], once an Unlock with the PIN 1234 opened it. */
        private fun paid(amount: Int, check: Expectations<Order>.() -> Unit): () -> Unit = {
            aggregateSpec(ticketModel) {
                whenCommand(Unlock("l-1", "1234")) { expectEventTypes(Opened::class) }
                whenCommand(OrderPaid(amount), expect = check)
            }
        }

        @JvmStatic
        fun rows(): List<Row> = commandRows() + eventRows()

        /** The commands a saga derived, named in the message (#7658). */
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
        )

        /** The events and schedules a decision committed, named in the message as Wow writes them. */
        private fun eventRows(): List<Row> = listOf(
            Row(
                "an outcome's events, in expectRejected",
                listOf("committed [Opened {\"locker\":\"l-1\"}"),
                SECRETS,
                decided { expectRejected("shop.ticket.refused") },
            ),
            Row(
                "the events in expectEventCount",
                listOf("[Opened {\"locker\":\"l-1\"}"),
                SECRETS,
                decided { expectEventCount(2) },
            ),
            Row(
                "the events in expectEvent, of one expected",
                listOf("[Opened {\"locker\":\"l-2\"}, Opened {\"locker\":\"l-3\"}]"),
                SECRETS,
                paid(2) { expectEvent<Opened>() },
            ),
            Row(
                "the event in expectEvent, of another type",
                listOf("but got Opened {\"locker\":\"l-2\"}"),
                SECRETS,
                paid(1) { expectEvent<OrderPaid>() },
            ),
            Row(
                "the schedules in expectScheduled of another key",
                listOf("Expected a schedule close but got [ScheduleSet {\"key\":\"expire\""),
                SECRETS,
                decided { expectScheduled("close", OrderPaid(0)) },
            ),
            Row(
                "the schedules in expectScheduleCancelled",
                listOf("cancelled but got [ScheduleSet {\"key\":\"expire\""),
                SECRETS,
                decided { expectScheduleCancelled("expire") },
            ),
            // #7914: advanceTime's failing check names the fired command by its id, its timer's `wow:` request id.
            Row("#7914 advanceTime's failing check", listOf("advanceTime(30m) (wow:"), listOf("(command-")) {
                aggregateSpec(ticketModel) {
                    whenCommand(Unlock("l-1", null)) { expectEventTypes(Opened::class) }
                    advanceTime(30.minutes) { expectEventTypes(Opened::class) }
                }
            },
        )
    }
}
