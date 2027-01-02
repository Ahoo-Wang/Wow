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

package me.ahoo.wow.query.tck

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RecentDaysFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.WindowFunction
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.DAY
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.T0
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * The cases of the snapshot contract ([QueryBackendSpec], which extends this class and is the one a backend's test
 * extends) on how a value compares: a number by its value, whatever its JSON width (`1`, `1.0`, `1.00`), and a date
 * string by the instant it names, whatever its text (`…T00:00:00Z`, `…T01:00:00+01:00`, `…T00:00:00.000Z`), so a
 * millisecond apart is apart and a text that orders the other way does not decide. They hold it in filters, TERMS
 * groups, DISTINCT_COUNT, a list's sort, the windows (TOTAL, RUNNING, RANK, PREVIOUS) and a Top-N by FIRST / LAST.
 *
 * A storage that does not take a date string as an operand ([QueryStorageFamilyRules.dateOperands]
 * [me.ahoo.wow.query.schema.QueryStorageFamilyRules]) binds no such capability to [PLACED_AT], and a feature a storage
 * declines skips its case. They read [SnapshotQueryFixtures]' fixtures and hooks; see there for the chain of families
 * this class is part of.
 */
@WowSpi
abstract class SnapshotValueComparisonCases internal constructor() : SnapshotDateBucketCases() {
    // A date string: one instant in three texts, and one a millisecond later whose text orders before them. The list
    // of dates of each holds a date long before and one long after, and the first three hold their instant between them.

    private suspend fun placed(): Fixture = given(
        listOf("utc" to INSTANT, "offset" to "2026-01-01T01:00:00+01:00", "fraction" to "2026-01-01T00:00:00.000Z")
            .map { (id, at) ->
                val visitedAt = """["1900-01-01T00:00:00Z","$at","2100-01-01T00:00:00Z"]"""
                snapshot(
                    id,
                    """{"status":"earlier","placedAt":"$at","createdAt":$T0,"visitedAt":$visitedAt}""",
                )
            } +
            snapshot(
                "later",
                """{"status":"later","placedAt":"$LATER","createdAt":$T0,""" +
                    """"visitedAt":["1900-01-01T00:00:00Z","2100-01-01T00:00:00Z"]}""",
            ),
    )

    private fun Fixture.assumeBound(field: QueryField<*>, capability: QueryCapability, feature: String) =
        assumeBound(schema.field(field)?.binding(capability), field.path, capability, feature)

    @Test
    fun `a date's equality and membership match every text of its instant`(): Unit = blocking {
        val fixture = placed()
        fixture.assumeBound(PLACED_AT, QueryCapability.EXACT_MATCH, "a date operand")
        standard(DATE_EQUALITY, semanticDivergences, VALUE_ORDER) {
            fixture.ids(EqualFilter(PLACED_AT, INSTANT)).assert().containsExactlyInAnyOrder(*SAME_INSTANT)
            fixture.ids(InFilter(PLACED_AT, listOf(INSTANT))).assert().containsExactlyInAnyOrder(*SAME_INSTANT)
            fixture.ids(NotEqualFilter(PLACED_AT, INSTANT)).assert().containsExactly("later")
            fixture.ids(NotInFilter(PLACED_AT, listOf(INSTANT))).assert().containsExactly("later")
            fixture.ids(EqualFilter(PLACED_AT, LATER)).assert().containsExactly("later")
            // Of a list, one date equals the operand: it is not between two of them (#10437).
            fixture.ids(EqualFilter(VISITED_AT, INSTANT)).assert().containsExactlyInAnyOrder(*SAME_INSTANT)
            fixture.ids(NotEqualFilter(VISITED_AT, INSTANT)).assert().containsExactly("later")
        }
    }

    @Test
    fun `a date's range holds every text of its instant, and a millisecond later apart`(): Unit = blocking {
        val fixture = placed()
        fixture.assumeBound(PLACED_AT, QueryCapability.RANGE, "a date range")
        standard(DATE_RANGE, semanticDivergences, VALUE_ORDER) {
            fixture.ids(BetweenFilter(PLACED_AT, INSTANT, INSTANT)).assert().containsExactlyInAnyOrder(*SAME_INSTANT)
            fixture.ids(GreaterThanOrEqualFilter(PLACED_AT, LATER)).assert().containsExactly("later")
            fixture.ids(LessThanFilter(PLACED_AT, LATER)).assert().containsExactlyInAnyOrder(*SAME_INSTANT)
            // Of a list, one date lies in the range or in the window of a relative date (#10437).
            listOf(BetweenFilter(VISITED_AT, INSTANT, LATER), RecentDaysFilter(VISITED_AT, HUNDRED_YEARS)).forEach {
                fixture.ids(it).assert().describedAs("$it").containsExactlyInAnyOrder(*SAME_INSTANT)
                fixture.ids(NorFilter(listOf(it))).assert().describedAs("not $it").containsExactly("later")
            }
        }
    }

    // Two instants within one millisecond, and one in the next.
    private suspend fun millis(): Fixture = given(
        listOf("first" to FIRST, "second" to SECOND, "next" to NEXT)
            .map { (id, at) -> snapshot(id, """{"status":"earlier","placedAt":"$at","createdAt":$T0}""") },
    )

    @Test
    fun `a date compares at its millisecond, two instants within one equal and one in the next apart`(): Unit =
        blocking {
            val fixture = millis()
            fixture.assumeBound(PLACED_AT, QueryCapability.RANGE, "a date range")
            standard(DATE_MILLISECOND, semanticDivergences, VALUE_ORDER) {
                val within = arrayOf("first", "second")
                fixture.ids(EqualFilter(PLACED_AT, "2026-01-01T00:00:00.000500Z")).assert()
                    .containsExactlyInAnyOrder(*within)
                fixture.ids(EqualFilter(PLACED_AT, INSTANT)).assert().containsExactlyInAnyOrder(*within)
                fixture.ids(InFilter(PLACED_AT, listOf(LATER))).assert().containsExactly("next")
                fixture.ids(NotEqualFilter(PLACED_AT, "2026-01-01T00:00:00.000900Z")).assert().containsExactly("next")
                fixture.ids(NotInFilter(PLACED_AT, listOf(LATER))).assert().containsExactlyInAnyOrder(*within)
                fixture.ids(GreaterThanFilter(PLACED_AT, FIRST)).assert().containsExactly("next")
                fixture.ids(GreaterThanOrEqualFilter(PLACED_AT, SECOND)).assert()
                    .containsExactlyInAnyOrder("first", "second", "next")
                fixture.ids(LessThanFilter(PLACED_AT, NEXT)).assert().containsExactlyInAnyOrder(*within)
                fixture.ids(LessThanOrEqualFilter(PLACED_AT, FIRST)).assert().containsExactlyInAnyOrder(*within)
                fixture.ids(BetweenFilter(PLACED_AT, SECOND, SECOND)).assert().containsExactlyInAnyOrder(*within)
            }
        }

    @Test
    fun `a list sorted by a date orders by instant`(): Unit = blocking {
        val fixture = placed()
        fixture.assumeBound(PLACED_AT, QueryCapability.SORT, "a date sort")
        fixture.ids(MatchAllFilter, listOf(Sort(PLACED_AT, Sort.Direction.ASC))).let { ids ->
            ids.take(SAME_INSTANT.size).assert().containsExactlyInAnyOrder(*SAME_INSTANT)
            ids.last().assert().isEqualTo("later")
        }
        fixture.ids(MatchAllFilter, listOf(Sort(PLACED_AT, Sort.Direction.DESC))).first().assert().isEqualTo("later")
    }

    @Test
    fun `a date's TERMS groups and DISTINCT_COUNT count every text of its instant once`(): Unit = blocking {
        val fixture = placed()
        fixture.assumeBound(PLACED_AT, QueryCapability.AGGREGATE_TERMS, "a date group")
        fixture.aggregate(
            AggregationQuery(groupBy = listOf(AggregationGroup.Terms(PLACED_AT, "day")), metrics = listOf(COUNT)),
        ).map { it.path("n").longValue() }.sorted().assert().containsExactly(1L, 3L)
        assumeDistinctCount(fixture)
        fixture.aggregate(
            AggregationQuery(
                metrics = listOf(AggregationMetric.DistinctCount(AggregationExpression.Field(PLACED_AT), "distinct")),
            ),
        ).single().path("distinct").longValue().assert().isEqualTo(2L)
    }

    @Test
    fun `a RUNNING total over date groups accumulates by instant`(): Unit = blocking {
        val fixture = placed()
        fixture.assumeBound(PLACED_AT, QueryCapability.AGGREGATE_TERMS, "a date group")
        assumeWindow(fixture, WindowFunction.RUNNING)
        fun running(direction: Sort.Direction): Map<Long, Double> = blocking {
            fixture.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(PLACED_AT, "day")),
                    metrics = listOf(
                        COUNT,
                        AggregationMetric.Derived(
                            "running",
                            DerivedExpression.Running.of("n", Sort(QueryField("day"), direction)),
                        ),
                    ),
                ),
            ).associate { it.path("n").longValue() to it.path("running").doubleValue() }
        }
        // The earlier instant's group holds three records, the later one's one.
        running(Sort.Direction.ASC).assert().containsEntry(3L, 3.0).containsEntry(1L, 4.0)
        running(Sort.Direction.DESC).assert().containsEntry(1L, 1.0).containsEntry(3L, 4.0)
    }

    @Test
    fun `a top-N by a FIRST or LAST date picks the earlier instant`(): Unit = blocking {
        val fixture = placed()
        fixture.assumeBound(STATUS, QueryCapability.AGGREGATE_TERMS, "a status group")
        fixture.assumeBound(PLACED_AT, QueryCapability.AGGREGATE_TERMS, "a FIRST / LAST date")
        fixture.assumeBound(CREATED_AT, QueryCapability.SORT, "a FIRST / LAST order")
        assumeTopN(fixture)
        listOf(false, true).forEach { last ->
            fixture.topOneByEdge(PLACED_AT, last, Sort.Direction.ASC).assert().isEqualTo("earlier")
            fixture.topOneByEdge(PLACED_AT, last, Sort.Direction.DESC).assert().isEqualTo("later")
        }
    }

    // Text where code point order and UTF-16 code unit order part (#6772): a character above U+FFFF, stored as two
    // surrogates, against ones of U+E000 to U+FFFF. Every store orders text by code point, so must every backend.

    private suspend fun texts(): Fixture = given(
        TEXTS.map { (id, text) -> snapshot(id, """{"status":"$text","createdAt":$T0}""") },
    )

    @Test
    fun `a list sorted by a text orders it by code point`(): Unit = blocking {
        val fixture = texts()
        fixture.assumeBound(STATUS, QueryCapability.SORT, "a text sort")
        val ascending = TEXTS.map { it.first }
        fixture.ids(MatchAllFilter, listOf(Sort(STATUS, Sort.Direction.ASC))).assert().isEqualTo(ascending)
        fixture.ids(MatchAllFilter, listOf(Sort(STATUS, Sort.Direction.DESC))).assert().isEqualTo(ascending.reversed())
    }

    @Test
    fun `a range over a text compares it by code point`(): Unit = blocking {
        val fixture = texts()
        fixture.assumeBound(STATUS, QueryCapability.RANGE, "a text range")
        fixture.ids(GreaterThanFilter(STATUS, FULLWIDTH_A)).assert().containsExactly("emoji")
        fixture.ids(LessThanFilter(STATUS, FULLWIDTH_A)).assert().containsExactlyInAnyOrder("ascii", "private")
    }

    @Test
    fun `a top-N by a FIRST or LAST text picks it by code point`(): Unit = blocking {
        val fixture = texts()
        fixture.assumeBound(STATUS, QueryCapability.AGGREGATE_TERMS, "a status group and a FIRST / LAST text")
        fixture.assumeBound(CREATED_AT, QueryCapability.SORT, "a FIRST / LAST order")
        assumeTopN(fixture)
        listOf(false, true).forEach { last ->
            fixture.topOneByEdge(STATUS, last, Sort.Direction.DESC).assert().isEqualTo(EMOJI)
            fixture.topOneByEdge(STATUS, last, Sort.Direction.ASC).assert().isEqualTo("z")
        }
    }

    /**
     * One record a value of `state.probeText` ([values], ids and JSON values, `null` for none), on consecutive days,
     * each named by its id.
     */
    private suspend fun probes(values: List<Pair<String, String?>>): Fixture = given(
        values.mapIndexed { index, (id, value) ->
            val text = value?.let { ""","probeText":$it""" }.orEmpty()
            snapshot(id, """{"name":"$id","createdAt":${T0 + index * DAY}$text}""")
        },
    )

    /** The ids of [values]' records sorted by `state.probeText` in [direction], ties by id. */
    private fun Fixture.listed(
        values: List<Pair<String, String?>>,
        direction: Sort.Direction,
    ): List<String> = blocking {
        val ids = AggregateIdsFilter(values.map { it.first })
        ids(ids, listOf(Sort(PROBE_TEXT, direction), Sort(QueryField("aggregateId"), Sort.Direction.ASC)))
    }

    /**
     * The groups of [values]' records, one a record, ordered by an ANY, FIRST or LAST of `state.probeText` come in the
     * order the list gives them: grouped by name (the store's own top N where it takes one) and by a dense day
     * histogram (the core's), ascending and descending, all of them and the top 3.
     */
    private fun Fixture.assertGroupsFollowList(values: List<Pair<String, String?>>) {
        val createdAt = QueryField("state.createdAt")
        val edges = schema.storage.aggregation.firstLast != SupportMode.NONE
        val metrics = listOfNotNull(
            AggregationMetric.AnyValue(PROBE_TEXT, "value"),
            AggregationMetric.First(PROBE_TEXT, "value", createdAt).takeIf { edges },
            AggregationMetric.Last(PROBE_TEXT, "value", createdAt).takeIf { edges },
        )
        val groups = listOfNotNull(
            AggregationGroup.Terms(QueryField("state.name"), "group"),
            AggregationGroup.DateHistogram(createdAt, "group", AggregationDateUnit.DAY, dense = true)
                .takeIf { schema.field(createdAt)?.binding(QueryCapability.AGGREGATE_TEMPORAL) != null },
        )
        val ids = AggregateIdsFilter(values.map { it.first })
        Sort.Direction.entries.forEach { direction ->
            val listed = listed(values, direction)
            groups.forEach { group ->
                metrics.forEach { metric ->
                    listOf(values.size, 3).forEach { limit ->
                        val query = AggregationQuery(
                            filter = ids,
                            groupBy = listOf(group),
                            metrics = listOf(metric),
                            sort = listOf(
                                Sort(QueryField("value"), direction),
                                Sort(QueryField("group"), Sort.Direction.ASC),
                            ),
                            limit = limit,
                        )
                        val keys = blocking { aggregate(query) }.map { row ->
                            val key = row.path("group")
                            if (key.isString) key.stringValue() else values[((key.longValue() - T0) / DAY).toInt()].first
                        }
                        val label = "${metric.javaClass.simpleName} by ${group.javaClass.simpleName} $direction"
                        keys.assert().describedAs("$label, top $limit").isEqualTo(listed.take(limit))
                    }
                }
            }
        }
    }

    @Test
    fun `groups ordered by a metric of text come in the order a list gives the text, by code point`(): Unit = blocking {
        // Values a linguistic collation orders otherwise (case, an accent, a fullwidth letter, a character beyond the
        // BMP), digit strings, a missing value and a null (#9024).
        val values = listOf(
            "t1" to "\"B\"",
            "t2" to "\"a\"",
            "t3" to "\"b\"",
            "t4" to "\"\u00E9\"",
            "t5" to "\"f\"",
            "t6" to "\"10\"",
            "t7" to "\"9\"",
            "t8" to "\"$FULLWIDTH_A\"",
            "t9" to "\"$EMOJI\"",
            "ta" to null,
            "tb" to "null",
        )
        val fixture = probes(values)
        // A missing value and a null first (by id), then by code point: "10" < "9" < "B" < "a" < "b" < "f" < "\u00E9"
        // < "\uFF21" < U+1F600.
        val codePoint = listOf("ta", "tb", "t6", "t7", "t1", "t2", "t3", "t5", "t4", "t8", "t9")
        fixture.listed(values, Sort.Direction.ASC).assert().containsExactlyElementsOf(codePoint)
        fixture.listed(values, Sort.Direction.DESC).assert()
            .containsExactlyElementsOf(codePoint.drop(2).reversed() + codePoint.take(2))
        fixture.assertGroupsFollowList(values)
    }

    @Test
    fun `groups ordered by a metric of a value of another kind come in the order a list gives it`(): Unit = blocking {
        // A text field holding strings, a number, a boolean, a missing value and a null: each backend's list
        // places the number and the boolean as it reads them, and its groups follow.
        val values = listOf(
            "w1" to "\"b\"",
            "w2" to "42",
            "w3" to "true",
            "w4" to null,
            "w5" to "\"A\"",
            "w6" to "null",
        )
        probes(values).assertGroupsFollowList(values)
    }

    @Test
    fun `ANY, FIRST and LAST of a field holding a value of another kind read it as the backend's list does`(): Unit =
        blocking {
            // A text field: g1 holds a number, a string and a boolean on three days; g2 a number alone.
            val fixture = given(
                listOf("r1" to "g1" to "42", "r2" to "g1" to "\"b\"", "r3" to "g1" to "true", "r4" to "g2" to "42")
                    .mapIndexed { index, (record, value) ->
                        val (id, group) = record
                        snapshot(id, """{"name":"$group","createdAt":${T0 + index * DAY},"probeText":$value}""")
                    },
            )
            val createdAt = QueryField("state.createdAt")
            val edges = fixture.schema.storage.aggregation.firstLast != SupportMode.NONE
            val metrics = listOfNotNull(
                AggregationMetric.AnyValue(PROBE_TEXT, "any"),
                AggregationMetric.First(PROBE_TEXT, "first", createdAt).takeIf { edges },
                AggregationMetric.Last(PROBE_TEXT, "last", createdAt).takeIf { edges },
            )
            val rows = fixture.aggregate(
                AggregationQuery(
                    filter = AggregateIdsFilter(listOf("r1", "r2", "r3", "r4")),
                    groupBy = listOf(AggregationGroup.Terms(QueryField("state.name"), "group")),
                    metrics = metrics,
                ),
            ).associateBy { it.path("group").stringValue() }
            val wanted = if (OTHER_KIND_MISSING in semanticDivergences) {
                // A value of another kind is missing, as the list and the filters read it: each metric is the any,
                // first or last among the values of the field's own type, the string in g1, and none in g2.
                mapOf("any" to ("b" to null), "first" to ("b" to null), "last" to ("b" to null))
            } else {
                // The value itself, as the list orders it by kind (or the store's text of it, on a keyword store).
                mapOf("any" to ("42" to "42"), "first" to ("42" to "42"), "last" to ("true" to "42"))
            }
            metrics.forEach { metric ->
                val (g1, g2) = wanted.getValue(metric.alias)
                listOf("g1" to g1, "g2" to g2).forEach { (group, value) ->
                    rows.getValue(group).get(metric.alias)?.takeUnless { it.isNull }?.asString()
                        .assert().describedAs("${metric.alias} of $group").isEqualTo(value)
                }
            }
        }

    // A number in mixed JSON widths.

    private suspend fun widths(): Fixture = given(
        listOf("int" to "1", "decimal" to "1.0", "scaled" to "1.00", "two" to "2")
            .map { (id, amount) -> snapshot("w-$id", """{"status":"$id","amount":$amount,"createdAt":$T0}""") },
    )

    @Test
    fun `a number's equality and membership match it in every width`(): Unit = blocking {
        val fixture = widths()
        fixture.assumeBound(AMOUNT, QueryCapability.EXACT_MATCH, "a number operand")
        val one = arrayOf("w-int", "w-decimal", "w-scaled")
        fixture.ids(EqualFilter(AMOUNT, 1)).assert().containsExactlyInAnyOrder(*one)
        fixture.ids(EqualFilter(AMOUNT, BigDecimal("1.0"))).assert().containsExactlyInAnyOrder(*one)
        fixture.ids(InFilter(AMOUNT, listOf(BigDecimal("1.00")))).assert().containsExactlyInAnyOrder(*one)
        fixture.ids(NotEqualFilter(AMOUNT, 1)).assert().containsExactly("w-two")
        fixture.ids(NotInFilter(AMOUNT, listOf(1))).assert().containsExactly("w-two")
    }

    @Test
    fun `a number's TERMS groups and DISTINCT_COUNT count it once in every width`(): Unit = blocking {
        val fixture = widths()
        fixture.assumeBound(AMOUNT, QueryCapability.AGGREGATE_TERMS, "a number group")
        fixture.aggregate(
            AggregationQuery(groupBy = listOf(AggregationGroup.Terms(AMOUNT, "amount")), metrics = listOf(COUNT)),
        ).map { it.path("n").longValue() }.sorted().assert().containsExactly(1L, 3L)
        assumeDistinctCount(fixture)
        fixture.aggregate(
            AggregationQuery(
                metrics = listOf(AggregationMetric.DistinctCount(AggregationExpression.Field(AMOUNT), "distinct")),
            ),
        ).single().path("distinct").longValue().assert().isEqualTo(2L)
    }

    /** Three records grouped by amount and status: `1` twice with status a, `1.0` once with status b. */
    private suspend fun partitions(): Fixture = given(
        listOf(Triple("p1", "1", "a"), Triple("p2", "1", "a"), Triple("p3", "1.0", "b")).map { (id, amount, status) ->
            snapshot(id, """{"status":"$status","amount":$amount,"createdAt":$T0}""")
        },
    )

    private fun Fixture.windowed(window: DerivedExpression): List<Double> = blocking {
        aggregate(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(AMOUNT, "amount"), AggregationGroup.Terms(STATUS, "status")),
                metrics = listOf(COUNT, AggregationMetric.Derived("w", window)),
                sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
            ),
        ).map { it.path("w").doubleValue() }
    }

    @Test
    fun `TOTAL, RUNNING and RANK within a number partition its widths together`(): Unit = blocking {
        val fixture = partitions()
        fixture.assumeBound(AMOUNT, QueryCapability.AGGREGATE_TERMS, "a number group")
        fixture.assumeBound(STATUS, QueryCapability.AGGREGATE_TERMS, "a status group")
        val byStatus = Sort(QueryField("status"), Sort.Direction.ASC)
        val windows = listOf(
            WindowFunction.TOTAL to (DerivedExpression.Total.of("n", listOf("amount")) to listOf(3.0, 3.0)),
            WindowFunction.RUNNING to
                (DerivedExpression.Running.of("n", byStatus, listOf("amount")) to listOf(2.0, 3.0)),
            WindowFunction.RANK to (DerivedExpression.Rank.of("n", listOf("amount")) to listOf(1.0, 2.0)),
        ).filter { (function, _) -> fixture.schema.storage.aggregation.window(function) != SupportMode.NONE }
        Assumptions.assumeTrue(windows.isNotEmpty()) { "Skipped: the storage declares no TOTAL, RUNNING or RANK." }
        windows.forEach { (function, case) ->
            fixture.windowed(case.first).assert().describedAs("$function").containsExactlyElementsOf(case.second)
        }
    }

    @Test
    fun `PREVIOUS pairs a group with the earlier one whose number is the same in another width`(): Unit = blocking {
        val fixture = given(
            listOf(
                snapshot("q1", """{"amount":1,"createdAt":${T0 + HOUR}}"""),
                snapshot("q2", """{"amount":1.0,"createdAt":${T0 + DAY + HOUR}}"""),
            ),
        )
        fixture.assumeBound(AMOUNT, QueryCapability.AGGREGATE_TERMS, "a number group")
        fixture.assumeBound(CREATED_AT, QueryCapability.AGGREGATE_TEMPORAL, "a date histogram")
        fixture.assumeBound(CREATED_AT, QueryCapability.RANGE, "a period")
        assumeWindow(fixture, WindowFunction.PREVIOUS)
        fixture.aggregate(
            AggregationQuery(
                filter = AndFilter(
                    listOf(GreaterThanOrEqualFilter(CREATED_AT, T0 + DAY), LessThanFilter(CREATED_AT, T0 + 2 * DAY)),
                ),
                groupBy = listOf(
                    AggregationGroup.Terms(AMOUNT, "amount"),
                    AggregationGroup.DateHistogram(CREATED_AT, "day", AggregationDateUnit.DAY),
                ),
                metrics = listOf(
                    COUNT,
                    AggregationMetric.Derived("previous", DerivedExpression.Previous.of("n", "day")),
                ),
            ),
        ).single().path("previous").doubleValue().assert().isEqualTo(1.0)
    }

    @Test
    fun `a top-N by a FIRST or LAST number orders it by value across widths`(): Unit = blocking {
        // Their texts order the other way: "10" before "9.5".
        val fixture = given(
            listOf(
                snapshot("n-low", """{"status":"a-low","amount":9.5,"createdAt":$T0}"""),
                snapshot("n-high", """{"status":"z-high","amount":10,"createdAt":$T0}"""),
            ),
        )
        fixture.assumeBound(STATUS, QueryCapability.AGGREGATE_TERMS, "a status group")
        fixture.assumeBound(AMOUNT, QueryCapability.AGGREGATE_TERMS, "a FIRST / LAST number")
        fixture.assumeBound(CREATED_AT, QueryCapability.SORT, "a FIRST / LAST order")
        assumeTopN(fixture)
        listOf(false, true).forEach { last ->
            fixture.topOneByEdge(AMOUNT, last, Sort.Direction.ASC).assert().isEqualTo("a-low")
            fixture.topOneByEdge(AMOUNT, last, Sort.Direction.DESC).assert().isEqualTo("z-high")
        }
    }

    private fun assumeWindow(fixture: Fixture, function: WindowFunction) =
        assumeSupported(fixture.schema.storage.aggregation.window(function), "storage.aggregation.windows", "$function")

    private fun assumeDistinctCount(fixture: Fixture) = assumeSupported(
        fixture.schema.storage.aggregation.distinctCount,
        "storage.aggregation.distinctCount",
        "DISTINCT_COUNT",
    )

    private fun assumeTopN(fixture: Fixture) {
        assumeSupported(fixture.schema.storage.aggregation.firstLast, "storage.aggregation.firstLast", "FIRST / LAST")
        assumeSupported(fixture.schema.storage.aggregation.topN, "storage.aggregation.topN", "a top-N")
    }

    /** The status of the one group a top-N by the FIRST or LAST [field] (by `createdAt`) in [direction] keeps. */
    private fun Fixture.topOneByEdge(
        field: QueryField<*>,
        last: Boolean,
        direction: Sort.Direction,
    ): String = blocking {
        val edge = if (last) {
            AggregationMetric.Last(field, "edge", CREATED_AT)
        } else {
            AggregationMetric.First(field, "edge", CREATED_AT)
        }
        aggregate(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
                metrics = listOf(edge),
                sort = listOf(Sort(QueryField("edge"), direction)),
                limit = 1,
            ),
        ).single().path("status").stringValue()
    }

    companion object {
        /**
         * The case id of a date's equality and membership by instant, for [semanticDivergences]: a store that reads an
         * operand without a fraction as its whole second matches a record a millisecond later.
         */
        const val DATE_EQUALITY = "date.equality-by-instant"

        /**
         * The case id of a date's range by instant, for [semanticDivergences]: a store that rounds an inclusive upper
         * bound without a fraction up to the end of its second holds a record a millisecond later.
         */
        const val DATE_RANGE = "date.range-by-instant"

        /**
         * The case id of a date compared at its millisecond, for [semanticDivergences]: on every store, an operand and
         * a stored instant within one millisecond are equal, and a range holds the operand's millisecond whole.
         */
        const val DATE_MILLISECOND = "date.millisecond"

        /**
         * The case id of a field holding a value of another kind than its declared type, such as a number in a text
         * field, for [semanticDivergences]: a backend whose list, filters and groups read it as missing lists it, and
         * its ANY, FIRST and LAST skip it too; the others answer the value itself.
         */
        const val OTHER_KIND_MISSING = "value.other-kind-missing"

        private const val INSTANT = "2026-01-01T00:00:00Z"
        private const val LATER = "2026-01-01T00:00:00.001Z"
        private const val FIRST = "2026-01-01T00:00:00.000200Z"
        private const val SECOND = "2026-01-01T00:00:00.000700Z"
        private const val NEXT = "2026-01-01T00:00:00.001100Z"
        private const val HOUR = 3_600_000L

        /** The days of a window that began after 1900 and ends before 2100. */
        private const val HUNDRED_YEARS = 36_500
        private val SAME_INSTANT = arrayOf("fraction", "offset", "utc")
        private val PLACED_AT = QueryField("state.placedAt")
        private val VISITED_AT = QueryField("state.visitedAt")
        private val STATUS = QueryField("state.status")
        private val CREATED_AT = QueryField("state.createdAt")
        private val PROBE_TEXT = QueryField("state.probeText")
        private val COUNT = AggregationMetric.Count("n")

        private const val FULLWIDTH_A = "\uFF21"
        private const val EMOJI = "\uD83D\uDE00"

        /** Each record's id and its text, in code point order: `Ａ` (U+FF21) before `😀` (U+1F600). */
        private val TEXTS = listOf("ascii" to "z", "private" to "\uE000", "fullwidth" to FULLWIDTH_A, "emoji" to EMOJI)
    }
}
