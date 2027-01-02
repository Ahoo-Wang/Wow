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
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.timer.Timers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * The keys a decide function schedules under: each names one timer, whose request id is derived from the key's UTF-8. An
 * unpaired UTF-16 surrogate has none, so a key that holds one fails the command before anything is committed; any other
 * text is a key of its own.
 */
class ScheduleKeyTest {
    /** Sets a schedule under each of [keys], of a command the desk decides unless [undecided]; or cancels when [cancel]. */
    data class Plan(val keys: List<String>, val undecided: Boolean = false, val cancel: Boolean = false)
    data class Planned(val count: Int)
    data class Remind(val text: String)
    class Undecided
    class Desk

    private val model = aggregate<Desk>("test", "desk") {
        initial { Desk() }
        decide<Plan>(Creation.ALLOWED) { _, body ->
            body.keys.forEach { key ->
                if (body.cancel) {
                    cancelSchedule(key)
                } else {
                    schedule(key, ScheduleRule.At(DUE), if (body.undecided) Undecided() else Remind("due"))
                }
            }
            Decision.events(Planned(body.keys.size))
        }
        decide<Remind> { _, _ -> Decision.NoOp }
        evolve<Planned> { }
    }
    private val log = InMemoryEventLog()
    private val kernel = Kernel(log)
    private val ref = model.type.ref("t", "d-1")

    private fun plan(request: String, body: Plan) = Command("c-$request", request, ref, body)

    @Test
    fun `a key holding an unpaired surrogate fails the command before its schedule is encoded or committed`() = runTest {
        val unpaired = mapOf(
            "a high one alone" to "\uD800",
            "a low one alone" to "\uDC00",
            "the two reversed" to "\uDE00\uD83D",
            "a high one before a letter" to "\uD83Dpay",
            "a low one after a pair" to "\uD83D\uDE00\uDE00",
        )
        unpaired.forEach { (case, key) ->
            // A command its target does not decide is refused when it is encoded: the key is, before that.
            listOf(
                Plan(listOf(key)),
                Plan(listOf(key), undecided = true),
                Plan(listOf("pay", key)),
                Plan(listOf(key), cancel = true),
            ).forEach { body ->
                assertThrows<Misuse.Argument> { kernel.execute(model, plan("r-$case", body)) }
                    .message.assert().describedAs(case)
                    .isEqualTo("A schedule's key holds an unpaired UTF-16 surrogate, which is not valid UTF-8.")
            }
        }
        log.read(ref).toList().assert().isEmpty()
    }

    @Test
    fun `a blank key still fails as one that is missing`() = runTest {
        assertThrows<Misuse.Argument> { kernel.execute(model, plan("r-blank", Plan(listOf(" ")))) }
            .message.assert().isEqualTo("A schedule needs a key.")
        val blankCancel = plan("r-blank-cancel", Plan(listOf(" "), cancel = true))
        assertThrows<Misuse.Argument> { kernel.execute(model, blankCancel) }
            .message.assert().isEqualTo("A schedule needs a key.")
        ScheduleSlots.problemOf(" ", ScheduleRule.At(DUE)).assert().isEqualTo("A schedule needs a key.")
    }

    @Test
    fun `a SetSchedule command with an unpaired surrogate key is rejected before committing`() = runTest {
        kernel.execute(model, plan("r-init", Plan(emptyList())))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        val set = SetSchedule(
            "\uD800",
            ScheduleRule.At(DUE),
            "${model.type}.Remind",
            WowJson.mapper.readTree("""{"text":"due"}""") as ObjectNode,
        )
        val outcome = kernel.execute(model, Command("c-set", "r-set", ref, set))
        outcome.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        (outcome as CommandOutcome.Rejected).rejection.message.assert().contains("unpaired UTF-16 surrogate")
    }

    @Test
    fun `a question mark and supplementary characters are keys of their own, each with its own request id`() = runTest {
        val keys = listOf("?", "??", "\uD83D\uDE00", "\uD83D\uDE01", "\uD800\uDC00")

        // Set by one commit, so the request ids of their timers differ by the key alone.
        kernel.execute(model, plan("r-keys", Plan(keys))).assert().isInstanceOf(CommandOutcome.Committed::class.java)

        val stream = log.read(ref).toList().single()
        val timers = stream.events.map { EventCodec().decode(model, it) }.filterIsInstance<ScheduleSet>()
            .map { Timers.of(stream, it, log.partitions) }
        timers.map { it.key }.assert().isEqualTo(keys)
        timers.map { it.requestId }.toSet().assert().hasSize(keys.size)
    }

    private companion object {
        const val DUE = 1_760_950_860_000L
    }
}
