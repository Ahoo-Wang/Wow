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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.schedule.ScheduleCancelled
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import kotlin.time.Duration.Companion.minutes

/**
 * A schedule event a decide function, an after hook or a rejection builds by hand (#7670, #7507): only the kernel
 * commits one, from `DecideScope.schedule` and `cancelSchedule` or its own `SetSchedule` and `CancelSchedule`, which
 * check the rule, the command type and the stored command. A hand-built one fails the command as the model's bug and
 * commits nothing. The kernel's own `SetSchedule` and `CancelSchedule` still commit theirs (`KernelScheduleTest`).
 */
class HandBuiltScheduleEventsTest {
    data class Open(val by: String)
    data class Plan(val how: String)
    data class Opened(val by: String)
    data class Planned(val how: String)

    class Desk(val id: String)

    private lateinit var set: ScheduleSet
    private val cancelled = ScheduleCancelled.of("ping")

    private val model = aggregate<Desk>("test", "desk") {
        initial { Desk(it.id) }
        decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
        decide<Plan> { _, body ->
            when (body.how) {
                "set" -> Decision.events(Planned(body.how), set)
                "cancelled" -> Decision.events(Planned(body.how), cancelled)
                "rejected" -> Decision.reject("busy", "The desk is busy.", events = listOf(set))
                "thrown" -> reject("busy", "The desk is busy.", events = listOf(cancelled))
                else -> Decision.events(Planned(body.how))
            }
        }
        after(exclude = setOf(Open::class.java)) { _, body ->
            if ((body as Plan).how == "after") listOf(set) else emptyList()
        }
        // A hook runs after a system command only when it names it: this one runs after the kernel's own SetSchedule.
        after(include = setOf(SetSchedule::class.java)) { _, _ -> listOf(set) }
        evolve<Opened> { }
        evolve<Planned> { }
    }
    private val ref = model.type.ref("t", "d-1")

    init {
        // A rule no timer can run: the scope and SetSchedule refuse it, a hand-built event carries it.
        set = ScheduleSet.of(
            "ping",
            ScheduleRule.cron("not a cron"),
            ref,
            "test.desk.Plan",
            JsonNodeFactory.instance.objectNode().put("how", "later"),
        )
    }

    private suspend fun opened(): Pair<Kernel, InMemoryEventLog> {
        val log = InMemoryEventLog()
        val kernel = Kernel(log)
        kernel.execute(model, Command("c-0", "r-0", ref, Open("me")))
        return kernel to log
    }

    @Test
    fun `a decision's or an after hook's hand-built schedule event fails the command, naming the scope call`() =
        runTest {
            val (kernel, log) = opened()
            mapOf(
                "set" to "test.desk's decide function of Plan produced ScheduleSet, which only the kernel commits: " +
                    "set the schedule with DecideScope.schedule(…), which checks its rule and its command.",
                "cancelled" to "test.desk's decide function of Plan produced ScheduleCancelled, which only the " +
                    "kernel commits: cancel the schedule with DecideScope.cancelSchedule(…).",
                "after" to "test.desk's after hook of Plan produced ScheduleSet, which only the kernel commits: set " +
                    "the schedule with DecideScope.schedule(…), which checks its rule and its command.",
            ).forEach { (how, message) ->
                val failure = assertThrows<UndeclaredEventException> {
                    kernel.execute(model, Command("c-$how", "r-$how", ref, Plan(how)))
                }
                failure.message.assert().isEqualTo(message)
            }
            log.read(ref).toList().size.assert().isEqualTo(1)
        }

    @Test
    fun `a rejection that carries a hand-built schedule event fails the command, returned or thrown`() = runTest {
        val (kernel, log) = opened()
        assertThrows<UndeclaredEventException> {
            kernel.execute(model, Command("c-1", "r-1", ref, Plan("rejected")))
        }.message.assert().isEqualTo(
            "test.desk's decide function of Plan rejected it with ScheduleSet: a rejection's events are the " +
                "aggregate's own, never a schedule event, which only the kernel commits for a decision of events " +
                "(DecideScope.schedule(…)).",
        )
        assertThrows<UndeclaredEventException> {
            kernel.execute(model, Command("c-2", "r-2", ref, Plan("thrown")))
        }.event.assert().isEqualTo(ScheduleCancelled::class.java)
        log.read(ref).toList().size.assert().isEqualTo(1)
    }

    @Test
    fun `an after hook's hand-built schedule event fails the kernel's own SetSchedule too`() = runTest {
        // The kernel's own decide function of SetSchedule records its ScheduleSet in the scope and returns none; a hook
        // after it is the model's code, held to the same rule.
        val (kernel, log) = opened()
        val body = JsonNodeFactory.instance.objectNode().put("how", "later")
        val schedule = SetSchedule.of("pong", ScheduleRule.after(1.minutes), "test.desk.Plan", body)
        val failure = assertThrows<UndeclaredEventException> {
            kernel.execute(model, Command("c-1", "r-1", ref, schedule))
        }
        failure.message.assert().isEqualTo(
            "test.desk's after hook of SetSchedule produced ScheduleSet, which only the kernel commits: set the " +
                "schedule with DecideScope.schedule(…), which checks its rule and its command.",
        )
        log.read(ref).toList().size.assert().isEqualTo(1)
    }

    @Test
    fun `a decision without a schedule event commits as before`() = runTest {
        val (kernel, log) = opened()
        kernel.execute(model, Command("c-1", "r-1", ref, Plan("plain"))).assert()
            .isInstanceOf(CommandOutcome.Committed::class.java)
        log.read(ref).toList().size.assert().isEqualTo(2)
    }
}
