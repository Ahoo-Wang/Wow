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
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.migrate.example.NineXExample
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * What the map names, every command reads one way: the map refuses two entries that would become one, so no command
 * takes one and leaves the other unread (two entries of one 9.x aggregate, #7877; two headers kept as one request
 * fact, #7884); the conversion refuses the tags the check refuses, reading an event's mapping as the check does,
 * since the tail converts with no check (#7878); and the check, the count and the import read an integer one way
 * (#7879; MongoDB's count is held to the same rows in `MongoNineXTagsTest`). Each row is what one place answers,
 * against what it should.
 */
internal class MapOneReadingTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `what the map names is read one way`(case: String, actual: () -> Any?, expected: Any?) {
        actual().assert().describedAs(case).isEqualTo(expected)
    }

    /** The order's tags, as the conversion takes them. */
    private object Tagging : TagsMigrationFixtures() {
        /** A 9.x event of the order's that is not its tags event, but holds a tags object. */
        const val NOTED = "order_noted"

        /**
         * The order's stream of one event holding [tags], a JSON object, named [event] at [revision], then 9.x's tags
         * event of no tags when [retagged].
         */
        fun stream(
            tags: String,
            event: String = MapDrafter.TAGS_EVENT,
            revision: String = "0.0.1",
            retagged: Boolean = false,
        ): NineXStream = tagged(5, tags).let { stream ->
            val then = if (retagged) tagged(6, "{}").events else emptyList()
            stream.copy(events = stream.events.map { it.copy(name = event, revision = revision) } + then)
        }

        /** What the conversion answers for [stream] by [plan]: `converted`, or `fails:` and why, without its name. */
        private fun convertedBy(plan: MigrationPlan, stream: NineXStream): String = try {
            StreamConverter(plan).convert(stream)
            "converted"
        } catch (failure: MigrationException) {
            "fails: ${failure.message!!.substringAfter("): ")}"
        }

        /**
         * What the conversion answers for the order's stream of one event holding [tags], a JSON object, named [event],
         * then 9.x's tags event of no tags when [retagged], the map changed by [change]: `converted`, or `fails:` and
         * why, without the stream's name.
         */
        fun converted(
            tags: String,
            event: String = MapDrafter.TAGS_EVENT,
            retagged: Boolean = false,
            change: AggregateMapping.() -> AggregateMapping = { this },
        ): String = convertedBy(MigrationPlan(map(change), manifest), stream(tags, event, retagged = retagged))

        /**
         * The `tags` field of the payload the conversion writes for the order's event [event] holding [tags], a JSON
         * object, the map changed by [change].
         */
        fun kept(tags: String, event: String, change: AggregateMapping.() -> AggregateMapping): String? {
            val record = StreamConverter(MigrationPlan(map(change), manifest)).convert(stream(tags, event))
            return json(record.events.single().body).get(TAGS)?.toString()
        }

        /**
         * What the check and the conversion answer for one store, the order's example streams and the stream [stream]
         * makes of [tags], [event], [revision] and [retagged], the map changed by [change]: each problem of the check,
         * then the conversion's answer.
         */
        fun checkedAndConverted(
            tags: String,
            event: String = MapDrafter.TAGS_EVENT,
            revision: String = "0.0.1",
            retagged: Boolean = false,
            change: AggregateMapping.() -> AggregateMapping,
        ): List<String> {
            val stream = stream(tags, event, revision, retagged)
            val plan = MigrationPlan(map(change), manifest)
            val source = InMemoryNineXEventSource(streams + stream)
            val report = MappingCheck(plan)
                .check(source.inventory(), tags = TagReader.of(source, InMemoryNineXSnapshotSource(events = source)))
            return report.problems.map { "check: $it" } + "conversion: ${convertedBy(plan, stream)}"
        }

        /** The order's map, 9.x's tags event mapped by [mappings] instead. */
        fun tagsEvent(vararg mappings: EventMapping): AggregateMapping.() -> AggregateMapping = {
            copy(events = events.filter { it.from != MapDrafter.TAGS_EVENT } + mappings)
        }

        /** The order's map, every tag key it maps to an attribute mapped as derived. */
        val derived: AggregateMapping.() -> AggregateMapping = {
            copy(tags = tags.map { if (it.to != null) it.copy(source = TagSource.DERIVED) else it })
        }

        /** The order's map, 9.x's tags event mapped without `"tags": true`. */
        val untagged: AggregateMapping.() -> AggregateMapping = {
            copy(events = events.map { if (it.from == MapDrafter.TAGS_EVENT) it.copy(tags = false) else it })
        }

        /** The order's map, its event [NOTED] mapped by [mapping]. */
        fun noted(mapping: EventMapping): AggregateMapping.() -> AggregateMapping = { copy(events = events + mapping) }
    }

    companion object {
        private val order = NineXAggregate("example-service", "order")
        private val level = AccessAttributeManifest("level", AccessAttributeManifest.Type.INTEGER)

        /** What the map answers to being read as [map] makes it: `read`, or `refused:` and why. */
        private fun read(map: () -> MigrationMap): String = try {
            map()
            "read"
        } catch (refused: IllegalArgumentException) {
            "refused: ${refused.message}"
        }

        /**
         * How a 9.x tag value is read as an integer, by the walk's count ([TagValueStats.of]) and by the import of an
         * integer attribute ([TagValues.valueOf]): its `notInteger` count, and the value written or `refused`.
         */
        private fun integer(value: String): Pair<Int, Any?> = TagValueStats.of(listOf(value)).notInteger.toInt() to
            runCatching { TagValues.valueOf(level, listOf(value)) }.getOrElse { "refused" }

        private fun row(case: String, actual: () -> Any?, expected: Any?) = Arguments.of(case, actual, expected)

        @JvmStatic
        fun rows(): List<Arguments> =
            mapRows() + duplicateEntryRows() + exclusionRows() + tagsEventRows() + userEventRows() +
                checkRows() + revisionRows() + integerRows()

        private fun mapRows(): List<Arguments> = listOf(
            row(
                "the map: one 9.x aggregate mapped twice (#7877)",
                {
                    read {
                        NineXExample.map.let { map ->
                            map.copy(aggregates = map.aggregates + map.aggregates.single { it.source() == order })
                        }
                    }
                },
                "refused: migration-map.json maps the 9.x aggregates [example-service.order] twice: one entry each.",
            ),
            row(
                "the map: two 9.x headers kept as one request fact (#7884)",
                { read { MigrationMap(1, emptyList(), mapOf("app_id" to "app", "app-id" to "app")) } },
                "refused: migration-map.json renames several 9.x headers to one request fact: app from app-id, app_id.",
            ),
            row(
                "the map: a 9.x header renamed into V10's wow. framework namespace (#7971)",
                { read { MigrationMap(1, emptyList(), mapOf("x" to "wow.migrate.owner")) } },
                "refused: migration-map.json renames a 9.x header into V10's reserved framework namespace " +
                    "(wow., wow-): [wow.migrate.owner].",
            ),
            row(
                "the map: a 9.x header renamed into V10's Wow- framework namespace, any case (#7971)",
                { read { MigrationMap(1, emptyList(), mapOf("x" to "WOW-Custom")) } },
                "refused: migration-map.json renames a 9.x header into V10's reserved framework namespace " +
                    "(wow., wow-): [WOW-Custom].",
            ),
            row(
                "the map: duplicate JSON property keys in migration-map.json (#7971)",
                {
                    try {
                        MigrationMap.read(
                            """{"format":1,"aggregates":[],"headers":{"app_id":"app","app_id":"appId"}}""",
                        )
                        "read"
                    } catch (refused: Exception) {
                        if (refused.message.orEmpty().contains("Duplicate Object property")) {
                            "refused: duplicate key"
                        } else {
                            refused.message
                        }
                    }
                },
                "refused: duplicate key",
            ),
            row(
                "the map: each 9.x aggregate once, each header a request fact of its own",
                { read { NineXExample.map.copy(headers = mapOf("app_id" to "app", "app-id" to "appId")) } },
                "read",
            ),
        )

        private fun withOrder(change: AggregateMapping.() -> AggregateMapping): MigrationMap =
            NineXExample.map.copy(
                aggregates = NineXExample.map.aggregates.map { if (it.source() == order) it.change() else it },
            )

        private fun duplicateEntryRows(): List<Arguments> = listOf(
            row(
                "the map: one command mapped twice in an aggregate (#7971)",
                { read { withOrder { copy(commands = commands + commands.first()) } } },
                "refused: example-service.order maps the 9.x commands [create_order] twice: one entry each.",
            ),
            row(
                "the map: one event at one revision mapped twice in an aggregate (#7971)",
                { read { withOrder { copy(events = events + events.first()) } } },
                "refused: example-service.order maps the 9.x events [order_created@0.0.1] twice: one entry each.",
            ),
            row(
                "the map: one PrepareKey mapped twice in one aggregate (#7971)",
                {
                    val key = ReservationMapping("order_no", "order.no", ownerId = "orderId")
                    read { withOrder { copy(reservations = listOf(key, key)) } }
                },
                "refused: example-service.order maps the 9.x PrepareKeys [order_no] twice: one entry each.",
            ),
            row(
                "the map: one PrepareKey mapped in two aggregates (#7971)",
                {
                    val key = ReservationMapping("shared_key", "shared.key", ownerId = "id")
                    read {
                        NineXExample.map.copy(
                            aggregates = NineXExample.map.aggregates.map { it.copy(reservations = listOf(key)) },
                        )
                    }
                },
                "refused: migration-map.json maps the 9.x PrepareKeys [shared_key] twice: one entry each.",
            ),
            row(
                "the map: one processor mapped twice (#7971)",
                {
                    read {
                        MigrationMap(
                            1,
                            emptyList(),
                            subscriptions = listOf(
                                SubscriptionMapping("example-service.CartSaga"),
                                SubscriptionMapping("example-service.CartSaga", to = "BasketSaga"),
                            ),
                        )
                    }
                },
                "refused: migration-map.json maps the 9.x processors [example-service.CartSaga] twice: one entry each.",
            ),
        )

        private fun exclusionRows(): List<Arguments> = listOf(
            row(
                "the map: one entry excluded twice (#7971)",
                {
                    read {
                        MigrationMap(
                            1,
                            emptyList(),
                            excluded = listOf(
                                Exclusion(aggregate = "example-service.archive", reason = "Gone"),
                                Exclusion(aggregate = "example-service.archive", reason = "Gone, twice"),
                            ),
                        )
                    }
                },
                "refused: migration-map.json excludes [9.x aggregate example-service.archive] twice: one entry each.",
            ),
            row(
                "the map: an aggregate both mapped and excluded (#7971)",
                {
                    read {
                        NineXExample.map.copy(
                            excluded = listOf(Exclusion(aggregate = "example-service.order", reason = "Mapped too")),
                        )
                    }
                },
                "refused: migration-map.json both maps and excludes [9.x aggregate example-service.order].",
            ),
            row(
                "the map: a PrepareKey both mapped and excluded (#7971)",
                {
                    val key = ReservationMapping("order_no", "order.no", ownerId = "orderId")
                    read {
                        NineXExample.map.copy(
                            aggregates = NineXExample.map.aggregates.map {
                                if (it.source() == order) it.copy(reservations = listOf(key)) else it
                            },
                            excluded = listOf(Exclusion(prepareKey = "order_no", reason = "Mapped too")),
                        )
                    }
                },
                "refused: migration-map.json both maps and excludes [9.x PrepareKey order_no].",
            ),
        )

        private fun tagsEventRows(): List<Arguments> = listOf(
            row(
                "a tags event: a key the map does not name (#7878)",
                { Tagging.converted("""{"region": ["east"], "cost_center": ["42"]}""") },
                "fails: the 9.x tag key cost_center has no tag mapping: map it to the V10 access attribute it " +
                    "becomes, or leave it out with a reason.",
            ),
            row(
                "a tags event: a key mapped as DERIVED",
                { Tagging.converted("""{"region": ["east"], "channel": ["web"]}""") },
                "fails: the 9.x tag key channel is mapped as DERIVED, but the tags event wrote it: map it as BOTH or " +
                    "APPLIED.",
            ),
            row(
                "a tags event: an applied key, one applied and derived, one left out for a reason",
                { Tagging.converted("""{"region": ["east"], "level": ["3"], "legacy": ["x"]}""") },
                "converted",
            ),
            row(
                "9.x's tags event mapped without \"tags\": true",
                { Tagging.converted("""{"region": ["east"]}""", change = Tagging.untagged) },
                "fails: 9.x's tags event is mapped without \"tags\": true, so its tags would not reach the V10 attributes.",
            ),
        )

        private fun userEventRows(): List<Arguments> = listOf(
            row(
                "an event of the user's holding tags, mapped without \"tags\": true, keeps them as a field of its own",
                {
                    Tagging.kept(
                        """{"cost_center": ["42"], "channel": ["web"]}""",
                        Tagging.NOTED,
                        Tagging.noted(EventMapping(Tagging.NOTED, to = "OrderTagged")),
                    )
                },
                """{"cost_center":["42"],"channel":["web"]}""",
            ),
            row(
                "an event of the user's holding tags of an object, mapped without \"tags\": true, keeps them as they are",
                {
                    Tagging.kept(
                        """{"meta": {"by": "x"}}""",
                        Tagging.NOTED,
                        Tagging.noted(EventMapping(Tagging.NOTED, to = "OrderTagged")),
                    )
                },
                """{"meta":{"by":"x"}}""",
            ),
            row(
                "an event of the user's holding tags, dropped while the order writes attributes",
                {
                    Tagging.converted(
                        """{"region": ["east"]}""",
                        Tagging.NOTED,
                        change = Tagging.noted(EventMapping(Tagging.NOTED, drop = true)),
                    )
                },
                "fails: the event writes tags and is dropped, so the attributes [region, teams] would be lost: map it " +
                    "to the V10 event that sets them, with \"tags\": true.",
            ),
        )

        /** Rows the check and the conversion answer for one store, which must agree. */
        private fun checkRows(): List<Arguments> = listOf(
            row(
                "the check and the conversion: an event of the user's whose tags are no object, dropped while the " +
                    "order writes attributes",
                {
                    Tagging.checkedAndConverted(
                        """["east"]""",
                        Tagging.NOTED,
                        retagged = true,
                        change = Tagging.noted(EventMapping(Tagging.NOTED, drop = true)),
                    )
                },
                listOf("conversion: converted"),
            ),
            row(
                "the check and the conversion: an event of the user's holding tags, mapped plainly without \"tags\": true (#7971)",
                {
                    Tagging.checkedAndConverted(
                        """{"cost_center": ["42"], "meta": {"by": "x"}}""",
                        Tagging.NOTED,
                        retagged = true,
                        change = Tagging.noted(EventMapping(Tagging.NOTED, to = "OrderTagged")),
                    )
                },
                listOf("conversion: converted"),
            ),
            row(
                "the check and the conversion: an event holding tags that the map does not name",
                { Tagging.checkedAndConverted("""{"region": ["east"]}""", Tagging.NOTED, retagged = true) { this } },
                listOf(
                    "check: $order: the 9.x event ${Tagging.NOTED}@0.0.1 (1 events) has no mapping",
                    "conversion: fails: the 9.x event ${Tagging.NOTED}@0.0.1 has no mapping.",
                ),
            ),
        )

        /** Rows the check and the conversion answer for one store: an event's mapping by revision, a dropped one's keys. */
        private fun revisionRows(): List<Arguments> = listOf(
            row(
                "the check and the conversion: a tags event at a revision only a mapping of any revision without " +
                    "\"tags\": true reads",
                {
                    Tagging.checkedAndConverted(
                        """{"region": ["east"]}""",
                        revision = "0.0.2",
                        change = Tagging.tagsEvent(
                            EventMapping(MapDrafter.TAGS_EVENT, "0.0.1", to = "OrderTagged", tags = true),
                            EventMapping(MapDrafter.TAGS_EVENT, to = "OrderTagged"),
                        ),
                    )
                },
                listOf(
                    "check: $order: the 9.x tags event ${MapDrafter.TAGS_EVENT}@0.0.2 (1 events) is mapped without " +
                        "\"tags\": true, so the tags it wrote would not reach the V10 attributes",
                    "conversion: fails: 9.x's tags event is mapped without \"tags\": true, so its tags would not " +
                        "reach the V10 attributes.",
                ),
            ),
            row(
                "the check and the conversion: a tags event at the revision a mapping with \"tags\": true names, " +
                    "after one of any revision without",
                {
                    Tagging.checkedAndConverted(
                        """{"region": ["east"]}""",
                        change = Tagging.tagsEvent(
                            EventMapping(MapDrafter.TAGS_EVENT, to = "OrderTagged"),
                            EventMapping(MapDrafter.TAGS_EVENT, "0.0.1", to = "OrderTagged", tags = true),
                        ),
                    )
                },
                listOf("conversion: converted"),
            ),
            row(
                "the check and the conversion: an event of the user's holding a key mapped as derived, dropped while " +
                    "the order writes no attribute",
                {
                    Tagging.checkedAndConverted("""{"region": ["east"]}""", Tagging.NOTED, retagged = true) {
                        val derived = Tagging.derived(this)
                        derived.copy(events = derived.events + EventMapping(Tagging.NOTED, drop = true))
                    }
                },
                listOf(
                    "check: $order: the 9.x tag key region is mapped as DERIVED, but 1 tags events wrote it: map it " +
                        "as BOTH (V10 derives it, and leaves the values they wrote out) or APPLIED",
                    "conversion: fails: the 9.x tag key region is mapped as DERIVED, but the tags event wrote it: map " +
                        "it as BOTH or APPLIED.",
                ),
            ),
        )

        private fun integerRows(): List<Arguments> = listOf(
            "3" to (0 to 3L),
            "-0" to (0 to 0L),
            "+0009223372036854775807" to (0 to Long.MAX_VALUE),
            "9223372036854775807" to (0 to Long.MAX_VALUE),
            "-9223372036854775808" to (0 to Long.MIN_VALUE),
            "9223372036854775808" to (1 to "refused"),
            "-9223372036854775809" to (1 to "refused"),
            "12345678901234567890123" to (1 to "refused"),
            "٣" to (1 to "refused"),
            "+" to (1 to "refused"),
            "" to (1 to "refused"),
            "x" to (1 to "refused"),
        ).map { (value, expected) -> row("an integer: \"$value\" (#7879)", { integer(value) }, expected) }
    }
}
