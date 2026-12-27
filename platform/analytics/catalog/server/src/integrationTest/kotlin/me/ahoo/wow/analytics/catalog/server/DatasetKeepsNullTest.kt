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
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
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
 * A dataset definition's `not`, `!=` and `not in` are the query protocol's `NOR` of one, `NE` and `NOT_IN`
 * (`DatasetExpression`'s KDoc), which keep a row whose value is null, whatever the value is read or computed from
 * (#10444). Each condition is the filter of a view, and is sent as a query to the view that has none, whose columns are
 * the values it compares: both answer the same rows.
 */
@OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetKeepsNullTest {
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
            "CREATE TABLE $DATABASE.orders (tenant String, id String, channel Nullable(String), amount Nullable(Int64), " +
                "latest SimpleAggregateFunction(anyLast, Nullable(String))) ENGINE = MergeTree ORDER BY (tenant, id)",
        )
        execute(
            "INSERT INTO $DATABASE.orders VALUES ('t1', 'none', NULL, NULL, NULL), " +
                "('t1', 'equal', 'TEST', 0, 'TEST'), ('t1', 'other', 'shop', 5, 'shop')",
        )
    }

    @AfterAll
    fun close() {
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    /**
     * The view of the orders, each joined with its own rollup, under [filters] and the rollup's own [rollupFilters]:
     * a version of its own for each.
     */
    private fun publish(
        filters: List<String> = emptyList(),
        rollupFilters: List<String> = emptyList(),
    ): DatasetArtifact {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", ORDERS_ID)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "r",
                    sourceId = ORDERS_ID,
                    groupBy = listOf("tenant", "id", "channel").map { DatasetRollupKey(it, "r.$it") },
                    metrics = listOf(DatasetRollupMetric("total", DatasetRollupFunction.SUM, "r.amount")),
                    filters = rollupFilters,
                ),
            ),
            joins = listOf(
                DatasetJoin("r", on = listOf(DatasetJoinKey("o.tenant", "r.tenant"), DatasetJoinKey("o.id", "r.id"))),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.id"),
                DatasetColumn("channel", from = "o.channel"),
                DatasetColumn("lowered", expression = "lower(o.channel)"),
                DatasetColumn("next", expression = "o.amount + 1"),
                DatasetColumn("rolled_channel", from = "r.channel"),
                DatasetColumn("rolled_total", from = "r.total"),
                DatasetColumn("not_test", expression = "not (o.channel = 'TEST')"),
                DatasetColumn("not_test_and_ten", expression = "(not (o.channel = 'TEST')) + 10"),
            ),
            filters = filters,
        )
        val compiled = DatasetCompiler.compile(definition, mapOf(ORDERS_ID to ORDERS), "shop", "keeps_null", ++version)
        val artifact = (compiled as DatasetCompilation.Compiled).artifact
        return artifact.copy(columns = runBlocking { warehouse.create(artifact) })
    }

    private fun rows(artifact: DatasetArtifact, where: String = "1"): List<String> =
        client.queryAll("SELECT order_id FROM ${artifact.database}.${artifact.view} WHERE $where ORDER BY order_id")
            .map { it.getString("order_id") }

    /** What [queries] answer over the published [artifact], as the node that serves it runs them. */
    private fun queried(artifact: DatasetArtifact, queries: Collection<FilterExpression>): List<List<String>> {
        val dataset = DatasetPublicationWatcher.datasetOf(artifact)
        val datasets = QueryDatasets(listOf(dataset))
        val bindings = RoutingDatasetBindings.of(mapOf("clickhouse" to ClickHouseDatasetBindings(client)))
        val schemas = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        return runBlocking {
            val backend = checkNotNull(bindings.binding(dataset)).backend
            val schema = schemas.schema(QueryModelRef.Dataset(dataset.name))
            queries.map { filter ->
                backend.list(QueryAdmission.Trusted.list(ListQuery(filter, limit = MAX_LIST), schema)).toList()
                    .map { it.path("order_id").stringValue() }.sorted()
            }
        }
    }

    @Test
    fun `not, != and not in keep a row whose value is null, as the same query does`() {
        val filtered = CASES.keys.associateWith { rows(publish(filters = listOf(it))) }
        filtered.assert().isEqualTo(CASES.keys.associateWith { KEPT })

        val answers = CASES.keys.zip(queried(publish(), CASES.values)).toMap()
        answers.assert().isEqualTo(filtered)
    }

    @Test
    fun `a rollup's own filter keeps a row whose value is null`() {
        val filters = CASES.filterKeys { "r." !in it }
        filters.assert().isNotEmpty()
        filters.keys.associateWith { rows(publish(rollupFilters = listOf(it.replace("o.", "r.")))) }
            .assert().isEqualTo(filters.keys.associateWith { KEPT })
    }

    @Test
    fun `a computed column shows true, not null, where not has no value to deny`() {
        val published = publish()
        rows(published, "not_test = 1").assert().isEqualTo(KEPT)
        rows(published, "not_test = 0").assert().containsExactly("equal")
    }

    @Test
    fun `not denies its own operand alone, inside another expression`() {
        val published = publish()
        rows(published, "not_test_and_ten = 11").assert().isEqualTo(KEPT)
        rows(published, "not_test_and_ten = 10").assert().containsExactly("equal")
    }

    @Test
    fun `an aggregating table's column keeps its nulls too`() {
        listOf("o.latest != 'TEST'", "o.latest not in ('TEST')").forEach { filter ->
            rows(publish(filters = listOf(filter))).assert().describedAs(filter).isEqualTo(KEPT)
        }
    }

    private companion object {
        const val DATABASE = "wow_dataset_keeps_null"
        const val MAX_LIST = 10

        /** The rows each condition gives: the one without a value, and the one whose value is another. */
        val KEPT = listOf("none", "other")

        val CHANNEL = QueryField("channel")
        val LOWERED = QueryField("lowered")

        /** Each condition as a definition writes it, and as a query of the view that shows what it compares. */
        val CASES: Map<String, FilterExpression> = mapOf(
            "not (o.channel = 'TEST')" to nor(EqualFilter.of(CHANNEL, "TEST")),
            "not (o.channel <= 'TEST')" to nor(LessThanOrEqualFilter.of(CHANNEL, "TEST")),
            "not (o.channel in ('TEST'))" to nor(InFilter.of(CHANNEL, listOf("TEST"))),
            "not (o.channel between 'TEST' and 'TEST')" to nor(BetweenFilter.of(CHANNEL, "TEST", "TEST")),
            "not contains(o.channel, 'ES')" to nor(ContainsFilter.of(CHANNEL, "ES")),
            "lower(o.channel) != 'test'" to NotEqualFilter.of(LOWERED, "test"),
            "lower(o.channel) not in ('test')" to NotInFilter.of(LOWERED, listOf("test")),
            "o.amount + 1 != 1" to NotEqualFilter.of(QueryField("next"), 1),
            "r.channel != 'TEST'" to NotEqualFilter.of(QueryField("rolled_channel"), "TEST"),
            "r.total not in (0)" to NotInFilter.of(QueryField("rolled_total"), listOf(0)),
        )

        fun nor(operand: FilterExpression): FilterExpression = NorFilter.of(listOf(operand))

        val ORDERS_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "orders")
        val ORDERS: SourceState = SourceState().apply {
            val columns = listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("id", "String"),
                SourceColumn("channel", "Nullable(String)"),
                SourceColumn("amount", "Nullable(Int64)"),
                SourceColumn("latest", "SimpleAggregateFunction(anyLast, Nullable(String))"),
            )
            onSourcing(
                SourceDrafted(
                    "warehouse",
                    "clickhouse",
                    DATABASE,
                    "orders",
                    "u",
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
