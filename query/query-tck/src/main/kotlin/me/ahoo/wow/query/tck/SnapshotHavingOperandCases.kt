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
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.EXACT_PLAIN_AGGREGATE
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.BigInteger

/**
 * The cases of the snapshot contract ([QueryBackendSpec], which extends this class and is the one a backend's test
 * extends) on numeric precision and double normalization: HAVING operands (#9037), exact sums past 2^63 (#10641),
 * and canonicalizing `-0.0` to `+0.0` across computed expressions. A backend that computes a plain field's sum in
 * doubles lists [EXACT_PLAIN_AGGREGATE] and is held to the doubles' answer. They read [SnapshotQueryFixtures]'
 * fixtures and hooks; see there for the chain of families this class is part of.
 */
@WowSpi
abstract class SnapshotHavingOperandCases internal constructor() : SnapshotValueComparisonCases() {
    @Test
    fun `plain decimal, wide integer, and int32 aggregations match declared numeric rounding`(): Unit = blocking {
        val fixture = given(
            listOf(
                snapshot("w1", """{"status":"W","amount":9999999999999999.97}"""),
                snapshot("w2", """{"status":"W","amount":9999999999999999.99}"""),
                snapshot("n1", """{"status":"N","quantity":9007199254740993}"""),
                snapshot("n2", """{"status":"N","quantity":9007199254740997}"""),
                snapshot("x1", """{"status":"X","amount":9999999999999999999999999999999999}"""),
                snapshot("x2", """{"status":"X","amount":9999999999999999999999999999999998}"""),
                snapshot("i1", """{"status":"I"}""", version = 1_000_000_001),
                snapshot("i2", """{"status":"I"}""", version = 1_000_000_003),
            ),
        )
        fun rowFor(status: String, field: QueryField<*>) = blocking {
            fixture.aggregate(
                AggregationQuery(
                    filter = EqualFilter(STATUS, status),
                    metrics = RoundingContract.PLAIN_FUNCTIONS.map {
                        AggregationMetric.Numeric(it, AggregationExpression.Field(field), it.name.lowercase())
                    },
                ),
            ).single()
        }
        val version = QueryField(SnapshotFields.VERSION)
        ReferenceRoundingTable.assertMatchesReference(
            matrixColumn,
            RoundingFieldKind.DECIMAL,
            fixture.schema.field(AMOUNT)?.rounding.orEmpty(),
        )
        ReferenceRoundingTable.assertMatchesReference(
            matrixColumn,
            RoundingFieldKind.WIDE_INTEGER,
            fixture.schema.field(QUANTITY)?.rounding.orEmpty(),
        )
        ReferenceRoundingTable.assertMatchesReference(
            matrixColumn,
            RoundingFieldKind.INT32,
            fixture.schema.field(version)?.rounding.orEmpty(),
        )
        fixture.schema.field(version)?.rounding.orEmpty().assert().isEmpty()
        RoundingContract.assertRounding(
            fixture.schema,
            AMOUNT,
            rowFor("W", AMOUNT),
            RoundingContract.WIDE_DECIMAL_EXACT,
            setOf(NumericArithmetic.DOUBLE),
        )
        RoundingContract.assertRounding(
            fixture.schema,
            QUANTITY,
            rowFor("N", QUANTITY),
            RoundingContract.WIDE_INTEGER_EXACT,
            setOf(NumericArithmetic.DOUBLE),
        )
        RoundingContract.assertRounding(
            fixture.schema,
            AMOUNT,
            rowFor("X", AMOUNT),
            RoundingContract.DECIMAL128_EXACT,
            setOf(NumericArithmetic.DOUBLE, NumericArithmetic.DECIMAL128),
        )
        RoundingContract.assertRounding(
            fixture.schema,
            version,
            rowFor("I", version),
            RoundingContract.INT32_EXACT,
            setOf(NumericArithmetic.DOUBLE, NumericArithmetic.DECIMAL128),
        )
    }

    @Test
    fun `aggregation percentile matches the exact reference unless declared approximate`(): Unit = blocking {
        val fixture = given(orders())
        assumeSupported(
            fixture.schema.storage.aggregation.percentile,
            "storage.aggregation.percentile",
            "percentiles",
        )
        val row = fixture.aggregate(
            AggregationQuery(
                filter = MatchAllFilter,
                metrics = listOf(
                    AggregationMetric.Percentile(AggregationExpression.Field(AMOUNT), 50.0, "p50"),
                    AggregationMetric.Percentile(AggregationExpression.Field(AMOUNT), 90.0, "p90"),
                ),
            ),
        ).single()
        // Amounts: 10.5, 20, 30, 40, 50 -> exact nearest-rank p50 = 30.0, p90 = 50.0.
        RoundingContract.assertPercentile(
            fixture.schema,
            row.path("p50").decimalValue(),
            BigDecimal("30.0"),
            20.0..40.0,
        )
        RoundingContract.assertPercentile(
            fixture.schema,
            row.path("p90").decimalValue(),
            BigDecimal("50.0"),
            40.0..50.0,
        )
        // Percentile evaluates in IEEE-754 doubles on every backend (AnalysisDescriptor KDoc, #8015):
        // 2^53 + 1 (9007199254740993) rounds to 2^53 (9007199254740992) on exact-rank backends as well.
        val wide = given(listOf(snapshot("wide", """{"status":"WIDE","quantity":9007199254740993}""")))
        val wideRow = wide.aggregate(
            AggregationQuery(
                filter = EqualFilter(STATUS, "WIDE"),
                metrics = listOf(AggregationMetric.Percentile(AggregationExpression.Field(QUANTITY), 50.0, "p50")),
            ),
        ).single()
        RoundingContract.assertPercentile(
            wide.schema,
            wideRow.path("p50").decimalValue(),
            BigDecimal("9007199254740992.0"),
            9.0e15..9.01e15,
        )
    }

    @Test
    fun `a HAVING operand past a double meets an exact sum as the number its text spells`(): Unit = blocking {
        val fixture = given(
            listOf(
                snapshot("past", """{"status":"PAST","quantity":9007199254740993}"""),
                snapshot("even", """{"status":"EVEN","quantity":9007199254740992}"""),
            ),
        )
        val operand = BigDecimal("9007199254740993")
        val kept = listOf(
            "eq" to HavingExpression.Condition.of(TOTAL, ComparisonOperator.EQ, operand),
            "gt" to HavingExpression.Condition.of(TOTAL, ComparisonOperator.GT, operand),
            "gte" to HavingExpression.Condition.of(TOTAL, ComparisonOperator.GTE, operand),
            "lt" to HavingExpression.Condition.of(TOTAL, ComparisonOperator.LT, operand),
            "between" to HavingExpression.Between.of(TOTAL, operand, operand),
            "in" to HavingExpression.In.of(TOTAL, listOf(operand)),
        ).flatMap { (label, having) ->
            fixture.aggregate(
                sum(AggregationExpression.Field(QUANTITY), having)
            ).map { "$label ${it.status()}" }.sorted()
        }
        val expected = if (EXACT_PLAIN_AGGREGATE in semanticDivergences) {
            // In doubles both sums and the operand are 2^53.
            listOf("eq EVEN", "eq PAST", "gte EVEN", "gte PAST", "between EVEN", "between PAST", "in EVEN", "in PAST")
        } else {
            listOf("eq PAST", "gte PAST", "lt EVEN", "between PAST", "in PAST")
        }
        kept.assert().isEqualTo(expected)
    }

    @Test
    fun `a sum of whole numbers past 2^63 keeps its digits, and a HAVING operand meets it so`(): Unit = blocking {
        // Each value fits 64 bits; no sum of two does (#10641).
        val fixture = given(
            listOf(
                snapshot("past-1", """{"status":"PAST","quantity":5000000000000000001}"""),
                snapshot("past-2", """{"status":"PAST","quantity":5000000000000000001}"""),
                snapshot("even-1", """{"status":"EVEN","quantity":5000000000000000000}"""),
                snapshot("even-2", """{"status":"EVEN","quantity":5000000000000000000}"""),
            ),
        )
        val past = BigDecimal("10000000000000000002")
        val even = BigDecimal("10000000000000000000")
        val quantity = AggregationExpression.Field(QUANTITY)
        val doubles = EXACT_PLAIN_AGGREGATE in semanticDivergences
        fixture.aggregate(sum(quantity)).associate {
            it.status() to it.path(TOTAL).decimalValue().setScale(0)
        }.assert().isEqualTo(mapOf("PAST" to if (doubles) even else past, "EVEN" to even))

        val kept = fixture.aggregate(
            sum(quantity, HavingExpression.Condition.of(TOTAL, ComparisonOperator.EQ, past))
        ).map { it.status() }.sorted()
        // In doubles both sums and the operand are 10^19.
        kept.assert().isEqualTo(if (doubles) listOf("EVEN", "PAST") else listOf("PAST"))
    }

    @Test
    fun `a HAVING operand meets a sum computed in doubles as its double`(): Unit = blocking {
        val fixture = given(
            listOf(
                snapshot("tenth", """{"status":"BOTH","amount":0.1}"""),
                snapshot("fifth", """{"status":"BOTH","amount":0.2}"""),
            ),
        )
        // An expression's sum is a double on every backend: 0.1 + 0.2 is 0.30000000000000004, which the operand's
        // text, longer than the double's, rounds to.
        val doubled = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(AMOUNT),
            AggregationExpression.Constant(1.0),
        )
        val having = HavingExpression.Condition.of(TOTAL, ComparisonOperator.EQ, BigDecimal("0.300000000000000044"))
        fixture.aggregate(sum(doubled, having)).map { it.status() }.assert().containsExactly("BOTH")
        // An operand a double cannot tell from 0 is 0 to it, as it always was: never a store's failure to cast it.
        val tiny = HavingExpression.Condition.of(TOTAL, ComparisonOperator.GT, BigDecimal("1E-400"))
        fixture.aggregate(sum(doubled, tiny)).map { it.status() }.assert().containsExactly("BOTH")
    }

    @Test
    fun `computed expressions normalize negative zero to positive zero across terms, histogram and distinct count`(): Unit =
        blocking {
            val fixture = given(
                listOf(
                    snapshot("z1", """{"amount":0,"quantity":-3}"""),
                    snapshot("z2", """{"amount":0,"quantity":3}"""),
                    snapshot("z3", """{"amount":2,"quantity":3}"""),
                ),
            )
            val product = AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Field(AMOUNT),
                AggregationExpression.Field(QUANTITY),
            )
            val termsRows = fixture.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(alias = "bucket", expression = product)),
                    metrics = listOf(AggregationMetric.Count("count")),
                    sort = listOf(Sort(QueryField("bucket"), Sort.Direction.ASC)),
                ),
            )
            termsRows.map { it.path("bucket").doubleValue() to it.path("count").longValue() }
                .assert().containsExactly(0.0 to 2L, 6.0 to 1L)
            java.lang.Double.doubleToRawLongBits(termsRows[0].path("bucket").doubleValue()).assert().isEqualTo(0L)

            val histRows = fixture.aggregate(
                AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.Histogram(alias = "bucket", interval = 5.0, expression = product),
                    ),
                    metrics = listOf(AggregationMetric.Count("count")),
                    sort = listOf(Sort(QueryField("bucket"), Sort.Direction.ASC)),
                ),
            )
            histRows.map { it.path("bucket").doubleValue() to it.path("count").longValue() }
                .assert().containsExactly(0.0 to 2L, 5.0 to 1L)
            java.lang.Double.doubleToRawLongBits(histRows[0].path("bucket").doubleValue()).assert().isEqualTo(0L)

            if (fixture.schema.storage.aggregation.distinctCount != SupportMode.NONE) {
                val dcRow = fixture.aggregate(
                    AggregationQuery(
                        metrics = listOf(AggregationMetric.DistinctCount(product, "dc")),
                    ),
                ).single()
                dcRow.path("dc").longValue().assert().isEqualTo(2L)
            }
        }

    @Test
    fun `whole-number sum, min and max decode into Long, Int, BigInteger and Map Long across backends (#10814)`(): Unit =
        blocking {
            val fixture = given(
                listOf(
                    snapshot("s1", """{"status":"SMALL","quantity":1}"""),
                    snapshot("s2", """{"status":"SMALL","quantity":2}"""),
                    snapshot("e1", """{"status":"EMPTY"}"""),
                    snapshot("h1", """{"status":"HUGE","quantity":5000000000000000001}"""),
                    snapshot("h2", """{"status":"HUGE","quantity":5000000000000000001}"""),
                ),
            )
            val quantity = AggregationExpression.Field(QUANTITY)
            val rows = fixture.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
                    metrics = listOf(
                        AggregationMetric.Numeric(AggregationFunction.SUM, quantity, TOTAL),
                        AggregationMetric.Numeric(AggregationFunction.MIN, quantity, "low"),
                        AggregationMetric.Numeric(AggregationFunction.MAX, quantity, "high"),
                    ),
                    sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
                ),
            ).associateBy { it.status() }
            val mapper = WowJson.mapper
            mapper.treeToValue(rows.getValue("SMALL"), WholeNumbers::class.java).assert()
                .isEqualTo(WholeNumbers("SMALL", 3L, 1, 2L))
            mapper.treeToValue(rows.getValue("EMPTY"), WholeNumbers::class.java).assert()
                .isEqualTo(WholeNumbers("EMPTY", null, null, null))
            val smallMap = mapper.treeToValue(rows.getValue("SMALL"), Map::class.java)
            listOf(smallMap[TOTAL], smallMap["low"], smallMap["high"]).assert().containsExactly(3L, 1L, 2L)
            val expectedHuge = if (EXACT_PLAIN_AGGREGATE in semanticDivergences) {
                BigInteger("10000000000000000000")
            } else {
                BigInteger("10000000000000000002")
            }
            mapper.treeToValue(rows.getValue("HUGE"), HugeTotal::class.java).assert()
                .isEqualTo(HugeTotal("HUGE", expectedHuge))
            mapper.treeToValue(rows.getValue("HUGE"), Map::class.java)[TOTAL].assert().isEqualTo(expectedHuge)
        }

    private data class WholeNumbers(val status: String, val total: Long?, val low: Int?, val high: Long?)

    private data class HugeTotal(val status: String, val total: BigInteger)

    private fun sum(expression: AggregationExpression, having: HavingExpression? = null) = AggregationQuery(
        groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
        metrics = listOf(AggregationMetric.Numeric(AggregationFunction.SUM, expression, TOTAL)),
        having = having,
    )

    private fun ObjectNode.status(): String = path("status").asString()

    private companion object {
        const val TOTAL = "total"
        val STATUS = QueryField("state.status")
        val QUANTITY = QueryField("state.quantity")
        val AMOUNT = QueryField("state.amount")
    }
}
