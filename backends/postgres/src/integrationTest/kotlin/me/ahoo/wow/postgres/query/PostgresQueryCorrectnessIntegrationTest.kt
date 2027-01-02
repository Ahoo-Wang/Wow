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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryOutOfRangeException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.facet
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

class PostgresQueryCorrectnessIntegrationTest {
    private fun freshSuffix(): String = UUID.randomUUID().toString().replace("-", "").take(12)

    private fun singleConnectionPool(): HikariDataSource {
        val container = WowContainers.postgres
        return HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = container.jdbcUrl
                username = container.username
                password = container.password
                maximumPoolSize = 1
                connectionTimeout = 5_000L
            },
        )
    }

    private suspend fun setupDataset(
        dataSource: javax.sql.DataSource,
        rows: List<Triple<String, Long, BigDecimal>>,
    ): Pair<PostgresDatasetQueryBackend, me.ahoo.wow.query.schema.QueryModelSchema> {
        val suffix = freshSuffix()
        val schemaName = "it_ds_$suffix"
        val tableName = "orders"
        dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("CREATE SCHEMA \"$schemaName\"")
                stmt.execute(
                    "CREATE TABLE \"$schemaName\".\"$tableName\" (" +
                        "id text NOT NULL, tenant_id text NOT NULL, status text, " +
                        "created_ms bigint, amount numeric)",
                )
            }
            conn.prepareStatement(
                "INSERT INTO \"$schemaName\".\"$tableName\" (id, tenant_id, status, created_ms, amount) " +
                    "VALUES (?, 't1', ?, ?, ?)",
            ).use { insert ->
                rows.forEachIndexed { idx, (status, createdMs, amount) ->
                    insert.setString(1, "r-$idx")
                    insert.setString(2, status)
                    insert.setLong(3, createdMs)
                    insert.setBigDecimal(4, amount)
                    insert.addBatch()
                }
                insert.executeBatch()
            }
        }
        val dataset = QueryDataset.of(DatasetName.of("shop", "orders_$suffix")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$schemaName.$tableName"))
            field("id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("tenant_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("status") { types(QueryValueType.STRING) }
            field("created_ms") {
                types(QueryValueType.INTEGER)
                semantic(Temporal.Epoch(TimeUnit.MILLISECONDS))
            }
            field("amount") { types(QueryValueType.DECIMAL) }
        }
        val bindings = PostgresDatasetBindings(
            dataSource = dataSource,
            options = PostgresDatasetOptions(fetchSize = 2),
        )
        val binding = checkNotNull(bindings.binding(dataset))
        val schema = QueryModelCompiler.of(datasets = QueryDatasets(listOf(dataset)))
            .compile(QuerySchemaContext(QueryModelRef.Dataset(dataset.name)), binding.storage)
            .schema()
        return (binding.backend as PostgresDatasetQueryBackend) to schema
    }

    @Test
    @Suppress("LongMethod")
    fun `bounded residual window and dense HAVING release pooled connection on budget exceeded in both PG backends`(): Unit =
        runBlocking {
            val type = AggregateType("it_pg_bound_${freshSuffix()}", "order")
            val store = PostgresFixture.snapshotStore(type.context)
            store.createTable(type.name)
            val rows = (1..20).map { i ->
                Triple("grp-$i", QueryFixtures.T0 + i * QueryFixtures.DAY, BigDecimal(i))
            }
            rows.forEachIndexed { idx, (status, createdMs, amount) ->
                store.save(
                    QueryFixtures.snapshot(
                        type,
                        "o-$idx",
                        """{"name":"$status","status":"$status","amount":$amount,"createdAt":$createdMs}""",
                    ),
                )
            }

            singleConnectionPool().use { pool ->
                val snapshotBackend = checkNotNull(
                    PostgresSnapshotQueryStorage(pool, type.context, PostgresQueryOptions(fetchSize = 2)).binding(type),
                ).backend
                val snapshotSchema = QueryFixtures.schema(type, PostgresSnapshotStorageAdapter)
                val budget = QueryBudget(label = "it", maxResidualGroups = 3)

                listOf(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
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
                ).forEach { query ->
                    assertThrows<QueryRequestException> {
                        snapshotBackend.aggregate(
                            QueryAdmission.Trusted.aggregate(query, snapshotSchema),
                            budget
                        ).toList()
                    }
                    // Single-connection pool must immediately serve the next query with zero leaked connections.
                    snapshotBackend.countBounded(
                        QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), snapshotSchema)
                    )
                        .count.assert().isEqualTo(20L)
                }

                val (datasetBackend, datasetSchema) = setupDataset(pool, rows)
                listOf(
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
                ).forEach { query ->
                    assertThrows<QueryRequestException> {
                        datasetBackend.aggregate(
                            QueryAdmission.Trusted.aggregate(query, datasetSchema),
                            budget
                        ).toList()
                    }
                    datasetBackend.countBounded(
                        QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), datasetSchema),
                    )
                        .count.assert().isEqualTo(20L)
                }
            }
        }

    @Test
    fun `ungrouped Derived Constant 7 returns exactly one summary row across 0, 1, 2, and over-limit inputs`(): Unit =
        runBlocking {
            val constantQuery = AggregationQuery(
                filter = MatchAllFilter,
                metrics = listOf(AggregationMetric.Derived("seven", DerivedExpression.Constant(7.0))),
            )
            val counts = listOf(0, 1, 2, 105)
            counts.forEach { n ->
                val type = AggregateType("it_pg_const_${n}_${freshSuffix()}", "order")
                val store = PostgresFixture.snapshotStore(type.context)
                store.createTable(type.name)
                repeat(n) { i ->
                    store.save(QueryFixtures.snapshot(type, "o-$i", """{"name":"n$i","amount":$i}"""))
                }
                val snapshotBackend = checkNotNull(
                    PostgresSnapshotQueryStorage(PostgresFixture.dataSource, type.context).binding(type),
                ).backend
                val snapshotSchema = QueryFixtures.schema(type, PostgresSnapshotStorageAdapter)
                val snapshotRows = snapshotBackend.aggregate(
                    QueryAdmission.Trusted.aggregate(constantQuery, snapshotSchema),
                ).toList()
                snapshotRows.assert().describedAs("snapshot n=$n").hasSize(1)
                snapshotRows.single().path("seven").doubleValue().assert().describedAs("snapshot n=$n").isEqualTo(7.0)

                val (datasetBackend, datasetSchema) = setupDataset(
                    PostgresFixture.dataSource,
                    (0 until n).map { Triple("s$it", QueryFixtures.T0, BigDecimal(it)) },
                )
                val datasetRows = datasetBackend.aggregate(
                    QueryAdmission.Trusted.aggregate(constantQuery, datasetSchema),
                ).toList()
                datasetRows.assert().describedAs("dataset n=$n").hasSize(1)
                datasetRows.single().path("seven").doubleValue().assert().describedAs("dataset n=$n").isEqualTo(7.0)
            }
        }

    @Test
    @Suppress("LongMethod")
    fun `out-of-range epoch to_timestamp fails with sanitized QueryOutOfRangeException on snapshot and dataset`(): Unit =
        runBlocking {
            val outOfRangeEpoch = 999_999_999_999_999_999L
            val canaryText = outOfRangeEpoch.toString()
            val type = AggregateType("it_pg_epoch_${freshSuffix()}", "order")
            val store = PostgresFixture.snapshotStore(type.context)
            store.createTable(type.name)
            store.save(QueryFixtures.snapshot(type, "ok", """{"status":"OK","createdAt":${QueryFixtures.T0}}"""))
            store.save(QueryFixtures.snapshot(type, "bad", """{"status":"BAD","createdAt":$outOfRangeEpoch}"""))

            val snapshotBackend = checkNotNull(
                PostgresSnapshotQueryStorage(PostgresFixture.dataSource, type.context).binding(type),
            ).backend
            val snapshotSchema = QueryFixtures.schema(type, PostgresSnapshotStorageAdapter)
            listOf(
                AggregationGroup.DateHistogram(QueryField("state.createdAt"), "day", AggregationDateUnit.DAY),
                AggregationGroup.DatePart(QueryField("state.createdAt"), "dow", AggregationDatePart.DAY_OF_WEEK),
            ).forEach { group ->
                val error = assertThrows<QueryOutOfRangeException> {
                    snapshotBackend.aggregate(
                        QueryAdmission.Trusted.aggregate(
                            AggregationQuery(
                                filter = EqualFilter(QueryField("state.status"), "BAD"),
                                groupBy = listOf(group),
                                metrics = listOf(AggregationMetric.Count("n")),
                            ),
                            snapshotSchema,
                        ),
                    ).toList()
                }
                error.errorCode.assert().isEqualTo(FrameworkCodes.QUERY_OUT_OF_RANGE)
                error.message.assert().doesNotContain(canaryText).doesNotContain("timestamp out of range")
            }
            // Filtering only the in-range row succeeds without crashing on the excluded out-of-range row.
            snapshotBackend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        filter = EqualFilter(QueryField("state.status"), "OK"),
                        groupBy = listOf(
                            AggregationGroup.DateHistogram(
                                QueryField("state.createdAt"),
                                "day",
                                AggregationDateUnit.DAY
                            ),
                        ),
                        metrics = listOf(AggregationMetric.Count("n")),
                    ),
                    snapshotSchema,
                ),
            ).toList().assert().hasSize(1)

            val (datasetBackend, datasetSchema) = setupDataset(
                PostgresFixture.dataSource,
                listOf(
                    Triple("OK", QueryFixtures.T0, BigDecimal.ONE),
                    Triple("BAD", outOfRangeEpoch, BigDecimal.TEN),
                ),
            )
            listOf(
                AggregationGroup.DateHistogram(QueryField("created_ms"), "day", AggregationDateUnit.DAY),
                AggregationGroup.DatePart(QueryField("created_ms"), "dow", AggregationDatePart.DAY_OF_WEEK),
            ).forEach { group ->
                val error = assertThrows<QueryOutOfRangeException> {
                    datasetBackend.aggregate(
                        QueryAdmission.Trusted.aggregate(
                            AggregationQuery(
                                filter = EqualFilter(QueryField("status"), "BAD"),
                                groupBy = listOf(group),
                                metrics = listOf(AggregationMetric.Count("n")),
                            ),
                            datasetSchema,
                        ),
                    ).toList()
                }
                error.errorCode.assert().isEqualTo(FrameworkCodes.QUERY_OUT_OF_RANGE)
                error.message.assert().doesNotContain(canaryText).doesNotContain("timestamp out of range")
            }
            datasetBackend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        filter = EqualFilter(QueryField("status"), "OK"),
                        groupBy = listOf(
                            AggregationGroup.DateHistogram(QueryField("created_ms"), "day", AggregationDateUnit.DAY),
                        ),
                        metrics = listOf(AggregationMetric.Count("n")),
                    ),
                    datasetSchema,
                ),
            ).toList().assert().hasSize(1)
        }

    @Test
    @Suppress("LongMethod")
    fun `missing and removed snapshot tables roll back 42P01 and answer without deadlocking a 1-connection pool`(): Unit =
        runBlocking {
            val uncreated = AggregateType("it_pg_miss_${freshSuffix()}", "order")
            val removed = AggregateType("it_pg_rem_${freshSuffix()}", "order")
            val setupStore = PostgresStore(
                StoreConfig.of("pg-setup", PostgresStoreProvider.TYPE, ddl = Ddl.AUTO),
                PostgresFixture.dataSource,
            )
            val removedSnapshots = setupStore.snapshots(removed.context)
            removedSnapshots.rebuilds.prepare(removed)
            removedSnapshots.rebuilds.replace(removed, null, SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION))
                .assert().isTrue()
            removedSnapshots.save(
                QueryFixtures.snapshot(removed, "r1", """{"status":"A","createdAt":${QueryFixtures.T0}}""")
            ).written.assert().isTrue()
            // Drop the snapshot table under its existing store record so missed() refuses it.
            PostgresFixture.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP TABLE ${PostgresSnapshotTables(removed.context, removed.name).snapshot}")
                }
            }

            val residualQueries = listOf(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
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
            singleConnectionPool().use { pool ->
                val store = PostgresStore(StoreConfig.of("pg", PostgresStoreProvider.TYPE, ddl = Ddl.AUTO), pool)
                val queries = checkNotNull(store.facet<StoreQueries>()?.snapshots(StoreQueryOptions()))
                val uncreatedBackend = checkNotNull(queries.binding(uncreated)).backend
                val uncreatedSchema = QueryFixtures.schema(uncreated, PostgresSnapshotStorageAdapter)
                residualQueries.forEach { query ->
                    uncreatedBackend.aggregate(QueryAdmission.Trusted.aggregate(query, uncreatedSchema))
                        .toList().assert().isEmpty()
                }

                val removedBackend = checkNotNull(queries.binding(removed)).backend
                val removedSchema = QueryFixtures.schema(removed, PostgresSnapshotStorageAdapter)
                residualQueries.forEach { query ->
                    assertThrows<QueryDatasetUnavailableException> {
                        removedBackend.aggregate(QueryAdmission.Trusted.aggregate(query, removedSchema)).toList()
                    }
                }
            }
        }

    @Test
    fun `real pgjdbc streaming configures server cursor fetchSize and stops after budget + 1 rows`(): Unit =
        runBlocking {
            val type = AggregateType("it_pg_cur_${freshSuffix()}", "order")
            val store = PostgresFixture.snapshotStore(type.context)
            store.createTable(type.name)
            for (i in 1..30) {
                store.save(QueryFixtures.snapshot(type, "c-$i", """{"status":"g-$i","amount":$i}"""))
            }
            val fetchSizeObserved = AtomicInteger(-1)
            val autoCommitAtExec = AtomicInteger(-1)
            val nextCalls = AtomicInteger(0)
            singleConnectionPool().use { pool ->
                val spyDataSource = cursorSpy(pool, fetchSizeObserved, autoCommitAtExec, nextCalls)
                val backend = checkNotNull(
                    PostgresSnapshotQueryStorage(spyDataSource, type.context, PostgresQueryOptions(fetchSize = 2))
                        .binding(type),
                ).backend
                val schema = QueryFixtures.schema(type, PostgresSnapshotStorageAdapter)
                val query = AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                    metrics = listOf(
                        AggregationMetric.Count("n"),
                        AggregationMetric.Derived("total", DerivedExpression.Total("n")),
                    ),
                )
                assertThrows<QueryRequestException> {
                    backend.aggregate(
                        QueryAdmission.Trusted.aggregate(query, schema),
                        QueryBudget(label = "it", maxResidualGroups = 3),
                    ).toList()
                }
                autoCommitAtExec.get().assert().isEqualTo(0)
                fetchSizeObserved.get().assert().isEqualTo(2)
                nextCalls.get().assert().isEqualTo(4)
            }
        }

    @Test
    @Suppress("LongMethod")
    fun `percentile matches reference BigDecimal ceil ranks including boundary epsilons, nulls and filters`(): Unit =
        runBlocking {
            val percentiles = listOf(
                0.5,
                7.0,
                12.5,
                14.0,
                14.285714285714286,
                49.99999999999999,
                50.00000000000001,
                55.0,
                99.9,
            )
            val sizes = listOf(2, 7, 8, 14, 50, 100, 200, 1000)
            val hundred = BigDecimal.valueOf(100)

            val type = AggregateType("it_pg_pct_${freshSuffix()}", "order")
            val store = PostgresFixture.snapshotStore(type.context)
            store.createTable(type.name)
            val allRows = sizes.flatMap { n ->
                (1..n).map { v -> Triple("n$n", QueryFixtures.T0, BigDecimal(v)) }
            }
            allRows.forEachIndexed { idx, (bucket, ts, value) ->
                store.save(
                    QueryFixtures.snapshot(
                        type,
                        "p-$idx",
                        """{"status":"$bucket","amount":$value,"createdAt":$ts}""",
                    ),
                )
            }
            // Add a null-amount row to verify NULLs are excluded from percentile ranks.
            store.save(QueryFixtures.snapshot(type, "p-null", """{"status":"n2","createdAt":${QueryFixtures.T0}}"""))
            val snapshotBackend = checkNotNull(
                PostgresSnapshotQueryStorage(PostgresFixture.dataSource, type.context).binding(type),
            ).backend
            val snapshotSchema = QueryFixtures.schema(type, PostgresSnapshotStorageAdapter)
            val (datasetBackend, datasetSchema) = setupDataset(PostgresFixture.dataSource, allRows)

            val snapshotMetrics = percentiles.mapIndexed { idx, p ->
                AggregationMetric.Percentile(AggregationExpression.Field(QueryField("state.amount")), p, "p$idx")
            }
            val datasetMetrics = percentiles.mapIndexed { idx, p ->
                AggregationMetric.Percentile(AggregationExpression.Field(QueryField("amount")), p, "p$idx")
            }
            val snapshotRows = snapshotBackend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "bucket")),
                        metrics = snapshotMetrics,
                    ),
                    snapshotSchema,
                ),
            ).toList().associateBy { it.path("bucket").stringValue() }
            val datasetRows = datasetBackend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(QueryField("status"), "bucket")),
                        metrics = datasetMetrics,
                    ),
                    datasetSchema,
                ),
            ).toList().associateBy { it.path("bucket").stringValue() }

            sizes.forEach { n ->
                val bucket = "n$n"
                percentiles.forEachIndexed { idx, p ->
                    val expected = BigDecimal.valueOf(p)
                        .multiply(BigDecimal.valueOf(n.toLong()))
                        .divide(hundred, 0, RoundingMode.CEILING)
                        .toInt()
                        .coerceIn(1, n)
                        .toDouble()
                    snapshotRows.getValue(bucket).path("p$idx").doubleValue().assert()
                        .describedAs("snapshot n=$n p=$p").isEqualTo(expected)
                    datasetRows.getValue(bucket).path("p$idx").doubleValue().assert()
                        .describedAs("dataset n=$n p=$p").isEqualTo(expected)
                }
            }

            // Excluded rows with out-of-range numeric values (1e400) must not fail a filtered percentile on either backend.
            val filtType = AggregateType("it_pg_pct_filt_${freshSuffix()}", "order")
            val filtStore = PostgresFixture.snapshotStore(filtType.context)
            filtStore.createTable(filtType.name)
            filtStore.save(
                QueryFixtures.snapshot(
                    filtType,
                    "ok-1",
                    """{"status":"OK","amount":10,"createdAt":${QueryFixtures.T0}}""",
                ),
            )
            filtStore.save(
                QueryFixtures.snapshot(
                    filtType,
                    "skip-huge",
                    """{"status":"SKIP","amount":1e400,"createdAt":${QueryFixtures.T0}}""",
                ),
            )
            val filtSnapBackend = checkNotNull(
                PostgresSnapshotQueryStorage(PostgresFixture.dataSource, filtType.context).binding(filtType),
            ).backend
            val filtSnapSchema = QueryFixtures.schema(filtType, PostgresSnapshotStorageAdapter)
            val filtSnapQuery = AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Percentile(
                        AggregationExpression.Field(QueryField("state.amount")),
                        50.0,
                        "p50",
                        filter = EqualFilter(QueryField("state.status"), "OK"),
                    ),
                ),
            )
            filtSnapBackend.aggregate(QueryAdmission.Trusted.aggregate(filtSnapQuery, filtSnapSchema))
                .toList().single().path("p50").doubleValue().assert().isEqualTo(10.0)

            val (filtDsBackend, filtDsSchema) = setupDataset(
                PostgresFixture.dataSource,
                listOf(
                    Triple("OK", QueryFixtures.T0, BigDecimal("10")),
                    Triple("SKIP", QueryFixtures.T0, BigDecimal("1e400")),
                ),
            )
            val filtDsQuery = AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Percentile(
                        AggregationExpression.Field(QueryField("amount")),
                        50.0,
                        "p50",
                        filter = EqualFilter(QueryField("status"), "OK"),
                    ),
                ),
            )
            filtDsBackend.aggregate(QueryAdmission.Trusted.aggregate(filtDsQuery, filtDsSchema))
                .toList().single().path("p50").doubleValue().assert().isEqualTo(10.0)
        }

    private fun cursorSpy(
        delegate: DataSource,
        fetchSizeObserved: AtomicInteger,
        autoCommitAtExec: AtomicInteger,
        nextCalls: AtomicInteger,
    ): DataSource = Proxy.newProxyInstance(
        DataSource::class.java.classLoader,
        arrayOf(DataSource::class.java),
    ) { _, method, args ->
        val result = method.invoke(delegate, *(args ?: emptyArray()))
        if (method.name == "getConnection" && result is Connection) {
            wrapConnection(result, fetchSizeObserved, autoCommitAtExec, nextCalls)
        } else {
            result
        }
    } as DataSource

    private fun wrapConnection(
        conn: Connection,
        fetchSizeObserved: AtomicInteger,
        autoCommitAtExec: AtomicInteger,
        nextCalls: AtomicInteger,
    ): Connection = Proxy.newProxyInstance(
        Connection::class.java.classLoader,
        arrayOf(Connection::class.java),
    ) { _, method, args ->
        val result = method.invoke(conn, *(args ?: emptyArray()))
        if (method.name == "prepareStatement" && result is PreparedStatement) {
            wrapPrepared(conn, result, fetchSizeObserved, autoCommitAtExec, nextCalls)
        } else {
            result
        }
    } as Connection

    private fun wrapPrepared(
        conn: Connection,
        stmt: PreparedStatement,
        fetchSizeObserved: AtomicInteger,
        autoCommitAtExec: AtomicInteger,
        nextCalls: AtomicInteger,
    ): PreparedStatement = Proxy.newProxyInstance(
        PreparedStatement::class.java.classLoader,
        arrayOf(PreparedStatement::class.java),
    ) { _, method, args ->
        if (method.name == "executeQuery") {
            fetchSizeObserved.set(stmt.fetchSize)
            autoCommitAtExec.set(if (conn.autoCommit) 1 else 0)
        }
        val result = method.invoke(stmt, *(args ?: emptyArray()))
        if (method.name == "executeQuery" && result is ResultSet) {
            Proxy.newProxyInstance(
                ResultSet::class.java.classLoader,
                arrayOf(ResultSet::class.java),
            ) { _, rsMethod, rsArgs ->
                if (rsMethod.name == "next") nextCalls.incrementAndGet()
                rsMethod.invoke(result, *(rsArgs ?: emptyArray()))
            } as ResultSet
        } else {
            result
        }
    } as PreparedStatement
}
