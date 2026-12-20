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
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.postgres.PostgresFixture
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
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * A dataset over a relation whose NULLs `pg_catalog` does not prove (a view, a materialized view, a foreign table)
 * treats each column as one that may hold NULL: `isNull` is answered, NULLs sort first ascending and last descending,
 * and a cursor walks every row, a NULL position included; so does a table's `NOT NULL` column that an inheritance
 * child dropped (#9993). A table's `NOT NULL` column answers as before.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresDatasetNullabilityIntegrationTest {
    private val schema: String = "ds_null_" + UUID.randomUUID().toString().replace("-", "").take(12)
    private val bindings by lazy { PostgresDatasetBindings(PostgresFixture.dataSource, PostgresDatasetOptions(schema)) }

    @BeforeAll
    fun createRelations() {
        val fdw = "${schema}_fdw"
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                listOf(
                    "CREATE SCHEMA \"$schema\"",
                    "CREATE TABLE \"$schema\".orders (id text NOT NULL, tenant_id text NOT NULL, city text)",
                    "INSERT INTO \"$schema\".orders VALUES ('o1', 't1', 'A'), ('o2', 't1', NULL), " +
                        "('o3', 't1', 'B'), ('o4', 't1', NULL)",
                    "CREATE VIEW \"$schema\".$VIEW AS SELECT id, tenant_id, city FROM \"$schema\".orders",
                    "CREATE MATERIALIZED VIEW \"$schema\".$MATERIALIZED AS " +
                        "SELECT id, tenant_id, city FROM \"$schema\".orders",
                    "CREATE TABLE \"$schema\".$PROVEN (id text NOT NULL, tenant_id text NOT NULL, city text NOT NULL)",
                    "INSERT INTO \"$schema\".$PROVEN VALUES ('o1', 't1', 'A'), ('o3', 't1', 'B'), ('o5', 't1', 'C')",
                    // Before PostgreSQL 18 an inheritance child may drop the NOT NULL its parent keeps (#9993).
                    "CREATE TABLE \"$schema\".$INHERITED " +
                        "(id text NOT NULL, tenant_id text NOT NULL, city text NOT NULL)",
                    "CREATE TABLE \"$schema\".${INHERITED}_child () INHERITS (\"$schema\".$INHERITED)",
                    "ALTER TABLE \"$schema\".${INHERITED}_child ALTER COLUMN city DROP NOT NULL",
                    "INSERT INTO \"$schema\".$INHERITED VALUES ('o1', 't1', 'A'), ('o3', 't1', 'B')",
                    "INSERT INTO \"$schema\".${INHERITED}_child VALUES ('o2', 't1', NULL), ('o4', 't1', NULL)",
                    // A foreign data wrapper without a handler: its tables have a catalog entry and no rows to read.
                    "CREATE FOREIGN DATA WRAPPER \"$fdw\"",
                    "CREATE SERVER \"${fdw}_server\" FOREIGN DATA WRAPPER \"$fdw\"",
                    "CREATE FOREIGN TABLE \"$schema\".$FOREIGN " +
                        "(id text NOT NULL, tenant_id text NOT NULL, city text NOT NULL) SERVER \"${fdw}_server\"",
                ).forEach(statement::execute)
            }
        }
    }

    private fun dataset(relation: String): QueryDataset = QueryDataset.of(AggregateType(CONTEXT, relation)) {
        tenant("tenant_id")
        identity("id")
        storage(WowJson.mapper.createObjectNode().put("table", "$schema.$relation"))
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

    private suspend fun capabilities(relation: String) =
        checkNotNull(schemaOf(dataset(relation)).field(CITY)).capabilities

    private fun ids(rows: List<ObjectNode>): List<String> = rows.map { it.path("id").stringValue() }

    private suspend fun list(relation: String, filter: FilterExpression, sort: List<Sort>): List<String> {
        val dataset = dataset(relation)
        val backend = checkNotNull(bindings.binding(dataset)).backend
        val query = QueryAdmission.Trusted.list(ListQuery(filter, sort = sort), schemaOf(dataset))
        return ids(backend.list(query).toList())
    }

    /** Every page of a cursor of [size] rows from [first] on, the row ids in the order the pages hold them. */
    private suspend fun walk(relation: String, sort: List<Sort>, size: Int, first: String? = null): List<String> {
        val dataset = dataset(relation)
        val schema = schemaOf(dataset)
        val backend = checkNotNull(bindings.binding(dataset)).backend
        val read = mutableListOf<String>()
        var token = first
        do {
            val query = CursorQuery(MatchAllFilter, sort = sort, size = size, cursor = token)
            val page = backend.cursor(QueryAdmission.Trusted.cursor(query, schema))
            read += ids(page.list)
            token = page.nextCursor
        } while (token != null && read.size <= ROWS)
        return read
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unproven")
    fun `isNull is offered and answered on a column whose NULLs the catalog does not prove`(relation: String): Unit =
        runBlocking {
            capabilities(relation).assert()
                .contains(QueryCapability.PRESENCE, QueryCapability.CURSOR_SORT)
            list(relation, IsNullFilter(CITY), emptyList()).assert().containsExactly("o2", "o4")
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unproven")
    fun `NULLs sort first ascending and last descending`(relation: String): Unit = runBlocking {
        list(relation, MatchAllFilter, listOf(Sort(CITY, Sort.Direction.ASC))).assert()
            .containsExactly("o2", "o4", "o1", "o3")
        list(relation, MatchAllFilter, listOf(Sort(CITY, Sort.Direction.DESC))).assert()
            .containsExactly("o3", "o1", "o4", "o2")
    }

    @ParameterizedTest(name = "{0}, page size {1}")
    @MethodSource("pageSizes")
    fun `a cursor reaches every row, through a NULL position`(relation: String, size: Int): Unit = runBlocking {
        walk(relation, listOf(Sort(CITY, Sort.Direction.ASC)), size).assert().containsExactly("o2", "o4", "o1", "o3")
        walk(relation, listOf(Sort(CITY, Sort.Direction.DESC)), size).assert().containsExactly("o3", "o1", "o4", "o2")
    }

    @Test
    fun `a cursor a release before made on a view reads on`(): Unit = runBlocking {
        walk(VIEW, listOf(Sort(ID, Sort.Direction.ASC)), 1, first = VIEW_CURSOR_AFTER_O1).assert()
            .containsExactly("o2", "o3", "o4")
    }

    @Test
    fun `a foreign table's NOT NULL column may hold NULL while its keys stay accepted`(): Unit = runBlocking {
        val schema = schemaOf(dataset(FOREIGN))
        checkNotNull(schema.field(CITY)).capabilities.assert()
            .contains(QueryCapability.PRESENCE, QueryCapability.CURSOR_SORT)
        schema.field(ID).assert().isNotNull()
    }

    @Test
    fun `a table's NOT NULL column answers as it did`(): Unit = runBlocking {
        capabilities(PROVEN).assert()
            .contains(QueryCapability.CURSOR_SORT).doesNotContain(QueryCapability.PRESENCE)
        assertThrows<QuerySchemaValidationException> { list(PROVEN, IsNullFilter(CITY), emptyList()) }
        list(PROVEN, MatchAllFilter, listOf(Sort(CITY, Sort.Direction.DESC))).assert().containsExactly("o5", "o3", "o1")
        walk(PROVEN, listOf(Sort(CITY, Sort.Direction.ASC)), 1).assert().containsExactly("o1", "o3", "o5")
    }

    fun unproven() = listOf(VIEW, MATERIALIZED, INHERITED)

    fun pageSizes() = unproven().flatMap { relation -> (1..ROWS).map { arrayOf<Any>(relation, it) } }

    private companion object {
        const val CONTEXT = "nullability"
        const val VIEW = "orders_view"
        const val MATERIALIZED = "orders_mv"
        const val FOREIGN = "orders_foreign"
        const val PROVEN = "orders_proven"
        const val INHERITED = "orders_inherited"
        const val ROWS = 4
        val CITY = QueryField("city")
        val ID = QueryField("id")

        /** The token of the first page of `id ASC`, one row a page, on [VIEW], as 10.0.0-rc.32 wrote it. */
        const val VIEW_CURSOR_AFTER_O1 = "AhUZMYqbVfNvSwbukNQNdeZbIm8xIiwidDEiXQ"
    }
}
