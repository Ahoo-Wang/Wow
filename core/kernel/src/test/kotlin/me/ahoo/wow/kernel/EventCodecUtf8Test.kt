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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

class EventCodecUtf8Test {
    data class AddNotes(val notes: List<String>, val amount: BigDecimal, val scheduleFollowUp: Boolean = false)
    data class FollowUp(val tag: String)
    data class NoteAdded(val text: String, val amount: BigDecimal)
    data class FollowedUp(val tag: String)

    class Notebook {
        val notes = mutableListOf<String>()
        var amount: BigDecimal = BigDecimal.ZERO
        var tag: String = ""
    }

    private val type = AggregateType("docs", "notebook")
    private val tagAttribute = AccessAttribute.single<Notebook, String>("tag", String::class.java)

    private val model: AggregateModel<Notebook> = aggregate<Notebook>("docs", "notebook") {
        initial { Notebook() }
        access(tagAttribute) { it.tag }
        decide<AddNotes>(Creation.ALLOWED) { _, cmd ->
            if (cmd.scheduleFollowUp) {
                schedule("follow-up", ScheduleRule.After(5_000L), FollowUp("scheduled"))
            }
            Decision.Events(cmd.notes.map { NoteAdded(it, cmd.amount) })
        }
        decide<FollowUp> { _, cmd -> Decision.events(FollowedUp(cmd.tag)) }
        upgrade<NoteAdded>(from = 1) { node ->
            (node as ObjectNode).put("amount", BigDecimal("1.50"))
        }
        evolve<NoteAdded>(revision = 2) {
            notes += it.text
            amount = it.amount
        }
        evolve<FollowedUp> {
            tag = it.tag
        }
    }

    @Test
    fun `utf8 codec should round-trip ascii, unicode, exact decimals, and multi-segment payloads`() {
        val codec = EventCodec()
        val small = NoteAdded("你好世界 🚀", BigDecimal("12.3400"))
        val smallRecord = codec.encode(model, small)
        codec.decode(model, smallRecord).assert().isEqualTo(small)

        val largeText = "αβγ-".repeat(1_200)
        val large = NoteAdded(largeText, BigDecimal("99999.0050"))
        val largeRecord = codec.encode(model, large)
        largeRecord.body.length.assert().isGreaterThan(4_000)
        codec.decode(model, largeRecord).assert().isEqualTo(large)

        val state = Notebook().apply {
            notes += small.text
            notes += largeText
            amount = BigDecimal("42.50")
            tag = "team-a"
        }
        val stateJson = codec.stateText(state)
        stateJson.length.assert().isGreaterThan(4_000)
        val decodedState = codec.decodeState(model, stateJson)
        decodedState.notes.assert().isEqualTo(state.notes)
        decodedState.amount.assert().isEqualTo(BigDecimal("42.50"))
        decodedState.tag.assert().isEqualTo("team-a")
    }

    @Test
    fun `utf8 codec should upgrade older revisions and derive access attributes from state text`() {
        val codec = EventCodec()
        val oldRecord = EventRecord("$type.NoteAdded", 1, """{"text":"legacy"}""")
        val decoded = codec.decode(model, oldRecord) as NoteAdded
        decoded.text.assert().isEqualTo("legacy")
        decoded.amount.assert().isEqualTo(BigDecimal("1.50"))

        val upgraded = checkNotNull(codec.current(model, oldRecord))
        upgraded.revision.assert().isEqualTo(2)
        (codec.decode(model, upgraded) as NoteAdded).amount.assert().isEqualTo(BigDecimal("1.50"))

        val stateText = codec.stateText(Notebook().apply { tag = "ops" })
        val unstampedStream = EventStreamRecord(
            ref = type.ref("t", "n-1"),
            version = 1,
            commandId = "c-1",
            requestId = "r-1",
            commandType = "$type.AddNotes",
            commitTime = 1_000L,
            events = listOf(upgraded),
            scope = Scope.NONE,
            access = null,
        )
        codec.accessAfter(model, unstampedStream, stateText).assert().isEqualTo(mapOf("tag" to "ops"))
        // Cached decodeTree and stateSchemaFingerprint remain consistent across repeated calls.
        val tree = codec.stateTree(NoteAdded("cached", BigDecimal("3.25")))
        codec.decodeTree(tree, NoteAdded::class.java).assert().isEqualTo(NoteAdded("cached", BigDecimal("3.25")))
        codec.decodeTree(tree, NoteAdded::class.java).assert().isEqualTo(NoteAdded("cached", BigDecimal("3.25")))
        codec.stateSchemaFingerprint(model).assert().isEqualTo(codec.stateSchemaFingerprint(model))
    }

    @Test
    fun `state sizes should remain accurate past its rolling window`() {
        val sizes = StateSizes()
        repeat(StateSizes.WINDOW + 16) {
            sizes.record(Notebook::class.java, 256)
        }
        sizes.meanLength(Notebook::class.java).assert().isEqualTo(256L)
    }

    @Test
    fun `kernel should handle cached hits, multi-event commits, and scheduled commands without regressions`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(1)
            val cache = object : StateCache {
                private val held = HashMap<me.ahoo.wow.api.aggregate.AggregateRef, CachedState>()
                override fun take(ref: me.ahoo.wow.api.aggregate.AggregateRef): CachedState? = held.remove(ref)
                override fun put(ref: me.ahoo.wow.api.aggregate.AggregateRef, state: CachedState) {
                    held[ref] = state
                }
            }
            val kernel = Kernel(
                log = log,
                states = cache,
            )
            val ref = type.ref("t", "n-1")
            val first = kernel.execute(
                model,
                Command(
                    "c-1",
                    "r-1",
                    ref,
                    AddNotes(listOf("one", "two"), BigDecimal("10.00"), scheduleFollowUp = true)
                ),
            ) as CommandOutcome.Committed
            first.stream.version.assert().isEqualTo(1)
            first.stream.events.size.assert().isEqualTo(3)
            first.schedules.keys.assert().containsExactly("follow-up")

            val second = kernel.execute(
                model,
                Command("c-2", "r-2", ref, AddNotes(listOf("three"), BigDecimal("20.00"), scheduleFollowUp = false)),
            ) as CommandOutcome.Committed
            second.stream.version.assert().isEqualTo(2)
            second.stream.events.size.assert().isEqualTo(1)
            (second.state as Notebook).notes.assert().containsExactly("one", "two", "three")
        }
}
