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
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetWarehouseException
import me.ahoo.wow.analytics.catalog.domain.dataset.Described
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

/**
 * Nested unnests on a ClickHouse server (#11664): its former analyzer (`enable_analyzer = 0`) refuses a `SELECT` with
 * two `ARRAY JOIN`s, so a view that expands an array inside an array has one to each `SELECT`. Such a view is published
 * and read under either analyzer, with the same rows, and by the tenant key of the source under its subqueries.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetNestedUnnestIntegrationTest {
    private val container = WowContainers.clickHouse
    private val client: Client = clientOf()
    private val former: Client = clientOf("enable_analyzer" to "0")
    private val analyzers = mapOf("the server's analyzer" to client, "enable_analyzer = 0" to former)

    init {
        listOf(DATABASE, VIEWS).forEach {
            execute("DROP DATABASE IF EXISTS $it")
            execute("CREATE DATABASE $it")
        }
        execute(
            "CREATE TABLE $DATABASE.billing__invoice__state " +
                "(tenant_id String, aggregate_id String, version UInt32, state String) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id)",
        )
        execute(
            "CREATE TABLE $DATABASE.billing__credit__state " +
                "(tenant_id String, aggregate_id String, version UInt32, state String, access String, access_region String) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id)",
        )
        execute(
            """
            INSERT INTO $DATABASE.billing__invoice__state VALUES
            ('t1', 'inv-1', 1, '{"items":[{"id":"i1","creditId":"cr-1"},{"id":"i2","creditId":"cr-none"}]}'),
            ('t1', 'inv-2', 1, '{"items":[{"id":"i3","creditId":"cr-2"}]}'),
            ('t1', 'inv-3', 1, '{"items":[]}'),
            ('t2', 'inv-1', 1, '{"items":[{"id":"i4","creditId":"cr-3"}]}')
            """.trimIndent(),
        )
        // The former state of cr-1, which only a merge or FINAL leaves out.
        execute(
            """
            INSERT INTO $DATABASE.billing__credit__state VALUES
            ('t1', 'cr-1', 1, '{"batches":[{"id":"b0","lines":[{"id":"inv-1","amount":7,"subItems":[]}]}]}', '{}', 'north')
            """.trimIndent(),
        )
        execute(
            """
            INSERT INTO $DATABASE.billing__credit__state VALUES
            ('t1', 'cr-1', 2, '{"batches":[
                {"id":"b1","lines":[
                    {"id":"inv-1","amount":15,"subItems":[{"code":"s1"},{"code":"s2"}]},
                    {"id":"inv-2","amount":22,"subItems":[]}]},
                {"id":"b2","lines":[]},
                {"id":"b3","lines":[{"id":"inv-1","amount":5,"subItems":[{"code":"s3"}]}]}]}', '{}', 'east'),
            ('t1', 'cr-2', 1, '{"batches":[]}', '{}', 'east'),
            ('t2', 'cr-3', 1, '{"batches":[{"id":"b4","lines":[{"id":"inv-1","amount":90,"subItems":[{"code":"s4"}]}]}]}', '{}', 'west')
            """.trimIndent(),
        )
    }

    @AfterAll
    fun close() {
        listOf(DATABASE, VIEWS).forEach { runCatching { execute("DROP DATABASE IF EXISTS $it") } }
        former.close()
        client.close()
    }

    private fun clientOf(vararg settings: Pair<String, String>): Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .apply { settings.forEach { (name, value) -> serverSetting(name, value) } }
        .build()

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private fun compile(name: String, definition: DatasetDefinition): DatasetArtifact {
        val compiled = DatasetCompiler.compile(definition, SOURCES, "billing", name, 1, database = VIEWS)
        return (compiled as DatasetCompilation.Compiled).artifact
    }

    /** The view of [definition], which the warehouse has created and probed under either analyzer. */
    private fun publish(name: String, definition: DatasetDefinition): DatasetArtifact =
        compile(name, definition).also { artifact ->
            runBlocking { analyzers.values.forEach { ClickHouseDatasetWarehouse(it).create(artifact) } }
        }

    /** Each row of [artifact]'s view as the text of its [values], `-` for a null one. */
    private fun Client.rowsOf(artifact: DatasetArtifact, vararg values: String): List<String> {
        val row = values.joinToString(", ") { "ifNull(toString($it), '-')" }
        return queryAll("SELECT concatWithSeparator('/', $row) AS line FROM ${artifact.database}.${artifact.view}")
            .map { it.getString("line") }
    }

    private fun Client.queryAll(sql: String): List<GenericRecord> = queryAll(sql, emptyMap<String, Any>()).toList()

    /** Every sub-item of every line of every batch of a credit, whose rows an access policy decides. */
    private fun creditSubItems(): DatasetDefinition = DatasetDefinition(
        sources = listOf(DatasetSource("cr", CREDIT_ID)),
        subject = "cr",
        unnests = CREDIT_LINES + DatasetUnnest("sub", "bline.subItems"),
        columns = listOf(
            DatasetColumn("credit_id", from = "cr.aggregate_id"),
            DatasetColumn("batch_id", from = "batch.id"),
            DatasetColumn("line_id", from = "bline.id"),
            DatasetColumn("amount", from = "bline.amount"),
            DatasetColumn("code", from = "sub.code"),
        ),
        identity = "credit_id",
    )

    private fun invoices(vararg columns: DatasetColumn): DatasetDefinition = DatasetDefinition(
        sources = listOf(DatasetSource("inv", INVOICE_ID)),
        subject = "inv",
        columns = listOf(DatasetColumn("invoice_id", from = "inv.aggregate_id")) + columns,
        identity = "invoice_id",
    )

    private fun creditJoin(kind: DatasetJoinKind, left: String, right: String): DatasetJoin =
        DatasetJoin("cr", listOf(DatasetJoinKey("inv.tenant_id", "cr.tenant_id"), DatasetJoinKey(left, right)), kind)

    @Test
    fun `chained unnests of the subject keep the rows of empty arrays under either analyzer`() {
        val artifact = publish("credit_sub_items", creditSubItems())
        analyzers.forEach { (analyzer, client) ->
            client.rowsOf(
                artifact,
                "tenant_id",
                "credit_id",
                "batch_id",
                "line_id",
                "amount",
                "code",
                "__access_cr_region"
            )
                .assert().describedAs(analyzer).containsExactlyInAnyOrder(
                    "t1/cr-1/b1/inv-1/15/s1/east",
                    "t1/cr-1/b1/inv-1/15/s2/east",
                    "t1/cr-1/b1/inv-2/22//east",
                    "t1/cr-1/b2//-//east",
                    "t1/cr-1/b3/inv-1/5/s3/east",
                    "t1/cr-2///-//east",
                    "t2/cr-3/b4/inv-1/90/s4/west",
                )
        }
    }

    @Test
    fun `chained unnests of a rollup add up each line once under either analyzer`() {
        val definition = invoices(
            DatasetColumn("total", from = "cr.total"),
            DatasetColumn("credited", from = "cr.credited")
        ).copy(
            rollups = listOf(
                DatasetRollup(
                    alias = "cr",
                    sourceId = CREDIT_ID,
                    unnests = CREDIT_LINES,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "cr.tenant_id"),
                        DatasetRollupKey("line_id", "bline.id"),
                    ),
                    metrics = listOf(
                        DatasetRollupMetric("total", DatasetRollupFunction.SUM, from = "bline.amount"),
                        DatasetRollupMetric("credited", DatasetRollupFunction.COUNT),
                    ),
                ),
            ),
            joins = listOf(creditJoin(DatasetJoinKind.LEFT, "inv.aggregate_id", "cr.line_id")),
        )
        val artifact = publish("invoice_credits", definition)
        analyzers.forEach { (analyzer, client) ->
            client.rowsOf(artifact, "tenant_id", "invoice_id", "total", "credited", "length(__access_cr__records)")
                .assert().describedAs(analyzer).containsExactlyInAnyOrder(
                    "t1/inv-1/20/2/1",
                    "t1/inv-2/22/1/1",
                    "t1/inv-3/-/-/0",
                    "t2/inv-1/90/1/1",
                )
        }
    }

    @Test
    fun `chained unnests a join keys on leave a row without a match null under either analyzer`() {
        val definition = invoices(
            DatasetColumn("batch_id", from = "batch.id"),
            DatasetColumn("amount", from = "bline.amount")
        ).let {
            it.copy(
                sources = it.sources + DatasetSource("cr", CREDIT_ID),
                unnests = CREDIT_LINES,
                joins = listOf(creditJoin(DatasetJoinKind.LEFT, "inv.aggregate_id", "bline.id")),
            )
        }
        val artifact = publish("invoice_lines", definition)
        analyzers.forEach { (analyzer, client) ->
            client.rowsOf(artifact, "tenant_id", "invoice_id", "batch_id", "amount", "__access_cr_region")
                .assert().describedAs(analyzer).containsExactlyInAnyOrder(
                    "t1/inv-1/b1/15/east",
                    "t1/inv-1/b3/5/east",
                    "t1/inv-2/b1/22/east",
                    "t1/inv-3/-/-/-",
                    "t2/inv-1/b4/90/west",
                )
        }
    }

    /**
     * The row of i3, whose credit has no batch, stays whatever the join's kind. Read by the server's own analyzer alone:
     * the join keys on an element of the view's own `ARRAY JOIN`, which is no matter of how many a `SELECT` has.
     */
    @Test
    fun `an unnest of a joined source beside one of the subject keeps each row the join matched`() {
        val matched = listOf("t1/inv-1/i1/b1", "t1/inv-1/i1/b2", "t1/inv-1/i1/b3", "t1/inv-2/i3/", "t2/inv-1/i4/b4")
        val expected = mapOf(
            DatasetJoinKind.INNER to matched,
            DatasetJoinKind.LEFT to matched + listOf("t1/inv-1/i2/", "t1/inv-3//"),
        )
        expected.forEach { (kind, rows) ->
            val definition = invoices(
                DatasetColumn("item_id", from = "item.id"),
                DatasetColumn("batch_id", from = "batch.id")
            ).let {
                it.copy(
                    sources = it.sources + DatasetSource("cr", CREDIT_ID),
                    unnests = listOf(
                        DatasetUnnest("item", "inv.state.items"),
                        DatasetUnnest("batch", "cr.state.batches")
                    ),
                    joins = listOf(creditJoin(kind, "item.creditId", "cr.aggregate_id")),
                )
            }
            val artifact = compile("item_batches_$kind", definition)
            runBlocking { ClickHouseDatasetWarehouse(client).create(artifact) }
            client.rowsOf(artifact, "tenant_id", "invoice_id", "item_id", "batch_id")
                .assert().describedAs(kind.name).containsExactlyInAnyOrderElementsOf(rows)
        }
    }

    /** The plan, not the rows, shows it: a server that stops at a subquery's `ARRAY JOIN` reads every tenant's rows. */
    @Test
    fun `a tenant's query reads the source under the subqueries by its tenant key`() {
        val artifact = publish("credit_tenant", creditSubItems())
        analyzers.forEach { (analyzer, client) ->
            val plan = client.queryAll(
                "EXPLAIN indexes = 1 SELECT * FROM ${artifact.database}.${artifact.view} WHERE tenant_id = 't1'",
            ).map { it.getString("explain").trim() }
            plan.dropWhile { it != "ReadFromMergeTree ($DATABASE.billing__credit__state)" }
                .assert().describedAs("$analyzer\n${plan.joinToString("\n")}").contains("PrimaryKey")
                .anyMatch { it.startsWith("Condition:") && "tenant_id" in it }
        }
    }

    /** What makes the views above need their subqueries, and that the warehouse publishes no view a server refuses. */
    @Test
    fun `the former analyzer refuses a SELECT with two ARRAY JOINs, and the warehouse leaves no view of one`() {
        val select = "SELECT tenant_id, aggregate_id AS credit_id, JSONExtractString(bline, 'id') AS line_id " +
            "FROM $DATABASE.billing__credit__state FINAL " +
            "LEFT ARRAY JOIN JSONExtractArrayRaw(state, 'batches') AS batch " +
            "LEFT ARRAY JOIN JSONExtractArrayRaw(batch, 'lines') AS bline"
        val flat = compile("flat", creditSubItems()).copy(
            view = "flat_v1",
            select = select,
            ddl = "CREATE OR REPLACE VIEW $VIEWS.flat_v1 AS\n$select",
        )
        runBlocking {
            ClickHouseDatasetWarehouse(client).describe(select).assert().isInstanceOf(Described.Columns::class.java)
            val warehouse = ClickHouseDatasetWarehouse(former)
            (warehouse.describe(select) as Described.Refused).reason.assert().contains("ARRAY JOIN")
            assertThrows<DatasetWarehouseException> { warehouse.create(flat) }.message.assert().contains("ARRAY JOIN")
        }
        client.queryAll(
            "SELECT name FROM system.tables WHERE database = '$VIEWS' AND name = 'flat_v1'"
        ).assert().isEmpty()
    }

    private companion object {
        const val DATABASE = "nested_unnest_it"
        const val VIEWS = "nested_unnest_ds_it"
        val INVOICE_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "billing__invoice__state")
        val CREDIT_ID = AnalyticsCatalogContext.sourceIdOf("ch", DATABASE, "billing__credit__state")
        val CREDIT_LINES = listOf(DatasetUnnest("batch", "cr.state.batches"), DatasetUnnest("bline", "batch.lines"))

        val STATE_COLS = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("version", "UInt32"),
            SourceColumn("state", "String"),
        )
        val ACCESS_COLS = listOf(SourceColumn("access", "String"), SourceColumn("access_region", "String"))

        fun wowState(aggregate: String, paths: List<SourcePathType>, governed: Boolean): SourceState = SourceState().apply {
            val columns = if (governed) STATE_COLS + ACCESS_COLS else STATE_COLS
            onSourcing(
                WowEnrichmentAdopted(
                    connection = "ch",
                    engine = "clickhouse",
                    database = DATABASE,
                    table = "billing__${aggregate}__state",
                    tableUuid = "uuid-$aggregate",
                    tableEngine = "ReplacingMergeTree",
                    columns = columns,
                    enrichment = WowEnrichment(
                        service = "billing-service",
                        context = "billing",
                        aggregate = aggregate,
                        role = "state",
                        ownership = "TENANT",
                        fingerprint = "fp-$aggregate",
                        writer = "wow_sink",
                        writtenAt = "t",
                        access = if (governed) "policy" else "default",
                        accessAttributes = if (governed) {
                            listOf(SourceAccessAttribute("region", "string"))
                        } else {
                            emptyList()
                        },
                    ),
                    tenantColumn = "tenant_id",
                    declaredPaths = paths.map { it.path },
                    describedColumns = columns,
                    pathTypes = paths,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }

        val SOURCES = mapOf(
            INVOICE_ID to wowState(
                "invoice",
                listOf(
                    SourcePathType("state.items", SourcePathType.ARRAY, arrayDepth = 0),
                    SourcePathType("state.items.id", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.items.creditId", SourcePathType.SCALAR, "string", arrayDepth = 1),
                ),
                governed = false,
            ),
            CREDIT_ID to wowState(
                "credit",
                listOf(
                    SourcePathType("state.batches", SourcePathType.ARRAY, arrayDepth = 0),
                    SourcePathType("state.batches.id", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.batches.lines", SourcePathType.ARRAY, arrayDepth = 1),
                    SourcePathType("state.batches.lines.id", SourcePathType.SCALAR, "string", arrayDepth = 2),
                    SourcePathType("state.batches.lines.amount", SourcePathType.SCALAR, "number", "decimal", 2),
                    SourcePathType("state.batches.lines.subItems", SourcePathType.ARRAY, arrayDepth = 2),
                    SourcePathType("state.batches.lines.subItems.code", SourcePathType.SCALAR, "string", arrayDepth = 3),
                ),
                governed = true,
            ),
        )
    }
}
