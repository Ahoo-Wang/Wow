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

import com.mongodb.ReadPreference
import com.mongodb.client.model.Accumulators
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.Sorts
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.snapshot.MongoSnapshotReads
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.StoreConfig
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

class MongoSnapshotQueryStorageTest {
    private val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)

    private fun storage(type: AggregateType, options: MongoQueryOptions = MongoQueryOptions()) =
        MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context, options)

    private fun store(type: AggregateType) =
        MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)

    private suspend fun schema(type: AggregateType): QueryModelSchema =
        QueryFixtures.schema(type, checkNotNull(storage(type).binding(type)).storage)

    @Test
    fun `admission rejects what MongoDB declines`(): Unit = runBlocking {
        val type = newType()
        store(type).createCollection(type.name)
        val schema = schema(type)
        fun rejects(filter: FilterExpression, sort: List<Sort> = emptyList()) {
            val error = runCatching { QueryAdmission.Trusted.list(ListQuery(filter, sort = sort), schema) }
                .exceptionOrNull()
            (error is QuerySchemaValidationException).assert().describedAs("$error").isTrue()
        }
        rejects(GreaterThanFilter(QueryField("state.issuedAt"), "2026-01-01T00:00:00Z"))
        rejects(EqualFilter(QueryField("state.issuedAt"), "2026-01-01T00:00:00Z"))
        rejects(MatchAllFilter, listOf(Sort(QueryField("state.issuedAt"), Sort.Direction.ASC)))
        // MongoDB cannot sort by two arrays on independent paths.
        rejects(
            MatchAllFilter,
            listOf(
                Sort(QueryField("state.keywords"), Sort.Direction.ASC),
                Sort(QueryField("state.scores"), Sort.Direction.ASC)
            )
        )
        // Full-text search needs a text index.
        rejects(SearchFilter("wow"))
        val cursor = runCatching {
            QueryAdmission.Trusted.cursor(
                CursorQuery(MatchAllFilter, sort = listOf(Sort(QueryField("state.keywords"), Sort.Direction.ASC))),
                schema
            )
        }.exceptionOrNull()
        ((cursor as QuerySchemaValidationException).violation is QueryViolation.UnsupportedCapability).assert().isTrue()
        // A date string still exists.
        QueryAdmission.Trusted.list(ListQuery(ExistsFilter(QueryField("state.issuedAt"))), schema)
        Unit
    }

    @Test
    fun `a collection not created yet is provisional and empty`(): Unit = runBlocking {
        val type = newType()
        val binding = checkNotNull(storage(type).binding(type))
        val provisional = QueryFixtures.schema(type, binding.storage)
        provisional.provisional.assert().isTrue()
        val backend = binding.backend
        val status = QueryField("state.status")
        backend.list(QueryAdmission.Trusted.list(ListQuery(EqualFilter(status, "NEW")), provisional)).toList()
            .assert().isEmpty()
        backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), provisional))
            .assert().isEqualTo(CountResult(0, exact = true))
        val exact = PagedQuery(MatchAllFilter, total = TotalMode.EXACT)
        backend.paged(QueryAdmission.Trusted.paged(exact, provisional)).let { page ->
            page.list.assert().isEmpty()
            page.total.assert().isEqualTo(0L)
        }
        backend.cursor(QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, size = 2), provisional)).list
            .assert().isEmpty()
        backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(status, "status")),
                    metrics = listOf(AggregationMetric.Count("count"))
                ),
                provisional,
            ),
        ).toList().assert().isEmpty()
        // Reading created nothing, so the store still claims the collection.
        database.listCollectionNames().into(ArrayList()).contains(storage(type).collection(type.name))
            .assert().isFalse()

        // Once the aggregate's first snapshot creates the collection, its structures prove the facts.
        store(type).save(QueryFixtures.snapshot(type, "a", """{"status":"NEW"}"""))
        QueryFixtures.schema(type, binding.storage).provisional.assert().isFalse()
    }

    @Test
    fun `the snapshot queries may read from a secondary (review R3-4-2)`(): Unit = runBlocking {
        val type = newType()
        store(type).save(QueryFixtures.snapshot(type, "a", """{"status":"NEW"}""")).written.assert().isTrue()
        val secondary = checkNotNull(
            MongoSnapshotQueryStorage(
                MongoLogFixture.client,
                MongoLogFixture.DATABASE,
                type.context,
                readPreference = ReadPreference.secondaryPreferred(),
            ).binding(type)
        ).backend
        // On a single-node replica set the read falls back to primary; on a multi-node replica set
        // a secondary may briefly lag behind the primary write before applying the oplog entry.
        val query = QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema(type))
        var rows = secondary.list(query).toList()
        val deadline = System.nanoTime() + SECONDARY_REPLICATION_WAIT_NANOS
        while (rows.isEmpty() && System.nanoTime() < deadline) {
            delay(SECONDARY_REPLICATION_POLL_MS)
            rows = secondary.list(query).toList()
        }
        rows.assert().hasSize(1)
    }

    @Test
    fun `a storage serves only its own context`(): Unit = runBlocking {
        val type = newType()
        assertThrownBy<IllegalArgumentException> { storage(type).binding(AggregateType("elsewhere", "order")) }
        storage(type).collection(type.name)
            .assert().isEqualTo(MongoSnapshotStore.collectionName(type.context, type.name))
        val elsewhere = MongoQueryIndexes.plan(
            "elsewhere",
            "order",
            QueryIndexPlan.of(schema(type), listOf(STATUS_INDEX))
        )
        assertThrownBy<IllegalArgumentException> { storage(type).manageIndexes("order", elsewhere) }
    }

    @Test
    fun `an ignore-case match at the regular expression's bound should be taken by the server`(): Unit = runBlocking {
        val type = newType()
        val store = store(type)
        val name = "Ab".repeat(4_096).dropLast(1)
        store.save(QueryFixtures.snapshot(type, "long", """{"name":"$name"}"""))
        store.save(QueryFixtures.snapshot(type, "short", """{"name":"ab"}"""))
        val binding = checkNotNull(storage(type).binding(type))
        val schema = QueryFixtures.schema(type, binding.storage)
        // 8,191 letters, each the four bytes of its class, unanchored: 32,764, the most MongoDB takes.
        val filter = ContainsFilter(QueryField("state.name"), name.uppercase(), StringComparison.CASE_INSENSITIVE)
        binding.backend.list(QueryAdmission.Trusted.list(ListQuery(filter), schema)).toList()
            .map { it.path("aggregateId").stringValue() }.assert().containsExactly("long")
    }

    @Test
    fun `a text index enables full-text search`(): Unit = runBlocking {
        val type = newType()
        val store = store(type)
        store.createCollection(type.name)
        database.getCollection(storage(type).collection(type.name)).createIndex(Indexes.text("state.name"))
        QueryFixtures.orders(type).forEach { store.save(it) }
        val binding = checkNotNull(storage(type).binding(type))
        val schema = QueryFixtures.schema(type, binding.storage)
        schema.capabilities.assert().contains(QueryCapability.FULL_TEXT_TERMS)
        binding.backend.list(QueryAdmission.Trusted.list(ListQuery(SearchFilter("delta")), schema)).toList()
            .map { it.path("aggregateId").stringValue() }.assert().containsExactly("d")
    }

    @Test
    fun `a command MongoDB stops at maxTimeMS is the query timeout`(): Unit = runBlocking {
        val type = seeded
        val backend = checkNotNull(storage(type).binding(type)).backend
        val schema = schema(type)
        val timeout = Duration.ofMillis(1)
        // A filter and a sort no index serves, so every command reads the whole collection.
        val slow = GreaterThanFilter(AMOUNT, -1)
        val byAmount = listOf(Sort(AMOUNT, Sort.Direction.DESC))
        suspend fun times(block: suspend () -> Unit) {
            val error = runCatching { block() }.exceptionOrNull()
            (error is StorageTimeoutException).assert().describedAs("$error").isTrue()
            (error as StorageTimeoutException).timeout.assert().isEqualTo(timeout)
        }
        times { backend.count(QueryAdmission.Trusted.count(CountQuery(slow), schema).withTimeout(timeout)) }
        times {
            backend.stream(
                QueryAdmission.Trusted.list(ListQuery(slow, sort = byAmount), schema).withTimeout(timeout)
            ).toList()
        }
        times {
            backend.page(
                QueryAdmission.Trusted.paged(PagedQuery(slow, sort = byAmount, total = TotalMode.EXACT), schema)
                    .withTimeout(timeout),
                PageWindow.Offset(0, 1, withTotal = true),
            )
        }
        times {
            backend.page(
                QueryAdmission.Trusted.cursor(CursorQuery(slow, sort = byAmount, size = 1), schema)
                    .withTimeout(timeout),
                PageWindow.Keyset(null, 1),
            )
        }
        times {
            val query = AggregationQuery(
                slow,
                groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
                metrics = listOf(AggregationMetric.Count("count")),
            )
            backend.aggregate(QueryAdmission.Trusted.aggregate(query, schema).withTimeout(timeout), GroupWindow.All)
                .toList()
        }
        // Without a timeout the same command runs to the end, and a bounded count stops one past its limit.
        backend.count(QueryAdmission.Trusted.count(CountQuery(slow, limit = 10), schema)).assert().isEqualTo(11L)
    }

    @Test
    fun `a collection dropped under its table's record should be neither created again nor indexed`(): Unit =
        runBlocking {
            val type = newType()
            val indexes = MongoQueryIndexes.plan(
                type.context,
                type.name,
                QueryIndexPlan.of(schema(type), listOf(STATUS_INDEX))
            )
            val snapshots = store(type)
            snapshots.prepare(type)
            snapshots.replace(
                type,
                before = null,
                after = SnapshotTable(
                    1,
                    "",
                    1,
                    rebuilding = false,
                    backfilled = false,
                    fill = SnapshotFill.SUBSCRIPTION
                ),
            ).assert().isTrue()
            database.getCollection(MongoSnapshotStore.collectionName(type.context, type.name)).drop()
            storage(type).manageIndexes(type.name, indexes).assert().isEqualTo(QueryIndexReport.NONE)
            database.listCollectionNames().toList().assert()
                .doesNotContain(MongoSnapshotStore.collectionName(type.context, type.name))
            checkNotNull(store(type).table(type)).removed.assert().isTrue()
        }

    @Test
    fun `a collection whose owner index was dropped should not be indexed, whatever the store's ddl`(): Unit = runBlocking {
        val type = newType()
        val indexes = MongoQueryIndexes.plan(
            type.context,
            type.name,
            QueryIndexPlan.of(schema(type), listOf(STATUS_INDEX)),
        )
        val snapshots = store(type)
        snapshots.prepare(type)
        snapshots.replace(
            type,
            before = null,
            after = SnapshotTable(1, "", 1, rebuilding = false, backfilled = false, fill = SnapshotFill.SUBSCRIPTION),
        ).assert().isTrue()
        database.getCollection(MongoSnapshotStore.collectionName(type.context, type.name))
            .dropIndex(MongoSnapshotStore.OWNER_INDEX)
        // Indexed, it would get its owner index too, and what was removed would be answered from again.
        Ddl.entries.forEach { ddl ->
            val storage = MongoSnapshotQueryStorage(
                MongoLogFixture.client,
                MongoLogFixture.DATABASE,
                type.context,
                storeDdl = ddl,
            )
            storage.manageIndexes(type.name, indexes).assert().describedAs("$ddl").isEqualTo(QueryIndexReport.NONE)
        }
        database.getCollection(MongoSnapshotStore.collectionName(type.context, type.name)).listIndexes()
            .map { it.getString("name") }.toList().assert().doesNotContain(MongoSnapshotStore.OWNER_INDEX)
    }

    @Test
    fun `auto creates the indexes, validate and none only look`(): Unit = runBlocking {
        val type = newType()
        val schema = schema(type)
        val indexes = MongoQueryIndexes.plan(type.context, type.name, QueryIndexPlan.of(schema, listOf(STATUS_INDEX)))
        val names = indexes.map { it.name }
        fun report(
            created: List<String> = emptyList(),
            missing: List<String> = emptyList(),
            unplanned: List<String> = emptyList()
        ) =
            QueryIndexReport(created, missing, emptyList(), emptyList(), unplanned)
        storage(
            type,
            MongoQueryOptions(Ddl.NONE)
        ).manageIndexes(type.name, indexes).assert().isEqualTo(QueryIndexReport.NONE)
        // Before the aggregate's first snapshot the collection does not exist: every index is missing.
        storage(type, MongoQueryOptions(Ddl.VALIDATE)).manageIndexes(type.name, indexes)
            .assert().isEqualTo(report(missing = names))
        storage(type).manageIndexes(type.name, indexes).assert().isEqualTo(report(created = names, missing = names))
        // auto made sure of the collection as the store does, so the store opens it.
        store(type).save(QueryFixtures.snapshot(type, "a", """{"status":"NEW"}""")).written.assert().isTrue()
        storage(type).manageIndexes(type.name, indexes).assert().isEqualTo(QueryIndexReport.NONE)
        storage(type, MongoQueryOptions(Ddl.VALIDATE)).manageIndexes(type.name, indexes)
            .assert().isEqualTo(QueryIndexReport.NONE)

        // A changed definition is another index, built beside the one it replaces, which stays until it is dropped.
        val changed = MongoQueryIndexes.plan(
            type.context,
            type.name,
            QueryIndexPlan.of(schema, listOf(QueryIndexDeclaration(STATUS_INDEX.name, listOf("state.status")))),
        )
        val changedNames = changed.map { it.name }
        changedNames.assert().doesNotContainAnyElementsOf(names)
        storage(type).manageIndexes(type.name, changed)
            .assert().isEqualTo(report(created = changedNames, missing = changedNames, unplanned = names))
        storage(type).inspectIndexes(type.name, changed).assert().isEqualTo(report(unplanned = names))
        storage(type, MongoQueryOptions(Ddl.VALIDATE)).dropUnplannedIndexes(type.name, changed).assert().isEmpty()
        storage(type).dropUnplannedIndexes(type.name, changed).assert().isEqualTo(names)
        storage(type).inspectIndexes(type.name, changed).assert().isEqualTo(QueryIndexReport.NONE)
        val collection = database.getCollection(storage(type).collection(type.name))
        collection.listIndexes().map { it.getString("name") }.toList().assert()
            .doesNotContainAnyElementsOf(names).containsAll(changedNames)
        storage(type).manageIndexes(type.name, indexes)
            .assert().isEqualTo(report(created = names, missing = names, unplanned = changedNames))
        storage(type).dropUnplannedIndexes(type.name, indexes).assert().isEqualTo(changedNames)
        // Through the stores' port: what stands, nothing to drop, and nothing answered under none.
        val mongo = MongoStore(
            StoreConfig.of("main", MongoStoreProvider.TYPE),
            MongoLogFixture.client,
            MongoLogFixture.DATABASE,
        )
        fun queryIndexes(ddl: Ddl) = checkNotNull(MongoQueries(mongo).snapshots(StoreQueryOptions.of(ddl)).indexes)
        val plan = QueryIndexPlan.of(schema, listOf(STATUS_INDEX))
        queryIndexes(Ddl.AUTO).manage(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        queryIndexes(Ddl.AUTO).inspect(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        queryIndexes(Ddl.AUTO).dropUnplanned(type, plan).assert().isEmpty()
        queryIndexes(Ddl.NONE).manage(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        queryIndexes(Ddl.NONE).inspect(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        // A collection the store created has the scope indexes already.
        val fresh = newType()
        store(fresh).createCollection(fresh.name)
        val planned = MongoQueryIndexes.plan(fresh.context, fresh.name, QueryIndexPlan.of(schema, emptyList()))
        storage(fresh, MongoQueryOptions(Ddl.VALIDATE)).manageIndexes(fresh.name, planned)
            .assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `declared ownerId and spaceId indexes on a fresh collection stand as owner_ix and space_ix (#10716)`(): Unit =
        runBlocking {
            val type = newType()
            val schema = schema(type)
            val declared = listOf(
                QueryIndexDeclaration("ix_owner", listOf("ownerId")),
                QueryIndexDeclaration("ix_space", listOf("spaceId")),
            )
            val planned = MongoQueryIndexes.plan(type.context, type.name, QueryIndexPlan.of(schema, declared))
            // Collection does not exist yet: ensure creates owner_ix/space_ix and manage maps the plan to them at once.
            storage(type).manageIndexes(type.name, planned).assert().isEqualTo(QueryIndexReport.NONE)
            storage(type, MongoQueryOptions(Ddl.VALIDATE)).manageIndexes(type.name, planned)
                .assert().isEqualTo(QueryIndexReport.NONE)
            storage(type).inspectIndexes(type.name, planned).assert().isEqualTo(QueryIndexReport.NONE)
            storage(type).dropUnplannedIndexes(type.name, planned).assert().isEmpty()
            val indexNames = database.getCollection(storage(type).collection(type.name))
                .listIndexes().map { it.getString("name") }.toList()
            val expectedNames = listOf("_id_", MongoSnapshotStore.OWNER_INDEX, MongoSnapshotStore.SPACE_INDEX)
            indexNames.assert().containsAll(expectedNames)
            indexNames.none { QueryIndexNames.isManaged(it) }.assert().isTrue()
        }

    @Test
    fun `queries use the scope indexes and the declared index`(): Unit = runBlocking {
        val type = seeded
        val schema = schema(type)
        val collection = database.getCollection(storage(type).collection(type.name))
        fun scoped(vararg filters: FilterExpression): FilterExpression =
            AndFilter(listOf(TenantIdFilter("t3"), DeletionFilter(DeletionState.ACTIVE)) + filters)
        fun filter(filter: FilterExpression): Bson {
            val admitted = QueryAdmission.Trusted.list(ListQuery(filter, limit = 10), schema)
            return MongoMatchCompiler.compile(admitted.query.filter, admitted)
        }
        fun plan(filter: FilterExpression, sort: Bson? = null): String {
            val found = collection.find(filter(filter))
            return (sort?.let(found::sort) ?: found).limit(10).explain().winningPlan()
        }

        fun backendPlan(filter: FilterExpression, sort: Bson): String {
            val scopedFilter = Filters.and(MongoSnapshotReads.tenantKeys("t3"), filter(filter))
            return collection.find(scopedFilter).sort(sort).limit(10).explain().winningPlan()
        }

        plan(scoped(OwnerIdFilter("owner-7"))).assert().contains("\"indexName\": \"owner_ix\"")
        plan(scoped(SpaceIdFilter("space-7"))).assert().contains("\"indexName\": \"space_ix\"")
        // Use owner-3 and space-3, which actually match rows in tenant t3 (i % 10 == 3), so MongoDB trial execution
        // chooses owner_ix/space_ix over real documents rather than an empty scan (#10716).
        collection.find(filter(scoped(OwnerIdFilter("owner-3")))).limit(10).toList().assert().hasSize(10)
        collection.find(filter(scoped(SpaceIdFilter("space-3")))).limit(10).toList().assert().hasSize(10)
        // Scope-filtered queries with the real `_id` tie-breaker sort (both plain and tenant-bounded backend filters)
        // must read `owner_ix` / `space_ix` directly with no in-memory SORT (scanAndOrder) stage (#10716).
        listOf(Sorts.ascending("_id"), Sorts.descending("_id")).forEach { tieSort ->
            plan(scoped(OwnerIdFilter("owner-3")), tieSort).assert()
                .contains("\"indexName\": \"owner_ix\"").doesNotContain("\"SORT\"")
            backendPlan(scoped(OwnerIdFilter("owner-3")), tieSort).assert()
                .contains("\"indexName\": \"owner_ix\"").doesNotContain("\"SORT\"")
            plan(scoped(SpaceIdFilter("space-3")), tieSort).assert()
                .contains("\"indexName\": \"space_ix\"").doesNotContain("\"SORT\"")
            backendPlan(scoped(SpaceIdFilter("space-3")), tieSort).assert()
                .contains("\"indexName\": \"space_ix\"").doesNotContain("\"SORT\"")
        }
        // Explicit sorts on owner_id / space_id with trailing `_id` tie-breaker also avoid in-memory SORT, under both
        // plain and tenant-bounded backend filters.
        listOf(Sorts.ascending("owner_id", "_id"), Sorts.descending("owner_id", "_id")).forEach { scopeSort ->
            plan(scoped(), scopeSort).assert().contains("\"indexName\": \"owner_ix\"").doesNotContain("\"SORT\"")
            backendPlan(scoped(), scopeSort).assert().contains("\"indexName\": \"owner_ix\"").doesNotContain("\"SORT\"")
        }
        listOf(Sorts.ascending("space_id", "_id"), Sorts.descending("space_id", "_id")).forEach { scopeSort ->
            plan(scoped(), scopeSort).assert().contains("\"indexName\": \"space_ix\"").doesNotContain("\"SORT\"")
            backendPlan(scoped(), scopeSort).assert().contains("\"indexName\": \"space_ix\"").doesNotContain("\"SORT\"")
        }
        plan(scoped(EqualFilter(STATUS, "S7"), GreaterThanFilter(AMOUNT, 100))).assert()
            .contains("\"indexName\": \"${STATUS_INDEX.name}${QueryIndexNames.MARK}")
        // countDocuments with a limit runs as this pipeline.
        val counted = collection.aggregate(
            listOf(
                Aggregates.match(filter(scoped(EqualFilter(STATUS, "S7")))),
                Aggregates.limit(11),
                Aggregates.group(null, Accumulators.sum("n", 1)),
            ),
        ).explain().toJson()
        counted.assert().contains("\"indexName\": \"${STATUS_INDEX.name}${QueryIndexNames.MARK}")
    }

    @Test
    fun `access filters use each attribute's index, a multikey one for a multiple attribute`(): Unit = runBlocking {
        val type = seeded
        val schema = schema(type)
        val collection = database.getCollection(storage(type).collection(type.name))
        fun plan(filter: FilterExpression): String {
            val scoped = AndFilter(listOf(TenantIdFilter("t3"), DeletionFilter(DeletionState.ACTIVE), filter))
            val admitted = QueryAdmission.Trusted.list(ListQuery(scoped, limit = 10), schema)
            return collection.find(MongoMatchCompiler.compile(admitted.query.filter, admitted)).limit(10).explain()
                .winningPlan()
        }
        val dept = "\"indexName\": \"${DEPT_INDEX.name}${QueryIndexNames.MARK}"
        val region = "\"indexName\": \"${REGION_INDEX.name}${QueryIndexNames.MARK}"

        plan(EqualFilter(DEPT, "D7")).assert().contains(dept)
        plan(InFilter(DEPT, listOf("D7", "D8"))).assert().contains(dept)
        plan(StartsWithFilter(DEPT, "D1")).assert().contains(dept)
        plan(EqualFilter(REGION, "K7")).assert().contains(region)
        plan(InFilter(REGION, listOf("K7", "K8"))).assert().contains(region)
        plan(ContainsAllFilter(REGION, listOf("K7", "R7"))).assert().contains(region)
        // A policy ORs its branches: each takes its own attribute's index.
        plan(OrFilter(listOf(EqualFilter(DEPT, "D7"), EqualFilter(REGION, "K7"))))
            .assert().contains(dept).contains(region)
    }

    @Test
    fun `a query of one tenant in the default order reads the key's index, the tenant's range of it`(): Unit = runBlocking {
        // Decision D277: no index but `_id_` holds the key; the backend bounds it to the tenant and sorts by it.
        val type = seeded
        val schema = schema(type)
        val collection = database.getCollection(storage(type).collection(type.name))
        val admitted = QueryAdmission.Trusted.list(ListQuery(TenantIdFilter("t3"), limit = 10), schema)
        val filter = Filters.and(
            MongoSnapshotReads.tenantKeys("t3"),
            MongoMatchCompiler.compile(admitted.query.filter, admitted)
        )
        val found = collection.find(filter).sort(Sorts.ascending("_id")).limit(10)
        found.explain().winningPlan().assert().contains("\"indexName\": \"_id_\"").doesNotContain("\"SORT\"")
        found.map { it.getString("tenant_id") }.toList().assert().hasSize(10).allMatch { it == "t3" }
    }

    /**
     * The winning plan JSON: on a sharded cluster, `queryPlanner.winningPlan.shards[*]` carries each shard's
     * `winningPlan` beside its `rejectedPlans`, so walking the outer document would match rejected `SORT` plans.
     */
    private fun Document.winningPlan(): String {
        val plan = get("queryPlanner", Document::class.java).get("winningPlan", Document::class.java)
        val shards = plan.getList("shards", Document::class.java)
        return if (shards.isNullOrEmpty()) {
            plan.toJson()
        } else {
            shards.joinToString(",") { it.get("winningPlan", Document::class.java).toJson() }
        }
    }

    private companion object {
        val STATUS = QueryField("state.status")
        val AMOUNT = QueryField("state.amount")
        val STATUS_INDEX = QueryIndexDeclaration("ix_order_state_status", listOf("state.status", "state.amount"))
        val DEPT = QueryField("access.dept")
        val REGION = QueryField("access.region")
        val DEPT_INDEX = QueryIndexDeclaration("access_dept", listOf("access.dept"))
        val REGION_INDEX = QueryIndexDeclaration("access_region", listOf("access.region"))
        const val DOCUMENTS = 200_000
        const val BATCH = 10_000

        fun newType(): AggregateType =
            AggregateType("it_" + UUID.randomUUID().toString().replace("-", "").take(12), "order")

        /**
         * One aggregate type of [DOCUMENTS] snapshots, written in the store's shape, over ten tenants, 500 owners, 300
         * spaces and 50 statuses, every 20th deleted, with the declared status index.
         */
        val seeded: AggregateType by lazy {
            val type = newType()
            val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            val collection = MongoSnapshotStore.ensure(database, type.context, type.name)
            for (batch in (0 until DOCUMENTS).chunked(BATCH)) {
                collection.insertMany(
                    batch.map { i ->
                        Document("_id", MongoSnapshotStore.keyOf(type.ref("t${i % 10}", "id-$i")))
                            .append("tenant_id", "t${i % 10}")
                            .append("aggregate_id", "id-$i")
                            .append("version", 1)
                            .append("schema_fingerprint", "it")
                            .append("state", Document("status", "S${i % 50}").append("amount", i).append("name", "n$i"))
                            .append("owner_id", "owner-${i % 500}")
                            .append("space_id", "space-${i % 300}")
                            .append("deleted", i % 20 == 0)
                            .append("first_event_time", 0L)
                            .append("last_event_time", i.toLong())
                            .append(
                                "access",
                                Document("dept", "D${i % 40}").append("region", listOf("R${i % 30}", "K${i % 5000}")),
                            )
                    },
                )
            }
            val schema = runBlocking {
                val storage = MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
                QueryFixtures.schema(type, checkNotNull(storage.binding(type)).storage)
            }
            MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
                .manageIndexes(
                    type.name,
                    MongoQueryIndexes.plan(
                        type.context,
                        type.name,
                        QueryIndexPlan.of(schema, listOf(STATUS_INDEX, DEPT_INDEX, REGION_INDEX)),
                    ),
                )
            type
        }

        private const val SECONDARY_REPLICATION_WAIT_NANOS = 5_000_000_000L
        private const val SECONDARY_REPLICATION_POLL_MS = 50L
    }
}
