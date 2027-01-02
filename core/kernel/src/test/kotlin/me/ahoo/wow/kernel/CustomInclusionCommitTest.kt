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
import com.fasterxml.jackson.annotation.JsonProperty
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that [EventCodec], [Kernel], and [me.ahoo.wow.kernel.schedule.ScheduledCommands] fail fast with
 * [Misuse.State] / [FrameworkCodes.COMMAND_INVALID] on `@JsonInclude(CUSTOM)` without probing values via extra
 * serialization, including when [EventCodec] is constructed with a custom mapper.
 */
class CustomInclusionCommitTest {
    enum class Role { UNKNOWN, BUYER, SELLER }

    internal class CountingUnknownRole {
        init {
            constructions++
        }

        override fun equals(other: Any?): Boolean {
            invocations++
            return other == Role.UNKNOWN
        }

        override fun hashCode(): Int = 0

        companion object {
            @Volatile
            var constructions: Int = 0

            @Volatile
            var invocations: Int = 0
        }
    }

    data class Party(
        val name: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CountingUnknownRole::class)
        val role: Role = Role.BUYER,
    )

    data class FilteredCommand(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CountingUnknownRole::class)
        val role: Role = Role.BUYER,
    )

    data class HiddenSecretCommand(
        val id: String = "id-1",
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CountingUnknownRole::class)
        val secret: String = "default",
    )

    data class NestedHiddenCommand(val inner: HiddenSecretCommand)

    data class FilteredDecimalEvent(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CountingUnknownRole::class)
        val amount: BigDecimal = BigDecimal("1E+3"),
    )

    data class Open(val name: String)
    data class Opened(val name: String)
    data class Join(val party: Party)
    data class Joined(val party: Party)
    data class Remind(val party: Party)
    data class ScheduleHidden(val cmd: HiddenSecretCommand)
    data class ScheduleNestedHidden(val cmd: NestedHiddenCommand)
    data class Reminded(val at: Long)
    data class NestSchedule(val inner: SetSchedule)
    data class ImportPayload(val payload: Any)
    data class Imported(val payload: Any)
    data class Priced(val amount: BigDecimal)
    class Look

    class Deal {
        var name: String = ""
        var party: Party? = null
        var total: BigDecimal = BigDecimal.ZERO
    }

    private val model = aggregate<Deal>("trade", "deal") {
        initial { Deal() }
        decide<Open>(Creation.REQUIRED) { _, command -> Decision.events(Opened(command.name)) }
        decide<Join> { _, command -> Decision.events(Joined(command.party)) }
        decide<Remind> { state, command ->
            schedule("remind", ScheduleRule.after(30.minutes), command)
            Decision.events(Reminded(state.name.length.toLong()))
        }
        decide<FilteredCommand> { _, _ -> Decision.NoOp }
        decide<HiddenSecretCommand> { _, _ -> Decision.NoOp }
        decide<NestedHiddenCommand> { _, _ -> Decision.NoOp }
        decide<ScheduleHidden> { _, command ->
            schedule("hidden", ScheduleRule.after(30.minutes), command.cmd)
            Decision.events(Reminded(1))
        }
        decide<ScheduleNestedHidden> { _, command ->
            schedule("nested-hidden", ScheduleRule.after(30.minutes), command.cmd)
            Decision.events(Reminded(1))
        }
        decide<NestSchedule> { _, command ->
            schedule("outer", ScheduleRule.after(30.minutes), command.inner)
            Decision.events(Reminded(1))
        }
        decide<ImportPayload> { _, command -> Decision.events(Imported(command.payload)) }
        decide<Look> { _, _ -> Decision.NoOp }
        evolve<Opened> { name = it.name }
        evolve<Joined> { party = it.party }
        evolve<Reminded> { }
        evolve<Imported> { }
        evolve<Priced> { total = it.amount.stripTrailingZeros() }
    }

    private val log = InMemoryEventLog(partitions = 1)
    private val codec = EventCodec()
    private val kernel = Kernel(log, codec)
    private val ref = model.type.ref("t", "d-1")
    private var sequence = 0

    private suspend fun send(body: Any, at: AggregateRef = ref): CommandOutcome =
        kernel.execute(model, Command("c-${++sequence}", "r-$sequence", at, body))

    private suspend fun versions(): List<Int> = log.read(ref).toList().map { it.version }

    @Test
    fun `an event or scheduled command with @JsonInclude(CUSTOM) fails fast without appending or invoking the filter`() =
        runTest {
            CountingUnknownRole.constructions = 0
            CountingUnknownRole.invocations = 0
            send(Open("first"))

            val eventFailure = assertThrows<Misuse.State> { send(Join(Party("alice", Role.BUYER))) }
            eventFailure.message.orEmpty().assert().contains("@JsonInclude(CUSTOM)", "${Party::class.java.name}#role")
            versions().assert().containsExactly(1)

            val scheduleFailure = assertThrows<Misuse.State> { send(Remind(Party("alice", Role.BUYER))) }
            scheduleFailure.message.orEmpty().assert().contains(
                "@JsonInclude(CUSTOM)",
                "${Party::class.java.name}#role",
            )
            versions().assert().containsExactly(1)

            // Write-only @JsonInclude(CUSTOM) scheduled commands (decide-scheduled, nested, and direct SetSchedule).
            assertThrows<Misuse.State> { send(ScheduleHidden(HiddenSecretCommand("id-1", "sentinel"))) }
                .message.orEmpty().assert().contains(
                    "@JsonInclude(CUSTOM)",
                    "${HiddenSecretCommand::class.java.name}#secret"
                )
            assertThrows<Misuse.State> {
                send(
                    ScheduleNestedHidden(NestedHiddenCommand(HiddenSecretCommand("id-1", "sentinel")))
                )
            }
                .message.orEmpty().assert().contains(
                    "@JsonInclude(CUSTOM)",
                    "${HiddenSecretCommand::class.java.name}#secret"
                )
            val hiddenType = model.commandType(HiddenSecretCommand::class.java).name
            val hiddenTree = WowJson.mapper.readTree("""{"id":"id-1","secret":"sentinel"}""") as ObjectNode
            val directHidden = send(SetSchedule("s-hidden", ScheduleRule.after(30.minutes), hiddenType, hiddenTree))
                as CommandOutcome.Rejected
            directHidden.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            directHidden.rejection.message.assert().contains(
                "@JsonInclude(CUSTOM)",
                "${HiddenSecretCommand::class.java.name}#secret"
            )

            val filteredType = model.commandType(FilteredCommand::class.java).name
            val tree = WowJson.mapper.readTree("""{"role":"BUYER"}""") as ObjectNode
            val direct = SetSchedule("s-1", ScheduleRule.after(30.minutes), filteredType, tree)
            val rejected = send(direct) as CommandOutcome.Rejected
            rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            rejected.rejection.message.assert().contains(
                "@JsonInclude(CUSTOM)",
                "${FilteredCommand::class.java.name}#role",
            )

            val nestedFailure = assertThrows<Misuse.State> { send(NestSchedule(direct)) }
            nestedFailure.message.orEmpty().assert()
                .contains("@JsonInclude(CUSTOM)", "${FilteredCommand::class.java.name}#role")
            versions().assert().containsExactly(1)

            send(Look()).assert().isEqualTo(CommandOutcome.Unchanged(1))
            CountingUnknownRole.constructions.assert().isEqualTo(0)
            CountingUnknownRole.invocations.assert().isEqualTo(0)
        }

    @Test
    fun `EventCodec with a custom mapper also fails fast on @JsonInclude(CUSTOM) for events, stateText, stateTree, settlement, and commands`() {
        CountingUnknownRole.constructions = 0
        CountingUnknownRole.invocations = 0
        val customCodec = EventCodec(WowJson.builder().build())
        val party = Party("alice", Role.SELLER)
        val state = Deal().apply { this.party = party }

        assertThrows<Misuse.State> { customCodec.encode(model, Joined(party)) }
            .message.orEmpty().assert().contains("@JsonInclude(CUSTOM)", "${Party::class.java.name}#role")

        assertThrows<Misuse.State> { customCodec.stateText(state) }
            .message.orEmpty().assert().contains("@JsonInclude(CUSTOM)", "${Party::class.java.name}#role")

        assertThrows<Misuse.State> { customCodec.stateTree(state) }
            .message.orEmpty().assert().contains("@JsonInclude(CUSTOM)", "${Party::class.java.name}#role")

        assertThrows<Misuse.State> { customCodec.settledEvents(model, listOf(FilteredDecimalEvent())) }
            .message.orEmpty().assert().contains(
                "@JsonInclude(CUSTOM)",
                "${FilteredDecimalEvent::class.java.name}#amount"
            )

        val type = model.commandType(FilteredCommand::class.java).name
        assertThrows<Misuse.State> {
            customCodec.commandBody(model.type, type, FilteredCommand(Role.SELLER)) { _, _ ->
                FilteredCommand::class.java
            }
        }.message.orEmpty().assert().contains("@JsonInclude(CUSTOM)", "${FilteredCommand::class.java.name}#role")

        CountingUnknownRole.constructions.assert().isEqualTo(0)
        CountingUnknownRole.invocations.assert().isEqualTo(0)
    }

    @Test
    fun `a one-shot Iterable behind Any fails fast before NegativeScales can drain it`() = runTest {
        send(Open("first"))
        val once = listOf("a", "b").iterator()
        val failure = assertThrows<Misuse.State> {
            send(ImportPayload(Iterable { once }))
        }
        failure.message.orEmpty().assert().contains("Single-pass iterable/stream")
        // Iterator must not have been drained by NegativeScales before failing.
        once.hasNext().assert().isTrue()
        versions().assert().containsExactly(1)
    }

    @Test
    fun `historical replay and snapshot fallback still read stored state carrying @JsonInclude(CUSTOM) and negative-scale decimals`() =
        runTest {
            CountingUnknownRole.constructions = 0
            CountingUnknownRole.invocations = 0
            val snapshots = InMemorySnapshotStore()
            val histLog = InMemoryEventLog(partitions = 1)
            val histKernel = Kernel(histLog, codec, snapshots = snapshots)
            val histRef = model.type.ref("t", "hist-1")

            // Seed historical log entries (Opened, Joined with CUSTOM property, Priced computing negative-scale total).
            histLog.append(
                EventStreamRecord(
                    ref = histRef,
                    version = 1,
                    commandId = "c-1",
                    requestId = "r-1",
                    commandType = model.commandType(Open::class.java).name,
                    commitTime = 1_000L,
                    events = listOf(
                        EventRecord(model.eventType(Opened::class.java).name, 1, """{"name":"hist"}"""),
                        EventRecord(
                            model.eventType(Joined::class.java).name,
                            1,
                            """{"party":{"name":"alice","role":"SELLER"}}""",
                        ),
                        EventRecord(model.eventType(Priced::class.java).name, 1, """{"amount":1000}"""),
                    ),
                    scope = Scope.NONE,
                ),
            )
            // Seed a matching-fingerprint historical snapshot; decodeFitting must treat it as Undecodable and fall back.
            val snap = SnapshotRecord(
                ref = histRef,
                version = 1,
                schemaFingerprint = codec.stateSchemaFingerprint(model),
                state = """{"name":"hist","party":{"name":"alice","role":"SELLER"},"total":1000}""",
                firstEventTime = 1_000L,
                lastEventTime = 1_000L,
                stateRevision = model.stateRevision,
            )
            snapshots.save(snap)
            codec.decodeFitting(model, snap).assert().isInstanceOf(DecodedSnapshot.Undecodable::class.java)

            // Executing Look() loads the aggregate via log replay (with computed 1E+3 total + CUSTOM party) without throwing.
            val outcome = histKernel.execute(model, Command("c-2", "r-2", histRef, Look()))
            outcome.assert().isEqualTo(CommandOutcome.Unchanged(1))
            CountingUnknownRole.constructions.assert().isEqualTo(0)
            CountingUnknownRole.invocations.assert().isEqualTo(0)
        }
}
