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

package me.ahoo.wow.mongo.query

import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.VirtualThreads
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * Regression tests for #11590: pinned-tenant snapshot queries whose sort `aggregateId` leads (in any direction or
 * combined with `tenantId` in either order/direction) must rewrite to `_id` so MongoDB scans `_id_` with no in-memory
 * `SORT`, while those naming it behind another field keep `aggregate_id`, as a declared index does, and unpinned
 * multi-tenant queries preserve true `[aggregate_id, tenant_id]` ordering.
 */
class MongoPinnedTenantCursorSortTest {
    private val schema = MongoQueryTestSchemas.SCHEMA
    private val ref = QueryModelRef.Snapshot(MongoQueryTestSchemas.TYPE)

    private data class CapturedFind(val filterJson: String, val sortJson: String?)

    private fun capture(block: suspend (MongoSnapshotQueryBackend) -> Unit): CapturedFind {
        var capturedFilter: Bson? = null
        var capturedSort: Bson? = null
        val cursor = mockk<MongoCursor<Document>> {
            every { hasNext() } returns false
            every { available() } returns 0
            every { close() } returns Unit
        }
        val iterable = mockk<FindIterable<Document>>()
        every { iterable.projection(any()) } returns iterable
        every { iterable.sort(any()) } answers {
            capturedSort = firstArg()
            iterable
        }
        every { iterable.skip(any()) } returns iterable
        every { iterable.limit(any()) } returns iterable
        every { iterable.batchSize(any()) } returns iterable
        every { iterable.maxTime(any(), any()) } returns iterable
        every { iterable.cursor() } returns cursor
        val collection = mockk<MongoCollection<Document>> {
            every { find(any<Bson>()) } answers {
                capturedFilter = firstArg()
                iterable
            }
        }
        val backend = MongoSnapshotQueryBackend(
            ref = ref,
            collection = collection,
            options = MongoQueryOptions(),
            dispatcher = VirtualThreads.dispatcher,
        )
        runBlocking { block(backend) }
        return CapturedFind(
            filterJson = checkNotNull(capturedFilter).toBsonDocument().toJson(),
            sortJson = capturedSort?.toBsonDocument()?.toJson(),
        )
    }

    private fun captureKeyset(
        filter: FilterExpression,
        sort: List<Sort>,
        after: List<Any?>? = null,
    ): CapturedFind = capture { backend ->
        val admitted = QueryAdmission.Trusted.cursor(CursorQuery(filter, sort = sort, size = 10), schema)
        backend.page(admitted, PageWindow.Keyset(after?.let(::CursorPosition), 11))
    }

    private fun sort(vararg fields: Pair<String, Sort.Direction>): List<Sort> =
        fields.map { (path, dir) -> Sort(QueryField(path), dir) }

    @Test
    fun `pinned-tenant cursor sorted by aggregateId or mixed aggregateId-tenantId rewrites to _id`() {
        val pinned = AndFilter(listOf(TenantIdFilter("t0"), DeletionFilter(DeletionState.ACTIVE)))
        val asc = Sort.Direction.ASC
        val desc = Sort.Direction.DESC
        val ascKey = """{"_id": 1}""" to """{"_id": {"${'$'}gt": {"t": "t0", "a": "id-0010"}}}"""
        val descKey = """{"_id": -1}""" to """{"_id": {"${'$'}lt": {"t": "t0", "a": "id-0010"}}}"""
        val aggFirst = listOf("id-0010", "t0")
        val tenantFirst = listOf("t0", "id-0010")

        listOf(
            Triple(sort("aggregateId" to asc), aggFirst, ascKey),
            Triple(sort("aggregateId" to desc), aggFirst, descKey),
            Triple(sort("aggregateId" to asc, "tenantId" to asc), aggFirst, ascKey),
            Triple(sort("aggregateId" to asc, "tenantId" to desc), aggFirst, ascKey),
            Triple(sort("aggregateId" to desc, "tenantId" to asc), aggFirst, descKey),
            Triple(sort("tenantId" to asc, "aggregateId" to desc), tenantFirst, descKey),
            Triple(sort("tenantId" to desc, "aggregateId" to asc), tenantFirst, ascKey),
        ).forEach { (cursorSort, after, expected) ->
            val (expectedSort, expectedAfter) = expected
            captureKeyset(pinned, cursorSort, after = null).sortJson.assert()
                .describedAs("page1 sort for $cursorSort").isEqualTo(expectedSort)
            val page2 = captureKeyset(pinned, cursorSort, after = after)
            page2.sortJson.assert().describedAs("page2 sort for $cursorSort").isEqualTo(expectedSort)
            page2.filterJson.assert().describedAs("page2 filter for $cursorSort")
                .contains(expectedAfter)
                .doesNotContain("""{"_id": null}""")
        }
    }

    @Test
    fun `pinned-tenant compound cursor sort ending with aggregateId rewrites tail to _id`() {
        val pinned = TenantIdFilter("t0")
        // Default tie-breakers appended by admission rewrite to `_id`.
        val byStatus = sort("state.status" to Sort.Direction.ASC)
        captureKeyset(pinned, byStatus).sortJson.assert().isEqualTo("""{"state.status": 1, "_id": 1}""")
        val byStatusPage2 = captureKeyset(pinned, byStatus, after = listOf("S1", "t0", "id-0010"))
        byStatusPage2.sortJson.assert().isEqualTo("""{"state.status": 1, "_id": 1}""")
        byStatusPage2.filterJson.assert().contains("""{"_id": {"${'$'}gt": {"t": "t0", "a": "id-0010"}}}""")
            .doesNotContain("aggregate_id")

        // Explicit `[field, aggregateId]` (including view-engine `[field DESC, aggregateId DESC]`, #9479) rewrites
        // `aggregateId` to `_id` so single-field and mixed-direction declared indexes serve it with zero SORT.
        val byStatusAndIdDesc = sort("state.status" to Sort.Direction.ASC, "aggregateId" to Sort.Direction.DESC)
        val page1 = captureKeyset(pinned, byStatusAndIdDesc)
        page1.sortJson.assert().isEqualTo("""{"state.status": 1, "_id": -1}""")
        val page2 = captureKeyset(pinned, byStatusAndIdDesc, after = listOf("S1", "id-0010", "t0"))
        page2.sortJson.assert().isEqualTo("""{"state.status": 1, "_id": -1}""")
        page2.filterJson.assert()
            .contains("""{"state.status": {"${'$'}gt": "S1"}}""")
            .contains("""{"_id": {"${'$'}lt": {"t": "t0", "a": "id-0010"}}}""")
            .doesNotContain("aggregate_id")
            .doesNotContain("""{"_id": null}""")
        page2.filterJson.split("tenant_id").size.assert().isEqualTo(page1.filterJson.split("tenant_id").size)
    }

    @Test
    fun `pinned-tenant list and offset page sorted by aggregateId rewrite to _id`() {
        val pinned = TenantIdFilter("t0")
        val ascQuery = ListQuery(pinned, sort = sort("aggregateId" to Sort.Direction.ASC), limit = 10)
        val ascList = capture { backend ->
            backend.list(QueryAdmission.Trusted.list(ascQuery, schema)).toList()
        }
        ascList.sortJson.assert().isEqualTo("""{"_id": 1}""")

        val descQuery = PagedQuery(
            filter = pinned,
            sort = sort("aggregateId" to Sort.Direction.DESC),
            pagination = Pagination(1, 10),
            total = TotalMode.NONE,
        )
        val descPage = capture { backend ->
            backend.paged(QueryAdmission.Trusted.paged(descQuery, schema))
        }
        descPage.sortJson.assert().isEqualTo("""{"_id": -1}""")
    }

    @Test
    fun `unpinned multi-tenant cursor and list queries preserve aggregateId before tenantId order`() {
        val unpinnedFilters = listOf(
            MatchAllFilter,
            OrFilter(listOf(TenantIdFilter("t0"), TenantIdFilter("t1"))),
        )
        unpinnedFilters.forEach { filter ->
            val cursorAsc = captureKeyset(
                filter = filter,
                sort = sort("aggregateId" to Sort.Direction.ASC),
                after = listOf("id-0010", "t0"),
            )
            cursorAsc.sortJson.assert().isEqualTo("""{"aggregate_id": 1, "tenant_id": 1}""")
            cursorAsc.filterJson.assert().contains("""aggregate_id""")

            val cursorMixed = captureKeyset(
                filter = filter,
                sort = sort("tenantId" to Sort.Direction.ASC, "aggregateId" to Sort.Direction.DESC),
                after = listOf("t0", "id-0010"),
            )
            cursorMixed.sortJson.assert().isEqualTo("""{"tenant_id": 1, "aggregate_id": -1}""")

            val listQuery = ListQuery(filter, sort = sort("aggregateId" to Sort.Direction.ASC), limit = 10)
            val listAsc = capture { backend ->
                backend.list(QueryAdmission.Trusted.list(listQuery, schema)).toList()
            }
            listAsc.sortJson.assert().isEqualTo("""{"aggregate_id": 1, "_id": 1}""")
        }
    }

    @Test
    fun `cross-tenant cursor position on a pinned tenant preserves exact keyset comparison while keeping _id sort`() {
        val pinned = TenantIdFilter("t0")
        val captured = captureKeyset(
            pinned,
            sort("aggregateId" to Sort.Direction.ASC),
            after = listOf("id-0010", "t1"),
        )
        captured.sortJson.assert().isEqualTo("""{"_id": 1}""")
        // Must compare aggregate_id and tenant_id directly so "t0" vs "t1" tie-breaking stays exact.
        captured.filterJson.assert()
            .contains("""{"aggregate_id": {"${'$'}gt": "id-0010"}}""")
            .contains("""{"tenant_id": {"${'$'}gt": "t1"}}""")

        // Default order [tenantId ASC, aggregateId ASC] keeps the foreign `_id` key so MongoDB intersects to empty.
        val defaultForeign = captureKeyset(pinned, emptyList(), after = listOf("t1", "id-0010"))
        defaultForeign.sortJson.assert().isEqualTo("""{"_id": 1}""")
        defaultForeign.filterJson.assert().contains("""{"_id": {"${'$'}gt": {"t": "t1", "a": "id-0010"}}}""")
    }

    @Test
    fun `pinned-tenant sort drops fields after unique aggregateId from sort while keeping exact keyset filter`() {
        val pinned = TenantIdFilter("t0")
        val withTrailing = sort("aggregateId" to Sort.Direction.ASC, "state.status" to Sort.Direction.DESC)
        val page1 = captureKeyset(pinned, withTrailing, after = null)
        page1.sortJson.assert().isEqualTo("""{"_id": 1}""")

        val page2 = captureKeyset(pinned, withTrailing, after = listOf("id-0010", "S1", "t0"))
        page2.sortJson.assert().isEqualTo("""{"_id": 1}""")
        page2.filterJson.assert()
            .contains("""{"_id": {"${'$'}gt": {"t": "t0", "a": "id-0010"}}}""")
            .contains("""{"state.status": {"${'$'}lt": "S1"}}""")
    }
}
