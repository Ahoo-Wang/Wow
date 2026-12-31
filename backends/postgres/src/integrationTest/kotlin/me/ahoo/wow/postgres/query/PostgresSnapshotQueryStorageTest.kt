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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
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
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.facet
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

class PostgresSnapshotQueryStorageTest {
    private fun newType(): AggregateType =
        AggregateType("it_" + UUID.randomUUID().toString().replace("-", "").take(12), "order")

    private fun storage(type: AggregateType, options: PostgresQueryOptions = PostgresQueryOptions()) =
        PostgresSnapshotQueryStorage(PostgresFixture.dataSource, type.context, options).also {
            PostgresFixture.snapshotStore(type.context).createTable(type.name)
        }

    private suspend fun schema(type: AggregateType): QueryModelSchema =
        QueryFixtures.schema(type, PostgresSnapshotStorageAdapter)

    @Test
    fun `admission rejects what PostgreSQL declines`(): Unit = runBlocking {
        val type = newType()
        val schema = schema(type)
        fun rejects(filter: FilterExpression, sort: List<Sort> = emptyList()) {
            val error = runCatching { QueryAdmission.Trusted.list(ListQuery(filter, sort = sort), schema) }
                .exceptionOrNull()
            val violation = (error as QuerySchemaValidationException).violation
            (violation is QueryViolation.UnsupportedCapability).assert().describedAs("$violation").isTrue()
        }
        rejects(GreaterThanFilter(QueryField("state.issuedAt"), "2026-01-01T00:00:00Z"))
        rejects(EqualFilter(QueryField("state.issuedAt"), "2026-01-01T00:00:00Z"))
        rejects(EqualFilter(QueryField("state.mixed"), "one"))
        rejects(MatchAllFilter, listOf(Sort(QueryField("state.keywords"), Sort.Direction.ASC)))
        rejects(MatchAllFilter, listOf(Sort(QueryField("state.issuedAt"), Sort.Direction.ASC)))
        assertThrownBy<QuerySchemaValidationException> {
            QueryAdmission.Trusted.list(ListQuery(SearchFilter("wow")), schema)
        }
        // A date string and a value of mixed types still exist.
        val both = AndFilter(
            listOf(ExistsFilter(QueryField("state.issuedAt")), ExistsFilter(QueryField("state.mixed"))),
        )
        QueryAdmission.Trusted.list(ListQuery(both), schema)
        Unit
    }

    @Test
    fun `a table not created yet is provisional and empty`(): Unit = runBlocking {
        val type = newType()
        val binding = checkNotNull(PostgresSnapshotQueryStorage(PostgresFixture.dataSource, type.context).binding(type))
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

        // Once the aggregate's first snapshot creates the table, its catalog proves the facts.
        PostgresFixture.snapshotStore(type.context).save(QueryFixtures.snapshot(type, "a", """{"status":"NEW"}"""))
        QueryFixtures.schema(type, binding.storage).provisional.assert().isFalse()
    }

    @Test
    fun `a column of another type proves only presence`(): Unit = runBlocking {
        val type = newType()
        val table = storage(type).table(type.name)
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("ALTER TABLE $table ALTER COLUMN version TYPE text") }
        }
        // A store that checks refuses a table of another column type (#8546); one under none reads what it finds.
        val unchecked =
            PostgresSnapshotQueryStorage(PostgresFixture.dataSource, type.context, PostgresQueryOptions(Ddl.NONE))
        val schema = QueryFixtures.schema(type, checkNotNull(unchecked.binding(type)).storage)
        checkNotNull(schema.field(QueryField("version"))).capabilities
            .assert().containsExactly(QueryCapability.PRESENCE)
        checkNotNull(schema.field(QueryField("state.status"))).capabilities
            .assert().contains(QueryCapability.CURSOR_SORT)
    }

    @Test
    fun `a storage serves only its own context`() {
        val type = newType()
        assertThrownBy<IllegalArgumentException> { storage(type).binding(AggregateType("elsewhere", "order")) }
        storage(type).table(type.name).assert().isEqualTo(PostgresSnapshotTables(type.context, type.name).snapshot)
    }

    @Test
    fun `a statement PostgreSQL cancels at the timeout is the query timeout`(): Unit = runBlocking {
        val type = newType()
        val storage = storage(type)
        seed(storage.table(type.name), ROWS)
        val backend = storage.binding(type)!!.backend
        val schema = schema(type)
        val timeout = Duration.ofMillis(1)
        // A filter no index serves, so every statement reads the whole table.
        val slow = GreaterThanFilter(QueryField("state.amount"), -1)
        suspend fun times(block: suspend () -> Unit) {
            val error = runCatching { block() }.exceptionOrNull()
            (error is StorageTimeoutException).assert().describedAs("$error").isTrue()
            (error as StorageTimeoutException).timeout.assert().isEqualTo(timeout)
        }
        times { backend.count(QueryAdmission.Trusted.count(CountQuery(slow), schema).withTimeout(timeout)) }
        times {
            backend.stream(
                QueryAdmission.Trusted.list(
                    ListQuery(slow, sort = listOf(Sort(QueryField("state.amount"), Sort.Direction.DESC))),
                    schema
                ).withTimeout(timeout)
            ).toList()
        }
        times {
            backend.page(
                QueryAdmission.Trusted.paged(PagedQuery(slow, total = TotalMode.EXACT), schema).withTimeout(timeout),
                PageWindow.Offset(0, 1, withTotal = true),
            )
        }
        times {
            val query = AggregationQuery(
                slow,
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(AggregationMetric.Count("count")),
            )
            backend.aggregate(QueryAdmission.Trusted.aggregate(query, schema).withTimeout(timeout), GroupWindow.All)
                .toList()
        }
        // Without a timeout the same statement runs to the end.
        backend.count(QueryAdmission.Trusted.count(CountQuery(slow, limit = 10), schema)).assert().isEqualTo(11L)
    }

    @Test
    fun `a query of a table dropped under a running node should be refused by name, never answered as empty`(): Unit =
        runBlocking {
            val type = newType()
            val store = PostgresStore(StoreConfig("orders", PostgresStoreProvider.TYPE), PostgresFixture.dataSource)
            val queries = checkNotNull(checkNotNull(store.facet<StoreQueries>()).snapshots(StoreQueryOptions.DEFAULT))
            val backend = checkNotNull(queries.binding(type)).backend
            val snapshots = store.snapshots(type.context) as PostgresSnapshotStore
            snapshots.prepare(type)
            snapshots.replace(type, null, SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
            val counted = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema(type))
            backend.count(counted).assert().isZero()
            val table = PostgresSnapshotTables(type.context, type.name)
            PostgresFixture.dataSource.connection.use { connection ->
                connection.createStatement().use { it.execute("DROP TABLE ${table.snapshot}") }
            }
            val refused = runCatching { backend.count(counted) }.exceptionOrNull()
            refused.assert().isInstanceOf(QueryDatasetUnavailableException::class.java)
            refused!!.message.assert().contains("[$type]").contains("removed from their store")
                .doesNotContain("generation")
            runCatching { backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema(type))).toList() }
                .exceptionOrNull().assert().isInstanceOf(QueryDatasetUnavailableException::class.java)
            // The query that missed it recorded it: the store serves it no more.
            checkNotNull(snapshots.table(type)).removed.assert().isTrue()
            // One with no record does not exist yet: empty, as before, and the query makes no table for it.
            val unclaimed = AggregateType(type.context, "unclaimed")
            checkNotNull(queries.binding(unclaimed)).backend
                .count(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema(unclaimed))).assert().isZero()
            val made = PostgresSnapshotTables(type.context, unclaimed.name).base
            PostgresFixture.dataSource.connection.use { PostgresFormat.tableExists(it, made) }.assert().isFalse()
        }

    @Test
    fun `a table dropped under its record should be neither created again nor indexed`(): Unit = runBlocking {
        val type = newType()
        val declared = listOf(QueryIndexDeclaration("ix_removed_state_status", listOf("state.status")))
        val plan = QueryIndexPlan.of(schema(type), declared)
        PostgresSnapshotStore(PostgresFixture.dataSource, type.context).let { snapshots ->
            snapshots.prepare(type)
            snapshots.replace(type, null, SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
        }
        val table = PostgresSnapshotTables(type.context, type.name)
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("DROP TABLE ${table.snapshot}") }
        }
        val store = PostgresStore(StoreConfig("removed", PostgresStoreProvider.TYPE), PostgresFixture.dataSource)
        val indexes = checkNotNull(
            checkNotNull(store.facet<StoreQueries>()).snapshots(StoreQueryOptions.DEFAULT)?.indexes,
        )
        indexes.prepare(type)
        indexes.manage(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        // Read from the catalog alone: the removed table holds no index, and nothing is made for it.
        indexes.inspect(type, plan).missing.assert().hasSize(1)
        indexes.dropUnplanned(type, plan).assert().isEmpty()
        PostgresFixture.dataSource.connection.use { PostgresFormat.tableExists(it, table.base) }.assert().isFalse()
    }

    @Test
    fun `prepare under ddl none still refuses a snapshot table recorded in another format`() {
        val type = newType()
        PostgresSnapshotStore(PostgresFixture.dataSource, type.context).createTable(type.name)
        val table = PostgresSnapshotTables(type.context, type.name)
        PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE ${PostgresFormat.TABLE} SET version = version + 1 WHERE structure = ?")
                .use { update ->
                    update.setString(1, table.base)
                    update.executeUpdate().assert().isEqualTo(1)
                }
        }
        val noneStore = PostgresStore(
            StoreConfig("none-format", PostgresStoreProvider.TYPE, ddl = Ddl.NONE),
            PostgresFixture.dataSource,
        )
        val noneIndexes = checkNotNull(
            checkNotNull(noneStore.facet<StoreQueries>()).snapshots(StoreQueryOptions.of(Ddl.NONE))?.indexes,
        )
        runCatching { noneIndexes.prepare(type) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `auto creates the declared indexes, validate and none only look`(): Unit = runBlocking {
        val type = newType()
        val schema = schema(type)
        val declared = listOf(QueryIndexDeclaration("ix_order_state_status", listOf("state.status", "state.amount")))
        val indexes = PostgresQueryIndexes.plan(type.context, type.name, QueryIndexPlan.of(schema, declared))
        fun manage(storage: PostgresSnapshotQueryStorage, planned: List<PostgresQueryIndex> = indexes) =
            storage.manageIndexes(type.name, planned)
        fun report(
            created: List<String> = emptyList(),
            missing: List<String> = emptyList(),
            invalid: List<String> = emptyList(),
            unplanned: List<String> = emptyList(),
        ) = QueryIndexReport(created, missing, invalid, emptyList(), unplanned)
        manage(storage(type, PostgresQueryOptions(Ddl.NONE))).assert().isEqualTo(QueryIndexReport.NONE)
        val name = indexes.single().name
        manage(storage(type, PostgresQueryOptions(Ddl.VALIDATE))).assert().isEqualTo(report(missing = listOf(name)))
        manage(storage(type)).assert().isEqualTo(report(created = listOf(name), missing = listOf(name)))
        manage(storage(type)).assert().isEqualTo(QueryIndexReport.NONE)
        manage(storage(type, PostgresQueryOptions(Ddl.VALIDATE))).assert().isEqualTo(QueryIndexReport.NONE)
        // A plan that no longer names it: it stands, unplanned, until it is dropped.
        manage(storage(type), emptyList()).assert().isEqualTo(report(unplanned = listOf(name)))

        // An index a failed concurrent build left invalid is reported, and rebuilt by auto.
        invalidate(name)
        manage(storage(type, PostgresQueryOptions(Ddl.VALIDATE))).assert().isEqualTo(report(invalid = listOf(name)))
        manage(storage(type)).assert().isEqualTo(report(created = listOf(name), invalid = listOf(name)))
        manage(storage(type, PostgresQueryOptions(Ddl.VALIDATE))).assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `queries use the scope indexes and the declared expression index`(): Unit = runBlocking {
        val type = newType()
        val storage = storage(type)
        val schema = schema(type)
        val indexes = PostgresQueryIndexes.plan(
            type.context,
            type.name,
            QueryIndexPlan.of(
                schema,
                listOf(QueryIndexDeclaration("ix_order_state_status", listOf("state.status", "state.amount"))),
            ),
        )
        storage.manageIndexes(type.name, indexes)
        seed(storage.table(type.name), ROWS)
        val tables = PostgresSnapshotTables(type.context, type.name)
        val compiler = PostgresSnapshotSqlCompiler(storage.table(type.name))
        fun scoped(vararg filters: FilterExpression): FilterExpression =
            AndFilter(listOf(TenantIdFilter("t3"), DeletionFilter(DeletionState.ACTIVE)) + filters)
        fun plan(filter: FilterExpression): String =
            explain(compiler.list(QueryAdmission.Trusted.list(ListQuery(filter, limit = 10), schema)))
        fun sortedPlan(filter: FilterExpression, sort: List<Sort> = emptyList()): String {
            val query = ListQuery(filter, sort = sort, limit = 10)
            return explainNoSort(compiler.list(QueryAdmission.Trusted.list(query, schema)))
        }

        plan(scoped(OwnerIdFilter("owner-7"))).assert().contains(tables.ownerIndex)
        plan(scoped(SpaceIdFilter("space-7"))).assert().contains(tables.spaceIndex)
        // Use owner-3 and space-3, which match rows in tenant t3 (i % 10 == 3), and prove scope-filtered and
        // scope-sorted queries with tie-breaker ordering read `owner_ix` / `space_ix` directly in both directions
        // with no Sort node (PostgreSQL parity with MongoDB #10716).
        val backend = checkNotNull(storage.binding(type)).backend
        backend.list(QueryAdmission.Trusted.list(ListQuery(scoped(OwnerIdFilter("owner-3")), limit = 10), schema))
            .toList().assert().hasSize(10)
        backend.list(QueryAdmission.Trusted.list(ListQuery(scoped(SpaceIdFilter("space-3")), limit = 10), schema))
            .toList().assert().hasSize(10)
        sortedPlan(scoped(OwnerIdFilter("owner-3"))).assert()
            .contains("Index Scan using ${tables.ownerIndex}").doesNotContain("Sort")
        sortedPlan(scoped(OwnerIdFilter("owner-3")), listOf(Sort(QueryField("aggregateId"), Sort.Direction.DESC)))
            .assert().contains("Index Scan Backward using ${tables.ownerIndex}").doesNotContain("Sort")
        sortedPlan(scoped(SpaceIdFilter("space-3"))).assert()
            .contains("Index Scan using ${tables.spaceIndex}").doesNotContain("Sort")
        sortedPlan(scoped(SpaceIdFilter("space-3")), listOf(Sort(QueryField("aggregateId"), Sort.Direction.DESC)))
            .assert().contains("Index Scan Backward using ${tables.spaceIndex}").doesNotContain("Sort")
        sortedPlan(scoped(), listOf(Sort(QueryField("ownerId"), Sort.Direction.ASC))).assert()
            .contains("Index Scan using ${tables.ownerIndex}").doesNotContain("Sort")
        sortedPlan(scoped(), listOf(Sort(QueryField("ownerId"), Sort.Direction.DESC))).assert()
            .contains("Index Scan Backward using ${tables.ownerIndex}").doesNotContain("Sort")
        sortedPlan(scoped(), listOf(Sort(QueryField("spaceId"), Sort.Direction.ASC))).assert()
            .contains("Index Scan using ${tables.spaceIndex}").doesNotContain("Sort")
        sortedPlan(scoped(), listOf(Sort(QueryField("spaceId"), Sort.Direction.DESC))).assert()
            .contains("Index Scan Backward using ${tables.spaceIndex}").doesNotContain("Sort")
        plan(scoped(EqualFilter(QueryField("state.status"), "S7"), GreaterThanFilter(QueryField("state.amount"), 100)))
            .assert().contains(indexes.single().name)
        val counted = QueryAdmission.Trusted.count(
            CountQuery(scoped(EqualFilter(QueryField("state.status"), "S7")), 10),
            schema
        )
        explain(compiler.count(counted, counted.query.filter, 11)).assert().contains(indexes.single().name)
    }

    @Test
    fun `access filters use each attribute's index, a B-tree of a single one and a GIN index of a multiple one`(): Unit =
        runBlocking {
            val type = newType()
            val storage = storage(type)
            val schema = schema(type)
            val indexes = PostgresQueryIndexes.plan(
                type.context,
                type.name,
                QueryIndexPlan.of(
                    schema,
                    listOf(
                        QueryIndexDeclaration("access_dept", listOf("access.dept")),
                        QueryIndexDeclaration("access_region", listOf("access.region")),
                    ),
                ),
            )
            storage.manageIndexes(type.name, indexes)
            seed(storage.table(type.name), ROWS)
            val (dept, region) = indexes.map { it.name }
            val compiler = PostgresSnapshotSqlCompiler(storage.table(type.name))
            fun scoped(vararg filters: FilterExpression): FilterExpression =
                AndFilter(listOf(TenantIdFilter("t3"), DeletionFilter(DeletionState.ACTIVE)) + filters)
            fun plan(filter: FilterExpression): String =
                explain(compiler.list(QueryAdmission.Trusted.list(ListQuery(scoped(filter), limit = 10), schema)))
            val single = QueryField("access.dept")
            val multiple = QueryField("access.region")

            plan(EqualFilter(single, "D7")).assert().contains(dept)
            plan(InFilter(single, listOf("D7", "D8"))).assert().contains(dept)
            plan(StartsWithFilter(single, "D1")).assert().contains(dept)
            // Many values are found through the GIN index. A list keeps the key's order, and PostgreSQL keeps no
            // statistics of a containment, so for a page it may walk the key instead; an exact count reads every match.
            fun count(filter: FilterExpression): String {
                val counted = QueryAdmission.Trusted.count(CountQuery(scoped(filter), 10), schema)
                return explain(compiler.count(counted, counted.query.filter, null))
            }
            count(EqualFilter(multiple, "K7")).assert().contains(region)
            count(InFilter(multiple, listOf("K7", "K8"))).assert().contains(region)
            count(ContainsAllFilter(multiple, listOf("K7", "R7"))).assert().contains(region)
            // A policy ORs its branches: each takes its own attribute's index.
            count(OrFilter(listOf(EqualFilter(single, "D7"), EqualFilter(multiple, "K7")))).assert()
                .contains(dept).contains(region)
        }

    private fun explain(statement: SqlStatement): String = PostgresFixture.dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            connection.createStatement().use { it.execute("SET LOCAL enable_seqscan = off") }
            SqlStatement("EXPLAIN " + statement.sql, statement.parameters).prepare(connection).use { explain ->
                explain.executeQuery().use { rows ->
                    buildString { while (rows.next()) appendLine(rows.getString(1)) }
                }
            }
        } finally {
            connection.rollback()
            connection.autoCommit = true
        }
    }

    private fun explainNoSort(statement: SqlStatement): String = PostgresFixture.dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            connection.createStatement().use {
                it.execute("SET LOCAL enable_sort = off")
                it.execute("SET LOCAL enable_seqscan = off")
            }
            val explained = SqlStatement("EXPLAIN (COSTS OFF) " + statement.sql, statement.parameters)
            explained.prepare(connection).use { explain ->
                explain.executeQuery().use { rows ->
                    buildString { while (rows.next()) appendLine(rows.getString(1)) }
                }
            }
        } finally {
            connection.rollback()
            connection.autoCommit = true
        }
    }

    private fun invalidate(index: String) {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE pg_index SET indisvalid = false WHERE indexrelid = ?::regclass").use {
                it.setString(1, "\"$index\"")
                it.executeUpdate()
            }
        }
    }

    /** [rows] snapshots of `order` over ten tenants, 500 owners, 300 spaces and 50 statuses; every 20th deleted. */
    private fun seed(table: String, rows: Int) {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    INSERT INTO $table (tenant_id, aggregate_id, version, schema_fingerprint, state,
                        owner_id, space_id, deleted, first_event_time, last_event_time, access, append_id)
                    SELECT 't' || (i % 10), 'id-' || i, 1, 'it',
                        jsonb_build_object('status', 'S' || (i % 50), 'amount', i, 'name', 'n' || i),
                        'owner-' || (i % 500), 'space-' || (i % 300), i % 20 = 0, 0, i,
                        jsonb_build_object('dept', 'D' || (i % 40), 'region', jsonb_build_array('R' || (i % 30), 'K' || (i % 5000))),
                        'append-' || i
                    FROM generate_series(1, $rows) AS i
                    """.trimIndent(),
                )
                statement.execute("ANALYZE $table")
            }
        }
    }

    private companion object {
        const val ROWS = 200_000
    }
}
