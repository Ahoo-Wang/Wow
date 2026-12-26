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

package me.ahoo.wow.query.memory

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.assertj.core.data.Offset
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import kotlin.math.sqrt

class InMemoryAggregationNumericEdgesTest {
    private suspend fun gateway(rows: List<ObjectNode>): DefaultQueryGateway {
        val storage = InMemoryDatasetStorage()
        val dataset = QueryDataset.of(AggregateType("query", "numeric_edges")) {
            tenant("tenant")
            identity("id")
            storage(storage.put("numeric_edges", rows))
            field("id") { types(QueryValueType.STRING) }
            field("tenant") { types(QueryValueType.STRING) }
            field("grp") { types(QueryValueType.STRING) }
            field("amount") { types(QueryValueType.DECIMAL) }
            field("factor") { types(QueryValueType.DECIMAL) }
        }
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val schema = catalog.schema(dataset.name, QueryModel.DATASET)
        val backend = checkNotNull(storage.binding(dataset)).backend
        return DefaultQueryGateway(
            dataset.name,
            backend,
            FixedQueryModelSchemaProvider(schema),
            model = QueryModel.DATASET,
        )
    }

    private fun row(id: String, amount: Double, factor: Double = 1.0, grp: String = "all"): ObjectNode =
        WowJson.mapper.createObjectNode()
            .put("id", id)
            .put("tenant", "t1")
            .put("grp", grp)
            .put("amount", amount)
            .put("factor", factor)

    private fun product(): AggregationExpression = AggregationExpression.Binary(
        AggregationExpressionOperator.MULTIPLY,
        AggregationExpression.Field(QueryField("amount")),
        AggregationExpression.Field(QueryField("factor")),
    )

    @Test
    fun `GroupWindows rank ties groups whose numeric expression evaluates to negative zero and positive zero (#9311)`() =
        runTest {
            val gw = gateway(
                listOf(
                    row("r1", amount = 0.0, factor = -1.0, grp = "neg"),
                    row("r2", amount = 0.0, factor = 1.0, grp = "pos"),
                ),
            )
            val rows = gw.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("grp"), alias = "grp")),
                    metrics = listOf(
                        AggregationMetric.Numeric(AggregationFunction.MIN, product(), "prod"),
                        AggregationMetric.Derived(
                            "rk",
                            DerivedExpression.Rank("prod", direction = Sort.Direction.ASC),
                        ),
                    ),
                    sort = listOf(Sort(QueryField("grp"), Sort.Direction.ASC)),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()

            rows.associate { it.path("grp").stringValue() to it.path("rk").doubleValue() }
                .assert()
                .isEqualTo(mapOf("neg" to 1.0, "pos" to 1.0))
        }

    @Test
    fun `InMemoryAggregation distinct count on an expression treats negative zero and positive zero as one value (#9311)`() =
        runTest {
            val missingAmount = WowJson.mapper.createObjectNode()
                .put("id", "r4")
                .put("tenant", "t1")
                .put("grp", "all")
                .putNull("amount")
                .put("factor", 1.0)
            val gw = gateway(
                listOf(
                    row("r1", amount = 0.0, factor = -1.0),
                    row("r2", amount = 0.0, factor = 1.0),
                    row("r3", amount = 2.0, factor = 1.0),
                    missingAmount,
                ),
            )
            val rows = gw.aggregate(
                AggregationQuery(
                    metrics = listOf(AggregationMetric.DistinctCount(product(), "dc")),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()

            rows.single().path("dc").longValue().assert().isEqualTo(2L)
        }

    @Test
    fun `expression AVG, VARIANCE and STDDEV stay finite on identical huge doubles (#9312)`() = runTest {
        val gw = gateway(listOf(row("r1", 1e308), row("r2", 1e308)))
        val rows = gw.aggregate(
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Numeric(AggregationFunction.AVG, product(), "avg"),
                    AggregationMetric.Numeric(
                        AggregationFunction.VARIANCE,
                        AggregationExpression.Field(QueryField("amount")),
                        "variance",
                    ),
                    AggregationMetric.Numeric(
                        AggregationFunction.STDDEV,
                        AggregationExpression.Field(QueryField("amount")),
                        "stddev",
                    ),
                ),
            ),
            QueryCaller.IN_PROCESS,
        ).toList()

        val single = rows.single()
        single.path("avg").doubleValue().assert().isEqualTo(1e308)
        single.path("variance").doubleValue().assert().isEqualTo(0.0)
        single.path("stddev").doubleValue().assert().isEqualTo(0.0)
    }

    @Test
    fun `scaled variance and stddev avoid intermediate squaring overflow (#9312)`() = runTest {
        // [1e200, -1e200]: naive (x - mean)^2 overflows to Infinity, but true stddev is 1e200.
        val wideStddev = gateway(listOf(row("r1", 1e200), row("r2", -1e200))).aggregate(
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.STDDEV,
                        AggregationExpression.Field(QueryField("amount")),
                        "stddev",
                    ),
                ),
            ),
            QueryCaller.IN_PROCESS,
        ).toList()
        wideStddev.single().path("stddev").doubleValue().assert().isEqualTo(1e200)

        // [1e154, -1e154]: naive sum of squares overflows to Infinity, but true variance is 1e308.
        val finiteVariance = gateway(listOf(row("r1", 1e154), row("r2", -1e154))).aggregate(
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.VARIANCE,
                        AggregationExpression.Field(QueryField("amount")),
                        "variance",
                    ),
                    AggregationMetric.Numeric(
                        AggregationFunction.STDDEV,
                        AggregationExpression.Field(QueryField("amount")),
                        "stddev",
                    ),
                ),
            ),
            QueryCaller.IN_PROCESS,
        ).toList()
        finiteVariance.single().path("variance").doubleValue().assert().isCloseTo(1e308, Offset.offset(1e293))
        finiteVariance.single().path("stddev").doubleValue().assert().isEqualTo(1e154)
    }

    @Test
    fun `scaled variance and stddev handle asymmetric huge inputs and subtraction overflow (#9312)`() = runTest {
        // Asymmetric: maxAbs^2 (1.35e154^2 = 1.8225e308) > Double.MAX_VALUE, but true variance is 2.025e307 (finite).
        val asymmetricRows = listOf(row("r0", 1.5e154)) + (1..9).map { row("r$it", 0.0) }
        val asymmetric = gateway(asymmetricRows).aggregate(
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.VARIANCE,
                        AggregationExpression.Field(QueryField("amount")),
                        "variance",
                    ),
                    AggregationMetric.Numeric(
                        AggregationFunction.STDDEV,
                        AggregationExpression.Field(QueryField("amount")),
                        "stddev",
                    ),
                ),
            ),
            QueryCaller.IN_PROCESS,
        ).toList()
        asymmetric.single().path("variance").doubleValue().assert().isCloseTo(2.025e307, Offset.offset(1e293))
        asymmetric.single().path("stddev").doubleValue().assert().isCloseTo(4.5e153, Offset.offset(1e139))

        // [1.5e308, -1.5e308, -1.5e308, -1.5e308]: x - mean = 2.25e308 overflows Double, yet stddev is finite (~1.299e308).
        val extremeRows = listOf(row("r1", 1.5e308), row("r2", -1.5e308), row("r3", -1.5e308), row("r4", -1.5e308))
        val extremeSpread = gateway(extremeRows).aggregate(
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.STDDEV,
                        AggregationExpression.Field(QueryField("amount")),
                        "stddev",
                    ),
                ),
            ),
            QueryCaller.IN_PROCESS,
        ).toList()
        val expectedExtremeStddev = 1.5e308 * sqrt(0.75)
        extremeSpread.single().path("stddev").doubleValue().assert()
            .isCloseTo(expectedExtremeStddev, Offset.offset(1e294))

        // True variance of the same extreme rows is 1.6875e616 > Double.MAX_VALUE and must fail as non-finite.
        val extremeVarianceOverflow = assertThrows<QueryExecutionException> {
            gateway(extremeRows).aggregate(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.VARIANCE,
                            AggregationExpression.Field(QueryField("amount")),
                            "variance",
                        ),
                    ),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()
        }
        extremeVarianceOverflow.message.assert().isEqualTo("Aggregation metric [variance] must be finite.")
    }

    @Test
    fun `genuine SUM and VARIANCE overflow past Double range still fail as non-finite (#9312)`() = runTest {
        val sumOverflow = assertThrows<QueryExecutionException> {
            gateway(listOf(row("r1", 1e308), row("r2", 1e308))).aggregate(
                AggregationQuery(
                    metrics = listOf(AggregationMetric.Numeric(AggregationFunction.SUM, product(), "sum")),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()
        }
        sumOverflow.message.assert().isEqualTo("Aggregation metric [sum] must be finite.")

        // True variance of [1e200, -1e200] is 1e400 > Double.MAX_VALUE.
        val varianceOverflow = assertThrows<QueryExecutionException> {
            gateway(listOf(row("r1", 1e200), row("r2", -1e200))).aggregate(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.VARIANCE,
                            AggregationExpression.Field(QueryField("amount")),
                            "variance",
                        ),
                    ),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()
        }
        varianceOverflow.message.assert().isEqualTo("Aggregation metric [variance] must be finite.")
    }

    @Test
    fun `expression Histogram maps overflowed buckets to null and canonicalizes negative zero to zero (#9312)`() =
        runTest {
            // Division overflow: 1e308 / 0.5 = +Infinity and -1e308 / 0.5 = -Infinity -> null bucket.
            val overflowed = gateway(listOf(row("r1", 1e308), row("r2", -1e308))).aggregate(
                AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.Histogram(
                            expression = product(),
                            alias = "band",
                            interval = 0.5,
                        ),
                    ),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()
            overflowed.single().path("band").isNull.assert().isTrue()
            overflowed.single().path("n").longValue().assert().isEqualTo(2L)

            // Multiplication overflow: floor(-1.1e308 / 1e308) * 1e308 = -2.0 * 1e308 = -Infinity -> null bucket.
            val mulOverflow = gateway(listOf(row("r1", -1.1e308))).aggregate(
                AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.Histogram(
                            expression = product(),
                            alias = "band",
                            interval = 1e308,
                        ),
                    ),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()
            mulOverflow.single().path("band").isNull.assert().isTrue()
            mulOverflow.single().path("n").longValue().assert().isEqualTo(1L)

            // Negative zero expression value: floor(-0.0 / 10.0) * 10.0 = -0.0 -> canonicalized to 0.0.
            val signedZeroBucket = gateway(
                listOf(row("r1", amount = 0.0, factor = -1.0), row("r2", amount = 0.0, factor = 1.0)),
            ).aggregate(
                AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.Histogram(
                            expression = product(),
                            alias = "band",
                            interval = 10.0,
                        ),
                    ),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()
            val band = signedZeroBucket.single().path("band").doubleValue()
            java.lang.Double.doubleToRawLongBits(band).assert().isEqualTo(java.lang.Double.doubleToRawLongBits(0.0))
            signedZeroBucket.single().path("n").longValue().assert().isEqualTo(2L)
        }

    @Test
    fun `field Histogram refuses stored non-finite DoubleNode and FloatNode values and preserves large decimals (#8001, #10747)`() =
        runTest {
            val nanArray = WowJson.mapper.createObjectNode().apply {
                put("id", "r-arr")
                put("tenant_id", "t1")
                putArray("amount").add(Double.NaN)
            }
            val floatInf = WowJson.mapper.createObjectNode().apply {
                put("id", "r-flt")
                put("tenant_id", "t1")
                put("amount", Float.POSITIVE_INFINITY)
            }
            val query = AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.Histogram(
                        field = QueryField("amount"),
                        alias = "band",
                        interval = 0.1,
                    ),
                ),
                metrics = listOf(AggregationMetric.Count("n")),
            )
            listOf(
                row("r-nan", Double.NaN),
                row("r-pinf", Double.POSITIVE_INFINITY),
                row("r-ninf", Double.NEGATIVE_INFINITY),
                nanArray,
                floatInf,
            ).forEach { badRow ->
                val error = assertThrows<QueryExecutionException> {
                    gateway(listOf(badRow, row("r-fin", 0.3))).aggregate(query, QueryCaller.IN_PROCESS).toList()
                }
                error.message.assert().isEqualTo("Aggregation group [band] must be finite.")
            }

            val hugeDecimal = WowJson.mapper.createObjectNode().apply {
                put("id", "r-big")
                put("tenant_id", "t1")
                put("amount", java.math.BigDecimal("1e400"))
            }
            val result = gateway(listOf(row("r-fin", 0.3), hugeDecimal))
                .aggregate(query, QueryCaller.IN_PROCESS)
                .toList()
            result.size.assert().isEqualTo(2)
            result[0].path("band").decimalValue().assert().isEqualByComparingTo(java.math.BigDecimal("0.3"))
            result[0].path("n").longValue().assert().isEqualTo(1L)
            result[1].path("band").decimalValue().assert().isEqualByComparingTo(java.math.BigDecimal("1e400"))
            result[1].path("n").longValue().assert().isEqualTo(1L)
        }

    @Test
    fun `field Histogram maps non-numeric and multi-element array values to the null group (#8001)`() =
        runTest {
            val textValue = WowJson.mapper.createObjectNode().apply {
                put("id", "r-txt")
                put("tenant_id", "t1")
                put("amount", "not-a-number")
            }
            val multiArray = WowJson.mapper.createObjectNode().apply {
                put("id", "r-multi")
                put("tenant_id", "t1")
                putArray("amount").add(1.0).add(2.0)
            }
            val textSingleton = WowJson.mapper.createObjectNode().apply {
                put("id", "r-txt-arr")
                put("tenant_id", "t1")
                putArray("amount").add("x")
            }
            val result = gateway(listOf(textValue, multiArray, textSingleton, row("r-ok", 0.2))).aggregate(
                AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.Histogram(
                            field = QueryField("amount"),
                            alias = "band",
                            interval = 0.1,
                        ),
                    ),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()

            result.size.assert().isEqualTo(2)
            result[0].path("band").isNull.assert().isTrue()
            result[0].path("n").longValue().assert().isEqualTo(3L)
            result[1].path("band").decimalValue().assert().isEqualByComparingTo(java.math.BigDecimal("0.2"))
            result[1].path("n").longValue().assert().isEqualTo(1L)
        }

    @Test
    fun `plain-field AVG keeps full integer precision past 34 digits and 34 fractional digits for repeating decimals`() =
        runTest {
            fun decimalRow(id: String, value: String, grp: String) = WowJson.mapper.createObjectNode().apply {
                put("id", id)
                put("tenant", "t1")
                put("grp", grp)
                put("amount", java.math.BigDecimal(value))
                put("factor", 1.0)
            }
            val rows = gateway(
                listOf(
                    decimalRow("w1", "1", "wide"),
                    decimalRow("w2", "9999999999999999999999999999999998", "wide"),
                    decimalRow("r1", "1", "third"),
                    decimalRow("r2", "0", "third"),
                    decimalRow("r3", "0", "third"),
                    decimalRow("e1", "20", "even"),
                    decimalRow("e2", "0", "even"),
                ),
            ).aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("grp"), alias = "grp")),
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.AVG,
                            AggregationExpression.Field(QueryField("amount")),
                            "avg",
                        ),
                    ),
                ),
                QueryCaller.IN_PROCESS,
            ).toList().associate { it.path("grp").stringValue() to it.path("avg").decimalValue() }

            rows.getValue("wide").assert()
                .isEqualByComparingTo(java.math.BigDecimal("4999999999999999999999999999999999.5"))
            rows.getValue("third").scale().assert().isEqualTo(34)
            rows.getValue("even").toString().assert().isEqualTo("10")
        }
}
