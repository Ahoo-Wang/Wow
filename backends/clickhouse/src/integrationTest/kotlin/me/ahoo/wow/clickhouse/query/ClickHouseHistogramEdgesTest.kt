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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.QueryField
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
import java.math.BigDecimal

/**
 * ClickHouse field histogram edge cases (#8001):
 * - Float64 column double-precision bucketing difference vs the exact-decimal reference (0.3 at interval 0.1);
 * - Decimal32 and Decimal256 widths of `columnHistogram` matching the reference exactly;
 * - 256-bit integer column refusal before hitting the server.
 */
class ClickHouseHistogramEdgesTest {
    private val amount = QueryField("amount")

    @Test
    fun `Float64 histogram buckets in doubles (known difference at 0_3 interval 0_1) and refuses stored non-finite values (#8001, #10747)`():
        Unit = runBlocking {
        val finiteTarget = table(
            table = "hist_float64_edges",
            native = "Nullable(Float64)",
            type = QueryValueType.DECIMAL,
            nullable = true,
            values = listOf("0.3", "NULL"),
        )
        val finiteReference = memoryTarget(
            finiteTarget,
            "hist_float64_edges",
            listOf(
                row("0", BigDecimal("0.3")),
                row("1", null),
            ),
        )
        val query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Histogram(field = amount, alias = "bucket", interval = 0.1)),
            metrics = listOf(AggregationMetric.Count("count")),
        )
        val admitted = QueryAdmission.Trusted.aggregate(query, finiteTarget.schema())
        val chRows = finiteTarget.backend.aggregate(admitted).toList()
        val refRows = finiteReference.backend.aggregate(admitted).toList()

        // NULL forms its own null group on both backends.
        chRows.size.assert().isEqualTo(2)
        chRows[0].path("bucket").isNull.assert().isTrue()
        chRows[0].path("count").longValue().assert().isEqualTo(1L)
        refRows[0].path("bucket").isNull.assert().isTrue()
        refRows[0].path("count").longValue().assert().isEqualTo(1L)

        // Documented ClickHouse float-column difference: floor(0.3 / 0.1) * 0.1 = 0.2 in IEEE-754 doubles,
        // whereas the exact-decimal reference computes 0.3.
        chRows[1].path("bucket").doubleValue().assert().isEqualTo(0.2)
        refRows[1].path("bucket").decimalValue().assert().isEqualByComparingTo(BigDecimal("0.3"))

        // Stored NaN, +inf and -inf are consistently refused on both ClickHouse and the reference (#10747).
        listOf(
            "nan" to Double.NaN,
            "inf" to Double.POSITIVE_INFINITY,
            "-inf" to Double.NEGATIVE_INFINITY,
        ).forEachIndexed { index, (literal, value) ->
            val badTarget = table(
                table = "hist_float64_bad_$index",
                native = "Nullable(Float64)",
                type = QueryValueType.DECIMAL,
                nullable = true,
                values = listOf("0.3", literal, "NULL"),
            )
            val badReference = memoryTarget(
                badTarget,
                "hist_float64_bad_$index",
                listOf(row("0", BigDecimal("0.3")), row("1", value), row("2", null)),
            )
            val badAdmitted = QueryAdmission.Trusted.aggregate(query, badTarget.schema())
            assertThrows<QueryExecutionException> {
                badTarget.backend.aggregate(badAdmitted).toList()
            }.message.assert().isEqualTo("Aggregation group [bucket] must be finite.")
            assertThrows<QueryExecutionException> {
                badReference.backend.aggregate(badAdmitted).toList()
            }.message.assert().isEqualTo("Aggregation group [bucket] must be finite.")
        }
    }

    @Test
    fun `Decimal32 width columnHistogram matches the reference on Decimal(6,2) and Int16 including negatives and nulls (#8001)`():
        Unit = runBlocking {
        val decimalTarget = table(
            table = "hist_decimal32_dec",
            native = "Nullable(Decimal(6, 2))",
            type = QueryValueType.DECIMAL,
            nullable = true,
            values = listOf("10.50", "-0.10", "0.30", "NULL"),
        )
        val decimalRef = memoryTarget(
            decimalTarget,
            "hist_decimal32_dec",
            listOf(
                row("0", BigDecimal("10.50")),
                row("1", BigDecimal("-0.10")),
                row("2", BigDecimal("0.30")),
                row("3", null),
            ),
        )
        val decimalQuery = AggregationQuery(
            groupBy = listOf(AggregationGroup.Histogram(field = amount, alias = "bucket", interval = 0.07)),
            metrics = listOf(AggregationMetric.Count("count")),
        )
        val admittedDec = QueryAdmission.Trusted.aggregate(decimalQuery, decimalTarget.schema())
        decimalTarget.backend.aggregate(admittedDec).toList().described().assert()
            .isEqualTo(decimalRef.backend.aggregate(admittedDec).toList().described())

        val int16Target = table(
            table = "hist_decimal32_int16",
            native = "Nullable(Int16)",
            type = QueryValueType.INTEGER,
            nullable = true,
            values = listOf("-3", "0", "7", "NULL"),
        )
        val int16Ref = memoryTarget(
            int16Target,
            "hist_decimal32_int16",
            listOf(row("0", -3), row("1", 0), row("2", 7), row("3", null)),
        )
        val int16Query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Histogram(field = amount, alias = "bucket", interval = 0.25)),
            metrics = listOf(AggregationMetric.Count("count")),
        )
        val admittedInt16 = QueryAdmission.Trusted.aggregate(int16Query, int16Target.schema())
        int16Target.backend.aggregate(admittedInt16).toList().described().assert()
            .isEqualTo(int16Ref.backend.aggregate(admittedInt16).toList().described())
    }

    @Test
    fun `Decimal256 width columnHistogram matches the reference on Int128 including values past Int64 (#8001)`():
        Unit = runBlocking {
        val huge = "100000000000000000000"
        val negHuge = "-100000000000000000001"
        val target = table(
            table = "hist_decimal256_int128",
            native = "Nullable(Int128)",
            type = QueryValueType.INTEGER,
            nullable = true,
            values = listOf(huge, negHuge, "3", "NULL"),
        )
        val reference = memoryTarget(
            target,
            "hist_decimal256_int128",
            listOf(
                row("0", BigDecimal(huge)),
                row("1", BigDecimal(negHuge)),
                row("2", BigDecimal("3")),
                row("3", null),
            ),
        )
        val query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Histogram(field = amount, alias = "bucket", interval = 0.25)),
            metrics = listOf(AggregationMetric.Count("count")),
        )
        val admitted = QueryAdmission.Trusted.aggregate(query, target.schema())
        target.backend.aggregate(admitted).toList().described().assert()
            .isEqualTo(reference.backend.aggregate(admitted).toList().described())
    }

    @Test
    fun `256-bit integer column histogram is refused with StorageUnsupported (#8001)`(): Unit = runBlocking {
        listOf("Int256" to "hist_int256_refused", "UInt256" to "hist_uint256_refused").forEach { (native, name) ->
            val target = table(name, native, QueryValueType.INTEGER, nullable = false, values = listOf("1"))
            val query = AggregationQuery(
                groupBy = listOf(AggregationGroup.Histogram(field = amount, alias = "bucket", interval = 10.0)),
                metrics = listOf(AggregationMetric.Count("count")),
            )
            val admitted = QueryAdmission.Trusted.aggregate(query, target.schema())
            assertThrows<QuerySchemaValidationException> {
                target.backend.aggregate(admitted).toList()
            }.violation.assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
        }
    }

    private fun memoryTarget(
        target: DatasetTarget,
        tableName: String,
        rows: List<tools.jackson.databind.node.ObjectNode>,
    ): DatasetTarget = DatasetTarget(
        target.dataset,
        InMemoryDatasetStorage().also { it.put("${ClickHouseContainers.DATABASE}.$tableName", rows) },
    )

    private fun row(id: String, value: Any?) = WowJson.mapper.createObjectNode().apply {
        put("id", id)
        put("tenant_id", "t1")
        when (value) {
            null -> putNull("amount")
            is BigDecimal -> put("amount", value)
            is Double -> put("amount", value)
            is Int -> put("amount", value)
            else -> error("Unsupported value: $value")
        }
    }

    private fun List<JsonNode>.described(): List<String> = map { row ->
        val bucket = row.path("bucket")
        val key = if (bucket.isNumber) bucket.decimalValue().stripTrailingZeros().toPlainString() else "null"
        "bucket=$key count=${row.path("count").longValue()}"
    }

    private suspend fun table(
        table: String,
        native: String,
        type: QueryValueType,
        nullable: Boolean,
        values: List<String>,
    ): DatasetTarget {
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
        val dataset = QueryDataset.of(AggregateType("hist", table)) {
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
                nullable(nullable)
            }
        }
        return DatasetTarget(dataset, ClickHouseDatasetBindings(ClickHouseContainers.client))
    }
}
