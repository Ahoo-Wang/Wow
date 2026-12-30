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
import me.ahoo.wow.analytics.catalog.api.dataset.ApproveDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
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
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.TimeUnit

/**
 * Real ClickHouse integration tests for #11243: publish-time key-type parity with `QueryEngine`, immediate
 * pre-approval refusal of `LEFT` rollup nullable identity vs `ifNull` cursor pagination, nullable scope rejection,
 * and `ALTER` to nullable.
 */
@OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetKeyColumnsIntegrationTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()
    private val warehouse = ClickHouseDatasetWarehouse(client)

    init {
        listOf(DATABASE, VIEW_DB).forEach {
            execute("DROP DATABASE IF EXISTS $it")
            execute("CREATE DATABASE $it")
        }
        execute(
            "CREATE TABLE $DATABASE.orders (" +
                "tenant_id String, aggregate_id String, seq_num Int64, lc_code LowCardinality(String), " +
                "nullable_id Nullable(String), lc_nullable LowCardinality(Nullable(String)), " +
                "tags Array(String), state String" +
                ") ENGINE = MergeTree ORDER BY (tenant_id, aggregate_id)",
        )
        execute(
            "CREATE TABLE $DATABASE.payments (" +
                "tenant_id String, order_id String, region String, amount Int64, state String, $ACCESS_DDL" +
                ") ENGINE = MergeTree ORDER BY (tenant_id, order_id, region)",
        )
        execute(
            "CREATE TABLE $DATABASE.nullable_tenant (" +
                "tenant_id Nullable(String), id String" +
                ") ENGINE = MergeTree ORDER BY id",
        )
        execute(
            "CREATE TABLE $DATABASE.alterable (" +
                "tenant_id String, row_id String, amount Int64" +
                ") ENGINE = MergeTree ORDER BY tenant_id",
        )
        execute(
            "INSERT INTO $DATABASE.orders VALUES " +
                "('t1', 'o-1', 1, 'C1', 'n-1', 'LN1', ['a'], '{\"seqNo\":10}'), " +
                "('t1', 'o-2', 2, 'C2', 'n-2', 'LN2', ['b'], '{\"seqNo\":20}'), " +
                "('t1', 'o-3', 3, 'C3', 'n-3', 'LN3', ['c'], '{\"seqNo\":30}')",
        )
        execute(
            "INSERT INTO $DATABASE.payments VALUES " +
                "('t1', 'o-1', 'east', 10, '{\"notes\":[{\"code\":\"N1\"}]}'), " +
                "('t1', 'o-1', 'west', 20, '{\"notes\":[{\"code\":\"N2\"}]}'), " +
                "('t1', 'o-2', 'east', 30, '{\"notes\":[{\"code\":\"N3\"}]}')",
        )
        execute("INSERT INTO $DATABASE.nullable_tenant VALUES ('t1', 'id-1')")
        execute("INSERT INTO $DATABASE.alterable VALUES ('t1', 'a-1', 100)")
    }

    @AfterAll
    fun close() {
        listOf(DATABASE, VIEW_DB).forEach { runCatching { execute("DROP DATABASE IF EXISTS $it") } }
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    /** Whether a view of the shop's [dataset] was created for [version], whatever its definition. */
    private fun viewExists(dataset: String, version: Int): Boolean = client.queryAll(
        "SELECT name FROM system.tables WHERE database = '$VIEW_DB'",
        emptyMap<String, Any>(),
    ).any { Regex("ds_shop_${dataset}_[0-9a-f]{32}_v$version").matches(it.getString("name")) }

    private fun viewColumns(view: String): List<SourceColumn> = client.queryAll(
        "SELECT name, type FROM system.columns WHERE database = '$VIEW_DB' AND table = '$view' ORDER BY position",
        emptyMap<String, Any>(),
    ).map { SourceColumn(it.getString("name"), it.getString("type")) }

    private fun engineCanRead(artifact: DatasetArtifact): Boolean = runBlocking {
        val dataset = DatasetPublicationWatcher.datasetOf(artifact)
        val bindings = RoutingDatasetBindings.of(mapOf("clickhouse" to ClickHouseDatasetBindings(client)))
        val gateway = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), bindings)
            .build()
            .datasets[dataset.name]!!
        val caller = QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1", tenantLevel = true))
        runCatching { gateway.list(ListQuery(MatchAllFilter), caller).toList() }.isSuccess
    }

    private data class ParityCase(val name: String, val definition: DatasetDefinition, val expectedAccepted: Boolean)

    private fun parityDef(
        identityCol: DatasetColumn,
        joinPayments: Boolean = false,
        unnest: Boolean = false,
        preUnnest: Boolean = false,
    ): DatasetDefinition = DatasetDefinition(
        sources = buildList {
            add(DatasetSource("o", ORDERS_ID))
            if (joinPayments) add(DatasetSource("p", PAYMENTS_ID))
        },
        subject = "o",
        unnests = if (unnest || preUnnest) listOf(DatasetUnnest("note", "p.state.notes")) else emptyList(),
        joins = if (joinPayments) {
            listOf(
                DatasetJoin(
                    alias = "p",
                    kind = DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.RESTRICT,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "p.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", if (preUnnest) "note.code" else "p.order_id"),
                    ),
                ),
            )
        } else {
            emptyList()
        },
        columns = listOf(DatasetColumn("oid", from = "o.aggregate_id"), identityCol),
        identity = identityCol.name,
    )

    private fun parityCases(): List<ParityCase> = listOf(
        ParityCase("plain_string", parityDef(DatasetColumn("k", from = "o.aggregate_id")), true),
        ParityCase("int64", parityDef(DatasetColumn("k", from = "o.seq_num")), true),
        ParityCase("low_card_string", parityDef(DatasetColumn("k", from = "o.lc_code")), true),
        ParityCase("nullable_string", parityDef(DatasetColumn("k", from = "o.nullable_id")), false),
        ParityCase("low_card_nullable", parityDef(DatasetColumn("k", from = "o.lc_nullable")), false),
        ParityCase("array_string", parityDef(DatasetColumn("k", from = "o.tags")), false),
        ParityCase("typed_json_int", parityDef(DatasetColumn("k", from = "o.state.seqNo")), false),
        ParityCase("left_direct", parityDef(DatasetColumn("k", from = "p.region"), joinPayments = true), false),
        ParityCase(
            "left_concat",
            parityDef(DatasetColumn("k", expression = "concat(o.aggregate_id, '/', p.region)"), joinPayments = true),
            false,
        ),
        ParityCase(
            "left_if_isnull",
            parityDef(DatasetColumn("k", expression = "if(isNull(p.region), '', p.region)"), joinPayments = true),
            false,
        ),
        ParityCase(
            "left_ifnull",
            parityDef(
                DatasetColumn("k", expression = "concat(o.aggregate_id, '/', ifNull(p.region, ''))"),
                joinPayments = true,
            ),
            true,
        ),
        ParityCase(
            "left_coalesce",
            parityDef(
                DatasetColumn("k", expression = "concat(o.aggregate_id, '/', coalesce(p.region, ''))"),
                joinPayments = true,
            ),
            true,
        ),
        ParityCase(
            "left_post_unnest",
            parityDef(DatasetColumn("k", from = "note.code"), joinPayments = true, unnest = true),
            false,
        ),
        ParityCase(
            "left_post_unnest_ifnull",
            parityDef(
                DatasetColumn("k", expression = "concat(o.aggregate_id, '/', ifNull(note.code, ''))"),
                joinPayments = true,
                unnest = true,
            ),
            true,
        ),
        ParityCase(
            "left_pre_unnest",
            parityDef(DatasetColumn("k", from = "note.code"), joinPayments = true, preUnnest = true),
            false,
        ),
    )

    @Test
    fun `publish refuses key types with exact parity to QueryEngine`() {
        parityCases().forEach { case ->
            val dsName = "parity_${case.name}"
            var published: DatasetArtifact? = null
            aggregateSpec(
                datasetModel(
                    datasetSources = DatasetSources { SOURCES[it] },
                    datasetWarehouse = warehouse,
                    knownAggregates = KnownAggregates { _, _ -> false },
                    datasetPolicy = DatasetPolicy(database = VIEW_DB),
                ),
                id = AnalyticsCatalogContext.datasetIdOf("shop", dsName),
                tenantId = AnalyticsCatalogContext.TENANT_ID,
            ) {
                whenCommand(DraftDataset("shop", dsName, case.definition)) { expectNoError() }
                whenCommand(PublishDataset) {
                    if (case.expectedAccepted) {
                        expectEventTypes(DatasetPublished::class)
                        expectState { published = serving() }
                    } else {
                        expectRejected(DatasetRejections.DEFINITION_INVALID)
                    }
                }
            }

            val engineAccepted = if (published != null) {
                engineCanRead(published!!)
            } else {
                viewExists(dsName, 1).assert().describedAs("dropped view for ${case.name}").isFalse()
                val raw = DatasetCompiler.compile(case.definition, SOURCES, "shop", dsName, 1, database = VIEW_DB)
                    as DatasetCompilation.Compiled
                val view = raw.artifact.view
                execute(raw.artifact.ddl)
                try {
                    engineCanRead(raw.artifact.copy(columns = viewColumns(view)))
                } finally {
                    execute("DROP VIEW IF EXISTS `$VIEW_DB`.`$view`")
                }
            }
            engineAccepted.assert().describedAs("QueryEngine parity for ${case.name}").isEqualTo(case.expectedAccepted)
        }
    }

    @Test
    fun `LEFT rollup nullable identity fails immediately on publish before approval while ifNull publishes and cursor-pages`() {
        fun rollupDef(identityColumn: DatasetColumn) = DatasetDefinition(
            sources = listOf(DatasetSource("o", ORDERS_ID)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "pay",
                    sourceId = PAYMENTS_ID,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "pay.tenant_id"),
                        DatasetRollupKey("order_id", "pay.order_id"),
                        DatasetRollupKey("region", "pay.region"),
                    ),
                    metrics = listOf(DatasetRollupMetric("paid", DatasetRollupFunction.SUM, "pay.amount")),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "pay",
                    kind = DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.RESTRICT,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "pay.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "pay.order_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("paid", from = "pay.paid"),
                identityColumn,
            ),
            identity = "row_id",
        )

        val badDef = rollupDef(DatasetColumn("row_id", from = "pay.region"))
        val goodDef = rollupDef(
            DatasetColumn("row_id", expression = "concat(o.aggregate_id, '/', ifNull(toString(pay.region), ''))"),
        )
        var publishedArtifact: DatasetArtifact? = null

        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { SOURCES[it] },
                datasetWarehouse = warehouse,
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetPolicy = DatasetPolicy(database = VIEW_DB),
            ),
            id = AnalyticsCatalogContext.datasetIdOf("shop", "rollup_keys"),
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            whenCommand(DraftDataset("shop", "rollup_keys", badDef)) { expectNoError() }
            whenCommand(PublishDataset) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) {
                    message.assert().contains("The identity column row_id is Nullable(String)")
                }
            }
            viewExists("rollup_keys", 1).assert().isFalse()

            whenCommand(ReviseDataset(goodDef)) { expectNoError() }
            whenCommand(PublishDataset) { expectEventTypes(DatasetPublicationRequested::class) }
            whenCommand(ApproveDatasetPublication, expectedVersion = 3) {
                expectEventTypes(DatasetPublished::class)
                expectState { publishedArtifact = serving() }
            }
        }

        val artifact = checkNotNull(publishedArtifact)
        val seen = runBlocking {
            val dataset = DatasetPublicationWatcher.datasetOf(artifact)
            val bindings = RoutingDatasetBindings.of(mapOf("clickhouse" to ClickHouseDatasetBindings(client)))
            val gateway = QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(dataset)), bindings)
                .build()
                .datasets[dataset.name]!!
            val caller = QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1", tenantLevel = true))
            val ids = mutableListOf<String>()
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
                page.list.forEach { ids += it["row_id"].asString() }
                cursor = page.nextCursor
            } while (cursor != null)
            ids
        }
        seen.assert().containsExactly("o-1/east", "o-1/west", "o-2/east", "o-3/")
    }

    @Test
    fun `nullable tenant scope column fails publish with DEFINITION_INVALID and leaves no view`() {
        val def = DatasetDefinition(
            sources = listOf(DatasetSource("nt", NULLABLE_TENANT_ID)),
            subject = "nt",
            columns = listOf(DatasetColumn("row_id", from = "nt.id")),
            identity = "row_id",
        )
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { SOURCES[it] },
                datasetWarehouse = warehouse,
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetPolicy = DatasetPolicy(database = VIEW_DB),
            ),
            id = AnalyticsCatalogContext.datasetIdOf("shop", "nullable_scope"),
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            whenCommand(DraftDataset("shop", "nullable_scope", def)) { expectNoError() }
            whenCommand(PublishDataset) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) {
                    message.assert().contains("The scope column tenant_id is Nullable(String)")
                }
            }
        }
        viewExists("nullable_scope", 1).assert().isFalse()
    }

    @Test
    fun `altering identity column to Nullable stops serving on recompile and fails republish with DEFINITION_INVALID`() {
        val initialCols = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("row_id", "String"),
            SourceColumn("amount", "Int64"),
        )
        var currentSource = analystSource("alterable", initialCols, tenant = "tenant_id")
        val def = DatasetDefinition(
            sources = listOf(DatasetSource("a", ALTERABLE_ID)),
            subject = "a",
            columns = listOf(
                DatasetColumn("row_id", from = "a.row_id"),
                DatasetColumn("amount", from = "a.amount"),
            ),
            identity = "row_id",
        )
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { id -> if (id == ALTERABLE_ID) currentSource else null },
                datasetWarehouse = warehouse,
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetPolicy = DatasetPolicy(database = VIEW_DB),
            ),
            id = AnalyticsCatalogContext.datasetIdOf("shop", "alter_id"),
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            whenCommand(DraftDataset("shop", "alter_id", def)) { expectNoError() }
            whenCommand(PublishDataset) { expectEventTypes(DatasetPublished::class) }

            execute("ALTER TABLE $DATABASE.alterable MODIFY COLUMN row_id Nullable(String)")
            val nullableCols = initialCols.map { if (it.name == "row_id") it.copy(type = "Nullable(String)") else it }
            currentSource = analystSource("alterable", initialCols, tenant = "tenant_id").apply {
                onSourcing(
                    SourceTableChanged(
                        "uuid-alterable",
                        "MergeTree",
                        nullableCols,
                        reopened = false,
                        tableReadMode = TableReadMode.DIRECT,
                    ),
                )
            }

            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    stillServing.assert().isFalse()
                    serving().assert().isNull()
                }
            }
            whenCommand(PublishDataset) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) {
                    message.assert().contains("The identity column row_id is Nullable(String)")
                }
            }
        }
        viewExists("alter_id", 2).assert().isFalse()
    }

    private companion object {
        const val DATABASE = "key_cols_it"
        const val VIEW_DB = "key_cols_ds_it"

        /** The access columns of a Sink's table, of rows no owner or space holds; an `INSERT` by position skips them. */
        const val ACCESS_DDL = "access String MATERIALIZED '{}', " +
            "access_owner Nullable(String) MATERIALIZED NULL, access_space Nullable(String) MATERIALIZED NULL"
        val ORDERS_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "orders")
        val PAYMENTS_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "payments")
        val NULLABLE_TENANT_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "nullable_tenant")
        val ALTERABLE_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "alterable")

        fun analystSource(table: String, columns: List<SourceColumn>, tenant: String): SourceState =
            SourceState().apply {
                onSourcing(
                    SourceDrafted(
                        "ch",
                        "clickhouse",
                        DATABASE,
                        table,
                        "uuid-$table",
                        "MergeTree",
                        columns,
                        TableReadMode.DIRECT
                    ),
                )
                onSourcing(SourceRevised(tenantColumn = tenant))
                onSourcing(SourceSensitivityReviewed(columns.map { FieldSensitivity(it.name) }))
                onSourcing(SourceReviewed)
            }

        fun wowSource(
            table: String,
            aggregate: String,
            columns: List<SourceColumn>,
            paths: List<SourcePathType>,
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
                columns = listOf(
                    SourceColumn("tenant_id", "String"),
                    SourceColumn("aggregate_id", "String"),
                    SourceColumn("seq_num", "Int64"),
                    SourceColumn("lc_code", "LowCardinality(String)"),
                    SourceColumn("nullable_id", "Nullable(String)"),
                    SourceColumn("lc_nullable", "LowCardinality(Nullable(String))"),
                    SourceColumn("tags", "Array(String)"),
                    SourceColumn("state", "String"),
                ),
                paths = listOf(
                    SourcePathType("state.seqNo", SourcePathType.SCALAR, "integer", "int64", 0),
                ),
            ),
            PAYMENTS_ID to wowSource(
                table = "payments",
                aggregate = "payment",
                columns = listOf(
                    SourceColumn("tenant_id", "String"),
                    SourceColumn("order_id", "String"),
                    SourceColumn("region", "String"),
                    SourceColumn("amount", "Int64"),
                    SourceColumn("state", "String"),
                    SourceColumn("access", "String"),
                    SourceColumn("access_owner", "Nullable(String)"),
                    SourceColumn("access_space", "Nullable(String)"),
                ),
                paths = listOf(
                    SourcePathType("state.notes", SourcePathType.ARRAY, arrayDepth = 0),
                    SourcePathType("state.notes.code", SourcePathType.SCALAR, "string", arrayDepth = 1),
                ),
            ),
            NULLABLE_TENANT_ID to analystSource(
                table = "nullable_tenant",
                columns = listOf(SourceColumn("tenant_id", "Nullable(String)"), SourceColumn("id", "String")),
                tenant = "tenant_id",
            ),
        )
    }
}
