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
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode

/**
 * A payload whose schema holds a `@Sensitive` value below a key no walk reads, or a reference no walk follows (#7691),
 * fails every masked path of the node's own Manifest, as a recursive type of one does ([RecursiveMasksTest]): the read,
 * the schema and the writer of that payload, the events model through its variants. A schedule of a command of such a
 * schema (a peer's contract, which the node reads only for a scheduled command's schema, or its own) answers that
 * command null, read and published, as one the node holds no schema of (#7711): no read fails, nor the node. And a schema without `type` that holds an array's keywords and an object's is either, each
 * masked.
 */
class UnreadKeysMasksTest {
    private fun tree(json: String): JsonNode = WowJson.mapper.readTree(json)

    private val pan = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
    private val plain = mapOf("type" to "object", "properties" to mapOf("note" to mapOf("type" to "string")))

    /** Each schema a node refuses, by what the refusal says. */
    private val refused = mapOf(
        "below patternProperties" to mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to pan)),
        "refers where no walk follows" to
            mapOf("type" to "object", "additionalProperties" to mapOf("\$dynamicRef" to "#")),
    )

    /** The order whose state is [state] and whose one event, `Noted`, has the body [event]. */
    private fun own(state: Map<String, Any?>, event: Map<String, Any?> = plain): Manifest {
        val manifest = ManifestFixtures.manifest(defs = mapOf("State" to state, "Noted" to event), state = "State")
        return manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map {
                        it.copyWith(events = listOf(EventManifest("Noted", schema = Manifest.schemaRef("Noted"))))
                    },
                )
            },
        )
    }

    @Test
    fun `a state or an event that holds one fails every masked path of the node's own Manifest`() {
        refused.forEach { (refusal, schema) ->
            val state = own(state = schema)
            val event = own(state = plain, event = schema)
            val states = PayloadMasks(state)
            val events = PayloadMasks(event)
            listOf(
                { states.state(ManifestFixtures.ORDER, tree("{}")) },
                { states.stateMaskOf(ManifestFixtures.ORDER, revealsDisplay = false) },
                { ManifestQuerySchemaSource(state).declare(ManifestFixtures.ORDER) },
                { events.event(ManifestFixtures.ORDER, "Noted", 1, tree("{}")) },
                { events.eventMaskOf(ManifestFixtures.ORDER, "Noted", revealsDisplay = false) },
                { EventsQuerySchemas(event).declare(ManifestFixtures.ORDER) },
            ).forEachIndexed { index, path ->
                assertThrows<QuerySchemaConflictException> { path() }.message.assert()
                    .describedAs("$refusal, path $index").contains(refusal)
            }
        }
    }

    @Test
    fun `a peer's scheduled command of one is answered null in the schedules that hold it, never failing the node`() {
        refused.forEach { (refusal, schema) ->
            val peer = Manifest(
                contexts = listOf(
                    ContextManifest(
                        "peer",
                        aggregates = listOf(
                            AggregateManifest(
                                "card",
                                state = StateManifest(Manifest.schemaRef("Plain")),
                                commands = listOf(CommandManifest("Pay", schema = Manifest.schemaRef("Pay"))),
                            ),
                        ),
                    ),
                ),
                defs = mapOf("Plain" to plain, "Pay" to schema),
            )
            // The node's own types build their masks, as its sinks and reads do when it starts.
            val masks = PayloadMasks(own(plain), peers = listOf(peer))
            masks.state(ManifestFixtures.ORDER, tree("""{"note":"n"}""")).assert().isEqualTo(tree("""{"note":"n"}"""))
            val publish = checkNotNull(
                masks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, revealsDisplay = false)
            )
            val scheduled = tree("""{"key":"k","commandType":"peer.card.Pay","command":{}}""")
            // A command schema the read side cannot compile masks the command whole, as one it holds no schema of (#7711).
            masks.event(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, 1, scheduled.deepCopy())["command"].isNull
                .assert().describedAs(refusal).isTrue()
            publish.written(scheduled)["command"].isNull.assert().describedAs(refusal).isTrue()
        }
    }

    @Test
    fun `a schema without type that holds an array's keywords and an object's is read as both, each masked`() {
        // As a type that names both: JSON Schema applies each keyword to a value of its kind, and a value is either.
        val both = PayloadMasks(own(mapOf("items" to mapOf("type" to "string"), "properties" to mapOf("pan" to pan))))
        both.state(ManifestFixtures.ORDER, tree("""{"pan":"4111111111111111"}""")).toString().assert()
            .isEqualTo("""{"pan":"****************"}""")
        both.state(ManifestFixtures.ORDER, tree("""["a"]""")).assert().isEqualTo(tree("""["a"]"""))
        val tuple = mapOf("prefixItems" to listOf(mapOf("type" to "string")), "additionalProperties" to pan)
        PayloadMasks(own(tuple)).state(ManifestFixtures.ORDER, tree("""{"k":"4111"}""")).toString().assert()
            .isEqualTo("""{"k":"****"}""")
    }
}
