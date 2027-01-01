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

package me.ahoo.wow.postgres.query

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.postgres.PostgresFailures
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NOT_NULL
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NULLABLE
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.dataset.ExpiringSingleFlight
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryOutOfRangeException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.math.ceil

class PostgresQueryCorrectnessTest {
    private val snapshotSchema = QueryTestSchemas.SCHEMA
    private val datasetTable = PostgresDatasetTable(
        schema = "analytics",
        name = "orders",
        columns = listOf(
            PostgresDatasetColumn("id", "text", NOT_NULL),
            PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
            PostgresDatasetColumn("status", "text", NULLABLE),
            PostgresDatasetColumn("amount", "numeric", NULLABLE),
            PostgresDatasetColumn("created_ms", "int8", NULLABLE),
        ),
    )
    private val dataset = QueryDataset.of(DatasetName.of("shop", "orders")) {
        tenant("tenant_id")
        identity("id")
        storage(WowJson.mapper.createObjectNode().put("table", "analytics.orders"))
        field("id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("status") { types(QueryValueType.STRING) }
        field("amount") { types(QueryValueType.DECIMAL) }
        field("created_ms") {
            types(QueryValueType.INTEGER)
            semantic(Temporal.Epoch(TimeUnit.MILLISECONDS))
        }
    }
    private val datasetSchema = runBlocking {
        QueryModelCompiler.of(datasets = QueryDatasets(listOf(dataset))).compile(
            QuerySchemaContext(QueryModelRef.Dataset(dataset.name)),
            PostgresDatasetSchemaAdapter(dataset, ExpiringSingleFlight(Duration.ofMinutes(1)) { datasetTable }),
        ).schema()
    }

    @Test
    fun `snapshot residual window and dense HAVING stream at most maxResidualGroups + 1 rows and release JDBC resources`() =
        runBlocking {
            val maxResidual = 3
            val budget = QueryBudget(label = "test", maxResidualGroups = maxResidual)
            val queries = listOf(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("state.name"), "name")),
                    metrics = listOf(
                        AggregationMetric.Count("n"),
                        AggregationMetric.Derived("total", DerivedExpression.Total("n")),
                    ),
                ),
                AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.DateHistogram(
                            QueryField("state.createdAt"),
                            "day",
                            AggregationDateUnit.DAY,
                            dense = true,
                        ),
                    ),
                    metrics = listOf(AggregationMetric.Count("n")),
                    having = HavingExpression.Condition.of("n", ComparisonOperator.GT, 0.0),
                ),
            )
            queries.forEachIndexed { idx, query ->
                val fixture = streamingFixture(totalRows = 50, isDateGroup = idx == 1)
                val backend = snapshotBackend(fixture.dataSource)
                val admitted = QueryAdmission.Trusted.aggregate(query, snapshotSchema)
                assertThrows<QueryRequestException> { backend.aggregate(admitted, budget).toList() }
                fixture.nextCalls.get().assert().describedAs("snapshot query #$idx").isEqualTo(maxResidual + 1)
                fixture.assertResourcesReleased(rolledBack = true)
            }
        }

    @Test
    fun `dataset residual window and dense HAVING stream at most maxResidualGroups + 1 rows and release JDBC resources`() =
        runBlocking {
            val maxResidual = 3
            val budget = QueryBudget(label = "test", maxResidualGroups = maxResidual)
            val queries = listOf(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("status"), "status")),
                    metrics = listOf(
                        AggregationMetric.Count("n"),
                        AggregationMetric.Derived("total", DerivedExpression.Total("n")),
                    ),
                ),
                AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.DateHistogram(
                            QueryField("created_ms"),
                            "day",
                            AggregationDateUnit.DAY,
                            dense = true,
                        ),
                    ),
                    metrics = listOf(AggregationMetric.Count("n")),
                    having = HavingExpression.Condition.of("n", ComparisonOperator.GT, 0.0),
                ),
            )
            queries.forEachIndexed { idx, query ->
                val fixture = streamingFixture(totalRows = 50, isDateGroup = idx == 1)
                val backend = datasetBackend(fixture.dataSource)
                val admitted = QueryAdmission.Trusted.aggregate(query, datasetSchema)
                assertThrows<QueryRequestException> { backend.aggregate(admitted, budget).toList() }
                fixture.nextCalls.get().assert().describedAs("dataset query #$idx").isEqualTo(maxResidual + 1)
                fixture.assertResourcesReleased(rolledBack = true)
            }
        }

    @Test
    fun `streaming aggregate commits on completion and handles missing tables and timeout`(): Unit = runBlocking {
        val snapshotQuery = QueryAdmission.Trusted.aggregate(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.name"), "name")),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
            snapshotSchema,
        )
        // Normal GroupWindow.All completion commits and closes JDBC resources.
        val normal = streamingFixture(totalRows = 2, isDateGroup = false)
        snapshotBackend(normal.dataSource).aggregate(snapshotQuery, GroupWindow.All).toList().size
            .assert().isEqualTo(2)
        normal.assertResourcesReleased(rolledBack = false)

        // Snapshot UNDEFINED_TABLE triggers missed() and returns empty.
        val missedCalled = AtomicBoolean(false)
        val missingFixture = failingStreamFixture(SQLException("missing", PostgresQueryBackend.UNDEFINED_TABLE))
        snapshotBackend(missingFixture.dataSource) { missedCalled.set(true) }
            .aggregate(snapshotQuery, GroupWindow.All).toList().assert().isEmpty()
        missedCalled.get().assert().isTrue()
        missingFixture.assertResourcesReleased(rolledBack = false)

        // Non-positive timeout fails before opening a connection.
        assertThrows<StorageTimeoutException> {
            snapshotBackend(normal.dataSource)
                .aggregate(snapshotQuery.withTimeout(Duration.ZERO), GroupWindow.All).toList()
        }
    }

    @Test
    fun `streaming aggregate invalidates dataset metadata on schema drift and closes in background on interrupt`(): Unit =
        runBlocking {
            val loads = AtomicInteger()
            val metadata = ExpiringSingleFlight(Duration.ofMinutes(1)) {
                loads.incrementAndGet()
                datasetTable
            }
            val datasetQuery = QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("status"), "status")),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                datasetSchema,
            )
            val missingDataset = failingStreamFixture(SQLException("missing", PostgresQueryBackend.UNDEFINED_TABLE))
            assertThrows<QuerySchemaUnavailableException> {
                datasetBackend(missingDataset.dataSource, metadata).aggregate(datasetQuery, GroupWindow.All).toList()
            }
            loads.get().assert().isEqualTo(1)
            metadata.get()
            loads.get().assert().isEqualTo(2)

            val closed = CountDownLatch(1)
            val interruptedConn = mockk<Connection>(relaxed = true) {
                every { autoCommit } returns true
                every { networkTimeout } returns 0
                every { createStatement() } returns mockk<Statement>(relaxed = true)
                every { prepareStatement(any<String>()) } returns mockk<PreparedStatement>(relaxed = true) {
                    every { executeQuery() } answers {
                        Thread.currentThread().interrupt()
                        throw SQLException("interrupted", "08006")
                    }
                }
                every { close() } answers { closed.countDown() }
            }
            val snapshotQuery = QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("state.name"), "name")),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                snapshotSchema,
            )
            val interruptedDs = mockk<DataSource> { every { connection } returns interruptedConn }
            assertThrows<CancellationException> {
                snapshotBackend(interruptedDs).aggregate(snapshotQuery, GroupWindow.All).toList()
            }
            closed.await(2, TimeUnit.SECONDS).assert().isTrue()
        }

    @Test
    fun `ungrouped query with only Derived Constant emits aggregate inner SELECT returning one summary row`() {
        val query = AggregationQuery(
            filter = MatchAllFilter,
            metrics = listOf(AggregationMetric.Derived("seven", DerivedExpression.Constant(7.0))),
        )
        val snapshotSql = PostgresAggregationCompiler("\"wow_snapshot__shop__order\"")
            .compile(QueryAdmission.Trusted.aggregate(query, snapshotSchema), GroupWindow.First(10)).sql
        snapshotSql.assert().contains("SELECT count(*) AS _c FROM")
        snapshotSql.assert().doesNotContain("SELECT  FROM")

        val datasetSql = PostgresDatasetAggregationCompiler(dataset, datasetTable)
            .compile(QueryAdmission.Trusted.aggregate(query, datasetSchema), GroupWindow.First(10)).sql
        datasetSql.assert().contains("SELECT count(*) AS _c FROM")
        datasetSql.assert().doesNotContain("SELECT  FROM")
    }

    @Test
    fun `SQLSTATE 22008 classifies as QueryOutOfRangeException and PostgresFailures refusal redacts raw DB text`() {
        val canary = "CANARY-EPOCH-999999999999999"
        val epochOverflow = SQLException("ERROR: timestamp out of range: \"$canary\"", "22008")
        listOf(null, Duration.ofSeconds(1)).forEach { timeout ->
            val failure = PostgresQueryBackend.queryFailure(epochOverflow, timeout)
            failure.assert().isInstanceOf(QueryOutOfRangeException::class.java)
            (failure as QueryOutOfRangeException).errorCode.assert().isEqualTo(FrameworkCodes.QUERY_OUT_OF_RANGE)
            failure.message.assert().doesNotContain(canary).doesNotContain("timestamp out of range")
            failure.cause.assert().isSameAs(epochOverflow)
        }

        val badValue = SQLException("ERROR: invalid input syntax for type integer: \"$canary\"", "22P02")
        val refused = PostgresFailures.refusal(badValue)
        refused.assert().isInstanceOf(StorageRefusedException::class.java)
        refused.message.assert().contains("SQLSTATE 22P02").doesNotContain(canary).doesNotContain("invalid input")
        refused.cause.assert().isSameAs(badValue)

        // Date presence predicates in WHERE check raw epoch columns without calling to_timestamp on excluded rows.
        val datasetDateAgg = AggregationQuery(
            groupBy = listOf(AggregationGroup.DateHistogram(QueryField("created_ms"), "day", AggregationDateUnit.DAY)),
            metrics = listOf(AggregationMetric.Count("n")),
        )
        val datasetSql = PostgresDatasetAggregationCompiler(dataset, datasetTable)
            .compile(QueryAdmission.Trusted.aggregate(datasetDateAgg, datasetSchema), GroupWindow.First(10)).sql
        datasetSql.substringAfter("WHERE ").substringBefore(" GROUP BY")
            .assert().doesNotContain("to_timestamp(").contains("t.\"created_ms\" IS NOT NULL")
    }

    @Test
    fun `percentile_disc fraction aligns with reference BigDecimal ceil rule across fractional percentiles`() {
        val cases = listOf(
            0.5 to listOf(1, 2, 10, 200, 600, 1000, 2000, 5800),
            7.0 to listOf(1, 10, 50, 100, 200, 600),
            12.5 to listOf(1, 3, 8, 16, 100, 1000),
            14.0 to listOf(50, 100, 200),
            55.0 to listOf(10, 100, 200),
            99.9 to listOf(1, 10, 100, 1000, 2000, 3000),
        )
        val hundred = BigDecimal.valueOf(100)
        cases.forEach { (percentile, sizes) ->
            val query = AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Percentile(
                        AggregationExpression.Field(QueryField("state.amount")),
                        percentile,
                        "p",
                    ),
                ),
            )
            val statement = PostgresAggregationCompiler("\"wow_snapshot__shop__order\"")
                .compile(QueryAdmission.Trusted.aggregate(query, snapshotSchema), GroupWindow.First(10))
            val fraction = checkNotNull((statement.parameters.first() as SqlParameter.Numeric).value).toDouble()
            sizes.forEach { n ->
                val expectedRank = BigDecimal.valueOf(percentile)
                    .multiply(BigDecimal.valueOf(n.toLong()))
                    .divide(hundred, 0, RoundingMode.CEILING)
                    .toInt()
                    .coerceIn(1, n)
                val pgRank = ceil(fraction * n).toInt().coerceIn(1, n)
                pgRank.assert()
                    .describedAs("percentile=$percentile, n=$n, fraction=$fraction")
                    .isEqualTo(expectedRank)
            }
        }
    }

    private fun snapshotBackend(dataSource: DataSource, missed: () -> Unit = {}) = PostgresQueryBackend(
        ref = QueryModelRef.Snapshot(QueryTestSchemas.TYPE),
        dataSource = dataSource,
        table = "\"wow_snapshot__shop__order\"",
        options = PostgresQueryOptions(fetchSize = 2),
        dispatcher = VirtualThreads.dispatcher,
        missed = missed,
    )

    private fun datasetBackend(
        dataSource: DataSource,
        metadata: ExpiringSingleFlight<PostgresDatasetTable> = ExpiringSingleFlight(Duration.ofMinutes(1)) {
            datasetTable
        },
    ) = PostgresDatasetQueryBackend(
        dataset = dataset,
        storage = PostgresDatasetStorage("analytics", "orders"),
        dataSource = dataSource,
        options = PostgresDatasetOptions(fetchSize = 2),
        metadata = metadata,
        dispatcher = VirtualThreads.dispatcher,
    )

    private class StreamingFixture(
        val dataSource: DataSource,
        val connection: Connection,
        val prepared: PreparedStatement,
        val resultSet: ResultSet,
        val nextCalls: AtomicInteger,
    ) {
        fun assertResourcesReleased(rolledBack: Boolean) {
            verify(exactly = 1) { prepared.close() }
            if (rolledBack) {
                verify(exactly = 1) { connection.rollback() }
            } else {
                verify(exactly = 1) { connection.commit() }
            }
            verify(exactly = 1) { connection.close() }
        }
    }

    private fun streamingFixture(totalRows: Int, isDateGroup: Boolean): StreamingFixture {
        val nextCalls = AtomicInteger()
        val resultSet = mockk<ResultSet>(relaxed = true) {
            every { next() } answers { nextCalls.incrementAndGet() <= totalRows }
            every { getObject("g0") } answers {
                val i = nextCalls.get()
                if (isDateGroup) 1_700_000_000_000L + i * 86_400_000L else "s-$i"
            }
            every { getObject("m0") } returns 1L
        }
        val prepared = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns resultSet
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { networkTimeout } returns 0
            every { createStatement() } returns mockk<Statement>(relaxed = true)
            every { prepareStatement(any<String>()) } returns prepared
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        return StreamingFixture(dataSource, connection, prepared, resultSet, nextCalls)
    }

    private fun failingStreamFixture(error: SQLException): StreamingFixture {
        val resultSet = mockk<ResultSet>(relaxed = true)
        val prepared = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } throws error
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { networkTimeout } returns 0
            every { createStatement() } returns mockk<Statement>(relaxed = true)
            every { prepareStatement(any<String>()) } returns prepared
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        return StreamingFixture(dataSource, connection, prepared, resultSet, AtomicInteger())
    }
}
