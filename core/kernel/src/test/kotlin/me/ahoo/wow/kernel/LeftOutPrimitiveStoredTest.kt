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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.DatabindException
import tools.jackson.databind.node.ObjectNode

/**
 * What a node reads of data stored before a Java creator took a primitive (#7760): an event its record's class gained
 * the primitive after is refused, on every Jackson minor, and a snapshot of a state that gained one is replayed past.
 * Wow's JSON writes every primitive a class has, so only such stored data lacks one; the Manifest's compatibility check
 * reports a stored schema that gains a required property as breaking, and an event's way out is a new revision with an
 * upgrade that gives the value.
 */
class LeftOutPrimitiveStoredTest {
    /** Opens a crate with a note. */
    data class OpenCrate(val note: String)

    /** Touches a crate, changing nothing: a command that loads it. */
    data class TouchCrate(val note: String)

    /** The event as it was before it took a count. */
    data class CrateCounted(val note: String)

    class Crate(val id: String) {
        var counted: String = ""
    }

    private val before = aggregate<Crate>("probe", "crate") {
        initial { Crate(it.id) }
        decide<OpenCrate>(Creation.REQUIRED) { _, body -> Decision.events(CrateCounted(body.note)) }
        evolve<CrateCounted> { counted = it.note }
    }

    private val after = aggregate<Crate>("probe", "crate") {
        initial { Crate(it.id) }
        decide<OpenCrate>(Creation.REQUIRED) { _, body -> Decision.events(JavaCrateCounted(body.note, 1)) }
        decide<TouchCrate> { _, _ -> Decision.NoOp }
        evolve<JavaCrateCounted> { counted = "${it.note()}:${it.count()}" }
        alias<JavaCrateCounted>(before.eventType(CrateCounted::class.java).name)
    }

    @Test
    fun `an event stored before its record took a primitive is refused on every Jackson minor`() = runTest {
        val log = InMemoryEventLog(partitions = 1)
        val ref = before.type.ref("t", "c-1")
        Kernel(log).execute(before, Command("c-1", "r-1", ref, OpenCrate("door")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        val stored = log.read(ref).toList().single().events.single()
        stored.body.toString().assert().isEqualTo("""{"note":"door"}""")

        // The aggregate does not load: Jackson 3.2 gave the count 0 before #7760, as 3.1 never did.
        val touch = Command("c-2", "r-2", ref, TouchCrate("again"))
        assertThrows<UnreadableEventException> { Kernel(log).execute(after, touch) }
        val refused = assertThrows<DatabindException> { EventCodec().decode(after, stored) }
        refused.pathReference.assert().endsWith("[\"count\"]")
    }

    @Test
    fun `a new revision with an upgrade that gives the value reads the event stored before the primitive`() = runTest {
        val log = InMemoryEventLog(partitions = 1)
        val ref = before.type.ref("t", "c-2")
        Kernel(log).execute(before, Command("c-1", "r-1", ref, OpenCrate("door")))
        val stored = log.read(ref).toList().single().events.single()
        val revised = aggregate<Crate>("probe", "crate") {
            initial { Crate(it.id) }
            decide<OpenCrate>(Creation.REQUIRED) { _, body -> Decision.events(JavaCrateCounted(body.note, 1)) }
            decide<TouchCrate> { _, _ -> Decision.NoOp }
            evolve<JavaCrateCounted>(revision = 2) { counted = "${it.note()}:${it.count()}" }
            alias<JavaCrateCounted>(before.eventType(CrateCounted::class.java).name)
            upgrade<JavaCrateCounted>(from = 1) { body -> (body as ObjectNode).put("count", 0) }
        }

        EventCodec().decode(revised, stored).assert().isEqualTo(JavaCrateCounted("door", 0))
        Kernel(log).execute(revised, Command("c-2", "r-2", ref, TouchCrate("again")))
            .assert().isEqualTo(CommandOutcome.Unchanged(1))
    }

    @Test
    fun `a snapshot taken before its state took a primitive is not used, the log is replayed`() {
        val tally = aggregate<JavaTally>("probe", "tally") { initial { JavaTally(it.id, 0) } }
        val codec = EventCodec()
        val ref = tally.type.ref("t", "t-1")
        val taken = codec.snapshotOf(tally, ref, JavaTally("t-1", 2), 1, Scope.NONE, 0, 0, appendId = "append-1")
        codec.fitting(tally, taken).assert().isEqualTo(JavaTally("t-1", 2))

        // The state's schema changed with the primitive: a snapshot of the one before is replayed past.
        codec.fitting(tally, taken.copyWith(schemaFingerprint = "before", state = """{"id":"t-1"}""")).assert().isNull()
        // And one whose fingerprint matches all the same does not decode whole on either Jackson.
        codec.fitting(tally, taken.copyWith(state = """{"id":"t-1"}""")).assert().isNull()
    }
}
