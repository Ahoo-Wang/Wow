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

package me.ahoo.wow.migrate

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import org.bson.BsonUndefined
import org.bson.Document
import org.bson.types.Decimal128
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.util.Date

class NineXStreamTest {
    @Test
    fun `a 9x stream reads as the 9x serializer wrote it`() {
        val stream = NineXExample.stream("order-stream-v1.json")
        stream.id.assert().isEqualTo("0VY3Gwb94OmV00H")
        stream.aggregate.assert().isEqualTo(NineXAggregate("example-service", "order"))
        stream.aggregate.toString().assert().isEqualTo("example-service.order")
        stream.aggregateId.assert().isEqualTo(NineXAggregateId("0VY3GwaK4OmV00E", "(0)"))
        stream.aggregateId.toString().assert().isEqualTo("(0)/0VY3GwaK4OmV00E")
        stream.ownerId.assert().isEqualTo("customer-1")
        stream.spaceId.assert().isEmpty()
        stream.version.assert().isEqualTo(1)
        stream.commandName.assert().isEqualTo("create_order")
        stream.events.single().name.assert().isEqualTo("order_created")
        stream.events.single().revision.assert().isEqualTo("0.0.1")
        stream.events.single().body.get("items").get(0).get("price").decimalValue().toPlainString()
            .assert().isEqualTo("12.50")
        stream.createTime.assert().isEqualTo(1792004186903)
    }

    @Test
    fun `a MongoDB document reads by its _id, and defaults what 9x left out`() {
        val stream = NineXStream.parse(
            """
            {"_id":"s1","contextName":"c","aggregateName":"a","aggregateId":"i","tenantId":"t","commandId":"cmd",
             "version":2,"createTime":5,"header":{"upstream_name":" "},"body":[{"name":"e","body":{"x":1}},{"name":"f"}]}
            """.trimIndent(),
        )
        stream.id.assert().isEqualTo("s1")
        stream.ownerId.assert().isEmpty()
        stream.requestId.assert().isEmpty()
        stream.commandName.assert().isNull()
        stream.events.map { it.revision }.assert().containsExactly("0.0.1", "0.0.1")
        stream.events[1].body.isObject.assert().isTrue()
        stream.events[0].id.assert().isEmpty()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"id":"s","aggregateName":"a","aggregateId":"i","tenantId":"t","commandId":"c","version":1,"createTime":1,"body":[{"name":"e"}]}""",
            """{"id":"s","contextName":"c","aggregateName":"a","aggregateId":"i","tenantId":"t","commandId":"c","createTime":1,"body":[{"name":"e"}]}""",
            """{"id":"s","contextName":"c","aggregateName":"a","aggregateId":"i","tenantId":"t","commandId":"c","version":1,"body":[{"name":"e"}]}""",
            """{"id":"s","contextName":"c","aggregateName":"a","aggregateId":"i","tenantId":"t","commandId":"c","version":1,"createTime":1,"body":[]}""",
            """{"id":"s","contextName":"c","aggregateName":"a","aggregateId":"i","tenantId":"t","commandId":"c","version":1,"createTime":1,"body":[{}]}""",
            """{"contextName":"c"}""",
        ],
    )
    fun `a stream missing what the import needs fails naming it`(text: String) {
        assertThrows<MigrationException> { NineXStream.parse(text) }
    }

    /** Read as missing, an owner, a space or a request id would be lost, and a revision taken for 9.x's default (#10410). */
    @ParameterizedTest
    @ValueSource(strings = ["aggregateId", "tenantId", "ownerId", "spaceId", "requestId", "revision", "header app_id"])
    fun `a field the stream may lack is refused by its name when it holds no text`(field: String) {
        fun stream(value: String): String {
            fun at(name: String) = if (name == field) "\"${name.removePrefix("header ")}\":$value," else ""
            val names = listOf("aggregateId", "tenantId", "ownerId", "spaceId", "requestId")
            val fields = names.joinToString("", transform = ::at)
            return """{"id":"s","contextName":"c","aggregateName":"a",$fields"commandId":"c","version":1,"createTime":1,""" +
                """"header":{${at("header app_id")}"x":7},"body":[{${at("revision")}"name":"e"}]}"""
        }
        val named = if (field == "revision") "An event of 9.x stream s" else "9.x stream s"
        val shown = if (field.startsWith("header")) "(OBJECT)" else """{"a":1}"""
        assertThrows<MigrationException> { NineXStream.parse(stream("""{"a":1}""")) }.message.assert().isEqualTo(
            "$named has $field $shown, which is no text, as 9.x writes it; correct it in the 9.x store, or exclude " +
                "the instance.",
        )
        // A null is none, and a header's number its text, as they always read.
        NineXStream.parse(stream("null")).header["x"].assert().isEqualTo("7")
    }

    /** #10589: a header that is no JSON object is refused by name instead of reading as empty headers. */
    @ParameterizedTest
    @ValueSource(strings = ["\"bad\"", "7", "true", "[1]"])
    fun `a stream whose header is no object is refused by its name`(header: String) {
        assertThrows<MigrationException> { streamWith(header) }.message.assert().isEqualTo(
            "9.x stream s1 has header (${WowJson.mapper.readTree(header).nodeType}), which is no object, as 9.x " +
                "writes it; correct it in the 9.x store, or exclude the instance.",
        )
    }

    @Test
    fun `a stream whose header is null or absent reads as no headers`() {
        streamWith("null").header.assert().isEmpty()
        NineXStream.parse(
            """{"_id":"s1","contextName":"c","aggregateName":"a","aggregateId":"i","tenantId":"t","commandId":"cmd",
                "version":1,"createTime":5,"body":[{"name":"e"}]}""",
        ).header.assert().isEmpty()
    }

    @Test
    fun `a stream without an aggregate id should read as one of the empty id, which V10 refuses`() {
        val stream = """{"id":"s","contextName":"c","aggregateName":"a","tenantId":"t","commandId":"c","version":1,""" +
            """"createTime":1,"body":[{"name":"e"}]}"""
        NineXStream.parse(stream).aggregateId.assert().isEqualTo(NineXAggregateId("", "t"))
        NineXStream.parse(stream.replace(""""tenantId":"t",""", "")).aggregateId.assert()
            .isEqualTo(NineXAggregateId("", ""))
        RefusedIds.tenantsText(listOf("t2", " ", "t1", "t2")).assert().isEqualTo("[(blank), t1, t2]")
        NineXStream.parse(stream.replace(""""tenantId"""", """"aggregateId":" ","tenantId"""")).aggregateId.id
            .assert().isEqualTo(" ")
        listOf("", " ", AggregateRef.UNASSIGNED, "o-1").map(RefusedIds::reasonOf).assert().containsExactly(
            "empty",
            "blank",
            "the id V10 gives a ref admission has not given one yet",
            null,
        )
        // Every id admission refuses, by its own reason, shown with its control characters escaped.
        mapOf(
            "a\u0000b" to "The aggregate id holds a control character (\\u0000 to \\u001f, \\u007f to \\u009f), " +
                "which not every store keeps",
            " o-1" to "The aggregate id ' o-1' begins or ends with white space, which a reader would not see",
            "o-1\u0000\n" to "The aggregate id 'o-1\\u0000\\u000a' begins or ends with white space, which a reader " +
                "would not see",
            ".." to "The aggregate id '..' is a relative path segment, which a proxy may resolve away",
            "o".repeat(257) to "The aggregate id is at most 256 characters; this one has 257",
        ).forEach { (id, reason) -> RefusedIds.reasonOf(id).assert().describedAs(id).isEqualTo(reason) }
        listOf("a.b", "...", "a b", "o".repeat(256)).map(RefusedIds::reasonOf).assert().containsOnlyNulls()
        RefusedIds.quoted("a\u0001b\u0085").assert().isEqualTo("\"a\\u0001b\\u0085\"")
        // White space but the plain one is shown escaped too: a line separator would break the report's line.
        RefusedIds.reasonOf("o-1\u2028").assert()
            .isEqualTo("The aggregate id 'o-1\\u2028' begins or ends with white space, which a reader would not see")
        RefusedIds.quoted("o 1\u00a0").assert().isEqualTo("\"o 1\\u00a0\"")
        WowJson.mapper.readValue(RefusedIds.quoted("o-1\u3000"), String::class.java).assert().isEqualTo("o-1\u3000")
        RefusedIds.nameOf("").assert().isEqualTo(RefusedIds.EMPTY)
        RefusedIds.nameOf("o-1").assert().isEqualTo("o-1")
        RefusedIds.idOf(RefusedIds.EMPTY).assert().isEmpty()
        RefusedIds.idOf("o-1").assert().isEqualTo("o-1")
        RefusedIds.quoted("a\tb").assert().isEqualTo("\"a\\tb\"")
    }

    @Test
    fun `each id has a name of its own in the map, which reads back as that id`() {
        // V10 takes the id that is the empty one's name.
        RefusedIds.reasonOf(RefusedIds.EMPTY).assert().isNull()
        val names = mapOf(
            "" to "(empty)",
            "(empty)" to "\\(empty)",
            "\\(empty)" to "\\\\(empty)",
            "\\\\(empty)" to "\\\\\\(empty)",
            "o-1" to "o-1",
            "\\o-1" to "\\o-1",
            "(empty)\\" to "(empty)\\",
            " " to " ",
        )
        names.forEach { (id, name) ->
            RefusedIds.nameOf(id).assert().describedAs("the name of \"$id\"").isEqualTo(name)
            RefusedIds.idOf(name).assert().describedAs("the id named \"$name\"").isEqualTo(id)
        }
        names.values.assert().doesNotHaveDuplicates()
        // As a person copies it into the map, a JSON string.
        RefusedIds.quoted(RefusedIds.nameOf("(empty)")).assert().isEqualTo("\"\\\\(empty)\"")
    }

    @Test
    fun `an event's text and its stream's leave the body out (#7658)`() {
        val event = NineXEvent("e-1", "locked", "0.0.1", WowJson.mapper.readTree("""{"pin":"1234"}"""))
        event.toString().assert().isEqualTo("NineXEvent(id=e-1, name=locked, revision=0.0.1)")
        val stream = NineXStream(
            "s-1", NineXAggregate("c", "a"), NineXAggregateId("o-1", "t"), "", "", "c-1", "r-1", 1, emptyMap(),
            listOf(event), 7,
        )
        stream.toString().assert().doesNotContain("1234")
        NineXInstance(stream.aggregateId, listOf(stream), true).toString().assert().doesNotContain("1234")
        // Equal by its body still: the text alone changed.
        event.assert().isNotEqualTo(event.copy(body = WowJson.mapper.readTree("""{"pin":"4321"}""")))
    }

    @Test
    fun `a stream is a JSON object`() {
        assertThrows<IllegalArgumentException> { NineXStream.parse("[]") }
    }

    @Test
    fun `version and createTime stored as whole doubles or decimals read as those numbers (#9004)`() {
        val text = NineXExample.resource("order-stream-v1.json")
            .replace("\"version\":1", "\"version\":1.0")
            .replace("\"createTime\":1792004186903", "\"createTime\":1.792004186903E12")
        WowJson.mapper.readTree(text).get("version").isFloatingPointNumber.assert().isTrue()
        val parsed = NineXStream.parse(text)
        parsed.version.assert().isEqualTo(1)
        parsed.createTime.assert().isEqualTo(1792004186903L)

        // The same through BSON Document (as the MongoDB shell writes plain numbers as doubles).
        val bsonDouble = Document("_id", "s-double")
            .append("contextName", "c")
            .append("aggregateName", "a")
            .append("aggregateId", "i")
            .append("tenantId", "t")
            .append("commandId", "cmd")
            .append("version", 1.0)
            .append("createTime", 1.792004186903E12)
            .append("body", listOf(Document("name", "e")))
        NineXStream.parse(NineXBson.toNode(bsonDouble)).also {
            it.version.assert().isEqualTo(1)
            it.createTime.assert().isEqualTo(1792004186903L)
        }

        // BSON Long version and Decimal128 whole numbers read too.
        val bsonDecimal = Document(bsonDouble)
            .append("_id", "s-dec")
            .append("version", 2L)
            .append("createTime", Decimal128(BigDecimal("1792004186903.00")))
        NineXStream.parse(NineXBson.toNode(bsonDecimal)).also {
            it.version.assert().isEqualTo(2)
            it.createTime.assert().isEqualTo(1792004186903L)
        }
    }

    @Test
    fun `version and createTime refuse null, non-numbers, fractions, non-finite doubles and overflow (#9004)`() {
        val base = NineXExample.resource("order-stream-v1.json")
        assertThrows<MigrationException> {
            NineXStream.parse(base.replace("\"version\":1", "\"version\":null"))
        }.message!!.assert().isEqualTo("9.x stream 0VY3Gwb94OmV00H has no version.")
        assertThrows<MigrationException> {
            NineXStream.parse(base.replace("\"createTime\":1792004186903", "\"createTime\":null"))
        }.message!!.assert().isEqualTo("9.x stream 0VY3Gwb94OmV00H has no createTime.")
        assertThrows<MigrationException> {
            NineXStream.parse(base.replace("\"version\":1", "\"version\":1.5"))
        }.message!!.assert().isEqualTo("9.x stream 0VY3Gwb94OmV00H has version 1.5, not a whole number an Int holds.")
        assertThrows<MigrationException> {
            NineXStream.parse(base.replace("\"createTime\":1792004186903", "\"createTime\":1.5"))
        }.message!!.assert().isEqualTo(
            "9.x stream 0VY3Gwb94OmV00H has createTime 1.5, not a whole number a Long holds."
        )
        assertThrows<MigrationException> {
            NineXStream.parse(base.replace("\"version\":1", "\"version\":\"1\""))
        }.message!!.assert().isEqualTo("9.x stream 0VY3Gwb94OmV00H has version \"1\", not a whole number an Int holds.")
        assertThrows<MigrationException> {
            NineXStream.parse(base.replace("\"version\":1", "\"version\":3000000000"))
        }.message!!.assert().isEqualTo(
            "9.x stream 0VY3Gwb94OmV00H has version 3000000000, not a whole number an Int holds."
        )
        assertThrows<MigrationException> {
            NineXStream.parse(base.replace("\"createTime\":1792004186903", "\"createTime\":1e30"))
        }.message!!.assert().contains("has createTime").contains("not a whole number")

        val nonFinite = Document("_id", "s-nan")
            .append("contextName", "c")
            .append("aggregateName", "a")
            .append("aggregateId", "i")
            .append("tenantId", "t")
            .append("commandId", "cmd")
            .append("version", Double.NaN)
            .append("createTime", 1L)
            .append("body", listOf(Document("name", "e")))
        assertThrows<MigrationException> {
            NineXStream.parse(NineXBson.toNode(nonFinite))
        }.message!!.assert().isEqualTo("""9.x stream s-nan has version "NaN", not a whole number an Int holds.""")
        assertThrows<MigrationException> {
            NineXStream.parse(NineXBson.toNode(Document(nonFinite).append("version", Double.POSITIVE_INFINITY)))
        }.message!!.assert().isEqualTo("""9.x stream s-nan has version "Infinity", not a whole number an Int holds.""")
    }

    @Test
    fun `framework headers are told apart from request facts`() {
        NineXHeaders.isFramework("trace_id").assert().isTrue()
        NineXHeaders.isFramework("command_operator").assert().isTrue()
        NineXHeaders.isFramework("command_wait_endpoint").assert().isTrue()
        NineXHeaders.isFramework("app_id").assert().isFalse()
        // An older 9.x's dotted forms are framework headers too.
        listOf("trace.id", "upstream.id", "upstream.name", "command.operator", "command.wait.endpoint", "command.name")
            .forEach { NineXHeaders.isFramework(it).assert().describedAs(it).isTrue() }
        NineXHeaders.isFramework("app.id").assert().isFalse()
    }

    private fun streamWith(header: String): NineXStream = NineXStream.parse(
        """
        {"_id":"s1","contextName":"c","aggregateName":"a","aggregateId":"i","tenantId":"t","commandId":"cmd",
         "version":1,"createTime":5,"header":$header,"body":[{"name":"e"}]}
        """.trimIndent(),
    )

    @Test
    fun `an older 9x's dotted framework headers should read as the underscore ones`() {
        val stream = streamWith(
            """
            {"upstream.name":"create_order","upstream.id":"cmd","trace.id":"root","command.operator":"user-1",
             "command.wait.endpoint":"wait","app_id":"a1"}
            """.trimIndent(),
        )
        stream.commandName.assert().isEqualTo("create_order")
        stream.header.assert().isEqualTo(
            mapOf(
                "upstream_name" to "create_order",
                "upstream_id" to "cmd",
                "trace_id" to "root",
                "command_operator" to "user-1",
                "command_wait_endpoint" to "wait",
                "app_id" to "a1",
            ),
        )
    }

    @Test
    fun `a stream naming its command only as command name should record that command`() {
        streamWith("""{"command.name":"create_order"}""").run {
            commandName.assert().isEqualTo("create_order")
            header.assert().isEqualTo(mapOf("upstream_name" to "create_order"))
        }
        // Where an upstream form names it too, that one wins, and the underscore form over the dotted one.
        streamWith("""{"command.name":"other","upstream.name":"dotted"}""").commandName.assert().isEqualTo("dotted")
        streamWith("""{"upstream.name":"dotted","upstream_name":"current","command.name":"other"}""").run {
            commandName.assert().isEqualTo("current")
            header.assert().isEqualTo(mapOf("upstream_name" to "current"))
        }
    }

    @Test
    fun `aggregate ids order by id, then tenant`() {
        (NineXAggregateId("a", "t2") < NineXAggregateId("b", "t1")).assert().isTrue()
        (NineXAggregateId("a", "t1") < NineXAggregateId("a", "t2")).assert().isTrue()
        assertThrows<IllegalArgumentException> { NineXAggregate(" ", "a") }
        assertThrows<IllegalArgumentException> { NineXAggregate("c", " ") }
    }

    @Test
    fun `the tail's index is told by its key, however its numbers were written`() {
        fun isTails(key: Document?): Boolean = MongoNineXIndexes.isAscending(key, "createTime", "_id")
        isTails(Document("createTime", 1).append("_id", 1)).assert().isTrue()
        isTails(Document("createTime", 1.0).append("_id", 1L)).assert().isTrue()
        isTails(Document("_id", 1).append("createTime", 1)).assert().isFalse()
        isTails(Document("createTime", -1).append("_id", 1)).assert().isFalse()
        isTails(Document("createTime", "hashed").append("_id", 1)).assert().isFalse()
        isTails(Document("createTime", 1)).assert().isFalse()
        isTails(null).assert().isFalse()
    }

    @Test
    fun `BSON values read as exact JSON`() {
        val id = ObjectId()
        val node = NineXBson.toNode(
            Document("text", "a")
                .append("flag", true)
                .append("int", 1)
                .append("long", 2L)
                .append("double", 1.5)
                .append("decimal", Decimal128(BigDecimal("12.50")))
                .append("date", Date(7))
                .append("objectId", id)
                .append("list", listOf(1, "b"))
                .append("missing", null)
                .append("undefined", BsonUndefined())
                .append("other", 'c'),
        )
        node.get("text").stringValue().assert().isEqualTo("a")
        node.get("flag").booleanValue().assert().isTrue()
        node.get("int").intValue().assert().isEqualTo(1)
        node.get("long").longValue().assert().isEqualTo(2L)
        node.get("double").doubleValue().assert().isEqualTo(1.5)
        node.get("decimal").decimalValue().toPlainString().assert().isEqualTo("12.50")
        node.get("date").longValue().assert().isEqualTo(7L)
        node.get("objectId").stringValue().assert().isEqualTo(id.toHexString())
        node.get("list").size().assert().isEqualTo(2)
        node.get("missing").isNull.assert().isTrue()
        node.get("undefined").isNull.assert().isTrue()
        node.get("other").stringValue().assert().isEqualTo("c")
    }
}
