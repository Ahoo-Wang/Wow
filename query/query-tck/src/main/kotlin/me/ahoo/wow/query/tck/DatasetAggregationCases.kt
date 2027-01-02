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
import kotlinx.coroutines.flow.single
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RunningFunction
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.HISTORY
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.ID
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.MILLIS
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.EXACT_PLAIN_AGGREGATE
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.OUT_OF_RANGE_REFUSED
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.SUBNORMAL_REFUSED
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.TINY
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The aggregation cases of the dataset contract: groups, FIRST and LAST, histograms, HAVING, windows, PREVIOUS and
 * value metrics. They read only [DatasetQueryFixtures]'s fixtures and hooks; see [DatasetQueryFixtures] for the chain
 * of families it is part of.
 */
@WowSpi
@Suppress("LargeClass") // LargeClass: one-table — dataset aggregation conformance matrix
abstract class DatasetAggregationCases internal constructor() : DatasetRecordCases() {
    @Test
    fun `groups count, sum, average, bound, distinct-count and pick the first and last records`() = blocking {
        val rows = orders.aggregate(
            AggregationQuery(
                filter = EqualFilter(TENANT_COLUMN, "t1"),
                groupBy = listOf(AggregationGroup.Terms(CITY, "city")),
                metrics = listOf(
                    AggregationMetric.Count("orders"),
                    numeric(AggregationFunction.SUM, AMOUNT, "gmv"),
                    numeric(AggregationFunction.AVG, QueryField("quantity"), "quantity"),
                    numeric(AggregationFunction.MIN, AMOUNT, "smallest"),
                    numeric(AggregationFunction.MAX, AMOUNT, "largest"),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(QueryField(ID)), "ids"),
                    AggregationMetric.First(QueryField(ID), "first", orderBy = CREATED_AT),
                    AggregationMetric.Last(QueryField(ID), "last", orderBy = CREATED_AT),
                ),
                sort = listOf(Sort(QueryField("orders"), Sort.Direction.DESC)),
            ),
        )
        rows.map { it.path("city").stringValue() }.assert().containsExactly("Beijing", "Hangzhou", "Shanghai")
        val beijing = rows.first()
        beijing.get("orders").asLong().assert().isEqualTo(2)
        beijing.get("gmv").decimalValue().assert().isEqualByComparingTo(BigDecimal("35.00"))
        beijing.get("quantity").asDouble().assert().isEqualTo(2.0)
        beijing.get("smallest").decimalValue().assert().isEqualByComparingTo(BigDecimal("5.00"))
        beijing.get("largest").decimalValue().assert().isEqualByComparingTo(BigDecimal("30.00"))
        beijing.get("ids").asLong().assert().isEqualTo(2)
        RoundingContract.assertApproximateMetric(
            orders.schema,
            "DISTINCT_COUNT",
            "distinct-count",
            beijing.get("ids").decimalValue(),
            BigDecimal.valueOf(2L),
            1.0..3.0,
        )
        beijing.get("first").stringValue().assert().isEqualTo("o3")
        beijing.get("last").stringValue().assert().isEqualTo("o4")
        rows[1].get("gmv").decimalValue().assert().isEqualByComparingTo(BigDecimal("30.75"))
        Unit
    }

    @Test
    fun `groups ordered by a metric of text come in the order a list gives the text, by code point`() = blocking {
        // One row a value, a day apart: values a linguistic collation orders otherwise (case, an accent, a fullwidth
        // letter, a character beyond the BMP), digit strings, and a null (#9024).
        val labels = listOf(
            "t1" to "B",
            "t2" to "a",
            "t3" to "b",
            "t4" to "\u00E9",
            "t5" to "f",
            "t6" to "10",
            "t7" to "9",
            "t8" to "\uFF21",
            "t9" to "\uD83D\uDE00",
            "ta" to null,
        )
        val texts = labelled(labels)
        // A null first, then by code point: "10" < "9" < "B" < "a" < "b" < "f" < "\u00E9" < "\uFF21" < U+1F600.
        val codePoint = listOf("ta", "t6", "t7", "t1", "t2", "t3", "t5", "t4", "t8", "t9")
        texts.labelled(Sort.Direction.ASC).assert().containsExactlyElementsOf(codePoint)
        texts.labelled(Sort.Direction.DESC).assert()
            .containsExactlyElementsOf(codePoint.drop(1).reversed() + codePoint.take(1))
        Sort.Direction.entries.forEach { direction ->
            val listed = texts.labelled(direction)
            listOf(
                AggregationGroup.Terms(QueryField(ID), "group"),
                AggregationGroup.DateHistogram(
                    CREATED_AT,
                    "group",
                    AggregationDateUnit.DAY,
                    timeZone = "UTC",
                    dense = true,
                ),
            ).forEach { group ->
                listOf(
                    AggregationMetric.Any(LABEL, "value"),
                    AggregationMetric.First(LABEL, "value", orderBy = CREATED_AT),
                    AggregationMetric.Last(LABEL, "value", orderBy = CREATED_AT),
                ).forEach { metric ->
                    listOf(labels.size, 3).forEach { limit ->
                        val label = "${metric.javaClass.simpleName} by ${group.javaClass.simpleName} $direction"
                        texts.groupsBy(group, metric, direction, limit, labels.map { it.first }).assert()
                            .describedAs("$label, top $limit")
                            .isEqualTo(listed.take(limit))
                    }
                }
            }
        }
    }

    /** A table of a row a label of [labels] (ids and labels, `null` for none), a day apart from [LABELLED_FROM]. */
    private suspend fun labelled(labels: List<Pair<String, String?>>): Target = target(
        DatasetTable(
            name = "texts",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn(LABEL.path, DatasetColumn.Type.STRING, nullable = true),
                DatasetColumn(CREATED_AT.path, DatasetColumn.Type.DATE),
            ),
            rows = labels.mapIndexed { index, (id, label) ->
                mapOf(
                    ID to id,
                    TENANT_COLUMN.path to "t1",
                    LABEL.path to label,
                    CREATED_AT.path to LABELLED_FROM.plusMillis(index * DAY_MILLIS),
                )
            },
        ),
    )

    /** The ids of the rows sorted by `label` in [direction], ties by id. */
    private suspend fun Target.labelled(direction: Sort.Direction): List<String> =
        list(ListQuery(MatchAllFilter, sort = listOf(Sort(LABEL, direction), Sort(QueryField(ID), Sort.Direction.ASC))))
            .map { it.path(ID).stringValue() }

    /**
     * The ids of the groups of one row each by [group] (an id, or a day from [LABELLED_FROM] that indexes [ids]),
     * sorted by [metric] in [direction], ties by the group, the first [limit].
     */
    private suspend fun Target.groupsBy(
        group: AggregationGroup,
        metric: AggregationMetric,
        direction: Sort.Direction,
        limit: Int,
        ids: List<String>,
    ): List<String> = aggregate(
        AggregationQuery(
            filter = MatchAllFilter,
            groupBy = listOf(group),
            metrics = listOf(metric),
            sort = listOf(Sort(QueryField("value"), direction), Sort(QueryField("group"), Sort.Direction.ASC)),
            limit = limit,
        ),
    ).map { row ->
        val key = row.path("group")
        if (key.isString) key.stringValue() else ids[((key.longValue() - LABELLED_FROM.toEpochMilli()) / DAY_MILLIS).toInt()]
    }

    @Test
    fun `first and last pick among the records that hold a value`() = blocking {
        val rows = orders.aggregate(
            AggregationQuery(
                filter = EqualFilter(TENANT_COLUMN, "t1"),
                groupBy = listOf(AggregationGroup.Terms(CITY, "city")),
                metrics = listOf(
                    AggregationMetric.First(QueryField("discount"), "first", orderBy = CREATED_AT),
                    AggregationMetric.Last(QueryField("discount"), "last", orderBy = CREATED_AT),
                ),
            ),
        ).associateBy { it.path("city").stringValue() }
        // Hangzhou's earliest order and Beijing's latest hold no discount: each edge is the nearest order with one.
        rows.getValue("Hangzhou").get("first").decimalValue().assert().isEqualByComparingTo(BigDecimal("0.10"))
        rows.getValue("Hangzhou").get("last").decimalValue().assert().isEqualByComparingTo(BigDecimal("0.10"))
        rows.getValue("Beijing").get("first").decimalValue().assert().isEqualByComparingTo(BigDecimal("0.20"))
        rows.getValue("Beijing").get("last").decimalValue().assert().isEqualByComparingTo(BigDecimal("0.20"))
        Unit
    }

    @Test
    fun `a date histogram buckets instants before 1970 at their own start`() = blocking {
        val history = target(HISTORY)
        fun buckets(unit: AggregationDateUnit, zone: String) = blocking {
            history.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.DateHistogram(CREATED_AT, "bucket", unit, zone)),
                    metrics = listOf(AggregationMetric.Count("count")),
                    sort = listOf(Sort(QueryField("bucket"), Sort.Direction.ASC)),
                ),
            ).map { it.path("bucket").longValue() to it.path("count").longValue() }
        }
        buckets(AggregationDateUnit.HOUR, "UTC").assert().containsExactly(
            Instant.parse("1969-12-31T12:00:00Z").toEpochMilli() to 2L,
            0L to 1L,
        )
        buckets(AggregationDateUnit.DAY, "America/New_York").assert()
            .containsExactly(Instant.parse("1969-12-31T05:00:00Z").toEpochMilli() to 3L)
        buckets(AggregationDateUnit.YEAR, "UTC").assert().containsExactly(
            Instant.parse("1969-01-01T00:00:00Z").toEpochMilli() to 2L,
            0L to 1L,
        )
        Unit
    }

    @Test
    fun `having filters groups before the metric sort and limit`() = blocking {
        val rows = orders.aggregate(
            AggregationQuery(
                filter = EqualFilter(TENANT_COLUMN, "t1"),
                groupBy = listOf(AggregationGroup.Terms(CITY, "city")),
                metrics = listOf(numeric(AggregationFunction.SUM, AMOUNT, "gmv")),
                having = HavingExpression.Condition.of("gmv", ComparisonOperator.GT, 10.0),
                sort = listOf(Sort(QueryField("gmv"), Sort.Direction.ASC)),
                limit = 1,
            ),
        )
        rows.map { it.path("city").stringValue() }.assert().containsExactly("Hangzhou")
        Unit
    }

    @Test
    fun `groups without a sort refuse more than their limit, and come back whole within it`() = blocking {
        fun byCity(limit: Int) = AggregationQuery(
            filter = EqualFilter(TENANT_COLUMN, "t1"),
            groupBy = listOf(AggregationGroup.Terms(CITY, "city")),
            metrics = listOf(AggregationMetric.Count("orders")),
            limit = limit,
        )
        val refused = runCatching { orders.aggregate(byCity(2)) }.exceptionOrNull()
        refused.assert().isInstanceOf(QueryRequestException::class.java)
        (refused as QueryRequestException).violation.assert().isEqualTo(QueryViolation.TooManyGroups(2))
        orders.aggregate(byCity(3)).map { it.path("city").stringValue() }
            .assert().containsExactly("Beijing", "Hangzhou", "Shanghai")
        // A sort that names no limit asks for no top N either: past the default limit it is refused, not cut.
        val many = labelled((0..AggregationQuery.DEFAULT_LIMIT).map { "g${100 + it}" to "label" })
        fun sorted(group: AggregationGroup, by: String, limit: Int? = null, without: String = "none") =
            AggregationQuery(
                filter = NotEqualFilter(QueryField(ID), without),
                groupBy = listOf(group),
                metrics = listOf(AggregationMetric.Count("count")),
                sort = listOf(Sort(QueryField(by), Sort.Direction.DESC)),
                limit = limit,
            )
        // By the storage, and by the core, which orders by a metric itself after a dense fill it computes.
        listOf(
            AggregationGroup.Terms(QueryField(ID), "group"),
            AggregationGroup.DateHistogram(
                CREATED_AT,
                "group",
                AggregationDateUnit.DAY,
                timeZone = "UTC",
                dense = true,
            ),
        ).forEach { group ->
            listOf("group", "count").forEach { by ->
                val label = "${group.javaClass.simpleName} by $by"
                val cut = runCatching { many.aggregate(sorted(group, by)) }.exceptionOrNull()
                (cut as? QueryRequestException)?.violation.assert().describedAs(label)
                    .isEqualTo(QueryViolation.TooManyGroups(AggregationQuery.DEFAULT_LIMIT))
                many.aggregate(sorted(group, by, without = "g100")).assert().describedAs("$label, whole")
                    .hasSize(AggregationQuery.DEFAULT_LIMIT)
                many.aggregate(sorted(group, by, AggregationQuery.DEFAULT_LIMIT)).assert()
                    .describedAs("$label, a top N").hasSize(AggregationQuery.DEFAULT_LIMIT)
            }
        }
        Unit
    }

    @Test
    fun `date histograms key buckets by the local start of the unit`() = blocking {
        val zone = ZoneId.of("Asia/Shanghai")
        val rows = orders.aggregate(
            AggregationQuery(
                filter = EqualFilter(TENANT_COLUMN, "t1"),
                groupBy = listOf(AggregationGroup.DateHistogram(CREATED_AT, "day", AggregationDateUnit.DAY, zone.id)),
                metrics = listOf(AggregationMetric.Count("orders")),
            ),
        )
        fun day(month: Int, day: Int) = LocalDate.of(2025, month, day).atStartOfDay(zone).toInstant().toEpochMilli()
        rows.map { it.get("day").asLong() to it.get("orders").asLong() }.assert().containsExactly(
            day(1, 1) to 1L,
            day(1, 2) to 2L,
            day(2, 1) to 1L,
            day(2, 15) to 1L,
        )

        // Fixed non-whole-hour offsets (such as +05:30) work consistently across date-histogram and date-part groups.
        val halfHourOffset = ZoneId.of("+05:30")
        val offsetRows = orders.aggregate(
            AggregationQuery(
                filter = EqualFilter(TENANT_COLUMN, "t1"),
                groupBy = listOf(
                    AggregationGroup.DateHistogram(CREATED_AT, "day", AggregationDateUnit.DAY, "+05:30"),
                ),
                metrics = listOf(AggregationMetric.Count("orders")),
            ),
        )
        fun offsetDay(month: Int, day: Int) =
            LocalDate.of(2025, month, day).atStartOfDay(halfHourOffset).toInstant().toEpochMilli()
        offsetRows.map { it.get("day").asLong() to it.get("orders").asLong() }.assert().containsExactly(
            offsetDay(1, 1) to 1L,
            offsetDay(1, 2) to 2L,
            offsetDay(2, 1) to 1L,
            offsetDay(2, 15) to 1L,
        )
        val offsetParts = orders.aggregate(
            AggregationQuery(
                filter = EqualFilter(TENANT_COLUMN, "t1"),
                groupBy = listOf(
                    AggregationGroup.DatePart(CREATED_AT, "hour", AggregationDatePart.HOUR_OF_DAY, "+05:30"),
                ),
                metrics = listOf(AggregationMetric.Count("orders")),
            ),
        )
        offsetParts.map { it.get("hour").asInt() to it.get("orders").asLong() }.assert().containsExactly(
            5 to 2L,
            6 to 1L,
            15 to 1L,
            17 to 1L,
        )
        Unit
    }

    @Test
    fun `date histograms on a repeated midnight key day and month buckets at the first midnight`() = blocking {
        // America/Havana 2020-11-01 fell back from 01:00 CDT (-04:00) to 00:00 CST (-05:00), repeating midnight on
        // the 1st of the month; Asia/Amman 2021-10-29 repeated midnight east of Greenwich (+03:00 -> +02:00).
        val repeated = target(REPEATED_MIDNIGHT)
        suspend fun buckets(unit: AggregationDateUnit, zone: String, ids: List<String>) = repeated.aggregate(
            AggregationQuery(
                filter = InFilter(QueryField(ID), ids),
                groupBy = listOf(AggregationGroup.DateHistogram(CREATED_AT, "bucket", unit, zone)),
                metrics = listOf(AggregationMetric.Count("count")),
                sort = listOf(Sort(QueryField("bucket"), Sort.Direction.ASC)),
            ),
        ).map { Instant.ofEpochMilli(it.path("bucket").longValue()).toString() to it.path("count").longValue() }

        buckets(AggregationDateUnit.DAY, "America/Havana", listOf("h1", "h2", "h3")).assert().containsExactly(
            "2020-11-01T04:00:00Z" to 2L,
            "2020-11-15T05:00:00Z" to 1L,
        )
        buckets(AggregationDateUnit.MONTH, "America/Havana", listOf("h1", "h2", "h3")).assert().containsExactly(
            "2020-11-01T04:00:00Z" to 3L,
        )
        buckets(AggregationDateUnit.DAY, "Asia/Amman", listOf("a1", "a2")).assert().containsExactly(
            "2021-10-28T21:00:00Z" to 2L,
        )
        Unit
    }

    @Test
    fun `negative zero and positive zero merge across terms, histogram and distinct count`() = blocking {
        val zeros = target(SIGNED_ZEROS)
        val product = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(AMOUNT),
            AggregationExpression.Field(QueryField("quantity")),
        )
        assertSignedZeroGroups(zeros, product)
        assertSignedZeroDistinct(zeros, product)
        assertSignedZeroInFilters(zeros)
        Unit
    }

    private suspend fun assertSignedZeroGroups(zeros: Target, product: AggregationExpression) {
        val nullableScore = QueryField("nullable_score")
        val ratio = QueryField("ratio")
        val nullableRatio = QueryField("nullable_ratio")

        fun keyOf(row: ObjectNode, alias: String): BigDecimal? {
            val node = row.path(alias)
            if (node.isNull) return null
            val decimal = node.decimalValue()
            return if (decimal.compareTo(BigDecimal.ZERO) == 0) BigDecimal.ZERO else decimal.stripTrailingZeros()
        }

        suspend fun groupedCounts(group: AggregationGroup): List<Pair<BigDecimal?, Long>> = zeros.aggregate(
            AggregationQuery(
                groupBy = listOf(group),
                metrics = listOf(AggregationMetric.Count("n")),
                sort = listOf(Sort(QueryField(group.alias), Sort.Direction.ASC)),
            ),
        ).map { keyOf(it, group.alias) to it.path("n").longValue() }

        val nonNullExpected = listOf(BigDecimal.ZERO to 2L, BigDecimal("1.5") to 1L, BigDecimal("2") to 1L)
        val nonNullHistExpected = listOf(BigDecimal.ZERO to 2L, BigDecimal.ONE to 1L, BigDecimal("2") to 1L)
        val nullableExpected = listOf(null to 1L, BigDecimal.ZERO to 2L, BigDecimal("1.5") to 1L)
        val nullableHistExpected = listOf(null to 1L, BigDecimal.ZERO to 2L, BigDecimal.ONE to 1L)

        // TERMS over computed expression (0 * -3 = -0.0 vs 0 * 3 = +0.0) and Float64 / Float32 columns.
        groupedCounts(AggregationGroup.Terms(alias = "k", expression = product))
            .assert().describedAs("terms product").containsExactlyElementsOf(nonNullExpected)
        groupedCounts(AggregationGroup.Terms(alias = "k", expression = AggregationExpression.Field(SCORE)))
            .assert().describedAs("terms Float64").containsExactlyElementsOf(nonNullExpected)
        groupedCounts(AggregationGroup.Terms(alias = "k", expression = AggregationExpression.Field(nullableScore)))
            .assert().describedAs("terms Nullable(Float64)").containsExactlyElementsOf(nullableExpected)
        groupedCounts(AggregationGroup.Terms(alias = "k", expression = AggregationExpression.Field(ratio)))
            .assert().describedAs("terms Float32").containsExactlyElementsOf(nonNullExpected)
        groupedCounts(AggregationGroup.Terms(alias = "k", expression = AggregationExpression.Field(nullableRatio)))
            .assert().describedAs("terms Nullable(Float32)").containsExactlyElementsOf(nullableExpected)

        // HISTOGRAM over computed expression and stored Float64 / Float32 columns (nullable and non-nullable).
        groupedCounts(AggregationGroup.Histogram(alias = "b", interval = 1.0, expression = product))
            .assert().describedAs("histogram product").containsExactlyElementsOf(nonNullHistExpected)
        groupedCounts(AggregationGroup.Histogram(field = SCORE, alias = "b", interval = 1.0))
            .assert().describedAs("histogram Float64").containsExactlyElementsOf(nonNullHistExpected)
        groupedCounts(AggregationGroup.Histogram(field = nullableScore, alias = "b", interval = 1.0))
            .assert().describedAs("histogram Nullable(Float64)").containsExactlyElementsOf(nullableHistExpected)
        groupedCounts(AggregationGroup.Histogram(field = ratio, alias = "b", interval = 1.0))
            .assert().describedAs("histogram Float32").containsExactlyElementsOf(nonNullHistExpected)
        groupedCounts(AggregationGroup.Histogram(field = nullableRatio, alias = "b", interval = 1.0))
            .assert().describedAs("histogram Nullable(Float32)").containsExactlyElementsOf(nullableHistExpected)
    }

    private suspend fun assertSignedZeroDistinct(zeros: Target, product: AggregationExpression) {
        val nullableScore = QueryField("nullable_score")
        val ratio = QueryField("ratio")
        val nullableRatio = QueryField("nullable_ratio")
        val excludeZ3 = NotEqualFilter(QueryField(ID), "z3")
        val distinctRow = zeros.aggregate(
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.DistinctCount(product, "d_expr"),
                    AggregationMetric.DistinctCount(product, "d_expr_filtered", filter = excludeZ3),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(SCORE), "d_f64"),
                    AggregationMetric.DistinctCount(
                        AggregationExpression.Field(SCORE),
                        "d_f64_filtered",
                        filter = excludeZ3,
                    ),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(nullableScore), "d_nf64"),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(ratio), "d_f32"),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(nullableRatio), "d_nf32"),
                ),
            ),
        ).single()
        distinctRow.path("d_expr").longValue().assert().describedAs("distinct product").isEqualTo(3L)
        distinctRow.path("d_expr_filtered").longValue().assert().describedAs("distinct product filtered").isEqualTo(2L)
        distinctRow.path("d_f64").longValue().assert().describedAs("distinct Float64").isEqualTo(3L)
        distinctRow.path("d_f64_filtered").longValue().assert().describedAs("distinct Float64 filtered").isEqualTo(2L)
        distinctRow.path("d_nf64").longValue().assert().describedAs("distinct Nullable(Float64)").isEqualTo(2L)
        distinctRow.path("d_f32").longValue().assert().describedAs("distinct Float32").isEqualTo(3L)
        distinctRow.path("d_nf32").longValue().assert().describedAs("distinct Nullable(Float32)").isEqualTo(2L)
    }

    private suspend fun assertSignedZeroInFilters(zeros: Target) {
        val nullableScore = QueryField("nullable_score")
        val ratio = QueryField("ratio")
        val nullableRatio = QueryField("nullable_ratio")
        listOf(
            "Float64" to SCORE,
            "Nullable(Float64)" to nullableScore,
            "Float32" to ratio,
            "Nullable(Float32)" to nullableRatio,
        ).forEach { (label, field) ->
            zeros.count(InFilter(field, listOf(0.0))).assert().describedAs("$label IN [0]").isEqualTo(2L)
            zeros.count(NotInFilter(field, listOf(0.0))).assert().describedAs("$label NOT_IN [0]").isEqualTo(2L)
        }
        val filtered = zeros.aggregate(
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.DistinctCount(
                        AggregationExpression.Field(SCORE),
                        "d_f64",
                        filter = NotInFilter(SCORE, listOf(0.0)),
                    ),
                    AggregationMetric.DistinctCount(
                        AggregationExpression.Field(ratio),
                        "d_f32",
                        filter = NotInFilter(ratio, listOf(0.0)),
                    ),
                ),
            ),
        ).single()
        filtered.path("d_f64").longValue().assert().describedAs("Float64 NOT_IN [0] distinct").isEqualTo(2L)
        filtered.path("d_f32").longValue().assert().describedAs("Float32 NOT_IN [0] distinct").isEqualTo(2L)
    }

    @Test
    fun `windows read every group before HAVING, alike in the storage and in the core`() = blocking {
        val query = AggregationQuery(
            filter = EqualFilter(TENANT_COLUMN, "t1"),
            groupBy = listOf(AggregationGroup.Terms(CITY, "city")),
            metrics = listOf(
                numeric(AggregationFunction.SUM, AMOUNT, "gmv"),
                AggregationMetric.Count("orders"),
                AggregationMetric.Derived(
                    "share",
                    DerivedExpression.Binary(
                        AggregationExpressionOperator.DIVIDE,
                        DerivedExpression.MetricRef("gmv"),
                        DerivedExpression.Total("gmv"),
                    ),
                ),
                AggregationMetric.Derived("rank", DerivedExpression.Rank("gmv")),
                AggregationMetric.Derived(
                    "cumulative",
                    DerivedExpression.Running("orders", Sort(QueryField("gmv"), Sort.Direction.DESC)),
                ),
            ),
            having = HavingExpression.Condition.of("rank", ComparisonOperator.LTE, 2.0),
            sort = listOf(Sort(QueryField("gmv"), Sort.Direction.DESC)),
        )
        listOf(false, true).forEach { residual ->
            val rows = orders.aggregate(query, residual)
            rows.map { it.path("city").stringValue() }.assert().containsExactly("Beijing", "Hangzhou")
            rows.map { it.get("share").asDouble() }.assert().containsExactly(35.0 / 73.5, 30.75 / 73.5)
            rows.map { it.get("rank").asDouble() }.assert().containsExactly(1.0, 2.0)
            rows.map { it.get("cumulative").asDouble() }.assert().containsExactly(2.0, 4.0)
        }
    }

    @Test
    fun `running windows follow their order within each partition, alike in the storage and in the core`() = blocking {
        val month = Sort(QueryField("month"), Sort.Direction.ASC)
        val query = AggregationQuery(
            filter = EqualFilter(TENANT_COLUMN, "t1"),
            groupBy = listOf(
                AggregationGroup.Terms(CITY, "city"),
                AggregationGroup.DateHistogram(CREATED_AT, "month", AggregationDateUnit.MONTH),
            ),
            metrics = listOf(
                numeric(AggregationFunction.SUM, AMOUNT, "gmv"),
                AggregationMetric.Derived("cumulative", DerivedExpression.Running("gmv", month, listOf("city"))),
                AggregationMetric.Derived(
                    "moving",
                    DerivedExpression.Running("gmv", month, frame = 2, function = RunningFunction.AVG),
                ),
            ),
        )
        listOf(false, true).forEach { residual ->
            val rows = orders.aggregate(query, residual)
            rows.map { it.path("city").stringValue() }.assert()
                .containsExactly("Beijing", "Beijing", "Hangzhou", "Shanghai")
            rows.map { it.get("cumulative").asDouble() }.assert().containsExactly(30.0, 35.0, 30.75, 7.75)
            // Along the month, ties by city: Beijing Jan, Hangzhou Jan, Beijing Feb, Shanghai Feb.
            rows.map { it.get("moving").asDouble() }.assert()
                .containsExactly(30.0, (30.75 + 5.0) / 2, (30.0 + 30.75) / 2, (5.0 + 7.75) / 2)
        }
    }

    @Test
    fun `a tie at the cut edge keeps the groups in key order, and the running value there sums the kept rows`() =
        blocking {
            // Beijing and Hangzhou hold two orders each, Shanghai one: each limit cuts between the tied groups (#8012).
            // The cut's order (the sort, then the groups ascending) and the running window's order (its field, then
            // the groups ascending) are one, so the running value at the last kept row holds exactly the kept rows.
            fun cut(direction: Sort.Direction, limit: Int) = AggregationQuery(
                filter = EqualFilter(TENANT_COLUMN, "t1"),
                groupBy = listOf(AggregationGroup.Terms(CITY, "city")),
                metrics = listOf(
                    AggregationMetric.Count("orders"),
                    AggregationMetric.Derived(
                        "running",
                        DerivedExpression.Running("orders", Sort(QueryField("orders"), direction)),
                    ),
                ),
                sort = listOf(Sort(QueryField("orders"), direction)),
                limit = limit,
            )
            listOf(false, true).forEach { residual ->
                val descending = orders.aggregate(cut(Sort.Direction.DESC, 1), residual)
                descending.map { it.path("city").stringValue() }.assert().containsExactly("Beijing")
                descending.map { it.get("running").asDouble() }.assert().containsExactly(2.0)
                val ascending = orders.aggregate(cut(Sort.Direction.ASC, 2), residual)
                ascending.map { it.path("city").stringValue() }.assert().containsExactly("Shanghai", "Beijing")
                ascending.map { it.get("running").asDouble() }.assert().containsExactly(1.0, 3.0)
                listOf(descending, ascending).forEach { kept ->
                    kept.last().get("running").asDouble().assert()
                        .isEqualTo(kept.sumOf { it.get("orders").asDouble() })
                }
            }
        }

    @Test
    fun `previous reads the earlier period over the shifted range`() = blocking {
        val rows = orders.aggregate(
            AggregationQuery(
                filter = AndFilter(
                    listOf(
                        EqualFilter(TENANT_COLUMN, "t1"),
                        GreaterThanOrEqualFilter(CREATED_AT, "2025-02-01T00:00:00Z"),
                    ),
                ),
                groupBy = listOf(
                    AggregationGroup.Terms(CITY, "city"),
                    AggregationGroup.DateHistogram(CREATED_AT, "month", AggregationDateUnit.MONTH),
                ),
                metrics = listOf(
                    numeric(AggregationFunction.SUM, AMOUNT, "gmv"),
                    AggregationMetric.Derived("previous", DerivedExpression.Previous("gmv", "month")),
                ),
            ),
        )
        rows.map { it.path("city").stringValue() }.assert().containsExactly("Beijing", "Shanghai")
        rows.map { it.get("previous").takeUnless { node -> node.isNull }?.asDouble() }.assert()
            .containsExactly(30.0, null)
        Unit
    }

    @Test
    fun `a metric's own filter compares a date at its millisecond, as the query's does`() = blocking {
        val at = "2026-01-01T00:00:00.000"
        val filters = listOf(
            EqualFilter(CREATED_AT, "${at}500Z"),
            EqualFilter(CREATED_AT, "2026-01-01T00:00:00Z"),
            InFilter(CREATED_AT, listOf("2026-01-01T00:00:00.001Z")),
            NotEqualFilter(CREATED_AT, "${at}900Z"),
            GreaterThanFilter(CREATED_AT, "${at}200Z"),
            LessThanOrEqualFilter(CREATED_AT, "${at}200Z"),
        )
        val query = AggregationQuery(
            filter = EqualFilter(TENANT_COLUMN, "t1"),
            metrics = filters.mapIndexed { index, filter -> AggregationMetric.Count("c$index", filter) },
        )
        val row = target(MILLIS).aggregate(query).single()
        // m1 and m2 within one millisecond, m3 in the next: as a list query's filter answers.
        filters.indices.map { row.get("c$it").asLong() }.assert().containsExactly(2L, 2L, 1L, 1L, 1L, 2L)
        // A record on the next millisecond exactly is not within the one before, in either filter.
        val edge = target(
            DatasetTable(
                name = "millis_edge",
                columns = listOf(
                    DatasetColumn(ID, DatasetColumn.Type.STRING),
                    DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                    DatasetColumn(CREATED_AT.path, DatasetColumn.Type.DATE),
                ),
                rows = listOf("e1" to "2026-01-01T00:00:00Z", "e2" to "2026-01-01T00:00:00.001Z").map { (id, at) ->
                    mapOf(ID to id, TENANT_COLUMN.path to "t1", CREATED_AT.path to Instant.parse(at))
                },
            ),
        )
        val first = EqualFilter(CREATED_AT, "2026-01-01T00:00:00Z")
        edge.list(ListQuery(first, limit = 10)).map { it.path(ID).stringValue() }.assert().containsExactly("e1")
        edge.aggregate(
            AggregationQuery(
                filter = EqualFilter(TENANT_COLUMN, "t1"),
                metrics = listOf(AggregationMetric.Count("c", first))
            )
        )
            .single().get("c").asLong().assert().isEqualTo(1L)
        Unit
    }

    @Test
    fun `a metric's own filter reads a date in every form the query's does`() = blocking {
        suspend fun counted(date: String): Long {
            val since = GreaterThanOrEqualFilter(CREATED_AT, date)
            val query = AggregationQuery(
                filter = AndFilter(listOf(EqualFilter(TENANT_COLUMN, "t1"), EqualFilter(CITY, "Beijing"))),
                metrics = listOf(AggregationMetric.Count("orders", since)),
            )
            return orders.aggregate(query).single().get("orders").asLong()
        }
        listOf(
            "2025-02-01",
            "2025-02-01T00:00:00Z",
            "2025-02-01T00:00Z",
            "2025-02-01t00:00:00z",
            "2025-02-01T08:00:00+08:00",
            "2025-02-01T08:00+08:00",
            "2025-02-01T08:00:00+08",
            "2025-01-31T24:00:00Z",
        ).forEach { form -> counted(form).assert().describedAs(form).isEqualTo(1L) }
    }

    @Test
    fun `previous moves the range in the filter of the metric it reads`() = blocking {
        val february = GreaterThanOrEqualFilter(CREATED_AT, "2025-02-01T00:00:00Z")
        val rows = orders.aggregate(
            AggregationQuery(
                filter = AndFilter(listOf(EqualFilter(TENANT_COLUMN, "t1"), EqualFilter(CITY, "Beijing"))),
                groupBy = listOf(AggregationGroup.DateHistogram(CREATED_AT, "month", AggregationDateUnit.MONTH)),
                metrics = listOf(
                    AggregationMetric.Count("orders", february),
                    AggregationMetric.Derived("previous", DerivedExpression.Previous("orders", "month")),
                ),
            ),
        )
        // January holds one order, which February's count leaves out and the month before of February counts.
        rows.map { it.get("orders").asLong() }.assert().containsExactly(0L, 1L)
        rows.map { it.get("previous").takeUnless { node -> node.isNull }?.asDouble() }.assert()
            .containsExactly(null, 1.0)
        Unit
    }

    @Test
    fun `value metrics skip missing values and an empty input keeps the empty summary`() = blocking {
        val discount = QueryField("discount")
        val discounts = orders.aggregate(
            AggregationQuery(
                filter = EqualFilter(TENANT_COLUMN, "t1"),
                metrics = listOf(
                    numeric(AggregationFunction.AVG, discount, "discount"),
                    AggregationMetric.Count("discounted", IsNotNullFilter(discount)),
                ),
            ),
        ).single()
        (discounts.get("discount").asDouble() - 0.35 / 3).assert().isBetween(-EPSILON, EPSILON)
        discounts.get("discounted").asLong().assert().isEqualTo(3)
        val empty = orders.aggregate(
            AggregationQuery(
                filter = EqualFilter(CITY, "Nowhere"),
                metrics = listOf(
                    AggregationMetric.Count("orders"),
                    numeric(AggregationFunction.SUM, AMOUNT, "gmv"),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(QueryField(ID)), "ids"),
                ),
            ),
        ).single()
        empty.get("orders").asLong().assert().isEqualTo(0)
        empty.get("gmv").isNull.assert().isTrue()
        empty.get("ids").asLong().assert().isEqualTo(0)
        Unit
    }

    @Test
    fun `a plain decimal column's sum, average, least and greatest are in its decimals, or doubles where listed`() =
        blocking {
            val decimals = target(TENTH_AND_FIFTH)
            val functions = listOf(
                AggregationFunction.SUM,
                AggregationFunction.AVG,
                AggregationFunction.MIN,
                AggregationFunction.MAX,
            )
            val row = decimals.aggregate(
                AggregationQuery(MatchAllFilter, metrics = functions.map { numeric(it, AMOUNT, it.name.lowercase()) }),
            ).single()
            val exact = EXACT_PLAIN_AGGREGATE !in semanticDivergences
            (decimals.schema.field(AMOUNT)?.rounding?.get(AggregationFunction.SUM) == NumericArithmetic.DOUBLE)
                .assert()
                .describedAs("amount SUM DOUBLE rounding must match EXACT_PLAIN_AGGREGATE")
                .isEqualTo(!exact)
            RoundingContract.assertDescriptorRounding(decimals.schema, AMOUNT, row, RoundingContract.FLOAT_EXACT)
            val wanted = if (exact) {
                listOf("0.3", "0.15", "0.1", "0.2")
            } else {
                listOf("0.30000000000000004", "0.15000000000000002", "0.1", "0.2")
            }
            functions.map { row.path(it.name.lowercase()).decimalValue() }.zip(wanted).forEach { (value, expected) ->
                value.assert().describedAs("$row").isEqualByComparingTo(BigDecimal(expected))
            }
            Unit
        }

    @Test
    fun `whole-number column sum, min and max decode into Long, Int and Map Long across backends (#10814)`(): Unit =
        blocking {
            val quantity = QueryField("quantity")
            val rows = orders.aggregate(
                AggregationQuery(
                    filter = EqualFilter(TENANT_COLUMN, "t1"),
                    groupBy = listOf(AggregationGroup.Terms(CITY, "city")),
                    metrics = listOf(
                        numeric(AggregationFunction.SUM, quantity, "total"),
                        numeric(AggregationFunction.MIN, quantity, "low"),
                        numeric(AggregationFunction.MAX, quantity, "high"),
                    ),
                    sort = listOf(Sort(QueryField("city"), Sort.Direction.ASC)),
                ),
            )
            val mapper = WowJson.mapper
            rows.map { mapper.treeToValue(it, CityWholeNumbers::class.java) }.assert().containsExactly(
                CityWholeNumbers("Beijing", 4L, 1, 3L),
                CityWholeNumbers("Hangzhou", 3L, 1, 2L),
                CityWholeNumbers("Shanghai", 4L, 4, 4L),
            )
            val beijing = mapper.treeToValue(rows.first(), Map::class.java)
            listOf(beijing["total"], beijing["low"], beijing["high"]).assert().containsExactly(4L, 1L, 3L)
        }

    private data class CityWholeNumbers(val city: String, val total: Long, val low: Int, val high: Long)

    @Test
    fun `plain decimal, wide integer and float columns match declared numeric rounding`() = blocking {
        assertColumnRounding(
            "wide_decimals",
            "amount",
            DatasetColumn.Type.DECIMAL,
            RoundingFieldKind.DECIMAL,
            listOf(BigDecimal("9999999999999999.97"), BigDecimal("9999999999999999.99")),
            RoundingContract.WIDE_DECIMAL_EXACT,
        )
        assertColumnRounding(
            "wide_integers",
            "quantity",
            DatasetColumn.Type.INTEGER,
            RoundingFieldKind.WIDE_INTEGER,
            listOf(9007199254740993L, 9007199254740997L),
            RoundingContract.WIDE_INTEGER_EXACT,
        )
        assertColumnRounding(
            "float_rounding",
            "score",
            DatasetColumn.Type.FLOAT,
            RoundingFieldKind.FLOAT,
            listOf(0.1, 0.2),
            RoundingContract.FLOAT_EXACT,
        )
    }

    private suspend fun assertColumnRounding(
        table: String,
        column: String,
        type: DatasetColumn.Type,
        kind: RoundingFieldKind,
        values: List<Any>,
        exact: Map<AggregationFunction, BigDecimal>,
    ) {
        val loaded = target(
            DatasetTable(
                name = table,
                columns = listOf(
                    DatasetColumn(ID, DatasetColumn.Type.STRING),
                    DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                    DatasetColumn(column, type),
                ),
                rows = values.mapIndexed { i, v -> mapOf(ID to "r$i", TENANT_COLUMN.path to "t1", column to v) },
            ),
        )
        val field = QueryField(column)
        val compiledField = checkNotNull(loaded.schema.field(field))
        ReferenceRoundingTable.assertMatchesReference(matrixColumn, kind, compiledField.rounding)
        val described = DefaultQueryGateway(
            QueryModelRef.Dataset(loaded.dataset.name),
            loaded.backend,
            FixedQueryModelSchemaProvider(loaded.schema),
        ).describe(QueryEntry.IN_PROCESS, QueryCaller.IN_PROCESS).fields.single { it.path == column }
        if (type == DatasetColumn.Type.FLOAT && matrixColumn != "memory") {
            compiledField.floating.assert().describedAs("$column floating on $matrixColumn").isTrue()
            described.exactNumber.assert().describedAs("$column exactNumber on $matrixColumn").isEqualTo(false)
        } else if (type == DatasetColumn.Type.DECIMAL || type == DatasetColumn.Type.INTEGER) {
            compiledField.floating.assert().describedAs("$column floating on $matrixColumn").isFalse()
            described.exactNumber.assert().describedAs("$column exactNumber on $matrixColumn").isNotEqualTo(false)
        }
        val row = loaded.aggregate(
            AggregationQuery(
                MatchAllFilter,
                metrics = RoundingContract.PLAIN_FUNCTIONS.map { numeric(it, field, it.name.lowercase()) },
            ),
        ).single()
        RoundingContract.assertRounding(loaded.schema, field, row, exact, setOf(NumericArithmetic.DOUBLE))
    }

    @Test
    fun `a computed comparison over a decimal column`() = blocking {
        // As on the snapshot model: 0.1 × 3.0 is over 0.3 and 0.3 ÷ 0.1 under 3 in doubles, neither in decimals.
        val decimals = target(TENTHS)
        suspend fun ids(expression: AggregationExpression, comparison: ComparisonOperator, value: Double) =
            decimals.list(ListQuery(ExpressionFilter(expression, comparison, value))).map { it.path(ID).stringValue() }
        ids(computed(AggregationExpressionOperator.MULTIPLY, 3.0), ComparisonOperator.GT, 0.3).assert()
            .containsExactlyInAnyOrder("tenth", "fifth", "threeTenths")
        ids(computed(AggregationExpressionOperator.DIVIDE, 0.1), ComparisonOperator.LT, 3.0).assert()
            .containsExactlyInAnyOrder("tenth", "fifth", "threeTenths")
        Unit
    }

    @Test
    fun `a sum and an average over an expression of a decimal column are doubles on every backend`() = blocking {
        val tripled = computed(AggregationExpressionOperator.MULTIPLY, 3.0)
        val row = target(TENTH_AND_FIFTH).aggregate(
            AggregationQuery(
                MatchAllFilter,
                metrics = listOf(
                    AggregationMetric.Numeric(AggregationFunction.SUM, tripled, "sum"),
                    AggregationMetric.Numeric(AggregationFunction.AVG, tripled, "avg"),
                ),
            ),
        ).single()
        row.path("sum").decimalValue().assert().describedAs("$row")
            .isEqualByComparingTo(BigDecimal("0.9000000000000001"))
        row.path("avg").decimalValue().assert().describedAs("$row")
            .isEqualByComparingTo(BigDecimal("0.45000000000000007"))
        Unit
    }

    @Test
    fun `a computed value over a decimal column beyond a double is no value and an underflow 0, or refused`() =
        blocking {
            // As on the snapshot model: 2 × 1e308 is no value, either amount times 1e-200 twice underflows to 0.
            val decimals = target(TENTH_AND_TWO)
            decimals.schema.storage.omitsComputedOverflow.assert()
                .describedAs("storage.omitsComputedOverflow must match OUT_OF_RANGE_REFUSED absence")
                .isEqualTo(OUT_OF_RANGE_REFUSED !in semanticDivergences)
            val beyond = computed(AggregationExpressionOperator.MULTIPLY, 1.0E308)
            val under = AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                computed(AggregationExpressionOperator.MULTIPLY, TINY),
                AggregationExpression.Constant(TINY),
            )
            suspend fun ids(expression: AggregationExpression, comparison: ComparisonOperator, value: Double) =
                decimals.list(ListQuery(ExpressionFilter(expression, comparison, value)))
                    .map { it.path(ID).stringValue() }
            val sum = AggregationQuery(
                MatchAllFilter,
                metrics = listOf(AggregationMetric.Numeric(AggregationFunction.SUM, beyond, "sum")),
            )
            val derivedOverflow = RoundingContract.derivedOverflowQuery(AMOUNT, DerivedExpression.MetricRef("total"))
            val windowedOverflow = RoundingContract.derivedOverflowQuery(
                AMOUNT,
                DerivedExpression.Total("total"),
                listOf(AggregationGroup.Terms(CITY, "city")),
            )
            decimals.aggregate(windowedOverflow).all { it.path("scaled").isNull }.assert()
                .describedAs("windowed derived overflow turns into null on every backend")
                .isTrue()
            val outcomes: List<suspend () -> Any> = listOf(
                { ids(beyond, ComparisonOperator.GT, 0.0) },
                { ids(under, ComparisonOperator.EQ, 0.0) },
                { decimals.aggregate(sum).single().path("sum").decimalValue() },
                { decimals.aggregate(derivedOverflow).single().path("scaled").isNull },
            )
            if (OUT_OF_RANGE_REFUSED in semanticDivergences) {
                outcomes.forEach { outcome ->
                    val refused = runCatching { outcome() }.exceptionOrNull()
                    (refused as? QueryError)?.errorCode.assert().describedAs("$refused")
                        .isEqualTo(QueryErrors.OUT_OF_RANGE)
                }
                return@blocking
            }
            outcomes[0]().assert().isEqualTo(listOf("tenth"))
            (outcomes[1]() as List<*>).assert().containsExactlyInAnyOrder("tenth", "two")
            (outcomes[2]() as BigDecimal).assert().isEqualByComparingTo(BigDecimal("1.0000000000000001E307"))
            outcomes[3]().assert().isEqualTo(true)
        }

    @Test
    fun `a subnormal constant over a decimal column is computed, or the query refused where listed`() = blocking {
        // As on the snapshot model: both amounts are over 4.9E-324, or the backend refuses the subnormal constant.
        val decimals = target(TENTH_AND_TWO)
        val compared = ExpressionFilter(AggregationExpression.Field(AMOUNT), ComparisonOperator.GT, Double.MIN_VALUE)
        if (SUBNORMAL_REFUSED in semanticDivergences) {
            val refused = runCatching { decimals.list(ListQuery(compared)) }.exceptionOrNull()
            (refused as? QuerySchemaValidationException)?.violation?.code.assert().describedAs("$refused")
                .isEqualTo(QueryErrorCodes.STORAGE_UNSUPPORTED)
            return@blocking
        }
        decimals.list(ListQuery(compared)).map { it.path(ID).stringValue() }.assert()
            .containsExactlyInAnyOrder("tenth", "two")
        Unit
    }

    @TestFactory
    fun `a float that is not finite fails the aggregation that returns it`(): List<DynamicTest> {
        val cases = nonFiniteMetricCases() + nonFiniteGroupCases() + nonFiniteHavingAndWindowCases()
        return refusesNotFinite(*cases.toTypedArray()) +
            nonFiniteMetricFilterExclusion() +
            nonFiniteNullDateIgnored()
    }

    private fun nonFiniteMetricCases(): List<NonFiniteCase> {
        val doubledScore = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(SCORE),
            AggregationExpression.Constant(2.0),
        )
        val numericMetrics = AggregationFunction.entries.map { fn ->
            fn.name.lowercase() to numeric(fn, SCORE, "value")
        }
        val extraMetrics = listOf(
            "percentile 50" to AggregationMetric.Percentile(AggregationExpression.Field(SCORE), 50.0, "value"),
            "percentile 99" to AggregationMetric.Percentile(AggregationExpression.Field(SCORE), 99.0, "value"),
            "distinct count" to AggregationMetric.DistinctCount(AggregationExpression.Field(SCORE), "value"),
            "sum of expression" to AggregationMetric.Numeric(AggregationFunction.SUM, doubledScore, "value"),
            "min of expression" to AggregationMetric.Numeric(AggregationFunction.MIN, doubledScore, "value"),
            "first ordered by float" to AggregationMetric.First(QueryField(ID), "value", orderBy = SCORE),
            "last ordered by float" to AggregationMetric.Last(QueryField(ID), "value", orderBy = SCORE),
            "count with float filter > 100" to AggregationMetric.Count("value", GreaterThanFilter(SCORE, 100.0)),
            "count with float filter < 100" to AggregationMetric.Count("value", LessThanFilter(SCORE, 100.0)),
        )
        val ungroupedCases = (numericMetrics + extraMetrics).map { (name, metric) ->
            NonFiniteCase(name, METRIC_FINITE_ERROR) { t, f ->
                target(t).aggregate(AggregationQuery(f, metrics = listOf(metric)))
            }
        }
        return listOf(
            NonFiniteCase("any", METRIC_FINITE_ERROR) { table, filter ->
                val any = target(table).schema.field(SCORE)?.binding(QueryCapability.AGGREGATE_TERMS)
                assumeBound(any, SCORE.path, QueryCapability.AGGREGATE_TERMS, "any over a float")
                grouped(table, filter, AggregationMetric.Any(SCORE, "value"))
            },
            NonFiniteCase("first", METRIC_FINITE_ERROR) { table, filter ->
                grouped(table, filter, AggregationMetric.First(SCORE, "value", orderBy = CREATED_AT))
            },
            NonFiniteCase("last", METRIC_FINITE_ERROR) { table, filter ->
                grouped(table, filter, AggregationMetric.Last(SCORE, "value", orderBy = CREATED_AT))
            },
        ) + ungroupedCases
    }

    private fun nonFiniteGroupCases(): List<NonFiniteCase> {
        val doubledScore = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(SCORE),
            AggregationExpression.Constant(2.0),
        )
        return listOf(
            "a group's key" to AggregationGroup.Terms(alias = "group", expression = AggregationExpression.Field(SCORE)),
            "histogram" to AggregationGroup.Histogram(SCORE, "group", 1.0),
            "histogram of expression" to AggregationGroup.Histogram(
                alias = "group",
                interval = 1.0,
                expression = doubledScore,
            ),
        ).map { (name, group) ->
            NonFiniteCase(name, GROUP_FINITE_ERROR) { t, f ->
                grouped(t, f, AggregationMetric.Count("count"), group)
            }
        }
    }

    private fun nonFiniteHavingAndWindowCases(): List<NonFiniteCase> {
        val byTenant = listOf(AggregationGroup.Terms(TENANT_COLUMN, "tenant"))
        val sumScore = numeric(AggregationFunction.SUM, SCORE, "value")
        return listOf(
            NonFiniteCase("having sum > 1", METRIC_FINITE_ERROR) { t, f ->
                target(t).aggregate(
                    AggregationQuery(
                        f,
                        groupBy = byTenant,
                        metrics = listOf(sumScore),
                        having = HavingExpression.Condition.of("value", ComparisonOperator.GT, 1.0),
                    ),
                )
            },
            NonFiniteCase(
                "having sum < 1",
                METRIC_FINITE_ERROR,
                expectFinite = { (it as List<*>).assert().isEmpty() },
            ) { t, f ->
                target(t).aggregate(
                    AggregationQuery(
                        f,
                        groupBy = byTenant,
                        metrics = listOf(sumScore),
                        having = HavingExpression.Condition.of("value", ComparisonOperator.LT, 1.0),
                    ),
                )
            },
            NonFiniteCase(
                "having unrelated count > 100",
                METRIC_FINITE_ERROR,
                expectFinite = { (it as List<*>).assert().isEmpty() },
            ) { t, f ->
                target(t).aggregate(
                    AggregationQuery(
                        f,
                        groupBy = byTenant,
                        metrics = listOf(AggregationMetric.Count("n"), sumScore),
                        having = HavingExpression.Condition.of("n", ComparisonOperator.GT, 100.0),
                    ),
                )
            },
            NonFiniteCase("top-N limit 1 dropping bad group", METRIC_FINITE_ERROR) { t, f ->
                target(t).aggregate(
                    AggregationQuery(
                        f,
                        groupBy = listOf(AggregationGroup.Terms(QueryField(ID), "group")),
                        metrics = listOf(sumScore),
                        sort = listOf(Sort(QueryField("group"), Sort.Direction.DESC)),
                        limit = 1,
                    ),
                )
            },
        )
    }

    private fun nonFiniteMetricFilterExclusion(): List<DynamicTest> = notFiniteTables.map { table ->
        DynamicTest.dynamicTest("metric filter excluding bad row over ${table.name}") {
            val excludeBad = NotEqualFilter(QueryField(ID), NOT_FINITE_ID)
            val row = blocking {
                target(table).aggregate(
                    AggregationQuery(
                        filter = MatchAllFilter,
                        metrics = listOf(
                            AggregationMetric.Numeric(
                                AggregationFunction.SUM,
                                AggregationExpression.Field(SCORE),
                                "value",
                                filter = excludeBad,
                            ),
                            AggregationMetric.Count(
                                "filtered",
                                filter = AndFilter(listOf(excludeBad, LessThanFilter(SCORE, 100.0))),
                            ),
                        ),
                    ),
                ).single()
            }
            row.path("value").doubleValue().assert().isBetween(6.0 - EPSILON, 6.0 + EPSILON)
            row.path("filtered").longValue().assert().isEqualTo(2L)
        }
    }

    private fun nonFiniteNullDateIgnored(): List<DynamicTest> = listOf(
        DynamicTest.dynamicTest("null-date NaN row is dropped before metrics and sibling group keys (#10747)") {
            val table = DatasetTable(
                name = "null_date_nan",
                columns = listOf(
                    DatasetColumn(ID, DatasetColumn.Type.STRING),
                    DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                    DatasetColumn(SCORE.path, DatasetColumn.Type.FLOAT),
                    DatasetColumn(CREATED_AT.path, DatasetColumn.Type.DATE, nullable = true),
                ),
                rows = listOf(
                    mapOf(ID to "d1", TENANT_COLUMN.path to "t1", SCORE.path to Double.NaN, CREATED_AT.path to null),
                    mapOf(
                        ID to "d2",
                        TENANT_COLUMN.path to "t1",
                        SCORE.path to 2.5,
                        CREATED_AT.path to Instant.parse("2025-01-01T00:00:00Z"),
                    ),
                ),
            )
            val byDay = AggregationGroup.DateHistogram(CREATED_AT, "day", AggregationDateUnit.DAY, "UTC")
            val metricRow = blocking {
                target(table).aggregate(
                    AggregationQuery(
                        MatchAllFilter,
                        groupBy = listOf(byDay),
                        metrics = listOf(numeric(AggregationFunction.SUM, SCORE, "value")),
                    ),
                ).single()
            }
            metricRow.path("value").doubleValue().assert().isBetween(2.5 - EPSILON, 2.5 + EPSILON)
            val siblingGroupRow = blocking {
                target(table).aggregate(
                    AggregationQuery(
                        MatchAllFilter,
                        groupBy = listOf(byDay, AggregationGroup.Histogram(SCORE, "band", 1.0)),
                        metrics = listOf(AggregationMetric.Count("n")),
                    ),
                ).single()
            }
            siblingGroupRow.path("n").longValue().assert().isEqualTo(1L)
        },
    )

    /** [metric] of each [group], a record each unless named, so that every row's value is read. */
    private suspend fun grouped(
        table: DatasetTable,
        filter: FilterExpression,
        metric: AggregationMetric,
        group: AggregationGroup = AggregationGroup.Terms(QueryField(ID), "group"),
    ): List<ObjectNode> =
        target(table).aggregate(AggregationQuery(filter, groupBy = listOf(group), metrics = listOf(metric)))

    /** `amount` [operator] [operand], a computed value. */
    private fun computed(operator: AggregationExpressionOperator, operand: Double): AggregationExpression =
        AggregationExpression.Binary(
            operator,
            AggregationExpression.Field(AMOUNT),
            AggregationExpression.Constant(operand),
        )

    private companion object {
        const val METRIC_FINITE_ERROR = "Aggregation metric [value] must be finite."
        const val GROUP_FINITE_ERROR = "Aggregation group [group] must be finite."
        val LABEL = QueryField("label")
        val LABELLED_FROM: Instant = Instant.parse("2025-01-01T00:00:00Z")
        const val DAY_MILLIS = 86_400_000L

        /**
         * Two orders of [DatasetQueryBackendSpec.ORDERS], their amounts 0.1 and 0.2; made on first use, as
         * [DatasetQueryBackendSpec] is initialized after this class it extends.
         */
        val TENTH_AND_FIFTH by lazy { amounts("tenth_and_fifth", "tenth" to "0.1", "fifth" to "0.2") }

        /** Two orders of [DatasetQueryBackendSpec.ORDERS], their amounts 0.1 and 2. */
        val TENTH_AND_TWO by lazy { amounts("tenth_and_two", "tenth" to "0.1", "two" to "2") }

        /** Three orders of [DatasetQueryBackendSpec.ORDERS], their amounts 0.1, 0.2 and 0.3. */
        val TENTHS by lazy { amounts("tenths", "tenth" to "0.1", "fifth" to "0.2", "threeTenths" to "0.3") }

        /**
         * Rows pairing `-0.0` and `+0.0` in both computed expressions (`amount * quantity`) and stored `Float64` /
         * `Float32` columns (nullable and non-nullable), alongside non-zero rows so sparse column encoders keep raw
         * sign bits (#11281).
         */
        val SIGNED_ZEROS = DatasetTable(
            name = "signed_zeros",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn(AMOUNT.path, DatasetColumn.Type.DECIMAL),
                DatasetColumn("quantity", DatasetColumn.Type.INTEGER),
                DatasetColumn(SCORE.path, DatasetColumn.Type.FLOAT),
                DatasetColumn("nullable_score", DatasetColumn.Type.FLOAT, nullable = true),
                DatasetColumn("ratio", DatasetColumn.Type.FLOAT32),
                DatasetColumn("nullable_ratio", DatasetColumn.Type.FLOAT32, nullable = true),
            ),
            rows = listOf(
                mapOf(
                    ID to "z1",
                    TENANT_COLUMN.path to "t1",
                    AMOUNT.path to BigDecimal("0.00"),
                    "quantity" to -3L,
                    SCORE.path to -0.0,
                    "nullable_score" to -0.0,
                    "ratio" to -0.0,
                    "nullable_ratio" to -0.0,
                ),
                mapOf(
                    ID to "z2",
                    TENANT_COLUMN.path to "t1",
                    AMOUNT.path to BigDecimal("0.00"),
                    "quantity" to 3L,
                    SCORE.path to 0.0,
                    "nullable_score" to 0.0,
                    "ratio" to 0.0,
                    "nullable_ratio" to 0.0,
                ),
                mapOf(
                    ID to "z3",
                    TENANT_COLUMN.path to "t1",
                    AMOUNT.path to BigDecimal("1.50"),
                    "quantity" to 1L,
                    SCORE.path to 1.5,
                    "nullable_score" to 1.5,
                    "ratio" to 1.5,
                    "nullable_ratio" to 1.5,
                ),
                mapOf(
                    ID to "z4",
                    TENANT_COLUMN.path to "t1",
                    AMOUNT.path to BigDecimal("2.00"),
                    "quantity" to 1L,
                    SCORE.path to 2.0,
                    "nullable_score" to null,
                    "ratio" to 2.0,
                    "nullable_ratio" to null,
                ),
            ),
        )

        /** Instants spanning historical repeated midnights in America/Havana (2020-11-01) and Asia/Amman (2021-10-29). */
        val REPEATED_MIDNIGHT = DatasetTable(
            name = "repeated_midnight",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn(CREATED_AT.path, DatasetColumn.Type.DATE),
            ),
            rows = listOf(
                "h1" to "2020-11-01T04:30:00Z",
                "h2" to "2020-11-01T05:30:00Z",
                "h3" to "2020-11-15T12:00:00Z",
                "a1" to "2021-10-28T21:30:00Z",
                "a2" to "2021-10-28T22:30:00Z",
            ).map { (id, at) -> mapOf(ID to id, TENANT_COLUMN.path to "t1", CREATED_AT.path to Instant.parse(at)) },
        )

        /** A table named [name] of orders of [DatasetQueryBackendSpec.ORDERS], each its id and amount from [orders]. */
        fun amounts(name: String, vararg orders: Pair<String, String>) = DatasetTable(
            name = name,
            columns = DatasetQueryBackendSpec.ORDERS.columns,
            rows = orders.mapIndexed { index, (id, amount) ->
                DatasetQueryBackendSpec.ORDERS.rows[index] + mapOf(ID to id, AMOUNT.path to BigDecimal(amount))
            },
        )
    }
}
