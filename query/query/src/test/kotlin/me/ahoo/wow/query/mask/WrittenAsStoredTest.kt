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

package me.ahoo.wow.query.mask

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * A writer's mask says whether it changed what it was given (#7827): `null` when its walk left nothing out and its
 * schema masks nothing, so the writer writes the codec's text as it is, its bytes kept; the masked tree when it left
 * something out; and the tree for a schema that masks a value, which a writer rewrote before as well.
 */
class WrittenAsStoredTest {
    private val type = ManifestFixtures.ORDER

    private val masks = PayloadMasks(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    type.context,
                    aggregates = listOf(
                        AggregateManifest(
                            type.name,
                            state = StateManifest(Manifest.schemaRef("Plain")),
                            commands = listOf(
                                CommandManifest("Note", schema = Manifest.schemaRef("Plain")),
                                CommandManifest("Free", schema = Manifest.schemaRef("Free")),
                            ),
                            events = listOf(
                                EventManifest("Noted", schema = Manifest.schemaRef("Plain")),
                                EventManifest("Called", schema = Manifest.schemaRef("Masked")),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "Free" to emptyMap<String, Any?>(),
                "Plain" to mapOf("type" to "object", "properties" to mapOf("note" to STRING, "count" to NUMBER)),
                "Masked" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "note" to STRING,
                        "phone" to mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential")),
                    ),
                ),
            ),
        ),
    )

    private fun json(text: String): JsonNode = WowJson.mapper.readTree(text)

    @Test
    fun `a payload the walk leaves nothing out of, of a schema that masks nothing, is answered null`() {
        val state = checkNotNull(masks.stateMaskOf(type, revealsDisplay = false))
        val event = checkNotNull(masks.eventMaskOf(type, "Noted", revealsDisplay = false))
        // A number a tree would write in another token (`12345678`): the text is kept, so its bytes are.
        val stored = """{"note":"n","count":1.2345678E7}"""
        state(json(stored)).assert().isNull()
        event(json(stored)).assert().isNull()
        state(json("""{"note":"n","added":1}""")).toString().assert().isEqualTo("""{"note":"n"}""")
        event(json("""{"note":{"x":1}}""")).toString().assert().isEqualTo("{}")
    }

    @Test
    fun `a payload of a schema that masks a value is answered as its masked tree, as before`() {
        val event = checkNotNull(masks.eventMaskOf(type, "Called", revealsDisplay = false))
        event(json("""{"note":"n"}""")).toString().assert().isEqualTo("""{"note":"n"}""")
        event(json("""{"note":"n","phone":"138"}""")).toString().assert().isEqualTo("""{"note":"n","phone":"***"}""")
    }

    @Test
    fun `a schedule is answered null when its command loses nothing, else as the masked event`() {
        val schedule = checkNotNull(masks.eventMaskOf(type, Schedules.SCHEDULE_SET, revealsDisplay = false))
        val command = "${type.context}.${type.name}.Note"
        schedule(json("""{"key":"k","commandType":"$command","command":{"note":"n"}}""")).assert().isNull()
        schedule(json("""{"key":"k"}""")).assert().isNull()
        schedule(json("""{"key":"k","commandType":"$command","command":{"note":"n","x":1}}""")).toString()
            .assert().isEqualTo("""{"key":"k","commandType":"$command","command":{"note":"n"}}""")
        schedule(json("""{"key":"k","commandType":"other.type.Do","command":{"x":1}}""")).toString()
            .assert().isEqualTo("""{"key":"k","commandType":"other.type.Do","command":null}""")
        // A command that is no object, and a schedule that is none, are masked whole, as a read masks them.
        schedule(json("""{"key":"k","commandType":"$command","command":"s3cr3t"}""")).toString()
            .assert().isEqualTo("""{"key":"k","commandType":"$command","command":null}""")
        checkNotNull(schedule(json("\"s3cr3t\""))).isNull.assert().isTrue()
        // A command whose schema says nothing of it is answered as it is, and so is any by masks that mask nothing.
        schedule(
            json("""{"key":"k","commandType":"${type.context}.${type.name}.Free","command":{"x":1}}""")
        ).assert().isNull()
        val none = checkNotNull(PayloadMasks.NONE.eventMaskOf(type, Schedules.SCHEDULE_SET, revealsDisplay = false))
        none(json("""{"key":"k","commandType":"other.type.Do","command":{"x":1}}""")).assert().isNull()
    }

    private companion object {
        val STRING = mapOf("type" to "string")
        val NUMBER = mapOf("type" to "number")
    }
}
