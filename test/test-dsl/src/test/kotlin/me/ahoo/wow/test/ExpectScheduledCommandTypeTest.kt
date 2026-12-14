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
import java.net.URLClassLoader
import kotlin.time.Duration.Companion.minutes

/**
 * Regression tests for #9352: `Expectations.expectScheduled` and `ProcessorExpectations.expectScheduled` must check
 * the scheduled command's `commandType` before decoding the JSON body, so a different command class with matching or
 * empty fields never falsely passes.
 */
class ExpectScheduledCommandTypeTest {
    data class Submit(val total: Int)
    data class Submitted(val total: Int)
    data class Expire(val reason: String)
    data class Escalate(val reason: String)

    class EmptyOtherCommand {
        override fun equals(other: Any?): Boolean = other is EmptyOtherCommand
        override fun hashCode(): Int = javaClass.hashCode()
    }

    class Ticket(val id: String)

    private val ticketModel: AggregateModel<Ticket> = aggregate("shop", "ticket") {
        initial { Ticket(it.id) }
        decide<Submit>(Creation.REQUIRED) { _, body ->
            schedule("expire", ScheduleRule.after(30.minutes), Expire("unpaid"))
            Decision.events(Submitted(body.total))
        }
        decide<Expire> { _, _ -> Decision.events() }
        decide<Escalate> { _, _ -> Decision.events() }
        evolve<Submitted> { }
    }

    private fun expireSaga(): List<ProcessorBinding<*>> = listOf(
        ProcessorBinding.saga(
            "TicketSaga",
            "onSubmitted",
            Ticket::class.java,
            schedules = listOf(Expire::class.java),
        ) { event: StateEvent<Ticket>, context ->
            context.schedule("expire", ScheduleRule.after(30.minutes), CommandRequest.to(event.ref, Expire("unpaid")))
            emptyList()
        },
    )

    @Test
    fun `AggregateSpec expectScheduled should fail when target does not match`() =
        aggregateSpec(ticketModel) {
            whenCommand(Submit(10)) {
                val other = ticketModel.type.ref("tenant", "other")
                assertThrownBy<AssertionError> {
                    expectScheduled("expire", Expire("unpaid"), ScheduleRule.after(30.minutes), other)
                }.hasMessageContaining("other")
            }
        }

    @Test
    fun `AggregateSpec expectScheduled should fail when another command type with the same field shape was scheduled`() =
        aggregateSpec(ticketModel) {
            whenCommand(Submit(10)) {
                expectScheduled("expire", Expire("unpaid"), ScheduleRule.after(30.minutes))
                assertThrownBy<AssertionError> {
                    expectScheduled("expire", Escalate("unpaid"), ScheduleRule.after(30.minutes))
                }.hasMessageContaining("shop.ticket.Escalate", "shop.ticket.Expire")
            }
        }

    @Test
    fun `AggregateSpec expectScheduled should fail when an unrelated empty command type is expected`() =
        aggregateSpec(ticketModel) {
            whenCommand(Submit(10)) {
                assertThrownBy<AssertionError> {
                    expectScheduled("expire", EmptyOtherCommand(), ScheduleRule.after(30.minutes))
                }.hasMessageContaining("EmptyOtherCommand", "shop.ticket.Expire")
            }
        }

    @Test
    fun `ProcessorSpec expectScheduled should fail when another command type with the same field shape was scheduled`() =
        sagaSpec(expireSaga()) {
            val ticket = givenAggregate(ticketModel, "t-1")
            whenEvent(Submitted(10), on = ticket) {
                expectScheduled("expire", Expire("unpaid"), ScheduleRule.after(30.minutes), ticket.ref)
                assertThrownBy<AssertionError> {
                    expectScheduled("expire", Escalate("unpaid"), ScheduleRule.after(30.minutes), ticket.ref)
                }.hasMessageContaining("shop.ticket.Escalate", "shop.ticket.Expire")
            }
        }

    @Test
    fun `ProcessorSpec expectScheduled should fail when an unrelated empty command type is expected`() =
        sagaSpec(expireSaga()) {
            val ticket = givenAggregate(ticketModel, "t-1")
            whenEvent(Submitted(10), on = ticket) {
                assertThrownBy<AssertionError> {
                    expectScheduled("expire", EmptyOtherCommand(), ScheduleRule.after(30.minutes), ticket.ref)
                }.hasMessageContaining("EmptyOtherCommand", "shop.ticket.Expire")
            }
        }

    @Test
    fun `ProcessorSpec expectScheduled should resolve peer contract command types from the class path`() {
        val peerUrl = checkNotNull(javaClass.classLoader.getResource("commands/peer/"))
        val loader = URLClassLoader(arrayOf(peerUrl), javaClass.classLoader)
        val stock = AggregateType("inventory", "stock")
        val saga = listOf(
            ProcessorBinding.saga(
                "PeerScheduleSaga",
                "onSubmitted",
                Ticket::class.java,
                schedules = listOf(ClassPathCommandTypesTest.Reserve::class.java),
            ) { event: StateEvent<Ticket>, context ->
                val target = stock.ref(event.ref.tenantId, "mug")
                context.schedule(
                    "restock",
                    ScheduleRule.after(30.minutes),
                    CommandRequest.to(target, ClassPathCommandTypesTest.Reserve("order-1")),
                )
                emptyList()
            },
        )
        val previous = Thread.currentThread().contextClassLoader
        Thread.currentThread().contextClassLoader = loader
        try {
            sagaSpec(saga) {
                val ticket = givenAggregate(ticketModel, "t-1")
                val target = stock.ref(ticket.ref.tenantId, "mug")
                whenEvent(Submitted(10), on = ticket) {
                    expectScheduled(
                        "restock",
                        ClassPathCommandTypesTest.Reserve("order-1"),
                        ScheduleRule.after(30.minutes),
                        target,
                    )
                    assertThrownBy<AssertionError> {
                        expectScheduled(
                            "restock",
                            ClassPathCommandTypesTest.Restock("order-1"),
                            ScheduleRule.after(30.minutes),
                            target,
                        )
                    }.hasMessageContaining("inventory.stock.Restock", "inventory.stock.Reserve")
                }
            }
        } finally {
            Thread.currentThread().contextClassLoader = previous
            loader.close()
        }
    }
}
