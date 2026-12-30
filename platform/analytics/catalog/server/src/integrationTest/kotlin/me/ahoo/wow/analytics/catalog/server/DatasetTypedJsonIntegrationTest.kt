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
import com.clickhouse.client.api.query.GenericRecord
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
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
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetSources
import me.ahoo.wow.analytics.catalog.domain.dataset.datasetModel
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.util.concurrent.TimeUnit

/**
 * End-to-end ClickHouse 25.3 verification of typed JSON extraction, `#9629` empty-string join guards, `LEFT JOIN`
 * nullable `ARRAY JOIN` safety, `DatasetRollup.unnests` + `DatasetRollupMetric.expression`, right-hand pre-unnest
 * chains, and independent `ANALYST` views DB schema evolution.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetTypedJsonIntegrationTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()

    init {
        listOf(DATABASE, VIEWS_DB, VIEW_OUT_DB).forEach {
            execute("DROP DATABASE IF EXISTS $it")
            execute("CREATE DATABASE $it")
        }
        execute(
            "CREATE TABLE $DATABASE.billing__invoice__state " +
                "(tenant_id String, aggregate_id String, version UInt32, state String, $ACCESS_DDL) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id)",
        )
        execute(
            "CREATE TABLE $DATABASE.billing__credit__state " +
                "(tenant_id String, aggregate_id String, version UInt32, state String, $ACCESS_DDL) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id)",
        )
        execute(
            "CREATE TABLE $DATABASE.billing__lookup__state " +
                "(tenant_id String, aggregate_id String, version UInt32, state String, $ACCESS_DDL) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id)",
        )
        execute(
            "INSERT INTO $DATABASE.billing__invoice__state VALUES " +
                "('t1', 'inv-1', 1, '{\"seqNo\":101,\"seqText\":\"101\",\"amountText\":\"3.25\"," +
                "\"bigNum\":\"123456789012345678901234567890\",\"bigNumUnquoted\":18446744073709551615,\"rate\":1.5e-2," +
                "\"active\":true,\"items\":[" +
                "{\"id\":\"i-1\",\"sku\":\"SKU-A\",\"qty\":2,\"amount\":1.15,\"unitCost\":10.5}," +
                "{\"id\":\"i-2\",\"sku\":\"SKU-B\",\"qty\":\"3\",\"amount\":\"-5.25\",\"unitCost\":4.0}," +
                "{\"id\":\"\",\"sku\":\"SKU-EMPTY\",\"qty\":null,\"amount\":null}]}'), " +
                "('t1', 'inv-2', 1, '{\"seqNo\":\"102\",\"seqText\":\"\",\"amountText\":\"\",\"active\":false,\"items\":[]}')",
        )
        execute(
            "INSERT INTO $DATABASE.billing__credit__state VALUES " +
                "('t1', 'cr-1', 1, '{\"seqNo\":101,\"lines\":[" +
                "{\"originalItemId\":\"i-1\",\"kind\":\"DEBIT\",\"amount\":10.00}," +
                "{\"originalItemId\":\"i-1\",\"kind\":\"CREDIT\",\"amount\":3.25}," +
                "{\"originalItemId\":\"\",\"kind\":\"DEBIT\",\"amount\":999.00}]," +
                "\"batches\":[{\"lines\":[{\"id\":\"i-1\",\"amount\":6.75,\"tags\":[{\"code\":\"T1\"},{\"code\":\"T2\"}]}]}]}'), " +
                "('t1', 'cr-empty', 1, '{\"seqNo\":null,\"lines\":[],\"batches\":[]}')",
        )
        execute(
            "INSERT INTO $DATABASE.billing__lookup__state VALUES " +
                "('t1', 'inv-1', 1, '{\"notes\":[{\"code\":\"N1\"}]}')",
        )
        execute(
            "CREATE VIEW $VIEWS_DB.v_invoice_summary AS " +
                "SELECT tenant_id, aggregate_id, JSONExtractString(state, 'seqNo') AS seq_no " +
                "FROM $DATABASE.billing__invoice__state FINAL",
        )
    }

    @AfterAll
    fun close() {
        listOf(DATABASE, VIEWS_DB, VIEW_OUT_DB).forEach { runCatching { execute("DROP DATABASE IF EXISTS $it") } }
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    @Test
    fun `typed JSON extraction handles exact decimals, wideScale arithmetic, ints, bools, nulls, and missing keys`() {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("item", "inv.state.items")),
            columns = listOf(
                DatasetColumn("inv_id", from = "inv.aggregate_id"),
                DatasetColumn("seq_no", from = "inv.state.seqNo"),
                DatasetColumn("big_num", from = "inv.state.bigNum"),
                DatasetColumn("big_num_unquoted", from = "inv.state.bigNumUnquoted"),
                DatasetColumn("rate", from = "inv.state.rate"),
                DatasetColumn("active", from = "inv.state.active"),
                DatasetColumn("items_len", expression = "length(inv.state.items)"),
                DatasetColumn("item_id", from = "item.id"),
                DatasetColumn("qty", from = "item.qty"),
                DatasetColumn("amount", from = "item.amount"),
                DatasetColumn("amount_2dp", expression = "toDecimal64(item.amount, 2)"),
                DatasetColumn("cost_mul", expression = "item.qty * item.unitCost"),
            ),
            identity = null,
        )
        val compiled = DatasetCompiler.compile(definition, SOURCES, "billing", "typed_ch", 1, database = VIEW_OUT_DB)
            as DatasetCompilation.Compiled
        execute(compiled.artifact.ddl)

        val rows = client.queryAll("SELECT * FROM $VIEW_OUT_DB.${compiled.artifact.view} ORDER BY inv_id, item_id")
        rows.size.assert().isEqualTo(4)

        val item1 = rows.first { it.getString("item_id") == "i-1" }
        item1.getLong("seq_no").assert().isEqualTo(101L)
        item1.getString("big_num").assert().isEqualTo("123456789012345678901234567890")
        item1.getString("big_num_unquoted").assert().isEqualTo("18446744073709551615")
        item1.getLong("items_len").assert().isEqualTo(3L)
        item1.getDouble("rate").assert().isEqualTo(0.015)
        item1.getBoolean("active").assert().isEqualTo(true)
        item1.getLong("qty").assert().isEqualTo(2L)
        BigDecimal(item1.getString("amount_2dp")).compareTo(BigDecimal("1.15")).assert().isEqualTo(0)
        item1.getDouble("cost_mul").assert().isEqualTo(21.0)

        val item2 = rows.first { it.getString("item_id") == "i-2" }
        item2.getLong("qty").assert().isEqualTo(3L)
        BigDecimal(item2.getString("amount_2dp")).compareTo(BigDecimal("-5.25")).assert().isEqualTo(0)

        val emptyItem = rows.first { it.getString("inv_id") == "inv-1" && it.getString("item_id") == "" }
        emptyItem.getObject("qty").assert().isNull()
        emptyItem.getObject("amount").assert().isNull()

        val inv2 = rows.first { it.getString("inv_id") == "inv-2" }
        inv2.getLong("seq_no").assert().isEqualTo(102L)
        inv2.getBoolean("active").assert().isEqualTo(false)
        inv2.getLong("items_len").assert().isEqualTo(0L)
        inv2.getObject("qty").assert().isNull()
    }

    @Test
    fun `mixed-type rollup keys join cleanly against text paths on ClickHouse 25_3`() {
        val definition = mixedRollupKeysDefinition()
        val compiled = DatasetCompiler.compile(
            definition,
            SOURCES,
            "billing",
            "mixed_rollup_keys_ch",
            1,
            database = VIEW_OUT_DB,
        ) as DatasetCompilation.Compiled
        execute(compiled.artifact.ddl)
        val rows = client.queryAll("SELECT * FROM $VIEW_OUT_DB.${compiled.artifact.view} ORDER BY inv_id")
        val inv1 = rows.first { it.getString("inv_id") == "inv-1" }
        inv1.getLong("seq_cnt").assert().isEqualTo(1L)
        inv1.getLong("amt_cnt").assert().isEqualTo(1L)
        val inv2 = rows.first { it.getString("inv_id") == "inv-2" }
        inv2.getObject("seq_cnt").assert().isNull()
        inv2.getObject("amt_cnt").assert().isNull()
    }

    private fun mixedRollupKeysDefinition(): DatasetDefinition = DatasetDefinition(
        sources = listOf(DatasetSource("inv", INVOICE_ID)),
        subject = "inv",
        rollups = listOf(
            DatasetRollup(
                alias = "cr_seq",
                sourceId = CREDIT_ID,
                groupBy = listOf(
                    DatasetRollupKey("tenant_id", "cr_seq.tenant_id"),
                    DatasetRollupKey("seq_key", "cr_seq.state.seqNo"),
                ),
                metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
            ),
            DatasetRollup(
                alias = "cr_amt",
                sourceId = CREDIT_ID,
                unnests = listOf(DatasetUnnest("cl", "cr_amt.state.lines")),
                groupBy = listOf(
                    DatasetRollupKey("tenant_id", "cr_amt.tenant_id"),
                    DatasetRollupKey("amt_key", "cl.amount"),
                ),
                metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
            ),
        ),
        joins = listOf(
            DatasetJoin(
                alias = "cr_seq",
                kind = DatasetJoinKind.LEFT,
                on = listOf(
                    DatasetJoinKey("inv.tenant_id", "cr_seq.tenant_id"),
                    DatasetJoinKey("inv.state.seqText", "cr_seq.seq_key"),
                ),
            ),
            DatasetJoin(
                alias = "cr_amt",
                kind = DatasetJoinKind.LEFT,
                on = listOf(
                    DatasetJoinKey("inv.tenant_id", "cr_amt.tenant_id"),
                    DatasetJoinKey("inv.state.amountText", "cr_amt.amt_key"),
                ),
            ),
        ),
        columns = listOf(
            DatasetColumn("inv_id", from = "inv.aggregate_id"),
            DatasetColumn("seq_cnt", from = "cr_seq.cnt"),
            DatasetColumn("amt_cnt", from = "cr_amt.cnt"),
        ),
        identity = "inv_id",
    )

    @Test
    fun `rollup unnests, signed metric expression, nullIf guard, and right-hand pre-unnest run on ClickHouse 25_3`() {
        val definition = invoiceCostDefinition()
        val compiled = DatasetCompiler.compile(
            definition,
            SOURCES,
            "billing",
            "invoice_cost_e2e",
            1,
            database = VIEW_OUT_DB,
        ) as DatasetCompilation.Compiled
        execute(compiled.artifact.ddl)

        val rows = client.queryAll(
            "SELECT * FROM $VIEW_OUT_DB.${compiled.artifact.view} ORDER BY inv_id, item_id, tag_code",
        )
        val i1Rows = rows.filter { it.getString("item_id") == "i-1" }
        i1Rows.map { it.getString("tag_code") }.assert().containsExactly("T1", "T2")
        i1Rows.first().getDouble("net_cost").assert().isEqualTo(6.75)
        i1Rows.first().getLong("line_cnt").assert().isEqualTo(2L)
        BigDecimal(i1Rows.first().getString("pre_amount")).compareTo(BigDecimal("6.75")).assert().isEqualTo(0)

        val emptyRow = rows.first { it.getString("inv_id") == "inv-1" && it.getString("item_id") == "" }
        emptyRow.getObject("net_cost").assert().isNull()
        emptyRow.getObject("line_cnt").assert().isNull()
    }

    @Test
    fun `normal LEFT JOIN unnest under join_use_nulls executes cleanly and keeps a missing text NULL`() {
        val leftUnnestDef = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("lk", LOOKUP_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("note", "lk.state.notes")),
            joins = listOf(
                DatasetJoin(
                    alias = "lk",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "lk.tenant_id"),
                        DatasetJoinKey("inv.aggregate_id", "lk.aggregate_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("inv_id", from = "inv.aggregate_id"),
                DatasetColumn("note_code", from = "note.code"),
            ),
        )
        val compiled = DatasetCompiler.compile(
            leftUnnestDef,
            SOURCES,
            "billing",
            "left_unnest_ch",
            1,
            database = VIEW_OUT_DB,
        ) as DatasetCompilation.Compiled
        execute(compiled.artifact.ddl)
        val leftRows = client.queryAll("SELECT * FROM $VIEW_OUT_DB.${compiled.artifact.view} ORDER BY inv_id")
        leftRows.associate { it.getString("inv_id") to it.getObject("note_code") }
            .assert().isEqualTo(mapOf("inv-1" to "N1", "inv-2" to null))
    }

    @Test
    fun `independent ANALYST views DB survives adding a column stillServing and stops serving on dropped column`() {
        val viewId = AnalyticsCatalogContext.sourceIdOf("ch", VIEWS_DB, "v_invoice_summary")
        val initialCols = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("seq_no", "String"),
        )
        var currentSource = analystView(initialCols, initialCols)
        val def = DatasetDefinition(
            sources = listOf(DatasetSource("v", viewId)),
            subject = "v",
            columns = listOf(DatasetColumn("id", from = "v.aggregate_id"), DatasetColumn("seq_no", from = "v.seq_no")),
            identity = "id",
        )
        val warehouse = ClickHouseDatasetWarehouse(client)
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { id -> if (id == viewId) currentSource else null },
                datasetWarehouse = warehouse,
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetPolicy = DatasetPolicy(database = VIEW_OUT_DB),
            ),
            id = AnalyticsCatalogContext.datasetIdOf("billing", "v_ds"),
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            whenCommand(DraftDataset("billing", "v_ds", def)) { expectNoError() }
            whenCommand(PublishDataset) { expectEventTypes(DatasetPublished::class) }

            // Adding an extra column reopens ANALYST source for review, yet published view keeps serving (stillServing = true)!
            execute(
                "CREATE OR REPLACE VIEW $VIEWS_DB.v_invoice_summary AS " +
                    "SELECT tenant_id, aggregate_id, JSONExtractString(state, 'seqNo') AS seq_no, 'ok' AS extra_col " +
                    "FROM $DATABASE.billing__invoice__state FINAL",
            )
            currentSource = analystView(initialCols, initialCols + SourceColumn("extra_col", "String"))
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState { stillServing.assert().isTrue() }
            }

            // Dropping a referenced column breaks the view -> stillServing = false (409 dataset-unavailable)!
            execute(
                "CREATE OR REPLACE VIEW $VIEWS_DB.v_invoice_summary AS " +
                    "SELECT tenant_id, aggregate_id FROM $DATABASE.billing__invoice__state FINAL",
            )
            currentSource = analystView(initialCols, initialCols.filter { it.name != "seq_no" })
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState { stillServing.assert().isFalse() }
            }
        }
    }

    private fun analystView(initial: List<SourceColumn>, current: List<SourceColumn>): SourceState =
        SourceState().apply {
            onSourcing(
                SourceDrafted(
                    "ch",
                    "clickhouse",
                    VIEWS_DB,
                    "v_invoice_summary",
                    "uuid-v",
                    "View",
                    initial,
                    TableReadMode.DIRECT
                ),
            )
            onSourcing(SourceRevised(tenantColumn = "tenant_id"))
            onSourcing(SourceSensitivityReviewed(initial.map { FieldSensitivity(it.name) }))
            onSourcing(SourceReviewed)
            if (current != initial) {
                onSourcing(
                    SourceTableChanged(
                        "uuid-v",
                        "View",
                        current,
                        reopened = true,
                        tableReadMode = TableReadMode.DIRECT,
                    ),
                )
            }
        }

    private fun invoiceCostDefinition(): DatasetDefinition = DatasetDefinition(
        sources = listOf(
            DatasetSource("inv", INVOICE_ID),
            DatasetSource("cr_pre", CREDIT_ID),
            DatasetSource("lk", LOOKUP_ID),
        ),
        subject = "inv",
        unnests = listOf(
            DatasetUnnest("item", "inv.state.items"),
            DatasetUnnest("batch", "cr_pre.state.batches"),
            DatasetUnnest("bline", "batch.lines"),
            DatasetUnnest("btag", "bline.tags"),
        ),
        rollups = listOf(creditRollup()),
        joins = listOf(
            DatasetJoin(
                alias = "cr_roll",
                kind = DatasetJoinKind.LEFT,
                on = listOf(
                    DatasetJoinKey("inv.tenant_id", "cr_roll.tenant_id"),
                    DatasetJoinKey("item.id", "cr_roll.orig_item_id"),
                ),
            ),
            DatasetJoin(
                alias = "cr_pre",
                kind = DatasetJoinKind.LEFT,
                on = listOf(
                    DatasetJoinKey("inv.tenant_id", "cr_pre.tenant_id"),
                    DatasetJoinKey("item.id", "bline.id"),
                ),
            ),
            DatasetJoin(
                alias = "lk",
                kind = DatasetJoinKind.LEFT,
                on = listOf(
                    DatasetJoinKey("inv.tenant_id", "lk.tenant_id"),
                    DatasetJoinKey("inv.aggregate_id", "lk.aggregate_id"),
                ),
            ),
        ),
        columns = listOf(
            DatasetColumn("inv_id", from = "inv.aggregate_id"),
            DatasetColumn("item_id", from = "item.id"),
            DatasetColumn("net_cost", from = "cr_roll.net_cost"),
            DatasetColumn("line_cnt", from = "cr_roll.line_cnt"),
            DatasetColumn("pre_amount", from = "bline.amount"),
            DatasetColumn("tag_code", from = "btag.code"),
        ),
        identity = null,
    )

    private fun creditRollup(): DatasetRollup = DatasetRollup(
        alias = "cr_roll",
        sourceId = CREDIT_ID,
        unnests = listOf(DatasetUnnest("cl", "cr_roll.state.lines")),
        groupBy = listOf(
            DatasetRollupKey("tenant_id", "cr_roll.tenant_id"),
            DatasetRollupKey("orig_item_id", "cl.originalItemId"),
        ),
        metrics = listOf(
            DatasetRollupMetric(
                name = "net_cost",
                function = DatasetRollupFunction.SUM,
                expression = "if(cl.kind = 'CREDIT', -cl.amount, cl.amount)",
            ),
            DatasetRollupMetric("line_cnt", DatasetRollupFunction.COUNT),
        ),
    )

    private fun Client.queryAll(sql: String): List<GenericRecord> = queryAll(sql, emptyMap<String, Any>()).toList()

    private companion object {
        const val DATABASE = "typed_json_it"
        const val VIEWS_DB = "typed_json_views_it"
        const val VIEW_OUT_DB = "typed_json_ds_it"
        val INVOICE_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "billing__invoice__state")
        val CREDIT_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "billing__credit__state")
        val LOOKUP_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "billing__lookup__state")

        val BASE_COLS = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("version", "UInt32"),
            SourceColumn("state", "String"),
            SourceColumn("access", "String"),
            SourceColumn("access_owner", "Nullable(String)"),
            SourceColumn("access_space", "Nullable(String)"),
        )

        /** The access columns of a Sink's table, of rows no owner or space holds; an `INSERT` by position skips them. */
        const val ACCESS_DDL = "access String MATERIALIZED '{}', " +
            "access_owner Nullable(String) MATERIALIZED NULL, access_space Nullable(String) MATERIALIZED NULL"

        fun wowState(table: String, aggregate: String, paths: List<SourcePathType>): SourceState = SourceState().apply {
            onSourcing(
                WowEnrichmentAdopted(
                    connection = "ch",
                    engine = "clickhouse",
                    database = DATABASE,
                    table = table,
                    tableUuid = "uuid-$aggregate",
                    tableEngine = "ReplacingMergeTree",
                    columns = BASE_COLS,
                    enrichment = WowEnrichment(
                        service = "billing-service",
                        context = "billing",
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
                    describedColumns = BASE_COLS,
                    pathTypes = paths,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }

        val SOURCES = mapOf(
            INVOICE_ID to wowState(
                "billing__invoice__state",
                "invoice",
                listOf(
                    SourcePathType("state.seqNo", SourcePathType.SCALAR, "integer", "int64", 0),
                    SourcePathType("state.seqText", SourcePathType.SCALAR, "string", arrayDepth = 0),
                    SourcePathType("state.amountText", SourcePathType.SCALAR, "string", arrayDepth = 0),
                    SourcePathType("state.bigNum", SourcePathType.SCALAR, "integer", arrayDepth = 0),
                    SourcePathType("state.bigNumUnquoted", SourcePathType.SCALAR, "integer", arrayDepth = 0),
                    SourcePathType("state.rate", SourcePathType.SCALAR, "number", arrayDepth = 0),
                    SourcePathType("state.active", SourcePathType.SCALAR, "boolean", arrayDepth = 0),
                    SourcePathType("state.items", SourcePathType.ARRAY, arrayDepth = 0),
                    SourcePathType("state.items.id", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.items.sku", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.items.qty", SourcePathType.SCALAR, "integer", "int32", 1),
                    SourcePathType("state.items.amount", SourcePathType.SCALAR, "number", "decimal", 1),
                    SourcePathType("state.items.unitCost", SourcePathType.SCALAR, "number", "decimal", 1),
                ),
            ),
            CREDIT_ID to wowState(
                "billing__credit__state",
                "credit",
                listOf(
                    SourcePathType("state.seqNo", SourcePathType.SCALAR, "integer", "int64", 0),
                    SourcePathType("state.lines", SourcePathType.ARRAY, arrayDepth = 0),
                    SourcePathType("state.lines.originalItemId", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.lines.kind", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.lines.amount", SourcePathType.SCALAR, "number", "decimal", 1),
                    SourcePathType("state.batches", SourcePathType.ARRAY, arrayDepth = 0),
                    SourcePathType("state.batches.lines", SourcePathType.ARRAY, arrayDepth = 1),
                    SourcePathType("state.batches.lines.id", SourcePathType.SCALAR, "string", arrayDepth = 2),
                    SourcePathType("state.batches.lines.amount", SourcePathType.SCALAR, "number", "decimal", 2),
                    SourcePathType("state.batches.lines.tags", SourcePathType.ARRAY, arrayDepth = 2),
                    SourcePathType("state.batches.lines.tags.code", SourcePathType.SCALAR, "string", arrayDepth = 3),
                ),
            ),
            LOOKUP_ID to wowState(
                "billing__lookup__state",
                "lookup",
                listOf(
                    SourcePathType("state.notes", SourcePathType.ARRAY, arrayDepth = 0),
                    SourcePathType("state.notes.code", SourcePathType.SCALAR, "string", arrayDepth = 1),
                ),
            ),
        )
    }
}
