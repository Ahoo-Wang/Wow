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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.chunks
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.util.UUID

/**
 * Verifies that PostgreSQL dataset cursors and streams walk past `'infinity'` and `'-infinity'` values in `date`,
 * `timestamp`, and `timestamptz` columns (both nullable and `NOT NULL`), across tied rows, multiple tenants, page
 * sizes, and both sort directions, while rejecting malformed temporal cursor positions as `invalid-cursor` (#10810).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresDatasetInfiniteTimeIntegrationTest {
    private val schema: String = "ds_inf_" + UUID.randomUUID().toString().replace("-", "").take(12)
    private val bindings by lazy { PostgresDatasetBindings(PostgresFixture.dataSource, PostgresDatasetOptions(schema)) }

    @BeforeAll
    fun createTables() {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE SCHEMA \"$schema\"")
                CASES.forEach { case ->
                    val backing = if (case.viaView) "${case.relation}_src" else case.relation
                    val nullability = if (case.viaView) "" else " NOT NULL"
                    statement.execute(
                        "CREATE TABLE \"$schema\".\"$backing\" " +
                            "(id text NOT NULL, tenant_id text NOT NULL, valid_to ${case.sqlType}$nullability)",
                    )
                    val rows = buildList {
                        if (case.viaView) {
                            add("('n1', 't1', NULL)")
                            add("('n2', 't1', NULL)")
                        }
                        add("('a1', 't1', '-infinity')")
                        add("('a2', 't1', '-infinity')")
                        add("('a1', 't2', '-infinity')")
                        add("('f1', 't1', '${case.finiteLiteral}')")
                        add("('z1', 't1', 'infinity')")
                        add("('z2', 't1', 'infinity')")
                        add("('z1', 't2', 'infinity')")
                    }
                    statement.execute(
                        "INSERT INTO \"$schema\".\"$backing\" (id, tenant_id, valid_to) VALUES " +
                            rows.joinToString(", "),
                    )
                    if (case.viaView) {
                        statement.execute(
                            "CREATE VIEW \"$schema\".\"${case.relation}\" AS " +
                                "SELECT id, tenant_id, valid_to FROM \"$schema\".\"$backing\"",
                        )
                    }
                }
            }
        }
    }

    private fun dataset(case: ColumnCase): QueryDataset = QueryDataset.of(AggregateType(CONTEXT, case.relation)) {
        tenant("tenant_id")
        identity("id")
        storage(WowJson.mapper.createObjectNode().put("table", "$schema.${case.relation}"))
        field("id") { types(QueryValueType.STRING) }
        field("tenant_id") { types(QueryValueType.STRING) }
        field("valid_to") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
        }
    }

    private suspend fun schemaOf(dataset: QueryDataset): QueryModelSchema {
        val datasets = QueryDatasets(listOf(dataset))
        return QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        ).schema(dataset.name, QueryModel.DATASET)
    }

    private suspend fun walk(
        case: ColumnCase,
        direction: Sort.Direction,
        size: Int,
    ): List<String> {
        val ds = dataset(case)
        val modelSchema = schemaOf(ds)
        val backend = checkNotNull(bindings.binding(ds)).backend
        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val query = CursorQuery(
                MatchAllFilter,
                projection = Projection(include = listOf(QueryField("tenant_id"), QueryField("id"))),
                sort = listOf(Sort(VALID_TO, direction)),
                size = size,
                cursor = cursor,
            )
            val page = backend.cursor(QueryAdmission.Trusted.cursor(query, modelSchema))
            seen += page.list.map { "${it.path("tenant_id").stringValue()}:${it.path("id").stringValue()}" }
            cursor = page.nextCursor
        } while (cursor != null && seen.size <= MAX_ROWS)
        return seen
    }

    private suspend fun stream(
        case: ColumnCase,
        direction: Sort.Direction,
        size: Int,
    ): List<String> {
        val ds = dataset(case)
        val modelSchema = schemaOf(ds)
        val backend = checkNotNull(bindings.binding(ds)).backend
        fun query(after: String? = null) = QueryAdmission.Trusted.cursor(
            CursorQuery(
                MatchAllFilter,
                projection = Projection(include = listOf(QueryField("tenant_id"), QueryField("id"))),
                sort = listOf(Sort(VALID_TO, direction)),
                size = size,
                cursor = after,
            ),
            modelSchema,
        )
        val all = backend.chunks(query(), limit = MAX_ROWS).toList()
        val keys = all.map { "${it.record.path("tenant_id").stringValue()}:${it.record.path("id").stringValue()}" }
        // Resuming strictly after every chunk position yields the exact suffix, including across infinities.
        all.indices.forEach { index ->
            val resumed = backend.chunks(query(all[index].position), limit = MAX_ROWS).toList()
                .map { "${it.record.path("tenant_id").stringValue()}:${it.record.path("id").stringValue()}" }
            resumed.assert().describedAs("${case.relation} $direction size=$size after[${keys[index]}]")
                .isEqualTo(keys.drop(index + 1))
        }
        return keys
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `cursor and stream walk every row once across infinity and -infinity`(case: ColumnCase): Unit = runBlocking {
        val ascending = case.expectedAscending
        val descending = ascending.reversed()
        listOf(1, 2).forEach { size ->
            walk(case, Sort.Direction.ASC, size).assert().describedAs("${case.relation} cursor ASC size=$size")
                .isEqualTo(ascending)
            walk(case, Sort.Direction.DESC, size).assert().describedAs("${case.relation} cursor DESC size=$size")
                .isEqualTo(descending)
            stream(case, Sort.Direction.ASC, size).assert().describedAs("${case.relation} stream ASC size=$size")
                .isEqualTo(ascending)
            stream(case, Sort.Direction.DESC, size).assert().describedAs("${case.relation} stream DESC size=$size")
                .isEqualTo(descending)
        }
    }

    @Test
    fun `malformed temporal cursor positions are refused as invalid-cursor`(): Unit = runBlocking {
        val case = CASES.first()
        val ds = dataset(case)
        val modelSchema = schemaOf(ds)
        val backend = checkNotNull(bindings.binding(ds)).backend
        val admitted = QueryAdmission.Trusted.cursor(
            CursorQuery(MatchAllFilter, sort = listOf(Sort(VALID_TO, Sort.Direction.ASC)), size = 1),
            modelSchema,
        )
        listOf<Any>(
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
        ).forEach { badPosition ->
            val error = runCatching {
                backend.page(admitted, PageWindow.Keyset(CursorPosition(listOf(badPosition, "t1", "a1")), 1))
            }.exceptionOrNull()
            (error as? QueryRequestException)?.violation.assert()
                .describedAs("position=$badPosition error=$error")
                .isEqualTo(QueryViolation.InvalidCursor)
        }
        // User filter operands continue to reject "infinity" and "-infinity" at admission.
        listOf(EqualFilter(VALID_TO, "infinity"), GreaterThanFilter(VALID_TO, "-infinity")).forEach { filter ->
            val error = runCatching {
                QueryAdmission.Trusted.list(ListQuery(filter), modelSchema)
            }.exceptionOrNull()
            error.assert().describedAs("filter=$filter").isInstanceOf(QuerySchemaValidationException::class.java)
        }
    }

    @Test
    fun `cursor refuses a finite timestamp before 4713-01-01 BC that pgjdbc would bind as -infinity`(): Unit =
        runBlocking {
            val tableName = "valid_bc_edge"
            PostgresFixture.dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "CREATE TABLE \"$schema\".\"$tableName\" " +
                            "(id text NOT NULL, tenant_id text NOT NULL, valid_to timestamptz NOT NULL)",
                    )
                    statement.execute(
                        "INSERT INTO \"$schema\".\"$tableName\" VALUES " +
                            "('b1', 't1', '4714-12-01 00:00:00 BC+00'), ('f1', 't1', '2025-06-15 00:00:00+00')",
                    )
                }
            }
            val case = ColumnCase(tableName, "timestamptz", viaView = false, finiteLiteral = "2025-06-15 00:00:00+00")
            val ds = dataset(case)
            val modelSchema = schemaOf(ds)
            val backend = checkNotNull(bindings.binding(ds)).backend
            val query = CursorQuery(MatchAllFilter, sort = listOf(Sort(VALID_TO, Sort.Direction.ASC)), size = 1)
            val error = runCatching {
                backend.cursor(QueryAdmission.Trusted.cursor(query, modelSchema))
            }.exceptionOrNull()
            error.assert().isInstanceOf(QueryExecutionException::class.java)
            error?.message.assert()
                .isEqualTo("Query result [valid_to] is before the earliest timestamp the driver can bind.")
            Unit
        }

    fun cases(): List<ColumnCase> = CASES

    data class ColumnCase(
        val relation: String,
        val sqlType: String,
        val viaView: Boolean,
        val finiteLiteral: String,
    ) {
        val expectedAscending: List<String>
            get() = buildList {
                if (viaView) {
                    add("t1:n1")
                    add("t1:n2")
                }
                add("t1:a1")
                add("t1:a2")
                add("t2:a1")
                add("t1:f1")
                add("t1:z1")
                add("t1:z2")
                add("t2:z1")
            }

        override fun toString(): String = "$sqlType (${if (viaView) "view with NULLs" else "NOT NULL"})"
    }

    private companion object {
        const val CONTEXT = "inf"
        const val MAX_ROWS = 50
        val VALID_TO = QueryField("valid_to")
        val CASES = listOf(
            ColumnCase("valid_date_view", "date", viaView = true, finiteLiteral = "2025-06-15"),
            ColumnCase("valid_date_nn", "date", viaView = false, finiteLiteral = "2025-06-15"),
            ColumnCase("valid_ts_view", "timestamp", viaView = true, finiteLiteral = "2025-06-15 12:34:56.123456"),
            ColumnCase("valid_ts_nn", "timestamp", viaView = false, finiteLiteral = "2025-06-15 12:34:56.123456"),
            ColumnCase(
                "valid_tstz_view",
                "timestamptz",
                viaView = true,
                finiteLiteral = "2025-06-15 12:34:56.123456+00",
            ),
            ColumnCase(
                "valid_tstz_nn",
                "timestamptz",
                viaView = false,
                finiteLiteral = "2025-06-15 12:34:56.123456+00",
            ),
        )
    }
}
