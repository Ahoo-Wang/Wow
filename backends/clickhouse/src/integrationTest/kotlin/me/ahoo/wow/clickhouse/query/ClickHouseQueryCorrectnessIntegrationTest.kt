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
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigInteger
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Container-backed integration tests proving all ClickHouse query correctness fixes against a live ClickHouse server.
 */
class ClickHouseQueryCorrectnessIntegrationTest {
    private val db = ClickHouseContainers.DATABASE

    private data class BoundDataset(
        val dataset: QueryDataset,
        val schema: QueryModelSchema,
        val backend: QueryBackend,
    )

    private suspend fun bind(dataset: QueryDataset): BoundDataset {
        val bindings = ClickHouseDatasetBindings(ClickHouseContainers.client)
        val datasets = QueryDatasets(listOf(dataset))
        val schema = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        ).schema(QueryModelRef.Dataset(dataset.name))
        val backend = checkNotNull(bindings.binding(dataset)).backend
        return BoundDataset(dataset, schema, backend)
    }

    @Test
    fun `TERMS top-N on UUID and Enum follows UTF-8 string order instead of native order`(): Unit = runBlocking {
        val table = "ch_terms_uuid_enum"
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $db.$table")
        ClickHouseContainers.execute(
            """
            CREATE TABLE $db.$table (
                id String,
                tenant_id String,
                uid UUID,
                status8 Enum8('zeta' = 1, 'beta' = 2, 'alpha' = 3),
                status16 Enum16('omega' = 1, 'delta' = 2, 'alpha' = 3)
            ) ENGINE = MergeTree ORDER BY id
            """.trimIndent(),
        )
        // Native ClickHouse UUID order sorts by low 64 bits first, which puts b000... before a000... below.
        val u1 = "a0000000-0000-0000-0000-ffffffffffff"
        val u2 = "b0000000-0000-0000-0000-000000000001"
        val u3 = "c0000000-0000-0000-0000-000000000000"
        ClickHouseContainers.execute(
            """
            INSERT INTO $db.$table VALUES
            ('r1', 't1', '$u1', 'zeta', 'omega'),
            ('r2', 't1', '$u2', 'beta', 'delta'),
            ('r3', 't1', '$u3', 'alpha', 'alpha')
            """.trimIndent(),
        )
        val dataset = QueryDataset.of(DatasetName.of("tck", table)) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$db.$table"))
            listOf("id", "tenant_id", "uid", "status8", "status16").forEach {
                field(it) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
        }
        val bound = bind(dataset)

        suspend fun top2(field: String): List<String> {
            val query = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField(field), "k")),
                metrics = listOf(AggregationMetric.Count("n")),
                sort = listOf(Sort(QueryField("k"), Sort.Direction.ASC)),
                limit = 2,
            )
            return bound.backend.aggregate(QueryAdmission.Trusted.aggregate(query, bound.schema), GroupWindow.First(2))
                .toList().map { it.path("k").asString() }
        }

        top2("uid").assert().containsExactly(u1, u2)
        top2("status8").assert().containsExactly("alpha", "beta")
        top2("status16").assert().containsExactly("alpha", "delta")
    }

    @Test
    fun `nullable UUID, Enum8, Enum16, and String missingKey handle nulls, real values, and collisions`(): Unit =
        runBlocking {
            val table = "ch_nullable_missing_key"
            ClickHouseContainers.execute("DROP TABLE IF EXISTS $db.$table")
            ClickHouseContainers.execute(
                """
                CREATE TABLE $db.$table (
                    id String,
                    tenant_id String,
                    uid Nullable(UUID),
                    e8 Nullable(Enum8('z' = 1, 'a' = 2)),
                    e16 Nullable(Enum16('z' = 1, 'a' = 2)),
                    s Nullable(String)
                ) ENGINE = MergeTree ORDER BY id
                """.trimIndent(),
            )
            val realUid = "00000000-0000-0000-0000-000000000001"
            ClickHouseContainers.execute(
                """
                INSERT INTO $db.$table VALUES
                ('r1', 't1', '$realUid', 'z', 'z', 'real'),
                ('r2', 't1', NULL, NULL, NULL, NULL),
                ('r3', 't1', NULL, 'a', 'a', 'fallback')
                """.trimIndent(),
            )
            val dataset = QueryDataset.of(DatasetName.of("tck", table)) {
                tenant("tenant_id")
                identity("id")
                storage(WowJson.mapper.createObjectNode().put("table", "$db.$table"))
                listOf("id", "tenant_id").forEach {
                    field(it) {
                        types(QueryValueType.STRING)
                        nullable(false)
                    }
                }
                listOf("uid", "e8", "e16", "s").forEach { field(it) { types(QueryValueType.STRING) } }
            }
            val bound = bind(dataset)

            suspend fun grouped(field: String, missingKey: String): Map<String, Long> {
                val query = AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField(field), "k", missingKey = missingKey)),
                    metrics = listOf(AggregationMetric.Count("n")),
                    sort = listOf(Sort(QueryField("k"), Sort.Direction.ASC)),
                )
                return bound.backend.aggregate(QueryAdmission.Trusted.aggregate(query, bound.schema), GroupWindow.All)
                    .toList().associate { it.path("k").asString() to it.path("n").asLong() }
            }

            // Distinct sentinel values (not a valid UUID or Enum label).
            grouped("uid", "UNKNOWN").assert().isEqualTo(mapOf(realUid to 1L, "UNKNOWN" to 2L))
            grouped("e8", "UNKNOWN").assert().isEqualTo(mapOf("UNKNOWN" to 1L, "a" to 1L, "z" to 1L))
            grouped("e16", "UNKNOWN").assert().isEqualTo(mapOf("UNKNOWN" to 1L, "a" to 1L, "z" to 1L))
            grouped("s", "UNKNOWN").assert().isEqualTo(mapOf("UNKNOWN" to 1L, "fallback" to 1L, "real" to 1L))

            // Missing-key collision with an existing real value merges both into one group.
            grouped("uid", realUid).assert().isEqualTo(mapOf(realUid to 3L))
            grouped("e8", "a").assert().isEqualTo(mapOf("a" to 2L, "z" to 1L))
            grouped("e16", "z").assert().isEqualTo(mapOf("a" to 1L, "z" to 2L))
            grouped("s", "fallback").assert().isEqualTo(mapOf("fallback" to 2L, "real" to 1L))
        }

    private fun datasetOf(
        table: String,
        nonNullStrings: List<String> = listOf("id", "tenant_id"),
        nullableStrings: List<String> = emptyList(),
        nonNullInts: List<String> = emptyList(),
        epochUnits: List<Pair<String, TimeUnit>> = emptyList(),
    ): QueryDataset = QueryDataset.of(DatasetName.of("tck", table)) {
        tenant("tenant_id")
        identity("id")
        storage(WowJson.mapper.createObjectNode().put("table", "$db.$table"))
        nonNullStrings.forEach {
            field(it) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        nullableStrings.forEach { field(it) { types(QueryValueType.STRING) } }
        nonNullInts.forEach {
            field(it) {
                types(QueryValueType.INTEGER)
                nullable(false)
            }
        }
        epochUnits.forEach { (col, unit) ->
            field(col) {
                types(QueryValueType.INTEGER)
                temporalEpoch(unit)
            }
        }
    }

    @Test
    fun `Int256 and UInt256 SUM stay exact when in range and refuse wrap while AVG avoids mod 2^256 wrap`(): Unit =
        runBlocking {
            val table = "ch_int256_overflow"
            ClickHouseContainers.execute("DROP TABLE IF EXISTS $db.$table")
            ClickHouseContainers.execute(
                "CREATE TABLE $db.$table (id String, tenant_id String, i256 Int256, u256 UInt256) " +
                    "ENGINE = MergeTree ORDER BY id",
            )
            val maxI256 = BigInteger.TWO.pow(255).subtract(BigInteger.ONE)
            val minI256 = BigInteger.TWO.pow(255).negate()
            val maxU256 = BigInteger.TWO.pow(256).subtract(BigInteger.ONE)
            ClickHouseContainers.execute(
                "INSERT INTO $db.$table VALUES " +
                    "('r1', 't_ovf', $maxI256, $maxU256), ('r2', 't_ovf', $maxI256, $maxU256), " +
                    "('r3', 't_neg_ovf', $minI256, 0), ('r4', 't_neg_ovf', -1, 0), " +
                    "('r5', 't_cancel', $maxI256, $maxU256), ('r6', 't_cancel', $maxI256, 0), " +
                    "('r7', 't_cancel', ${maxI256.negate()}, 0)",
            )
            val bound = bind(datasetOf(table, nonNullInts = listOf("i256", "u256")))
            assertInt256Metrics(bound, "i256", maxI256)
            assertInt256Metrics(bound, "u256", maxU256)
            assertThrows<QueryExecutionException> {
                sumInt256(bound, "t_neg_ovf", "i256")
            }.message.assert().contains("overflowed 256-bit integer SUM")
        }

    private suspend fun sumInt256(bound: BoundDataset, tenant: String, col: String): BigInteger {
        val sumQuery = AggregationQuery(
            filter = EqualFilter(QueryField("tenant_id"), tenant),
            metrics = listOf(
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Field(QueryField(col)),
                    "total",
                ),
            ),
        )
        return bound.backend.aggregate(QueryAdmission.Trusted.aggregate(sumQuery, bound.schema), GroupWindow.All)
            .toList().single().path("total").bigIntegerValue()
    }

    private suspend fun assertInt256Metrics(bound: BoundDataset, col: String, expectedMax: BigInteger) {
        assertThrows<QueryExecutionException> {
            sumInt256(bound, "t_ovf", col)
        }.message.assert().describedAs(col).contains("overflowed 256-bit integer SUM")

        // Exact sum at the 256-bit boundary (including cancelling intermediate wrap on Int256) stays exact.
        sumInt256(bound, "t_cancel", col).assert().describedAs("$col cancel").isEqualTo(expectedMax)

        val avgQuery = AggregationQuery(
            filter = EqualFilter(QueryField("tenant_id"), "t_ovf"),
            metrics = listOf(
                AggregationMetric.Numeric(
                    AggregationFunction.AVG,
                    AggregationExpression.Field(QueryField(col)),
                    "mean",
                ),
                AggregationMetric.Numeric(AggregationFunction.MAX, AggregationExpression.Field(QueryField(col)), "hi"),
            ),
        )
        val row = bound.backend.aggregate(QueryAdmission.Trusted.aggregate(avgQuery, bound.schema), GroupWindow.All)
            .toList().single()
        val expectedAvg = expectedMax.toDouble()
        (abs(row.path("mean").asDouble() - expectedAvg) / expectedAvg).assert().isLessThan(1e-12)
        row.path("hi").bigIntegerValue().assert().isEqualTo(expectedMax)
    }

    @Test
    fun `ungrouped Derived Constant returns exactly one summary row for 0, 1, 2, and over-limit inputs`(): Unit =
        runBlocking {
            val table = "ch_ungrouped_derived_const"
            ClickHouseContainers.execute("DROP TABLE IF EXISTS $db.$table")
            ClickHouseContainers.execute(
                "CREATE TABLE $db.$table (id String, tenant_id String, tag String) ENGINE = MergeTree ORDER BY id",
            )
            val rows = (1..12).joinToString(", ") { i ->
                val tag = if (i == 1) "one" else if (i <= 3) "two" else "many"
                "('r$i', 't1', '$tag')"
            }
            ClickHouseContainers.execute("INSERT INTO $db.$table VALUES $rows")
            val bound = bind(datasetOf(table, nonNullStrings = listOf("id", "tenant_id", "tag")))

            val cases = listOf(
                MatchNoneFilter to GroupWindow.First(3),
                EqualFilter(QueryField("tag"), "one") to GroupWindow.First(3),
                EqualFilter(QueryField("tag"), "two") to GroupWindow.First(3),
                MatchAllFilter to GroupWindow.First(3),
                MatchAllFilter to GroupWindow.All,
            )
            cases.forEach { (filter, window) ->
                val query = AggregationQuery(
                    filter = filter,
                    metrics = listOf(AggregationMetric.Derived("seven", DerivedExpression.Constant(7.0))),
                )
                val result = bound.backend.aggregate(QueryAdmission.Trusted.aggregate(query, bound.schema), window)
                    .toList()
                result.assert().hasSize(1)
                result.single().path("seven").asDouble().assert().isEqualTo(7.0)
            }
            val multiQuery = AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Derived("seven", DerivedExpression.Constant(7.0)),
                    AggregationMetric.Derived("nine", DerivedExpression.Constant(9.0)),
                ),
            )
            val multi = bound.backend.aggregate(
                QueryAdmission.Trusted.aggregate(multiQuery, bound.schema),
                GroupWindow.All
            )
                .toList()
            multi.assert().hasSize(1)
            multi.single().path("seven").asDouble().assert().isEqualTo(7.0)
            multi.single().path("nine").asDouble().assert().isEqualTo(9.0)
        }

    @Test
    fun `narrow and 32-bit integer columns publish AVG DOUBLE rounding in descriptor while keeping SUM exact`(): Unit =
        runBlocking {
            val table = "ch_int32_avg_rounding"
            ClickHouseContainers.execute("DROP TABLE IF EXISTS $db.$table")
            ClickHouseContainers.execute(
                "CREATE TABLE $db.$table (id String, tenant_id String, i8 Int8, u16 UInt16, i32 Int32, u32 UInt32) " +
                    "ENGINE = MergeTree ORDER BY id",
            )
            ClickHouseContainers.execute(
                "INSERT INTO $db.$table VALUES ('r1','t1',1,1,1,1), ('r2','t1',1,1,1,1), ('r3','t1',2,2,2,2)",
            )
            val cols = listOf("i8", "u16", "i32", "u32")
            val bound = bind(datasetOf(table, nonNullInts = cols))
            val descriptor = DefaultQueryGateway(
                QueryModelRef.Dataset(bound.dataset.name),
                bound.backend,
                FixedQueryModelSchemaProvider(bound.schema),
            ).describe(QueryEntry.IN_PROCESS, QueryCaller.IN_PROCESS)
            val avgDouble = descriptor.analysis.rounding.orEmpty()
                .filter { it.arithmetic == "double" && "avg" in it.functions }.flatMap { it.fields }
            val sumDouble = descriptor.analysis.rounding.orEmpty()
                .filter { it.arithmetic == "double" && "sum" in it.functions }.flatMap { it.fields }
            cols.forEach { col ->
                bound.schema.field(QueryField(col))!!.rounding.assert()
                    .isEqualTo(mapOf(AggregationFunction.AVG to NumericArithmetic.DOUBLE))
                avgDouble.assert().contains(col)
                sumDouble.assert().doesNotContain(col)
                assertSumExactAndAvgFloat64(bound, col)
            }
        }

    private suspend fun assertSumExactAndAvgFloat64(bound: BoundDataset, col: String) {
        val query = AggregationQuery(
            metrics = listOf(
                AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(QueryField(col)), "s"),
                AggregationMetric.Numeric(AggregationFunction.AVG, AggregationExpression.Field(QueryField(col)), "a"),
            ),
        )
        val row = bound.backend.aggregate(QueryAdmission.Trusted.aggregate(query, bound.schema), GroupWindow.All)
            .toList().single()
        row.path("s").asLong().assert().isEqualTo(4L)
        row.path("a").asDouble().assert().isEqualTo(4.0 / 3.0)
    }

    @Test
    fun `epoch date-bucketing enforces 1900 to 2299 bounds across time units and timezones`(): Unit = runBlocking {
        val bound = loadEpochBoundsDataset()
        val unitCols = listOf("epoch_d", "epoch_s", "epoch_ms", "epoch_us", "epoch_ns")

        unitCols.forEach { col ->
            val err = assertThrows<QueryExecutionException> { epochHist(bound, "t_1899", col, "UTC") }
            err.message.assert().describedAs("1899 $col").contains("bucket").doesNotContain("-2208988801")
        }
        listOf("t_2300", "t_9999").forEach { tenant ->
            listOf("epoch_d", "epoch_s", "epoch_ms", "epoch_us").forEach { col ->
                assertThrows<QueryExecutionException> { epochHist(bound, tenant, col, "UTC") }
                assertThrows<QueryExecutionException> { epochPart(bound, tenant, col, "UTC") }
            }
        }
        assertThrows<QueryExecutionException> { epochHist(bound, "t_1900", "epoch_s", "America/New_York") }
        assertThrows<QueryExecutionException> { epochPart(bound, "t_1900", "epoch_s", "America/New_York") }
        assertThrows<QueryExecutionException> {
            epochHist(bound, "t_1900", "epoch_s", "-03:30", AggregationDateUnit.DAY)
        }
        assertThrows<QueryExecutionException> { epochHist(bound, "t_2299", "epoch_s", "Asia/Shanghai") }
        assertThrows<QueryExecutionException> { epochPart(bound, "t_2299", "epoch_s", "Asia/Shanghai") }
        assertThrows<QueryExecutionException> {
            epochHist(bound, "t_2299", "epoch_s", "+05:30", AggregationDateUnit.DAY)
        }

        epochHist(bound, "t_1900", "epoch_s", "UTC", AggregationDateUnit.YEAR).single()
            .path("bucket").asLong().assert().isEqualTo(Instant.parse("1900-01-01T00:00:00Z").toEpochMilli())
        epochHist(bound, "t_1900", "epoch_ns", "UTC", AggregationDateUnit.DAY).single()
            .path("bucket").asLong().assert().isEqualTo(Instant.parse("1900-01-01T00:00:00Z").toEpochMilli())
        epochHist(bound, "t_1900_ny", "epoch_s", "America/New_York", AggregationDateUnit.DAY).single()
            .path("bucket").asLong().assert().isEqualTo(Instant.parse("1900-01-01T05:00:00Z").toEpochMilli())
        epochPart(bound, "t_1900_ny", "epoch_s", "America/New_York").single().path("hr").asInt().assert().isEqualTo(0)
        epochHist(bound, "t_2299_sh", "epoch_s", "Asia/Shanghai", AggregationDateUnit.DAY).single()
            .path("bucket").asLong().assert().isEqualTo(Instant.parse("2299-12-30T16:00:00Z").toEpochMilli())
        epochPart(bound, "t_2299_sh", "epoch_s", "Asia/Shanghai").single().path("hr").asInt().assert().isEqualTo(23)
        epochHist(bound, "t_2299", "epoch_s", "UTC", AggregationDateUnit.DAY).single()
            .path("bucket").asLong().assert().isEqualTo(Instant.parse("2299-12-31T00:00:00Z").toEpochMilli())
        // Representable 1900 boundary in a fractional-DST zone (Australia/Lord_Howe was +10:00 in 1900).
        epochHist(bound, "t_1900_lh", "epoch_s", "Australia/Lord_Howe", AggregationDateUnit.HOUR).single()
            .path("bucket").asLong().assert().isEqualTo(Instant.parse("1900-01-01T00:00:00Z").toEpochMilli())
        epochHist(bound, "t_1900_lh", "epoch_s", "Australia/Lord_Howe", AggregationDateUnit.MINUTE).single()
            .path("bucket").asLong().assert().isEqualTo(Instant.parse("1900-01-01T00:30:00Z").toEpochMilli())
    }

    private suspend fun loadEpochBoundsDataset(): BoundDataset {
        val table = "ch_epoch_date_bounds"
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $db.$table")
        ClickHouseContainers.execute(
            "CREATE TABLE $db.$table (id String, tenant_id String, epoch_d Nullable(Int64), " +
                "epoch_s Nullable(Int64), epoch_ms Nullable(Int64), epoch_us Nullable(Int64), " +
                "epoch_ns Nullable(Int64)) ENGINE = MergeTree ORDER BY id",
        )
        val rows = listOf(
            epochRow("y1899", "t_1899", Instant.parse("1899-12-31T23:59:59Z")),
            epochRow("y1900_utc", "t_1900", Instant.parse("1900-01-01T00:00:00Z")),
            epochRow("y1900_lh", "t_1900_lh", Instant.parse("1900-01-01T00:30:00Z")),
            epochRow("y1900_ny", "t_1900_ny", Instant.parse("1900-01-01T05:00:00Z")),
            epochRow("y2299_sh", "t_2299_sh", Instant.parse("2299-12-31T15:59:59Z")),
            epochRow("y2299_utc", "t_2299", Instant.parse("2299-12-31T23:59:59Z")),
            epochRow("y2300", "t_2300", Instant.parse("2300-01-01T00:00:00Z")),
            epochRow("y9999", "t_9999", Instant.parse("9999-12-31T00:00:00Z")),
            epochRow("null_row", "t_1900", null),
        )
        ClickHouseContainers.execute("INSERT INTO $db.$table VALUES ${rows.joinToString(", ")}")
        val units = listOf(
            "epoch_d" to TimeUnit.DAYS,
            "epoch_s" to TimeUnit.SECONDS,
            "epoch_ms" to TimeUnit.MILLISECONDS,
            "epoch_us" to TimeUnit.MICROSECONDS,
            "epoch_ns" to TimeUnit.NANOSECONDS,
        )
        return bind(datasetOf(table, epochUnits = units))
    }

    private fun epochRow(id: String, tenant: String, instant: Instant?): String {
        if (instant == null) return "('$id', '$tenant', NULL, NULL, NULL, NULL, NULL)"
        val ms = instant.toEpochMilli()
        val sec = Math.floorDiv(ms, 1_000L)
        val days = Math.floorDiv(sec, 86_400L)
        val us = ms * 1_000L
        val nsLiteral = runCatching { Math.multiplyExact(ms, 1_000_000L).toString() }.getOrDefault("NULL")
        return "('$id', '$tenant', $days, $sec, $ms, $us, $nsLiteral)"
    }

    private suspend fun epochHist(
        bound: BoundDataset,
        tenant: String,
        col: String,
        zone: String,
        unit: AggregationDateUnit = AggregationDateUnit.YEAR,
    ) = bound.backend.aggregate(
        QueryAdmission.Trusted.aggregate(
            AggregationQuery(
                filter = EqualFilter(QueryField("tenant_id"), tenant),
                groupBy = listOf(AggregationGroup.DateHistogram(QueryField(col), "bucket", unit, zone)),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
            bound.schema,
        ),
        GroupWindow.All,
    ).toList()

    private suspend fun epochPart(bound: BoundDataset, tenant: String, col: String, zone: String) =
        bound.backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    filter = EqualFilter(QueryField("tenant_id"), tenant),
                    groupBy = listOf(
                        AggregationGroup.DatePart(QueryField(col), "hr", AggregationDatePart.HOUR_OF_DAY, zone),
                    ),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                bound.schema,
            ),
            GroupWindow.All,
        ).toList()
}
