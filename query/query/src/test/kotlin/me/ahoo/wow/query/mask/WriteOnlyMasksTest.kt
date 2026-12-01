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
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * A property a schema marks `writeOnly` is never answered nor published, sensitive or not (#7691): nothing reads it
 * back. A stored payload holds one in two ways, and each was answered and published raw, the build's walks and the
 * reader both passing over it:
 * - a schema the module declares marks `writeOnly` a property its class writes, so every state the node writes, and
 *   the one it publishes, holds it;
 * - a class made a written property `WRITE_ONLY` (`@JsonProperty(access = WRITE_ONLY)`, which the generator writes as
 *   `writeOnly`) after states and events that hold it were stored: a read of them, and a stream that publishes an
 *   event's body as stored (one an older node committed during the rolling upgrade, or a sink catching up), hold it.
 *
 * So a read leaves it out of a state, a snapshot's record, an event's body and a scheduled command, in a closed object
 * and in an open one, at any depth; and a writer's mask, which removes nothing else, leaves it out of a state and an
 * event's body.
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
                "card" to mapOf("\$ref" to Manifest.schemaRef("Card")),
                "extras" to classOf("Extras", "cvv" to pan, "code" to string) + ("additionalProperties" to true),
            ),
            "Card" to classOf("Card", "cvv" to pan, "last4" to string),
            "Paid" to mapOf("type" to "object", "properties" to mapOf("pan" to pan, "sku" to string)),
            "Pay" to mapOf("type" to "object", "properties" to mapOf("pan" to pan, "note" to string)),
        ),
    )

    private val masks = PayloadMasks(manifest)

    private fun json(text: String): JsonNode = WowJson.mapper.readTree(text)

    private val stored = """{"pan":"4111111111111111","pin":"1234","note":"n",""" +
        """"card":{"cvv":"123","last4":"1111"},"extras":{"cvv":"456","code":"c","more":1}}"""
    private val answered = """{"note":"n","card":{"last4":"1111"},"extras":{"code":"c","more":1}}"""

    @Test
    fun `a state read and a snapshot's record leave it out, sensitive or not, closed object or open, at any depth`() {
        masks.state(type, json(stored)).toString().assert().isEqualTo(answered)
        val schema = runBlocking { ManifestFixtures.schemaOf(ManifestQuerySchemaSource(manifest)) }
        val record = json("""{"state":$stored}""") as ObjectNode
        checkNotNull(SchemaMasker.create(schema)).mask(record)["state"].toString().assert().isEqualTo(answered)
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
    fun `the query schema holds a write-only name apart from the closed ones, and a union keeps a name one declares`() {
        val schema = runBlocking { ManifestFixtures.schemaOf(ManifestQuerySchemaSource(manifest)) }
        val wallet = checkNotNull(schema.root.properties["state"])
        wallet.writeOnlyNames.assert().containsExactly("pan", "pin")
        wallet.declaredNames.assert().containsExactlyInAnyOrder("note", "card", "extras")
        // An alternative that declares the name as a property keeps it; one that marks it write-only alone does not.
        val written = classOf("A", "code" to pin, "a" to string)
        val choices = ManifestFixtures.stateManifest(
            mapOf(
                "kept" to mapOf("oneOf" to listOf(written, classOf("B", "code" to string))),
                "removed" to mapOf("oneOf" to listOf(written, classOf("C", "c" to string))),
            ),
        )
        PayloadMasks(choices).state(type, json("""{"kept":{"code":"k","a":"x"},"removed":{"code":"r","a":"x"}}"""))
            .toString().assert().isEqualTo("""{"kept":{"code":"k","a":"x"},"removed":{"a":"x"}}""")
    }

    private fun classOf(name: String, vararg properties: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to "object", "x-wow-class" to "shop.$name", "properties" to mapOf(*properties))
}
