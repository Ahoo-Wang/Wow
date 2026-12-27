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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetBindings
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.dataset.RoutingDatasetBindings
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.TimeUnit

/**
 * Publishing and querying datasets whose `in` and `not in` predicates operate on untyped native `JSON` sub-paths,
 * typed `JSON(...)` sub-paths, `Dynamic` columns, or expressions that propagate `Dynamic` (#10597), verifying
 * ClickHouse view creation (including 3+ value lists that would trigger `optimize_min_equality_disjunction_chain_length`
 * on bare `OR` chains) and exact row semantics including NULL- and missing-path-keeping `not in`.
 */
@OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetDynamicInTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()
    private val warehouse = ClickHouseDatasetWarehouse(client)
    private var version = 0

    init {
        execute("DROP DATABASE IF EXISTS $DATABASE")
        execute("CREATE DATABASE $DATABASE")
        execute(
            "CREATE TABLE $DATABASE.events (" +
                "tenant String, " +
                "id String, " +
                "flag Int64, " +
                "doc JSON, " +
                "typed_doc JSON(max_dynamic_paths=100, city Nullable(String), code String, nested.x Int64, SKIP a.b), " +
                "nullable_typed_doc Nullable(JSON(code String)), " +
                "dyn Dynamic, " +
                "bounded Dynamic(max_types=16), " +
                "saf_dyn SimpleAggregateFunction(anyLast, Dynamic), " +
                "num_dyn Dynamic, " +
                "date_dyn Dynamic" +
                ") ENGINE = MergeTree ORDER BY (tenant, id)",
        )
        execute(
            "INSERT INTO $DATABASE.events VALUES " +
                "('t1', 'paris', 1, '{\"city\": \"Paris\", \"address\": {\"city\": \"Paris\"}}', " +
                "'{\"city\": \"Paris\", \"code\": \"FR\", \"nested\": {\"x\": 1}, \"extra\": \"vip\"}', " +
                "'{\"code\": \"FR\"}', 'Paris', 'Paris', 'Paris', 10, toDate('2025-01-02')), " +
                "('t1', 'lyon', 1, '{\"city\": \"Lyon\", \"address\": {\"city\": \"Lyon\"}}', " +
                "'{\"city\": \"Lyon\", \"code\": \"FR\", \"nested\": {\"x\": 2}, \"extra\": \"std\"}', " +
                "'{\"code\": \"FR\"}', 'Lyon', 'Lyon', 'Lyon', 20, toDate('2025-01-03')), " +
                "('t1', 'rome', 1, '{\"city\": \"Rome\", \"address\": {\"city\": \"Rome\"}}', " +
                "'{\"city\": \"Rome\", \"code\": \"IT\", \"nested\": {\"x\": 3}, \"extra\": \"pro\"}', " +
                "'{\"code\": \"IT\"}', 'Rome', 'Rome', 'Rome', 30, toDate('2025-01-04')), " +
                "('t1', 'berlin', 0, '{\"city\": \"Berlin\", \"address\": {\"city\": \"Berlin\"}}', " +
                "'{\"city\": \"Berlin\", \"code\": \"DE\", \"nested\": {\"x\": 4}}', " +
                "'{\"code\": \"DE\"}', 'Berlin', 'Berlin', 'Berlin', -10, toDate('2025-01-09')), " +
                "('t1', 'missing', 1, '{}', '{}', NULL, NULL, NULL, NULL, NULL, NULL), " +
                "('t1', 'null_val', 1, '{\"city\": null, \"address\": {\"city\": null}}', " +
                "'{\"city\": null, \"code\": \"ES\", \"extra\": null}', " +
                "'{\"code\": \"ES\"}', NULL, NULL, NULL, NULL, NULL)",
        )
        execute(
            "CREATE TABLE $DATABASE.extra (" +
                "tenant String, " +
                "id String, " +
                "doc JSON, " +
                "dyn Dynamic" +
                ") ENGINE = MergeTree ORDER BY (tenant, id)",
        )
        execute(
            "INSERT INTO $DATABASE.extra VALUES " +
                "('t1', 'paris', '{\"city\": \"Paris\"}', 'Paris'), " +
                "('t1', 'lyon', '{\"city\": \"Lyon\"}', 'Lyon'), " +
                "('t1', 'berlin', '{\"city\": \"Berlin\"}', 'Berlin')",
        )
    }

    @AfterAll
    fun close() {
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private fun publish(
        filters: List<String> = emptyList(),
        columns: List<DatasetColumn> = listOf(DatasetColumn("event_id", from = "e.id")),
        leftJoinExtra: Boolean = false,
        rollupFilters: List<String>? = null,
    ): DatasetArtifact {
        val sources = buildList {
            add(DatasetSource("e", EVENTS_ID))
            if (leftJoinExtra) add(DatasetSource("x", EXTRA_ID))
        }
        val rollups = if (rollupFilters != null) {
            listOf(
                DatasetRollup(
                    alias = "r",
                    sourceId = EVENTS_ID,
                    groupBy = listOf(DatasetRollupKey("tenant", "r.tenant"), DatasetRollupKey("id", "r.id")),
                    metrics = listOf(DatasetRollupMetric("rows", DatasetRollupFunction.COUNT)),
                    filters = rollupFilters,
                ),
            )
        } else {
            emptyList()
        }
        val joins = buildList {
            if (leftJoinExtra) {
                add(
                    DatasetJoin(
                        "x",
                        on = listOf(DatasetJoinKey("e.tenant", "x.tenant"), DatasetJoinKey("e.id", "x.id")),
                        kind = DatasetJoinKind.LEFT,
                    ),
                )
            }
            if (rollupFilters != null) {
                add(
                    DatasetJoin(
                        "r",
                        on = listOf(DatasetJoinKey("e.tenant", "r.tenant"), DatasetJoinKey("e.id", "r.id")),
                        kind = DatasetJoinKind.INNER,
                    ),
                )
            }
        }
        val definition = DatasetDefinition(
            sources = sources,
            subject = "e",
            rollups = rollups,
            joins = joins,
            columns = columns,
            filters = filters,
            identity = "event_id",
        )
        val compiled = DatasetCompiler.compile(
            definition,
            mapOf(EVENTS_ID to EVENTS, EXTRA_ID to EXTRA),
            "shop",
            "dynamic_in",
            ++version,
        )
        val artifact = (compiled as DatasetCompilation.Compiled).artifact
        return artifact.copy(columns = runBlocking { warehouse.create(artifact) })
    }

    private fun ids(artifact: DatasetArtifact, where: String = "1"): List<String> =
        client.queryAll("SELECT event_id FROM ${artifact.database}.${artifact.view} WHERE $where ORDER BY event_id")
            .map { it.getString("event_id") }

    @Test
    fun `in and not in with 1 to 4 values over untyped JSON paths and Dynamic columns publish and preserve nulls`() {
        val cases = listOf(
            // Untyped native JSON sub-path (1, 2, 3, and 4 values).
            "e.doc.city in ('Paris')" to listOf("paris"),
            "e.doc.city in ('Paris', 'Lyon')" to listOf("lyon", "paris"),
            "e.doc.city in ('Paris', 'Lyon', 'Rome')" to listOf("lyon", "paris", "rome"),
            "e.doc.city in ('Paris', 'Lyon', 'Rome', 'Madrid')" to listOf("lyon", "paris", "rome"),
            "e.doc.city not in ('Paris')" to listOf("berlin", "lyon", "missing", "null_val", "rome"),
            "e.doc.city not in ('Paris', 'Lyon', 'Rome')" to listOf("berlin", "missing", "null_val"),
            "e.doc.city not in ('Paris', 'Lyon', 'Rome', 'Madrid')" to listOf("berlin", "missing", "null_val"),
            "not (e.doc.city in ('Paris', 'Lyon', 'Rome'))" to listOf("berlin", "missing", "null_val"),
            // Nested untyped JSON sub-path (3 values).
            "e.doc.address.city in ('Paris', 'Lyon', 'Rome')" to listOf("lyon", "paris", "rome"),
            "e.doc.address.city not in ('Paris', 'Lyon', 'Rome')" to listOf("berlin", "missing", "null_val"),
            // Untyped path inside a partially-typed JSON column (3 values).
            "e.typed_doc.extra in ('vip', 'std', 'pro')" to listOf("lyon", "paris", "rome"),
            "e.typed_doc.extra not in ('vip', 'std', 'pro')" to listOf("berlin", "missing", "null_val"),
            // Whole JSON column (3 values; ClickHouse JSON drops null-valued keys, so both missing and null_val store '{}').
            "e.doc in ('{}', '{\"city\": \"Paris\"}', '{\"city\": \"Lyon\"}')" to listOf("missing", "null_val"),
            // Direct Dynamic columns (plain, parameterized, SimpleAggregateFunction, and Date-holding Dynamic).
            "e.dyn in ('Paris', 'Lyon', 'Rome')" to listOf("lyon", "paris", "rome"),
            "e.dyn in ('Paris', 'Lyon', 'Rome', 'Madrid')" to listOf("lyon", "paris", "rome"),
            "e.dyn not in ('Paris', 'Lyon', 'Rome')" to listOf("berlin", "missing", "null_val"),
            "e.dyn not in ('Paris', 'Lyon', 'Rome', 'Madrid')" to listOf("berlin", "missing", "null_val"),
            "e.bounded in ('Paris', 'Lyon', 'Rome')" to listOf("lyon", "paris", "rome"),
            "e.bounded not in ('Paris', 'Lyon', 'Rome')" to listOf("berlin", "missing", "null_val"),
            "e.saf_dyn in ('Paris', 'Lyon', 'Rome')" to listOf("lyon", "paris", "rome"),
            "e.saf_dyn not in ('Paris', 'Lyon', 'Rome')" to listOf("berlin", "missing", "null_val"),
            "e.date_dyn in ('2025-01-02', '2025-01-03', '2025-01-04')" to listOf("lyon", "paris", "rome"),
            "e.date_dyn not in ('2025-01-02', '2025-01-03', '2025-01-04')" to listOf("berlin", "missing", "null_val"),
        )
        cases.forEach { (filter, expected) ->
            ids(publish(filters = listOf(filter))).assert().describedAs(filter).isEqualTo(expected)
        }
    }

    @Test
    fun `typed paths inside JSON columns keep native IN and NOT IN and return exact rows`() {
        val typedCases = listOf(
            "e.typed_doc.city in ('Paris', 'Lyon', 'Rome')" to listOf("lyon", "paris", "rome"),
            "e.typed_doc.city not in ('Paris', 'Lyon', 'Rome')" to listOf("berlin", "missing", "null_val"),
            "e.typed_doc.code in ('FR', 'IT', 'ES')" to listOf("lyon", "null_val", "paris", "rome"),
            "e.typed_doc.code not in ('FR', 'IT', 'ES')" to listOf("berlin", "missing"),
            "e.typed_doc.nested.x in (1, 2, 3)" to listOf("lyon", "paris", "rome"),
            "e.typed_doc.nested.x not in (1, 2, 3)" to listOf("berlin", "missing", "null_val"),
            // Nullable(JSON(code String)) keeps rows where the JSON column itself is NULL under not in and !=.
            "e.nullable_typed_doc.code in ('FR', 'IT', 'ES')" to listOf("lyon", "null_val", "paris", "rome"),
            "e.nullable_typed_doc.code not in ('FR', 'IT', 'ES')" to listOf("berlin", "missing"),
            "e.nullable_typed_doc.code != 'FR'" to listOf("berlin", "missing", "null_val", "rome"),
        )
        typedCases.forEach { (filter, expected) ->
            val artifact = publish(filters = listOf(filter))
            artifact.ddl.assert().describedAs(filter).doesNotContain("arrayExists")
            ids(artifact).assert().describedAs(filter).isEqualTo(expected)
        }
    }

    @Test
    fun `in and not in over Dynamic-propagating, nested, and concrete expressions publish and evaluate accurately`() {
        val cases = listOf(
            // Conditionals and null-coalescing returning Dynamic (3+ values).
            "if(e.flag > 0, e.doc.city, 'Fallback') in ('Paris', 'Lyon', 'Fallback')" to
                listOf("berlin", "lyon", "paris"),
            "if(e.flag > 0, e.doc.city, 'Fallback') not in ('Paris', 'Lyon', 'Fallback')" to
                listOf("missing", "null_val", "rome"),
            "multiIf(e.flag = 0, 'Fallback', e.dyn) in ('Lyon', 'Rome', 'Fallback')" to
                listOf("berlin", "lyon", "rome"),
            "multiIf(e.flag = 0, 'Fallback', e.dyn) not in ('Lyon', 'Rome', 'Fallback')" to
                listOf("missing", "null_val", "paris"),
            "coalesce(e.doc.city, 'Unknown') in ('Paris', 'Lyon', 'Unknown')" to
                listOf("lyon", "missing", "null_val", "paris"),
            "coalesce(e.doc.city, 'Unknown') not in ('Paris', 'Lyon', 'Unknown')" to listOf("berlin", "rome"),
            "ifNull(e.dyn, 'Unknown') in ('Paris', 'Lyon', 'Unknown')" to
                listOf("lyon", "missing", "null_val", "paris"),
            "ifNull(e.dyn, 'Unknown') not in ('Paris', 'Lyon', 'Unknown')" to listOf("berlin", "rome"),
            "greatest(e.dyn, 'Lyon') in ('Paris', 'Rome', 'Madrid')" to listOf("paris", "rome"),
            "greatest(e.dyn, 'Lyon') not in ('Paris', 'Rome', 'Madrid')" to
                listOf("berlin", "lyon", "missing", "null_val"),
            // Polymorphic text/arithmetic functions returning Dynamic (3+ values).
            "trim(e.doc.city) in ('Paris', 'Lyon', 'Rome')" to listOf("lyon", "paris", "rome"),
            "trim(e.doc.city) not in ('Paris', 'Lyon', 'Rome')" to listOf("berlin", "missing", "null_val"),
            "e.num_dyn + 1 in (11, 21, 31)" to listOf("lyon", "paris", "rome"),
            "e.num_dyn + 1 not in (11, 21, 31)" to listOf("berlin", "missing", "null_val"),
            "-e.num_dyn in (10, -20, -30)" to listOf("berlin", "lyon", "rome"),
            "-e.num_dyn not in (10, -20, -30)" to listOf("missing", "null_val", "paris"),
            "abs(e.num_dyn) in (10, 20, 30)" to listOf("berlin", "lyon", "paris", "rome"),
            "abs(e.num_dyn) not in (10, 20, 30)" to listOf("missing", "null_val"),
            // Nested and sibling Dynamic IN expressions (unique lambda parameters, 3+ values each).
            "if(e.dyn in ('Paris', 'Lyon', 'Berlin'), e.doc.city, 'Other') in ('Paris', 'Lyon', 'Other')" to
                listOf("lyon", "missing", "null_val", "paris", "rome"),
            "e.doc.city in ('Paris', 'Lyon', 'Rome') and e.dyn not in ('Lyon', 'Rome', 'Berlin')" to listOf("paris"),
            // Concrete-type functions over Dynamic keep native IN / NOT IN and preserve NULLs.
            "lower(e.doc.city) in ('paris', 'lyon', 'rome')" to listOf("lyon", "paris", "rome"),
            "lower(e.doc.city) not in ('paris', 'lyon', 'rome')" to listOf("berlin", "missing", "null_val"),
            "toString(e.dyn) in ('Paris', 'Lyon', 'Rome')" to listOf("lyon", "paris", "rome"),
        )
        cases.forEach { (filter, expected) ->
            ids(publish(filters = listOf(filter))).assert().describedAs(filter).isEqualTo(expected)
        }
    }

    @Test
    fun `left-joined and rollup-filtered untyped JSON and Dynamic in predicates preserve unmatched and null rows`() {
        ids(publish(filters = listOf("x.doc.city in ('Paris', 'Lyon', 'Rome')"), leftJoinExtra = true))
            .assert().containsExactly("lyon", "paris")
        ids(publish(filters = listOf("x.doc.city not in ('Paris', 'Lyon', 'Rome')"), leftJoinExtra = true))
            .assert().containsExactly("berlin", "missing", "null_val", "rome")
        ids(publish(filters = listOf("x.dyn in ('Paris', 'Lyon', 'Rome')"), leftJoinExtra = true))
            .assert().containsExactly("lyon", "paris")
        ids(publish(filters = listOf("x.dyn not in ('Paris', 'Lyon', 'Rome')"), leftJoinExtra = true))
            .assert().containsExactly("berlin", "missing", "null_val", "rome")

        ids(publish(rollupFilters = listOf("r.doc.city in ('Paris', 'Lyon', 'Rome')")))
            .assert().containsExactly("lyon", "paris", "rome")
        ids(publish(rollupFilters = listOf("r.doc.city not in ('Paris', 'Lyon', 'Rome')")))
            .assert().containsExactly("berlin", "missing", "null_val")
        ids(publish(rollupFilters = listOf("r.dyn not in ('Paris', 'Lyon', 'Rome')")))
            .assert().containsExactly("berlin", "missing", "null_val")
    }

    @Test
    fun `computed columns using Dynamic in and not in publish as servable columns and query through the dataset backend`() {
        val published = publish(
            columns = listOf(
                DatasetColumn("event_id", from = "e.id"),
                DatasetColumn("in_eu", expression = "e.doc.city in ('Paris', 'Lyon', 'Rome')"),
                DatasetColumn("outside_eu", expression = "e.doc.city not in ('Paris', 'Lyon', 'Rome')"),
                DatasetColumn("outside_dyn", expression = "e.dyn not in ('Paris', 'Lyon', 'Rome')"),
            ),
        )
        ids(published, "in_eu = 1").assert().containsExactly("lyon", "paris", "rome")
        ids(published, "outside_eu = 1").assert().containsExactly("berlin", "missing", "null_val")
        ids(published, "outside_eu = 0").assert().containsExactly("lyon", "paris", "rome")
        ids(published, "outside_dyn = 1").assert().containsExactly("berlin", "missing", "null_val")

        val dataset = DatasetPublicationWatcher.datasetOf(published)
        val datasets = QueryDatasets(listOf(dataset))
        val bindings = RoutingDatasetBindings.of(mapOf("clickhouse" to ClickHouseDatasetBindings(client)))
        val schemas = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val queried = runBlocking {
            val backend = checkNotNull(bindings.binding(dataset)).backend
            val schema = schemas.schema(QueryModelRef.Dataset(dataset.name))
            backend.list(
                QueryAdmission.Trusted.list(
                    ListQuery(EqualFilter.of(QueryField("outside_eu"), 1), limit = MAX_LIST),
                    schema,
                ),
            ).toList().map { it.path("event_id").stringValue() }.sorted()
        }
        queried.assert().containsExactly("berlin", "missing", "null_val")
    }

    private companion object {
        const val DATABASE = "wow_dataset_dynamic_in"
        const val MAX_LIST = 10

        val EVENTS_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "events")
        val EXTRA_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "extra")

        val EVENTS: SourceState = sourceOf(
            "events",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("id", "String"),
                SourceColumn("flag", "Int64"),
                SourceColumn("doc", "JSON"),
                SourceColumn(
                    "typed_doc",
                    "JSON(max_dynamic_paths=100, city Nullable(String), code String, `nested.x` Int64, SKIP `a.b`)",
                ),
                SourceColumn("nullable_typed_doc", "Nullable(JSON(code String))"),
                SourceColumn("dyn", "Dynamic"),
                SourceColumn("bounded", "Dynamic(max_types=16)"),
                SourceColumn("saf_dyn", "SimpleAggregateFunction(anyLast, Dynamic)"),
                SourceColumn("num_dyn", "Dynamic"),
                SourceColumn("date_dyn", "Dynamic"),
            ),
        )

        val EXTRA: SourceState = sourceOf(
            "extra",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("id", "String"),
                SourceColumn("doc", "JSON"),
                SourceColumn("dyn", "Dynamic"),
            ),
        )

        fun sourceOf(table: String, columns: List<SourceColumn>): SourceState = SourceState().apply {
            onSourcing(
                SourceDrafted(
                    "warehouse",
                    "clickhouse",
                    DATABASE,
                    table,
                    "u-$table",
                    "MergeTree",
                    columns,
                    TableReadMode.DIRECT
                ),
            )
            onSourcing(SourceRevised("tenant", tenantless = false))
            onSourcing(SourceSensitivityReviewed(columns.map { FieldSensitivity(it.name) }))
            onSourcing(SourceReviewed)
        }
    }
}
