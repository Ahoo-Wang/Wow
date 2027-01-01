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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.ZoneId
import java.time.ZonedDateTime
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

    internal class NoneText {
        override fun equals(other: Any?): Boolean = other == "sentinel-secret"
        override fun hashCode(): Int = 0
    }

    internal class DefaultMapFilter {
        override fun equals(other: Any?): Boolean = other == mapOf("a" to 1, "b" to 2)
        override fun hashCode(): Int = 0
    }

    internal class DefaultSetFilter {
        override fun equals(other: Any?): Boolean = other == setOf(Role.BUYER, Role.SELLER)
        override fun hashCode(): Int = 0
    }

    data class NamedCommand(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneText::class)
        val label: String = "some",
    )

    data class HiddenLabelCommand(
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneText::class)
        val secret: String = "some",
    )

    data class NestSchedule(val inner: SetSchedule)
    data class ScheduleHidden(val command: HiddenLabelCommand)

    data class ReorderedDefaults(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = DefaultMapFilter::class)
        val entries: Map<String, Int> = linkedMapOf("a" to 1, "b" to 2),
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = DefaultSetFilter::class)
        val roles: Set<Role> = linkedSetOf(Role.BUYER, Role.SELLER),
    )

    data class OpenNote(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneText::class)
        val label: String = "some",
    )

    class OpenDeal {
        private val notes: MutableMap<String, OpenNote> = linkedMapOf()

        @JsonAnyGetter
        fun all(): Map<String, OpenNote> = notes

        @JsonAnySetter
        fun put(key: String, value: OpenNote) {
            notes[key] = value
        }
    }

    data class PutOpenNote(val key: String, val label: String)
    data class OpenNotePut(val key: String, val label: String)

    /** Leaves out the integer alone, by an `equals` that goes by the scale. */
    internal class ThousandFilter {
        override fun equals(other: Any?): Boolean = other == BigDecimal("1000")
        override fun hashCode(): Int = 0
    }

    data class SetPrice(val price: BigDecimal)
    data class PriceSet(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = ThousandFilter::class)
        val price: BigDecimal = BigDecimal.ONE,
    )

    /** Its JSON lacks the region of [at], and the role it defaults to. */
    data class Met(
        val at: ZonedDateTime,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRole::class)
        val role: Role = Role.UNKNOWN,
    )
    class Meet

    /** What its filter leaves out is required: its stored command does not read. */
    data class RequiredLabelCommand(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneText::class)
        val label: String,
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
        decide<NamedCommand> { _, _ -> Decision.NoOp }
        decide<HiddenLabelCommand> { _, _ -> Decision.NoOp }
        decide<NestSchedule> { _, command ->
            schedule("outer", ScheduleRule.after(30.minutes), command.inner)
            Decision.events(Reminded(1))
        }
        decide<ScheduleHidden> { _, command ->
            schedule("hidden", ScheduleRule.after(30.minutes), command.command)
            Decision.events(Reminded(1))
        }
        decide<ReorderedDefaults> { _, command -> Decision.events(command) }
        decide<RequiredLabelCommand> { _, _ -> Decision.NoOp }
        // Computed as it decides, the decimal is of negative scale: `1E+3`.
        decide<SetPrice> { _, command -> Decision.events(PriceSet(command.price.stripTrailingZeros())) }
        decide<Meet> { _, _ ->
            Decision.events(Met(ZonedDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneId.of("Asia/Shanghai"))))
        }
        decide<Look> { _, _ -> Decision.NoOp }
        evolve<Opened> { party = Party(it.name) }
        evolve<Joined> { party = it.party }
        evolve<Renamed> { party = if (lossy) Party(it.name, it.role) else Party(it.name) }
        evolve<Reminded> { }
        evolve<ReorderedDefaults> { }
        evolve<PriceSet> { }
        evolve<Met> { }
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

    @Test
    fun `direct and nested SetSchedule and write-only scheduled commands should refuse CUSTOM losses`() = runTest {
        send(Open("first"))
        val namedType = model.commandType(NamedCommand::class.java).name
        val hiddenType = model.commandType(HiddenLabelCommand::class.java).name
        val lossyNamedTree = WowJson.mapper.readTree("""{"label":"sentinel-secret"}""") as ObjectNode
        val direct = SetSchedule("s-1", ScheduleRule.after(30.minutes), namedType, lossyNamedTree)
        val rejected = send(direct) as CommandOutcome.Rejected
        rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        rejected.rejection.message.assert()
            .contains("${NamedCommand::class.java.name}#label", NoneText::class.java.name)
            .doesNotContain("sentinel-secret")
        versions().assert().containsExactly(1)

        val nestedFailure = runCatching { send(NestSchedule(direct)) }.exceptionOrNull()
        nestedFailure.assert().isInstanceOf(Misuse.State::class.java)
        nestedFailure?.message.assert().contains("${NamedCommand::class.java.name}#label", NoneText::class.java.name)
        versions().assert().containsExactly(1)

        val hiddenCmd = ScheduleHidden(HiddenLabelCommand("sentinel-secret"))
        val hiddenFailure = runCatching { send(hiddenCmd) }.exceptionOrNull()
        hiddenFailure.assert().isInstanceOf(Misuse.State::class.java)
        hiddenFailure?.message.assert()
            .contains("${HiddenLabelCommand::class.java.name}#secret", NoneText::class.java.name)
            .doesNotContain("sentinel-secret")
        versions().assert().containsExactly(1)

        val hiddenTree = WowJson.mapper.readTree("""{"secret":"sentinel-secret"}""") as ObjectNode
        val directHidden = SetSchedule("s-2", ScheduleRule.after(30.minutes), hiddenType, hiddenTree)
        val rejectedHidden = send(directHidden) as CommandOutcome.Rejected
        rejectedHidden.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        rejectedHidden.rejection.message.assert()
            .contains("${HiddenLabelCommand::class.java.name}#secret", NoneText::class.java.name)
            .doesNotContain("sentinel-secret")
        versions().assert().containsExactly(1)

        val safeTree = WowJson.mapper.readTree("""{"label":"kept"}""") as ObjectNode
        send(SetSchedule("s-ok", ScheduleRule.after(30.minutes), namedType, safeTree))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        EventCodec(WowJson.builder().build())
            .commandBody(model.type, namedType, NamedCommand("kept")) { _, _ -> NamedCommand::class.java }
            .get("label").asString().assert().isEqualTo("kept")
        send(
            ReorderedDefaults(
                entries = linkedMapOf("b" to 2, "a" to 1),
                roles = linkedSetOf(Role.SELLER, Role.BUYER),
            ),
        ).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a value a filter leaves out only as the log stores it should append nothing`() = runTest {
        send(Open("first"))
        val failure = runCatching { send(SetPrice(BigDecimal("1000"))) }.exceptionOrNull()
        failure.assert().isInstanceOf(Misuse.State::class.java)
        failure?.message.assert().contains("${PriceSet::class.java.name}#price", ThousandFilter::class.java.name)
        versions().assert().containsExactly(1)
        send(SetPrice(BigDecimal("2000"))).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        val settled = EventCodec().settledEvents(model, listOf(PriceSet(BigDecimal("2E+3")), Opened("keep")))
        settled.size.assert().isEqualTo(2)
    }

    @Test
    fun `a harmless omission beside a region its JSON does not hold should be committed`() = runTest {
        send(Open("first"))
        send(Meet()).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        versions().assert().containsExactly(1, 2)
    }

    @Test
    fun `a scheduled command that does not read for what a filter left out should be refused for the filter`() = runTest {
        send(Open("first"))
        val type = model.commandType(RequiredLabelCommand::class.java).name
        val scheduled = assertThrows<Misuse.State> {
            EventCodec().commandBody(model.type, type, RequiredLabelCommand("sentinel-secret")) { _, _ -> null }
        }
        scheduled.message.assert()
            .contains("${RequiredLabelCommand::class.java.name}#label", NoneText::class.java.name)
            .doesNotContain("sentinel-secret")

        val tree = WowJson.mapper.readTree("""{"label":"sentinel-secret"}""") as ObjectNode
        val rejected = send(SetSchedule("s-1", ScheduleRule.after(30.minutes), type, tree)) as CommandOutcome.Rejected
        rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        rejected.rejection.message.assert()
            .contains("${RequiredLabelCommand::class.java.name}#label", NoneText::class.java.name)
            .doesNotContain("sentinel-secret")
        versions().assert().containsExactly(1)
    }

    @Test
    fun `an open state with an any-getter holding a lossy CUSTOM value should append nothing`() = runTest {
        val openModel = aggregate<OpenDeal>("trade", "open-deal") {
            initial { OpenDeal() }
            decide<PutOpenNote>(Creation.ALLOWED) { _, command ->
                Decision.events(OpenNotePut(command.key, command.label))
            }
            evolve<OpenNotePut> { put(it.key, OpenNote(it.label)) }
        }
        val at = openModel.type.ref("t", "o-1")
        val failure = runCatching {
            kernel.execute(openModel, Command("o-1", "r-o-1", at, PutOpenNote("k", "sentinel-secret")))
        }.exceptionOrNull()
        failure.assert().isInstanceOf(Misuse.State::class.java)
        failure?.message.assert().contains("${OpenNote::class.java.name}#label", NoneText::class.java.name)
        log.read(at).toList().assert().isEmpty()
        kernel.execute(openModel, Command("o-2", "r-o-2", at, PutOpenNote("k", "kept")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    internal class AlwaysThrowFilter {
        override fun equals(other: Any?): Boolean = error("filter boom")
        override fun hashCode(): Int = 0
    }

    data class AlwaysThrowFiltered(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = AlwaysThrowFilter::class)
        val label: String = "x",
    )

    class ExplodingGetter(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneText::class)
        val label: String = "kept",
    ) {
        @Suppress("unused")
        val boom: String
            get() = error("getter boom")
    }

    class FailOnceGetter(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneText::class)
        val label: String = "kept",
    ) {
        private var calls = 0

        @Suppress("unused")
        val flaky: String
            get() {
                if (calls++ == 0) error("first write fails")
                return "ok"
            }
    }

    class JsonNodeAndLazy(
        val tree: JsonNode,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneText::class)
        val label: String = "kept",
    ) {
        val lazyNote: String by lazy { "lazy" }

        companion object {
            const val TAG = "static"
        }
    }

    class UnreadableIterable(
        val items: Iterable<CustomInclusionsTest.Lossy>,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneText::class)
        val label: String = "kept",
    ) {
        companion object {
            @JvmStatic
            @JsonCreator
            @Suppress("UNUSED_PARAMETER")
            fun fail(label: String): UnreadableIterable = error("cannot read")
        }
    }

    @JsonSubTypes(JsonSubTypes.Type(String::class))
    open class OddSubType(val id: String)

    @Test
    fun `verified commit bodies should cover multi-event batches and harmless omissions`() {
        val codec = EventCodec()
        val batchModel = aggregate<Deal>("trade", "batch") {
            initial { Deal() }
            evolve<Joined> { }
        }
        val first = Joined(Party("a", Role.BUYER))
        val second = Joined(Party("b", Role.SELLER))
        val settled = codec.settledEvents(batchModel, listOf(first, second))
        codec.encode(batchModel, settled[0]).body.assert().contains("BUYER")
        codec.encode(batchModel, settled[1]).body.assert().contains("SELLER")

        val inclusions = CustomInclusions(codec.mapper)
        inclusions.verifiedTextOf(CustomInclusionsTest.Kept("k", CustomInclusionsTest.Role.UNKNOWN))
            .second.assert().isNotNull()
        inclusions.verifiedTextOf(CustomInclusionsTest.Mapped(mapOf("a" to CustomInclusionsTest.Lossy("1"))))
            .second.assert().isNotNull()
        inclusions.verifiedTextOf(CustomInclusionsTest.Listed(listOf(CustomInclusionsTest.Lossy("1"))))
            .second.assert().isNotNull()
        assertThrows<Misuse.State> { inclusions.verifiedTextOf(AlwaysThrowFiltered("x")) }
        inclusions.verifiedTextOf(ExplodingGetter()).second.assert().isNull()
        inclusions.verifiedTextOf(FailOnceGetter()).second.assert().contains("ok")
        val nodeHolder = JsonNodeAndLazy(codec.mapper.createObjectNode().put("k", "v"))
        nodeHolder.lazyNote.assert().isEqualTo("lazy")
        inclusions.verifiedTextOf(nodeHolder).second.assert().contains("kept")
        val singlePass = Iterable { listOf(CustomInclusionsTest.Lossy("1")).iterator() }
        inclusions.verifiedTextOf(UnreadableIterable(singlePass)).second.assert().contains("kept")
        inclusions.verifiedTextOf(OddSubType("1")).second.assert().isNull()
        SameValues().areSame(setOf("a"), setOf("a", "b")).assert().isFalse()
        SameValues().areSame(setOf(Party("a"), Party("b")), setOf(Party("b"), Party("c"))).assert().isFalse()
    }
}
