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

package me.ahoo.wow.clickhouse.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.BigInteger

/** A metric is its exact value or the query fails: no sum wraps, and none past the double range reads as no rows. */
class ClickHouseAggregationRangeTest {
    @Test
    fun `the sum and the mean of Int64 values past its range should be exact`(): Unit = runBlocking {
        val row = aggregate("range_int64", "Int64", listOf("9223372036854775807", "1")).getOrThrow()
        row.path("count").longValue().assert().isEqualTo(2L)
        row.path("total").decimalValue().assert().isEqualByComparingTo(BigDecimal("9223372036854775808"))
        row.path("mean").doubleValue().assert().isEqualTo(4.611686018427387904E18)
    }

    @Test
    fun `the sum and the mean of UInt64 values past its range should be exact`(): Unit = runBlocking {
        val row = aggregate("range_uint64", "UInt64", listOf("18446744073709551615", "1")).getOrThrow()
        row.path("total").decimalValue().assert().isEqualByComparingTo(BigDecimal("18446744073709551616"))
        row.path("mean").doubleValue().assert().isEqualTo(9.223372036854775808E18)
    }

    @Test
    fun `the native sum and mean of Int32 and UInt32 values past their range should be exact`(): Unit = runBlocking {
        val signed = aggregate("range_int32", "Int32", listOf("2147483647", "2147483647")).getOrThrow()
        signed.path("total").longValue().assert().isEqualTo(4_294_967_294L)
        signed.path("mean").doubleValue().assert().isEqualTo(2_147_483_647.0)
        val unsigned = aggregate("range_uint32", "UInt32", listOf("4294967295", "4294967295")).getOrThrow()
        unsigned.path("total").longValue().assert().isEqualTo(8_589_934_590L)
        unsigned.path("count").longValue().assert().isEqualTo(2L)
    }

    @Test
    fun `the sum of UInt128 values past its range should be exact`(): Unit = runBlocking {
        val max = "340282366920938463463374607431768211455"
        val row = aggregate("range_uint128", "UInt128", listOf(max, "1")).getOrThrow()
        row.path("total").decimalValue().assert().isEqualByComparingTo(BigDecimal(max) + BigDecimal.ONE)
    }

    @Test
    fun `the sum of Int256 values should be refused while AVG widens to Float64`(): Unit = runBlocking {
        val failure = aggregate("range_int256", "Int256", listOf("-3", "1")).exceptionOrNull()
        (failure as QuerySchemaValidationException).violation.assert()
            .isInstanceOf(QueryViolation.StorageUnsupported::class.java)
        val avg = aggregate(
            "range_int256_avg",
            "Int256",
            listOf("-3", "1"),
            listOf(
                AggregationMetric.Numeric(AggregationFunction.AVG, AggregationExpression.Field(AMOUNT), "mean"),
                AggregationMetric.Count("count"),
            ),
        ).getOrThrow()
        avg.path("mean").doubleValue().assert().isEqualTo(-1.0)
    }

    @Test
    fun `the sum and the mean of Decimal values past 128 bits should be exact`(): Unit = runBlocking {
        // The greatest of the type, which two of leave the 128 bits ClickHouse sums a Decimal of 38 digits in.
        val most = "${"9".repeat(36)}.99"
        val metrics = listOf(
            AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(AMOUNT), "total"),
            AggregationMetric.Numeric(AggregationFunction.AVG, AggregationExpression.Field(AMOUNT), "mean"),
            AggregationMetric.Numeric(AggregationFunction.MAX, AggregationExpression.Field(AMOUNT), "most"),
            AggregationMetric.Derived("copy", DerivedExpression.MetricRef("total")),
        )
        mapOf(
            "range_decimal38" to Pair("Decimal(38, 2)", listOf(most, most)),
            "range_decimal38_nullable" to Pair("Nullable(Decimal(38, 2))", listOf(most, "NULL", most)),
        ).forEach { (table, column) ->
            val (native, values) = column
            val row = aggregate(table, native, values, metrics).getOrThrow()
            row.path("total").decimalValue().assert().describedAs(native)
                .isEqualByComparingTo(BigDecimal(most) * BigDecimal(2))
            row.path("mean").doubleValue().assert().describedAs(native).isEqualTo(1.0E36)
            row.path("most").decimalValue().assert().describedAs(native).isEqualByComparingTo(BigDecimal(most))
            row.path("copy").doubleValue().assert().describedAs(native).isEqualTo(2.0E36)
        }
        val absent = mapOf(
            "range_decimal38_empty" to emptyList<String>(),
            "range_decimal38_absent" to listOf("NULL", "NULL"),
        )
        absent.forEach { (table, values) ->
            val row = aggregate(table, "Nullable(Decimal(38, 2))", values, metrics).getOrThrow()
            listOf("total", "mean", "most", "copy").forEach { alias ->
                row.path(alias).isNull.assert().describedAs("$table $alias").isTrue()
            }
        }
    }

    @Test
    fun `a Float64 sum past the double range should fail the query`(): Unit = runBlocking {
        aggregate("range_float64", "Float64", listOf("1e308", "1e308")).exceptionOrNull().assert()
            .isInstanceOf(QueryExecutionException::class.java)
    }

    @Test
    fun `a sum of an expression past the double range should fail the query`(): Unit = runBlocking {
        val doubled = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(AMOUNT),
            AggregationExpression.Constant(1.0),
        )
        val metric = AggregationMetric.Numeric(AggregationFunction.SUM, doubled, "total")
        aggregate("range_expression", "Float64", listOf("1e308", "1e308"), listOf(metric)).exceptionOrNull().assert()
            .isInstanceOf(QueryExecutionException::class.java)
    }

    @Test
    fun `a finite Float64 sum should keep its value and no rows should sum to null`(): Unit = runBlocking {
        val row = aggregate("range_finite", "Float64", listOf("1.25", "2.5")).getOrThrow()
        row.path("total").decimalValue().assert().isEqualByComparingTo(BigDecimal("3.75"))
        val empty = aggregate("range_empty", "Float64", emptyList()).getOrThrow()
        empty.path("total").isNull.assert().isTrue()
        empty.path("count").longValue().assert().isEqualTo(0L)
    }

    @Test
    fun `a Float32 metric widens to Float64 so native and residual HAVING agree`(): Unit = runBlocking {
        val target = table("range_float32_having", "Float32", listOf("0.1"))
        val tenant = listOf(AggregationGroup.Terms(QueryField("tenant_id"), "tenant"))
        val peak = AggregationMetric.Numeric(AggregationFunction.MAX, AggregationExpression.Field(AMOUNT), "peak")
        val count = AggregationMetric.Count("n")
        val residualWindow = AggregationMetric.Derived("all", DerivedExpression.Total("n"))
        val widened = 0.1f.toDouble()
        listOf(
            "native-0.1" to Pair(listOf(peak), HavingExpression.Condition.of("peak", ComparisonOperator.EQ, 0.1)) to 0,
            "native-widened" to Pair(listOf(peak), HavingExpression.Condition.of("peak", ComparisonOperator.EQ, widened)) to 1,
            // Adding a Total window forces HAVING onto the residual path over JSONEachRow-decoded rows.
            "residual-0.1" to Pair(
                listOf(peak, count, residualWindow),
                HavingExpression.Condition.of("peak", ComparisonOperator.EQ, 0.1),
            ) to 0,
            "residual-widened" to Pair(
                listOf(peak, count, residualWindow),
                HavingExpression.Condition.of("peak", ComparisonOperator.EQ, widened),
            ) to 1,
        ).forEach { (case, expectedSize) ->
            val (label, spec) = case
            val (metrics, having) = spec
            val query = AggregationQuery(groupBy = tenant, metrics = metrics, having = having)
            val rows = target.backend.aggregate(QueryAdmission.Trusted.aggregate(query, target.schema())).toList()
            rows.size.assert().describedAs(label).isEqualTo(expectedSize)
        }
    }

    @Test
    fun `a UInt256 column compares exact values at or above 2^255 in HAVING`(): Unit = runBlocking {
        // 10^77 lies strictly between 2^255 (~5.79e76, past Int256) and 2^256 (~1.16e77), with exact shortest decimal text.
        val tenPow77 = BigInteger.TEN.pow(77)
        val target = table(
            "range_uint256_having",
            "UInt256",
            listOf(tenPow77.toString(), tenPow77.add(BigInteger.ONE).toString()),
        )
        val tenant = listOf(AggregationGroup.Terms(QueryField("tenant_id"), "tenant"))
        val minMetric = AggregationMetric.Numeric(AggregationFunction.MIN, AggregationExpression.Field(AMOUNT), "least")
        val maxMetric = AggregationMetric.Numeric(AggregationFunction.MAX, AggregationExpression.Field(AMOUNT), "most")
        val count = AggregationMetric.Count("n")
        val residualWindow = AggregationMetric.Derived("all", DerivedExpression.Total("n"))
        val boundary = 1.0E77
        val overflow = 1.0E78
        listOf(
            "max > 10^77" to HavingExpression.Condition.of("most", ComparisonOperator.GT, boundary) to 1,
            "max == 10^77" to HavingExpression.Condition.of("most", ComparisonOperator.EQ, boundary) to 0,
            "min == 10^77" to HavingExpression.Condition.of("least", ComparisonOperator.EQ, boundary) to 1,
            "min > 10^77" to HavingExpression.Condition.of("least", ComparisonOperator.GT, boundary) to 0,
            "max > -0.5" to HavingExpression.Condition.of("most", ComparisonOperator.GT, -0.5) to 1,
            "max <= -0.5" to HavingExpression.Condition.of("most", ComparisonOperator.LTE, -0.5) to 0,
            "max < 10^78" to HavingExpression.Condition.of("most", ComparisonOperator.LT, overflow) to 1,
            "max >= 10^78" to HavingExpression.Condition.of("most", ComparisonOperator.GTE, overflow) to 0,
        ).forEach { (case, expectedSize) ->
            val (label, having) = case
            val nativeQuery = AggregationQuery(
                groupBy = tenant,
                metrics = listOf(minMetric, maxMetric),
                having = having,
            )
            val residualQuery = AggregationQuery(
                groupBy = tenant,
                metrics = listOf(minMetric, maxMetric, count, residualWindow),
                having = having,
            )
            target.backend.aggregate(QueryAdmission.Trusted.aggregate(nativeQuery, target.schema())).toList()
                .size.assert().describedAs("native $label").isEqualTo(expectedSize)
            target.backend.aggregate(QueryAdmission.Trusted.aggregate(residualQuery, target.schema())).toList()
                .size.assert().describedAs("residual $label").isEqualTo(expectedSize)
        }
        val single = table("range_uint256_sum", "UInt256", listOf(tenPow77.add(BigInteger.ONE).toString()))
        val sumMetric = AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(AMOUNT), "total")
        val sumQuery = AggregationQuery(
            groupBy = tenant,
            metrics = listOf(sumMetric),
            having = HavingExpression.Condition.of("total", ComparisonOperator.GT, boundary),
        )
        assertThrows<QuerySchemaValidationException> {
            single.backend.aggregate(QueryAdmission.Trusted.aggregate(sumQuery, single.schema())).toList()
        }.violation.assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
    }

    @Test
    fun `a histogram whose buckets overflow in both directions merges them into a single null group (#9423)`():
        Unit = runBlocking {
        val values = listOf(1.0E308, -1.0E308, 1.0)
        val target = table("range_hist_overflow", "Float64", values.map(Double::toString))
        val memoryStorage = InMemoryDatasetStorage()
        memoryStorage.put(
            "${ClickHouseContainers.DATABASE}.range_hist_overflow",
            values.mapIndexed { index, value ->
                WowJson.mapper.createObjectNode().put("id", "$index").put("tenant_id", "t1").put("amount", value)
            },
        )
        val reference = DatasetTarget(target.dataset, memoryStorage)

        fun List<JsonNode>.described(): List<String> =
            map { row ->
                val bucket = row.path("bucket")
                val key = if (bucket.isNumber) "number ${bucket.asString()}" else bucket.toString()
                "bucket=$key count=${row.path("count").asString()}"
            }.sorted()

        // Expression histogram over Float64 values overflowing to both +inf and -inf.
        val expressionQuery = AggregationQuery(
            groupBy = listOf(
                AggregationGroup.Histogram(
                    alias = "bucket",
                    interval = 1.0E-9,
                    expression = AggregationExpression.Field(AMOUNT),
                ),
            ),
            metrics = listOf(AggregationMetric.Count("count")),
        )
        val admittedExpr = QueryAdmission.Trusted.aggregate(expressionQuery, target.schema())
        val clickHouseExpr = target.backend.aggregate(admittedExpr).toList().described()
        val referenceExpr = reference.backend.aggregate(admittedExpr).toList().described()
        clickHouseExpr.assert().isEqualTo(referenceExpr)
        clickHouseExpr.assert().contains("bucket=null count=2")

        // Field histogram over a Float64 column overflowing in both directions joins one null group too.
        val fieldQuery = AggregationQuery(
            groupBy = listOf(AggregationGroup.Histogram(field = AMOUNT, alias = "bucket", interval = 1.0E-9)),
            metrics = listOf(AggregationMetric.Count("count")),
        )
        val admittedField = QueryAdmission.Trusted.aggregate(fieldQuery, target.schema())
        val clickHouseField = target.backend.aggregate(admittedField).toList().described()
        clickHouseField.assert().contains("bucket=null count=2")
        clickHouseField.size.assert().isEqualTo(2)
    }

    @Test
    fun `negative zero float columns merge in terms and histogram without losing non-finite guards (#11281)`():
        Unit = runBlocking {
        val negZeroBits = "reinterpretAsFloat64(toUInt64(${(-0.0).toRawBits().toULong()}))"
        val target = table("range_neg_zero_f64", "Float64", listOf(negZeroBits, "0.0", "1.5"))
        val termsQuery = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(alias = "k", expression = AggregationExpression.Field(AMOUNT))),
            metrics = listOf(AggregationMetric.Count("n")),
            sort = listOf(Sort(QueryField("k"), Sort.Direction.ASC)),
        )
        val termsRows = target.backend.aggregate(QueryAdmission.Trusted.aggregate(termsQuery, target.schema())).toList()
        termsRows.assert().hasSize(2)
        termsRows.first().path("k").decimalValue().assert().isEqualByComparingTo(BigDecimal.ZERO)
        termsRows.first().path("n").longValue().assert().isEqualTo(2L)

        val histQuery = AggregationQuery(
            groupBy = listOf(AggregationGroup.Histogram(field = AMOUNT, alias = "b", interval = 1.0)),
            metrics = listOf(AggregationMetric.Count("n")),
            sort = listOf(Sort(QueryField("b"), Sort.Direction.ASC)),
        )
        val histRows = target.backend.aggregate(QueryAdmission.Trusted.aggregate(histQuery, target.schema())).toList()
        histRows.assert().hasSize(2)
        histRows.first().path("b").decimalValue().assert().isEqualByComparingTo(BigDecimal.ZERO)
        histRows.first().path("n").longValue().assert().isEqualTo(2L)

        // NaN, +Inf and -Inf remain refused even with -0.0 normalization applied.
        listOf("nan", "inf", "-inf").forEach { special ->
            val bad = table("range_special_${special.replace("-", "neg")}", "Float64", listOf(special, "1.0"))
            val distinctQuery = AggregationQuery(
                metrics = listOf(AggregationMetric.DistinctCount(AggregationExpression.Field(AMOUNT), "d")),
            )
            runCatching {
                bad.backend.aggregate(QueryAdmission.Trusted.aggregate(distinctQuery, bad.schema())).toList()
            }.exceptionOrNull().assert().describedAs("distinct $special")
                .isInstanceOf(QueryExecutionException::class.java)
                .hasMessage("Aggregation metric [d] must be finite.")
        }
    }

    /** SUM, AVG and COUNT of an `amount` column of the [native] type holding [values]. */
    private suspend fun aggregate(
        table: String,
        native: String,
        values: List<String>,
        metrics: List<AggregationMetric> = listOf(
            AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(AMOUNT), "total"),
            AggregationMetric.Numeric(AggregationFunction.AVG, AggregationExpression.Field(AMOUNT), "mean"),
            AggregationMetric.Count("count"),
        ),
    ): Result<ObjectNode> {
        val target = table(table, native, values)
        val query = AggregationQuery(metrics = metrics)
        return runCatching {
            target.backend.aggregate(QueryAdmission.Trusted.aggregate(query, target.schema())).toList().single()
        }
    }

    private suspend fun table(table: String, native: String, values: List<String>): DatasetTarget {
        val database = ClickHouseContainers.DATABASE
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.$table")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.$table (id String, tenant_id String, amount $native) " +
                "ENGINE = MergeTree ORDER BY id",
        )
        if (values.isNotEmpty()) {
            val rows = values.mapIndexed { index, value -> "('$index', 't1', $value)" }.joinToString(", ")
            ClickHouseContainers.execute("INSERT INTO $database.$table VALUES $rows")
        }
        val decimal = native.startsWith("Float") || native.contains("Decimal")
        val type = if (decimal) QueryValueType.DECIMAL else QueryValueType.INTEGER
        val dataset = QueryDataset.of(DatasetName.of("range", table)) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$database.$table"))
            listOf("id", "tenant_id").forEach {
                field(it) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
            field("amount") {
                types(type)
                nullable(native.startsWith("Nullable("))
            }
        }
        return DatasetTarget(dataset, ClickHouseDatasetBindings(ClickHouseContainers.client))
    }

    private companion object {
        val AMOUNT = QueryField("amount")
    }
}
