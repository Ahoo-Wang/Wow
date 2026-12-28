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

import com.mongodb.client.model.Filters
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.store.QueryIndexReport
import org.bson.Document
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * MG-1: a cursor in the default order, which admission ends with the tenant and the aggregate ID, reads the snapshot
 * key's index in order, page after page, instead of sorting every document of the tenant in memory for each page.
 * The evidence is the profiler's record of the backend's own finds.
 */
class MongoSnapshotKeysetTest {
    private val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)

    @Test
    fun `a cursor in the default order reads the key's index, a page's worth of documents each page`(): Unit =
        runBlocking {
            // The profiler this reads runs on a shard's members, not on a mongos.
            assumeFalse(MongoLogFixture.sharded, "The profiler is not on a mongos.")
            val type = seeded()
            val storage = MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
            val binding = checkNotNull(storage.binding(type))
            val schema = QueryFixtures.schema(type, binding.storage)
            val namespace = "${MongoLogFixture.DATABASE}.${storage.collection(type.name)}"

            fun walk(filter: FilterExpression): List<String> = runBlocking {
                val ids = mutableListOf<String>()
                var cursor: String? = null
                do {
                    val query = CursorQuery(filter, size = PAGE, cursor = cursor)
                    val page = binding.backend.cursor(QueryAdmission.Trusted.cursor(query, schema))
                    ids += page.list.map { it.path("tenantId").stringValue() + "/" + it.path("aggregateId").stringValue() }
                    cursor = page.nextCursor
                } while (cursor != null)
                ids
            }

            database.runCommand(Document("profile", 2))
            val ofOne = try {
                walk(TenantIdFilter("t0"))
            } finally {
                database.runCommand(Document("profile", 0))
            }
            ofOne.assert().isEqualTo((0 until PER_TENANT).map { "t0/id-%04d".format(it) })
            val finds = database.getCollection("system.profile")
                .find(Filters.and(Filters.eq("ns", namespace), Filters.eq("op", "query")))
                .toList()
            finds.size.assert().isEqualTo(PER_TENANT / PAGE)
            finds.forEach { find ->
                find.getString("planSummary").assert().isEqualTo("IXSCAN { _id: 1 }")
                find.getBoolean("hasSortStage", false).assert().isFalse()
                // A page reads its own documents and the one past it, not the tenant's.
                find.get("docsExamined", Number::class.java).toLong().assert().isLessThanOrEqualTo(PAGE + 1L)
            }

            // Across tenants, the key orders the tenant before the aggregate ID, as the cursor's sort does.
            walk(MatchAllFilter).assert().isEqualTo(
                (0 until TENANTS).flatMap { tenant -> (0 until PER_TENANT).map { "t$tenant/id-%04d".format(it) } },
            )
        }

    @Test
    fun `pinned-tenant cursor sorted by aggregateId uses _id index with zero SORT`(): Unit = runBlocking {
        assumeFalse(MongoLogFixture.sharded, "The profiler is not on a mongos.")
        val type = seededWithHashedShardKey()
        val storage = MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
        val binding = checkNotNull(storage.binding(type))
        val schema = QueryFixtures.schema(type, binding.storage)
        val namespace = "${MongoLogFixture.DATABASE}.${storage.collection(type.name)}"

        val aggId = QueryField("aggregateId")
        val tenantId = QueryField("tenantId")
        val asc = Sort.Direction.ASC
        val desc = Sort.Direction.DESC
        val expectedAsc = (0 until PER_TENANT).map { "t0/id-%04d".format(it) }
        val expectedDesc = expectedAsc.reversed()

        val pinnedCases = listOf(
            listOf(Sort(aggId, asc)) to expectedAsc,
            listOf(Sort(aggId, desc)) to expectedDesc,
            listOf(Sort(aggId, asc), Sort(tenantId, asc)) to expectedAsc,
            listOf(Sort(aggId, asc), Sort(tenantId, desc)) to expectedAsc,
            listOf(Sort(aggId, desc), Sort(tenantId, asc)) to expectedDesc,
            listOf(Sort(tenantId, asc), Sort(aggId, desc)) to expectedDesc,
            listOf(Sort(tenantId, desc), Sort(aggId, asc)) to expectedAsc,
        )

        pinnedCases.forEach { (sort, expected) ->
            val (actual, finds) = profiled(namespace) {
                walkCursor(binding.backend, schema, TenantIdFilter("t0"), sort)
            }
            actual.assert().describedAs("results for $sort").isEqualTo(expected)
            finds.size.assert().describedAs("page count for $sort").isEqualTo(PER_TENANT / PAGE)
            finds.forEachIndexed { pageIndex, find ->
                find.getString("planSummary").assert().describedAs("$sort page $pageIndex planSummary")
                    .isEqualTo("IXSCAN { _id: 1 }")
                find.getBoolean("hasSortStage", false).assert().describedAs("$sort page $pageIndex hasSortStage")
                    .isFalse()
                find.get("docsExamined", Number::class.java).toLong().assert()
                    .describedAs("$sort page $pageIndex docsExamined")
                    .isLessThanOrEqualTo(PAGE + 1L)
            }
        }
    }

    @Test
    fun `trailing sort after aggregateId uses _id without SORT and foreign default cursor scans zero docs`(): Unit =
        runBlocking {
            assumeFalse(MongoLogFixture.sharded, "The profiler is not on a mongos.")
            val type = seededWithHashedShardKey()
            val storage = MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
            val binding = checkNotNull(storage.binding(type))
            val schema = QueryFixtures.schema(type, binding.storage)
            val namespace = "${MongoLogFixture.DATABASE}.${storage.collection(type.name)}"
            val expectedAsc = (0 until PER_TENANT).map { "t0/id-%04d".format(it) }

            val withTrailing = listOf(
                Sort(QueryField("aggregateId"), Sort.Direction.ASC),
                Sort(QueryField("state.status"), Sort.Direction.DESC),
            )
            val (trailingIds, trailingFinds) = profiled(namespace) {
                walkCursor(binding.backend, schema, TenantIdFilter("t0"), withTrailing)
            }
            trailingIds.assert().isEqualTo(expectedAsc)
            trailingFinds.forEach { find ->
                find.getString("planSummary").assert().isIn("IXSCAN { _id: 1 }", "IXSCAN { _id: 1 }, IXSCAN { _id: 1 }")
                find.getBoolean("hasSortStage", false).assert().isFalse()
                find.get("docsExamined", Number::class.java).toLong().assert().isLessThanOrEqualTo(2L * PAGE + 2L)
            }

            // Foreign cursor in default order intersects t0's _id range to empty: zero documents scanned.
            val t1Default = binding.backend.cursor(
                QueryAdmission.Trusted.cursor(CursorQuery(TenantIdFilter("t1"), size = PAGE), schema),
            )
            val (emptyPage, foreignFinds) = profiled(namespace) {
                binding.backend.cursor(
                    QueryAdmission.Trusted.cursor(
                        CursorQuery(TenantIdFilter("t0"), size = PAGE, cursor = t1Default.nextCursor),
                        schema,
                    ),
                )
            }
            emptyPage.list.assert().isEmpty()
            foreignFinds.single().get("docsExamined", Number::class.java).toLong().assert().isEqualTo(0L)
        }

    @Test
    fun `pinned-tenant list uses _id while unpinned and cross-tenant cursors preserve aggregateId-tenantId order`(): Unit =
        runBlocking {
            assumeFalse(MongoLogFixture.sharded, "The profiler is not on a mongos.")
            val type = seededWithHashedShardKey()
            val storage = MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
            val binding = checkNotNull(storage.binding(type))
            val schema = QueryFixtures.schema(type, binding.storage)
            val namespace = "${MongoLogFixture.DATABASE}.${storage.collection(type.name)}"

            val aggId = QueryField("aggregateId")
            val sortAsc = listOf(Sort(aggId, Sort.Direction.ASC))
            val sortDesc = listOf(Sort(aggId, Sort.Direction.DESC))
            val expectedAsc = (0 until PER_TENANT).map { "t0/id-%04d".format(it) }
            val expectedDesc = expectedAsc.reversed()

            listOf(sortAsc to expectedAsc.take(PAGE), sortDesc to expectedDesc.take(PAGE)).forEach { (sort, expected) ->
                val listQuery = ListQuery(TenantIdFilter("t0"), sort = sort, limit = PAGE)
                val (rows, finds) = profiled(namespace) {
                    binding.backend.list(QueryAdmission.Trusted.list(listQuery, schema)).toList()
                        .map { it.path("tenantId").stringValue() + "/" + it.path("aggregateId").stringValue() }
                }
                rows.assert().isEqualTo(expected)
                val find = finds.single()
                find.getString("planSummary").assert().isEqualTo("IXSCAN { _id: 1 }")
                find.getBoolean("hasSortStage", false).assert().isFalse()
                find.get("docsExamined", Number::class.java).toLong().assert().isLessThanOrEqualTo(PAGE.toLong())
            }

            // Unpinned multi-tenant cursor with sort=[aggregateId ASC] preserves true [aggregateId, tenantId] order.
            walkCursor(binding.backend, schema, MatchAllFilter, sortAsc).assert().isEqualTo(
                (0 until PER_TENANT).flatMap { i -> (0 until TENANTS).map { tenant -> "t$tenant/id-%04d".format(i) } },
            )

            // Cross-tenant cursor position passed to another pinned tenant preserves exact [aggregateId, tenantId]
            // keyset comparison: after (id-0019, t0), t1 includes id-0019 (t1 > t0); after (id-0019, t1), t0 starts
            // at id-0020 (t0 < t1).
            val t0Page1 = binding.backend.cursor(
                QueryAdmission.Trusted.cursor(CursorQuery(TenantIdFilter("t0"), sort = sortAsc, size = PAGE), schema),
            )
            val t1Page1 = binding.backend.cursor(
                QueryAdmission.Trusted.cursor(CursorQuery(TenantIdFilter("t1"), sort = sortAsc, size = PAGE), schema),
            )
            val t1AfterT0 = binding.backend.cursor(
                QueryAdmission.Trusted.cursor(
                    CursorQuery(TenantIdFilter("t1"), sort = sortAsc, size = 2, cursor = t0Page1.nextCursor),
                    schema,
                ),
            )
            t1AfterT0.list.map { it.path("tenantId").stringValue() + "/" + it.path("aggregateId").stringValue() }
                .assert().containsExactly("t1/id-0019", "t1/id-0020")
            val t0AfterT1 = binding.backend.cursor(
                QueryAdmission.Trusted.cursor(
                    CursorQuery(TenantIdFilter("t0"), sort = sortAsc, size = 2, cursor = t1Page1.nextCursor),
                    schema,
                ),
            )
            t0AfterT1.list.map { it.path("tenantId").stringValue() + "/" + it.path("aggregateId").stringValue() }
                .assert().containsExactly("t0/id-0020", "t0/id-0021")
        }

    @Test
    fun `declared index on one field serves pinned-tenant cursor and list with trailing aggregateId with zero SORT`(): Unit =
        runBlocking {
            assumeFalse(MongoLogFixture.sharded, "The profiler is not on a mongos.")
            val indexed = indexed(QueryIndexDeclaration("ix_status", listOf("state.status")))
            val scan = "IXSCAN { tenant_id: 1, state.status: 1, _id: 1 }"
            // Covers both ascending and view-engine descending `[field DESC, aggregateId DESC]` (#9479).
            listOf(Sort.Direction.ASC, Sort.Direction.DESC).forEach { dir ->
                val sort = listOf(Sort(QueryField("state.status"), dir), Sort(QueryField("aggregateId"), dir))
                val expected = byStatusAndId(dir, dir)
                val (listed, listFinds) = profiled(indexed.namespace) { indexed.firstPage(ACTIVE_OF_T0, sort) }
                listed.assert().isEqualTo(expected.take(PAGE))
                assertReadsInOrder(listFinds.single(), scan)

                val (seen, finds) = profiled(indexed.namespace) {
                    walkCursor(indexed.backend, indexed.schema, ACTIVE_OF_T0, sort)
                }
                seen.assert().isEqualTo(expected)
                finds.size.assert().isEqualTo(PER_TENANT / PAGE)
                finds.first().get("docsExamined", Number::class.java).toLong().assert().isLessThanOrEqualTo(PAGE + 1L)
                finds.forEach { find ->
                    assertReadsInOrder(find, scan)
                    find.get("docsExamined", Number::class.java).toLong().assert().isLessThan(PER_TENANT.toLong() / 3)
                }
            }
        }

    @Test
    fun `declared index naming aggregateId serves pinned-tenant list and cursor both ways with zero SORT`(): Unit =
        runBlocking {
            assumeFalse(MongoLogFixture.sharded, "The profiler is not on a mongos.")
            val asc = Sort.Direction.ASC
            val desc = Sort.Direction.DESC
            val keys = listOf("state.status", "aggregateId")
            listOf(
                Triple(
                    QueryIndexDeclaration("ix_status_id_asc", keys),
                    "IXSCAN { tenant_id: 1, state.status: 1, _id: 1, aggregate_id: 1 }",
                    listOf(asc to asc, desc to desc),
                ),
                Triple(
                    QueryIndexDeclaration("ix_status_id_desc", keys, setOf("aggregateId")),
                    "IXSCAN { tenant_id: 1, state.status: 1, _id: -1, aggregate_id: -1 }",
                    listOf(asc to desc, desc to asc),
                ),
            ).forEach { (declaration, scan, directions) ->
                val indexed = indexed(declaration)
                directions.forEach { (status, id) ->
                    val sort = listOf(Sort(QueryField("state.status"), status), Sort(QueryField("aggregateId"), id))
                    val expected = byStatusAndId(status, id)
                    val (listed, listFinds) = profiled(indexed.namespace) { indexed.firstPage(ACTIVE_OF_T0, sort) }
                    listed.assert().describedAs("list by $sort").isEqualTo(expected.take(PAGE))
                    assertReadsInOrder(listFinds.single(), scan)

                    val (seen, cursorFinds) = profiled(indexed.namespace) {
                        walkCursor(indexed.backend, indexed.schema, ACTIVE_OF_T0, sort)
                    }
                    seen.assert().describedAs("cursor by $sort").isEqualTo(expected)
                    cursorFinds.size.assert().isEqualTo(PER_TENANT / PAGE)
                    cursorFinds.forEach { find -> assertReadsInOrder(find, scan) }
                }
            }
        }

    @Test
    fun `indexes declared with and without aggregateId stand side by side without collision`(): Unit = runBlocking {
        assumeFalse(MongoLogFixture.sharded, "The profiler is not on a mongos.")
        // MongoDB refuses one definition under two names, so these two must stay distinct definitions (F4).
        val indexed = indexed(
            QueryIndexDeclaration("ix_status", listOf("state.status")),
            QueryIndexDeclaration("ix_status_id", listOf("state.status", "aggregateId")),
        )
        indexed.unsettled.assert().isEqualTo(QueryIndexReport.NONE)

        val byStatus = Sort(QueryField("state.status"), Sort.Direction.ASC)
        val byId = Sort(QueryField("aggregateId"), Sort.Direction.ASC)
        listOf(listOf(byStatus), listOf(byStatus, byId)).forEach { sort ->
            val (listed, finds) = profiled(indexed.namespace) { indexed.firstPage(ACTIVE_OF_T0, sort) }
            listed.assert().isEqualTo(byStatusAndId(Sort.Direction.ASC, Sort.Direction.ASC).take(PAGE))
            finds.single().getBoolean("hasSortStage", false).assert().isFalse()
        }
    }

    @Test
    fun `aggregateId point filter seeks _id and declared leading aggregateId index serves prefix filter`(): Unit =
        runBlocking {
            assumeFalse(MongoLogFixture.sharded, "The profiler is not on a mongos.")
            val indexed = indexed(QueryIndexDeclaration("ix_id", listOf("aggregateId")))
            val pointFilter = AndFilter(ACTIVE_OF_T0.operands + AggregateIdFilter("id-0042"))
            val (point, pointFinds) = profiled(indexed.namespace) { indexed.firstPage(pointFilter, emptyList()) }
            point.assert().containsExactly("t0/id-0042")
            pointFinds.single().get("docsExamined", Number::class.java).toLong().assert().isEqualTo(1L)

            val prefixFilter = AndFilter(ACTIVE_OF_T0.operands + StartsWithFilter(QueryField("aggregateId"), "id-004"))
            val (prefixed, prefixFinds) = profiled(indexed.namespace) { indexed.firstPage(prefixFilter, emptyList()) }
            prefixed.assert().hasSize(10)
            prefixFinds.single().getString("planSummary").assert()
                .isEqualTo("IXSCAN { tenant_id: 1, aggregate_id: 1, _id: 1 }")
            prefixFinds.single().get("docsExamined", Number::class.java).toLong().assert().isEqualTo(10L)
        }

    /** A [seeded] collection after its declared indexes were built: [unsettled] reports those that do not stand. */
    private class Indexed(
        val backend: QueryBackend,
        val schema: QueryModelSchema,
        val namespace: String,
        val unsettled: QueryIndexReport,
    )

    private suspend fun indexed(vararg declared: QueryIndexDeclaration): Indexed {
        val type = seeded()
        val storage = MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
        val binding = checkNotNull(storage.binding(type))
        val schema = QueryFixtures.schema(type, binding.storage)
        val indexes = MongoQueryIndexes.plan(type.context, type.name, QueryIndexPlan.of(schema, declared.toList()))
        storage.manageIndexes(type.name, indexes)
        return Indexed(
            binding.backend,
            schema,
            "${MongoLogFixture.DATABASE}.${storage.collection(type.name)}",
            storage.inspectIndexes(type.name, indexes),
        )
    }

    private suspend fun Indexed.firstPage(filter: FilterExpression, sort: List<Sort>): List<String> =
        backend.list(QueryAdmission.Trusted.list(ListQuery(filter, sort = sort, limit = PAGE), schema)).toList()
            .map { it.path("tenantId").stringValue() + "/" + it.path("aggregateId").stringValue() }

    /** [find] read [scan] alone, once or as the branches of a keyset's `$or`, and sorted nothing in memory. */
    private fun assertReadsInOrder(find: Document, scan: String) {
        find.getString("planSummary").split(Regex(", (?=[A-Z])")).distinct().assert().containsExactly(scan)
        find.getBoolean("hasSortStage", false).assert().isFalse()
    }

    /** The rows of `t0` by their status, then by their aggregate ID, each in its own direction. */
    private fun byStatusAndId(status: Sort.Direction, id: Sort.Direction): List<String> {
        fun Int.towards(direction: Sort.Direction): Int = if (direction == Sort.Direction.ASC) this else -this
        return (0 until PER_TENANT)
            .sortedWith(compareBy({ (it % STATUSES).towards(status) }, { it.towards(id) }))
            .map { "t0/id-%04d".format(it) }
    }

    private suspend fun <T> profiled(namespace: String, block: suspend () -> T): Pair<T, List<Document>> {
        database.getCollection("system.profile").drop()
        database.runCommand(Document("profile", 2))
        val result = try {
            block()
        } finally {
            database.runCommand(Document("profile", 0))
        }
        val finds = database.getCollection("system.profile")
            .find(Filters.and(Filters.eq("ns", namespace), Filters.eq("op", "query")))
            .toList()
        return result to finds
    }

    private suspend fun walkCursor(
        backend: QueryBackend,
        schema: QueryModelSchema,
        filter: FilterExpression,
        sort: List<Sort>,
    ): List<String> {
        val ids = mutableListOf<String>()
        var cursor: String? = null
        do {
            val query = CursorQuery(filter, sort = sort, size = PAGE, cursor = cursor)
            val page = backend.cursor(QueryAdmission.Trusted.cursor(query, schema))
            ids += page.list.map { it.path("tenantId").stringValue() + "/" + it.path("aggregateId").stringValue() }
            cursor = page.nextCursor
        } while (cursor != null)
        return ids
    }

    /** [seeded] plus the hashed shard key index `{ tenant_id: 1, aggregate_id: "hashed" }` (#11590). */
    private fun seededWithHashedShardKey(): AggregateType = seeded().also { type ->
        database.getCollection(MongoSnapshotStore.collectionName(type.context, type.name))
            .createIndex(Document("tenant_id", 1).append("aggregate_id", "hashed"))
    }

    /** [TENANTS] tenants of [PER_TENANT] snapshots each, inserted out of key order, in the store's shape. */
    private fun seeded(): AggregateType {
        val type = AggregateType("it_" + UUID.randomUUID().toString().replace("-", "").take(12), "order")
        val collection = MongoSnapshotStore.ensure(database, type.context, type.name)
        val documents = (0 until TENANTS).flatMap { tenant -> (0 until PER_TENANT).map { tenant to it } }
            .shuffled(java.util.Random(SEED))
            .map { (tenant, i) ->
                val tenantId = "t$tenant"
                val aggregateId = "id-%04d".format(i)
                Document("_id", MongoSnapshotStore.keyOf(tenantId, aggregateId))
                    .append("tenant_id", tenantId)
                    .append("aggregate_id", aggregateId)
                    .append("version", 1)
                    .append("schema_fingerprint", "it")
                    .append("state", Document("status", "S${i % STATUSES}"))
                    .append("deleted", false)
                    .append("first_event_time", 0L)
                    .append("last_event_time", i.toLong())
            }
        collection.insertMany(documents)
        return type
    }

    private companion object {
        const val TENANTS = 2
        const val PER_TENANT = 300
        const val PAGE = 20
        const val STATUSES = 7
        const val SEED = 7L
        val ACTIVE_OF_T0 = AndFilter(listOf(TenantIdFilter("t0"), DeletionFilter(DeletionState.ACTIVE)))
    }
}
