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

package me.ahoo.wow.spi.timer

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory

/**
 * The request id of a timer's firing ([Timers.requestIdOf]): what it names, and what it does not. Its text is stored by
 * every target that decided one, so the two golden ids never change.
 */
class TimerRequestIdTest {
    private val order = AggregateType("shop", "order").ref("t1", "o-1")

    private fun timer(rule: ScheduleRule = ScheduleRule.At(DUE)) = Timer(
        id = Timers.idOf(order, "pay", 1),
        owner = order,
        key = "pay",
        version = 1,
        partition = 0,
        rule = rule,
        dueAt = DUE,
        target = order,
        commandType = "shop.order.CancelOrder",
        body = "{}",
        sourceRequestId = "r-1",
        sourceAppendId = "append-1",
    )

    private val cron = ScheduleRule.Cron("0 * * * * *", "UTC", Misfire.COALESCE)

    @Test
    fun `the request ids of a rule due once and of a recurring one are the golden ones`() {
        timer().requestId.assert().isEqualTo("wow:a399eccc-2057-35c7-8e94-062ee689cafc")
        timer(ScheduleRule.After(5)).requestId.assert().isEqualTo("wow:a399eccc-2057-35c7-8e94-062ee689cafc")
        timer(cron).requestId.assert().isEqualTo("wow:bddf7a9e-2687-366c-9bc8-866b2fca9a04")
    }

    @Test
    fun `what a claim, a retry, a manual fire or a rebuild changes of a timer leaves its firing's request id`() {
        listOf(timer(), timer(cron)).forEach { timer ->
            listOf(
                timer.copyWith(slot = 120_001),
                timer.copyWith(slot = 4, skipped = 3),
                timer.copyWith(status = TimerStatus.FIRING, dueAt = DUE + 9, attempts = 3, outcome = "down"),
                timer.copyWith(expireFrom = DUE, partition = 7, version = 2, id = "another"),
                timer.copyWith(
                    body = """{"reason":"unpaid"}""",
                    headers = mapOf("app" to "web"),
                    scope = Scope("alice")
                ),
                // Told apart by the append beside it, not by the request id: that is how the target sees a conflict.
                timer.copyWith(sourceAppendId = "append-2"),
            ).forEach { it.requestId.assert().describedAs("$it").isEqualTo(timer.requestId) }
        }
        // A rule due once has one firing, whatever time a rebuild reads for it.
        timer().copyWith(slotDueAt = DUE + 1).requestId.assert().isEqualTo(timer().requestId)
    }

    @Test
    fun `another schedule, another command or another time of a recurring rule is another request, all of one length`() {
        val one = timer(cron)
        val others = listOf(
            one.copyWith(owner = order.type.ref("t2", "o-1")),
            one.copyWith(owner = order.type.ref("t1", "o-2")),
            one.copyWith(owner = AggregateType("shop", "cart").ref("t1", "o-1")),
            one.copyWith(key = "remind"),
            one.copyWith(sourceRequestId = "r-2"),
            one.copyWith(target = order.type.ref("t1", "o-2")),
            one.copyWith(target = AggregateType("stock", "item").ref("t1", "o-1")),
            one.copyWith(commandType = "shop.order.RemindOrder"),
            one.copyWith(slotDueAt = DUE + 60_000),
            one.copyWith(rule = ScheduleRule.At(DUE)),
            one.copyWith(key = "k".repeat(4_000)),
        )
        (others + one).map { it.requestId }.toSet().assert().hasSize(others.size + 1)
        (others + one).forEach { it.requestId.assert().startsWith("wow:").hasSize(LENGTH) }
    }

    /** Read by its target, its span and every retry of one claim: derived for the first of them alone. */
    @Test
    fun `a timer's request id is derived once`() {
        val timer = timer(cron)
        timer.requestId.assert().isSameAs(timer.requestId)
    }

    @Test
    fun `a set's timer names the request and the append of the commit that set it`() {
        val stream = EventStreamRecord(
            ref = order,
            version = 2,
            commandId = "c-1",
            requestId = "r-1",
            commandType = "shop.order.Place",
            commitTime = 1_000L,
            events = listOf(EventRecord("wow.schedule.ScheduleSet", 1, "{}")),
            scope = Scope.NONE,
            appendId = "append-9",
            sourceAppendId = "append-of-the-set-command",
        )
        val set = ScheduleSet(
            "pay",
            ScheduleRule.After(5),
            order,
            "shop.order.CancelOrder",
            JsonNodeFactory.instance.objectNode(),
        )
        val timer = Timers.of(stream, set, partitions = 4)
        timer.sourceRequestId.assert().isEqualTo("r-1")
        timer.sourceAppendId.assert().isEqualTo("append-9")
        timer.requestId.assert().isEqualTo(Timers.requestIdOf(timer))
    }

    @Test
    fun `a timer without the request or the append of its commit is refused by the field's name`() {
        listOf("", "  ").forEach { blank ->
            assertThrows<IllegalArgumentException> { timer().copyWith(sourceRequestId = blank) }
                .message.assert().contains("sourceRequestId")
            assertThrows<IllegalArgumentException> { timer().copyWith(sourceAppendId = blank) }
                .message.assert().contains("sourceAppendId")
        }
        Timers.stored("r-1", "source_request_id") { "The timer t" }.assert().isEqualTo("r-1")
        listOf(null, "", " ", 5, listOf("r-1")).forEach { stored ->
            assertThrows<IllegalArgumentException> { Timers.stored(stored, "source_request_id") { "The timer t-1" } }
                .message.assert().describedAs("$stored").contains("source_request_id", "t-1")
        }
    }

    private companion object {
        const val DUE = 1_760_950_860_000L

        /** `wow:` and a UUID. */
        const val LENGTH = 40
    }
}
