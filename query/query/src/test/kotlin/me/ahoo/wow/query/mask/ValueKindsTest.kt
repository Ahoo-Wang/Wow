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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode

/**
 * A value of another JSON kind than its schema admits is not answered (#7827), by a read or a writer: what "not
 * answered" is at each place, what "admits" is for each keyword, that it fails nothing where a read answered before
 * (a failure it already was stays one), and what an operator is told.
 */
class ValueKindsTest {
    private val type = ManifestFixtures.ORDER

    private fun json(text: String): JsonNode = WowJson.mapper.readTree(text)

    /** The masks of a state of [properties], with [extra] definitions. */
    private fun masksOf(properties: Map<String, Any?>, extra: Map<String, Any?> = emptyMap()) =
        PayloadMasks(ManifestFixtures.stateManifest(properties, extra))

    /** What a read and a writer answer of [stored]: the same text, asserted so. */
    private fun PayloadMasks.answered(stored: String, revealsDisplay: Boolean = false): String {
        val read = state(type, json(stored), revealsDisplay).toString()
        // A writer's mask answers null when it changes nothing: the writer writes what it was given.
        val written = (checkNotNull(stateMaskOf(type, revealsDisplay)).invoke(json(stored)) ?: json(stored)).toString()
        written.assert().describedAs("a writer's answer of $stored").isEqualTo(read)
        return read
    }

    @Test
    fun `a property is removed, an element is null in its place, a map's entry is removed`() {
        val masks = masksOf(
            mapOf(
                "note" to STRING,
                "codes" to mapOf("type" to "array", "items" to STRING),
                "byKey" to mapOf("type" to "object", "additionalProperties" to STRING),
                "pair" to mapOf("type" to "array", "prefixItems" to listOf(STRING, INTEGER), "items" to false),
            ),
        )
        masks.answered("""{"note":{"pin":"s"},"codes":["a",{"pin":"s"},"c"],"byKey":{"k":"v","x":["s"]}}""")
            .assert().isEqualTo("""{"codes":["a",null,"c"],"byKey":{"k":"v"}}""")
        // A tuple's elements keep their positions: each is admitted when any position admits it.
        masks.answered("""{"pair":["a",1,{"pin":"s"}]}""").assert().isEqualTo("""{"pair":["a",1,null]}""")
    }

    @Test
    fun `a payload's root of another kind is null, a state's, an event's body and a scheduled command alike`() {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    type.context,
                    aggregates = listOf(
                        AggregateManifest(
                            type.name,
                            state = StateManifest(Manifest.schemaRef("S")),
                            commands = listOf(CommandManifest("Remind", schema = Manifest.schemaRef("S"))),
                            events = listOf(EventManifest("Ordered", schema = Manifest.schemaRef("S"))),
                        ),
                    ),
                ),
            ),
            defs = mapOf("S" to mapOf("type" to "object", "properties" to mapOf("note" to STRING))),
        )
        val masks = PayloadMasks(manifest)
        masks.state(type, json("\"s3cr3t\"")).isNull.assert().isTrue()
        checkNotNull(
            masks.stateMaskOf(type, revealsDisplay = false)
        ).written(json("[\"s3cr3t\"]")).isNull.assert().isTrue()
        masks.event(type, "Ordered", 1, json("\"s3cr3t\"")).isNull.assert().isTrue()
        checkNotNull(
            masks.eventMaskOf(type, "Ordered", revealsDisplay = false)
        ).written(json("1")).isNull.assert().isTrue()
        val schedule = """{"commandType":"${type.context}.${type.name}.Remind","command":{"note":["s3cr3t"]}}"""
        masks.event(type, Schedules.SCHEDULE_SET, 1, json(schedule))["command"].toString().assert().isEqualTo("{}")
        checkNotNull(
            masks.eventMaskOf(type, Schedules.SCHEDULE_SET, revealsDisplay = false)
        ).written(json(schedule))["command"]
            .toString().assert().isEqualTo("{}")
    }

    @Test
    fun `a value is admitted by its type, a list of types, enum and const, a reference and any alternative`() {
        val masks = masksOf(
            mapOf(
                "count" to INTEGER,
                "price" to mapOf("type" to "number"),
                "either" to mapOf("type" to listOf("string", "integer")),
                "flag" to mapOf("type" to "boolean"),
                "kind" to mapOf("type" to "string", "enum" to listOf("A", "B")),
                "fixed" to mapOf("const" to 3),
                "line" to mapOf("\$ref" to Manifest.schemaRef("Line")),
                "slot" to mapOf("oneOf" to listOf(STRING, mapOf("\$ref" to Manifest.schemaRef("Line")))),
                "maybe" to mapOf("anyOf" to listOf(mapOf("type" to "null"), INTEGER)),
            ),
            extra = mapOf(
                "Line" to mapOf("type" to "object", "x-wow-class" to "shop.Line", "properties" to mapOf("qty" to INTEGER))
            ),
        )
        // `integer` and `number` are one JSON kind; a string outside an enum is still a string; a JSON null is admitted.
        val admitted = """{"count":1.5,"price":2,"either":"e","flag":true,"kind":"C","fixed":4,"line":{"qty":1},""" +
            """"slot":{"qty":2},"maybe":null}"""
        masks.answered(admitted).assert().isEqualTo(admitted)
        masks.answered(
            """{"either":1,"slot":"s","maybe":7}"""
        ).assert().isEqualTo("""{"either":1,"slot":"s","maybe":7}""")
        masks.answered(
            """{"count":"1","price":true,"either":false,"flag":"y","kind":1,"fixed":"3","line":"l","slot":[1],"maybe":"m"}""",
        ).assert().isEqualTo("{}")
        // A null where the schema states no null is no value either: it is answered as stored.
        masks.answered("""{"count":null,"line":null}""").assert().isEqualTo("""{"count":null,"line":null}""")
    }

    @Test
    fun `an open object holds its values to their schema, and a schema of no structure admits any value`() {
        val masks = masksOf(
            mapOf(
                "map" to mapOf("type" to "object", "additionalProperties" to mapOf("\$ref" to Manifest.schemaRef("Line"))),
                "open" to mapOf("type" to "object", "properties" to mapOf("code" to STRING), "additionalProperties" to true),
                "free" to mapOf("type" to "object"),
                "any" to emptyMap<String, Any?>(),
                "classOnly" to mapOf("x-wow-class" to "shop.Anything"),
                "described" to mapOf("description" to "whatever it is"),
            ),
            extra = mapOf(
                "Line" to mapOf("type" to "object", "x-wow-class" to "shop.Line", "properties" to mapOf("qty" to INTEGER))
            ),
        )
        masks.answered("""{"map":{"a":{"qty":1},"b":"s3cr3t"},"open":{"code":"c","x":[1]},"free":{"y":{"z":1}}}""")
            .assert().isEqualTo("""{"map":{"a":{"qty":1}},"open":{"code":"c","x":[1]},"free":{"y":{"z":1}}}""")
        masks.answered("""{"open":{"code":{"pin":"s"}},"free":"f"}""").assert().isEqualTo("""{"open":{}}""")
        val anything = """{"any":{"a":1},"classOnly":"x","described":[{"b":2}]}"""
        masks.answered(anything).assert().isEqualTo(anything)
    }

    @Test
    fun `where a mask lies at or below, the masker checks the kind, and fails as it always did`() {
        val masks = masksOf(
            mapOf(
                "phone" to SECRET,
                "card" to mapOf("type" to "object", "properties" to mapOf("number" to SECRET, "holder" to STRING)),
                "shown" to mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "display")),
                "cards" to mapOf("type" to "array", "items" to mapOf("type" to "object", "properties" to mapOf("number" to SECRET))),
                "wallet" to mapOf(
                    "type" to "array",
                    "items" to mapOf(
                        "type" to "object",
                        "properties" to mapOf("number" to SECRET, "cvv" to mapOf("type" to "string", "writeOnly" to true)),
                    ),
                ),
            ),
        )
        listOf(
            """{"phone":{"raw":"13812345678"}}""",
            """{"card":"4111"}""",
            """{"card":[{"number":"4111"}]}""",
            """{"cards":{"number":"4111"}}""",
            """{"wallet":{"cvv":"123"}}""",
            """{"card":[]}""",
            """{"cards":{}}""",
        ).forEach {
            assertThrows<QueryExecutionException>(it) { masks.state(type, json(it)) }
            assertThrows<QueryExecutionException>(
                it
            ) { checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).written(json(it)) }
        }
        // A value beside the masked one is held to its own schema.
        masks.answered("""{"card":{"number":"4111111111111111","holder":{"name":"A"}}}""")
            .assert().isEqualTo("""{"card":{"number":"****************"}}""")
        // A read that reveals DISPLAY values applies no DISPLAY mask, so the walk checks such a value's kind itself.
        assertThrows<QueryExecutionException> { masks.state(type, json("""{"shown":{"raw":"x"}}""")) }
        masks.answered("""{"shown":{"raw":"x"}}""", revealsDisplay = true).assert().isEqualTo("{}")
        masks.answered("""{"shown":"x"}""", revealsDisplay = true).assert().isEqualTo("""{"shown":"x"}""")
    }

    @Test
    fun `values of another kind are each left out, beside one another and below a write-only name`() {
        val many = (1..8).associate { "p$it" to STRING }
        val masks = masksOf(
            many + mapOf(
                "byKey" to mapOf("type" to "object", "additionalProperties" to STRING),
                "card" to mapOf("type" to "object", "properties" to mapOf("pin" to mapOf("type" to "string", "writeOnly" to true))),
            ),
        )
        // Fewer properties than the schema names, two of another kind; two map entries of another kind.
        masks.answered("""{"p1":1,"p2":"b","p3":[3],"byKey":{"a":"x","b":{"c":1},"d":[2]}}""")
            .assert().isEqualTo("""{"p2":"b","byKey":{"a":"x"}}""")
        // A scalar holds no write-only name: it is left out, where a container of another kind fails the read as it did.
        masks.answered("""{"card":"1234"}""").assert().isEqualTo("{}")
        masks.answered("""{"card":[]}""").assert().isEqualTo("{}")
        assertThrows<QueryExecutionException> { masks.state(type, json("""{"card":[{"pin":"1234"}]}""")) }
        assertThrows<QueryExecutionException> {
            checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).written(json("""{"card":[{"pin":"1234"}]}"""))
        }
    }

    @Test
    fun `a union admits what any alternative does, an open one's values held to their schema`() {
        val shelf = mapOf("type" to "object", "x-wow-class" to "shop.Shelf", "properties" to mapOf("row" to INTEGER))
        val masks = masksOf(
            mapOf(
                "slot" to mapOf("oneOf" to listOf(shelf, mapOf("type" to "object", "additionalProperties" to STRING))),
                "either" to mapOf(
                    "oneOf" to listOf(
                        mapOf("type" to "object", "x-wow-class" to "shop.A", "properties" to mapOf("code" to STRING)),
                        mapOf("type" to "object", "x-wow-class" to "shop.B", "properties" to mapOf("code" to emptyMap<String, Any?>())),
                    ),
                ),
            ),
        )
        // The map's values are strings, the shelf's row a number: each admitted by one alternative.
        masks.answered(
            """{"slot":{"row":1,"k":"v","j":{"x":1}}}"""
        ).assert().isEqualTo("""{"slot":{"row":1,"k":"v"}}""")
        masks.answered("""{"slot":{"row":"r"}}""").assert().isEqualTo("""{"slot":{"row":"r"}}""")
        // An alternative that names a property and says nothing of it admits any kind there.
        masks.answered("""{"either":{"code":{"x":1}}}""").assert().isEqualTo("""{"either":{"code":{"x":1}}}""")
    }

    @Test
    fun `a number admits the three strings Wow's JSON writes for a double that is no finite number, and no other`() {
        WowJson.mapper.writeValueAsString(listOf(Double.NaN, Double.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY))
            .assert().isEqualTo("""["NaN","Infinity","-Infinity"]""")
        val number = mapOf("type" to "number")
        val masks = masksOf(mapOf("r" to number, "s" to number, "t" to number))
        val written = """{"r":"NaN","s":"Infinity","t":"-Infinity"}"""
        masks.answered(written).assert().isEqualTo(written)
        masks.answered("""{"r":"nan","s":"1.5","t":"x"}""").assert().isEqualTo("{}")
    }

    @Test
    fun `an object schema that allows no property is closed, and holds none`() {
        val masks = masksOf(mapOf("none" to mapOf("type" to "object", "additionalProperties" to false)))
        masks.answered("""{"none":{"x":"s3cr3t"}}""").assert().isEqualTo("""{"none":{}}""")
    }

    @Test
    fun `a snapshot record's payload of another kind is null, as the payload's own mask answers it`() {
        val schema = PayloadSchemaCompiler.compile(
            mapOf("S" to mapOf("type" to "object", "properties" to mapOf("note" to STRING))),
            type.context,
            Manifest.schemaRef("S"),
            me.ahoo.wow.query.schema.MaskStrategyResolver.NONE,
        )
        val record = json("""{"state":"s3cr3t"}""") as tools.jackson.databind.node.ObjectNode
        checkNotNull(SchemaMasker.create(schema)).mask(record).toString().assert().isEqualTo("""{"state":null}""")
    }

    @Test
    fun `a value is told once per schema and path, a writer's undeclared names too, a read's not, and no value`() {
        val masks =
            masksOf(
                mapOf("note" to STRING, "line" to mapOf("type" to "object", "properties" to mapOf("qty" to INTEGER)))
            )
        val lines = logged {
            repeat(3) {
                masks.state(type, json("""{"note":{"pin":"s3cr3t-1"},"line":{"qty":1,"pin":"s3cr3t-2"}}"""))
                checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).written(
                    json("""{"note":["s3cr3t-3"],"line":{"qty":1,"pin":"s3cr3t-4"}}"""),
                )
            }
        }
        lines.map { it.level }.distinct().assert().containsExactly(Level.WARN)
        lines.map { it.formattedMessage }.assert().hasSize(2)
            .anySatisfy {
                it.assert().contains("the payload of #/\$defs/State in shop", "the value at [note]", "JSON kind")
            }
            .anySatisfy { it.assert().contains("as it is published", "the object at [line]", "does not declare") }
            .allSatisfy { it.assert().doesNotContain("s3cr3t", "pin") }
    }

    @Test
    fun `a path is told within its payload, its root by name, and a model's path as the model names it`() {
        val payload = Drops("the payload", writer = true, within = "state")
        val model = Drops("the snapshot model of shop.order", writer = false)
        val lines = logged {
            payload.kind("state")
            payload.kind("state.card.number")
            payload.undeclared("state[]")
            payload.kind("state{}")
            model.kind("state.card")
            model.kind("")
        }.map { it.formattedMessage }
        lines.assert().hasSize(6)
        lines[0].assert().contains("the value at its root")
        lines[1].assert().contains("the value at [card.number]")
        lines[2].assert().contains("the object at [[]]")
        lines[3].assert().contains("the value at [{}]")
        lines[4].assert().contains("the snapshot model of shop.order", "the value at [state.card]")
        lines[5].assert().contains("the value at its root")
    }

    /** The WARN lines of the masks while [block] runs. */
    private fun logged(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(Drops::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return try {
            block()
            synchronized(appender) { appender.list.toList() }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    private companion object {
        val STRING = mapOf("type" to "string")
        val INTEGER = mapOf("type" to "integer")
        val SECRET = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
    }
}
