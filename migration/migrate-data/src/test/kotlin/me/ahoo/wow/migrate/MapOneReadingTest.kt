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
 * fact, #7884); the conversion refuses the tags the check refuses, since the tail converts with no check (#7878); and
 * the check, the count and the import read an integer one way (#7879; MongoDB's count is held to the same rows in
 * `MongoNineXTagsTest`). Each row is what one place answers, against what it should.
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
         * What the conversion answers for the order's stream of one event holding [tags], a JSON object, named [event],
         * then 9.x's tags event of no tags when [retagged], the map changed by [change]: `converted`, or `fails:` and
         * why, without the stream's name.
         */
        fun converted(
            tags: String,
            event: String = MapDrafter.TAGS_EVENT,
            retagged: Boolean = false,
            change: AggregateMapping.() -> AggregateMapping = { this },
        ): String {
            val stream = tagged(5, tags).let { stream ->
                val then = if (retagged) tagged(6, "{}").events else emptyList()
                stream.copy(events = stream.events.map { it.copy(name = event) } + then)
            }
            return try {
                StreamConverter(MigrationPlan(map(change), manifest)).convert(stream)
                "converted"
            } catch (failure: MigrationException) {
                "fails: ${failure.message!!.substringAfter("): ")}"
            }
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
        fun rows(): List<Arguments> = mapRows() + tagsEventRows() + userEventRows() + integerRows()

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
                "the map: each 9.x aggregate once, each header a request fact of its own",
                { read { NineXExample.map.copy(headers = mapOf("app_id" to "app", "app-id" to "appId")) } },
                "read",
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
                    Tagging.converted(
                        """{"cost_center": ["42"], "channel": ["web"]}""",
                        Tagging.NOTED,
                        change = Tagging.noted(EventMapping(Tagging.NOTED, to = "OrderTagged")),
                    )
                },
                "converted",
            ),
            row(
                "an event of the user's holding tags, dropped while the order writes no attribute, before a retag",
                {
                    Tagging.converted("""{"region": ["east"]}""", Tagging.NOTED, retagged = true) {
                        copy(
                            tags = tags.map { if (it.to != null) it.copy(source = TagSource.DERIVED) else it },
                            events = events + EventMapping(Tagging.NOTED, drop = true),
                        )
                    }
                },
                "converted",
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
