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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * A property a schema marks `writeOnly` is never answered and never published, sensitive or not (#7711): nothing
 * reads it back. A stored payload holds one in two ways, and each was answered and published as stored:
 * - a schema the module declares marks `writeOnly` a property its class writes, so every state the node writes, and
 *   the one it publishes, holds it;
 * - a class made a written property `WRITE_ONLY` (`@JsonProperty(access = WRITE_ONLY)`, which the generator writes as
 *   `writeOnly`) after states and events that hold it were stored: a read of them, and a stream that publishes an
 *   event's body as stored (one an older node committed during the rolling upgrade, or a sink catching up), hold it.
 *
 * So a read leaves it out of a state, a snapshot's record, an event's body and a scheduled command, at any depth, the
 * reader keeping its name out of the closed object's names; a writer's mask, which removes nothing else, leaves it
 * out of a state and an event's body. A shape where its removal would not be decided, which the build refuses, a node
 * refuses too: alternatives or parts of one value that disagree on the name, an object that stays open beside it, and
 * a recursive type that holds one.
 */
class WriteOnlyMasksTest {
    private val type = ManifestFixtures.ORDER
    private val pan = mapOf(
        "type" to "string",
        "writeOnly" to true,
        "x-wow-sensitive" to mapOf("level" to "confidential"),
    )
    private val pin = mapOf("type" to "string", "writeOnly" to true)
    private val string = mapOf("type" to "string")

    private fun classOf(name: String, vararg properties: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to "object", "x-wow-class" to "shop.$name", "properties" to mapOf(*properties))

    private fun ref(name: String) = mapOf("\$ref" to Manifest.schemaRef(name))

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(
                        type.name,
                        state = StateManifest(Manifest.schemaRef("Wallet")),
                        commands = listOf(CommandManifest("Pay", schema = Manifest.schemaRef("Pay"))),
                        events = listOf(EventManifest("Paid", schema = Manifest.schemaRef("Paid"))),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Wallet" to classOf(
                "Wallet",
                "pan" to pan,
                "pin" to pin,
                "note" to string,
                "card" to ref("Card"),
                "cards" to mapOf("type" to "array", "items" to ref("Card")),
                "byKey" to mapOf("type" to "object", "additionalProperties" to ref("Card")),
            ),
            "Card" to classOf("Card", "cvv" to pan, "last4" to string),
            "Paid" to mapOf("type" to "object", "properties" to mapOf("pan" to pan, "sku" to string)),
            "Pay" to mapOf("type" to "object", "properties" to mapOf("pan" to pan, "note" to string)),
        ),
    )

    private val masks = PayloadMasks(manifest)

    private fun json(text: String): JsonNode = WowJson.mapper.readTree(text)

    private val stored = """{"pan":"4111111111111111","pin":"1234","note":"n",""" +
        """"card":{"cvv":"123","last4":"1111"},"cards":[{"cvv":"456","last4":"2222"}],""" +
        """"byKey":{"k":{"cvv":"789","last4":"3333"}}}"""
    private val answered = """{"note":"n","card":{"last4":"1111"},"cards":[{"last4":"2222"}],""" +
        """"byKey":{"k":{"last4":"3333"}}}"""

    @Test
    fun `a state read and a snapshot's record leave it out, sensitive or not, at any depth`() {
        masks.state(type, json(stored)).toString().assert().isEqualTo(answered)
        val schema = runBlocking { ManifestFixtures.schemaOf(ManifestQuerySchemaSource(manifest)) }
        val record = json("""{"state":$stored}""") as ObjectNode
        checkNotNull(SchemaMasker.create(schema)).mask(record)["state"].toString().assert().isEqualTo(answered)
        // Nor is it a query path, as before.
        checkNotNull(schema.root.properties["state"]).declaredNames.assert()
            .containsExactlyInAnyOrder("note", "card", "cards", "byKey")
    }

    @Test
    fun `an event's body and a scheduled command leave it out`() {
        masks.event(type, "Paid", 1, json("""{"pan":"4111111111111111","sku":"s"}""")).toString()
            .assert().isEqualTo("""{"sku":"s"}""")
        val schedule = json(
            """{"commandType":"${type.context}.${type.name}.Pay","command":{"pan":"4111111111111111","note":"n"}}""",
        )
        masks.event(type, Schedules.SCHEDULE_SET, 1, schedule)["command"].toString()
            .assert().isEqualTo("""{"note":"n"}""")
    }

    @Test
    fun `a writer's mask of a state and of an event's body leaves it out, and removes nothing else`() {
        val state = checkNotNull(masks.stateMaskOf(type, revealsDisplay = false))
        state(json(stored.replace("\"note\":\"n\"", "\"note\":\"n\",\"added\":1"))).toString().assert()
            .isEqualTo(answered.replace("\"note\":\"n\"", "\"note\":\"n\",\"added\":1"))
        val event = checkNotNull(masks.eventMaskOf(type, "Paid", revealsDisplay = false))
        event(json("""{"pan":"4111111111111111","sku":"s","added":1}""")).toString()
            .assert().isEqualTo("""{"sku":"s","added":1}""")
    }

    @Test
    fun `alternatives that agree on the name leave it out, whichever is stored`() {
        val written = classOf("A", "code" to pin, "a" to string)
        val choices = ManifestFixtures.stateManifest(
            mapOf(
                "both" to mapOf("oneOf" to listOf(written, classOf("B", "code" to pin, "b" to string))),
                "one" to mapOf("oneOf" to listOf(written, classOf("C", "c" to string))),
            ),
        )
        PayloadMasks(choices).state(type, json("""{"both":{"code":"k","b":"x"},"one":{"code":"r","a":"x"}}"""))
            .toString().assert().isEqualTo("""{"both":{"b":"x"},"one":{"a":"x"}}""")
    }

    @Test
    fun `a shape where the name's removal would not be decided is refused by the node, as the build refuses it`() {
        val written = classOf("A", "code" to pin, "a" to string)
        val readable = classOf("B", "code" to string)
        val node = classOf("Node", "next" to ref("Node"), "secret" to pin)
        mapOf(
            "alternatives" to mapOf("oneOf" to listOf(written, readable)),
            "parts" to mapOf("allOf" to listOf(written, readable)),
            "siblings" to (ref("B") + ("properties" to mapOf("code" to pin))),
            "an open object" to (written + ("additionalProperties" to true)),
            "an open alternative" to
                mapOf("oneOf" to listOf(written, mapOf("type" to "object", "additionalProperties" to string))),
            "a recursion" to ref("Node"),
        ).forEach { (shape, value) ->
            val extra = mapOf("B" to readable, "Node" to node)
            val shapes = ManifestFixtures.stateManifest(mapOf("value" to value), extra = extra)
            val name = if (shape == "a recursion") "secret" else "code"
            assertThrows<QuerySchemaConflictException> { PayloadMasks(shapes).state(type, json("{}")) }.message
                .assert().describedAs(shape).contains("write-only", name)
        }
    }
}
