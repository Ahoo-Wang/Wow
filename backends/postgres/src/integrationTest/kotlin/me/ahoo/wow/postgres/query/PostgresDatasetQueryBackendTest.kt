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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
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

/** The dataset TCK on PostgreSQL, plus read-only views, schema validation, timeout and cancellation checks. */
class PostgresDatasetQueryBackendTest : DatasetQueryBackendSpec() {
    override val matrixColumn: String = "postgres"
    override val storesInfiniteTimes: Boolean = true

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
                    "\"${column.name}\" ${column.nativeType()}"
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
        val dataset = QueryDataset.of(AggregateType(CONTEXT, viewName)) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$schema.$viewName"))
            listOf("id", "tenant_id", "city").forEach { field(it) { types(QueryValueType.STRING) } }
            field("amount") { types(QueryValueType.DECIMAL) }
        }
        val datasets = QueryDatasets(listOf(dataset))
        val pgBindings = localBindings()
        val viewSchema = localCatalog(datasets, pgBindings).schema(dataset.name, QueryModel.DATASET)
        val backend = checkNotNull(pgBindings.binding(dataset)).backend
        backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), viewSchema)).toList()
            .assert().hasSize(5)
    }

    @Test
    fun `missing tables and incompatible column types fail closed during schema resolution`(): Unit = runBlocking {
        ensureSchema()
        val missing = QueryDataset.of(AggregateType(CONTEXT, "does_not_exist")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$schema.does_not_exist"))
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
        }
        assertThrows<QuerySchemaUnavailableException> {
            localCatalog(QueryDatasets(listOf(missing))).schema(missing.name, QueryModel.DATASET)
        }

        val wrongType = QueryDataset.of(AggregateType(CONTEXT, "orders_wrong_type")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$schema.orders"))
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
            field("city") { types(QueryValueType.INTEGER) }
        }
        assertThrows<QuerySchemaValidationException> {
            localCatalog(QueryDatasets(listOf(wrongType))).schema(wrongType.name, QueryModel.DATASET)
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
        val boundedSchema = boundedCatalog.schema(orders.dataset.name, QueryModel.DATASET)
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
            val dataset = QueryDataset.of(AggregateType(CONTEXT, slowView)) {
                tenant("tenant_id")
                identity("id")
                storage(WowJson.mapper.createObjectNode().put("table", "$schema.$slowView"))
                field("id") { types(QueryValueType.STRING) }
                field("tenant_id") { types(QueryValueType.STRING) }
            }
            val datasets = QueryDatasets(listOf(dataset))
            val pgBindings = localBindings()
            val slowSchema = localCatalog(datasets, pgBindings).schema(dataset.name, QueryModel.DATASET)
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

    private fun DatasetColumn.nativeType(): String {
        val base = when (type) {
            DatasetColumn.Type.STRING -> "text"
            DatasetColumn.Type.INTEGER -> "bigint"
            DatasetColumn.Type.FLOAT -> "double precision"
            DatasetColumn.Type.FLOAT32 -> "real"
            DatasetColumn.Type.DECIMAL -> "numeric(18, 2)"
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
