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

import com.fasterxml.jackson.annotation.JsonInclude
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes

/**
 * A commit whose event, state or scheduled command holds a value that a filter (`@JsonInclude(CUSTOM)`) would lose is
 * refused with nothing appended, and the aggregate goes on; a history that holds such a state already is still read.
 */
class CustomInclusionCommitTest {
    enum class Role { UNKNOWN, BUYER, SELLER }

    /** Leaves [Role.UNKNOWN] out, which is not what the classes here give on construction. */
    internal class UnknownRole {
        override fun equals(other: Any?): Boolean = other == Role.UNKNOWN
        override fun hashCode(): Int = 0
    }

    data class Party(
        val name: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val role: Role = Role.BUYER,
    )

    data class Open(val name: String)
    data class Opened(val name: String)
    data class Join(val party: Party)
    data class Joined(val party: Party)

    /** Gives the state a party its event does not hold. */
    data class Rename(val name: String, val role: Role)
    data class Renamed(val name: String, val role: Role)
    data class Remind(val party: Party)
    data class Reminded(val at: Long)
    class Look

    class Deal {
        var party: Party = Party("")
    }

    private fun modelOf(lossy: Boolean) = aggregate<Deal>("trade", "deal") {
        initial { Deal() }
        decide<Open>(Creation.REQUIRED) { _, command -> Decision.events(Opened(command.name)) }
        decide<Join> { _, command -> Decision.events(Joined(command.party)) }
        decide<Rename> { _, command -> Decision.events(Renamed(command.name, command.role)) }
        decide<Remind> { state, command ->
            schedule("remind", ScheduleRule.after(30.minutes), command)
            Decision.events(Reminded(state.party.name.length.toLong()))
        }
        decide<Look> { _, _ -> Decision.NoOp }
        evolve<Opened> { party = Party(it.name) }
        evolve<Joined> { party = it.party }
        evolve<Renamed> { party = if (lossy) Party(it.name, it.role) else Party(it.name) }
        evolve<Reminded> { }
    }

    private val model = modelOf(lossy = true)
    private val log = InMemoryEventLog(partitions = 1)
    private val kernel = Kernel(log)
    private val ref = model.type.ref("t", "d-1")
    private var sequence = 0

    private suspend fun send(body: Any, model: AggregateModel<Deal> = this.model, at: AggregateRef = ref): CommandOutcome =
        kernel.execute(model, Command("c-${++sequence}", "r-$sequence", at, body))

    private suspend fun versions(): List<Int> = log.read(ref).toList().map { it.version }

    private suspend fun refused(body: Any) {
        val before = versions()
        val failure = runCatching { send(body) }.exceptionOrNull()
        failure.assert().describedAs("$body").isInstanceOf(Misuse.State::class.java)
        failure?.message.assert().contains("${Party::class.java.name}#role", UnknownRole::class.java.name)
            .doesNotContain("secret-name", "UNKNOWN")
        versions().assert().describedAs("nothing appended").isEqualTo(before)
    }

    @Test
    fun `an event, a state and a scheduled command a filter would lose a value of should append nothing`() = runTest {
        send(Open("first"))
        val lost = Party("secret-name", Role.UNKNOWN)
        refused(Join(lost))
        refused(Rename("secret-name", Role.UNKNOWN))
        refused(Remind(lost))
        // Each refusal leaves the aggregate as it was: the next commands are decided on the state its log gives.
        send(Look()).assert().isEqualTo(CommandOutcome.Unchanged(1))
        val joined = send(Join(Party("second", Role.SELLER))) as CommandOutcome.Committed
        (joined.state as Deal).party.assert().isEqualTo(Party("second", Role.SELLER))
        send(Remind(Party("third"))).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        versions().assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `a creation a filter would lose a value of should create nothing`() = runTest {
        val creating = aggregate<Deal>("trade", "party") {
            initial { Deal() }
            decide<Join>(Creation.REQUIRED) { _, command -> Decision.events(Joined(command.party)) }
            evolve<Joined> { party = it.party }
        }
        val at = creating.type.ref("t", "p-1")
        runCatching { send(Join(Party("a", Role.UNKNOWN)), creating, at) }.exceptionOrNull()
            .assert().isInstanceOf(Misuse.State::class.java)
        log.read(at).toList().assert().isEmpty()
        send(Join(Party("a", Role.BUYER)), creating, at).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a history whose state a filter would lose a value of should still be read, and refused once committed on`() =
        runTest {
            val earlier = modelOf(lossy = false)
            send(Open("first"), earlier)
            send(Rename("second", Role.UNKNOWN), earlier)
            // The release after sources the same events into a state its JSON does not hold.
            send(Look()).assert().isEqualTo(CommandOutcome.Unchanged(2))
            runCatching { send(Remind(Party("third"))) }.exceptionOrNull()
                .assert().isInstanceOf(Misuse.State::class.java)
            versions().assert().containsExactly(1, 2)
            // A commit that leaves a state its JSON holds goes through.
            send(Join(Party("third"))).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
}
