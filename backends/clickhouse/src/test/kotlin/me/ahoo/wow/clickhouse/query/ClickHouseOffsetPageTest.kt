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

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.DATASET
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.SCHEMA
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.TABLE
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.time.Duration
import java.util.concurrent.CompletableFuture

/**
 * Verifies ClickHouse offset pagination guardrails and single-scan totals (CH-8, #9283):
 * - the schema adapter advertises `maxOffsetWindow` so admission rejects deep offset windows cleanly;
 * - the backend enforces `maxOffsetWindow` directly as defense-in-depth;
 * - counted offset pages fetch rows and `count() OVER ()` in a single query, avoiding a second table scan, while
 *   stripping the internal total alias (and avoiding column name collisions);
 * - empty pages at offset 0 answer total 0 in one query, and empty pages past a positive offset or zero-limit windows
 *   fall back to `count()`.
 */
internal class ClickHouseOffsetPageTest {
    private fun mockExecutor(responses: MutableList<String>, executedSql: MutableList<String>): ClickHouseExecutor {
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            executedSql += sql
            val body = responses.removeFirst()
            val response = mockk<QueryResponse>(relaxed = true)
            every { response.inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
            CompletableFuture.completedFuture(response)
        }
        return ClickHouseExecutor(client)
    }

    private fun backend(
        responses: List<String>,
        executedSql: MutableList<String>,
        table: ClickHouseTable = TABLE,
        dataset: QueryDataset = DATASET,
        maxOffsetWindow: Int? = ClickHouseDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
    ): ClickHouseDatasetQueryBackend = ClickHouseDatasetQueryBackend(
        dataset = dataset,
        storage = ClickHouseDatasetStorage(table.database, table.name),
        executor = mockExecutor(responses.toMutableList(), executedSql),
        relations = ClickHouseQueryFixtures.relations(dataset, Duration.ofMinutes(1)) {
            ClickHouseDatasetRelation(table)
        },
        maxOffsetWindow = maxOffsetWindow,
    )

    @Test
    fun `schema adapter advertises maxOffsetWindow and admission rejects pages beyond it`() {
        SCHEMA.storage.paging.maxOffsetWindow.assert().isEqualTo(ClickHouseDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW)

        val boundedSchema = ClickHouseQueryFixtures.schema(
            ClickHouseQuerySchemaAdapter(
                DATASET,
                ClickHouseDatasetStorage("bi", "orders"),
                ClickHouseQueryFixtures.relations(DATASET) { ClickHouseDatasetRelation(TABLE) },
                maxOffsetWindow = 20,
            ),
        )
        boundedSchema.storage.paging.maxOffsetWindow.assert().isEqualTo(20)

        val rejection = assertThrows<QueryRequestException> {
            QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter, pagination = Pagination(5, 5)), boundedSchema)
        }
        rejection.violation.assert().isEqualTo(
            QueryViolation.SizeOutOfRange("Storage", "page window", 25, null, 20, "pagination"),
        )
        rejection.violation!!.code.assert().isEqualTo(QueryErrorCodes.SIZE_OUT_OF_RANGE)
        rejection.violation!!.message.assert().isEqualTo("Storage page window[25] must not exceed 20.")

        // Exact boundary passes admission.
        QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter, pagination = Pagination(4, 5)), boundedSchema)

        // Null removes the storage bound.
        val unboundedSchema = ClickHouseQueryFixtures.schema(
            ClickHouseQuerySchemaAdapter(
                DATASET,
                ClickHouseDatasetStorage("bi", "orders"),
                ClickHouseQueryFixtures.relations(DATASET) { ClickHouseDatasetRelation(TABLE) },
                maxOffsetWindow = null,
            ),
        )
        unboundedSchema.storage.paging.maxOffsetWindow.assert().isNull()
        QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter, pagination = Pagination(10_000, 100)), unboundedSchema)
    }

    @Test
    fun `backend enforces maxOffsetWindow directly before touching ClickHouse`(): Unit = runBlocking {
        val executed = mutableListOf<String>()
        val store = backend(emptyList(), executed, maxOffsetWindow = 20)
        val admitted = QueryAdmission.Trusted.paged(
            PagedQuery(MatchAllFilter, pagination = Pagination(1, 5), total = TotalMode.NONE),
            SCHEMA,
        )

        val exceeded = assertThrows<QueryRequestException> {
            store.page(admitted, PageWindow.Offset(offset = 16, limit = 5, withTotal = false))
        }
        exceeded.violation.assert().isEqualTo(
            QueryViolation.SizeOutOfRange("Storage", "page window", 21, null, 20, "pagination"),
        )

        // Overflow-safe check when offset + limit would overflow Long.
        val overflowed = assertThrows<QueryRequestException> {
            store.page(admitted, PageWindow.Offset(offset = Long.MAX_VALUE, limit = 5, withTotal = false))
        }
        overflowed.violation.assert().isEqualTo(
            QueryViolation.SizeOutOfRange("Storage", "page window", Long.MAX_VALUE, null, 20, "pagination"),
        )
        executed.assert().isEmpty()
    }

    @Test
    fun `counted offset page runs a single query with count OVER () and strips the internal alias`(): Unit =
        runBlocking {
            val executed = mutableListOf<String>()
            val body = """
                {"id":"o3","city":"Beijing","__total":6}
                {"id":"o4","city":"Shanghai","__total":6}
            """.trimIndent() + "\n"
            val store = backend(listOf(body), executed)
            val query = PagedQuery(
                MatchAllFilter,
                projection = Projection(include = listOf(QueryField("id"), QueryField("city"))),
                sort = listOf(Sort(QueryField("id"), Sort.Direction.ASC)),
                pagination = Pagination(2, 2),
                total = TotalMode.EXACT,
            )
            val page = store.paged(QueryAdmission.Trusted.paged(query, SCHEMA))

            executed.size.assert().isEqualTo(1)
            executed.single().assert()
                .contains("count() OVER () AS `__total`")
                .contains("LIMIT 2 OFFSET 2")
            page.total.assert().isEqualTo(6L)
            page.exact.assert().isTrue()
            page.list.map { it["id"].stringValue() }.assert().containsExactly("o3", "o4")
            page.list.forEach { row -> row.has("__total").assert().isFalse() }
        }

    @Test
    fun `bounded total uses the single scan and respects totalLimit`(): Unit = runBlocking {
        val executed = mutableListOf<String>()
        val body = """{"id":"o1","__total":25}""" + "\n"
        val store = backend(listOf(body), executed)
        val query = PagedQuery(
            MatchAllFilter,
            projection = Projection(include = listOf(QueryField("id"))),
            pagination = Pagination(1, 1),
            total = TotalMode.BOUNDED,
        )
        val page = store.paged(QueryAdmission.Trusted.paged(query, SCHEMA), totalLimit = 10)

        executed.size.assert().isEqualTo(1)
        page.total.assert().isEqualTo(10L)
        page.exact.assert().isFalse()
    }

    @Test
    fun `a page ends with the tenant and the identity, or the identity alone under one tenant`() {
        fun order(filter: FilterExpression, vararg sort: Sort) = runBlocking {
            val executed = mutableListOf<String>()
            val query = PagedQuery(filter, sort = sort.toList(), total = TotalMode.NONE)
            backend(listOf(""), executed).paged(QueryAdmission.Trusted.paged(query, SCHEMA))
            executed.single().substringAfter(" ORDER BY ").substringBefore(" LIMIT ")
        }
        val descending = Sort(QueryField("city"), Sort.Direction.DESC)
        order(MatchAllFilter).assert().isEqualTo("`tenant_id` ASC NULLS FIRST, `id` ASC NULLS FIRST")
        order(MatchAllFilter, descending).assert()
            .isEqualTo("`city` DESC NULLS LAST, `tenant_id` DESC NULLS LAST, `id` DESC NULLS LAST")
        order(TenantIdFilter("t1"), descending).assert().isEqualTo("`city` DESC NULLS LAST, `id` DESC NULLS LAST")
    }

    @Test
    fun `uncounted offset page omits count OVER ()`(): Unit = runBlocking {
        val executed = mutableListOf<String>()
        val store = backend(listOf("""{"id":"o1"}""" + "\n"), executed)
        val query = PagedQuery(
            MatchAllFilter,
            projection = Projection(include = listOf(QueryField("id"))),
            pagination = Pagination(1, 1),
            total = TotalMode.NONE,
        )
        val page = store.paged(QueryAdmission.Trusted.paged(query, SCHEMA))

        executed.size.assert().isEqualTo(1)
        executed.single().assert().doesNotContain("OVER ()")
        page.total.assert().isNull()
        page.list.single()["id"].stringValue().assert().isEqualTo("o1")
    }

    @Test
    fun `empty first page returns total 0 in a single query without falling back to count`(): Unit = runBlocking {
        val executed = mutableListOf<String>()
        val store = backend(listOf(""), executed)
        val query = PagedQuery(
            MatchAllFilter,
            projection = Projection(include = listOf(QueryField("id"))),
            pagination = Pagination(1, 5),
            total = TotalMode.EXACT,
        )
        val page = store.paged(QueryAdmission.Trusted.paged(query, SCHEMA))

        executed.size.assert().isEqualTo(1)
        page.total.assert().isEqualTo(0L)
        page.list.assert().isEmpty()
    }

    @Test
    fun `empty page past a positive offset falls back to count`(): Unit = runBlocking {
        val executed = mutableListOf<String>()
        val store = backend(listOf("", """{"total":3}""" + "\n"), executed)
        val query = PagedQuery(
            MatchAllFilter,
            projection = Projection(include = listOf(QueryField("id"))),
            pagination = Pagination(3, 5),
            total = TotalMode.EXACT,
        )
        val page = store.paged(QueryAdmission.Trusted.paged(query, SCHEMA))

        executed.size.assert().isEqualTo(2)
        executed[0].assert().contains("count() OVER ()").contains("LIMIT 5 OFFSET 10")
        executed[1].assert().startsWith("SELECT count() AS total FROM")
        page.total.assert().isEqualTo(3L)
        page.list.assert().isEmpty()
    }

    @Test
    fun `zero-limit offset window skips the records query and answers count only when asked`(): Unit = runBlocking {
        val executed = mutableListOf<String>()
        val store = backend(listOf("""{"total":4}""" + "\n"), executed, maxOffsetWindow = null)
        val admitted = QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter), SCHEMA)

        val counted = store.page(admitted, PageWindow.Offset(offset = 0, limit = 0, withTotal = true))
        counted.rows.assert().isEmpty()
        counted.total.assert().isEqualTo(4L)
        executed.size.assert().isEqualTo(1)
        executed.single().assert().startsWith("SELECT count() AS total FROM")

        val uncounted = store.page(admitted, PageWindow.Offset(offset = 100_000, limit = 0, withTotal = false))
        uncounted.rows.assert().isEmpty()
        uncounted.total.assert().isNull()
        executed.size.assert().isEqualTo(1)
    }

    @Test
    fun `total alias avoids collision with a table column named __total`(): Unit = runBlocking {
        val tableWithTotal = ClickHouseTable(
            "bi",
            "totals",
            "MergeTree",
            listOf(
                ClickHouseColumn("id", "String"),
                ClickHouseColumn("tenant_id", "String"),
                ClickHouseColumn("__total", "Int64"),
            ),
        )
        val datasetWithTotal = QueryDataset.of(AggregateType("bi", "totals")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "bi.totals"))
            listOf("id", "tenant_id").forEach { name ->
                field(name) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
            field("__total") {
                types(QueryValueType.INTEGER)
                nullable(false)
            }
        }
        val schemaWithTotal = ClickHouseQueryFixtures.schema(
            ClickHouseQueryFixtures.adapter(datasetWithTotal, ClickHouseDatasetStorage("bi", "totals")) {
                tableWithTotal
            },
            datasetWithTotal,
        )
        val executed = mutableListOf<String>()
        val store = backend(
            responses = listOf("""{"id":"o1","__total":42,"___total":9}""" + "\n"),
            executedSql = executed,
            table = tableWithTotal,
            dataset = datasetWithTotal,
        )
        val query = PagedQuery(
            MatchAllFilter,
            projection = Projection(include = listOf(QueryField("id"), QueryField("__total"))),
            pagination = Pagination(1, 5),
            total = TotalMode.EXACT,
        )
        val page = store.paged(QueryAdmission.Trusted.paged(query, schemaWithTotal))

        executed.single().assert().contains("count() OVER () AS `___total`")
        page.total.assert().isEqualTo(9L)
        val row = page.list.single()
        row["__total"].longValue().assert().isEqualTo(42L)
        row.has("___total").assert().isFalse()
    }

    @Test
    fun `ClickHouseRecordCompiler handles Date, UInt64, non-finite, null, and invalid cursor positions`() {
        val admitted = QueryAdmission.Trusted.cursor(
            CursorQuery(
                MatchAllFilter,
                sort = listOf(
                    Sort(QueryField("day"), Sort.Direction.ASC),
                    Sort(QueryField("rate"), Sort.Direction.DESC),
                    Sort(QueryField("tenant_id"), Sort.Direction.ASC),
                    Sort(QueryField("id"), Sort.Direction.ASC),
                ),
                size = 5,
            ),
            SCHEMA,
        )
        val compiler = ClickHouseRecordCompiler(
            DATASET,
            admitted,
            TABLE,
            TABLE.qualifiedName,
            access = null,
            accessState = StateRead.NotNeeded,
            fields = DATASET.declaration.fields.keys.map(QueryField<*>::path),
        )
        val afterDate = compiler.keyset(PageWindow.Keyset(CursorPosition(listOf("2025-01-01", 1.5, "t1", "o1")), 5))
        afterDate.sql.assert().contains("toString(`day`) AS `__position0`", "toDate32({p0:String})")

        assertThrows<QueryRequestException> {
            compiler.keyset(PageWindow.Keyset(CursorPosition(listOf(12345L, 1.5, "t1", "o1")), 5))
        }
        assertThrows<QueryExecutionException> {
            compiler.keyset(PageWindow.Keyset(CursorPosition(listOf(null, 1.5, "t1", "o1")), 5))
        }

        val bigRow = WowJson.mapper.createObjectNode().apply {
            put("__position0", "2025-01-01")
            put("__position1", BigInteger("18446744073709551615"))
            put("__position2", "t1")
            put("__position3", "o1")
        }
        compiler.position(bigRow).values[1].assert().isEqualTo("18446744073709551615")

        val nonFiniteRow = WowJson.mapper.createObjectNode().apply {
            put("__position0", "2025-01-01")
            put("__position1", Double.NaN)
            put("__position2", "t1")
            put("__position3", "o1")
        }
        assertThrows<QueryExecutionException> { compiler.position(nonFiniteRow) }
            .message.assert().contains("must be finite")

        val objectRow = WowJson.mapper.createObjectNode().apply {
            put("__position0", "2025-01-01")
            set("__position1", WowJson.mapper.createObjectNode())
            put("__position2", "t1")
            put("__position3", "o1")
        }
        assertThrows<QueryExecutionException> { compiler.position(objectRow) }
            .message.assert().contains("must be a scalar")
    }
}
