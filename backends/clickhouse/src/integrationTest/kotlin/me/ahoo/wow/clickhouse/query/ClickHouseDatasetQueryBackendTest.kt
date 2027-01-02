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
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.tck.DatasetColumn
import me.ahoo.wow.query.tck.DatasetDateBucketCases.Companion.BEFORE_1970_PARTIAL_CHANGE
import me.ahoo.wow.query.tck.DatasetDateBucketCases.Companion.MONROVIA_CHANGE_DAY
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.MICROS
import me.ahoo.wow.query.tck.DatasetTable
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.SUBNORMAL_REFUSED
import me.ahoo.wow.query.tck.SnapshotMatrixCases.Companion.LONG_LIST_REFUSED
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/** The dataset TCK on ClickHouse. */
class ClickHouseDatasetQueryBackendTest : DatasetQueryBackendSpec() {
    override val matrixColumn: String = "clickhouse"

    override fun createDatasetBindings(): QueryBindings<QueryDataset> =
        ClickHouseDatasetBindings(ClickHouseContainers.client)

    override fun createDatasetBindings(metadataTtl: Duration): QueryBindings<QueryDataset> =
        ClickHouseDatasetBindings(
            ClickHouseContainers.client,
            ClickHouseDatasetOptions(database = ClickHouseContainers.DATABASE, metadataTtl = metadataTtl),
        )

    override suspend fun createTable(table: DatasetTable): ObjectNode {
        ClickHouseContainers.load(table)
        return WowJson.mapper.createObjectNode().put("table", "${ClickHouseContainers.DATABASE}.${table.name}")
    }

    /**
     * The 9.x divergences, all still in force: a NULL is a table's only missing value (`AbsentValues.AS_MISSING`), so
     * EXISTS cannot tell an explicit null from a missing field, and an array column stores a missing or null value as
     * an empty array, so presence and emptiness cannot tell the three apart; both as on Elasticsearch. Exact array
     * equality is not supported (`arrayEquality` NONE).
     */
    @Test
    fun `a date position of another form than the instant's text is the invalid cursor`(): Unit = runBlocking {
        val micros = target(MICROS)
        val query =
            CursorQuery(MatchAllFilter, sort = listOf(Sort(QueryField("created_at"), Sort.Direction.ASC)), size = 1)
        val admitted = QueryAdmission.Trusted.cursor(query, micros.schema)
        // A millisecond epoch, the form this backend wrote before its positions kept their precision.
        val failure = runCatching {
            micros.backend.page(admitted, PageWindow.Keyset(CursorPosition(listOf(1_767_225_600_000L, "t1", "u1")), 1))
        }.exceptionOrNull()
        (failure as QueryRequestException).violation.assert().isEqualTo(QueryViolation.InvalidCursor)
    }

    override val semanticDivergences: Set<String> = setOf(
        // A statement holds 262,144 bytes, each value of an `in` a placeholder of its own (#7934).
        LONG_LIST_REFUSED,
        "string.exists",
        "string.not-exists",
        "array.is-empty",
        "array.is-null",
        "array.is-not-null",
        "array.exists",
        "array.not-exists",
        "array.eq-array",
        // A string array takes no range: one is refused at admission (unsupported-capability).
        "array.between",
        "array.between-elements",
        "array.not-between-elements",
        // The documented limit: before 1970 the zone's hours keep ClickHouse's truncation (WHOLE_SHIFTS_SINCE).
        BEFORE_1970_PARTIAL_CHANGE,
        // ClickHouse's own zone data (24.8 and 25.3 alike) does not read Monrovia's offset as UTC for the rest of
        // 1972-01-07: the minute after that change starts at 00:44:30 UTC, where its local minute starts at 00:45:00.
        MONROVIA_CHANGE_DAY,
        // ClickHouse reads no subnormal double: a query that names one is refused (storage-unsupported, #7009).
        SUBNORMAL_REFUSED,
    )

    @Test
    fun `a percentile that is an infinity should fail the query, naming the metric`(): Unit = runBlocking {
        listOf(Double.POSITIVE_INFINITY to 99.0, Double.NEGATIVE_INFINITY to 1.0).forEach { (value, percentile) ->
            val target = target(ratios("percentile_ratios", 1.5, 2.5, value))
            val metric = AggregationMetric.Percentile(AggregationExpression.Field(RATIO), percentile, "edge")
            val refused = runCatching { target.aggregate(AggregationQuery(metrics = listOf(metric))) }
            refused.exceptionOrNull().assert().describedAs("$value: $refused")
                .isInstanceOf(QueryExecutionException::class.java)
                .hasMessage("Aggregation metric [edge] must be finite.")
        }
    }

    @Test
    fun `a cursor by a float column should name the column of the value it cannot hold`(): Unit = runBlocking {
        val target = target(ratios("cursor_ratios", 1.5, 2.5, Double.NaN))
        Sort.Direction.entries.forEach { direction ->
            val refused = runCatching { walk(Sort(RATIO, direction), target, size = 1) }
            refused.exceptionOrNull().assert().describedAs("$direction: $refused")
                .isInstanceOf(QueryExecutionException::class.java)
                .hasMessage("Query result [ratio] must be finite.")
        }
    }

    @Test
    fun `a text that spells a number that is none should stay the text`(): Unit = runBlocking {
        val label = QueryField("label")
        val texts = listOf("nan", "inf", "-inf")
        val target = target(
            DatasetTable(
                name = "spelled",
                columns = listOf(
                    DatasetColumn("id", DatasetColumn.Type.STRING),
                    DatasetColumn("tenant_id", DatasetColumn.Type.STRING),
                    DatasetColumn("label", DatasetColumn.Type.STRING),
                ),
                rows = texts.map { mapOf("id" to it, "tenant_id" to "t1", "label" to it) },
            ),
        )
        target.list(ListQuery(MatchAllFilter)).map { it.path("label").stringValue() }.assert()
            .containsExactlyInAnyOrderElementsOf(texts)
        walk(Sort(label, Sort.Direction.ASC), target, size = 1).assert().containsExactly("-inf", "inf", "nan")
        val groups = target.aggregate(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(label, "label")),
                metrics = listOf(AggregationMetric.AnyValue(label, "any")),
            ),
        )
        groups.map { it.path("label").stringValue() to it.path("any").stringValue() }.assert()
            .containsExactlyInAnyOrderElementsOf(texts.map { it to it })
    }

    /** A table of a row each of [values], in its not nullable float column `ratio`. */
    private fun ratios(name: String, vararg values: Double) = DatasetTable(
        name = name,
        columns = listOf(
            DatasetColumn("id", DatasetColumn.Type.STRING),
            DatasetColumn("tenant_id", DatasetColumn.Type.STRING),
            DatasetColumn(RATIO.path, DatasetColumn.Type.FLOAT),
        ),
        rows = values.mapIndexed { index, value -> mapOf("id" to "r$index", "tenant_id" to "t1", RATIO.path to value) },
    )

    @Test
    fun `a subnormal constant should be refused as storage-unsupported, and a small normal one computed`(): Unit =
        runBlocking {
            val amount = AggregationExpression.Field(QueryField("amount"))
            val refused = runCatching {
                orders.list(ListQuery(ExpressionFilter(amount, ComparisonOperator.GT, Double.MIN_VALUE)))
            }.exceptionOrNull()
            checkNotNull((refused as QuerySchemaValidationException).violation).code.assert()
                .isEqualTo(QueryErrorCodes.STORAGE_UNSUPPORTED)
            refused.message.assert()
                .contains("a subnormal double constant")
                .doesNotContain("4.9E-324")
            // 1e-200 is a normal double, however small: each order's amount times it is over 0.
            val scaled = AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                amount,
                AggregationExpression.Constant(1.0E-200),
            )
            orders.list(ListQuery(ExpressionFilter(scaled, ComparisonOperator.GT, 0.0))).assert().hasSize(6)
        }

    @Test
    fun `all epoch time units floor pre-1970 instants and fixed offsets bucket cleanly on ClickHouse`(): Unit =
        runBlocking {
            val units = listOf(
                "ns" to TimeUnit.NANOSECONDS,
                "us" to TimeUnit.MICROSECONDS,
                "ms" to TimeUnit.MILLISECONDS,
                "sec" to TimeUnit.SECONDS,
                "min" to TimeUnit.MINUTES,
                "hr" to TimeUnit.HOURS,
                "dy" to TimeUnit.DAYS,
            )
            ClickHouseContainers.load(epochUnitsTable(units.map { it.first }))
            val dataset = epochUnitsDataset(units)
            val chBindings = createDatasetBindings()
            val datasets = QueryDatasets(listOf(dataset))
            val schema = QuerySchemaCatalog(
                storages = QueryBackendStorages(datasetBindings = chBindings, datasets = datasets),
                compiler = QueryModelCompiler.of(datasets = datasets),
                datasets = datasets,
            ).schema(QueryModelRef.Dataset(dataset.name))
            val backend = checkNotNull(chBindings.binding(dataset)).backend
            val pre1969 = Instant.parse("1969-12-31T00:00:00Z").toEpochMilli()
            val post2025 = Instant.parse("2025-01-01T00:00:00Z").toEpochMilli()
            units.forEach { (col, _) ->
                val dayGroup = AggregationGroup.DateHistogram(
                    QueryField(col),
                    "day",
                    AggregationDateUnit.DAY,
                    "UTC",
                )
                val query = AggregationQuery(
                    groupBy = listOf(dayGroup),
                    metrics = listOf(AggregationMetric.Count("n")),
                    sort = listOf(Sort(QueryField("day"), Sort.Direction.ASC)),
                )
                val buckets = backend.aggregate(QueryAdmission.Trusted.aggregate(query, schema)).toList()
                    .map { it.get("day").asLong() to it.get("n").asLong() }
                buckets.assert().describedAs("epoch unit $col").containsExactly(pre1969 to 1L, post2025 to 1L)
            }

            // Fixed negative half-hour offset (-03:30) works for both DateHistogram and DatePart.
            val negOffset = AggregationQuery(
                filter = EqualFilter(QueryField("id"), "post"),
                groupBy = listOf(
                    AggregationGroup.DateHistogram(QueryField("sec"), "day", AggregationDateUnit.DAY, "-03:30"),
                    AggregationGroup.DatePart(QueryField("sec"), "hour", AggregationDatePart.HOUR_OF_DAY, "-03:30"),
                ),
                metrics = listOf(AggregationMetric.Count("n")),
            )
            val row = backend.aggregate(QueryAdmission.Trusted.aggregate(negOffset, schema)).toList().single()
            row.get("day").asLong().assert().isEqualTo(Instant.parse("2025-01-01T03:30:00Z").toEpochMilli())
            row.get("hour").asInt().assert().isEqualTo(16)
        }

    private fun epochUnitsDataset(units: List<Pair<String, TimeUnit>>): QueryDataset =
        QueryDataset.of(DatasetName.of("tck", "epoch_units_ch")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "${ClickHouseContainers.DATABASE}.epoch_units_ch"))
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
            units.forEach { (col, unit) ->
                field(col) {
                    types(QueryValueType.INTEGER)
                    temporalEpoch(unit)
                }
            }
        }

    private fun epochUnitsTable(unitCols: List<String>): DatasetTable = DatasetTable(
        name = "epoch_units_ch",
        columns = listOf(
            DatasetColumn("id", DatasetColumn.Type.STRING),
            DatasetColumn("tenant_id", DatasetColumn.Type.STRING),
        ) + unitCols.map { DatasetColumn(it, DatasetColumn.Type.INTEGER) },
        rows = listOf(
            // -1 ns / -1 us before 1970-01-01T00:00:00Z must floor into 1969-12-31T23:59:59Z, not 1970.
            mapOf("id" to "pre", "tenant_id" to "t1") + unitCols.associateWith { -1L },
            // 2025-01-01T20:00:00Z = 1_735_761_600 s.
            mapOf(
                "id" to "post",
                "tenant_id" to "t1",
                "ns" to 1_735_761_600_000_000_000L,
                "us" to 1_735_761_600_000_000L,
                "ms" to 1_735_761_600_000L,
                "sec" to 1_735_761_600L,
                "min" to 28_929_360L,
                "hr" to 482_156L,
                "dy" to 20_089L,
            ),
        ),
    )

    @Test
    fun `float32 range edges accept Float MIN_VALUE and refuse overflow or underflow on ClickHouse`(): Unit =
        runBlocking {
            val score = QueryField("score")
            val f32 = target(
                DatasetTable(
                    name = "float32_edges_ch",
                    columns = listOf(
                        DatasetColumn("id", DatasetColumn.Type.STRING),
                        DatasetColumn("tenant_id", DatasetColumn.Type.STRING),
                        DatasetColumn("score", DatasetColumn.Type.FLOAT32),
                    ),
                    rows = listOf(
                        mapOf("id" to "r1", "tenant_id" to "t1", "score" to 0.1),
                        mapOf("id" to "r2", "tenant_id" to "t1", "score" to Float.MIN_VALUE.toDouble()),
                    ),
                ),
            )
            f32.count(EqualFilter(score, 0.1)).assert().isEqualTo(1L)
            f32.count(EqualFilter(score, 0.100000001)).assert().isEqualTo(1L)
            f32.count(EqualFilter(score, Float.MIN_VALUE)).assert().isEqualTo(1L)
            assertThrows<QuerySchemaValidationException> { f32.count(EqualFilter(score, 1e39)) }
            assertThrows<QuerySchemaValidationException> { f32.count(EqualFilter(score, BigDecimal("1e-50"))) }
        }

    @Test
    fun `mid-stream throwIf preserves code 395 and mid-stream sleepEachRow translates to StorageTimeoutException`(): Unit =
        runBlocking {
            val executor = ClickHouseExecutor(ClickHouseContainers.client)
            val pad = "concat(hex(sipHash128(number)), hex(sipHash128(number + 1)), " +
                "hex(sipHash128(number + 2)), hex(sipHash128(number + 3)))"
            val streamSettings = mapOf(
                "max_threads" to "1",
                "max_block_size" to "1000",
                "wait_end_of_query" to "0",
            )

            var seenBeforeThrow = 0
            val throwErr = assertThrows<Exception> {
                executor.rows(
                    ClickHouseStatement(
                        "SELECT number, $pad AS pad, throwIf(number >= 30000, 'late-boom') AS x FROM numbers(40000)",
                    ),
                    extraSettings = streamSettings,
                ).collect { seenBeforeThrow++ }
            }
            seenBeforeThrow.assert().describedAs("rows streamed before mid-stream throwIf").isGreaterThan(0)
            ClickHouseFailures.codeOf(throwErr).assert().isEqualTo(ClickHouseExecutor.THROW_IF_TRIGGERED)

            var seenBeforeTimeout = 0
            val timeout = Duration.ofSeconds(1)
            val timeoutErr = assertThrows<StorageTimeoutException> {
                executor.rows(
                    ClickHouseStatement(
                        "SELECT number, $pad AS pad, if(number >= 30000, sleepEachRow(0.05), 0) AS s " +
                            "FROM numbers(40000)",
                    ),
                    timeout = timeout,
                    extraSettings = streamSettings,
                ).collect { seenBeforeTimeout++ }
            }
            seenBeforeTimeout.assert().describedAs("rows streamed before mid-stream timeout").isGreaterThan(0)
            timeoutErr.timeout.assert().isEqualTo(timeout)
            ClickHouseFailures.codeOf(timeoutErr).assert()
                .isIn(ClickHouseExecutor.TIMEOUT_EXCEEDED, ClickHouseExecutor.TOO_SLOW)
        }

    private companion object {
        val RATIO = QueryField("ratio")
    }
}
