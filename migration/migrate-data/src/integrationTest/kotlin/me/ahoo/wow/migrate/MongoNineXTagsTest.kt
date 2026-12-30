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

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import org.bson.BsonUndefined
import org.junit.jupiter.api.Test
import java.util.Date

/**
 * The 9.x store's tags, counted and sampled by MongoDB ([MongoTags]) as the sources' own walk counts them
 * ([NineXEventSource.tags], [NineXSnapshotSource.tags]): an array without nulls, a lone value as one, null as none.
 */
class MongoNineXTagsTest {
    private val order = NineXAggregate("example-service", "order")
    private val database = NineXMongoStore.example()
    private val streams = MongoNineXEventSource(database)
    private val snapshots = MongoNineXSnapshotSource(database)

    private val shipped = NineXExample.resource("order-stream-v4.json")
    private val shippedEvent =
        """{"id":"0VY3GwcK4OmV00R","name":"order_shipped","revision":"0.0.1","bodyType":"me.ahoo.wow.example.api.order.OrderShipped","body":{}}"""

    /** The JSON of the 9.x stream [id] of the order [aggregateId] at [version], holding [events]. */
    private fun stream(id: String, aggregateId: String, version: Int, vararg events: String): String = shipped
        .replace("\"0VY3GwcK4OmV00Q\"", "\"$id\"")
        .replace("0VY3GwaK4OmV00E", aggregateId)
        .replace("\"version\":4", "\"version\":$version")
        .replace(shippedEvent, events.joinToString(","))

    /** The 9.x tags event of [tags], a JSON object, at [revision], as 9.x wrote it. */
    private fun tagsEvent(id: String, tags: String, revision: String = "0.0.1"): String =
        """{"id":"$id","name":"${MapDrafter.TAGS_EVENT}","revision":"$revision","bodyType":"me.ahoo.wow.modeling.DefaultResourceTagsApplied","body":{"tags":$tags}}"""

    private fun snapshot(aggregateId: String, tags: String): String = NineXExample.resource("order-snapshot.json")
        .replace("0VY3GwaK4OmV00E", aggregateId)
        .replace("\"tags\":{}", "\"tags\":$tags")

    /**
     * Tag values by key, each with whether it is no integer as [TagValues.integerOf] reads it (#7879): ASCII digits,
     * signed or not, within a 64-bit integer's range, leading zeros left out, to the value's very end. Each is a string,
     * as 9.x wrote them, but the double and the date ([BSON]).
     */
    private val integers = mapOf(
        "small" to ("-0" to 0L),
        "padded" to ("+0009223372036854775807" to 0L),
        "max" to ("9223372036854775807" to 0L),
        "min" to ("-9223372036854775808" to 0L),
        "beyond" to ("9223372036854775808" to 1L),
        "below" to ("-9223372036854775809" to 1L),
        "huge" to ("12345678901234567890123" to 1L),
        "longer" to ("10000000000000000000" to 1L),
        "arabic" to ("\u0663" to 1L),
        "sign" to ("+" to 1L),
        "empty" to ("" to 1L),
        "newline" to ("7\n" to 1L),
        // No boolean either, to the walk: `true` with a line break after it.
        "boolean-newline" to ("true\n" to 1L),
        "double" to ("3.0" to 1L),
        "date" to (DATE.time.toString() to 0L),
    )
    private val integerTags = integers.entries.joinToString(",", "{", "}") { (key, value) ->
        // The double and the date as numbers here, for the walk in memory; MongoDB holds them as BSON ([BSON]).
        val text = if (key in BSON) value.first else WowJson.mapper.writeValueAsString(value.first)
        "\"$key\":[$text]"
    }
    private val integerOrder = NineXAggregate("integer-service", "order")

    /** Tag values by key, each with whether one is longer than V10 takes of a string attribute, in UTF-8 bytes. */
    private val lengths = mapOf(
        "exact" to (listOf(EXACT) to 0L),
        "over" to (listOf(OVER) to 1L),
        "exact-cjk" to (listOf("中".repeat(682) + "ab") to 0L),
        "over-cjk" to (listOf("中".repeat(683)) to 1L),
        "one-of-many" to (listOf("a", OVER) to 1L),
        "many-over" to (listOf(OVER, OVER + "y") to 1L),
        "many-exact" to (listOf("a", EXACT) to 0L),
        "blank" to (listOf("") to 0L),
        "nothing" to (emptyList<String>() to 0L),
        // Long as a text, and an integer all the same: only a string attribute reads the count.
        "padded" to (listOf("0".repeat(2_100) + "1") to 1L),
    )
    private val longTags = WowJson.mapper.writeValueAsString(lengths.mapValues { (_, value) -> value.first })
    private val longOrder = NineXAggregate("long-service", "order")

    private val texts = listOf(
        stream("tags-5", "0VY3GwaK4OmV00E", 5, tagsEvent("e-5", """{"region":["west"],"team":["a","b"]}""")),
        // A retag, at another revision: 9.x replaced the whole map.
        stream(
            "tags-6",
            "0VY3GwaK4OmV00E",
            6,
            tagsEvent("e-6", """{"region":["east","north"],"level":["x"],"flag":["TRUE"]}""", "0.0.2")
        ),
        // An event of the user's holding tags, recording no revision; one whose tags are no object; and a clear.
        stream(
            "tags-1",
            "tagged-order",
            1,
            """{"id":"noted","name":"order_noted","body":{"note":"n","tags":{"lone":"v","none":null,"level":[3,null]}}}""",
            """{"id":"listed","name":"order_listed","body":{"tags":["x"]}}""",
            tagsEvent("e-1", "{}"),
        ),
        // Another context's, in the same collection.
        stream("other-tags", "other-order", 5, tagsEvent("e-o", """{"region":["east","west"]}"""))
            .replace("example-service", "other-service"),
        // At version 1, as the walk in memory finds an instance by its first stream.
        stream("integer-tags", "integer-order", 1, tagsEvent("e-i", integerTags))
            .replace("example-service", "integer-service"),
        // Mixed-type equivalents and non-scalar values for MULTIPLE parity (#7971).
        stream(
            "mixed-tags",
            "mixed-order",
            1,
            tagsEvent(
                "e-m",
                """{"intStr":[3,"3"],"longStr":[3,"3"],"boolStr":[true,"true"],"dateStr":[${DATE.time},"${DATE.time}"],"dblMatch":[3.0,"3.0"],"dblDiff":[3.0,"3"],"sameObj":[{"k":1},{"k":1}],"diffObj":[{"k":1},{"k":2}],"sameArr":[[1,2],[1,2]]}""",
            ),
        ).replace("example-service", "mixed-service"),
        stream("long-tags", "long-order", 1, tagsEvent("e-l", longTags)).replace("example-service", "long-service"),
        stream("odd-tags", "odd-order", 1, tagsEvent("e-u", """{"undefined":["a"],"object":[{"k":"$OVER"}]}"""))
            .replace("example-service", "odd-service"),
    )

    private val snapshotTexts = listOf(
        snapshot("long-order", longTags).replace("example-service", "long-service"),
        snapshot("tagged-order", """{"region":["west","east"],"channel":["web"],"level":"7"}"""),
        snapshot("z-tagged", """{"channel":["app"],"region":null}"""),
        snapshot("other-order", """{"region":["south","north"]}""").replace("example-service", "other-service"),
        snapshot("integer-order", integerTags).replace("example-service", "integer-service"),
        snapshot(
            "mixed-order",
            """{"intStr":[3,"3"],"longStr":[3,"3"],"boolStr":[true,"true"],"dateStr":[${DATE.time},"${DATE.time}"],"dblMatch":[3.0,"3.0"],"dblDiff":[3.0,"3"],"sameObj":[{"k":1},{"k":1}],"diffObj":[{"k":1},{"k":2}],"sameArr":[[1,2],[1,2]]}""",
        ).replace("example-service", "mixed-service"),
    )

    init {
        texts.forEach { NineXMongoStore.insert(database, it) }
        snapshotTexts.forEach { NineXMongoStore.saveSnapshot(database, it) }
        // What JSON cannot write, as MongoDB holds it: a double (`3.0`, integral) and a date, which the walk reads as
        // its milliseconds.
        fun bson(path: String) = Updates.combine(BSON.map { (key, value) -> Updates.set("$path.$key", listOf(value)) })
        database.getCollection("order${MongoNineXEventSource.SUFFIX}")
            .updateOne(Filters.eq("_id", "integer-tags"), bson("body.0.body.tags"))
        database.getCollection("order${MongoNineXSnapshotSource.SUFFIX}")
            .updateOne(Filters.eq("_id", "integer-order"), bson("tags"))
        fun mixedBson(path: String) = Updates.combine(
            Updates.set("$path.longStr", listOf(3L, "3")),
            Updates.set("$path.dateStr", listOf(DATE, DATE.time.toString())),
            Updates.set("$path.dblMatch", listOf(3.0, "3.0")),
            Updates.set("$path.dblDiff", listOf(3.0, "3")),
        )
        database.getCollection("order${MongoNineXEventSource.SUFFIX}")
            .updateOne(Filters.eq("_id", "mixed-tags"), mixedBson("body.0.body.tags"))
        database.getCollection("order${MongoNineXSnapshotSource.SUFFIX}")
            .updateOne(Filters.eq("_id", "mixed-order"), mixedBson("tags"))
        // What an old shell left of a value it did not have: deprecated, and still held by a 9.x store.
        database.getCollection("order${MongoNineXEventSource.SUFFIX}").updateOne(
            Filters.eq("_id", "odd-tags"),
            Updates.set("body.0.body.tags.undefined", listOf(BsonUndefined(), "a")),
        )
    }

    /** The same store in memory, whose tags the sources' own walk counts. */
    private val inMemoryStreams = InMemoryNineXEventSource(NineXExample.streams() + texts.map(NineXStream::parse))
    private val inMemorySnapshots =
        InMemoryNineXSnapshotSource(NineXExample.snapshots() + snapshotTexts.map(NineXSnapshot::parse), inMemoryStreams)

    @Test
    fun `the tags events by name and revision and their keys count as the walk counts them, within the context`() {
        val tags = streams.tags(order)
        tags.events.assert().isEqualTo(
            mapOf(
                NineXEventType(MapDrafter.TAGS_EVENT, "0.0.1") to 2L,
                NineXEventType(MapDrafter.TAGS_EVENT, "0.0.2") to 1L,
                NineXEventType("order_noted", NineXStream.DEFAULT_REVISION) to 1L,
            ),
        )
        tags.applied.assert().isEqualTo(
            mapOf(
                "region" to TagValueStats(count = 2, multiple = 1, notInteger = 2, notBoolean = 2),
                "team" to TagValueStats(count = 1, multiple = 1, notInteger = 1, notBoolean = 1),
                "level" to TagValueStats(count = 2, multiple = 0, notInteger = 1, notBoolean = 2),
                "flag" to TagValueStats(count = 1, multiple = 0, notInteger = 1, notBoolean = 0),
                "lone" to TagValueStats(count = 1, multiple = 0, notInteger = 1, notBoolean = 1),
                "none" to TagValueStats(count = 1),
            ),
        )
        inMemoryStreams.tags(order).assert().isEqualTo(tags)
        streams.tags(NineXAggregate("example-service", "cart")).assert().isEqualTo(NineXTags.NONE)
    }

    @Test
    fun `the snapshots' tag keys count as the walk counts them, within the context`() {
        val tags = snapshots.tags(order)
        tags.assert().isEqualTo(
            mapOf(
                "region" to TagValueStats(count = 2, multiple = 1, notInteger = 1, notBoolean = 1),
                "channel" to TagValueStats(count = 2, multiple = 0, notInteger = 2, notBoolean = 2),
                "level" to TagValueStats(count = 1, multiple = 0, notInteger = 0, notBoolean = 1),
            ),
        )
        inMemorySnapshots.tags(order).assert().isEqualTo(tags)
    }

    @Test
    fun `an integer is counted as the walk and the import read it, in a tags event and in a snapshot`() {
        val expected = integers.mapValues { (_, value) -> value.second }
        streams.tags(integerOrder).applied.mapValues { it.value.notInteger }.assert().isEqualTo(expected)
        snapshots.tags(integerOrder).mapValues { it.value.notInteger }.assert().isEqualTo(expected)
        inMemoryStreams.tags(integerOrder).assert().isEqualTo(streams.tags(integerOrder))
        inMemorySnapshots.tags(integerOrder).assert().isEqualTo(snapshots.tags(integerOrder))
        integers.forEach { (key, value) ->
            (TagValues.integerOf(value.first) == null).assert().describedAs(key).isEqualTo(value.second == 1L)
        }
    }

    @Test
    fun `the samples are the records holding the values, as the walk finds them`() {
        fun both(key: String, problem: TagValueProblem, fromSnapshots: Boolean = false): List<String> {
            val mongo = TagReader.of(streams, snapshots).samples(order, key, problem, fromSnapshots)
            TagReader.of(inMemoryStreams, inMemorySnapshots).samples(order, key, problem, fromSnapshots).assert()
                .containsExactlyInAnyOrderElementsOf(mongo)
            return mongo
        }
        both("region", TagValueProblem.MULTIPLE).assert().containsExactly("tags-6")
        both("level", TagValueProblem.NOT_INTEGER).assert().containsExactly("tags-6")
        both("level", TagValueProblem.NOT_BOOLEAN).assert().containsExactly("tags-1", "tags-6")
        both("lone", TagValueProblem.NOT_INTEGER).assert().containsExactly("tags-1")
        both("flag", TagValueProblem.NOT_BOOLEAN).assert().isEmpty()
        both("none", TagValueProblem.NOT_INTEGER).assert().isEmpty()
        both("region", TagValueProblem.MULTIPLE, fromSnapshots = true).assert().containsExactly("tagged-order")
        both("channel", TagValueProblem.NOT_INTEGER, fromSnapshots = true)
            .assert().containsExactly("tagged-order", "z-tagged")
        both("level", TagValueProblem.NOT_INTEGER, fromSnapshots = true).assert().isEmpty()
        streams.tagSamples(order, "level", TagValueProblem.NOT_BOOLEAN, 1).assert().containsExactly("tags-1")
        snapshots.tagSamples(order, "channel", TagValueProblem.NOT_BOOLEAN, 1).assert().containsExactly("tagged-order")
        streams.tagSamples(order, "a.b", TagValueProblem.MULTIPLE, 3).assert().isEmpty()
        snapshots.tagSamples(order, "\$a", TagValueProblem.MULTIPLE, 3).assert().isEmpty()
        // Filtered event sampling matches the walk (including missing revision defaulting to 0.0.1).
        val notedOnly = setOf(NineXEventType("order_noted", NineXStream.DEFAULT_REVISION))
        streams.tagSamples(order, "level", TagValueProblem.NOT_BOOLEAN, 3, events = notedOnly).assert()
            .containsExactly("tags-1")
        inMemoryStreams.tagSamples(order, "level", TagValueProblem.NOT_BOOLEAN, 3, events = notedOnly).assert()
            .containsExactly("tags-1")
        val tagsV2Only = setOf(NineXEventType(MapDrafter.TAGS_EVENT, "0.0.2"))
        streams.tagSamples(order, "level", TagValueProblem.NOT_BOOLEAN, 3, events = tagsV2Only).assert()
            .containsExactly("tags-6")
        inMemoryStreams.tagSamples(order, "level", TagValueProblem.NOT_BOOLEAN, 3, events = tagsV2Only).assert()
            .containsExactly("tags-6")
        streams.tagSamples(order, "level", TagValueProblem.NOT_BOOLEAN, 3, events = emptySet()).assert().isEmpty()
    }

    @Test
    fun `MULTIPLE compares normalized strings as the walk does and handles non-scalar values without failing (#7971)`() {
        val mixedOrder = NineXAggregate("mixed-service", "order")
        val mongoStreamTags = streams.tags(mixedOrder)
        val walkStreamTags = inMemoryStreams.tags(mixedOrder)
        mongoStreamTags.assert().isEqualTo(walkStreamTags)
        mongoStreamTags.applied.mapValues { it.value.multiple }.assert().isEqualTo(
            mapOf(
                "intStr" to 0L,
                "longStr" to 0L,
                "boolStr" to 0L,
                "dateStr" to 0L,
                "dblMatch" to 0L,
                "dblDiff" to 1L,
                "sameObj" to 0L,
                "diffObj" to 1L,
                "sameArr" to 0L,
            ),
        )
        val mongoSnapshotTags = snapshots.tags(mixedOrder)
        mongoSnapshotTags.assert().isEqualTo(inMemorySnapshots.tags(mixedOrder))
        streams.tagSamples(mixedOrder, "intStr", TagValueProblem.MULTIPLE, 3).assert().isEmpty()
        streams.tagSamples(mixedOrder, "dblDiff", TagValueProblem.MULTIPLE, 3).assert().containsExactly("mixed-tags")
        streams.tagSamples(mixedOrder, "diffObj", TagValueProblem.MULTIPLE, 3).assert().containsExactly("mixed-tags")
        snapshots.tagSamples(mixedOrder, "intStr", TagValueProblem.MULTIPLE, 3).assert().isEmpty()
        snapshots.tagSamples(mixedOrder, "diffObj", TagValueProblem.MULTIPLE, 3).assert().containsExactly("mixed-order")
    }

    @Test
    fun `a text is measured in UTF-8 bytes as the walk and the import measure it, in a tags event and in a snapshot`() {
        val expected = lengths.mapValues { (_, value) -> value.second }
        streams.tags(longOrder).applied.mapValues { it.value.tooLong }.assert().isEqualTo(expected)
        snapshots.tags(longOrder).mapValues { it.value.tooLong }.assert().isEqualTo(expected)
        inMemoryStreams.tags(longOrder).assert().isEqualTo(streams.tags(longOrder))
        inMemorySnapshots.tags(longOrder).assert().isEqualTo(snapshots.tags(longOrder))
        lengths.forEach { (key, value) ->
            val (values, tooLong) = value
            TagValues.holds(TagValueProblem.TOO_LONG, values).assert().describedAs(key).isEqualTo(tooLong == 1L)
            streams.tagSamples(longOrder, key, TagValueProblem.TOO_LONG, 3).assert().describedAs(key)
                .isEqualTo(if (tooLong == 1L) listOf("long-tags") else emptyList<String>())
            snapshots.tagSamples(longOrder, key, TagValueProblem.TOO_LONG, 3).assert().describedAs(key)
                .isEqualTo(if (tooLong == 1L) listOf("long-order") else emptyList<String>())
        }
    }

    /** BSON's `undefined` converts to null, on which `$strLenBytes` alone would fail the whole count. */
    @Test
    fun `an undefined value and one that is no scalar count as empty, and fail neither the counts nor the samples`() {
        val oddOrder = NineXAggregate("odd-service", "order")
        val applied = streams.tags(oddOrder).applied
        applied.keys.assert().containsExactlyInAnyOrder("undefined", "object")
        applied.values.forEach { it.tooLong.assert().isEqualTo(0L) }
        applied.keys.forEach { streams.tagSamples(oddOrder, it, TagValueProblem.TOO_LONG, 3).assert().isEmpty() }
        // The walk measures an object's JSON text, as the conversion writes it: check --decode lists its stream.
        inMemoryStreams.tags(oddOrder).applied.getValue("object").tooLong.assert().isEqualTo(1L)
    }

    private companion object {
        /** A text of as many bytes as V10 takes of a string attribute, and one of a byte more. */
        val EXACT = "x".repeat(AccessValues.MAX_VALUE_BYTES)
        val OVER = EXACT + "x"

        val DATE = Date(1792004186903L)

        /** The tag values MongoDB holds as BSON rather than as the strings 9.x wrote, by key. */
        val BSON: Map<String, Any> = mapOf("double" to 3.0, "date" to DATE)
    }
}
