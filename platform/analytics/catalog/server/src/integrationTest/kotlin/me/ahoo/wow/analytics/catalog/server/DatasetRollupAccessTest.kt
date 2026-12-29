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
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.dataset.Described
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.CursorQuery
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
 * A definition that rolls payments up by order and joins them to the orders gives each order once, whoever may read its
 * payments, so nothing that is summed over the orders counts one twice; and the node that serves its view shows what the
 * payments come to only to a caller whose policy grants each of them.
 */
@OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetRollupAccessTest {
    private class PaymentState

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
        listOf(ORDERS, PAYMENTS).forEach { source ->
            val columns = source.columns.joinToString(", ") { "`${it.name}` ${it.type}" }
            execute(
                "CREATE TABLE $DATABASE.${source.table} ($columns) ENGINE = ${source.tableEngine} " +
                    "ORDER BY (tenant_id, aggregate_id)",
            )
        }
        execute("INSERT INTO $DATABASE.orders VALUES ('t1', 'east', 100), ('t1', 'mixed', 200), ('t1', 'none', 300)")
        // The payments of one order differ in their owner alone, those of the other in their region too.
        execute(
            "INSERT INTO $DATABASE.payments VALUES " +
                "('t1', 'p1', 'east', 1, '{\"owner\":\"u1\",\"region\":\"east\",\"teams\":[]}', 'u1', 'east', []), " +
                "('t1', 'p2', 'east', 2, '{\"owner\":\"u2\",\"region\":\"east\",\"teams\":[7]}', 'u2', 'east', [7]), " +
                "('t1', 'p3', 'mixed', 4, '{\"owner\":\"u1\",\"region\":\"east\",\"teams\":[]}', 'u1', 'east', []), " +
                "('t1', 'p4', 'mixed', 8, '{\"owner\":\"u1\",\"region\":\"west\",\"teams\":[]}', 'u1', 'west', [])",
        )
    }

    @AfterAll
    fun close() {
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    /** The published view of the orders and their payments, the payments joined in [mode]. */
    private fun publish(name: String, mode: JoinAccessMode, allowUnmatched: Boolean = true): DatasetArtifact {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", ORDERS_ID)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "pay",
                    sourceId = PAYMENTS_ID,
                    groupBy = listOf("tenant_id", "order_id").map { DatasetRollupKey(it, "pay.$it") },
                    metrics = listOf(
                        DatasetRollupMetric("paid", DatasetRollupFunction.SUM, "pay.paid"),
                        DatasetRollupMetric("payments", DatasetRollupFunction.COUNT),
                    ),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "pay",
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "pay.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "pay.order_id"),
                    ),
                    kind = DatasetJoinKind.LEFT,
                    accessMode = mode,
                    allowUnmatched = allowUnmatched,
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("amount", from = "o.amount"),
                DatasetColumn("paid", from = "pay.paid"),
                DatasetColumn("payments", from = "pay.payments"),
            ),
            identity = "order_id",
        )
        val sources = mapOf(ORDERS_ID to ORDERS, PAYMENTS_ID to PAYMENTS)
        val compiled = DatasetCompiler.compile(definition, sources, "shop", name, 1) as DatasetCompilation.Compiled
        return compiled.artifact.copy(columns = runBlocking { warehouse.create(compiled.artifact) })
    }

    @Test
    fun `a rollup gives an order one row, whatever access its payments recorded`() {
        listOf(JoinAccessMode.MASK_COLUMNS, JoinAccessMode.RESTRICT, JoinAccessMode.REFERENCE_ONLY).forEach { mode ->
            val published = publish("rows_${mode.name.lowercase()}", mode)
            client.queryAll(
                "SELECT order_id, amount, paid, payments FROM ${published.database}.${published.view} ORDER BY order_id",
            ).map { row -> listOf("order_id", "amount", "paid", "payments").map { row.getObject(it)?.toString() } }
                .assert().describedAs(mode.name).containsExactly(
                    listOf("east", "100", "3", "2"),
                    listOf("mixed", "200", "12", "2"),
                    listOf("none", "300", null, null),
                )
            // A recompilation that changes nothing must find the columns it published.
            runBlocking { warehouse.describe(published.select) }
                .assert().isEqualTo(Described.Columns(published.columns))
        }
    }

    /**
     * A node of the version before looks up the raw access column its publication names, whatever the policy says, and
     * refuses the query without it. Under that name the records would pass for one row's access: they are never null, so
     * an order without payments would count as matched.
     */
    @Test
    fun `the view has no column by which a node that knows no access records would read them`() {
        val published = publish("former_node", JoinAccessMode.RESTRICT)
        val access = published.accessSources.single()
        val read = listOf(access.rawAccessColumn) + access.attributes.map { "${access.accessColumnPrefix}${it.name}" }
        read.assert().containsExactly(
            "__access_pay__raw",
            "__access_pay_owner",
            "__access_pay_region",
            "__access_pay_teams",
        )
        published.columns.map { it.name }.assert()
            .containsExactly("tenant_id", "order_id", "amount", "paid", "payments", "__access_pay__records")
    }

    /** A server may be set to name the parts of a tuple itself, and a cast then pairs them by name, not by position. */
    @Test
    fun `the access records are the same under every server's settings of a tuple's names`() {
        val published = publish("named", JoinAccessMode.MASK_COLUMNS)
        listOf(0 to 0, 0 to 1, 1 to 0, 1 to 1).forEach { (analyzer, named) ->
            val settings = "enable_analyzer = $analyzer, enable_named_columns_in_function_tuple = $named"
            client.queryAll(
                "SELECT toString(arraySort(tupleElement(__access_pay__records, 'access_region'))) AS regions " +
                    "FROM ${published.database}.${published.view} WHERE order_id = 'mixed' SETTINGS $settings",
            ).single().getString("regions").assert().describedAs(settings).isEqualTo("['east','west']")
        }
    }

    private fun paid(published: DatasetArtifact, regions: List<String>): Map<String, Long?> = runBlocking {
        val dataset = DatasetPublicationWatcher.datasetOf(published)
        val bindings = RoutingDatasetBindings.of(mapOf("clickhouse" to ClickHouseDatasetBindings(client)))
        val gateway = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), bindings)
            .build()
            .datasets[dataset.name]!!
        val caller = Caller.of(
            subject = "alice",
            tenantId = "t1",
            attributes = mapOf("region" to regions),
            tenantLevel = true,
        )
        gateway.list(ListQuery(MatchAllFilter), QueryCaller.of(caller)).toList().associate { row ->
            row["order_id"].asString() to row["paid"].takeUnless { it.isNull }?.asLong()
        }
    }

    @Test
    fun `a node shows what an order's payments come to only to who may read each of them`() {
        val masked = publish("masked", JoinAccessMode.MASK_COLUMNS)
        paid(masked, listOf("east")).assert().isEqualTo(mapOf("east" to 3L, "mixed" to null, "none" to null))
        paid(masked, listOf("east", "west")).assert().isEqualTo(mapOf("east" to 3L, "mixed" to 12L, "none" to null))
        paid(masked, listOf("north")).assert().isEqualTo(mapOf("east" to null, "mixed" to null, "none" to null))

        val restricted = publish("restricted", JoinAccessMode.RESTRICT)
        paid(restricted, listOf("east")).assert().isEqualTo(mapOf("east" to 3L, "none" to null))
        paid(restricted, listOf("east", "west")).assert().isEqualTo(mapOf("east" to 3L, "mixed" to 12L, "none" to null))

        val matched = publish("matched", JoinAccessMode.RESTRICT, allowUnmatched = false)
        paid(matched, listOf("east")).assert().isEqualTo(mapOf("east" to 3L))
        paid(matched, listOf("north")).assert().isEmpty()
    }

    @Test
    fun `finer identity over governed rollup is refused when masked and cursor-pages each row once under RESTRICT with ifNull`() {
        fun finerDef(mode: JoinAccessMode) = DatasetDefinition(
            sources = listOf(DatasetSource("o", ORDERS_ID)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "pay",
                    sourceId = PAYMENTS_ID,
                    groupBy = listOf("tenant_id", "order_id", "aggregate_id").map { DatasetRollupKey(it, "pay.$it") },
                    metrics = listOf(DatasetRollupMetric("paid", DatasetRollupFunction.SUM, "pay.paid")),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "pay",
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "pay.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "pay.order_id"),
                    ),
                    kind = DatasetJoinKind.LEFT,
                    accessMode = mode,
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("row_id", expression = "concat(o.aggregate_id, '/', ifNull(pay.aggregate_id, ''))"),
                DatasetColumn("paid", from = "pay.paid"),
            ),
            identity = "row_id",
        )
        val sources = mapOf(ORDERS_ID to ORDERS, PAYMENTS_ID to PAYMENTS)
        val masked = DatasetCompiler.compile(finerDef(JoinAccessMode.MASK_COLUMNS), sources, "shop", "finer_masked", 1)
            as DatasetCompilation.Invalid
        masked.problems.single().assert()
            .contains("The identity column row_id reads [pay]")
            .contains("Join it as INNER, or with accessMode RESTRICT")

        val restricted = DatasetCompiler.compile(
            finerDef(JoinAccessMode.RESTRICT),
            sources,
            "shop",
            "finer_restricted",
            1,
        ) as DatasetCompilation.Compiled
        val published = restricted.artifact.copy(columns = runBlocking { warehouse.create(restricted.artifact) })

        fun cursorRows(regions: List<String>): List<String> = runBlocking {
            val dataset = DatasetPublicationWatcher.datasetOf(published)
            val bindings = RoutingDatasetBindings.of(mapOf("clickhouse" to ClickHouseDatasetBindings(client)))
            val gateway = QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(dataset)), bindings)
                .build()
                .datasets[dataset.name]!!
            val caller = QueryCaller.of(
                Caller.of(
                    subject = "alice",
                    tenantId = "t1",
                    attributes = mapOf("region" to regions),
                    tenantLevel = true,
                ),
            )
            val rows = mutableListOf<String>()
            var cursor: String? = null
            do {
                val page = gateway.cursor(
                    CursorQuery(
                        filter = MatchAllFilter,
                        sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC)),
                        size = 1,
                        cursor = cursor,
                    ),
                    caller,
                )
                page.list.forEach { rows += it["row_id"].asString() }
                cursor = page.nextCursor
            } while (cursor != null)
            rows
        }

        cursorRows(listOf("east")).assert().containsExactly("east/p1", "east/p2", "mixed/p3", "none/")
        cursorRows(listOf("east", "west")).assert()
            .containsExactly("east/p1", "east/p2", "mixed/p3", "mixed/p4", "none/")
    }

    private companion object {
        const val DATABASE = "wow_dataset_rollup_access"
        val ORDERS_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "orders")
        val PAYMENTS_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "payments")

        val ORDERS = source("orders", "order", listOf(SourceColumn("amount", "Int64")), governed = false)
        val PAYMENTS = source(
            "payments",
            "payment",
            listOf(
                SourceColumn("order_id", "String"),
                SourceColumn("paid", "Int64"),
                SourceColumn("access", "String"),
                SourceColumn("access_owner", "Nullable(String)"),
                SourceColumn("access_region", "Nullable(String)"),
                SourceColumn("access_teams", "Array(Int64)"),
            ),
            governed = true,
        )

        /** A table as the ClickHouse Sink keeps one of an aggregate, with the access columns of a governed one. */
        fun source(table: String, aggregate: String, columns: List<SourceColumn>, governed: Boolean): SourceState {
            val region = AccessAttribute.single<PaymentState, String>("region", String::class.java)
            val rule = accessPolicy<PaymentState> {
                read(region isIn callerClaims("region"))
                write(denyAll())
            }.readRule!!
            val attributes = listOf(
                SourceAccessAttribute("owner", "string"),
                SourceAccessAttribute("region", "string"),
                SourceAccessAttribute("teams", "integer", multiple = true),
            )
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
                            access = if (governed) "policy" else "default",
                            accessAttributes = if (governed) attributes else emptyList(),
                            accessPolicyMode = if (governed) "declarative" else "",
                            accessPolicyRule = if (governed) AccessRuleJson.toCanonicalJson(rule) else "",
                        ),
                        tenantColumn = "tenant_id",
                        sensitivity = emptyList(),
                        describedColumns = allCols,
                        tableReadMode = TableReadMode.FINAL,
                    ),
                )
            }
        }
    }
}
