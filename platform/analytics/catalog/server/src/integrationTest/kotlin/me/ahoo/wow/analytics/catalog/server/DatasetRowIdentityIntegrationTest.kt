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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetPolicy
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetRejections
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetSources
import me.ahoo.wow.analytics.catalog.domain.dataset.datasetModel
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetBindings
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.dataset.RoutingDatasetBindings
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

/**
 * A dataset's identity that several rows share, on a ClickHouse server (#11665): one that reads nothing of an unnest is
 * refused before a view is created; what no definition shows, a value repeated within an array and a plain 1:N join,
 * fails the cursor and the stream that would go on after one of the rows and skip the others.
 */
@OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetRowIdentityIntegrationTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()
    private val warehouse = ClickHouseDatasetWarehouse(client)
    private val caller = QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1", tenantLevel = true))

    init {
        listOf(DATABASE, VIEW_DB).forEach {
            execute("DROP DATABASE IF EXISTS $it")
            execute("CREATE DATABASE $it")
        }
        listOf("orders", "bulk_orders").forEach { table ->
            execute(
                "CREATE TABLE $DATABASE.$table (tenant_id String, aggregate_id String, state String) " +
                    "ENGINE = MergeTree ORDER BY (tenant_id, aggregate_id)",
            )
        }
        execute(
            "CREATE TABLE $DATABASE.payments (tenant_id String, order_id String, amount Int64, $ACCESS_DDL) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, order_id)",
        )
        // A bought one sku twice, as two lines of 1 and 2.
        execute(
            "INSERT INTO $DATABASE.orders VALUES " +
                "('t1', 'A', '{\"items\":[{\"sku\":\"s1\",\"qty\":1},{\"sku\":\"s1\",\"qty\":2}]}'), " +
                "('t1', 'B', '{\"items\":[{\"sku\":\"s1\",\"qty\":1}]}')",
        )
        // As many orders as a stream's chunk holds, each paid once, but for the last, paid twice.
        execute(
            "INSERT INTO $DATABASE.bulk_orders " +
                "SELECT 't1', concat('o-', leftPad(toString(number), 3, '0')), '{}' FROM numbers(1, $CHUNK)",
        )
        execute(
            "INSERT INTO $DATABASE.payments " +
                "SELECT 't1', concat('o-', leftPad(toString(number), 3, '0')), number FROM numbers(1, $CHUNK)",
        )
        execute("INSERT INTO $DATABASE.payments VALUES ('t1', 'o-$CHUNK', 1)")
    }

    @AfterAll
    fun close() {
        listOf(DATABASE, VIEW_DB).forEach { runCatching { execute("DROP DATABASE IF EXISTS $it") } }
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private fun datasets() = datasetModel(
        datasetSources = DatasetSources { SOURCES[it] },
        datasetWarehouse = warehouse,
        knownAggregates = KnownAggregates { _, _ -> false },
        datasetPolicy = DatasetPolicy(database = VIEW_DB),
    )

    private fun publish(name: String, definition: DatasetDefinition): DatasetArtifact {
        var published: DatasetArtifact? = null
        aggregateSpec(
            datasets(),
            id = AnalyticsCatalogContext.datasetIdOf("shop", name),
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            whenCommand(DraftDataset("shop", name, definition)) { expectNoError() }
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState { published = serving() }
            }
        }
        return checkNotNull(published)
    }

    private fun gateway(artifact: DatasetArtifact): QueryGateway {
        val dataset = DatasetPublicationWatcher.datasetOf(artifact)
        val bindings = RoutingDatasetBindings.of(mapOf("clickhouse" to ClickHouseDatasetBindings(client)))
        return checkNotNull(
            QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(dataset)), bindings)
                .build()
                .datasets[dataset.name],
        )
    }

    private fun by(vararg fields: String): List<Sort> = fields.map { Sort(QueryField(it), Sort.Direction.ASC) }

    /** Every line of every order, each row named by [rowId]. */
    private fun orderLines(rowId: DatasetColumn) = DatasetDefinition(
        sources = listOf(DatasetSource("o", ORDERS_ID)),
        subject = "o",
        unnests = listOf(DatasetUnnest("item", "o.state.items")),
        columns = listOf(
            DatasetColumn("order_id", from = "o.aggregate_id"),
            DatasetColumn("sku", from = "item.sku"),
            // Never null, as a column that orders a cursor is.
            DatasetColumn("qty", expression = "ifNull(item.qty, 0)"),
            rowId,
        ),
        identity = rowId.name,
    )

    @Test
    fun `an identity of the order alone is refused as a draft and at publish, and no view is created`() {
        val definition = orderLines(DatasetColumn("row_id", from = "o.aggregate_id"))
        val refusal = "The identity column row_id reads nothing of the unnests [item]"
        aggregateSpec(
            datasets(),
            id = AnalyticsCatalogContext.datasetIdOf("shop", "order_alone"),
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            whenCommand(DraftDataset("shop", "order_alone", definition)) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) { message.assert().contains(refusal) }
            }
        }
        // One drafted before the rule.
        aggregateSpec(
            datasets(),
            id = AnalyticsCatalogContext.datasetIdOf("shop", "order_alone"),
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            given(DatasetDrafted("shop", "order_alone", definition, listOf(ORDERS_ID)))
            whenCommand(PublishDataset) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) { message.assert().contains(refusal) }
            }
        }
        client.queryAll(
            "SELECT name FROM system.tables WHERE database = '$VIEW_DB' AND name LIKE '%order_alone%'",
            emptyMap<String, Any>(),
        ).assert().isEmpty()
    }

    @Test
    fun `a sku twice in one order fails a cursor that would skip a line, and not one that sorts them apart`(): Unit =
        runBlocking {
            val rowId = DatasetColumn(
                "row_id",
                expression = "concat(o.aggregate_id, ':', ifNull(toString(item.sku), ''))",
            )
            val gateway = gateway(publish("repeated_sku", orderLines(rowId)))
            gateway.count(CountQuery(MatchAllFilter), caller).count.assert().isEqualTo(3L)

            assertThrows<QueryExecutionException> {
                gateway.cursor(CursorQuery(MatchAllFilter, sort = by("order_id"), size = 1), caller)
            }.message.assert().contains("share one cursor position")

            val lines = mutableListOf<String>()
            var cursor: String? = null
            do {
                val query = CursorQuery(MatchAllFilter, sort = by("qty", "order_id"), size = 1, cursor = cursor)
                val page = gateway.cursor(query, caller)
                page.list.forEach { lines += "${it["order_id"].asString()}/${it["qty"].asLong()}" }
                cursor = page.nextCursor
            } while (cursor != null && lines.size <= MAX_LINES)
            lines.assert().containsExactly("A/1", "B/1", "A/2")
        }

    @Test
    fun `an order paid twice across a stream's chunks fails the stream instead of ending it a payment early`(): Unit =
        runBlocking {
            val definition = DatasetDefinition(
                sources = listOf(DatasetSource("o", BULK_ORDERS_ID), DatasetSource("p", PAYMENTS_ID)),
                subject = "o",
                joins = listOf(
                    DatasetJoin(
                        alias = "p",
                        kind = DatasetJoinKind.LEFT,
                        accessMode = JoinAccessMode.RESTRICT,
                        on = listOf(
                            DatasetJoinKey("o.tenant_id", "p.tenant_id"),
                            DatasetJoinKey("o.aggregate_id", "p.order_id"),
                        ),
                    ),
                ),
                columns = listOf(
                    DatasetColumn("order_id", from = "o.aggregate_id"),
                    DatasetColumn("amount", from = "p.amount"),
                ),
                identity = "order_id",
            )
            val gateway = gateway(publish("order_payments", definition))
            gateway.count(CountQuery(MatchAllFilter), caller).count.assert().isEqualTo(CHUNK + 1L)

            val payments = ListQuery(MatchAllFilter, sort = by("order_id"))
            assertThrows<QueryExecutionException> { gateway.stream(payments, caller).toList() }
                .message.assert().contains("share one cursor position")
        }

    private companion object {
        const val DATABASE = "row_identity_it"
        const val VIEW_DB = "row_identity_ds_it"
        const val CHUNK = QueryGateway.DEFAULT_STREAM_CHUNK_SIZE
        const val MAX_LINES = 10

        /** A Sink's access columns, of rows no owner or space holds; an `INSERT` by position skips them. */
        const val ACCESS_DDL = "access String MATERIALIZED '{}', " +
            "access_owner Nullable(String) MATERIALIZED NULL, access_space Nullable(String) MATERIALIZED NULL"
        val ORDERS_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "orders")
        val BULK_ORDERS_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "bulk_orders")
        val PAYMENTS_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "payments")

        val ORDER_COLUMNS = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("state", "String"),
        )

        fun wowSource(
            table: String,
            aggregate: String,
            columns: List<SourceColumn>,
            paths: List<SourcePathType> = emptyList(),
        ): SourceState = SourceState().apply {
            onSourcing(
                WowEnrichmentAdopted(
                    connection = "ch",
                    engine = "clickhouse",
                    database = DATABASE,
                    table = table,
                    tableUuid = "uuid-$aggregate",
                    tableEngine = "MergeTree",
                    columns = columns,
                    enrichment = WowEnrichment(
                        service = "shop-service",
                        context = "shop",
                        aggregate = aggregate,
                        role = "state",
                        ownership = "TENANT",
                        fingerprint = "fp-$aggregate",
                        writer = "wow_sink",
                        writtenAt = "t",
                        access = "default",
                    ),
                    tenantColumn = "tenant_id",
                    declaredPaths = paths.map { it.path },
                    describedColumns = columns,
                    pathTypes = paths,
                    tableReadMode = TableReadMode.DIRECT,
                ),
            )
        }

        val SOURCES: Map<String, SourceState> = mapOf(
            ORDERS_ID to wowSource(
                table = "orders",
                aggregate = "order",
                columns = ORDER_COLUMNS,
                paths = listOf(
                    SourcePathType("state.items", SourcePathType.ARRAY, arrayDepth = 0),
                    SourcePathType("state.items.sku", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.items.qty", SourcePathType.SCALAR, "integer", "int64", arrayDepth = 1),
                ),
            ),
            BULK_ORDERS_ID to wowSource(table = "bulk_orders", aggregate = "bulk_order", columns = ORDER_COLUMNS),
            PAYMENTS_ID to wowSource(
                table = "payments",
                aggregate = "payment",
                columns = listOf(
                    SourceColumn("tenant_id", "String"),
                    SourceColumn("order_id", "String"),
                    SourceColumn("amount", "Int64"),
                    SourceColumn("access", "String"),
                    SourceColumn("access_owner", "Nullable(String)"),
                    SourceColumn("access_space", "Nullable(String)"),
                ),
            ),
        )
    }
}
