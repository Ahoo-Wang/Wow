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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/**
 * A 9.x value is ordered and compared as what it is, wherever `migrate-data` orders or compares one: a revision as a
 * version ([NineXRevisions]: the rollback export's latest revision and its choice between two mappings, #7880), and
 * a number by its value, a non-finite double as the double it is ([StateDiff]: the comparison, #7881). Each row is
 * what one place answers, against what it should.
 */
internal class ValueOrderTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a value is ordered and compared as what it is`(case: String, actual: () -> Any?, expected: Any?) {
        actual().assert().describedAs(case).isEqualTo(expected)
    }

    companion object {
        private val order = NineXAggregate("example-service", "order")

        /** The order's third stream, `order_paid`, which the example's map names without `fromRevision`. */
        private val paid by lazy {
            StreamConverter(plan()) { NineXExample.IMPORTED_AT }.convert(NineXExample.stream("order-stream-v3.json"))
        }

        private fun plan(map: MigrationMap = NineXExample.map) = MigrationPlan(map, NineXExample.manifest)

        /** The revision the rollback export writes `order_paid` at, the 9.x store holding it at [revisions]. */
        private fun exportedAt(vararg revisions: String): String =
            StreamReverter(plan()) { _, _ -> revisions.toList() }.revert(paid).events.single().revision

        /**
         * The revision and body the rollback export writes the owner transfer with, two mappings reaching it: one from
         * `0.0.9`, its field `formerOwner`, and one from `0.0.10`, its field `toOwnerId`.
         */
        private fun transferExported(): Pair<String, String> {
            val map = NineXExample.map.copy(
                aggregates = NineXExample.map.aggregates.map { aggregate ->
                    if (aggregate.source() != order) {
                        aggregate
                    } else {
                        aggregate.copy(
                            events = aggregate.events + listOf("0.0.9" to "formerOwner", "0.0.10" to "toOwnerId")
                                .map { (revision, field) ->
                                    EventMapping(
                                        from = "owner_transferred",
                                        fromRevision = revision,
                                        to = Lifecycle.OWNER_TRANSFERRED,
                                        fields = mapOf(field to "ownerId"),
                                    )
                                },
                        )
                    }
                },
            )
            val transferred = paid.copyWith(
                events = listOf(EventRecord(Lifecycle.OWNER_TRANSFERRED, 1, """{"ownerId":"customer-2"}""")),
                scope = Scope("customer-2", null),
            )
            val event = StreamReverter(plan(map)) { _, _ -> emptyList() }.revert(transferred).events.single()
            return event.revision to event.body.toString()
        }

        private fun sorted(vararg revisions: String): List<String> = revisions.sortedWith(NineXRevisions)

        /** A state whose field `ratio` holds [value]: a 9.x snapshot read from MongoDB holds a double as it is. */
        private fun ratio(value: Any?): ObjectNode =
            WowJson.mapper.createObjectNode().set("ratio", WowJson.mapper.valueToTree<JsonNode>(value))

        /** The paths at which the 9.x state `ratio: nineX` and the V10 state `ratio: v10` differ. */
        private fun differ(nineX: Any?, v10: Any?): List<String> =
            StateDiff.diff(ratio(nineX), ratio(v10)).map { it.path }

        /** No difference. */
        private val NONE = emptyList<String>()

        /** A difference at `ratio`. */
        private val RATIO = listOf("ratio")

        private val ROWS: List<Triple<String, () -> Any?, Any?>> = listOf(
            // The rollback export, #7880.
            Triple("the export's latest revision: 0.0.10 after 0.0.9", { exportedAt("0.0.9", "0.0.10") }, "0.0.10"),
            Triple("the export's latest revision: 10.0.0 after 9.0.0", { exportedAt("9.0.0", "10.0.0") }, "10.0.0"),
            Triple("the export's latest revision: one the store holds", { exportedAt("0.0.2") }, "0.0.2"),
            Triple(
                "of two mappings, the one of the later fromRevision gives the export its fields",
                { transferExported() },
                "0.0.10" to """{"toOwnerId":"customer-2"}""",
            ),
            // Revisions as versions.
            Triple(
                "revisions: numbers by their value, leading zeros left out",
                { sorted("0.0.10", "10.0.0", "0.0.9", "9.0.0", "0.0.010", "0.1") },
                listOf("0.0.9", "0.0.010", "0.0.10", "0.1", "9.0.0", "10.0.0"),
            ),
            Triple(
                "revisions: one that ends first is the earlier, then the text; a part no number after the numbers",
                { sorted("1.0.1", "1.00", "1.x", "1.0-rc", "1.0", "", "1.0.1-rc", "1.10") },
                listOf("1.0", "1.00", "1.0.1", "1.0.1-rc", "1.10", "1.0-rc", "1.x", ""),
            ),
            Triple(
                "revisions: a number before a part that is none, either way round",
                { listOf(NineXRevisions.compare("1.0", "1.x"), NineXRevisions.compare("1.x", "1.0")) },
                listOf(-1, 1),
            ),
            // The comparison of states, #7881.
            Triple("a state: NaN against NaN is no difference", { differ(Double.NaN, Double.NaN) }, NONE),
            Triple(
                "a state: an infinity against the same, double or float, is none",
                { differ(Double.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY) },
                NONE,
            ),
            Triple("a state: a float NaN against a double NaN is none", { differ(Double.NaN, Float.NaN) }, NONE),
            Triple("a state: NaN against 1 is a difference", { differ(Double.NaN, 1.0) }, RATIO),
            Triple("a state: 1 against an infinity is one", { differ(1, Double.POSITIVE_INFINITY) }, RATIO),
            Triple(
                "a state: one infinity against the other is one",
                { differ(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY) },
                RATIO,
            ),
            Triple("a state: NaN against an infinity is one", { differ(Double.NaN, Double.POSITIVE_INFINITY) }, RATIO),
            Triple("a state: NaN against no field is one", { differ(Double.NaN, null) }, RATIO),
            Triple("a state: no field against 1 is one", { differ(null, 1) }, RATIO),
            Triple(
                "a state: a decimal past a double's range against the infinity it reads as is one",
                { differ(BigDecimal("1e400"), Double.POSITIVE_INFINITY) },
                RATIO,
            ),
            Triple(
                "a state: an infinity against the decimal past a double's range that reads as it is one",
                { differ(Double.NEGATIVE_INFINITY, BigDecimal("-1e400")) },
                RATIO,
            ),
            // What the comparison already answers, which the rows above hold to.
            Triple(
                "a state: the 9.x 25.00, a Decimal128, against the V10 25.0 is none",
                { differ(BigDecimal("25.00"), 25.0) },
                NONE,
            ),
            Triple("a state: 2 against 2.0 is none", { differ(2, 2.0) }, NONE),
            Triple(
                // 9.x stored a float through `convertValue` with USE_BIG_DECIMAL_FOR_FLOATS: its double's decimal.
                "a state: a V10 float against the decimal 9.x stored for it is none",
                { differ(BigDecimal("0.10000000149011612"), 0.1f) },
                NONE,
            ),
            Triple("a state: the string 1 against the number 1 is one", { differ("1", 1) }, RATIO),
            Triple("a state: the number 1 against the string 1 is one", { differ(1, "1") }, RATIO),
        )

        @JvmStatic
        fun rows(): List<Arguments> = ROWS.map { (case, actual, expected) -> Arguments.of(case, actual, expected) }
    }
}
