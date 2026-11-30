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
                            CommandManifest("UnlockBuyer", schema = Manifest.schemaRef("UnlockBuyer")),
                            CommandManifest("OpenBuyer", schema = Manifest.schemaRef("OpenNote")),
                            CommandManifest("PayBuyer", schema = Manifest.schemaRef("Payment")),
                            CommandManifest("TreeBuyer", schema = Manifest.schemaRef("Node")),
                            CommandManifest("GroveBuyer", schema = Manifest.schemaRef("Grove")),
                            CommandManifest("EitherBuyer", schema = Manifest.schemaRef("Either")),
                            CommandManifest("BranchBuyer", schema = Manifest.schemaRef("Branch")),
                            CommandManifest("TwigBuyer", schema = Manifest.schemaRef("Twig")),
                            CommandManifest("SprigBuyer", schema = Manifest.schemaRef("Sprig")),
                            CommandManifest("Ghost", schema = Manifest.schemaRef("Missing")),
                        ),
                    ),
                ),
            ),
        ),
        defs = ManifestFixtures.ORDER_DEFS + mapOf(
            "RemindBuyer" to sensitive("confidential"),
            "TextBuyer" to sensitive("display"),
            "UnlockBuyer" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "note" to mapOf("type" to "string"),
                    "pin" to mapOf("type" to "string", "writeOnly" to true),
                    "card" to mapOf(
                        "type" to "string",
                        "writeOnly" to true,
                        "x-wow-sensitive" to mapOf("level" to "confidential"),
                    ),
                ),
            ),
            // An open object: a class with a @JsonAnyGetter, whose schema allows any other property.
            "OpenNote" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "note" to STRING,
                    "pin" to WRITE_ONLY,
                    "tags" to mapOf("type" to "array", "items" to STRING),
                ),
                "additionalProperties" to true,
            ),
            // A union: one subtype's pin is write-only, the other's, listed first, an ordinary property.
            "Payment" to mapOf("oneOf" to listOf(ref("WalletPay"), ref("CardPay"))),
            "CardPay" to mapOf("type" to "object", "properties" to mapOf("number" to STRING, "pin" to WRITE_ONLY)),
            "WalletPay" to mapOf("type" to "object", "properties" to mapOf("id" to STRING, "pin" to STRING)),
            // A recursive type: a write-only value at every level, below its reference from the second down.
            "Node" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "name" to STRING,
                    "pin" to WRITE_ONLY,
                    "children" to mapOf("type" to "array", "items" to ref("Node")),
                ),
            ),
            // The recursion below a map's values, in a union's alternative, and below a reference to the type that
            // holds the write-only value; through `allOf`, its reference first and its reference last.
            "Grove" to mapOf(
                "type" to "object",
                "properties" to mapOf("nodes" to mapOf("type" to "object", "additionalProperties" to ref("Node"))),
            ),
            "Either" to mapOf("oneOf" to listOf(ref("CardPay"), ref("Node"))),
            "Branch" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "leaf" to ref("Leaf"),
                    "children" to mapOf("type" to "array", "items" to ref("Branch")),
                ),
            ),
            "Leaf" to mapOf("type" to "object", "properties" to mapOf("label" to STRING, "pin" to WRITE_ONLY)),
            "Twig" to twig("Twig", referenceFirst = true),
            "Sprig" to twig("Sprig", referenceFirst = false),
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
                        commands = listOf(CommandManifest("SendLetter", schema = Manifest.schemaRef("SendLetter"))),
                    ),
                ),
            ),
        ),
        defs = mapOf("Letter" to mapOf("type" to "object"), "SendLetter" to sensitive("confidential")),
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

    /** A schedule's event of a command of [commandType] whose body is [command]. */
    private fun scheduled(commandType: String, command: String): JsonNode =
        WowJson.mapper.readTree("""{"key":"k","commandType":"$commandType","command":$command}""")

    /** The command of [body] as a read answers it and as a writer publishes it, `DISPLAY` revealed or not. */
    private fun answers(body: () -> JsonNode): List<JsonNode> = listOf(false, true).flatMap { revealsDisplay ->
        val published = checkNotNull(masks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, revealsDisplay))
        listOf(read(body(), revealsDisplay), published(body())["command"])
    }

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
        checkNotNull(mask)(scheduleSet("shop.order.RemindBuyer"))["command"]["phone"].asString().assert()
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
                val command = published(body)["command"]
                command.has("card").assert().isFalse()
                command["note"].asString().assert().isEqualTo("call")
                command.properties().map { it.key }.assert().containsExactly("phone", "note")
            }
        }
    }

    @Test
    fun `a scheduled command answers no write-only property, sensitive or not, on a read or where it is published`() {
        // A client sent them, and the command stores them, its timer sending them when it is due: never in a response.
        fun body() = WowJson.mapper.readTree(
            """{"key":"unlock","commandType":"shop.order.UnlockBuyer",""" +
                """"command":{"note":"call","pin":"1234","card":"4111111111111111"}}""",
        )
        listOf(false, true).forEach { revealsDisplay ->
            val published =
                checkNotNull(masks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, revealsDisplay))
            listOf(read(body(), revealsDisplay), published(body())["command"]).forEach { command ->
                command.properties().map { it.key }.assert().containsExactly("note")
            }
        }
    }

    @Test
    fun `a scheduled command answers no write-only property of an open object, nor of any alternative of a union`() {
        answers { scheduled("shop.order.OpenBuyer", """{"note":"call","pin":"1234","tags":["a"],"extra":"x"}""") }
            .forEach { it.properties().map { property -> property.key }.assert().containsExactly(
                "note",
                "tags",
                "extra"
            ) }
        // A name any alternative marks write-only is removed, whichever alternative the value is.
        answers { scheduled("shop.order.PayBuyer", """{"number":"4111","pin":"1234"}""") }.forEach {
            it.properties().map { property -> property.key }.assert().containsExactly("number")
        }
        answers { scheduled("shop.order.PayBuyer", """{"id":"w-1","pin":"1234"}""") }.forEach {
            it.properties().map { property -> property.key }.assert().containsExactly("id")
        }
    }

    @Test
    fun `a scheduled command with a write-only value below a recursive reference is answered as nothing`() {
        // No walk reaches below the reference: the command is answered as one without a schema is, never raw.
        val tree = """{"name":"root","pin":"1","children":[{"name":"leaf","pin":"2","children":[]}]}"""
        listOf("TreeBuyer", "GroveBuyer", "EitherBuyer", "BranchBuyer", "TwigBuyer", "SprigBuyer").forEach { type ->
            answers { scheduled("shop.order.$type", tree) }.forEach { it.isNull.assert().describedAs(type).isTrue() }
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
            published(scheduleSet(type))["command"].isNull.assert().isTrue()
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
    fun `a command whose schema is not carried is masked whole, and a schedule without a command left as it is`() {
        // The node cannot tell what in the command is write-only or sensitive: answered as nothing, never raw.
        answers { scheduleSet("shop.order.Ghost") }.forEach { it.isNull.assert().isTrue() }
        val noCommand = WowJson.mapper.readTree("""{"key":"k","commandType":"shop.order.RemindBuyer"}""")
        masks.event(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, 1, noCommand).assert().isEqualTo(noCommand)
    }

    private companion object {
        val STRING = mapOf("type" to "string")
        val WRITE_ONLY = mapOf("type" to "string", "writeOnly" to true)

        fun ref(key: String): Map<String, String> = mapOf("\$ref" to Manifest.schemaRef(key))

        /** A recursive type whose children are read through `allOf` of its reference and a description. */
        fun twig(key: String, referenceFirst: Boolean): Map<String, Any> {
            val parts = listOf(ref(key), mapOf("description" to "a $key"))
            val children = mapOf("allOf" to if (referenceFirst) parts else parts.reversed())
            return mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "name" to STRING,
                    "pin" to WRITE_ONLY,
                    "children" to mapOf("type" to "array", "items" to children),
                ),
            )
        }
    }
}
