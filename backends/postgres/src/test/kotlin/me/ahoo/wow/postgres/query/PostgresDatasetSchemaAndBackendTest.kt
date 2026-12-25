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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NOT_NULL
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NULLABLE
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import java.sql.Array as SqlArray
import java.sql.Date as SqlDate

class PostgresDatasetSchemaAndBackendTest {
    private fun dataset(block: QueryDatasetBuilder.() -> Unit): QueryDataset =
        QueryDataset.of(AggregateType("shop", "sample")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "public.sample"))
            field("id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("tenant_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            block()
        }

    private suspend fun compile(ds: QueryDataset, table: PostgresDatasetTable) =
        QueryModelCompiler.of(datasets = QueryDatasets(listOf(ds))).compile(
            QuerySchemaContext(ds.name, QueryModel.DATASET),
            PostgresDatasetSchemaAdapter(ds, PostgresDatasetTableMetadata(Duration.ofMinutes(1)) { table }),
        ).schema()

    @Test
    @Suppress("LongMethod")
    fun `schema adapter rejects missing columns, unsupported types, mismatched kinds, nullability, and key violations`() =
        runBlocking {
            val baseColumns = listOf(
                PostgresDatasetColumn("id", "text", NOT_NULL),
                PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
            )
            // Missing column
            assertThrows<QuerySchemaValidationException> {
                compile(
                    dataset { field("extra") { types(QueryValueType.STRING) } },
                    PostgresDatasetTable("public", "sample", baseColumns)
                )
            }
            // Unsupported PostgreSQL type (jsonb / bytea)
            assertThrows<QuerySchemaValidationException> {
                compile(
                    dataset { field("raw") { types(QueryValueType.STRING) } },
                    PostgresDatasetTable(
                        "public",
                        "sample",
                        baseColumns + PostgresDatasetColumn("raw", "bytea", NOT_NULL)
                    ),
                )
            }
            // Scalar column declared as ARRAY
            assertThrows<QuerySchemaValidationException> {
                compile(
                    dataset {
                        field("name") {
                            kind(QueryValueKind.ARRAY)
                            items { types(QueryValueType.STRING) }
                        }
                    },
                    PostgresDatasetTable(
                        "public",
                        "sample",
                        baseColumns + PostgresDatasetColumn("name", "text", NOT_NULL)
                    ),
                )
            }
            // Array column declared with non-string items
            assertThrows<QuerySchemaValidationException> {
                compile(
                    dataset {
                        field("nums") {
                            kind(QueryValueKind.ARRAY)
                            items { types(QueryValueType.INTEGER) }
                        }
                    },
                    PostgresDatasetTable(
                        "public",
                        "sample",
                        baseColumns + PostgresDatasetColumn("nums", "_text", NULLABLE)
                    ),
                )
            }
            // Temporal column missing TEMPORAL_DATE semantic
            assertThrows<QuerySchemaValidationException> {
                compile(
                    dataset { field("created_at") { types(QueryValueType.STRING) } },
                    PostgresDatasetTable(
                        "public",
                        "sample",
                        baseColumns + PostgresDatasetColumn("created_at", "timestamptz", NOT_NULL)
                    ),
                )
            }
            // Nullable column declared non-null
            assertThrows<QuerySchemaValidationException> {
                compile(
                    dataset {
                        field("city") {
                            types(QueryValueType.STRING)
                            nullable(false)
                        }
                    },
                    PostgresDatasetTable(
                        "public",
                        "sample",
                        baseColumns + PostgresDatasetColumn("city", "text", NULLABLE),
                    ),
                )
            }
            // Nullable array column declared non-null is refused; NOT NULL array column declared non-null is accepted.
            val nonNullArray = dataset {
                field("tags") {
                    kind(QueryValueKind.ARRAY)
                    nullable(false)
                    items { types(QueryValueType.STRING) }
                }
            }
            assertThrows<QuerySchemaValidationException> {
                compile(
                    nonNullArray,
                    PostgresDatasetTable(
                        "public",
                        "sample",
                        baseColumns + PostgresDatasetColumn("tags", "_text", NULLABLE),
                    ),
                )
            }.message.assert().contains("non-null", "nullable")
            compile(
                nonNullArray,
                PostgresDatasetTable(
                    "public",
                    "sample",
                    baseColumns + PostgresDatasetColumn("tags", "_text", NOT_NULL),
                ),
            ).field(QueryField("tags")).assert().isNotNull()
            // Nullable key column
            assertThrows<QuerySchemaValidationException> {
                compile(
                    QueryDataset.of(AggregateType("shop", "nullable_key")) {
                        tenant("tenant_id")
                        identity("id")
                        storage(WowJson.mapper.createObjectNode().put("table", "public.sample"))
                        field("id") {
                            types(QueryValueType.STRING)
                            nullable(true)
                        }
                        field("tenant_id") {
                            types(QueryValueType.STRING)
                            nullable(false)
                        }
                    },
                    PostgresDatasetTable(
                        "public",
                        "sample",
                        listOf(
                            PostgresDatasetColumn("id", "text", NULLABLE),
                            PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
                        ),
                    ),
                )
            }
            // Nested field rejected
            assertThrows<QuerySchemaValidationException> {
                compile(
                    dataset { field("nested.city") { types(QueryValueType.STRING) } },
                    PostgresDatasetTable("public", "sample", baseColumns),
                )
            }
            // CancellationException propagates; other exceptions become QuerySchemaUnavailableException
            val ds = dataset {}
            val cancellingAdapter = PostgresDatasetSchemaAdapter(
                ds,
                PostgresDatasetTableMetadata(Duration.ofMinutes(1)) { throw CancellationException("cancelled") },
            )
            assertThrows<CancellationException> {
                QueryModelCompiler.of(datasets = QueryDatasets(listOf(ds)))
                    .compile(QuerySchemaContext(ds.name, QueryModel.DATASET), cancellingAdapter).schema()
            }
            val failingAdapter = PostgresDatasetSchemaAdapter(
                ds,
                PostgresDatasetTableMetadata(Duration.ofMinutes(1)) { throw IllegalStateException("db down") },
            )
            assertThrows<QuerySchemaUnavailableException> {
                QueryModelCompiler.of(datasets = QueryDatasets(listOf(ds)))
                    .compile(QuerySchemaContext(ds.name, QueryModel.DATASET), failingAdapter).schema()
            }
            Unit
        }

    @Test
    @Suppress("LongMethod")
    fun `backend converts all PostgreSQL value types, handles empty projections, limit 0, cursor errors and missing tables`() =
        runBlocking {
            val table = PostgresDatasetTable(
                schema = "public",
                name = "all_types",
                columns = listOf(
                    PostgresDatasetColumn("id", "uuid", NOT_NULL),
                    PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
                    PostgresDatasetColumn("day", "date", NULLABLE),
                    PostgresDatasetColumn("local_ts", "timestamp", NULLABLE),
                    PostgresDatasetColumn("utc_ts", "timestamptz", NULLABLE),
                    PostgresDatasetColumn("ratio", "float4", NULLABLE),
                    PostgresDatasetColumn("tags", "_text", NULLABLE),
                ),
            )
            val ds = QueryDataset.of(AggregateType("shop", "all_types")) {
                tenant("tenant_id")
                identity("id")
                storage(WowJson.mapper.createObjectNode().put("table", "public.all_types"))
                field("id") {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
                field("tenant_id") {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
                listOf("day", "local_ts", "utc_ts").forEach {
                    field(it) {
                        types(QueryValueType.STRING)
                        semantic(me.ahoo.wow.query.schema.Temporal.Date)
                        nullable(true)
                    }
                }
                field("ratio") {
                    types(QueryValueType.DECIMAL)
                    nullable(true)
                }
                field("tags") {
                    kind(QueryValueKind.ARRAY)
                    nullable(true)
                    items {
                        types(QueryValueType.STRING)
                        nullable(false)
                    }
                }
            }
            val compiled = compile(ds, table)
            val sqlArray = mockk<SqlArray>(relaxed = true) {
                every { array } returns arrayOf("x", "y")
            }
            val uuid = UUID.randomUUID()
            val rs = mockk<ResultSet>(relaxed = true)
            var nextCalled = false
            every { rs.next() } answers {
                if (!nextCalled) {
                    nextCalled = true
                    true
                } else {
                    false
                }
            }
            every { rs.getObject("id") } returns uuid
            every { rs.getObject("tenant_id") } returns "t1"
            every { rs.getObject("day", LocalDate::class.java) } returns LocalDate.of(2025, 1, 2)
            every { rs.getObject("local_ts", LocalDateTime::class.java) } returns LocalDateTime.of(2025, 1, 2, 3, 4, 5)
            every { rs.getObject("utc_ts", OffsetDateTime::class.java) } returns
                OffsetDateTime.ofInstant(Instant.parse("2025-01-02T03:04:05Z"), ZoneOffset.UTC)
            every { rs.getObject("ratio") } returns 1.5f
            every { rs.getObject("tags") } returns sqlArray

            val prepared = mockk<PreparedStatement>(relaxed = true) {
                every { execute() } returns false
                every { moreResults } returns true
                every { resultSet } returns rs
                every { executeQuery() } returns rs
            }
            val connection = mockk<Connection>(relaxed = true) {
                every { autoCommit } returns true
                every { prepareStatement(any()) } returns prepared
            }
            val dataSource = mockk<DataSource>(relaxed = true) {
                every { getConnection() } returns connection
            }
            val backend = PostgresDatasetQueryBackend(
                ds,
                PostgresDatasetStorage("public", "all_types"),
                dataSource,
                PostgresDatasetOptions(),
                PostgresDatasetTableMetadata(Duration.ofMinutes(1)) { table },
                Dispatchers.Unconfined,
            )
            backend.toString().assert().contains("shop.all_types")

            // Full row read across UUID, LocalDate, LocalDateTime, OffsetDateTime, Float, and SqlArray.
            val page = backend.page(
                QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), compiled),
                PageWindow.Offset(0, 10, withTotal = false),
            )
            page.rows.assert().hasSize(1)
            page.rows.single().path("id").stringValue().assert().isEqualTo(uuid.toString())
            page.rows.single().path("day").stringValue().assert().isEqualTo("2025-01-02T00:00:00Z")
            page.rows.single().path("local_ts").stringValue().assert().isEqualTo("2025-01-02T03:04:05Z")
            page.rows.single().path("utc_ts").stringValue().assert().isEqualTo("2025-01-02T03:04:05Z")
            page.rows.single().path("ratio").doubleValue().assert().isEqualTo(1.5)
            page.rows.single().path("tags").toList().map { it.stringValue() }.assert().containsExactly("x", "y")

            // Limit 0 offset page without total returns empty without running row query.
            val emptyPage = backend.page(
                QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), compiled),
                PageWindow.Offset(0, 0, withTotal = false),
            )
            emptyPage.rows.assert().isEmpty()
            emptyPage.total.assert().isNull()

            // Empty projection (all columns excluded) still selects a placeholder column.
            nextCalled = false
            val excluded = Projection(exclude = table.columns.keys.map(::QueryField))
            val blankPage = backend.page(
                QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, projection = excluded), compiled),
                PageWindow.Offset(0, 1, withTotal = false),
            )
            blankPage.rows.single().size().assert().isEqualTo(0)

            // Invalid keyset cursor size and null cursor position value.
            val cursorQuery = QueryAdmission.Trusted.cursor(
                me.ahoo.wow.api.query.CursorQuery(MatchAllFilter, size = 2),
                compiled,
            )
            assertThrows<QueryExecutionException> {
                backend.page(cursorQuery, PageWindow.Keyset(CursorPosition(listOf("only-one")), 2))
            }
            assertThrows<QueryExecutionException> {
                backend.page(cursorQuery, PageWindow.Keyset(CursorPosition(listOf(null, "t1")), 2))
            }

            // Invalid temporal cursor position (number instead of ISO string).
            val temporalTable = PostgresDatasetTable(
                "public",
                "temporal_key",
                listOf(
                    PostgresDatasetColumn("id", "text", NOT_NULL),
                    PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
                    PostgresDatasetColumn("utc_ts", "timestamptz", NOT_NULL),
                ),
            )
            val temporalDs = QueryDataset.of(AggregateType("shop", "temporal_key")) {
                tenant("tenant_id")
                identity("id")
                storage(WowJson.mapper.createObjectNode().put("table", "public.temporal_key"))
                field("id") {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
                field("tenant_id") {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
                field("utc_ts") {
                    types(QueryValueType.STRING)
                    semantic(me.ahoo.wow.query.schema.Temporal.Date)
                    nullable(false)
                }
            }
            val temporalSchema = compile(temporalDs, temporalTable)
            val temporalBackend = PostgresDatasetQueryBackend(
                temporalDs,
                PostgresDatasetStorage("public", "temporal_key"),
                dataSource,
                PostgresDatasetOptions(),
                PostgresDatasetTableMetadata(Duration.ofMinutes(1)) { temporalTable },
                Dispatchers.Unconfined,
            )
            val temporalCursor = QueryAdmission.Trusted.cursor(
                me.ahoo.wow.api.query.CursorQuery(
                    MatchAllFilter,
                    sort = listOf(
                        me.ahoo.wow.api.query.Sort(QueryField("utc_ts"), me.ahoo.wow.api.query.Sort.Direction.ASC)
                    ),
                    size = 2,
                ),
                temporalSchema,
            )
            assertThrows<QueryRequestException> {
                temporalBackend.page(temporalCursor, PageWindow.Keyset(CursorPosition(listOf(123L, "t1", "id1")), 2))
            }

            // UNDEFINED_TABLE SQLSTATE translates to QuerySchemaUnavailableException.
            every { prepared.execute() } throws SQLException("relation missing", PostgresQueryBackend.UNDEFINED_TABLE)
            every { prepared.executeQuery() } throws SQLException("relation missing", PostgresQueryBackend.UNDEFINED_TABLE)
            assertThrows<QuerySchemaUnavailableException> {
                backend.count(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), compiled))
            }

            // Direct conversion helpers for remaining JDBC temporal/numeric types.
            with(PostgresDatasetQueryBackend) {
                Instant.EPOCH.toJsonNode().stringValue().assert().isEqualTo("1970-01-01T00:00:00Z")
                Timestamp.from(Instant.EPOCH).toJsonNode().stringValue().assert().isEqualTo("1970-01-01T00:00:00Z")
                SqlDate.valueOf(LocalDate.of(2025, 1, 1)).toJsonNode().stringValue()
                    .assert().isEqualTo("2025-01-01T00:00:00Z")
                LocalDate.of(2025, 1, 1).toJsonNode().stringValue().assert().isEqualTo("2025-01-01T00:00:00Z")
                LocalDateTime.of(2025, 1, 1, 0, 0).toJsonNode().stringValue()
                    .assert().isEqualTo("2025-01-01T00:00:00Z")
                BigDecimal("12.34").toJsonNode().decimalValue().assert().isEqualByComparingTo(BigDecimal("12.34"))
                OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC).toJsonNode().stringValue()
                    .assert().isEqualTo("1970-01-01T00:00:00Z")
                val emptySqlArray = mockk<SqlArray>(relaxed = true) { every { array } returns "not-an-array" }
                emptySqlArray.toJsonNode().isArray.assert().isTrue()
                assertThrows<QueryExecutionException> { Any().toJsonNode() }

                // readColumn null branches for date/timestamptz/timestamp.
                val nullRs = mockk<ResultSet>(relaxed = true) {
                    every { getObject("day", LocalDate::class.java) } returns null
                    every { getObject("utc_ts", OffsetDateTime::class.java) } returns null
                    every { getObject("local_ts", LocalDateTime::class.java) } returns null
                    every { getObject("p_ts", OffsetDateTime::class.java) } returns
                        OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC)
                    every { getObject("p_null") } returns null
                    every { getObject("p_str") } returns "abc"
                    every { getObject("p_bool") } returns true
                    every { getObject("p_dec") } returns BigDecimal("2.5")
                    every { getObject("p_uuid") } returns uuid
                    every { getObject("p_int") } returns 7
                    every { getObject("p_dbl") } returns 3.25
                    every { getObject("p_flt") } returns 0.1f
                    every { getObject("p_nan") } returns Double.NaN
                    every { getObject("p_inf") } returns Float.POSITIVE_INFINITY
                    every { getObject("p_bad") } returns Any()
                }
                readColumn(nullRs, PostgresDatasetColumn("day", "date", NULLABLE)).isNull.assert().isTrue()
                readColumn(nullRs, PostgresDatasetColumn("utc_ts", "timestamptz", NULLABLE)).isNull.assert().isTrue()
                readColumn(nullRs, PostgresDatasetColumn("local_ts", "timestamp", NULLABLE)).isNull.assert().isTrue()

                // readPosition covers temporal, null, string, boolean, decimal, uuid, int, double, float, and error.
                readPosition(nullRs, "p_ts", PostgresDatasetColumn("utc_ts", "timestamptz", NOT_NULL))
                    .assert().isEqualTo("1970-01-01T00:00:00Z")
                val textCol = PostgresDatasetColumn("k", "text", NULLABLE)
                readPosition(nullRs, "p_null", textCol).assert().isNull()
                readPosition(nullRs, "p_str", textCol).assert().isEqualTo("abc")
                readPosition(nullRs, "p_bool", textCol).assert().isEqualTo(true)
                readPosition(nullRs, "p_dec", textCol).assert().isEqualTo(BigDecimal("2.5"))
                readPosition(nullRs, "p_uuid", textCol).assert().isEqualTo(uuid.toString())
                readPosition(nullRs, "p_int", textCol).assert().isEqualTo(BigDecimal.valueOf(7L))
                readPosition(nullRs, "p_dbl", textCol).assert().isEqualTo(BigDecimal.valueOf(3.25))
                readPosition(nullRs, "p_flt", textCol).assert().isEqualTo(BigDecimal("0.10000000149011612"))
                assertThrows<QueryExecutionException> { readPosition(nullRs, "p_bad", textCol) }
                listOf("p_nan", "p_inf").forEach { alias ->
                    assertThrows<QueryExecutionException> { readPosition(nullRs, alias, textCol) }
                        .message.assert().isEqualTo("Query result [k] must be finite.")
                }
            }
            Unit
        }

    @Test
    fun `readPosition maps infinite OffsetDateTime values to infinity and -infinity`() {
        val tsCol = PostgresDatasetColumn("utc_ts", "timestamptz", NULLABLE)
        val rs = mockk<ResultSet>(relaxed = true) {
            every { getObject("p_max", OffsetDateTime::class.java) } returns OffsetDateTime.MAX
            every { getObject("p_min", OffsetDateTime::class.java) } returns OffsetDateTime.MIN
            every { getObject("p_null", OffsetDateTime::class.java) } returns null
            every { getObject("p_ts", OffsetDateTime::class.java) } returns
                OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC)
            every { getObject("p_bc", OffsetDateTime::class.java) } returns
                OffsetDateTime.of(-4713, 12, 1, 0, 0, 0, 0, ZoneOffset.UTC)
        }
        PostgresDatasetQueryBackend.readPosition(rs, "p_max", tsCol).assert().isEqualTo("infinity")
        PostgresDatasetQueryBackend.readPosition(rs, "p_min", tsCol).assert().isEqualTo("-infinity")
        PostgresDatasetQueryBackend.readPosition(rs, "p_null", tsCol).assert().isNull()
        PostgresDatasetQueryBackend.readPosition(rs, "p_ts", tsCol).assert().isEqualTo("1970-01-01T00:00:00Z")
        assertThrows<QueryExecutionException> {
            PostgresDatasetQueryBackend.readPosition(rs, "p_bc", tsCol)
        }.message.assert().isEqualTo("Query result [utc_ts] is before the earliest timestamp the driver can bind.")
    }

    @Test
    fun `temporal cursor positions bind infinity, -infinity and reject malformed tokens`() = runBlocking {
        val boundObjects = mutableListOf<Any?>()
        val (backend, cursor) = temporalCursorFixture(boundObjects)
        val finite = Instant.parse("2025-01-01T00:00:00Z")
        mapOf(
            "infinity" to OffsetDateTime.MAX,
            "-infinity" to OffsetDateTime.MIN,
            finite.toString() to OffsetDateTime.ofInstant(finite, ZoneOffset.UTC),
            SqlParameter.TimestampTz.EARLIEST.toString() to
                OffsetDateTime.ofInstant(SqlParameter.TimestampTz.EARLIEST, ZoneOffset.UTC),
            SqlParameter.TimestampTz.LATEST.toString() to
                OffsetDateTime.ofInstant(SqlParameter.TimestampTz.LATEST, ZoneOffset.UTC),
            "+294276-12-31T23:59:59.999999999Z" to
                OffsetDateTime.ofInstant(SqlParameter.TimestampTz.LATEST, ZoneOffset.UTC),
        ).forEach { (position, expected) ->
            boundObjects.clear()
            backend.page(cursor, PageWindow.Keyset(CursorPosition(listOf(position, "t1", "id1")), 1))
            boundObjects.assert().containsOnly(expected)
        }
        val invalid = listOf<Any>(
            "",
            "Infinity",
            "-Infinity",
            "+1000000000-01-01T17:59:59.999999999Z",
            "+999999999-12-31T23:59:59-18:00",
            "+294277-01-01T00:00:00Z",
            "-4713-12-31T23:59:59Z",
            "-999999999-01-01T00:00:00Z",
            "not-a-date",
            123L,
        )
        invalid.forEach {
            assertThrows<QueryRequestException> {
                backend.page(cursor, PageWindow.Keyset(CursorPosition(listOf(it, "t1", "id1")), 1))
            }.violation.assert().isEqualTo(me.ahoo.wow.query.schema.QueryViolation.InvalidCursor)
        }
        Unit
    }

    private suspend fun temporalCursorFixture(
        boundObjects: MutableList<Any?>,
    ): Pair<PostgresDatasetQueryBackend, me.ahoo.wow.query.admission.AdmittedQuery<me.ahoo.wow.api.query.CursorQuery>> {
        val emptyRs = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
        val prepared = mockk<PreparedStatement>(relaxed = true) {
            every { setObject(any<Int>(), any()) } answers { boundObjects += secondArg<Any?>() }
            every { moreResults } returns true
            every { resultSet } returns emptyRs
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { prepareStatement(any()) } returns prepared
        }
        val table = PostgresDatasetTable(
            "public",
            "temporal_inf",
            listOf("id" to "text", "tenant_id" to "text", "utc_ts" to "timestamptz")
                .map { (name, type) -> PostgresDatasetColumn(name, type, NOT_NULL) },
        )
        val ds = QueryDataset.of(AggregateType("shop", "temporal_inf")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "public.temporal_inf"))
            listOf("id", "tenant_id").forEach { field(it) { types(QueryValueType.STRING) } }
            field("utc_ts") {
                types(QueryValueType.STRING)
                semantic(me.ahoo.wow.query.schema.Temporal.Date)
            }
        }
        val backend = PostgresDatasetQueryBackend(
            ds,
            PostgresDatasetStorage("public", "temporal_inf"),
            mockk<DataSource> { every { this@mockk.connection } returns connection },
            PostgresDatasetOptions(),
            PostgresDatasetTableMetadata(Duration.ofMinutes(1)) { table },
            Dispatchers.Unconfined,
        )
        val sort = listOf(me.ahoo.wow.api.query.Sort(QueryField("utc_ts"), me.ahoo.wow.api.query.Sort.Direction.ASC))
        val cursor = QueryAdmission.Trusted.cursor(
            me.ahoo.wow.api.query.CursorQuery(MatchAllFilter, sort = sort, size = 1),
            compile(ds, table),
        )
        return backend to cursor
    }
}
