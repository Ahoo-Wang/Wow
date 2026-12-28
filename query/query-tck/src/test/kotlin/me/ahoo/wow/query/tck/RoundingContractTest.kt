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
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.query.descriptor.NumericRoundingDescriptor
import me.ahoo.wow.query.schema.AggregationSupport
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal

/** Permanent bidirectional negative-harness tests for [RoundingContract]. */
class RoundingContractTest {
    private val amount = QueryField("state.amount")

    private fun schemaWith(
        rounding: Map<AggregationFunction, NumericArithmetic>,
        approximateMetrics: Set<String> = emptySet(),
        percentile: SupportMode = SupportMode.NATIVE,
    ) = run {
        val logical = LogicalQuerySchema(
            QueryValueSchema(
                QueryValueKind.OBJECT,
                properties = mapOf(
                    "state" to QueryValueSchema(
                        QueryValueKind.OBJECT,
                        properties = mapOf(
                            "amount" to QueryValueSchema(
                                QueryValueKind.SCALAR,
                                valueTypes = setOf(QueryValueType.DECIMAL),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val path = QueryPathTemplate.of(QueryPathSegment.Property("state"), QueryPathSegment.Property("amount"))
        val template = QueryFieldBindingTemplate.of(path, null)
        QueryStorageFacts.build {
            binding(
                path,
                QueryValueBindings.of(
                    mapOf(QueryCapability.AGGREGATE_NUMERIC to template),
                    path,
                    path,
                    rounding = rounding,
                ),
            )
            approximateMetrics(*approximateMetrics.toTypedArray())
            storage(
                StorageSupport.of(
                    aggregation = AggregationSupport.of(
                        percentile = percentile,
                        distinctCount = SupportMode.NATIVE,
                    ),
                ),
            )
        }.compile(QueryModel.SNAPSHOT, logical)
    }

    private fun row(sum: String, avg: String, min: String, max: String) = WowJson.mapper.createObjectNode().apply {
        put("sum", BigDecimal(sum))
        put("avg", BigDecimal(avg))
        put("min", BigDecimal(min))
        put("max", BigDecimal(max))
    }

    @Test
    fun `stale rounding declaration fails when backend returns exact answers`() {
        val exactRow = row(
            sum = "19999999999999999.96",
            avg = "9999999999999999.98",
            min = "9999999999999999.97",
            max = "9999999999999999.99",
        )
        val staleDouble = schemaWith(mapOf(AggregationFunction.SUM to NumericArithmetic.DOUBLE))
        assertThrows<AssertionError> {
            RoundingContract.assertRounding(
                staleDouble,
                amount,
                exactRow,
                RoundingContract.WIDE_DECIMAL_EXACT,
                setOf(NumericArithmetic.DOUBLE),
            )
        }

        val exactHuge = row(
            sum = "19999999999999999999999999999999997",
            avg = "9999999999999999999999999999999998.5",
            min = "9999999999999999999999999999999998",
            max = "9999999999999999999999999999999999",
        )
        val staleDec128 = schemaWith(mapOf(AggregationFunction.SUM to NumericArithmetic.DECIMAL128))
        assertThrows<AssertionError> {
            RoundingContract.assertRounding(
                staleDec128,
                amount,
                exactHuge,
                RoundingContract.DECIMAL128_EXACT,
                setOf(NumericArithmetic.DOUBLE, NumericArithmetic.DECIMAL128),
            )
        }
    }

    @Test
    fun `undeclared rounding deviation and out-of-tolerance answers both fail`() {
        val doubledRow = row(
            sum = "2.0E+16",
            avg = "1.0E+16",
            min = "1.0E+16",
            max = "1.0E+16",
        )
        assertThrows<AssertionError> {
            RoundingContract.assertRounding(
                schemaWith(emptyMap()),
                amount,
                doubledRow,
                RoundingContract.WIDE_DECIMAL_EXACT,
                setOf(NumericArithmetic.DOUBLE),
            )
        }

        val wildRow = row(
            sum = "2.5E+16",
            avg = "1.0E+16",
            min = "1.0E+16",
            max = "1.0E+16",
        )
        val allDouble = schemaWith(RoundingContract.PLAIN_FUNCTIONS.associateWith { NumericArithmetic.DOUBLE })
        assertThrows<AssertionError> {
            RoundingContract.assertRounding(
                allDouble,
                amount,
                wildRow,
                RoundingContract.WIDE_DECIMAL_EXACT,
                setOf(NumericArithmetic.DOUBLE),
            )
        }
        RoundingContract.assertRounding(
            allDouble,
            amount,
            doubledRow,
            RoundingContract.WIDE_DECIMAL_EXACT,
            setOf(NumericArithmetic.DOUBLE),
        )
    }

    @Test
    fun `descriptor rounding rejects any silent deviation from exact reference on tenth and fifth`() {
        val doubleTenthFifth = row(
            sum = "0.30000000000000004",
            avg = "0.15000000000000002",
            min = "0.1",
            max = "0.2",
        )
        // Missing rounding altogether fails.
        assertThrows<AssertionError> {
            RoundingContract.assertDescriptorRounding(
                schemaWith(emptyMap()),
                amount,
                doubleTenthFifth,
                RoundingContract.FLOAT_EXACT,
            )
        }
        // Declaring SUM only while AVG also diverges fails.
        assertThrows<AssertionError> {
            RoundingContract.assertDescriptorRounding(
                schemaWith(mapOf(AggregationFunction.SUM to NumericArithmetic.DOUBLE)),
                amount,
                doubleTenthFifth,
                RoundingContract.FLOAT_EXACT,
            )
        }
        // Declaring both SUM and AVG as DOUBLE passes and is verified in describe().analysis.rounding.
        RoundingContract.assertDescriptorRounding(
            schemaWith(
                mapOf(
                    AggregationFunction.SUM to NumericArithmetic.DOUBLE,
                    AggregationFunction.AVG to NumericArithmetic.DOUBLE,
                ),
            ),
            amount,
            doubleTenthFifth,
            RoundingContract.FLOAT_EXACT,
        )
    }

    @Test
    fun `approximate metric honesty rejects undeclared divergence from exact reference`() {
        val exactSchema = schemaWith(emptyMap())
        val approxSchema = schemaWith(emptyMap(), approximateMetrics = setOf("PERCENTILE", "DISTINCT_COUNT"))

        // Exact matches pass without approximate declaration.
        RoundingContract.assertPercentile(exactSchema, BigDecimal("30.0"), BigDecimal("30.0"), 25.0..35.0)
        RoundingContract.assertDistinctCount(exactSchema, BigDecimal("3"), 3L, 1.0..5.0)

        // Undeclared divergence from exact fails for both PERCENTILE and DISTINCT_COUNT.
        assertThrows<AssertionError> {
            RoundingContract.assertPercentile(exactSchema, BigDecimal("31.25"), BigDecimal("30.0"), 25.0..35.0)
        }
        assertThrows<AssertionError> {
            RoundingContract.assertDistinctCount(exactSchema, BigDecimal("4"), 3L, 1.0..5.0)
        }

        // Declared approximate metric passes within bounds and rejects out-of-bounds answers.
        RoundingContract.assertPercentile(approxSchema, BigDecimal("31.25"), BigDecimal("30.0"), 25.0..35.0)
        assertThrows<AssertionError> {
            RoundingContract.assertPercentile(approxSchema, BigDecimal("99.0"), BigDecimal("30.0"), 25.0..35.0)
        }
    }

    @Test
    fun `exact plain-field schema publishes double rounding for statistical, expression, and derived analyses only`() {
        val exactSchema = schemaWith(emptyMap())
        val descriptor = RoundingContract.describe(exactSchema)
        descriptor.analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor("double", listOf("stddev", "variance", "percentile"), listOf("state.amount")),
            NumericRoundingDescriptor("double", listOf("expression", "derived"), emptyList()),
        )
        RoundingContract.assertDescriptorRounding(
            exactSchema,
            amount,
            row(sum = "0.3", avg = "0.15", min = "0.1", max = "0.2"),
            RoundingContract.FLOAT_EXACT,
        )

        val noPercentile = schemaWith(emptyMap(), percentile = SupportMode.NONE)
        RoundingContract.describe(noPercentile).analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor("double", listOf("stddev", "variance"), listOf("state.amount")),
            NumericRoundingDescriptor("double", listOf("expression", "derived"), emptyList()),
        )
        RoundingContract.assertDescriptorRounding(
            noPercentile,
            amount,
            row(sum = "0.3", avg = "0.15", min = "0.1", max = "0.2"),
            RoundingContract.FLOAT_EXACT,
        )
    }
}
