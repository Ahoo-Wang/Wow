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
import io.mockk.verifyOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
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
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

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
    fun `snapshot residual window and dense HAVING enable cursor fetch, stop at budget + 1, and release JDBC`() =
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
                fixture.assertCursorEnabledAndReleased(rolledBack = true)
            }
        }

    @Test
    fun `dataset residual window and dense HAVING enable cursor fetch, stop at budget + 1, and release JDBC`() =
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
                fixture.assertCursorEnabledAndReleased(rolledBack = true)
            }
        }

    @Test
    fun `streaming aggregate commits on completion, rolls back 42P01 before missed(), and checks timeout`(): Unit =
        runBlocking {
            val snapshotQuery = QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("state.name"), "name")),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                snapshotSchema,
            )
            val normal = streamingFixture(totalRows = 2, isDateGroup = false)
            snapshotBackend(normal.dataSource).aggregate(snapshotQuery, GroupWindow.All).toList().size
                .assert().isEqualTo(2)
            normal.assertCursorEnabledAndReleased(rolledBack = false)

            // Snapshot UNDEFINED_TABLE rolls back the aborted transaction, closes connection, THEN invokes missed().
            val connectionClosedBeforeMissed = AtomicBoolean(false)
            val connClosed = AtomicBoolean(false)
            val missingFixture = failingStreamFixture(SQLException("missing", PostgresQueryBackend.UNDEFINED_TABLE))
            every { missingFixture.connection.commit() } throws SQLException("aborted tx", "25P02")
            every { missingFixture.connection.close() } answers { connClosed.set(true) }
            snapshotBackend(missingFixture.dataSource) {
                connectionClosedBeforeMissed.set(connClosed.get())
            }.aggregate(snapshotQuery, GroupWindow.All).toList().assert().isEmpty()
            connectionClosedBeforeMissed.get().assert().isTrue()
            missingFixture.assertResourcesReleased(rolledBack = true)

            assertThrows<StorageTimeoutException> {
                snapshotBackend(normal.dataSource)
                    .aggregate(snapshotQuery.withTimeout(Duration.ZERO), GroupWindow.All).toList()
            }
        }

    @Test
    fun `streaming aggregate evicts connection when background permits saturate and on stalled commit cancel`(): Unit =
        runBlocking {
            val snapshotQuery = QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("state.name"), "name")),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                snapshotSchema,
            )
            // Saturate all STREAM_CLOSE_LIMIT permits: the 17th interrupted stream must still abort & close.
            streamClosePermits.acquire(STREAM_CLOSE_LIMIT)
            try {
                val aborted = AtomicBoolean(false)
                val closed = AtomicBoolean(false)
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
                    every { abort(any()) } answers { aborted.set(true) }
                    every { close() } answers { closed.set(true) }
                }
                val ds = mockk<DataSource> { every { connection } returns interruptedConn }
                assertThrows<CancellationException> {
                    snapshotBackend(ds).aggregate(snapshotQuery, GroupWindow.All).toList()
                }
                aborted.get().assert().isTrue()
                closed.get().assert().isTrue()
            } finally {
                streamClosePermits.release(STREAM_CLOSE_LIMIT)
            }

            // Stalled COMMIT after normal cursor exhaustion is interruptible and releases the connection.
            val commitClosed = CountDownLatch(1)
            val commitFixture = streamingFixture(totalRows = 1, isDateGroup = false)
            every { commitFixture.connection.commit() } answers {
                Thread.currentThread().interrupt()
                throw SQLException("commit interrupted", "08006")
            }
            every { commitFixture.connection.close() } answers { commitClosed.countDown() }
            assertThrows<CancellationException> {
                snapshotBackend(commitFixture.dataSource).aggregate(snapshotQuery, GroupWindow.All).toList()
            }
            commitClosed.await(2, TimeUnit.SECONDS).assert().isTrue()
        }

    @Test
    fun `streaming dataset invalidates metadata on schema drift and translates SQL failures`(): Unit = runBlocking {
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

        val overflowDataset =
            failingStreamFixture(SQLException("overflow", PostgresQueryBackend.DATETIME_FIELD_OVERFLOW))
        assertThrows<QueryOutOfRangeException> {
            datasetBackend(overflowDataset.dataSource, metadata).aggregate(datasetQuery, GroupWindow.All).toList()
        }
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
    fun `percentile compiles exact numeric ceil rank preserving boundary precision`() {
        listOf(0.5, 7.0, 12.5, 49.99999999999999, 50.00000000000001, 55.0, 99.9).forEach { percentile ->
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
            statement.sql.assert()
                .contains("ORDER BY")
                .contains("ASC NULLS LAST)")
                .contains("GREATEST(1, ceil(?::numeric * count(")
                .contains("* 0.01)::integer)]")
                .doesNotContain("/ 100")
            (statement.parameters.first() as SqlParameter.Numeric).value.assert()
                .isEqualTo(BigDecimal.valueOf(percentile))
        }
        val filteredQuery = AggregationQuery(
            metrics = listOf(
                AggregationMetric.Percentile(
                    AggregationExpression.Field(QueryField("state.amount")),
                    14.285714285714286,
                    "p",
                    filter = EqualFilter(QueryField("state.name"), "OK"),
                ),
            ),
        )
        val filteredStmt = PostgresAggregationCompiler("\"wow_snapshot__shop__order\"")
            .compile(QueryAdmission.Trusted.aggregate(filteredQuery, snapshotSchema), GroupWindow.First(10))
        filteredStmt.sql.assert()
            .contains("ASC NULLS LAST) FILTER (WHERE")
            .doesNotContain("IS NOT NULL AND")
    }

    @Test
    fun `missing-table callback runs on JDBC dispatcher and honors cancellation and deadline`(): Unit = runBlocking {
        val fixture = failingStreamFixture(SQLException("missing", PostgresQueryBackend.UNDEFINED_TABLE))
        val collectorThread = AtomicReference<Thread?>()
        val callbackThread = AtomicReference<Thread?>()
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val backend = snapshotBackend(fixture.dataSource) {
            callbackThread.set(Thread.currentThread())
            started.countDown()
            try {
                Thread.sleep(5_000)
            } catch (e: InterruptedException) {
                interrupted.countDown()
                throw e
            }
        }
        val query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(QueryField("state.name"), "name")),
            metrics = listOf(
                AggregationMetric.Count("n"),
                AggregationMetric.Derived("total", DerivedExpression.Total("n")),
            ),
        )
        val job = launch(Dispatchers.Default) {
            collectorThread.set(Thread.currentThread())
            backend.aggregate(QueryAdmission.Trusted.aggregate(query, snapshotSchema)).toList()
        }
        started.await(2, TimeUnit.SECONDS).assert().isTrue()
        callbackThread.get().assert().isNotSameAs(collectorThread.get())
        checkNotNull(callbackThread.get()).isVirtual.assert().isTrue()
        job.cancel()
        job.join()
        interrupted.await(2, TimeUnit.SECONDS).assert().isTrue()
        fixture.assertResourcesReleased(rolledBack = true)
    }

    @Test
    @Suppress("LongMethod")
    fun `stalled background rollback and close are aborted by watchdog and close connection exactly once`(): Unit =
        runBlocking {
            // Case 1: stalled rollback — stays blocked until watchdog abort releases it (deterministic, no race).
            val rollbackAborts = AtomicInteger(0)
            val rollbackCloses = AtomicInteger(0)
            val rollbackEntered = CountDownLatch(1)
            val releaseRollback = CountDownLatch(1)
            val rollbackCloseDone = CountDownLatch(1)
            val nextEntered = CountDownLatch(1)
            val resultSet = mockk<ResultSet>(relaxed = true) {
                every { next() } answers {
                    nextEntered.countDown()
                    Thread.sleep(5_000)
                    false
                }
            }
            val prepared = mockk<PreparedStatement>(relaxed = true) {
                every { executeQuery() } returns resultSet
            }
            val connection = mockk<Connection>(relaxed = true) {
                every { autoCommit } returns true
                every { networkTimeout } returns 0
                every { createStatement() } returns mockk<Statement>(relaxed = true)
                every { prepareStatement(any<String>()) } returns prepared
                every { rollback() } answers {
                    rollbackEntered.countDown()
                    while (true) {
                        try {
                            if (releaseRollback.await(5, TimeUnit.SECONDS)) break
                        } catch (_: InterruptedException) {
                            // Keep waiting until watchdog calls abort().
                        }
                    }
                }
                every { abort(any()) } answers {
                    rollbackAborts.incrementAndGet()
                    releaseRollback.countDown()
                }
                every { close() } answers {
                    rollbackCloses.incrementAndGet()
                    rollbackCloseDone.countDown()
                }
            }
            val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
            val query = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.name"), "name")),
                metrics = listOf(
                    AggregationMetric.Count("n"),
                    AggregationMetric.Derived("total", DerivedExpression.Total("n")),
                ),
            )
            val job = launch(Dispatchers.Default) {
                snapshotBackend(dataSource).aggregate(QueryAdmission.Trusted.aggregate(query, snapshotSchema)).toList()
            }
            nextEntered.await(2, TimeUnit.SECONDS).assert().isTrue()
            job.cancel()
            job.join()
            rollbackEntered.await(2, TimeUnit.SECONDS).assert().isTrue()
            rollbackCloseDone.await(3, TimeUnit.SECONDS).assert().isTrue()
            withTimeoutOrNull(2_000) {
                while (streamClosePermits.availablePermits() < STREAM_CLOSE_LIMIT) delay(10)
                true
            }.assert().isEqualTo(true)
            rollbackAborts.get().assert().isEqualTo(1)
            rollbackCloses.get().assert().isEqualTo(1)

            // Case 2: stalled connection.close() itself — watchdog still aborts without calling close() twice.
            val closeAborts = AtomicInteger(0)
            val closeCalls = AtomicInteger(0)
            val closeEntered = CountDownLatch(1)
            val releaseClose = CountDownLatch(1)
            val closeFinished = CountDownLatch(1)
            val nextEntered2 = CountDownLatch(1)
            val rs2 = mockk<ResultSet>(relaxed = true) {
                every { next() } answers {
                    nextEntered2.countDown()
                    Thread.sleep(5_000)
                    false
                }
            }
            val ps2 = mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns rs2 }
            val conn2 = mockk<Connection>(relaxed = true) {
                every { autoCommit } returns true
                every { networkTimeout } returns 0
                every { createStatement() } returns mockk<Statement>(relaxed = true)
                every { prepareStatement(any<String>()) } returns ps2
                every { abort(any()) } answers {
                    closeAborts.incrementAndGet()
                    releaseClose.countDown()
                }
                every { close() } answers {
                    closeCalls.incrementAndGet()
                    closeEntered.countDown()
                    while (true) {
                        try {
                            if (releaseClose.await(5, TimeUnit.SECONDS)) break
                        } catch (_: InterruptedException) {
                            // Keep waiting until watchdog calls abort().
                        }
                    }
                    closeFinished.countDown()
                }
            }
            val ds2 = mockk<DataSource> { every { this@mockk.connection } returns conn2 }
            val job2 = launch(Dispatchers.Default) {
                snapshotBackend(ds2).aggregate(QueryAdmission.Trusted.aggregate(query, snapshotSchema)).toList()
            }
            nextEntered2.await(2, TimeUnit.SECONDS).assert().isTrue()
            job2.cancel()
            job2.join()
            closeEntered.await(2, TimeUnit.SECONDS).assert().isTrue()
            closeFinished.await(3, TimeUnit.SECONDS).assert().isTrue()
            withTimeoutOrNull(2_000) {
                while (streamClosePermits.availablePermits() < STREAM_CLOSE_LIMIT) delay(10)
                true
            }.assert().isEqualTo(true)
            closeAborts.get().assert().isEqualTo(1)
            closeCalls.get().assert().isEqualTo(1)
        }

    @Test
    fun `commit SQLSTATE 57014 with query timeout translates through queryFailure to StorageTimeoutException`(): Unit =
        runBlocking {
            val fixture = streamingFixture(totalRows = 1, isDateGroup = false)
            every { fixture.connection.commit() } throws SQLException("canceling statement due to statement timeout", "57014")
            val query = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.name"), "name")),
                metrics = listOf(AggregationMetric.Count("n")),
            )
            assertThrows<StorageTimeoutException> {
                snapshotBackend(fixture.dataSource)
                    .aggregate(
                        QueryAdmission.Trusted.aggregate(query, snapshotSchema).withTimeout(Duration.ofSeconds(1)),
                        GroupWindow.All,
                    )
                    .toList()
            }
            verify(exactly = 1) { fixture.connection.rollback() }
            verify(exactly = 1) { fixture.connection.close() }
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
        fun assertCursorEnabledAndReleased(rolledBack: Boolean) {
            verifyOrder {
                connection.autoCommit = false
                prepared.fetchSize = 2
                prepared.executeQuery()
            }
            verify(exactly = 1) { resultSet.close() }
            assertResourcesReleased(rolledBack)
        }

        fun assertResourcesReleased(rolledBack: Boolean) {
            verify(exactly = 1) { prepared.close() }
            if (rolledBack) {
                verify(exactly = 1) { connection.rollback() }
                verify(exactly = 0) { connection.commit() }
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
