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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetBindings
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.dataset.RoutingDatasetBindings
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.policy.AccessRuleJson
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.TimeUnit

/**
 * ClickHouse integration tests for transitive `MASK_COLUMNS` lineage across chained joins (`orders` LEFT governed
 * `invoices` LEFT `costs` keyed on `invoices`), verifying list masking, primary-total preservation, query filter and
 * group-by masking, chained rollup and unnest/array masking, both-governed ANDing, and row-dropping refusals.
 */
@OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetMaskLineageAccessTest {
    private class InvoiceState
    private class CostState

    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()
    private val warehouse = ClickHouseDatasetWarehouse(client)

    init {
        execute("DROP DATABASE IF EXISTS $DATABASE")
        execute("CREATE DATABASE $DATABASE")
        listOf(ORDERS, INVOICES, COSTS, GOVERNED_COSTS).forEach { source ->
            val columns = source.columns.joinToString(", ") { "`${it.name}` ${it.type}" }
            execute(
                "CREATE TABLE $DATABASE.${source.table} ($columns) ENGINE = ${source.tableEngine} " +
                    "ORDER BY (tenant_id, aggregate_id)",
            )
        }
        execute("INSERT INTO $DATABASE.orders VALUES ('t1', 'o1', 100), ('t1', 'o2', 200), ('t1', 'o3', 300)")
        execute(
            "INSERT INTO $DATABASE.invoices VALUES " +
                "('t1', 'i1', 'o1', 'INV-EAST', '{\"region\":\"east\"}', 'east'), " +
                "('t1', 'i2', 'o2', 'INV-WEST', '{\"region\":\"west\"}', 'west')",
        )
        execute(
            "INSERT INTO $DATABASE.costs VALUES " +
                "('t1', 'c1', 'i1', 'COST-E', 10, ['e1'], '{\"items\":[{\"sku\":\"SKU-E\"}]}', '{}', NULL, NULL), " +
                "('t1', 'c2', 'i2', 'COST-W', 20, ['w1'], '{\"items\":[{\"sku\":\"SKU-W\"}]}', '{}', NULL, NULL)",
        )
        execute(
            "INSERT INTO $DATABASE.governed_costs VALUES " +
                "('t1', 'gc1', 'i1', 'GC-E-A', 10, '{\"dept\":\"alpha\"}', 'alpha'), " +
                "('t1', 'gc2', 'i1', 'GC-E-B', 15, '{\"dept\":\"beta\"}', 'beta'), " +
                "('t1', 'gc3', 'i2', 'GC-W-A', 20, '{\"dept\":\"alpha\"}', 'alpha')",
        )
    }

    @AfterAll
    fun close() {
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private fun publish(name: String, definition: DatasetDefinition): DatasetArtifact {
        val compiled = DatasetCompiler.compile(definition, ALL_SOURCES, "shop", name, 1) as DatasetCompilation.Compiled
        return compiled.artifact.copy(columns = runBlocking { warehouse.create(compiled.artifact) })
    }

    private fun gateway(published: DatasetArtifact) = QueryEngine.Builder(Manifest())
        .datasets(
            QueryDatasets(listOf(DatasetPublicationWatcher.datasetOf(published))),
            RoutingDatasetBindings.of(mapOf("clickhouse" to ClickHouseDatasetBindings(client))),
        )
        .build()
        .datasets[DatasetPublicationWatcher.datasetOf(published).name]!!

    private fun caller(regions: List<String>, depts: List<String> = emptyList()) = QueryCaller.of(
        Caller.of(
            subject = "alice",
            tenantId = "t1",
            attributes = mapOf("region" to regions, "dept" to depts),
            tenantLevel = true,
        ),
    )

    private fun chainDefinition(
        invoiceMode: JoinAccessMode = JoinAccessMode.MASK_COLUMNS,
        costSourceId: String = COSTS_ID,
        costKind: DatasetJoinKind = DatasetJoinKind.LEFT,
        filters: List<String> = emptyList(),
        extraColumns: List<DatasetColumn> = emptyList(),
        unnests: List<DatasetUnnest> = emptyList(),
    ) = DatasetDefinition(
        sources = listOf(
            DatasetSource("o", ORDERS_ID),
            DatasetSource("i", INVOICES_ID),
            DatasetSource("c", costSourceId),
        ),
        subject = "o",
        unnests = unnests,
        joins = listOf(
            DatasetJoin(
                alias = "i",
                kind = DatasetJoinKind.LEFT,
                accessMode = invoiceMode,
                on = listOf(
                    DatasetJoinKey("o.tenant_id", "i.tenant_id"),
                    DatasetJoinKey("o.aggregate_id", "i.order_id"),
                ),
            ),
            DatasetJoin(
                alias = "c",
                kind = costKind,
                on = listOf(
                    DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                    DatasetJoinKey("i.aggregate_id", "c.invoice_id"),
                ),
            ),
        ),
        columns = listOf(
            DatasetColumn("order_id", from = "o.aggregate_id"),
            DatasetColumn("amount", from = "o.amount"),
            DatasetColumn("inv_code", from = "i.code"),
            DatasetColumn("cost_code", from = "c.code"),
        ) + extraColumns,
        filters = filters,
        identity = "order_id",
    )

    @Test
    fun `chained cost columns are masked with invoices while primary totals stay equal and filter or group-by sees null`(): Unit =
        runBlocking {
            val published = publish("chain_basic", chainDefinition())
            val gw = gateway(published)
            val eastCaller = caller(listOf("east"))
            val allCaller = caller(listOf("east", "west"))
            val noneCaller = caller(listOf("north"))

            // List as east-only caller: every order present, i and c columns null on non-east rows.
            val eastRows = gw.list(
                ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))),
                eastCaller,
            ).toList().map { row ->
                Triple(
                    row["order_id"].asString(),
                    row["inv_code"].takeUnless { it.isNull }?.asString(),
                    row["cost_code"].takeUnless { it.isNull }?.asString(),
                )
            }
            eastRows.assert().containsExactly(
                Triple("o1", "INV-EAST", "COST-E"),
                Triple("o2", null, null),
                Triple("o3", null, null),
            )

            // Total of o.amount is identical for every caller.
            val sumQuery = AggregationQuery(
                filter = MatchAllFilter,
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("amount")),
                        "total",
                    ),
                ),
            )
            listOf(eastCaller, allCaller, noneCaller).forEach { who ->
                gw.aggregate(sumQuery, who).toList().single()["total"].asLong().assert().isEqualTo(600L)
            }

            // Query filter on chained c column behaves as null for unauthorized rows.
            val filtered = gw.list(
                ListQuery(EqualFilter(QueryField("cost_code"), "COST-W")),
                eastCaller,
            ).toList()
            filtered.assert().isEmpty()

            // Query group-by on chained c column groups unauthorized rows under null.
            val grouped = gw.aggregate(
                AggregationQuery(
                    filter = MatchAllFilter,
                    groupBy = listOf(AggregationGroup.Terms(QueryField("cost_code"), "cost_code")),
                    metrics = listOf(AggregationMetric.Count("cnt")),
                ),
                eastCaller,
            ).toList().associate { row ->
                row["cost_code"]?.takeUnless { it.isNull }?.asString() to row["cnt"].asLong()
            }
            grouped.assert().isEqualTo(mapOf("COST-E" to 1L, null to 2L))
        }

    @Test
    fun `chained rollup masks to null for unauthorized callers`(): Unit = runBlocking {
        val rollupDef = DatasetDefinition(
            sources = listOf(DatasetSource("o", ORDERS_ID), DatasetSource("i", INVOICES_ID)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "c",
                    sourceId = COSTS_ID,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "c.tenant_id"),
                        DatasetRollupKey("invoice_id", "c.invoice_id"),
                    ),
                    metrics = listOf(DatasetRollupMetric("cost_sum", DatasetRollupFunction.SUM, "c.cost")),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "i",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "i.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "i.order_id"),
                    ),
                ),
                DatasetJoin(
                    alias = "c",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                        DatasetJoinKey("i.aggregate_id", "c.invoice_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("cost_sum", from = "c.cost_sum"),
            ),
            identity = "order_id",
        )
        val rollupPublished = publish("chain_rollup", rollupDef)
        val rollupRows = gateway(rollupPublished).list(
            ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))),
            caller(listOf("east")),
        ).toList().associate { row ->
            row["order_id"].asString() to row["cost_sum"].takeUnless { it.isNull }?.asLong()
        }
        rollupRows.assert().isEqualTo(mapOf("o1" to 10L, "o2" to null, "o3" to null))
    }

    @Test
    fun `chained unnest and array column mask to null or empty array for unauthorized callers`(): Unit = runBlocking {
        val unnestPublished = publish(
            "chain_unnest",
            chainDefinition(
                unnests = listOf(DatasetUnnest("ci", "c.state.items")),
                extraColumns = listOf(
                    DatasetColumn("item_sku", from = "ci.sku"),
                    DatasetColumn("tags", from = "c.tags"),
                ),
            ).copy(identity = null),
        )
        val unnestRows = gateway(unnestPublished).list(
            ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))),
            caller(listOf("east")),
        ).toList().associate { row ->
            row["order_id"].asString() to (
                row["item_sku"].takeUnless { it.isNull }?.asString() to
                    row["tags"].values().map { it.asString() }.toList()
                )
        }
        unnestRows.assert().isEqualTo(
            mapOf(
                "o1" to ("SKU-E" to listOf("e1")),
                "o2" to (null to emptyList()),
                "o3" to (null to emptyList()),
            ),
        )
    }

    @Test
    fun `when both invoices and costs are governed, cost columns show only where both policies admit`(): Unit = runBlocking {
        val published = publish(
            "chain_both_governed",
            chainDefinition(costSourceId = GOVERNED_COSTS_ID).copy(identity = null),
        )
        val gw = gateway(published)
        fun codes(regions: List<String>, depts: List<String>) = runBlocking {
            gw.list(
                ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))),
                caller(regions, depts),
            ).toList().map { row ->
                Triple(
                    row["order_id"].asString(),
                    row["inv_code"].takeUnless { it.isNull }?.asString(),
                    row["cost_code"].takeUnless { it.isNull }?.asString(),
                )
            }
        }
        codes(listOf("east"), listOf("alpha")).assert().containsExactly(
            Triple("o1", "INV-EAST", "GC-E-A"),
            Triple("o1", "INV-EAST", null),
            Triple("o2", null, null),
            Triple("o3", null, null),
        )
        codes(listOf("west"), listOf("alpha")).assert().containsExactly(
            Triple("o1", null, null),
            Triple("o1", null, null),
            Triple("o2", "INV-WEST", "GC-W-A"),
            Triple("o3", null, null),
        )
    }

    @Test
    fun `filter or INNER on masked invoices is refused with no view created, while RESTRICT publishes admitted rows`(): Unit =
        runBlocking {
            val badFilter = DatasetCompiler.compile(
                chainDefinition(filters = listOf("i.code = 'INV-EAST'")),
                ALL_SOURCES,
                "shop",
                "bad_filter_view",
                1,
            ) as DatasetCompilation.Invalid
            badFilter.absent.assert().isFalse()

            val badInner = DatasetCompiler.compile(
                chainDefinition(costKind = DatasetJoinKind.INNER),
                ALL_SOURCES,
                "shop",
                "bad_inner_view",
                1,
            ) as DatasetCompilation.Invalid
            badInner.absent.assert().isFalse()

            val views = client.queryAll(
                "SELECT name FROM system.tables WHERE database = '${DatasetCompiler.DEFAULT_DATABASE}' " +
                    "AND name LIKE '%bad_%_view%'",
            )
            views.assert().isEmpty()

            // Same INNER chain with i joined as RESTRICT publishes and returns only admitted rows.
            val restricted = publish(
                "restrict_inner",
                chainDefinition(invoiceMode = JoinAccessMode.RESTRICT, costKind = DatasetJoinKind.INNER),
            )
            val rows = gateway(restricted).list(
                ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))),
                caller(listOf("east")),
            ).toList().map { it["order_id"].asString() to it["cost_code"].asString() }
            rows.assert().containsExactly("o1" to "COST-E")
        }

    private companion object {
        const val DATABASE = "wow_dataset_mask_lineage"
        val ORDERS_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "orders")
        val INVOICES_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "invoices")
        val COSTS_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "costs")
        val GOVERNED_COSTS_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "governed_costs")

        val ORDERS = source("orders", "order", listOf(SourceColumn("amount", "Int64")))
        val INVOICES = source(
            "invoices",
            "invoice",
            listOf(
                SourceColumn("order_id", "String"),
                SourceColumn("code", "String"),
                SourceColumn("access", "String"),
                SourceColumn("access_region", "Nullable(String)"),
            ),
            governedAttr = "region",
        )
        val COSTS = source(
            "costs",
            "cost",
            listOf(
                SourceColumn("invoice_id", "String"),
                SourceColumn("code", "String"),
                SourceColumn("cost", "Int64"),
                SourceColumn("tags", "Array(String)"),
                SourceColumn("state", "String"),
                SourceColumn("access", "String"),
                SourceColumn("access_owner", "Nullable(String)"),
                SourceColumn("access_space", "Nullable(String)"),
            ),
            pathTypes = listOf(
                SourcePathType("state.items", SourcePathType.ARRAY, arrayDepth = 0),
                SourcePathType("state.items.sku", SourcePathType.SCALAR, "string", arrayDepth = 1),
            ),
        )
        val GOVERNED_COSTS = source(
            "governed_costs",
            "governed_cost",
            listOf(
                SourceColumn("invoice_id", "String"),
                SourceColumn("code", "String"),
                SourceColumn("cost", "Int64"),
                SourceColumn("access", "String"),
                SourceColumn("access_dept", "Nullable(String)"),
            ),
            governedAttr = "dept",
        )
        val ALL_SOURCES = mapOf(
            ORDERS_ID to ORDERS,
            INVOICES_ID to INVOICES,
            COSTS_ID to COSTS,
            GOVERNED_COSTS_ID to GOVERNED_COSTS,
        )

        fun source(
            table: String,
            aggregate: String,
            columns: List<SourceColumn>,
            governedAttr: String? = null,
            pathTypes: List<SourcePathType> = emptyList(),
        ): SourceState {
            val ruleJson = when (governedAttr) {
                "region" -> {
                    val attr = AccessAttribute.single<InvoiceState, String>("region", String::class.java)
                    AccessRuleJson.toCanonicalJson(
                        accessPolicy<InvoiceState> {
                            read(attr isIn callerClaims("region"))
                            write(denyAll())
                        }.readRule!!,
                    )
                }
                "dept" -> {
                    val attr = AccessAttribute.single<CostState, String>("dept", String::class.java)
                    AccessRuleJson.toCanonicalJson(
                        accessPolicy<CostState> {
                            read(attr isIn callerClaims("dept"))
                            write(denyAll())
                        }.readRule!!,
                    )
                }
                else -> ""
            }
            val allCols = listOf(SourceColumn("tenant_id", "String"), SourceColumn("aggregate_id", "String")) + columns
            return SourceState().apply {
                onSourcing(
                    WowEnrichmentAdopted(
                        connection = "warehouse",
                        engine = "clickhouse",
                        database = DATABASE,
                        table = table,
                        tableUuid = "u-$table",
                        tableEngine = "ReplacingMergeTree",
                        columns = allCols,
                        enrichment = WowEnrichment(
                            service = "shop-service",
                            context = "shop",
                            aggregate = aggregate,
                            role = "state",
                            ownership = "tenant",
                            fingerprint = "f",
                            writer = "w",
                            writtenAt = "t",
                            access = if (governedAttr != null) "policy" else "default",
                            accessAttributes = listOfNotNull(governedAttr?.let { SourceAccessAttribute(it, "string") }),
                            accessPolicyMode = if (governedAttr != null) "declarative" else "",
                            accessPolicyRule = ruleJson,
                        ),
                        tenantColumn = "tenant_id",
                        declaredPaths = pathTypes.map { it.path },
                        describedColumns = allCols,
                        pathTypes = pathTypes,
                        tableReadMode = TableReadMode.FINAL,
                    ),
                )
            }
        }
    }
}
