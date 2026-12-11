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
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.DatabindException

/** Opens a box with a note. */
data class OpenBox(val note: String)

/** Touches a box, changing nothing: a command that loads it. */
data class TouchBox(val note: String)

/** An event whose required constructor parameter no property holds: Wow's JSON leaves it out of the log. */
class BoxLocked(val note: String, code: String) {
    init {
        require(code.isNotEmpty())
    }
}

/** An event whose nullable value is a `private val`: Wow's JSON leaves it out of the log too. */
class BoxTagged(val note: String, private val tag: String?) {
    fun tagOrNone(): String = tag ?: "none"
}

class Box(val id: String) {
    var lockedNote: String = ""
    var tag: String = ""
}

/**
 * What the Manifest's generation refuses an event class for (#7702): a value its class reads and Wow's JSON does not
 * write is lost at the append, since the log holds what Wow's JSON writes. These rows pin that loss in the kernel, as
 * it holds wherever a class is not refused at generation: a required value stops the aggregate from loading, its
 * rebuild and every consumer that reads the event; a nullable one reads back as null, so the state after a reload is
 * not the state the command was answered with.
 */
class UnwrittenEventValueTest {
    private data class PinChanged(val pin: Int)

    private fun model(vararg events: (OpenBox) -> Any) = aggregate<Box>("probe", "box") {
        initial { Box(it.id) }
        decide<OpenBox>(Creation.REQUIRED) { _, body -> Decision.events(*events.map { it(body) }.toTypedArray()) }
        decide<TouchBox> { _, _ -> Decision.NoOp }
        evolve<BoxLocked> { lockedNote = it.note }
        evolve<BoxTagged> { tag = it.tagOrNone() }
    }

    @Test
    fun `a required value no property holds is appended without it, and the aggregate no longer loads`() = runTest {
        val log = InMemoryEventLog(partitions = 1)
        val model = model({ BoxLocked(it.note, "1234") })
        val ref = model.type.ref("t", "b-1")

        Kernel(log).execute(model, Command("c-1", "r-1", ref, OpenBox("door")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        val stream = log.read(ref).toList().single()
        stream.events.single().body.toString().assert().isEqualTo("""{"note":"door"}""")

        // A node that loads the aggregate from its log, after a restart or a hand-off.
        assertThrows<UnreadableEventException> {
            Kernel(log).execute(model, Command("c-2", "r-2", ref, TouchBox("again")))
        }
        // A snapshot rebuilt from the log.
        assertThrows<UnreadableEventException> { Kernel(log).replayed(model, ref, listOf(stream)) }
        // A consumer reading the event into its class.
        assertThrows<DatabindException> { EventCodec().decode(model, stream.events.single()) }
            .message.assert().contains("code")
    }

    @Test
    fun `a nullable value a private val holds is appended without it, and reads back as null`() = runTest {
        val log = InMemoryEventLog(partitions = 1)
        val model = model({ BoxTagged(it.note, "fragile") })
        val ref = model.type.ref("t", "b-2")

        val committed = Kernel(log).execute(model, Command("c-1", "r-1", ref, OpenBox("door")))
        (committed as CommandOutcome.Committed).state.let { it as Box }.tag.assert().isEqualTo("fragile")
        val stream = log.read(ref).toList().single()
        stream.events.single().body.toString().assert().isEqualTo("""{"note":"door"}""")

        // The state a reload gives is not the one the command was answered with.
        val reloaded = Kernel(log).replayed(model, ref, listOf(stream))!!.state as Box
        reloaded.tag.assert().isEqualTo("none")
    }

    @Test
    fun `an unreadable event exception names the path and expected type, never the event's value (#8115)`() {
        val secret = "12a4-secret-pin"
        val jackson = assertThrows<RuntimeException> {
            me.ahoo.wow.spi.json.WowJson.mapper.readValue("""{"pin":"$secret"}""", PinChanged::class.java)
        }
        val ref = me.ahoo.wow.api.aggregate.AggregateType("probe", "box").ref("t", "b-1")
        val fromJackson = UnreadableEventException(ref, 2, "probe.box.PinChanged", 1, jackson)
        fromJackson.message.assert()
            .contains("probe.box.PinChanged@1 does not read:", "pin", "int")
            .doesNotContain(secret)
        val fromValidation = UnreadableEventException(
            ref,
            2,
            "probe.box.PinChanged",
            1,
            IllegalArgumentException("bad value $secret"),
        )
        fromValidation.message.assert()
            .contains("IllegalArgumentException")
            .doesNotContain(secret)
    }
}
