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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NOT_NULL
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.UNPROVEN
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.dataset.ExpiringSingleFlight
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Duration
import javax.sql.DataSource

/**
 * The rule of a dataset column's NULLs, at every decision that keys on it: only a table's `NOT NULL` column is taken
 * as never NULL. Each other column offers `PRESENCE`, sorts its NULLs first ascending and last descending, and its
 * cursor's keyset carries the NULL terms; a column the catalog declares nullable alone refuses a non-null declaration,
 * a key and a cursor sort. The rows of a `NOT_NULL` column hold the answers it always gave.
 */
class PostgresDatasetNullabilityTest {
    private fun table(nullability: String, keys: PostgresDatasetNullability = NOT_NULL) = PostgresDatasetTable(
        "public",
        "sample",
        listOf(
            PostgresDatasetColumn("id", "text", keys),
            PostgresDatasetColumn("tenant_id", "text", keys),
            PostgresDatasetColumn("k", "text", PostgresDatasetNullability.valueOf(nullability)),
        ),
    )

    private fun dataset(kNullable: Boolean = true, keyOnK: Boolean = false): QueryDataset =
        QueryDataset.of(DatasetName.of("shop", "sample")) {
            tenant(if (keyOnK) "k" else "tenant_id")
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
            field("k") {
                types(QueryValueType.STRING)
                nullable(kNullable)
            }
        }

    private fun compile(dataset: QueryDataset, table: PostgresDatasetTable): QueryModelSchema = runBlocking {
        QueryModelCompiler.of(datasets = QueryDatasets(listOf(dataset))).compile(
            QuerySchemaContext(QueryModelRef.Dataset(dataset.name)),
            PostgresDatasetSchemaAdapter(dataset, ExpiringSingleFlight(Duration.ofMinutes(1)) { table }),
        ).schema()
    }

    @ParameterizedTest(name = "{0}: PRESENCE {1}, CURSOR_SORT {2}")
    @MethodSource("capabilityRows")
    fun `a column offers PRESENCE when it may hold NULL and a cursor sort unless the catalog declares it nullable`(
        nullability: String,
        presence: Boolean,
        cursorSort: Boolean,
    ) {
        val capabilities = checkNotNull(compile(dataset(), table(nullability)).field(QueryField("k"))).capabilities
        (QueryCapability.PRESENCE in capabilities).assert().isEqualTo(presence)
        (QueryCapability.CURSOR_SORT in capabilities).assert().isEqualTo(cursorSort)
    }

    @ParameterizedTest(name = "{0}: non-null declaration and key accepted {1}")
    @MethodSource("declarationRows")
    fun `a non-null declaration and a key are refused only on a column the catalog declares nullable`(
        nullability: String,
        accepted: Boolean,
    ) {
        listOf(dataset(kNullable = false), dataset(keyOnK = true)).forEach { declared ->
            if (accepted) {
                compile(declared, table(nullability)).field(QueryField("k")).assert().isNotNull()
            } else {
                assertThrows<QuerySchemaValidationException> { compile(declared, table(nullability)) }
            }
        }
    }

    @ParameterizedTest(name = "{0} {1} after [{2}]")
    @MethodSource("keysetRows")
    fun `a cursor page orders and resumes in the protocol's null order wherever the column may hold NULL`(
        nullability: String,
        direction: Sort.Direction,
        position: String?,
        order: String,
        after: String,
    ): Unit = runBlocking {
        val sql = cursorPageSql(table(nullability), direction, listOf(position, "t1", "o1"))
        sql.assert().contains(" AND ($after) ORDER BY $order LIMIT ?")
    }

    @ParameterizedTest(name = "{0} after {1}")
    @MethodSource("nullPositionsOfProvenColumns")
    fun `a NULL position of a column the catalog proves NOT NULL is refused, wherever it stands`(
        direction: Sort.Direction,
        position: List<String?>,
    ) {
        assertThrows<QueryExecutionException> {
            runBlocking { cursorPageSql(table("NOT_NULL"), direction, position) }
        }
    }

    @Test
    fun `each tie column follows its own nullability`(): Unit = runBlocking {
        val sql = cursorPageSql(table("NOT_NULL", keys = UNPROVEN), Sort.Direction.DESC, listOf("a", "t1", "o1"))
        val after = "($K < ?) OR ($K = ? AND ($T < ? OR $T IS NULL)) OR ($K = ? AND $T = ? AND ($I < ? OR $I IS NULL))"
        sql.assert().contains(" AND ($after) ORDER BY $K DESC, $T DESC NULLS LAST, $I DESC NULLS LAST LIMIT ?")
    }

    @Test
    fun `nothing follows a position whose every value is a NULL descending`(): Unit = runBlocking {
        val sql = cursorPageSql(table("UNPROVEN", keys = UNPROVEN), Sort.Direction.DESC, listOf(null, null, null))
        val order = "$K DESC NULLS LAST, $T DESC NULLS LAST, $I DESC NULLS LAST"
        sql.assert().contains(" AND (FALSE) ORDER BY $order LIMIT ?")
    }

    @Test
    fun `a list ends with the tenant and the identity, each in its own null order, or the identity under one tenant`() {
        fun order(keys: PostgresDatasetNullability, filter: FilterExpression, vararg sort: Sort) = runBlocking {
            readSql(table("NOT_NULL", keys)) { schema ->
                stream(QueryAdmission.Trusted.list(ListQuery(filter, sort = sort.toList()), schema)).toList()
            }.substringAfter(" ORDER BY ").substringBefore(" LIMIT ")
        }
        val descending = Sort(QueryField("k"), Sort.Direction.DESC)
        order(NOT_NULL, MatchAllFilter).assert().isEqualTo("$T ASC, $I ASC")
        order(NOT_NULL, MatchAllFilter, descending).assert().isEqualTo("$K DESC, $T DESC, $I DESC")
        order(UNPROVEN, MatchAllFilter, descending).assert()
            .isEqualTo("$K DESC, $T DESC NULLS LAST, $I DESC NULLS LAST")
        order(NOT_NULL, TenantIdFilter("t1"), descending).assert().isEqualTo("$K DESC, $I DESC")
    }

    private suspend fun cursorPageSql(
        table: PostgresDatasetTable,
        direction: Sort.Direction,
        position: List<String?>,
    ): String = readSql(table) { schema ->
        val query = QueryAdmission.Trusted.cursor(
            CursorQuery(MatchAllFilter, sort = listOf(Sort(QueryField("k"), direction)), size = 2),
            schema,
        )
        page(query, PageWindow.Keyset(CursorPosition(position), 3))
    }

    /** The ordered statement [read] runs over [table], which holds no row. */
    private suspend fun readSql(
        table: PostgresDatasetTable,
        read: suspend PostgresDatasetQueryBackend.(QueryModelSchema) -> Unit,
    ): String {
        val dataset = dataset()
        val schema = compile(dataset, table)
        val prepared = mutableListOf<String>()
        val rows = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { execute() } returns false
            every { moreResults } returns true
            every { resultSet } returns rows
            every { executeQuery() } returns rows
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { prepareStatement(any()) } answers {
                prepared += firstArg<String>()
                statement
            }
        }
        val dataSource = mockk<DataSource> { every { getConnection() } returns connection }
        val backend = PostgresDatasetQueryBackend(
            dataset,
            PostgresDatasetStorage("public", "sample"),
            dataSource,
            PostgresDatasetOptions(),
            ExpiringSingleFlight(Duration.ofMinutes(1)) { table },
            Dispatchers.Unconfined,
        )
        backend.read(schema)
        return prepared.single { "ORDER BY" in it }
    }

    companion object {
        private const val K = "(\"k\" COLLATE \"C\")"
        private const val T = "(\"tenant_id\" COLLATE \"C\")"
        private const val I = "(\"id\" COLLATE \"C\")"

        @JvmStatic
        fun nullPositionsOfProvenColumns() = listOf(
            arrayOf<Any?>(Sort.Direction.ASC, listOf(null, "t1", "o1")),
            arrayOf<Any?>(Sort.Direction.DESC, listOf(null, "t1", "o1")),
            arrayOf<Any?>(Sort.Direction.DESC, listOf("a", "t1", null)),
        )

        @JvmStatic
        fun capabilityRows() = listOf(
            arrayOf<Any?>("NOT_NULL", false, true),
            arrayOf<Any?>("NULLABLE", true, false),
            arrayOf<Any?>("UNPROVEN", true, true),
        )

        @JvmStatic
        fun declarationRows() = listOf(
            arrayOf<Any?>("NOT_NULL", true),
            arrayOf<Any?>("NULLABLE", false),
            arrayOf<Any?>("UNPROVEN", true),
        )

        @JvmStatic
        fun keysetRows() = listOf(
            arrayOf<Any?>(
                "NOT_NULL",
                Sort.Direction.ASC,
                "a",
                "$K ASC, $T ASC, $I ASC",
                "($K > ?) OR ($K = ? AND $T > ?) OR ($K = ? AND $T = ? AND $I > ?)",
            ),
            arrayOf<Any?>(
                "NOT_NULL",
                Sort.Direction.DESC,
                "a",
                "$K DESC, $T DESC, $I DESC",
                "($K < ?) OR ($K = ? AND $T < ?) OR ($K = ? AND $T = ? AND $I < ?)",
            ),
            arrayOf<Any?>(
                "UNPROVEN",
                Sort.Direction.ASC,
                "a",
                "$K ASC NULLS FIRST, $T ASC, $I ASC",
                "($K > ?) OR ($K = ? AND $T > ?) OR ($K = ? AND $T = ? AND $I > ?)",
            ),
            arrayOf<Any?>(
                "UNPROVEN",
                Sort.Direction.ASC,
                null,
                "$K ASC NULLS FIRST, $T ASC, $I ASC",
                "($K IS NOT NULL) OR ($K IS NULL AND $T > ?) OR ($K IS NULL AND $T = ? AND $I > ?)",
            ),
            arrayOf<Any?>(
                "UNPROVEN",
                Sort.Direction.DESC,
                "a",
                "$K DESC NULLS LAST, $T DESC, $I DESC",
                "(($K < ? OR $K IS NULL)) OR ($K = ? AND $T < ?) OR ($K = ? AND $T = ? AND $I < ?)",
            ),
            arrayOf<Any?>(
                "UNPROVEN",
                Sort.Direction.DESC,
                null,
                "$K DESC NULLS LAST, $T DESC, $I DESC",
                "($K IS NULL AND $T < ?) OR ($K IS NULL AND $T = ? AND $I < ?)",
            ),
        )
    }
}
