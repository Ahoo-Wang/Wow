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
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.ScheduleCancelled
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.node.JsonNodeFactory
import kotlin.time.Duration.Companion.minutes

/**
 * Wow's checks of its own API's use that a decide function or an after hook runs into (#7507): each is the code's
 * mistake, a [Misuse], so the command fails and commits nothing, where a plain `require` or `error` would be answered
 * as the caller's refusal (`wow.command.invalid`, `wow.command.refused`; [ThrownRejections]). The generated code calls
 * [decisionOf] and [eventsOf] inside the decision.
 */
class DecisionMisuseTest {
    data class Open(val by: String)
    data class Use(val check: String)
    data class Opened(val by: String)

    class Account(val id: String)

    private val tree = JsonNodeFactory.instance.objectNode()
    private val rule = ScheduleRule.after(1.minutes)

    /** Each check, what runs into it, and its message (the start of it, for a message that quotes a value). */
    private val checks: List<Triple<String, () -> Any?, String>> = listOf(
        Triple("a null in an event list", { decisionOf(listOf(Opened("x"), null)) }, "An event list holds a null."),
        Triple("a null in an event array", { decisionOf(arrayOf(Opened("x"), null)) }, "An event array holds a null."),
        Triple("an after hook's decision", { eventsOf(Decision.NoOp) }, "An after hook returns events, not a decision"),
        Triple("a decision of no events", { Decision.events() }, "A decision to produce events needs at least one"),
        Triple("a delay before the commit", { ScheduleRule.after((-1).minutes) }, "A schedule is not due before"),
        Triple("a cron without an expression", { ScheduleRule.cron(" ") }, "A cron rule needs an expression."),
        Triple("a cron without a time zone", { ScheduleRule.cron("0 0 * * * *", " ") }, "A cron rule needs a time"),
        Triple("a SetSchedule without a key", { SetSchedule.of(" ", rule, "bank.account.Use", tree) }, KEY),
        Triple("a SetSchedule without a command type", { SetSchedule.of("k", rule, " ", tree) }, TYPE),
        Triple("a CancelSchedule without a key", { CancelSchedule.of(" ") }, KEY),
        Triple("a ScheduleSet without a key", { ScheduleSet.of(" ", rule, ref, "bank.account.Use", tree) }, KEY),
        Triple("a ScheduleSet without a command type", { ScheduleSet.of("k", rule, ref, " ", tree) }, TYPE),
        Triple("a ScheduleCancelled without a key", { ScheduleCancelled.of(" ") }, KEY),
    )

    private val model = aggregate<Account>("bank", "account") {
        initial { Account(it.id) }
        decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
        decideSuspending<Use> { _, body ->
            if (!body.check.startsWith(AFTER)) checks.single { it.first == body.check }.second()
            Decision.events(Opened(body.check))
        }
        after(exclude = setOf(Open::class.java)) { _, body ->
            val check = (body as Use).check
            if (check.startsWith(AFTER)) checks.single { it.first == check.removePrefix(AFTER) }.second()
            emptyList()
        }
        evolve<Opened> { }
    }
    private val ref get() = model.type.ref("t", "a-1")

    @TestFactory
    fun `a check of Wow's API a decision runs into fails the command, never the caller's refusal`(): List<DynamicTest> =
        checks.flatMap { (check, _, message) ->
            listOf("" to "a decide function", AFTER to "an after hook").map { (prefix, place) ->
                DynamicTest.dynamicTest("$check, in $place") {
                    runTest {
                        val log = InMemoryEventLog()
                        Kernel(log).execute(model, Command("c-0", "r-0", ref, Open("me")))
                        val failure = runCatching {
                            Kernel(log).execute(model, Command("c-1", "r-1", ref, Use(prefix + check)))
                        }.exceptionOrNull()
                        failure.assert().describedAs("$check, in $place").isInstanceOf(Misuse::class.java)
                        failure!!.message.assert().startsWith(message)
                        log.read(ref).toList().size.assert().isEqualTo(1)
                    }
                }
            }
        }

    private companion object {
        const val AFTER = "after: "
        const val KEY = "A schedule needs a key."
        const val TYPE = "A schedule names the type of its command."
    }
}
