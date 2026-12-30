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

import com.mongodb.MongoClientSettings
import com.mongodb.client.AggregateIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.MongoIterable
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.access.AccessValues
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import com.mongodb.Function as MongoFunction

internal class TagsMigrationTest : TagsMigrationFixtures() {
    @Test
    fun `the tags event writes each applied attribute, an absent key as none, as 9x replaced the whole map`() {
        val converter = StreamConverter(MigrationPlan(map(), manifest))
        // Applied and derived (level) and left out (legacy): neither is written. A derived key a tags event holds
        // fails the stream, as it fails the check (MapOneReadingTest).
        payloadOf(
            converter,
            tagged(5, """{"region": ["east"], "team": ["b", "a", "b"], "level": ["3"], "legacy": ["x"]}"""),
        ).assert().isEqualTo(json("""{"region": "east", "teams": ["b", "a"]}"""))
        // A retag that leaves the region out clears it; an empty map clears every attribute.
        payloadOf(converter, tagged(6, """{"team": ["c"]}""")).assert()
            .isEqualTo(json("""{"region": null, "teams": ["c"]}"""))
        payloadOf(converter, tagged(7, "{}")).assert().isEqualTo(json("""{"region": null, "teams": []}"""))
        val failure = assertThrows<MigrationException> {
            converter.convert(
                tagged(8, """{"region": ["east", "west"]}""")
            )
        }
        // The values left out (#8117): they are the domain's, and the position names the record.
        failure.message!!.assert().doesNotContain("east", "west")
            .contains("the 9.x tag region holds 2 values, which the single attribute region cannot.")
    }

    @Test
    fun `string tags exceeding AccessValues MAX_VALUE_BYTES are refused on both PostgreSQL and MongoDB targets`() {
        val over = "x".repeat(AccessValues.MAX_VALUE_BYTES + 1)
        listOf(false, true).forEach { keepsNul ->
            val converter = StreamConverter(MigrationPlan(map(), manifest, keepsNul = keepsNul))
            assertThrows<MigrationException> {
                converter.convert(tagged(9, """{"region": ["$over"]}"""))
            }.message!!.assert().contains("region", "${AccessValues.MAX_VALUE_BYTES + 1}")
                .doesNotContain(over)
            assertThrows<MigrationException> {
                converter.convert(tagged(10, """{"team": ["ok", "$over"]}"""))
            }.message!!.assert().contains("team", "${AccessValues.MAX_VALUE_BYTES + 1}")
                .doesNotContain(over)
        }
    }

    @Test
    fun `a string tag is measured in UTF-8 bytes, and one of exactly the limit is written on both targets`() {
        // 683 ideographs are 2,049 bytes; 682 and two letters are the limit itself.
        val over = "中".repeat(683)
        val exact = "中".repeat(682) + "ab"
        val ascii = "x".repeat(AccessValues.MAX_VALUE_BYTES)
        listOf(false, true).forEach { keepsNul ->
            val converter = StreamConverter(MigrationPlan(map(), manifest, keepsNul = keepsNul))
            payloadOf(converter, tagged(9, """{"region": ["$exact"], "team": ["$exact", "$ascii"]}""")).assert()
                .isEqualTo(json("""{"region": "$exact", "teams": ["$exact", "$ascii"]}"""))
            assertThrows<MigrationException> { converter.convert(tagged(10, """{"region": ["$over"]}""")) }
                .message!!.assert().doesNotContain("中").contains(
                "the 9.x tag region holds a value of 2049 UTF-8 bytes, which the string attribute region cannot: " +
                    "it takes 2048 at most",
            )
            // A key left out is not written, so its value's length stops no stream.
            converter.convert(tagged(11, """{"region": ["east"], "legacy": ["$over"]}""")).events.assert().hasSize(1)
        }
    }

    @Test
    fun `only a string attribute has too long a text, as an integer's leading zeros say nothing of its number`() {
        val padded = "0".repeat(2_100) + "1"
        val over = "x".repeat(AccessValues.MAX_VALUE_BYTES + 1)
        val exact = "x".repeat(AccessValues.MAX_VALUE_BYTES)
        TagValues.valueOf(level, listOf(padded)).assert().isEqualTo(1L)
        TagValues.valueOf(region, listOf(exact)).assert().isEqualTo(exact)
        TagValues.valueOf(teams, listOf("a", exact)).assert().isEqualTo(listOf("a", exact))
        assertThrows<TagValueException> { TagValues.valueOf(teams, listOf("a", over)) }.message.assert().isEqualTo(
            "holds a value of 2049 UTF-8 bytes, which the string attribute teams cannot: it takes 2048 at most",
        )

        TagValues.isTooLong(exact).assert().isFalse()
        TagValues.isTooLong(over).assert().isTrue()
        TagValues.holds(TagValueProblem.TOO_LONG, listOf("a", over)).assert().isTrue()
        TagValues.holds(TagValueProblem.TOO_LONG, listOf("a", exact)).assert().isFalse()
        TagValues.holds(TagValueProblem.TOO_LONG, emptyList()).assert().isFalse()

        // One record counts once, however many of its values are too long.
        val stats = TagValueStats.of(listOf(over, over, "a"))
        stats.assert().isEqualTo(TagValueStats(1, multiple = 1, notInteger = 1, notBoolean = 1, tooLong = 1))
        (stats + stats + TagValueStats.of(listOf(exact))).tooLong.assert().isEqualTo(2L)
        TagValues.problems(region, stats).assert()
            .isEqualTo(mapOf(TagValueProblem.MULTIPLE to 1L, TagValueProblem.TOO_LONG to 1L))
        TagValues.problems(teams, stats).assert().isEqualTo(mapOf(TagValueProblem.TOO_LONG to 1L))
        TagValues.problems(teams, TagValueStats.of(listOf(exact))).assert().isEmpty()
        TagValues.problems(level, TagValueStats.of(listOf(padded))).assert().isEmpty()
        TagValues.problems(flag, TagValueStats(1, tooLong = 1)).assert().isEmpty()
    }

    @Test
    fun `the rollback export writes the attributes back as the 9x tags, an attribute without a value as no key`() {
        val plan = MigrationPlan(map(), manifest)
        val converter = StreamConverter(plan)
        val reverter = StreamReverter(plan) { _, _ -> listOf("0.0.1") }
        val record = converter.convert(tagged(5, """{"region": ["east"], "team": ["a", "b"], "level": ["3"]}"""))
        reverter.revert(record).events.single().run {
            name.assert().isEqualTo(MapDrafter.TAGS_EVENT)
            body.assert().isEqualTo(json("""{"tags": {"region": ["east"], "team": ["a", "b"]}}"""))
        }
        val cleared = converter.convert(tagged(6, "{}"))
        reverter.revert(cleared).events.single().body.assert().isEqualTo(json("""{"tags": {}}"""))
        val back = reverter.revert(record)
        converter.convert(back).events.assert().isEqualTo(record.events)
        TagValues.stringsOf(json("""[3, null, true]""")).assert().containsExactly("3", "true")
        TagValues.stringsOf(json("7")).assert().containsExactly("7")
        TagValues.stringsOf(null).assert().isEmpty()
    }

    @Test
    fun `the export gives a tags event's other fields their 9x names back`() {
        val plan = MigrationPlan(
            map {
                copy(
                    events = events.map {
                        if (it.tags) it.copy(fields = mapOf("note" to "remark")) else it
                    },
                )
            },
            manifest,
        )
        val stream = tagged(5, "{}").let { stream ->
            stream.copy(
                events = listOf(
                    stream.events.single().copy(body = json("""{"note": "n", "tags": {"region": ["east"]}}""")),
                ),
            )
        }
        val record = StreamConverter(plan).convert(stream)
        json(
            record.events.single().body
        ).assert().isEqualTo(json("""{"remark": "n", "region": "east", "teams": []}"""))
        StreamReverter(plan) { _, _ -> listOf("0.0.1") }.revert(record).events.single().body.assert()
            .isEqualTo(json("""{"note": "n", "tags": {"region": ["east"]}}"""))
    }

    @Test
    fun `a mapping refuses a blank key or attribute, and a tags event it drops or retires`() {
        assertThrows<IllegalArgumentException> { TagMapping(" ", "region") }
        assertThrows<IllegalArgumentException> { TagMapping("region", " ") }
        assertThrows<IllegalArgumentException> { EventMapping(MapDrafter.TAGS_EVENT, drop = true, tags = true) }
        assertThrows<IllegalArgumentException> {
            EventMapping(MapDrafter.TAGS_EVENT, to = "OrderTagged", retire = true, tags = true)
        }
        TagReader.NONE.samples(order, "region", TagValueProblem.MULTIPLE, fromSnapshots = false).assert().isEmpty()
        TagValues.booleanOf("FALSE").assert().isEqualTo(false)
        TagValues.problems(flag, TagValueStats(count = 2, notInteger = 2, notBoolean = 1)).assert()
            .isEqualTo(mapOf(TagValueProblem.NOT_BOOLEAN to 1L))
    }

    @Test
    fun `the walks stop at the samples a check names`() {
        val (source, _) = store()
        source.add(tagged(1, """{"region": ["east", "west"]}""", id = "order-2"))
        source.add(tagged(1, """{"region": ["north", "south"]}""", id = "order-3"))
        source.tagSamples(order, "region", TagValueProblem.MULTIPLE, 1).assert().containsExactly("tags-1-order-2")
        val snapshots = InMemoryNineXSnapshotSource(
            listOf("a", "b").map { id ->
                val node = json(NineXExample.resource("order-snapshot.json")) as ObjectNode
                node.put("aggregateId", "order-$id")
                node.set("tags", json("""{"region": ["east", "west"]}"""))
                NineXSnapshot.parse(node)
            },
            source,
        )
        snapshots.tagSamples(order, "region", TagValueProblem.MULTIPLE, 1).assert().containsExactly("order-a")
    }

    @Test
    fun `an event of the user's that holds tags keeps its other fields, renamed`() {
        val labelled = EventMapping(
            "order_labelled",
            to = "OrderTagged",
            tags = true,
            fields = mapOf("note" to "remark")
        )
        val converter = StreamConverter(MigrationPlan(map { copy(events = events + labelled) }, manifest))
        val stream = tagged(5, "{}").let { stream ->
            stream.copy(
                events = listOf(
                    stream.events.single().copy(
                        name = "order_labelled",
                        body = json("""{"note": "n", "tags": {"region": ["east"]}}""")
                    )
                )
            )
        }
        payloadOf(converter, stream).assert().isEqualTo(json("""{"remark": "n", "region": "east", "teams": []}"""))
        // An attribute the V10 aggregate does not declare fails the stream, which the check names first.
        val undeclared = StreamConverter(
            MigrationPlan(map { copy(tags = listOf(TagMapping("region", "zone"))) }, manifest)
        )
        assertThrows<MigrationException> { undeclared.convert(tagged(5, "{}")) }.message!!.assert()
            .contains("the 9.x tag region maps to zone, which example.order does not declare as an access attribute.")
    }

    @Test
    fun `a tags event whose payload is no object is refused for either target, as its tags cannot be read`() {
        listOf("null", "\"t\"", "7", "[1]").forEach { payload ->
            val stream = tagged(5, "{}").let { stream ->
                stream.copy(events = listOf(stream.events.single().copy(body = json(payload))))
            }
            listOf(true, false).forEach { mongo ->
                val converter = StreamConverter(MigrationPlan(map(), manifest, keepsNul = mongo))
                assertThrows<MigrationException> { converter.convert(stream) }.message.assert().describedAs(payload)
                    .contains("its payload is no JSON object (").contains(", which its tags are read from; ")
            }
        }
    }

    @Test
    fun `values convert by the attribute's Manifest entry`() {
        TagValues.valueOf(teams, listOf("b", "a", "b")).assert().isEqualTo(listOf("b", "a"))
        TagValues.valueOf(teams, null).assert().isEqualTo(emptyList<String>())
        TagValues.valueOf(region, emptyList()).assert().isNull()
        TagValues.valueOf(level, listOf("+3")).assert().isEqualTo(3L)
        val flag = AccessAttributeManifest("flag", AccessAttributeManifest.Type.BOOLEAN)
        TagValues.valueOf(flag, listOf("TRUE")).assert().isEqualTo(true)
        // A value the attribute cannot hold, named by what it is not, never quoted (#8117).
        assertThrows<TagValueException> { TagValues.valueOf(level, listOf("three")) }.message.assert()
            .isEqualTo("holds a value that is not an integer, which the integer attribute level cannot")
        assertThrows<TagValueException> { TagValues.valueOf(flag, listOf("yes")) }.message.assert()
            .isEqualTo("holds a value that is not true or false, which the boolean attribute flag cannot")
        TagValueStats.of(
            listOf("a", "1")
        ).assert().isEqualTo(TagValueStats(1, multiple = 1, notInteger = 1, notBoolean = 1))
        TagValues.problems(level, TagValueStats(3, multiple = 1, notInteger = 2, notBoolean = 3)).assert()
            .isEqualTo(mapOf(TagValueProblem.MULTIPLE to 1L, TagValueProblem.NOT_INTEGER to 2L))
        NineXTags.of(json("""{"a": ["x", null], "b": "y", "c": null}""")).assert()
            .isEqualTo(mapOf("a" to listOf("x"), "b" to listOf("y"), "c" to emptyList()))
        NineXTags.of(json("""{"obj": {"k": 1}, "nested": [[1, 2], {"k": 2}]}""")).assert()
            .isEqualTo(mapOf("obj" to listOf("""{"k":1}"""), "nested" to listOf("[1,2]", """{"k":2}""")))
        TagValueStats.of(NineXTags.of(json("""{"obj": {"k": 1}}"""))!!.getValue("obj")).assert()
            .isEqualTo(TagValueStats(1, multiple = 0, notInteger = 1, notBoolean = 1))
        NineXTags.of(json("[]")).assert().isNull()
    }

    @Test
    fun `the map reads its tags, and refuses a key twice, an attribute twice, and a key left out without a reason`() {
        val text = NineXExample.MAP_TEXT.replace(
            "\"to\": \"example.order\",",
            """"to": "example.order", "tags": [{ "key": "dept", "to": "department" }, """ +
                """{ "key": "org", "to": "org", "source": "DERIVED" }, { "key": "old", "reason": "Unused." }],""",
        )
        MigrationMap.read(text).aggregates.first { it.source() == order }.tags.assert().containsExactly(
            TagMapping("dept", "department"),
            TagMapping("org", "org", TagSource.DERIVED),
            TagMapping("old", reason = "Unused."),
        )
        assertThrows<IllegalArgumentException> { TagMapping("old") }
        assertThrows<IllegalArgumentException> {
            map {
                copy(
                    tags = listOf(TagMapping("a", "x"), TagMapping("a", "y"))
                )
            }
        }
        assertThrows<IllegalArgumentException> {
            map {
                copy(
                    tags = listOf(TagMapping("a", "x"), TagMapping("b", "x"))
                )
            }
        }
        assertThrows<IllegalArgumentException> { EventMapping("tags", to = null, drop = true, tags = true) }
    }

    @Test
    fun `appliedOf filters per-event stats or falls back to applied, and tagSamples respects event filter (#7971)`() {
        val tagsType = NineXEventType(MapDrafter.TAGS_EVENT, "0.0.1")
        val notedType = NineXEventType("order_noted", "0.0.1")
        val legacyOnly = NineXTags(applied = mapOf("region" to TagValueStats(1)))
        legacyOnly.appliedOf { false }.assert().isEqualTo(mapOf("region" to TagValueStats(1)))

        val byEvent = NineXTags(
            applied = mapOf("region" to TagValueStats(2, multiple = 1), "extra" to TagValueStats(1)),
            appliedByEvent = mapOf(
                tagsType to mapOf("region" to TagValueStats(1)),
                notedType to mapOf("region" to TagValueStats(1, multiple = 1), "extra" to TagValueStats(1)),
            ),
        )
        byEvent.appliedOf { it == tagsType }.assert().isEqualTo(mapOf("region" to TagValueStats(1)))
        byEvent.appliedOf { false }.assert().isEmpty()

        val (source, _) = store()
        source.add(
            tagged(1, """{"region": ["east", "west"]}""", id = "order-plain").let { stream ->
                stream.copy(events = listOf(stream.events.single().copy(name = "order_noted")))
            }
        )
        source.add(tagged(1, """{"region": ["north", "south"]}""", id = "order-tags"))
        source.tagSamples(order, "region", TagValueProblem.MULTIPLE, 3, events = emptySet()).assert().isEmpty()
        source.tagSamples(order, "region", TagValueProblem.MULTIPLE, 3, events = setOf(tagsType)).assert()
            .containsExactly("tags-1-order-tags")
    }

    @Test
    fun `MongoTags groups applied keys by event and normalizes MULTIPLE values (#7971)`() {
        val countsStages = MongoTags.counts("\$tags")
        countsStages.last().get("\$group", Document::class.java).getString("_id").assert().isEqualTo("\$key")
        val multipleHolding = MongoTags.holding("tags", "k", TagValueProblem.MULTIPLE)!!
        multipleHolding.last().toJson().assert().contains("\$setUnion").contains("\$map").contains("\$convert")
        MongoTags.holding("tags", "a.b", TagValueProblem.MULTIPLE).assert().isNull()
        MongoTags.stats(
            listOf(
                Document("_id", "k")
                    .append("count", 2)
                    .append("multiple", 1)
                    .append("notInteger", 0)
                    .append("notBoolean", 2)
                    .append("tooLong", 1),
            ),
        ).assert().isEqualTo(
            mapOf("k" to TagValueStats(count = 2, multiple = 1, notInteger = 0, notBoolean = 2, tooLong = 1)),
        )

        val byEventDocs = listOf(
            Document("_id", Document("name", "order_noted").append("key", "region"))
                .append("count", 1).append("multiple", 0).append("notInteger", 1).append("notBoolean", 1)
                .append("tooLong", 0),
            Document("_id", Document("name", MapDrafter.TAGS_EVENT).append("revision", "0.0.2").append("key", "region"))
                .append("count", 2).append("multiple", 1).append("notInteger", 2).append("notBoolean", 2)
                .append("tooLong", 1),
        )
        MongoTags.statsByEvent(byEventDocs).assert().isEqualTo(
            mapOf(
                NineXEventType("order_noted", NineXStream.DEFAULT_REVISION) to mapOf(
                    "region" to TagValueStats(1, 0, 1, 1, 0),
                ),
                NineXEventType(MapDrafter.TAGS_EVENT, "0.0.2") to mapOf(
                    "region" to TagValueStats(2, 1, 2, 2, 1),
                ),
            ),
        )
    }

    @Test
    fun `MongoTags counts and samples a text by its UTF-8 bytes, a value converted to null as empty`() {
        val measured = listOf(
            MongoTags.counts("\$tags").last(),
            MongoTags.countsByEvent("\$tags").last(),
        ).map { it.get("\$group", Document::class.java).get("tooLong", Document::class.java).toJson() }
        val sampled = MongoTags.holding("tags", "k", TagValueProblem.TOO_LONG)!!.last().toJson()
        (measured + sampled).forEach {
            it.assert().contains("\$anyElementTrue").contains("\$strLenBytes").contains("\$ifNull")
                .contains("${AccessValues.MAX_VALUE_BYTES}")
        }
        MongoTags.holding("tags", "a.b", TagValueProblem.TOO_LONG).assert().isNull()
    }

    @Test
    fun `MongoNineXEventSource returns per-event tag stats and filters tagSamples by event type (#7971)`() {
        val byEventDocs = listOf(
            Document("_id", Document("name", "order_noted").append("key", "region"))
                .append("count", 1).append("multiple", 0).append("notInteger", 1).append("notBoolean", 1)
                .append("tooLong", 1),
            Document("_id", Document("name", MapDrafter.TAGS_EVENT).append("revision", "0.0.2").append("key", "region"))
                .append("count", 2).append("multiple", 1).append("notInteger", 2).append("notBoolean", 2)
                .append("tooLong", 1),
        )
        val database = mockk<MongoDatabase>()
        every { database.codecRegistry } returns MongoClientSettings.getDefaultCodecRegistry()
        every { database.withCodecRegistry(any()) } returns database
        val collection = mockk<MongoCollection<Document>>()
        val iterable = mockk<AggregateIterable<Document>>()
        val pipelineSlot = slot<List<Bson>>()
        every { database.getCollection("order${MongoNineXEventSource.SUFFIX}") } returns collection
        every { collection.aggregate(capture(pipelineSlot)) } returns iterable
        val facetResult = Document(
            "events",
            listOf(
                Document("_id", Document("name", "order_noted")).append("count", 1),
                Document("_id", Document("name", MapDrafter.TAGS_EVENT).append("revision", "0.0.2")).append("count", 2),
            ),
        ).append("keys", byEventDocs)
        every { iterable.first() } returns facetResult

        val mongoSource = MongoNineXEventSource(database)
        val tags = mongoSource.tags(order)
        tags.appliedByEvent.assert().isEqualTo(MongoTags.statsByEvent(byEventDocs))
        tags.applied.assert().isEqualTo(mapOf("region" to TagValueStats(3, 1, 3, 3, 2)))

        mongoSource.tagSamples(order, "region", TagValueProblem.MULTIPLE, 3, events = emptySet()).assert().isEmpty()
        mongoSource.tagSamples(order, "a.b", TagValueProblem.MULTIPLE, 3, events = null).assert().isEmpty()

        var sampleDocs = listOf(Document("_id", "stream-1"))
        every { iterable.map(any<MongoFunction<Document, String>>()) } answers {
            val mapper = firstArg<MongoFunction<Document, String>>()
            val mapped = sampleDocs.map { mapper.apply(it) }
            val result = mockk<MongoIterable<String>>()
            every { (result as Iterable<String>).iterator() } answers { mapped.iterator() }
            result
        }
        val sampleEvents = setOf(NineXEventType(MapDrafter.TAGS_EVENT, "0.0.2"))
        mongoSource.tagSamples(order, "region", TagValueProblem.MULTIPLE, 3, events = sampleEvents).assert()
            .containsExactly("stream-1")
        pipelineSlot.captured.joinToString { (it as Document).toJson() }.assert()
            .contains("\$ifNull")
            .contains(MapDrafter.TAGS_EVENT)

        sampleDocs = emptyList()
        mongoSource.tagSamples(order, "region", TagValueProblem.NOT_INTEGER, 3, events = null).assert().isEmpty()
        pipelineSlot.captured.joinToString { (it as Document).toJson() }.assert().doesNotContain("\$in")
    }
}
