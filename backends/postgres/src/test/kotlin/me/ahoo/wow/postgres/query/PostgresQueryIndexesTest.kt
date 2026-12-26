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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.postgres.PostgresIdentifiers
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.store.QueryIndexBuild
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import javax.sql.DataSource

class PostgresQueryIndexesTest {
    private val schema = QueryTestSchemas.SCHEMA

    @Test
    fun `an index leads with the scope and keys the compiler's expressions`() {
        val index = PostgresQueryIndexes.plan(
            "shop",
            "order",
            QueryIndexPlan.of(
                schema,
                listOf(QueryIndexDeclaration("ix_order_state_name", listOf("state.name", "ownerId", "state.amount"))),
            ),
        ).single()
        // Pinned: a change here means an edit of the definition's text, which builds every declared index of every
        // deployment again, under a new name, beside the one it replaces.
        index.name.assert().isEqualTo("wow_snapshot__shop__or_ix_order_state_name__wq_353b5dd7a1e16483")
        val name = PostgresSnapshotQueryExpressions.value(QueryField("state.name"), PostgresQueryType.TEXT)
        val amount = PostgresSnapshotQueryExpressions.value(QueryField("state.amount"), PostgresQueryType.NUMERIC)
        index.ddl.assert().isEqualTo(
            "CREATE INDEX CONCURRENTLY IF NOT EXISTS \"${index.name}\" ON \"wow_snapshot__shop__order\" " +
                "(tenant_id, ($name) NULLS FIRST, owner_id NULLS FIRST, ($amount) NULLS FIRST, aggregate_id) WHERE NOT deleted",
        )
    }

    @Test
    fun `a NOT NULL system column is indexed in the order the compiler sorts it by, plainly`() {
        fun columns(vararg keys: String): String = PostgresQueryIndexes.plan(
            "shop",
            "order",
            QueryIndexPlan.of(schema, listOf(QueryIndexDeclaration("ix", keys.toList()))),
        ).single().ddl.substringAfter(" ON \"wow_snapshot__shop__order\" ").substringBefore(" WHERE ")
        val name = PostgresSnapshotQueryExpressions.value(QueryField("state.name"), PostgresQueryType.TEXT)
        // Each of the six as the compiler orders it ([PostgresSnapshotSqlCompiler.direction]): `ASC` and `DESC`, whose
        // NULLS placement only an index written without one matches. A field that may be null keeps NULLS FIRST.
        columns("lastEventTime", "state.name", "version", "firstEventTime", "deleted").assert().isEqualTo(
            "(tenant_id, last_event_time, ($name) NULLS FIRST, version, first_event_time, deleted, aggregate_id)",
        )
        columns("state.name", "lastEventTime").assert()
            .isEqualTo("(tenant_id, ($name) NULLS FIRST, last_event_time, aggregate_id)")
        columns("tenantId", "aggregateId").assert().isEqualTo("(tenant_id, tenant_id, aggregate_id)")
        columns("ownerId", "spaceId").assert()
            .isEqualTo("(tenant_id, owner_id NULLS FIRST, space_id NULLS FIRST, aggregate_id)")
    }

    @Test
    fun `descending keys after the leading one emit DESC NULLS LAST for nullable keys, DESC for NOT NULL, and match the tie-breaker (#8864)`() {
        fun plan(name: String, keys: List<String>, descending: Set<String> = emptySet()) = PostgresQueryIndexes.plan(
            "shop",
            "order",
            QueryIndexPlan.of(schema, listOf(QueryIndexDeclaration(name, keys, descending))),
        ).single()
        fun columns(keys: List<String>, descending: Set<String> = emptySet()): String =
            plan(
                "ix",
                keys,
                descending
            ).ddl.substringAfter(" ON \"wow_snapshot__shop__order\" ").substringBefore(" WHERE ")

        val name = PostgresSnapshotQueryExpressions.value(QueryField("state.name"), PostgresQueryType.TEXT)
        val amount = PostgresSnapshotQueryExpressions.value(QueryField("state.amount"), PostgresQueryType.NUMERIC)
        // Nullable descending last key -> DESC NULLS LAST + aggregate_id DESC.
        columns(listOf("state.name", "state.amount"), setOf("state.amount")).assert()
            .isEqualTo("(tenant_id, ($name) NULLS FIRST, ($amount) DESC NULLS LAST, aggregate_id DESC)")
        // NOT NULL descending last key -> plain DESC + aggregate_id DESC.
        columns(listOf("state.name", "lastEventTime"), setOf("lastEventTime")).assert()
            .isEqualTo("(tenant_id, ($name) NULLS FIRST, last_event_time DESC, aggregate_id DESC)")
        // Descending middle key, ascending last key -> tie-breaker stays ascending.
        columns(listOf("state.name", "state.amount", "lastEventTime"), setOf("state.amount")).assert()
            .isEqualTo("(tenant_id, ($name) NULLS FIRST, ($amount) DESC NULLS LAST, last_event_time, aggregate_id)")
        // Explicit aggregateId descending -> no duplicate aggregate_id tie-breaker.
        columns(listOf("state.name", "aggregateId"), setOf("aggregateId")).assert()
            .isEqualTo("(tenant_id, ($name) NULLS FIRST, aggregate_id DESC)")
        // Changing direction changes the index fingerprint.
        val asc = plan("ix_mixed", listOf("state.name", "lastEventTime"))
        val desc = plan("ix_mixed", listOf("state.name", "lastEventTime"), setOf("lastEventTime"))
        desc.name.assert().isNotEqualTo(asc.name)
    }

    /** The `events` model of `shop.order`, whose Manifest declares a single and a multiple access attribute. */
    private val events: QueryModelSchema by lazy {
        val type = AggregateType("shop", "order")
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "order",
                            state = StateManifest(Manifest.schemaRef("shop.OrderState")),
                            access = listOf(
                                AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                                AccessAttributeManifest("teams", AccessAttributeManifest.Type.STRING, multiple = true),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf("shop.OrderState" to mapOf("type" to "object")),
        )
        runBlocking {
            QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
                .compile(QuerySchemaContext(QueryModelRef.Events(type)), PostgresEventStorageAdapter)
                .schema()
        }
    }

    @Test
    fun `a log indexes each access attribute as its events are compiled, partial on the attribute holding a value`() {
        val declarations = QueryIndexDeclaration.BUILT_IN_ACCESS +
            listOf("region", "teams").map { QueryIndexDeclaration("access_$it", listOf("access.$it")) }
        val indexes = PostgresQueryIndexes.planLog("shop", "order", QueryIndexPlan.of(events, declarations))
        val log = "\"wow_log__shop__order\""
        fun value(name: String) = PostgresEventQueryExpressions.value(
            QueryField("access.$name"),
            PostgresQueryType.TEXT
        )
        indexes.map { it.name.substringBefore(QueryIndexNames.MARK) }.assert().containsExactly(
            "wow_log__shop__order_access_owner",
            "wow_log__shop__order_access_space",
            "wow_log__shop__order_access_region",
            "wow_log__shop__order_access_teams",
        )
        indexes.forEach { it.table.assert().isEqualTo(log) }
        indexes.first().ddl.assert().isEqualTo(
            "CREATE INDEX CONCURRENTLY IF NOT EXISTS \"${indexes.first().name}\" ON $log " +
                "(tenant_id, (${value("owner")}) NULLS FIRST) WHERE (${value("owner")}) IS NOT NULL",
        )
        val teams = PostgresEventQueryExpressions.node(QueryField("access.teams"))
        indexes.last().ddl.assert().isEqualTo(
            "CREATE INDEX CONCURRENTLY IF NOT EXISTS \"${indexes.last().name}\" ON $log " +
                "USING gin ($teams jsonb_path_ops) WHERE $teams IS NOT NULL",
        )
    }

    @Test
    fun `a key of many values alone is a GIN index of its node, the containments' operator class`() {
        val index = PostgresQueryIndexes.plan(
            "shop",
            "order",
            QueryIndexPlan.of(schema, listOf(QueryIndexDeclaration("ix_keywords", listOf("state.keywords")))),
        ).single()
        index.ddl.assert().isEqualTo(
            "CREATE INDEX CONCURRENTLY IF NOT EXISTS \"${index.name}\" ON \"wow_snapshot__shop__order\" " +
                "USING gin ((state #> '{keywords}') jsonb_path_ops) WHERE NOT deleted",
        )
    }

    @Test
    fun `a key the backend cannot index is refused`() {
        fun refuses(key: String) = assertThrownBy<IllegalArgumentException> {
            PostgresQueryIndexes.plan(
                "shop",
                "order",
                QueryIndexPlan.of(schema, listOf(QueryIndexDeclaration("ix", listOf(key))))
            )
        }
        refuses("state.unknown")
        refuses("state.mixed")
        // Many values beside another key: a GIN index of many values holds it alone.
        assertThrownBy<IllegalArgumentException> {
            PostgresQueryIndexes.plan(
                "shop",
                "order",
                QueryIndexPlan.of(schema, listOf(QueryIndexDeclaration("ix", listOf("state.keywords", "state.name")))),
            )
        }.hasMessageContaining("GIN")
        assertThrownBy<IllegalArgumentException> { QueryIndexDeclaration("", listOf("state.name")) }
        assertThrownBy<IllegalArgumentException> { QueryIndexDeclaration("ix", emptyList()) }
    }

    @Test
    fun `names stay within the identifier limit and distinct`() {
        val long = "x".repeat(70)
        PostgresIdentifiers.limited(long).length.assert().isEqualTo(PostgresIdentifiers.MAX_LENGTH)
        PostgresIdentifiers.limited(long + "a").assert().isNotEqualTo(PostgresIdentifiers.limited(long + "b"))
        PostgresIdentifiers.limited("short").assert().isEqualTo("short")
        PostgresSnapshotTables("a".repeat(60), "order").let { tables ->
            tables.ownerIndex.length.assert().isEqualTo(PostgresIdentifiers.MAX_LENGTH)
            tables.ownerIndex.assert().isNotEqualTo(tables.spaceIndex)
        }
    }

    @Test
    fun `the options default to managing the indexes`() {
        PostgresQueryOptions().indexDdl.assert().isEqualTo(Ddl.AUTO)
        assertThrownBy<IllegalArgumentException> { PostgresQueryOptions(fetchSize = 0) }
    }

    @Test
    fun `index names are normalized through PostgresIdentifiers part and quoted safely (#8343)`() {
        val index = PostgresQueryIndexes.plan(
            "shop",
            "order",
            QueryIndexPlan.of(schema, listOf(QueryIndexDeclaration("Access_SharedWith", listOf("state.name")))),
        ).single()
        // The declared name whole, lower case as PostgresIdentifiers.part makes it, after as much of the table as fits.
        index.name.assert().startsWith("wow_snapshot__shop__orde_access_sharedwith" + QueryIndexNames.MARK)
        index.ddl.assert().contains("IF NOT EXISTS \"${index.name}\"")
        PostgresQueryIndexes.quoteIdentifier("ix\"quoted").assert().isEqualTo("\"ix\"\"quoted\"")

        // An invalid index of a name that needs quoting: dropped first, quoted, then built.
        val executedSql = mutableListOf<String>()
        val custom = PostgresQueryIndex("ix\"quoted", index.table, index.ddl)
        fun invalidRows() = mockk<ResultSet>(relaxed = true) {
            every { next() } returnsMany listOf(true, false)
            every { getString(1) } returns custom.name
            every { getBoolean(2) } returns false
            // No build runs: the progress view's pid is null.
            every { wasNull() } returns true
        }
        val lockRows = mockk<ResultSet>(relaxed = true) {
            every { next() } returns true
            every { getBoolean(1) } returns true
        }
        val inspectQuery =
            mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } answers { invalidRows() } }
        val lockQuery = mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns lockRows }
        val ddlStatement = mockk<Statement>(relaxed = true) {
            every { execute(any()) } answers {
                executedSql += firstArg<String>()
                false
            }
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { prepareStatement(match { it.contains("pg_index") }) } returns inspectQuery
            every {
                prepareStatement(match { it.contains("pg_try_advisory_lock") || it.contains("pg_advisory_unlock") })
            } returns lockQuery
            every { createStatement() } returns ddlStatement
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }

        PostgresQueryIndexes.manage(dataSource, Ddl.AUTO, index.table, listOf(custom)).created
            .assert().containsExactly(custom.name)

        executedSql.filterNot { it.startsWith("SET ") || it.startsWith("RESET ") }.assert().containsExactly(
            "DROP INDEX CONCURRENTLY IF EXISTS \"ix\"\"quoted\"",
            index.ddl,
        )
    }

    @Test
    fun `a build that runs is answered with its session and its progress, in blocks or else in tuples`() {
        val index = PostgresQueryIndex("ix_b", "\"t\"", "CREATE INDEX CONCURRENTLY IF NOT EXISTS \"ix_b\" ON \"t\" (a)")
        fun inspect(blocksTotal: Long): QueryIndexBuild {
            val rows = mockk<ResultSet>(relaxed = true) {
                every { next() } returnsMany listOf(true, false)
                every { getString(1) } returns index.name
                every { getBoolean(2) } returns false
                every { getInt(3) } returns 42
                every { wasNull() } returns false
                every { getString(4) } returns "building index: scanning table"
                every { getLong(5) } returns 40
                every { getLong(6) } returns blocksTotal
                every { getLong(7) } returns 7
                every { getLong(8) } returns 9
            }
            val query = mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns rows }
            val connection = mockk<Connection>(relaxed = true) {
                every { autoCommit } returns true
                every { prepareStatement(any()) } returns query
            }
            val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
            return PostgresQueryIndexes.inspect(dataSource, Ddl.AUTO, index.table, listOf(index)).building.single()
        }
        inspect(blocksTotal = 100).assert()
            .isEqualTo(QueryIndexBuild("ix_b", "pid 42", "building index: scanning table", 40, 100))
        inspect(blocksTotal = 0).assert()
            .isEqualTo(QueryIndexBuild("ix_b", "pid 42", "building index: scanning table", 7, 9))
    }

    @Test
    fun `a build that fails gives the table's build lock back`() {
        val index = PostgresQueryIndex("ix_f", "\"t\"", "CREATE INDEX CONCURRENTLY IF NOT EXISTS \"ix_f\" ON \"t\" (a)")
        val prepared = mutableListOf<String>()
        val missing = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
        val held = mockk<ResultSet>(relaxed = true) {
            every { next() } returns true
            every { getBoolean(1) } returns true
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { prepareStatement(any()) } answers {
                val sql = firstArg<String>()
                prepared += sql
                mockk<PreparedStatement>(relaxed = true) {
                    every { executeQuery() } returns if (sql.contains("advisory")) held else missing
                }
            }
            every { createStatement() } returns mockk<Statement>(relaxed = true) {
                every { execute(match { it.startsWith("CREATE INDEX") }) } throws SQLException("boom", "XX000")
            }
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        assertThrownBy<SQLException> { PostgresQueryIndexes.manage(dataSource, Ddl.AUTO, index.table, listOf(index)) }
        prepared.filter { it.contains("advisory") }.map { it.substringBefore("((") }
            .assert().containsExactly("SELECT pg_try_advisory_lock", "SELECT pg_advisory_unlock")
    }
}
