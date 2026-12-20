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

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.node.ObjectNode

/**
 * On PostgreSQL 18, which records not-null constraints in `pg_constraint`, a table column whose `attnotnull` is true
 * may still hold NULL: a constraint added `NOT VALID` over rows holding NULL, and a parent's `NO INHERIT` one, whose
 * children's rows a read of the parent holds; and, on every version, a foreign partition's. A dataset over each reads
 * the column as a view's: `isNull` offered and answered, NULLs ordered as the protocol orders them, a cursor over
 * every row (#9993). The module's other tests run PostgreSQL 17, where neither can be written.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresDatasetUnprovenNotNullIntegrationTest {
    private val container = PostgreSQLContainer(POSTGRES_18)
    private lateinit var dataSource: HikariDataSource
    private val bindings by lazy { PostgresDatasetBindings(dataSource, PostgresDatasetOptions(SCHEMA)) }

    @BeforeAll
    fun createTables() {
        container.start()
        dataSource = HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = container.jdbcUrl
                username = container.username
                password = container.password
                maximumPoolSize = 2
            },
        )
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                listOf(
                    "CREATE SCHEMA $SCHEMA",
                    "CREATE TABLE $SCHEMA.$NOT_VALID (id text NOT NULL, tenant_id text NOT NULL, city text)",
                    "INSERT INTO $SCHEMA.$NOT_VALID VALUES $ROWS",
                    "ALTER TABLE $SCHEMA.$NOT_VALID ADD CONSTRAINT city_present NOT NULL city NOT VALID",
                    "CREATE TABLE $SCHEMA.$NO_INHERIT (id text NOT NULL, tenant_id text NOT NULL, " +
                        "city text NOT NULL NO INHERIT)",
                    "CREATE TABLE $SCHEMA.${NO_INHERIT}_child () INHERITS ($SCHEMA.$NO_INHERIT)",
                    "INSERT INTO $SCHEMA.$NO_INHERIT VALUES ('o1', 't1', 'A'), ('o3', 't1', 'B')",
                    "INSERT INTO $SCHEMA.${NO_INHERIT}_child VALUES ('o2', 't1', NULL), ('o4', 't1', NULL)",
                    // Children that hold the NOT NULL of their own: proven, the parent's NO INHERIT notwithstanding.
                    "CREATE TABLE $SCHEMA.$OWN_NOT_NULL (id text NOT NULL, tenant_id text NOT NULL, " +
                        "city text NOT NULL NO INHERIT)",
                    "CREATE TABLE $SCHEMA.${OWN_NOT_NULL}_child (city text NOT NULL) INHERITS ($SCHEMA.$OWN_NOT_NULL)",
                    "INSERT INTO $SCHEMA.$OWN_NOT_NULL VALUES ('o1', 't1', 'A')",
                    "INSERT INTO $SCHEMA.${OWN_NOT_NULL}_child VALUES ('o3', 't1', 'B')",
                    // A foreign partition, whose NOT NULL PostgreSQL does not enforce (a wrapper without a handler:
                    // a catalog entry, no rows to read).
                    "CREATE FOREIGN DATA WRAPPER unproven_fdw",
                    "CREATE SERVER unproven_server FOREIGN DATA WRAPPER unproven_fdw",
                    "CREATE TABLE $SCHEMA.$FOREIGN_PARTITION (id text NOT NULL, tenant_id text NOT NULL, " +
                        "city text NOT NULL) PARTITION BY LIST (tenant_id)",
                    "CREATE FOREIGN TABLE $SCHEMA.${FOREIGN_PARTITION}_t9 PARTITION OF $SCHEMA.$FOREIGN_PARTITION " +
                        "FOR VALUES IN ('t9') SERVER unproven_server",
                ).forEach(statement::execute)
                // What the issue suspected: the catalog says NOT NULL over rows that hold NULL.
                statement.executeQuery(
                    "SELECT bool_and(attnotnull) FROM pg_attribute WHERE attname = 'city' AND attrelid IN " +
                        "('$SCHEMA.$NOT_VALID'::regclass, '$SCHEMA.$NO_INHERIT'::regclass)",
                ).use { rows ->
                    rows.next().assert().isTrue()
                    rows.getBoolean(1).assert().isTrue()
                }
            }
        }
    }

    @AfterAll
    fun stop() {
        dataSource.close()
        container.stop()
    }

    private fun dataset(relation: String): QueryDataset = QueryDataset.of(AggregateType(CONTEXT, relation)) {
        tenant("tenant_id")
        identity("id")
        storage(WowJson.mapper.createObjectNode().put("table", "$SCHEMA.$relation"))
        listOf("id", "tenant_id", "city").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private suspend fun schemaOf(dataset: QueryDataset): QueryModelSchema {
        val datasets = QueryDatasets(listOf(dataset))
        return QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        ).schema(dataset.name, QueryModel.DATASET)
    }

    private fun ids(rows: List<ObjectNode>): List<String> = rows.map { it.path("id").stringValue() }

    private suspend fun list(relation: String, query: ListQuery): List<String> {
        val dataset = dataset(relation)
        val backend = checkNotNull(bindings.binding(dataset)).backend
        return ids(backend.list(QueryAdmission.Trusted.list(query, schemaOf(dataset))).toList())
    }

    private suspend fun walk(relation: String, direction: Sort.Direction): List<String> {
        val dataset = dataset(relation)
        val schema = schemaOf(dataset)
        val backend = checkNotNull(bindings.binding(dataset)).backend
        val read = mutableListOf<String>()
        var token: String? = null
        do {
            val query = CursorQuery(MatchAllFilter, sort = listOf(Sort(CITY, direction)), size = 1, cursor = token)
            val page = backend.cursor(QueryAdmission.Trusted.cursor(query, schema))
            read += ids(page.list)
            token = page.nextCursor
        } while (token != null && read.size <= ROW_COUNT)
        return read
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = [NOT_VALID, NO_INHERIT])
    fun `a NOT NULL the catalog states over rows holding NULL is not taken as proof`(relation: String): Unit =
        runBlocking {
            // As a view's column: isNull offered and answered, NULLs ordered as the protocol orders them.
            checkNotNull(schemaOf(dataset(relation)).field(CITY)).capabilities.assert()
                .contains(QueryCapability.PRESENCE, QueryCapability.CURSOR_SORT)
            list(relation, ListQuery(IsNullFilter(CITY))).assert().containsExactlyInAnyOrder("o2", "o4")
            val ascending = listOf(Sort(CITY, Sort.Direction.ASC), Sort(ID, Sort.Direction.ASC))
            list(relation, ListQuery(MatchAllFilter, sort = ascending)).assert().containsExactly("o2", "o4", "o1", "o3")
            walk(relation, Sort.Direction.ASC).assert().containsExactly("o2", "o4", "o1", "o3")
            walk(relation, Sort.Direction.DESC).assert().containsExactly("o3", "o1", "o4", "o2")
        }

    @Test
    fun `a foreign partition's NOT NULL is not taken as proof`(): Unit = runBlocking {
        checkNotNull(schemaOf(dataset(FOREIGN_PARTITION)).field(CITY)).capabilities.assert()
            .contains(QueryCapability.PRESENCE, QueryCapability.CURSOR_SORT)
    }

    @Test
    fun `children that hold the NOT NULL of their own keep it proven`(): Unit = runBlocking {
        checkNotNull(schemaOf(dataset(OWN_NOT_NULL)).field(CITY)).capabilities.assert()
            .contains(QueryCapability.CURSOR_SORT).doesNotContain(QueryCapability.PRESENCE)
        walk(OWN_NOT_NULL, Sort.Direction.ASC).assert().containsExactly("o1", "o3")
    }

    private companion object {
        /** The first PostgreSQL with not-null constraints in `pg_constraint`, `NOT VALID` and `NO INHERIT` ones. */
        const val POSTGRES_18 = "postgres:18-alpine"
        const val SCHEMA = "ds_unproven"
        const val CONTEXT = "unproven"
        const val NOT_VALID = "orders_not_valid"
        const val NO_INHERIT = "orders_no_inherit"
        const val OWN_NOT_NULL = "orders_own_not_null"
        const val FOREIGN_PARTITION = "orders_foreign_partition"
        const val ROW_COUNT = 4
        const val ROWS = "('o1', 't1', 'A'), ('o2', 't1', NULL), ('o3', 't1', 'B'), ('o4', 't1', NULL)"
        val CITY = QueryField("city")
        val ID = QueryField("id")
    }
}
