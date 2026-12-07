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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * A schedule's event, `wow.schedule.ScheduleSet`, holds the body of the command it will send: masked as a body of its
 * command type is (#7066), by its schema in the node's Manifest or, for a command of another context, in a peer's
 * contract, and masked whole when none of them has its schema (D485 ⑩), wherever the event is read
 * ([PayloadMasks.event]: a state trace, an events query) or published ([PayloadMasks.eventMaskOf]: the state topic).
 */
class ScheduledCommandMasksTest {
    private fun sensitive(level: String) = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "phone" to mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to level)),
            "note" to mapOf("type" to "string"),
        ),
    )

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = ManifestFixtures.ORDER.context,
                aggregates = listOf(
                    AggregateManifest(
                        name = ManifestFixtures.ORDER.name,
                        state = StateManifest(Manifest.schemaRef(ManifestFixtures.ORDER_STATE)),
                        commands = listOf(
                            CommandManifest(
                                "RemindBuyer",
                                aliases = listOf("Nudge", "shop.order.Poke", "Ping"),
                                schema = Manifest.schemaRef("RemindBuyer"),
                            ),
                            CommandManifest("TextBuyer", schema = Manifest.schemaRef("TextBuyer")),
                            CommandManifest("Ghost", schema = Manifest.schemaRef("Missing")),
                            CommandManifest("Loose", schema = "Loose"),
                            CommandManifest("Quiet", schema = Manifest.schemaRef("Quiet")),
                        ),
                    ),
                ),
            ),
        ),
        defs = ManifestFixtures.ORDER_DEFS + mapOf(
            "RemindBuyer" to sensitive("confidential"),
            "TextBuyer" to sensitive("display"),
            "Loose" to sensitive("confidential"),
            "Quiet" to mapOf(
                "type" to "object",
                "properties" to mapOf("phone" to mapOf("type" to "string"), "note" to mapOf("type" to "string")),
            ),
        ),
    )

    /** The contract of a peer context the node schedules commands to. */
    private val peer = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "notice",
                aggregates = listOf(
                    AggregateManifest(
                        name = "letter",
                        state = StateManifest(Manifest.schemaRef("Letter")),
                        commands = listOf(
                            CommandManifest("SendLetter", schema = Manifest.schemaRef("SendLetter")),
                            CommandManifest("TextRecipient", schema = Manifest.schemaRef("TextRecipient")),
                            // Listed without its definition, as a contract may list a command.
                            CommandManifest("Forget", schema = Manifest.schemaRef("Forget")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Letter" to mapOf("type" to "object"),
            "SendLetter" to sensitive("confidential"),
            "TextRecipient" to sensitive("display"),
        ),
    )

    private val masks = PayloadMasks(manifest, ManifestFixtures.STRATEGIES, listOf(peer))

    /** A schedule's event of a command of [commandType] to [target], its body holding [added] beside its properties. */
    private fun scheduleSet(
        commandType: String,
        target: AggregateType = ManifestFixtures.ORDER,
        added: String = "",
    ): JsonNode =
        WowJson.mapper.readTree(
            """
            {"key":"remind","rule":{"type":"after","millis":60000},
             "target":{"context":"${target.context}","aggregate":"${target.name}","tenantId":"t","id":"o-1"},
             "commandType":"$commandType","command":{"phone":"13812345678","note":"call"$added}}
            """.trimIndent(),
        )

    private fun read(body: JsonNode, revealsDisplay: Boolean = false): JsonNode =
        masks.event(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, 1, body, revealsDisplay)["command"]

    @Test
    fun `the command a schedule holds is masked as its command's schema says, on a read`() {
        val command = read(scheduleSet("shop.order.RemindBuyer"))
        command["phone"].asString().assert().isNotEqualTo("13812345678")
        command["note"].asString().assert().isEqualTo("call")
    }

    @Test
    fun `the command a schedule holds is masked where it is published`() {
        val mask = masks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, revealsDisplay = false)
        checkNotNull(mask).written(scheduleSet("shop.order.RemindBuyer"))["command"]["phone"].asString().assert()
            .isNotEqualTo("13812345678")
    }

    @Test
    fun `an older node publishes a command a newer one scheduled with only what its own schema declares (#7403)`() {
        // A newer version added a @Sensitive card to the command, its own and a peer's: this node's schemas do not
        // declare it, and a command has no revision that would keep an older node from publishing it.
        val card = ""","card":"4111111111111111""""
        val peer = AggregateType("notice", "letter")
        listOf(false, true).forEach { revealsDisplay ->
            val mask = masks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, revealsDisplay)
            val published = checkNotNull(mask)
            listOf(
                scheduleSet("shop.order.TextBuyer", added = card),
                scheduleSet("shop.order.Nudge", added = card),
                scheduleSet("notice.letter.SendLetter", peer, added = card),
            ).forEach { body ->
                val command = published.written(body)["command"]
                command.has("card").assert().isFalse()
                command["note"].asString().assert().isEqualTo("call")
                command.properties().map { it.key }.assert().containsExactly("phone", "note")
            }
        }
    }

    @Test
    fun `a command of another context is masked by its peer's contract`() {
        val command = read(scheduleSet("notice.letter.SendLetter", AggregateType("notice", "letter")))
        command["phone"].asString().assert().isNotEqualTo("13812345678")
    }

    @Test
    fun `a command recorded under a former name is masked as the command it names`() {
        read(scheduleSet("shop.order.Nudge"))["phone"].asString().assert().isNotEqualTo("13812345678")
        // A former name the Manifest lists in full, and one recorded without its context and aggregate.
        read(scheduleSet("shop.order.Poke"))["phone"].asString().assert().isNotEqualTo("13812345678")
        read(scheduleSet("Ping"))["phone"].asString().assert().isNotEqualTo("13812345678")
    }

    @Test
    fun `a read that reveals DISPLAY values masks the CONFIDENTIAL ones of a scheduled command alone`() {
        read(scheduleSet("shop.order.TextBuyer"), revealsDisplay = true)["phone"].asString().assert()
            .isEqualTo("13812345678")
        read(scheduleSet("shop.order.TextBuyer"))["phone"].asString().assert().isNotEqualTo("13812345678")
        read(scheduleSet("shop.order.RemindBuyer"), revealsDisplay = true)["phone"].asString().assert()
            .isNotEqualTo("13812345678")
    }

    @Test
    fun `a command the node has no schema for is masked whole, never left raw (D485)`() {
        // A type no Manifest names, and one named without its context and aggregate.
        listOf("shop.order.Unknown", "RemindBuyer").forEach { type ->
            read(scheduleSet(type)).isNull.assert().isTrue()
            read(scheduleSet(type), revealsDisplay = true).isNull.assert().isTrue()
            val published = masks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, revealsDisplay = false)!!
            published.written(scheduleSet(type))["command"].isNull.assert().isTrue()
        }
        // A command that is not an object, or of a type that is not a name, or none.
        val scalar = WowJson.mapper.readTree("""{"commandType":"shop.order.RemindBuyer","command":"13812345678"}""")
        masks.event(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, 1, scalar)["command"].isNull.assert().isTrue()
        val numbered = WowJson.mapper.readTree("""{"commandType":7,"command":{"phone":"13812345678"}}""")
        masks.event(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, 1, numbered)["command"].isNull.assert().isTrue()
        val unnamed = WowJson.mapper.readTree("""{"key":"k","command":{"phone":"13812345678"}}""")
        masks.event(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, 1, unnamed)["command"].isNull.assert().isTrue()
        // A schedule's event that is not an object is masked whole too.
        val text = WowJson.mapper.readTree("\"13812345678\"")
        masks.event(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, 1, text).isNull.assert().isTrue()
    }

    @Test
    fun `a command whose schema the node does not hold is masked whole, whoever names its type (#7666)`() {
        val peer = AggregateType("notice", "letter")
        val published = checkNotNull(masks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, false))
        listOf(
            // Its reference names a schema `$defs` lacks; its schema is no reference into `$defs`; a peer's contract
            // lists it without its definition.
            { scheduleSet("shop.order.Ghost") },
            { scheduleSet("shop.order.Loose") },
            { scheduleSet("notice.letter.Forget", peer) },
        ).forEach { body ->
            read(body()).isNull.assert().isTrue()
            read(body(), revealsDisplay = true).isNull.assert().isTrue()
            published.written(body())["command"].isNull.assert().isTrue()
            masks.heldFields(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, body()).masked.assert().isEmpty()
        }
    }

    @Test
    fun `a command whose schema masks nothing is answered with what its schema declares`() {
        val extra = ""","extra":"x""""
        val published = checkNotNull(masks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, false))
        val answered = listOf(
            read(scheduleSet("shop.order.Quiet", added = extra)),
            published.written(scheduleSet("shop.order.Quiet", added = extra))["command"],
        )
        answered.forEach { command ->
            command["phone"].asString().assert().isEqualTo("13812345678")
            command.properties().map { it.key }.assert().containsExactly("phone", "note")
        }
    }

    @Test
    fun `a command a Manifest lists without its definition is masked by the next one that names it and holds it`() {
        // A contract of the same aggregate names `Ghost` as a former name of its `Phantom`, and holds its schema.
        val former = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = ManifestFixtures.ORDER.context,
                    aggregates = listOf(
                        AggregateManifest(
                            name = ManifestFixtures.ORDER.name,
                            state = StateManifest(Manifest.schemaRef("FormerState")),
                            commands = listOf(
                                CommandManifest(
                                    "Phantom",
                                    aliases = listOf("Ghost"),
                                    schema = Manifest.schemaRef("Phantom"),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf("FormerState" to mapOf("type" to "object"), "Phantom" to sensitive("confidential")),
        )
        val masks = PayloadMasks(manifest, ManifestFixtures.STRATEGIES, listOf(former, peer))
        val command = masks.event(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, 1, scheduleSet("shop.order.Ghost"))
        command["command"]["phone"].asString().assert().isNotEqualTo("13812345678")
        command["command"]["note"].asString().assert().isEqualTo("call")
    }

    @Test
    fun `a command of Wow's own types is masked whole, and the command it holds with it`() {
        // A schedule of a schedule: the outer command's `command` is a free object that would answer the inner raw.
        val inner = ""","command":{"phone":"13812345678"}"""
        val published = checkNotNull(masks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, false))
        listOf("wow.schedule.SetSchedule", "wow.lifecycle.TransferOwner").forEach { type ->
            read(scheduleSet(type, added = inner)).isNull.assert().isTrue()
            published.written(scheduleSet(type, added = inner))["command"].isNull.assert().isTrue()
        }
    }

    @Test
    fun `a schedule without a command is left as it is`() {
        val noCommand = WowJson.mapper.readTree("""{"key":"k","commandType":"shop.order.RemindBuyer"}""")
        masks.event(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, 1, noCommand).assert().isEqualTo(noCommand)
    }

    @Test
    fun `a reveal covers only the revealing context's own scheduled commands, not another context's (#7830)`() {
        val notice = AggregateType("notice", "letter")
        val published =
            checkNotNull(masks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, revealsDisplay = true))
        // Own context's DISPLAY command is still revealed on both read and published stream.
        read(scheduleSet("shop.order.TextBuyer"), revealsDisplay = true)["phone"].asString().assert()
            .isEqualTo("13812345678")
        published.written(scheduleSet("shop.order.TextBuyer"))["command"]["phone"].asString().assert()
            .isEqualTo("13812345678")
        // A peer contract's DISPLAY command stays masked on both read and published stream.
        read(scheduleSet("notice.letter.TextRecipient", notice), revealsDisplay = true)["phone"].asString().assert()
            .isNotEqualTo("13812345678")
        published.written(scheduleSet("notice.letter.TextRecipient", notice))["command"]["phone"].asString().assert()
            .isNotEqualTo("13812345678")

        // Another context hosted in the same service (source == 0, context != shop) also stays masked for shop's reveal.
        val billing = AggregateType("billing", "payment")
        val multiContext = Manifest(
            contexts = manifest.contexts + ContextManifest(
                name = billing.context,
                aggregates = listOf(
                    AggregateManifest(
                        name = billing.name,
                        state = StateManifest(Manifest.schemaRef("Payment")),
                        commands = listOf(CommandManifest("Charge", schema = Manifest.schemaRef("Charge"))),
                    ),
                ),
            ),
            defs = manifest.defs + mapOf("Payment" to mapOf("type" to "object"), "Charge" to sensitive("display")),
        )
        val serviceMasks = PayloadMasks(multiContext, ManifestFixtures.STRATEGIES)
        val charge = scheduleSet("billing.payment.Charge", billing)
        serviceMasks.event(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, 1, charge.deepCopy(), revealsDisplay = true)
            .get("command")["phone"].asString().assert().isNotEqualTo("13812345678")
        checkNotNull(serviceMasks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, revealsDisplay = true))
            .written(charge.deepCopy())["command"]["phone"].asString().assert().isNotEqualTo("13812345678")
        // Billing's own reveal still reveals billing's own DISPLAY command.
        serviceMasks.event(billing, Schedules.SCHEDULE_SET, 1, charge.deepCopy(), revealsDisplay = true)
            .get("command")["phone"].asString().assert().isEqualTo("13812345678")
    }
}
