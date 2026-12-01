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
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes

/**
 * A processor specification compares the commands a handler derives, schedules and calls as their target reads them
 * (`CommandBodyJson`): a write-only value counts, and a difference in it is named without it, as every message of
 * Wow's keeps a write-only value out; a computed value, which no body a node writes carries, does not count.
 */
class CommandDiffSpecTest {
    data class OrderPaid(val amount: Int)

    /** A command with a write-only PIN, which travels with it, and a computed label, which does not. */
    data class Unlock(
        val locker: String,
        @param:JsonProperty(
            access = JsonProperty.Access.WRITE_ONLY
        ) val pin: String?
    ) {
        @Suppress("unused")
        val instance: Int get() = System.identityHashCode(this)
    }

    data class Opened(val locker: String)

    class Order(val id: String)

    private val orderModel: AggregateModel<Order> = aggregate("shop", "order") {
        initial { Order(it.id) }
        // The order decides the Unlock its saga schedules for it: a node names a schedule's command by its target.
        decide<Unlock> { _, body -> Decision.events(Opened(body.locker)) }
        evolve<OrderPaid> { }
        evolve<Opened> { }
    }

    private val locker = AggregateType("vault", "locker")

    private val saga = ProcessorBinding.saga(
        "UnlockSaga",
        "onOrder",
        Order::class.java,
        derives = listOf(Unlock::class.java),
        schedules = listOf(Unlock::class.java),
    ) { event: StateEvent<Order>, context ->
        // A schedule refuses a write-only value that is not null: the event log would hold it for good.
        context.schedule("unlock", ScheduleRule.after(30.minutes), CommandRequest.to(event.ref, Unlock("l-1", null)))
        listOf(CommandRequest.to(locker.ref(event.ref.tenantId, "l-1"), Unlock("l-1", "1234")))
    }

    @Test
    fun `a command that differs only in a write-only value differs, and the message does not show it`() =
        sagaSpec(listOf(saga)) {
            givenAggregate(orderModel, "order-1", OrderPaid(1))
            whenEvent(OrderPaid(1)) {
                assertThrownBy<AssertionError> { expectCommands(Unlock("l-1", "9999")) }
                    .hasMessage("The commands differ:\n  [0].pin: a write-only value differs, not shown")
                assertThrownBy<AssertionError> { expectScheduled("unlock", Unlock("l-1", "9999")) }
                    .hasMessage("The schedule unlock differs:\n  command.pin: a write-only value differs, not shown")
            }
        }

    /** An order that schedules its own unlock with a PIN, as a decide function does. */
    private val unlockingModel: AggregateModel<Order> = aggregate("shop", "order") {
        initial { Order(it.id) }
        decide<OrderPaid>(Creation.REQUIRED) { _, _ ->
            schedule("unlock", ScheduleRule.after(30.minutes), Unlock("l-1", null))
            Decision.events(Opened("l-1"))
        }
        decide<Unlock> { _, body -> Decision.events(Opened(body.locker)) }
        evolve<Opened> { }
    }

    @Test
    fun `an aggregate's schedule that differs names its differences, and no write-only value`() =
        aggregateSpec(unlockingModel) {
            whenCommand(OrderPaid(1)) {
                expectScheduled("unlock", Unlock("l-1", null))
                assertThrownBy<AssertionError> { expectScheduled("unlock", Unlock("l-2", "9999")) }
                    .hasMessage(
                        "The schedule unlock differs:\n  command.locker: expected \"l-2\", was \"l-1\"\n" +
                            "  command.pin: a write-only value differs, not shown",
                    )
                assertThrownBy<AssertionError> { expectScheduled("lock", Unlock("l-1", null)) }
                    .hasMessageNotContaining("1234")
            }
        }

    /** An order that schedules its own unlock with the PIN it was asked to unlock with. */
    private val pinningModel: AggregateModel<Order> = aggregate("shop", "order") {
        initial { Order(it.id) }
        decide<Unlock>(Creation.REQUIRED) { _, body ->
            schedule("unlock", ScheduleRule.after(30.minutes), Unlock(body.locker, body.pin))
            Decision.events(Opened(body.locker))
        }
        evolve<Opened> { }
    }

    @Test
    fun `an aggregate that schedules a write-only value that is not null fails its command, the value not shown`() =
        aggregateSpec(pinningModel) {
            whenCommand(Unlock("l-1", "1234")) {
                expectError<Misuse.Argument> {
                    message.assert().contains("shop.order.Unlock", "pin").doesNotContain("1234")
                }
            }
        }

    @Test
    fun `a command that differs only in a computed value is the same command`() = sagaSpec(listOf(saga)) {
        givenAggregate(orderModel, "order-1", OrderPaid(1))
        whenEvent(OrderPaid(1)) {
            expectCommands(Unlock("l-1", "1234"))
            expectCommand(Unlock("l-1", "1234"))
            expectScheduled("unlock", Unlock("l-1", null))
        }
    }
}
