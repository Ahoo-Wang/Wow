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

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.postgres.PostgresEventLog
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.error.QueryTimeoutException
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * Snapshot, event, dataset and schema reads on PostgreSQL end at their budget or when their caller leaves even when
 * the server stops answering, closing and replacing their connection in the pool and cancelling the statement on a
 * healthy server (#10642).
 */
class PostgresQueryCancelTest {
    @Test
    fun `snapshot, event, dataset and schema reads end at budget or cancel on a paused server and give connections back`(): Unit =
        runBlocking {
            val postgres = WowContainers.newPostgres().also { it.start() }
            val pool = newPool(postgres)
            try {
                val type = AggregateType(CONTEXT, "order")
                seed(pool, type)

                val snapshotBinding = checkNotNull(
                    PostgresSnapshotQueryStorage(pool, CONTEXT, operationTimeout = OPERATION_TIMEOUT).binding(type),
                )
                val snapshotSchema = QueryFixtures.schema(type, snapshotBinding.storage)
                val eventBinding = checkNotNull(PostgresEventQueryStorage(pool, CONTEXT).binding(type))
                val eventSchema = eventSchema(type, eventBinding.storage)

                val dataset = cancelDataset("cancel_dataset")
                val datasets = QueryDatasets(listOf(dataset))
                val datasetBindings = PostgresDatasetBindings(
                    pool,
                    PostgresDatasetOptions(schema = "public", metadataTtl = Duration.ofMinutes(5)),
                )
                val datasetSchema = datasetCatalog(
                    datasets,
                    datasetBindings
                ).schema(QueryModelRef.Dataset(dataset.name))
                val datasetBackend = checkNotNull(datasetBindings.binding(dataset)).backend
                val coldCatalog = datasetCatalog(
                    datasets,
                    PostgresDatasetBindings(
                        pool,
                        PostgresDatasetOptions(schema = "public", metadataTtl = Duration.ZERO),
                    ).withOperationTimeout(OPERATION_TIMEOUT),
                )

                // Healthy server: cancelling an unbounded query also cancels the running statement in pg_stat_activity.
                assertServerStatementCancelled(pool)

                // Each paused row warms an idle connection first and asserts it is actually checked out in flight.
                assertAllShapes(postgres, snapshotBinding.backend, snapshotSchema, pool, "snapshot")
                assertAllShapes(postgres, eventBinding.backend, eventSchema, pool, "events")
                assertAllShapes(postgres, datasetBackend, datasetSchema, pool, "dataset")
                assertSchemaReadEnds(postgres, "snapshot schema", pool) {
                    QueryFixtures.schema(type, snapshotBinding.storage)
                }
                assertSchemaReadEnds(postgres, "dataset schema", pool) {
                    coldCatalog.schema(QueryModelRef.Dataset(dataset.name))
                }

                // Back online, every backend and schema read works again.
                snapshotBinding.backend.countBounded(
                    QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), snapshotSchema),
                ).count.assert().isEqualTo(ROWS.toLong())
                eventBinding.backend.countBounded(
                    QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), eventSchema),
                ).count.assert().isEqualTo(ROWS.toLong())
                datasetBackend.countBounded(
                    QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), datasetSchema),
                ).count.assert().isEqualTo(ROWS.toLong())
                QueryFixtures.schema(type, snapshotBinding.storage).provisional.assert().isFalse()
            } finally {
                pool.close()
                postgres.stop()
            }
        }

    private fun newPool(postgres: PostgreSQLContainer): HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = postgres.jdbcUrl
            username = postgres.username
            password = postgres.password
            maximumPoolSize = 4
        },
    )

    private suspend fun seed(pool: HikariDataSource, type: AggregateType) {
        val snapshots = PostgresSnapshotStore(pool, CONTEXT).also {
            it.createSchema()
            it.createTable(type.name)
        }
        repeat(ROWS) { index ->
            snapshots.save(QueryFixtures.snapshot(type, "o-$index", """{"status":"NEW","amount":$index}"""))
                .written.assert().isTrue()
        }
        val log = PostgresEventLog(pool, CONTEXT, PARTITIONS).also {
            it.createSchema()
            it.createTable(type.name)
        }
        repeat(ROWS) { index ->
            val outcome = log.append(
                EventStreamRecord(
                    ref = type.ref("tenant", "o-$index"),
                    version = 1,
                    commandId = "c-$index",
                    requestId = "r-$index",
                    commandType = "$CONTEXT.order.Create",
                    commitTime = index.toLong(),
                    events = listOf(EventRecord("$CONTEXT.order.Created", 1, "{}")),
                    scope = Scope.NONE,
                    appendId = "append-$index",
                ),
            )
            (outcome is AppendOutcome.Committed).assert().isTrue()
        }
        pool.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE public.cancel_dataset (id text NOT NULL, tenant_id text NOT NULL, amount bigint NOT NULL)",
                )
                repeat(ROWS) { index ->
                    statement.execute(
                        "INSERT INTO public.cancel_dataset (id, tenant_id, amount) VALUES ('d-$index', 'tenant', $index)",
                    )
                }
                statement.execute(
                    "CREATE VIEW public.slow_cancel_view AS " +
                        "SELECT 'd-0'::text AS id, 'tenant'::text AS tenant_id, 1::bigint AS amount FROM pg_sleep(60)",
                )
            }
        }
    }

    private suspend fun assertServerStatementCancelled(pool: HikariDataSource) {
        val slow = cancelDataset("slow_cancel_view")
        val datasets = QueryDatasets(listOf(slow))
        val bindings = PostgresDatasetBindings(
            pool,
            PostgresDatasetOptions(schema = "public", metadataTtl = Duration.ofMinutes(5)),
        )
        val schema = datasetCatalog(datasets, bindings).schema(QueryModelRef.Dataset(slow.name))
        val backend = checkNotNull(bindings.binding(slow)).backend

        val call = CoroutineScope(Dispatchers.Default).async {
            backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema).withTimeout(null))
        }
        eventually("pg_sleep running on server") { activeSleepQueries(pool) >= 1 }
        val started = TimeSource.Monotonic.markNow()
        call.cancel()
        val error = runCatching { call.await() }.exceptionOrNull()
        started.elapsedNow().assert().describedAs("healthy server cancel").isLessThan(MAX_WAIT)
        (error is CancellationException).assert().describedAs("healthy server cancel: $error").isTrue()
        eventually("healthy server connection returned") { pool.hikariPoolMXBean.activeConnections == 0 }
        eventually("pg_stat_activity cleared") { activeSleepQueries(pool) == 0 }
    }

    private fun activeSleepQueries(pool: HikariDataSource): Int = pool.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT count(*) FROM pg_stat_activity WHERE state = 'active' AND query LIKE '%slow_cancel_view%' " +
                    "AND pid <> pg_backend_pid()",
            ).use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
    }

    private suspend fun eventSchema(type: AggregateType, adapter: QueryStorageAdapter): QueryModelSchema {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    CONTEXT,
                    aggregates = listOf(
                        AggregateManifest(type.name, state = StateManifest(Manifest.schemaRef("it.S"))),
                    ),
                ),
            ),
            defs = mapOf("it.S" to mapOf("type" to "object")),
        )
        return QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
            .compile(QuerySchemaContext(QueryModelRef.Events(type)), adapter)
            .schema()
    }

    private fun cancelDataset(table: String): QueryDataset = QueryDataset.of(DatasetName.of(CONTEXT, table)) {
        tenant("tenant_id")
        identity("id")
        storage(WowJson.mapper.createObjectNode().put("table", "public.$table"))
        field("id") { types(QueryValueType.STRING) }
        field("tenant_id") { types(QueryValueType.STRING) }
        field("amount") { types(QueryValueType.INTEGER) }
    }

    private fun datasetCatalog(datasets: QueryDatasets, bindings: PostgresDatasetBindings): QuerySchemaCatalog =
        QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )

    @Suppress("LongMethod")
    private suspend fun assertAllShapes(
        postgres: PostgreSQLContainer,
        backend: QueryBackend,
        schema: QueryModelSchema,
        pool: HikariDataSource,
        label: String,
    ) {
        val shapes: List<Pair<String, suspend (Duration?) -> Unit>> = listOf(
            "list" to { timeout ->
                backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema).withTimeout(timeout))
                    .toList()
            },
            "paged" to { timeout ->
                backend.paged(
                    QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter, total = TotalMode.EXACT), schema)
                        .withTimeout(timeout),
                )
            },
            "cursor" to { timeout ->
                backend.cursor(
                    QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, size = 2), schema).withTimeout(timeout),
                )
            },
            "count" to { timeout ->
                backend.countBounded(
                    QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema).withTimeout(timeout),
                )
            },
            "aggregate" to { timeout ->
                backend.aggregate(
                    QueryAdmission.Trusted.aggregate(
                        AggregationQuery(MatchAllFilter, metrics = listOf(AggregationMetric.Count("count"))),
                        schema,
                    ).withTimeout(timeout),
                ).toList()
            },
            "residual-aggregate" to { timeout ->
                val groupField = if (label == "dataset") QueryField("id") else QueryField("tenantId")
                backend.aggregate(
                    QueryAdmission.Trusted.aggregate(
                        AggregationQuery(
                            MatchAllFilter,
                            groupBy = listOf(AggregationGroup.Terms(groupField, "g")),
                            metrics = listOf(
                                AggregationMetric.Count("count"),
                                AggregationMetric.Derived("total", DerivedExpression.Total("count")),
                            ),
                        ),
                        schema,
                    ).withTimeout(timeout),
                ).toList()
            },
        )
        val budget = BUDGET.toJavaDuration()
        for ((shape, run) in shapes) {
            whilePausedAfterWarm(postgres, pool) {
                val started = TimeSource.Monotonic.markNow()
                val call = CoroutineScope(Dispatchers.Default).async { run(budget) }
                eventually("$label $shape budget active") { pool.hikariPoolMXBean.activeConnections >= 1 }
                val error = runCatching { call.await() }.exceptionOrNull()
                started.elapsedNow().assert().describedAs("$label $shape budget").isLessThan(MAX_WAIT)
                (error is QueryTimeoutException).assert().describedAs("$label $shape budget: $error").isTrue()
                (error as QueryTimeoutException).timeout.assert().isEqualTo(budget)
                eventually("$label $shape budget connection") { pool.hikariPoolMXBean.activeConnections == 0 }
            }

            // Budget 0 (null timeout) ends at once when the caller cancels.
            whilePausedAfterWarm(postgres, pool) {
                val cancelStarted = TimeSource.Monotonic.markNow()
                val call = CoroutineScope(Dispatchers.Default).async { run(null) }
                eventually("$label $shape cancel active") { pool.hikariPoolMXBean.activeConnections >= 1 }
                delay(GIVE_UP)
                call.cancel()
                val cancelError = runCatching { call.await() }.exceptionOrNull()
                cancelStarted.elapsedNow().assert().describedAs("$label $shape cancel").isLessThan(MAX_WAIT)
                (cancelError is CancellationException)
                    .assert()
                    .describedAs("$label $shape cancel: $cancelError")
                    .isTrue()
                eventually("$label $shape cancel connection") { pool.hikariPoolMXBean.activeConnections == 0 }
            }
        }
    }

    private suspend fun assertSchemaReadEnds(
        postgres: PostgreSQLContainer,
        label: String,
        pool: HikariDataSource,
        read: suspend () -> QueryModelSchema,
    ) {
        whilePausedAfterWarm(postgres, pool) {
            val started = TimeSource.Monotonic.markNow()
            val call = CoroutineScope(Dispatchers.Default).async { read() }
            eventually("$label timeout active") { pool.hikariPoolMXBean.activeConnections >= 1 }
            val error = runCatching { call.await() }.exceptionOrNull()
            started.elapsedNow().assert().describedAs("$label operation-timeout").isLessThan(MAX_WAIT)
            (error is QueryStorageUnavailableException).assert().describedAs("$label timeout: $error").isTrue()
            eventually("$label timeout connection") { pool.hikariPoolMXBean.activeConnections == 0 }
        }

        whilePausedAfterWarm(postgres, pool) {
            val cancelStarted = TimeSource.Monotonic.markNow()
            val call = CoroutineScope(Dispatchers.Default).async { read() }
            eventually("$label cancel active") { pool.hikariPoolMXBean.activeConnections >= 1 }
            delay(CANCEL_BEFORE_TIMEOUT)
            call.cancel()
            val cancelError = runCatching { call.await() }.exceptionOrNull()
            cancelStarted.elapsedNow().assert().describedAs("$label cancel").isLessThan(MAX_WAIT)
            (cancelError is CancellationException).assert().describedAs("$label cancel: $cancelError").isTrue()
            eventually("$label cancel connection") { pool.hikariPoolMXBean.activeConnections == 0 }
        }
    }

    private suspend fun whilePausedAfterWarm(
        postgres: PostgreSQLContainer,
        pool: HikariDataSource,
        block: suspend () -> Unit,
    ) {
        pool.connection.use { connection ->
            connection.createStatement().use { it.executeQuery("SELECT 1").use { rs -> rs.next() } }
        }
        eventually("warm pool idle") {
            pool.hikariPoolMXBean.activeConnections == 0 && pool.hikariPoolMXBean.idleConnections >= 1
        }
        postgres.dockerClient.pauseContainerCmd(postgres.containerId).exec()
        val watchdog = CoroutineScope(Dispatchers.IO).launch {
            delay(WATCHDOG)
            runCatching { postgres.dockerClient.unpauseContainerCmd(postgres.containerId).exec() }
        }
        try {
            block()
        } finally {
            watchdog.cancel()
            runCatching { postgres.dockerClient.unpauseContainerCmd(postgres.containerId).exec() }
        }
    }

    private fun eventually(label: String = "condition", condition: () -> Boolean) {
        val started = TimeSource.Monotonic.markNow()
        while (!condition()) {
            check(started.elapsedNow() < MAX_WAIT) { "Not reached in time: $label." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private companion object {
        const val CONTEXT = "query_cancel"
        const val PARTITIONS = 2
        const val ROWS = 5
        val BUDGET = 500.milliseconds
        val OPERATION_TIMEOUT = 500.milliseconds
        val GIVE_UP = 200.milliseconds
        val CANCEL_BEFORE_TIMEOUT = 150.milliseconds
        val MAX_WAIT = 2.seconds
        val WATCHDOG = 10.seconds
        const val POLL_MILLIS = 20L
    }
}
