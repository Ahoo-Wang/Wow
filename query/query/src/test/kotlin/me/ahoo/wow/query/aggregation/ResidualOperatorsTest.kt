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

package me.ahoo.wow.query.aggregation

import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RunningFunction
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Instant

class ResidualOperatorsTest {
    private val day = AggregationGroup.DateHistogram(QueryField("createdAt"), "day", AggregationDateUnit.DAY)
    private val day1 = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
    private val day4 = Instant.parse("2026-01-04T00:00:00Z").toEpochMilli()

    @Test
    fun `dense fill rows carry empty metric semantics between real buckets`() {
        runTest {
            val fill = DateHistogramFill(
                day,
                listOf(
                    AggregationMetric.Count("count"),
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("n")),
                        "total"
                    ),
                ),
            )
            val rows = fill.fill(flowOf(bucket(day1, 2), bucket(day4, 1))).toList()
            rows.map { it["day"].longValue() }.assert()
                .containsExactly(day1, day1 + DAY_MILLIS, day1 + 2 * DAY_MILLIS, day4)
            rows.subList(1, 3).forEach { row ->
                row["count"].longValue().assert().isZero()
                row["total"].isNull.assert().isTrue()
            }
        }
    }

    @Test
    fun `dense fill between keys a store placed off the core's sequence ends, each bucket once and in order`() {
        runTest {
            // Africa/Monrovia, 1972-01-07: a store whose offsets are whole minutes keys -00:44:30's minutes at :00, 30 s
            // off the core's :30; the core fills between them with its own sequence, across the 00:44:30 transition.
            val minute = AggregationGroup.DateHistogram(
                QueryField("createdAt"),
                "minute",
                AggregationDateUnit.MINUTE,
                "Africa/Monrovia",
            )
            val keys = listOf(
                "1972-01-07T00:42:00Z", // the store's
                "1972-01-07T00:42:30Z",
                "1972-01-07T00:43:30Z",
                "1972-01-07T00:44:30Z", // the transition
                "1972-01-07T00:45:00Z",
                "1972-01-07T00:46:00Z", // the store's
            ).map { Instant.parse(it).toEpochMilli() }
            val fill = DateHistogramFill(minute, listOf(AggregationMetric.Count("count")))
            fill.fill(flowOf(bucket(keys.first(), 1, "minute"), bucket(keys.last(), 1, "minute")))
                .map { it["minute"].longValue() }.toList().assert().containsExactlyElementsOf(keys)
            fill.fill(flowOf(bucket(keys.last(), 1, "minute"), bucket(keys.first(), 1, "minute")))
                .map { it["minute"].longValue() }.toList().assert().containsExactlyElementsOf(keys.reversed())
        }
    }

    @Test
    fun `dense fill does not insert phantom rows across Africa Casablanca tzdata drift and fills genuine gaps`() {
        runTest {
            val casablancaDay = AggregationGroup.DateHistogram(
                QueryField("createdAt"),
                "day",
                AggregationDateUnit.DAY,
                "Africa/Casablanca",
            )
            val fill = DateHistogramFill(casablancaDay, listOf(AggregationMetric.Count("count")))
            val oct10 = Instant.parse("2026-10-09T23:00:00Z").toEpochMilli()
            val oct11 = Instant.parse("2026-10-10T23:00:00Z").toEpochMilli()
            val oct13 = Instant.parse("2026-10-12T23:00:00Z").toEpochMilli()

            // Adjacent store days under tzdata drift emit no phantom empty row in either direction.
            fill.fill(flowOf(bucket(oct10, 2), bucket(oct11, 3)))
                .map { it["day"].longValue() to it["count"].longValue() }.toList()
                .assert().containsExactly(oct10 to 2L, oct11 to 3L)
            fill.fill(flowOf(bucket(oct11, 3), bucket(oct10, 2)))
                .map { it["day"].longValue() to it["count"].longValue() }.toList()
                .assert().containsExactly(oct11 to 3L, oct10 to 2L)

            // Genuine 2-day gap under tzdata drift fills exactly 2 empty days, strictly monotonic and symmetric.
            val asc = fill.fill(flowOf(bucket(oct10, 2), bucket(oct13, 1))).toList()
            val desc = fill.fill(flowOf(bucket(oct13, 1), bucket(oct10, 2))).toList()
            val ascKeys = asc.map { it["day"].longValue() }
            ascKeys.assert().hasSize(4)
            ascKeys.zipWithNext().all { (a, b) -> a < b }.assert().isTrue()
            asc.map { it["count"].longValue() }.assert().containsExactly(2L, 0L, 0L, 1L)
            desc.map { it["day"].longValue() }.assert().containsExactlyElementsOf(ascKeys.reversed())

            // Across the 2026-09-20 change itself: consecutive store days emit 0 phantom rows, a skipped day emits 1.
            val sep20 = Instant.parse("2026-09-19T23:00:00Z").toEpochMilli()
            val sep21 = Instant.parse("2026-09-20T23:00:00Z").toEpochMilli()
            val sep22 = Instant.parse("2026-09-21T23:00:00Z").toEpochMilli()
            fill.fill(flowOf(bucket(sep20, 1), bucket(sep21, 1), bucket(sep22, 1)))
                .map { it["day"].longValue() }.toList()
                .assert().containsExactly(sep20, sep21, sep22)
            fill.fill(flowOf(bucket(sep20, 1), bucket(sep22, 1)))
                .map { it["count"].longValue() }.toList()
                .assert().containsExactly(1L, 0L, 1L)
        }
    }

    @Test
    fun `dense fill handles off-grid drift in both directions across calendar and sub-day units`() {
        runTest {
            suspend fun keysOf(unit: AggregationDateUnit, zone: String, vararg instants: String): List<String> {
                val group = AggregationGroup.DateHistogram(QueryField("createdAt"), "b", unit, zone)
                val fill = DateHistogramFill(group, listOf(AggregationMetric.Count("count")))
                val input = instants.map { bucket(Instant.parse(it).toEpochMilli(), 1, "b") }
                val asc = fill.fill(flowOf(*input.toTypedArray()))
                    .map { Instant.ofEpochMilli(it["b"].longValue()).toString() }.toList()
                val desc = fill.fill(flowOf(*input.reversed().toTypedArray()))
                    .map { Instant.ofEpochMilli(it["b"].longValue()).toString() }.toList()
                desc.assert().describedAs("$unit $zone DESC").containsExactlyElementsOf(asc.reversed())
                return asc
            }

            // Store +01:00 vs JVM UTC (-1h off-grid): DAY, WEEK, MONTH, QUARTER, YEAR.
            keysOf(AggregationDateUnit.DAY, "UTC", "2026-10-09T23:00:00Z", "2026-10-12T23:00:00Z")
                .assert().containsExactly(
                    "2026-10-09T23:00:00Z",
                    "2026-10-11T00:00:00Z",
                    "2026-10-12T00:00:00Z",
                    "2026-10-12T23:00:00Z",
                )
            keysOf(AggregationDateUnit.WEEK, "UTC", "2026-10-04T23:00:00Z", "2026-10-11T23:00:00Z")
                .assert().containsExactly("2026-10-04T23:00:00Z", "2026-10-11T23:00:00Z")
            keysOf(AggregationDateUnit.WEEK, "UTC", "2026-10-04T23:00:00Z", "2026-10-18T23:00:00Z")
                .assert().containsExactly("2026-10-04T23:00:00Z", "2026-10-12T00:00:00Z", "2026-10-18T23:00:00Z")
            keysOf(AggregationDateUnit.MONTH, "UTC", "2026-09-30T23:00:00Z", "2026-10-31T23:00:00Z")
                .assert().containsExactly("2026-09-30T23:00:00Z", "2026-10-31T23:00:00Z")
            keysOf(AggregationDateUnit.MONTH, "UTC", "2026-09-30T23:00:00Z", "2026-11-30T23:00:00Z")
                .assert().containsExactly("2026-09-30T23:00:00Z", "2026-11-01T00:00:00Z", "2026-11-30T23:00:00Z")
            keysOf(AggregationDateUnit.QUARTER, "UTC", "2026-06-30T23:00:00Z", "2026-12-31T23:00:00Z")
                .assert().containsExactly("2026-06-30T23:00:00Z", "2026-10-01T00:00:00Z", "2026-12-31T23:00:00Z")
            keysOf(AggregationDateUnit.YEAR, "UTC", "2026-12-31T23:00:00Z", "2028-12-31T23:00:00Z")
                .assert().containsExactly("2026-12-31T23:00:00Z", "2028-01-01T00:00:00Z", "2028-12-31T23:00:00Z")

            // Opposite drift: Store UTC vs JVM +01:00 (+1h off-grid).
            keysOf(AggregationDateUnit.DAY, "+01:00", "2026-10-10T00:00:00Z", "2026-10-11T00:00:00Z")
                .assert().containsExactly("2026-10-10T00:00:00Z", "2026-10-11T00:00:00Z")
            keysOf(AggregationDateUnit.DAY, "+01:00", "2026-10-10T00:00:00Z", "2026-10-13T00:00:00Z")
                .assert().containsExactly(
                    "2026-10-10T00:00:00Z",
                    "2026-10-10T23:00:00Z",
                    "2026-10-11T23:00:00Z",
                    "2026-10-13T00:00:00Z",
                )

            // Sub-day HOUR drift: 30-minute tie (+08:30 vs +09:00) and 15-minute drift.
            keysOf(AggregationDateUnit.HOUR, "+09:00", "2026-10-10T00:30:00Z", "2026-10-10T01:30:00Z")
                .assert().containsExactly("2026-10-10T00:30:00Z", "2026-10-10T01:30:00Z")
            keysOf(AggregationDateUnit.HOUR, "+09:00", "2026-10-10T00:30:00Z", "2026-10-10T03:30:00Z")
                .assert().containsExactly(
                    "2026-10-10T00:30:00Z",
                    "2026-10-10T01:00:00Z",
                    "2026-10-10T02:00:00Z",
                    "2026-10-10T03:30:00Z",
                )
            keysOf(AggregationDateUnit.HOUR, "UTC", "2026-10-10T00:45:00Z", "2026-10-10T01:45:00Z")
                .assert().containsExactly("2026-10-10T00:45:00Z", "2026-10-10T01:45:00Z")

            // Duplicate keys and keys snapping to the same nearest bucket insert no fill rows.
            keysOf(AggregationDateUnit.DAY, "UTC", "2026-10-10T00:00:00Z", "2026-10-10T00:00:00Z")
                .assert().containsExactly("2026-10-10T00:00:00Z", "2026-10-10T00:00:00Z")
            keysOf(AggregationDateUnit.DAY, "UTC", "2026-10-09T23:00:00Z", "2026-10-10T01:00:00Z")
                .assert().containsExactly("2026-10-09T23:00:00Z", "2026-10-10T01:00:00Z")
        }
    }

    @Test
    fun `dense fill keeps standard 23-hour spring-forward and 25-hour fall-back DST transitions intact`() {
        runTest {
            val nyDay = AggregationGroup.DateHistogram(
                QueryField("createdAt"),
                "day",
                AggregationDateUnit.DAY,
                "America/New_York",
            )
            val fillDay = DateHistogramFill(nyDay, listOf(AggregationMetric.Count("count")))
            // Spring-forward (2025-03-09 is 23h): gap fills the exact 23h day.
            val mar08 = Instant.parse("2025-03-08T05:00:00Z").toEpochMilli()
            val mar09 = Instant.parse("2025-03-09T05:00:00Z").toEpochMilli()
            val mar10 = Instant.parse("2025-03-10T04:00:00Z").toEpochMilli()
            fillDay.fill(flowOf(bucket(mar08, 1), bucket(mar10, 2)))
                .map { it["day"].longValue() }.toList()
                .assert().containsExactly(mar08, mar09, mar10)
            fillDay.fill(flowOf(bucket(mar09, 1), bucket(mar10, 2)))
                .map { it["day"].longValue() }.toList()
                .assert().containsExactly(mar09, mar10)

            // Fall-back (2025-11-02 is 25h): gap fills the exact 25h day.
            val nov01 = Instant.parse("2025-11-01T04:00:00Z").toEpochMilli()
            val nov02 = Instant.parse("2025-11-02T04:00:00Z").toEpochMilli()
            val nov03 = Instant.parse("2025-11-03T05:00:00Z").toEpochMilli()
            fillDay.fill(flowOf(bucket(nov01, 1), bucket(nov03, 2)))
                .map { it["day"].longValue() }.toList()
                .assert().containsExactly(nov01, nov02, nov03)
            fillDay.fill(flowOf(bucket(nov02, 1), bucket(nov03, 2)))
                .map { it["day"].longValue() }.toList()
                .assert().containsExactly(nov02, nov03)

            // Hourly fall-back repeats local 01:00 as two distinct UTC buckets (05:00Z and 06:00Z).
            val nyHour = AggregationGroup.DateHistogram(
                QueryField("createdAt"),
                "hour",
                AggregationDateUnit.HOUR,
                "America/New_York",
            )
            val fillHour = DateHistogramFill(nyHour, listOf(AggregationMetric.Count("count")))
            val h04 = Instant.parse("2025-11-02T04:00:00Z").toEpochMilli()
            val h05 = Instant.parse("2025-11-02T05:00:00Z").toEpochMilli()
            val h06 = Instant.parse("2025-11-02T06:00:00Z").toEpochMilli()
            val h07 = Instant.parse("2025-11-02T07:00:00Z").toEpochMilli()
            fillHour.fill(flowOf(bucket(h04, 1, "hour"), bucket(h07, 2, "hour")))
                .map { it["hour"].longValue() }.toList()
                .assert().containsExactly(h04, h05, h06, h07)
        }
    }

    @Test
    fun `dense fill follows a descending stream`() {
        runTest {
            DateHistogramFill(day, listOf(AggregationMetric.Count("count")))
                .fill(flowOf(bucket(day4, 1), bucket(day1, 2)))
                .map { it["day"].longValue() }
                .toList()
                .assert().containsExactly(day4, day4 - DAY_MILLIS, day4 - 2 * DAY_MILLIS, day1)
        }
    }

    @Test
    fun `dense fill passes a row without a key through and keeps the previous key`() {
        runTest {
            val keyless = json("""{"day":null,"count":5}""")
            DateHistogramFill(day, listOf(AggregationMetric.Count("count")))
                .fill(flowOf(bucket(day1, 2), keyless, bucket(day1 + 2 * DAY_MILLIS, 1)))
                .map { it["count"].longValue() }
                .toList()
                .assert().containsExactly(2L, 5L, 0L, 1L)
        }
    }

    @Test
    fun `dense fill generates gap rows on demand`() {
        runTest {
            val second = AggregationGroup.DateHistogram(QueryField("createdAt"), "day", AggregationDateUnit.SECOND)
            DateHistogramFill(second, listOf(AggregationMetric.Count("count")))
                .fill(flowOf(bucket(0, 1), bucket(365L * DAY_MILLIS, 1)))
                .take(3)
                .map { it["day"].longValue() }
                .toList()
                .assert().containsExactly(0L, 1_000L, 2_000L)
        }
    }

    @Test
    fun `a dense date part is completed to its domain in either direction`() {
        runTest {
            val weekday = AggregationGroup.DatePart(QueryField("createdAt"), "weekday", AggregationDatePart.DAY_OF_WEEK)
            val rows = flowOf(json("""{"weekday":3,"count":2}"""))
            DatePartFill(weekday, Sort.Direction.ASC, listOf(AggregationMetric.Count("count"))).fill(rows)
                .map { it["weekday"].intValue() to it["count"].longValue() }.toList()
                .assert().containsExactly(1 to 0L, 2 to 0L, 3 to 2L, 4 to 0L, 5 to 0L, 6 to 0L, 7 to 0L)
            DatePartFill(weekday, Sort.Direction.DESC, listOf(AggregationMetric.Count("count"))).fill(rows)
                .map { it["weekday"].intValue() }.toList()
                .assert().containsExactly(7, 6, 5, 4, 3, 2, 1)
        }
    }

    @Test
    fun `fill rows take part in HAVING like real rows`() {
        runTest {
            val fill = DateHistogramFill(day, listOf(AggregationMetric.Count("count")))
            val having = HavingExpression.Condition.of("count", ComparisonOperator.GT, 0.0)
            fill.fill(flowOf(bucket(day1, 2), bucket(day4, 1)))
                .filter { it.matchesHaving(having) }
                .map { it["day"].longValue() }
                .toList()
                .assert().containsExactly(day1, day4)
            fill.fill(flowOf(bucket(day1, 2), bucket(day4, 1)))
                .filter { it.matchesHaving(HavingExpression.IsNull("missing")) }
                .count()
                .assert().isEqualTo(4)
        }
    }

    @Test
    fun `HAVING fails every comparison on a null metric`() {
        val row = json("""{"count":null}""")
        row.matchesHaving(HavingExpression.Condition.of("count", ComparisonOperator.NE, 1.0)).assert().isFalse()
        row.matchesHaving(HavingExpression.Between.of("count", 0.0, 2.0)).assert().isFalse()
        row.matchesHaving(HavingExpression.In.of("count", listOf(1.0))).assert().isFalse()
        row.matchesHaving(HavingExpression.IsNull("count")).assert().isTrue()
        row.matchesHaving(HavingExpression.IsNull("count", negated = true)).assert().isFalse()
        json("{}").matchesHaving(HavingExpression.Condition.of("count", ComparisonOperator.EQ, 1.0)).assert().isFalse()
    }

    @Test
    fun `HAVING compares, ranges and combines a metric`() {
        val row = json("""{"count":3}""")
        listOf(
            ComparisonOperator.EQ to 3.0,
            ComparisonOperator.NE to 2.0,
            ComparisonOperator.GT to 2.0,
            ComparisonOperator.GTE to 3.0,
            ComparisonOperator.LT to 4.0,
            ComparisonOperator.LTE to 3.0,
        ).forEach { (operator, value) ->
            row.matchesHaving(HavingExpression.Condition.of("count", operator, value)).assert().isTrue()
            row.matchesHaving(HavingExpression.Condition.of("count", operator, value + 10)).assert()
                .isEqualTo(operator in setOf(ComparisonOperator.NE, ComparisonOperator.LT, ComparisonOperator.LTE))
        }
        row.matchesHaving(HavingExpression.Between.of("count", 3.0, 4.0)).assert().isTrue()
        row.matchesHaving(HavingExpression.Between.of("count", 4.0, 5.0)).assert().isFalse()
        row.matchesHaving(HavingExpression.In.of("count", listOf(1.0, 3.0))).assert().isTrue()
        val matches = HavingExpression.IsNull("count", negated = true)
        val fails = HavingExpression.IsNull("count")
        row.matchesHaving(HavingExpression.And(listOf(matches, fails))).assert().isFalse()
        row.matchesHaving(HavingExpression.Or(listOf(fails, matches))).assert().isTrue()
    }

    @Test
    fun `HAVING ranges and lists an exact metric exactly and a double metric in doubles`() {
        // 2^53 + 1 and a third to 19 digits, exactly: neither is the double it rounds to (#7590).
        val exact = json("""{"sum":9007199254740993,"mean":0.3333333333333333333}""")
        exact.matchesHaving(HavingExpression.Between.of("sum", 0.0, 9007199254740992.0)).assert().isFalse()
        exact.matchesHaving(HavingExpression.In.of("sum", listOf(9007199254740992.0))).assert().isFalse()
        exact.matchesHaving(HavingExpression.Between.of("mean", 0.0, 1.0 / 3)).assert().isFalse()
        exact.matchesHaving(HavingExpression.In.of("mean", listOf(1.0 / 3))).assert().isFalse()
        // A double metric meets the operand's double: 0.1 + 0.2 is the double 0.30000000000000004.
        val double = WowJson.mapper.createObjectNode().put("total", 0.1 + 0.2)
        double.matchesHaving(HavingExpression.In.of("total", listOf(0.30000000000000004))).assert().isTrue()
        double.matchesHaving(HavingExpression.Between.of("total", 0.30000000000000004, 1.0)).assert().isTrue()
        // A NaN metric has no order: only NE holds, as in doubles.
        val nan = WowJson.mapper.createObjectNode().put("total", Double.NaN)
        ComparisonOperator.entries.forEach { operator ->
            nan.matchesHaving(HavingExpression.Condition.of("total", operator, 1.0)).assert()
                .isEqualTo(operator == ComparisonOperator.NE)
        }
    }

    @Test
    fun `HAVING meets an exact metric with the number the operand's text spells, a double metric with its double`() {
        // 2^53 + 1 and 2^53, exactly (#9037).
        val past = json("""{"sum":9007199254740993}""")
        val below = json("""{"sum":9007199254740992}""")
        val operand = BigDecimal("9007199254740993")
        past.matchesHaving(HavingExpression.Condition.of("sum", ComparisonOperator.EQ, operand)).assert().isTrue()
        past.matchesHaving(HavingExpression.Condition.of("sum", ComparisonOperator.GT, operand)).assert().isFalse()
        below.matchesHaving(HavingExpression.Condition.of("sum", ComparisonOperator.EQ, operand)).assert().isFalse()
        below.matchesHaving(HavingExpression.Condition.of("sum", ComparisonOperator.LT, operand)).assert().isTrue()
        past.matchesHaving(HavingExpression.Between.of("sum", operand, operand)).assert().isTrue()
        below.matchesHaving(HavingExpression.In.of("sum", listOf(operand))).assert().isFalse()
        // A double metric meets the operand's double, whatever digits past it the text carries.
        val double = WowJson.mapper.createObjectNode().put("total", 0.1 + 0.2)
        double.matchesHaving(
            HavingExpression.Condition.of("total", ComparisonOperator.EQ, BigDecimal("0.300000000000000044"))
        )
            .assert().isTrue()
        // An operand past every store's digits is its double, 0, as it was compared before.
        json("""{"sum":0}""").matchesHaving(
            HavingExpression.Condition.of("sum", ComparisonOperator.GTE, BigDecimal("1E-20000")),
        ).assert().isTrue()
    }

    @Test
    fun `metric sort should retain exact bounded top N with complete tie sort`() {
        val rows = listOf(
            mapOf("product" to "c", "total" to 7.0).toObjectNode(),
            mapOf("product" to "a", "total" to 7.0).toObjectNode(),
            mapOf("product" to "b", "total" to 7.0).toObjectNode(),
            mapOf("product" to "d", "total" to 3.0).toObjectNode(),
        )

        selectTopRows(
            rows,
            listOf(Sort(QueryField("total"), Sort.Direction.DESC), Sort(QueryField("product"), Sort.Direction.ASC)),
            limit = 2,
        ).map { it.path("product").asString() }.assert().containsExactly("a", "b")
    }

    @Test
    fun `long sort above double precision should not fall through to tie sort`() {
        val rows = listOf(
            mapOf("product" to "z", "count" to 9_007_199_254_740_993L).toObjectNode(),
            mapOf("product" to "a", "count" to 9_007_199_254_740_992L).toObjectNode(),
        )

        selectTopRows(
            rows,
            listOf(Sort(QueryField("count"), Sort.Direction.DESC), Sort(QueryField("product"), Sort.Direction.ASC)),
            limit = 1,
        ).single().path("product").asString().assert().isEqualTo("z")
    }

    @Test
    fun `top rows should sort boolean and null values`() {
        val rows = listOf(
            mapOf("active" to true).toObjectNode(),
            mapOf("active" to null).toObjectNode(),
            mapOf("active" to false).toObjectNode(),
        )

        selectTopRows(rows, listOf(Sort(QueryField("active"), Sort.Direction.ASC)), limit = 3)
            .map { if (it.path("active").isNull) null else it.path("active").booleanValue() }
            .assert().containsExactly(null, false, true)
    }

    @Test
    fun `top rows order values of different kinds by kind, as a list does`() {
        val rows = listOf(
            json("""{"id":"true","value":true}"""),
            json("""{"id":"text","value":"text"}"""),
            json("""{"id":"null","value":null}"""),
            json("""{"id":"42","value":42}"""),
            json("""{"id":"missing"}"""),
            json("""{"id":"7.5","value":7.5}"""),
            json("""{"id":"false","value":false}"""),
            json("""{"id":"A","value":"A"}"""),
        )
        // A missing value and a JSON null are one rank, so the tie breaker orders them.
        val ascending = listOf("missing", "null", "7.5", "42", "A", "text", "false", "true")

        fun top(direction: Sort.Direction, limit: Int) = selectTopRows(
            rows,
            listOf(Sort(QueryField("value"), direction), Sort(QueryField("id"), Sort.Direction.ASC)),
            limit,
        ).map { it.path("id").asString() }

        top(Sort.Direction.ASC, rows.size).assert().containsExactly(*ascending.toTypedArray())
        top(Sort.Direction.DESC, rows.size).assert()
            .containsExactly("true", "false", "text", "A", "42", "7.5", "missing", "null")
        // The cut keeps the same rows a full sort would: kinds compare while rows stream in, not only at the end.
        top(Sort.Direction.DESC, 3).assert().containsExactly("true", "false", "text")
        top(Sort.Direction.ASC, 4).assert().containsExactly("missing", "null", "7.5", "42")
    }

    @Test
    fun `top rows order a date that does not parse after every date, as a list does`() {
        val rows = listOf(
            json("""{"id":"text","day":"not a date"}"""),
            json("""{"id":"late","day":"2026-01-02T00:00:00Z"}"""),
            json("""{"id":"early","day":"2026-01-01T01:00:00+01:00"}"""),
        )

        BoundedTopRows(
            listOf(Sort(QueryField("day"), Sort.Direction.DESC)),
            limit = 3,
            readings = mapOf("day" to Temporal.Date),
        ).apply { rows.forEach(::add) }.result()
            .map { it.path("id").asString() }
            .assert().containsExactly("text", "late", "early")
    }

    @Test
    fun `top rows should continue to tie breaker when primary values are both null`() {
        val rows = listOf(
            mapOf("id" to "a", "value" to null).toObjectNode(),
            mapOf("id" to "b", "value" to null).toObjectNode(),
        )

        selectTopRows(
            rows,
            listOf(Sort(QueryField("value"), Sort.Direction.ASC), Sort(QueryField("id"), Sort.Direction.DESC)),
            limit = 2,
        ).map { it.path("id").asString() }.assert().containsExactly("b", "a")
    }

    @Test
    fun `top rows order objects and arrays in BSON order before booleans, arrays by extremum`() {
        val rows = listOf(
            mapOf("id" to "object", "value" to mapOf("nested" to 1)).toObjectNode(),
            mapOf("id" to "array", "value" to listOf(1)).toObjectNode(),
            mapOf("id" to "boolean", "value" to true).toObjectNode(),
        )

        selectTopRows(rows, listOf(Sort(QueryField("value"), Sort.Direction.ASC)), limit = 3)
            .map { it.path("id").asString() }
            .assert().containsExactly("array", "object", "boolean")
        selectTopRows(rows, listOf(Sort(QueryField("value"), Sort.Direction.DESC)), limit = 3)
            .map { it.path("id").asString() }
            .assert().containsExactly("boolean", "object", "array")
    }

    @Test
    fun `group sort fields keep the order the backend emitted the groups in`() {
        val rows = listOf(
            mapOf("month" to "b", "total" to 1).toObjectNode(),
            mapOf("month" to "b", "total" to 5).toObjectNode(),
            mapOf("month" to "a", "total" to 3).toObjectNode(),
        )
        BoundedTopRows(
            listOf(Sort(QueryField("month"), Sort.Direction.ASC), Sort(QueryField("total"), Sort.Direction.DESC)),
            limit = 2,
            groupAliases = listOf("month"),
            readings = emptyMap(),
        ).apply { rows.forEach(::add) }.result()
            .map { it.path("month").asString() to it.path("total").intValue() }
            .assert().containsExactly("b" to 5, "b" to 1)
    }

    @Test
    fun `window share over an overflowed total answers null instead of zero`() {
        val rows = listOf(
            json("""{"grp":"a","amount":1e308}"""),
            json("""{"grp":"b","amount":1e308}"""),
        )
        val amount = AggregationMetric.Numeric(
            AggregationFunction.SUM,
            AggregationExpression.Field(QueryField("amount")),
            "amount",
        )
        val share = AggregationMetric.Derived(
            "share",
            me.ahoo.wow.api.query.DerivedExpression.Binary(
                me.ahoo.wow.api.query.AggregationExpressionOperator.DIVIDE,
                me.ahoo.wow.api.query.DerivedExpression.MetricRef("amount"),
                me.ahoo.wow.api.query.DerivedExpression.Total("amount"),
            ),
        )
        val query = me.ahoo.wow.api.query.AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(QueryField("grp"), "grp")),
            metrics = listOf(amount, share),
        )
        val windows = GroupWindows(query, windowedMetrics(query), emptyMap())
        val evaluated = windows.apply(rows, emptyMap())
        evaluated.forEach { row ->
            row.path("share").isNull.assert().describedAs("share must be null on overflowed total: $row").isTrue()
        }
    }

    private fun running(function: RunningFunction, frame: Int?) = DerivedExpression.Running(
        "amount",
        Sort(QueryField("grp"), Sort.Direction.ASC),
        frame = frame,
        function = function,
    )

    /** The last group of [amounts], with what [window] answers it as `w`. */
    private fun lastRow(window: DerivedExpression, amounts: List<Double>): ObjectNode {
        val query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(QueryField("grp"), "grp")),
            metrics = listOf(
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Field(QueryField("amount")),
                    "amount",
                ),
                AggregationMetric.Derived("w", window),
            ),
        )
        val rows = amounts.mapIndexed { index, amount -> mapOf("grp" to index, "amount" to amount).toObjectNode() }
        return GroupWindows(query, windowedMetrics(query), emptyMap()).apply(rows).last()
    }

    @Test
    fun `a running average is rounded once, from the exact mean, and HAVING finds it by its value`() {
        listOf(null to listOf(0.1, 0.3), 2 to listOf(5.0, 0.1, 0.3)).forEach { (frame, amounts) ->
            val row = lastRow(running(RunningFunction.AVG, frame), amounts)
            // Cut to 34 digits first, this mean is rounded to the double before 0.2.
            row.path("w").doubleValue().assert().describedAs("$frame").isEqualTo(0.2)
            row.matchesHaving(HavingExpression.Condition.of("w", ComparisonOperator.EQ, 0.2)).assert().isTrue()
        }
    }

    @Test
    fun `TOTAL and RUNNING windows sum exactly, whatever order the groups come in`() {
        /** What [window] answers the last group of [amounts], whose window holds them all; null for no value. */
        fun last(window: DerivedExpression, amounts: List<Double>): Double? =
            lastRow(window, amounts).path("w").takeUnless { it.isNull }?.doubleValue()

        val sums = listOf(DerivedExpression.Total("amount")) + listOf(null, 3).map { running(RunningFunction.SUM, it) }
        val averages = listOf(null, 3).map { running(RunningFunction.AVG, it) }
        val fits = listOf(1e308, 1e308, -1e308)
        val greatest = List(3) { Double.MAX_VALUE }
        listOf(fits, fits.reversed()).forEach { amounts ->
            sums.forEach { last(it, amounts).assert().describedAs("$it of $amounts").isEqualTo(1e308) }
            averages.forEach { last(it, amounts).assert().describedAs("$it of $amounts").isEqualTo(1e308 / 3) }
        }
        // A sum that is itself beyond the range is still an infinity, and its mean is not.
        sums.forEach { last(it, greatest).assert().describedAs("$it").isEqualTo(Double.POSITIVE_INFINITY) }
        averages.forEach { last(it, greatest).assert().describedAs("$it").isEqualTo(Double.MAX_VALUE) }
        // Nor does a group that is no finite number vanish beside finite ones: the sum is none either, the mean no value.
        val beyond = Double.NEGATIVE_INFINITY
        listOf(listOf(1.0, beyond, 2.0), listOf(beyond, 1.0, 2.0)).forEach { amounts ->
            sums.forEach { last(it, amounts).assert().describedAs("$it of $amounts").isEqualTo(beyond) }
            averages.forEach { last(it, amounts).assert().describedAs("$it of $amounts").isNull() }
        }
        // Two of opposite signs have no sum, whichever comes first, in a running sum as in a total.
        listOf(listOf(beyond, 1.0, -beyond), listOf(-beyond, beyond, 1.0)).forEach { amounts ->
            sums.forEach { last(it, amounts).assert().describedAs("$it of $amounts").isNaN() }
        }
    }

    private fun json(text: String): ObjectNode = WowJson.mapper.readTree(text) as ObjectNode

    private fun bucket(key: Long, count: Long, alias: String = "day"): ObjectNode =
        json("""{"$alias":$key,"count":$count}""")

    private fun Map<String, Any?>.toObjectNode(): ObjectNode = WowJson.mapper.valueToTree(this)

    private fun selectTopRows(rows: Iterable<ObjectNode>, sort: List<Sort>, limit: Int): List<ObjectNode> =
        BoundedTopRows(sort, limit, readings = emptyMap()).apply { rows.forEach(::add) }.result()

    private companion object {
        const val DAY_MILLIS = 86_400_000L
    }
}
