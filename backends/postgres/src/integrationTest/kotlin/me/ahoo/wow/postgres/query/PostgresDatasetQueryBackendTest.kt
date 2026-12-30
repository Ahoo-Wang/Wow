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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.tck.DatasetColumn
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec
import me.ahoo.wow.query.tck.DatasetTable
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.OUT_OF_RANGE_REFUSED
import me.ahoo.wow.query.tck.SnapshotDateBucketCases.Companion.GAP_MID_UNIT
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The dataset TCK on PostgreSQL, plus read-only views, schema validation, timeout and cancellation checks. */
class PostgresDatasetQueryBackendTest : DatasetQueryBackendSpec() {
    override val matrixColumn: String = "postgres"
    override val storesInfiniteTimes: Boolean = true
    override val storesNonFiniteDecimals: Boolean = true

    private val schema: String = "tck_ds_" + UUID.randomUUID().toString().replace("-", "").take(12)

    private fun ensureSchema() {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE SCHEMA IF NOT EXISTS \"$schema\"") }
        }
    }

    private fun localBindings(metadataTtl: Duration = Duration.ofMinutes(1)) =
        PostgresDatasetBindings(
            PostgresFixture.dataSource,
            PostgresDatasetOptions(schema = schema, metadataTtl = metadataTtl)
        )

    private fun localCatalog(
        datasets: QueryDatasets,
        datasetBindings: QueryBindings<QueryDataset> = localBindings(),
    ) = QuerySchemaCatalog(
        storages = QueryBackendStorages(datasetBindings = datasetBindings, datasets = datasets),
        compiler = QueryModelCompiler.of(datasets = datasets),
        datasets = datasets,
    )

    override fun createDatasetBindings(): QueryBindings<QueryDataset> {
        ensureSchema()
        return localBindings()
    }

    override fun createDatasetBindings(metadataTtl: Duration): QueryBindings<QueryDataset> {
        ensureSchema()
        return localBindings(metadataTtl)
    }

    override suspend fun createTable(table: DatasetTable): ObjectNode {
        ensureSchema()
        val qualified = "\"$schema\".\"${table.name}\""
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("DROP TABLE IF EXISTS $qualified CASCADE")
                val columns = table.columns.joinToString(", ") { column ->
                    val unconstrainedDecimal = column.type == DatasetColumn.Type.DECIMAL &&
                        table.rows.any { row -> (row[column.name] as? Double)?.isFinite() == false }
                    "\"${column.name}\" ${column.nativeType(unconstrainedDecimal)}"
                }
                statement.execute("CREATE TABLE $qualified ($columns)")
            }
            if (table.rows.isNotEmpty()) {
                val names = table.columns.joinToString(", ") { "\"${it.name}\"" }
                val placeholders = table.columns.joinToString(", ") { "?" }
                connection.prepareStatement("INSERT INTO $qualified ($names) VALUES ($placeholders)").use { insert ->
                    table.rows.forEach { row ->
                        table.columns.forEachIndexed { index, column ->
                            bind(insert, index + 1, column, row[column.name])
                        }
                        insert.addBatch()
                    }
                    insert.executeBatch()
                }
            }
        }
        return WowJson.mapper.createObjectNode().put("table", "$schema.${table.name}")
    }

    /**
     * Flat SQL tables cannot distinguish an absent field from SQL `NULL` (`AbsentValues.AS_MISSING`), PostgreSQL's
     * `date_trunc` reads Africa/Monrovia's 1972 skipped gap at the post-transition offset, and `float8` raises SQLSTATE
     * `22003` on overflow/underflow (`OUT_OF_RANGE_REFUSED`).
     */
    override val semanticDivergences: Set<String> = setOf(
        "string.exists",
        "string.not-exists",
        "array.is-empty",
        "array.is-null",
        "array.is-not-null",
        "array.exists",
        "array.not-exists",
        // A string array takes no range: one is refused at admission (unsupported-capability).
        "array.between",
        "array.between-elements",
        "array.not-between-elements",
        GAP_MID_UNIT,
        OUT_OF_RANGE_REFUSED,
    )

    @Test
    fun `a dataset backed by a PostgreSQL view reads and aggregates cleanly`(): Unit = runBlocking {
        ensureSchema()
        val viewName = "orders_view"
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE OR REPLACE VIEW \"$schema\".\"$viewName\" AS " +
                        "SELECT id, tenant_id, city, amount FROM \"$schema\".\"orders\" WHERE tenant_id = 't1'",
                )
            }
        }
        val dataset = QueryDataset.of(DatasetName.of(CONTEXT, viewName)) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$schema.$viewName"))
            listOf("id", "tenant_id", "city").forEach { field(it) { types(QueryValueType.STRING) } }
            field("amount") { types(QueryValueType.DECIMAL) }
        }
        val datasets = QueryDatasets(listOf(dataset))
        val pgBindings = localBindings()
        val viewSchema = localCatalog(datasets, pgBindings).schema(QueryModelRef.Dataset(dataset.name))
        val backend = checkNotNull(pgBindings.binding(dataset)).backend
        backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), viewSchema)).toList()
            .assert().hasSize(5)
    }

    @Test
    fun `missing tables and incompatible column types fail closed during schema resolution`(): Unit = runBlocking {
        ensureSchema()
        val missing = QueryDataset.of(DatasetName.of(CONTEXT, "does_not_exist")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$schema.does_not_exist"))
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
        }
        assertThrows<QuerySchemaUnavailableException> {
            localCatalog(QueryDatasets(listOf(missing))).schema(QueryModelRef.Dataset(missing.name))
        }

        val wrongType = QueryDataset.of(DatasetName.of(CONTEXT, "orders_wrong_type")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$schema.orders"))
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
            field("city") { types(QueryValueType.INTEGER) }
        }
        assertThrows<QuerySchemaValidationException> {
            localCatalog(QueryDatasets(listOf(wrongType))).schema(QueryModelRef.Dataset(wrongType.name))
        }
    }

    @Test
    fun `offset window bound is enforced by storage`(): Unit = runBlocking {
        ensureSchema()
        val bounded = PostgresDatasetBindings(
            PostgresFixture.dataSource,
            PostgresDatasetOptions(schema = schema, maxOffsetWindow = 2),
        )
        val datasets = QueryDatasets(listOf(orders.dataset))
        val boundedCatalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = bounded, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val boundedSchema = boundedCatalog.schema(QueryModelRef.Dataset(orders.dataset.name))
        val backend = checkNotNull(bounded.binding(orders.dataset)).backend
        val error = runCatching {
            backend.paged(
                QueryAdmission.Trusted.paged(
                    PagedQuery(MatchAllFilter, pagination = Pagination(2, 2), total = TotalMode.NONE),
                    boundedSchema,
                ),
            )
        }.exceptionOrNull()
        (error as? QueryRequestException)?.violation?.code.assert()
            .describedAs("$error").isEqualTo(QueryErrorCodes.SIZE_OUT_OF_RANGE)
    }

    @Test
    fun `server-side statement timeout fails with StorageTimeoutException and cancellation stops the query`(): Unit =
        runBlocking {
            ensureSchema()
            val slowView = "slow_view"
            PostgresFixture.dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "CREATE OR REPLACE VIEW \"$schema\".\"$slowView\" AS " +
                            "SELECT 'r1'::text AS id, 't1'::text AS tenant_id FROM pg_sleep(5)",
                    )
                }
            }
            val dataset = QueryDataset.of(DatasetName.of(CONTEXT, slowView)) {
                tenant("tenant_id")
                identity("id")
                storage(WowJson.mapper.createObjectNode().put("table", "$schema.$slowView"))
                field("id") { types(QueryValueType.STRING) }
                field("tenant_id") { types(QueryValueType.STRING) }
            }
            val datasets = QueryDatasets(listOf(dataset))
            val pgBindings = localBindings()
            val slowSchema = localCatalog(datasets, pgBindings).schema(QueryModelRef.Dataset(dataset.name))
            val backend = checkNotNull(pgBindings.binding(dataset)).backend

            val timedOut = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), slowSchema)
                .withTimeout(Duration.ofMillis(150))
            assertThrows<StorageTimeoutException> { backend.count(timedOut) }

            val query = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), slowSchema)
            val job = launch(Dispatchers.IO) { backend.count(query) }
            delay(200)
            job.cancel()
            job.join()
            job.isCancelled.assert().isTrue()
        }

    @Test
    fun `float32 range edges and B-tree index seek hold on PostgreSQL`(): Unit = runBlocking {
        // B3: Float32 accepts Float.MIN_VALUE and refuses out-of-range/underflow operands on real PostgreSQL.
        val score = QueryField("score")
        val f32 = target(
            DatasetTable(
                name = "float32_edges",
                columns = listOf(
                    DatasetColumn("id", DatasetColumn.Type.STRING),
                    DatasetColumn("tenant_id", DatasetColumn.Type.STRING),
                    DatasetColumn("score", DatasetColumn.Type.FLOAT32),
                ),
                rows = listOf(
                    mapOf("id" to "r1", "tenant_id" to "t1", "score" to 0.1),
                    mapOf("id" to "r2", "tenant_id" to "t1", "score" to Float.MIN_VALUE.toDouble()),
                    mapOf("id" to "r3", "tenant_id" to "t1", "score" to 0.0),
                ),
            ),
        )
        f32.count(EqualFilter(score, 0.1)).assert().isEqualTo(1L)
        f32.count(EqualFilter(score, 0.100000001)).assert().isEqualTo(1L)
        f32.count(EqualFilter(score, Float.MIN_VALUE)).assert().isEqualTo(1L)
        f32.count(EqualFilter(score, 0.0)).assert().isEqualTo(1L)
        assertThrows<QuerySchemaValidationException> { f32.count(EqualFilter(score, 1e39)) }
        assertThrows<QuerySchemaValidationException> { f32.count(EqualFilter(score, BigDecimal("1e-50"))) }

        // Verify PostgreSQL can use a B-tree index on a real (float4) column when binding ::float4 operands.
        PostgresFixture.dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                conn.createStatement().use { st ->
                    st.execute("CREATE INDEX idx_float32_edges_score ON \"$schema\".\"float32_edges\" (score)")
                    st.execute("SET LOCAL enable_seqscan = off")
                }
                conn.prepareStatement(
                    "EXPLAIN SELECT id FROM \"$schema\".\"float32_edges\" WHERE score = ?::float4",
                ).use { ps ->
                    ps.setDouble(1, 0.1f.toDouble())
                    ps.executeQuery().use { rs ->
                        val plan = buildString { while (rs.next()) appendLine(rs.getString(1)) }
                        plan.assert().contains("Index")
                    }
                }
            } finally {
                conn.rollback()
                conn.autoCommit = true
            }
        }
    }

    @Test
    fun `empty arrays follow AbsentValues AS_MISSING contract on PostgreSQL`(): Unit = runBlocking {
        // B5: AS_MISSING treats both SQL NULL and empty text[] arrays identically as absent.
        val tags = QueryField("tags")
        val arrays = target(
            DatasetTable(
                name = "empty_arrays_as_missing",
                columns = listOf(
                    DatasetColumn("id", DatasetColumn.Type.STRING),
                    DatasetColumn("tenant_id", DatasetColumn.Type.STRING),
                    DatasetColumn("tags", DatasetColumn.Type.STRING_ARRAY, nullable = true),
                ),
                rows = listOf(
                    mapOf("id" to "a1", "tenant_id" to "t1", "tags" to listOf("vip")),
                    mapOf("id" to "a2", "tenant_id" to "t1", "tags" to emptyList<String>()),
                    mapOf("id" to "a3", "tenant_id" to "t1", "tags" to null),
                ),
            ),
        )
        arrays.list(ListQuery(ExistsFilter(tags))).map { it.path("id").stringValue() }
            .assert().containsExactly("a1")
        arrays.list(ListQuery(IsNotNullFilter(tags))).map { it.path("id").stringValue() }
            .assert().containsExactly("a1")
        arrays.list(ListQuery(NotExistsFilter(tags))).map { it.path("id").stringValue() }
            .assert().containsExactlyInAnyOrder("a2", "a3")
        arrays.list(ListQuery(IsNullFilter(tags))).map { it.path("id").stringValue() }
            .assert().containsExactlyInAnyOrder("a2", "a3")
        arrays.list(ListQuery(IsEmptyFilter(tags))).map { it.path("id").stringValue() }
            .assert().containsExactlyInAnyOrder("a2", "a3")
    }

    @Test
    fun `stale dataset metadata is invalidated immediately after DDL drift before TTL expires`(): Unit = runBlocking {
        ensureSchema()
        val tableName = "ddl_drift_table"
        val qualified = "\"$schema\".\"$tableName\""
        PostgresFixture.dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute("DROP TABLE IF EXISTS $qualified")
                st.execute("CREATE TABLE $qualified (id text NOT NULL, tenant_id text NOT NULL, note text NOT NULL)")
                st.execute("INSERT INTO $qualified VALUES ('r1', 't1', 'ok')")
            }
        }
        val dataset = QueryDataset.of(DatasetName.of(CONTEXT, tableName)) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$schema.$tableName"))
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
            field("note") { types(QueryValueType.STRING) }
        }
        val pgBindings = localBindings(metadataTtl = Duration.ofMinutes(10))
        val datasets = QueryDatasets(listOf(dataset))
        val binding = checkNotNull(pgBindings.binding(dataset))
        val adapter = binding.storage
        val backend = binding.backend
        val initialSchema = localCatalog(datasets, pgBindings).schema(QueryModelRef.Dataset(dataset.name))
        backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), initialSchema))
            .count.assert().isEqualTo(1L)

        // Drop the table while the 10-minute metadata TTL is still fresh; the query fails and invalidates metadata.
        PostgresFixture.dataSource.connection.use { conn ->
            conn.createStatement().use { st -> st.execute("DROP TABLE $qualified") }
        }
        assertThrows<QuerySchemaUnavailableException> {
            backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), initialSchema))
        }
        // Subsequent schema resolution immediately observes the dropped table instead of stale cached metadata.
        assertThrows<QuerySchemaUnavailableException> {
            adapter.facts(initialSchema.definition)
        }
    }

    @Test
    fun `clickhouse-style decimal text cursor payload is refused as invalid cursor on PostgreSQL`(): Unit =
        runBlocking {
            val byAmount = listOf(Sort(QueryField("amount"), Sort.Direction.ASC))
            val first = orders.backend.cursor(
                QueryAdmission.Trusted.cursor(
                    CursorQuery(MatchAllFilter, sort = byAmount, size = 1),
                    orders.schema,
                ),
            )
            val bytes = java.util.Base64.getUrlDecoder().decode(checkNotNull(first.nextCursor))
            val header = bytes.copyOf(17)
            val array = WowJson.mapper.readTree(bytes.copyOfRange(17, bytes.size))
                as tools.jackson.databind.node.ArrayNode
            // Replace numeric slot 0 with a numeric string (valid on ClickHouse JSON codec, refused by PG EXACT codec).
            array.set(0, "123.45")
            val forged = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(header + WowJson.mapper.writeValueAsBytes(array))
            assertThrows<QueryRequestException> {
                orders.backend.cursor(
                    QueryAdmission.Trusted.cursor(
                        CursorQuery(MatchAllFilter, sort = byAmount, size = 1, cursor = forged),
                        orders.schema,
                    ),
                )
            }.violation.assert().isEqualTo(me.ahoo.wow.query.schema.QueryViolation.InvalidCursor)
        }

    @Test
    fun `NUL text and out-of-range float cursor positions are refused as invalid cursor on PostgreSQL`(): Unit =
        runBlocking {
            val byId = listOf(Sort(QueryField(ID), Sort.Direction.ASC))
            val idToken = orders.backend.cursor(
                QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = byId, size = 1), orders.schema),
            ).nextCursor!!
            val idBytes = java.util.Base64.getUrlDecoder().decode(idToken)
            val idArr = WowJson.mapper.readTree(idBytes.copyOfRange(17, idBytes.size))
                as tools.jackson.databind.node.ArrayNode
            idArr.set(0, "a\u0000b")
            val nulCursor = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(idBytes.copyOf(17) + WowJson.mapper.writeValueAsBytes(idArr))
            assertThrows<QueryRequestException> {
                orders.backend.cursor(
                    QueryAdmission.Trusted.cursor(
                        CursorQuery(MatchAllFilter, sort = byId, size = 1, cursor = nulCursor),
                        orders.schema,
                    ),
                )
            }.violation.assert().isEqualTo(me.ahoo.wow.query.schema.QueryViolation.InvalidCursor)

            val floats = target(
                DatasetTable(
                    name = "pg_float_cursor",
                    columns = listOf(
                        DatasetColumn(ID, DatasetColumn.Type.STRING),
                        DatasetColumn("tenant_id", DatasetColumn.Type.STRING),
                        DatasetColumn("score", DatasetColumn.Type.FLOAT),
                    ),
                    rows = listOf(
                        mapOf(ID to "f1", "tenant_id" to "t1", "score" to 1.5),
                        mapOf(ID to "f2", "tenant_id" to "t1", "score" to 2.5),
                    ),
                ),
            )
            val byScore = listOf(Sort(QueryField("score"), Sort.Direction.ASC))
            val scoreToken = floats.backend.cursor(
                QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = byScore, size = 1), floats.schema),
            ).nextCursor!!
            val scoreBytes = java.util.Base64.getUrlDecoder().decode(scoreToken)
            val scoreArr = WowJson.mapper.readTree(scoreBytes.copyOfRange(17, scoreBytes.size))
                as tools.jackson.databind.node.ArrayNode
            scoreArr.set(0, BigDecimal("1e400"))
            val overflowCursor = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(scoreBytes.copyOf(17) + WowJson.mapper.writeValueAsBytes(scoreArr))
            assertThrows<QueryRequestException> {
                floats.backend.cursor(
                    QueryAdmission.Trusted.cursor(
                        CursorQuery(MatchAllFilter, sort = byScore, size = 1, cursor = overflowCursor),
                        floats.schema,
                    ),
                )
            }.violation.assert().isEqualTo(me.ahoo.wow.query.schema.QueryViolation.InvalidCursor)
        }

    @Test
    @Suppress("LongMethod")
    fun `epoch seconds stored in an integer column support date grouping and date diff without int4 overflow`(): Unit =
        runBlocking {
            ensureSchema()
            val tableName = "epoch_int_seconds"
            PostgresFixture.dataSource.connection.use { connection ->
                connection.createStatement().use { st ->
                    st.execute(
                        """
                        CREATE TABLE "$schema"."$tableName" (
                            id text NOT NULL,
                            tenant_id text NOT NULL,
                            created_sec integer NOT NULL,
                            updated_sec integer NOT NULL
                        )
                        """.trimIndent(),
                    )
                    st.execute(
                        """
                        INSERT INTO "$schema"."$tableName" VALUES
                        ('e1', 't1', 1700000000, 1700086400),
                        ('e2', 't1', 1700003600, 1700172800)
                        """.trimIndent(),
                    )
                }
            }
            val dataset = QueryDataset.of(DatasetName.of(CONTEXT, tableName)) {
                tenant("tenant_id")
                identity("id")
                storage(WowJson.mapper.createObjectNode().put("table", "$schema.$tableName"))
                field("id") { types(QueryValueType.STRING) }
                field("tenant_id") { types(QueryValueType.STRING) }
                field("created_sec") {
                    types(QueryValueType.INTEGER)
                    semantic(Temporal.Epoch(TimeUnit.SECONDS))
                }
                field("updated_sec") {
                    types(QueryValueType.INTEGER)
                    semantic(Temporal.Epoch(TimeUnit.SECONDS))
                }
            }
            val datasets = QueryDatasets(listOf(dataset))
            val pgBindings = localBindings()
            val dsSchema = localCatalog(datasets, pgBindings).schema(QueryModelRef.Dataset(dataset.name))
            val backend = checkNotNull(pgBindings.binding(dataset)).backend
            val grouped = backend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        filter = MatchAllFilter,
                        groupBy = listOf(
                            AggregationGroup.DateHistogram.of(
                                QueryField("created_sec"),
                                "day",
                                AggregationDateUnit.DAY,
                            ),
                        ),
                        metrics = listOf(
                            AggregationMetric.Count.of("cnt"),
                            AggregationMetric.Numeric.of(
                                AggregationFunction.SUM,
                                AggregationExpression.DateDiff(
                                    QueryField("created_sec"),
                                    QueryField("updated_sec"),
                                    DateDiffUnit.HOUR,
                                ),
                                "total_hours",
                            ),
                        ),
                    ),
                    dsSchema,
                ),
            ).toList()
            grouped.assert().hasSize(1)
            grouped.single()["cnt"].asInt().assert().isEqualTo(2)
            grouped.single()["total_hours"].asDouble().assert().isEqualTo(71.0)
        }

    private fun DatasetColumn.nativeType(unconstrainedDecimal: Boolean = false): String {
        val base = when (type) {
            DatasetColumn.Type.STRING -> "text"
            DatasetColumn.Type.INTEGER -> "bigint"
            DatasetColumn.Type.FLOAT -> "double precision"
            DatasetColumn.Type.FLOAT32 -> "real"
            DatasetColumn.Type.DECIMAL -> if (unconstrainedDecimal) "numeric" else "numeric(18, 2)"
            DatasetColumn.Type.BOOLEAN -> "boolean"
            DatasetColumn.Type.DATE -> "timestamptz"
            DatasetColumn.Type.STRING_ARRAY -> "text[]"
        }
        return if (nullable) base else "$base NOT NULL"
    }

    private fun bind(
        statement: java.sql.PreparedStatement,
        index: Int,
        column: DatasetColumn,
        value: Any?,
    ) {
        if (value == null) {
            statement.setNull(index, sqlTypeOf(column.type))
            return
        }
        when (value) {
            is String -> statement.setString(index, value)
            is Boolean -> statement.setBoolean(index, value)
            is Long -> statement.setLong(index, value)
            is Int -> statement.setLong(index, value.toLong())
            is Double -> statement.setDouble(index, value)
            is Float -> statement.setDouble(index, value.toDouble())
            is BigDecimal -> statement.setBigDecimal(index, value)
            Instant.MAX -> statement.setObject(index, OffsetDateTime.MAX)
            Instant.MIN -> statement.setObject(index, OffsetDateTime.MIN)
            is Instant -> statement.setObject(index, OffsetDateTime.ofInstant(value, ZoneOffset.UTC))
            is List<*> -> statement.setArray(
                index,
                statement.connection.createArrayOf("text", value.toTypedArray()),
            )
            else -> error("Unsupported TCK value [$value].")
        }
    }

    private fun sqlTypeOf(type: DatasetColumn.Type): Int = when (type) {
        DatasetColumn.Type.STRING -> Types.VARCHAR
        DatasetColumn.Type.INTEGER -> Types.BIGINT
        DatasetColumn.Type.FLOAT -> Types.DOUBLE
        DatasetColumn.Type.FLOAT32 -> Types.REAL
        DatasetColumn.Type.DECIMAL -> Types.NUMERIC
        DatasetColumn.Type.BOOLEAN -> Types.BOOLEAN
        DatasetColumn.Type.DATE -> Types.TIMESTAMP_WITH_TIMEZONE
        DatasetColumn.Type.STRING_ARRAY -> Types.ARRAY
    }
}
