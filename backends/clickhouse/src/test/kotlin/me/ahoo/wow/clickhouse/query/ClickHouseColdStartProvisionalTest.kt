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

package me.ahoo.wow.clickhouse.query

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.clickhouse.sink.CatalogFixtures
import me.ahoo.wow.clickhouse.sink.ClickHouseColumn
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.net.ConnectException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/**
 * Known ClickHouse Sink tables that have not been created yet on cold start yield provisional facts and empty query
 * answers until the Sink creates them; unknown tables and unreachable ClickHouse servers still fail as before.
 */
class ClickHouseColdStartProvisionalTest {
    private val sources = ClickHouseDatasetSources(CatalogFixtures.MANIFEST, DATABASE)

    private fun responseOf(lines: List<String>): CompletableFuture<QueryResponse> {
        val body = lines.joinToString("\n")
        val response = mockk<QueryResponse>(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        }
        return CompletableFuture.completedFuture(response)
    }

    private fun fakeClient(
        tables: AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>,
        failure: AtomicReference<Exception?> = AtomicReference(null),
    ): Client = mockk(relaxed = true) {
        every { configuration } returns emptyMap()
        every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val params = secondArg<Map<String, Any>>()
            failure.get()?.let { return@answers CompletableFuture.failedFuture(it) }
            when {
                sql.startsWith("SELECT version()") -> responseOf(listOf("""{"version":"25.3.1.1"}"""))
                "FROM system.tables" in sql -> {
                    val key = params["database"].toString() to params["table"].toString()
                    val entry = tables.get()[key]
                    responseOf(entry?.let { listOf("""{"engine":"${it.first}"}""") }.orEmpty())
                }
                "FROM system.columns" in sql -> {
                    val key = params["database"].toString() to params["table"].toString()
                    val cols = tables.get()[key]?.second.orEmpty()
                    responseOf(cols.map { """{"name":"${it.name}","type":"${it.type}"}""" })
                }
                else -> error("Unexpected SQL executed against missing table: $sql")
            }
        }
    }

    private fun memberFlatDataset(
        table: String = "crm__member__state_flat",
        deduplicate: String? = null,
        extra: QueryDatasetBuilder.() -> Unit = {},
    ): QueryDataset = QueryDataset.of(AggregateType("crm", "member_flat")) {
        tenant("tenant_id")
        identity("aggregate_id")
        eventTime("commit_time")
        storage(
            WowJson.mapper.createObjectNode().put("table", table).apply {
                deduplicate?.let { put("deduplicate", it) }
            },
        )
        listOf("aggregate_id", "tenant_id", "phone").forEach {
            field(it) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        field("commit_time") {
            types(QueryValueType.STRING)
            nullable(false)
            semantic(Temporal.Date)
        }
        extra()
    }

    private fun compile(dataset: QueryDataset, bindings: ClickHouseDatasetBindings): QueryModelSchema = runBlocking {
        val datasets = QueryDatasets(listOf(dataset))
        QueryModelCompiler.of(datasets = datasets)
            .compile(QuerySchemaContext(dataset.name, QueryModel.DATASET), bindings.binding(dataset)!!.storage)
            .schema()
    }

    @Test
    fun `known Sink table missing on cold start should be provisional and answer empty`(): Unit = runBlocking {
        val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
        val bindings = ClickHouseDatasetBindings(
            fakeClient(tables),
            ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
            sources,
        )
        val dataset = memberFlatDataset()
        val binding = checkNotNull(bindings.binding(dataset))
        val provisional = compile(dataset, bindings)
        provisional.provisional.assert().isTrue()
        checkNotNull(provisional.field(QueryField("phone"))).capabilities
            .assert().contains(QueryCapability.EXACT_MATCH, QueryCapability.LITERAL_MATCH, QueryCapability.CURSOR_SORT)
        checkNotNull(provisional.field(QueryField("commit_time"))).capabilities
            .assert().contains(QueryCapability.AGGREGATE_TEMPORAL)

        // Every query primitive returns empty/0 while the known Sink table does not exist yet.
        val backend = binding.backend
        backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), provisional)).toList().assert().isEmpty()
        backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), provisional))
            .assert().isEqualTo(CountResult(0, exact = true))
        backend.paged(QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter, total = TotalMode.EXACT), provisional))
            .let { page ->
                page.list.assert().isEmpty()
                page.total.assert().isEqualTo(0L)
            }
        backend.paged(QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter, total = TotalMode.NONE), provisional))
            .let { page ->
                page.list.assert().isEmpty()
                page.total.assert().isNull()
            }
        backend.cursor(QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, size = 2), provisional)).list
            .assert().isEmpty()
        backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("tenant_id"), "tenant")),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                provisional,
            ),
        ).toList().assert().isEmpty()
    }

    @Test
    fun `known Sink table should publish non-provisional once created and fail if later dropped`(): Unit = runBlocking {
        val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
        val bindings = ClickHouseDatasetBindings(
            fakeClient(tables),
            ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
            sources,
        )
        val dataset = memberFlatDataset()
        val binding = checkNotNull(bindings.binding(dataset))
        compile(dataset, bindings).provisional.assert().isTrue()

        tables.set(
            mapOf(
                (DATABASE to "crm__member__state_flat") to (
                    "View" to listOf(
                        ClickHouseColumn("aggregate_id", "String"),
                        ClickHouseColumn("tenant_id", "String"),
                        ClickHouseColumn("commit_time", "DateTime64(3, 'UTC')"),
                        ClickHouseColumn("phone", "String"),
                    )
                    ),
            ),
        )
        val established = compile(dataset, bindings)
        established.provisional.assert().isFalse()

        // A non-provisional query fails if the table later disappears rather than silently returning empty.
        tables.set(emptyMap())
        assertThrows<QuerySchemaUnavailableException> {
            binding.backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), established))
        }
    }

    @Test
    fun `known Sink table missing on cold start should still refuse declaration mismatches`() {
        val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
        val bindings = ClickHouseDatasetBindings(
            fakeClient(tables),
            ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
            sources,
        )
        val missingColumn = memberFlatDataset {
            field("nonexistent") { types(QueryValueType.STRING) }
        }
        assertThrows<QuerySchemaValidationException> { compile(missingColumn, bindings) }
            .message.assert().contains("nonexistent")

        val finalOnView = memberFlatDataset(deduplicate = "FINAL")
        assertThrows<QuerySchemaValidationException> { compile(finalOnView, bindings) }
            .message.assert().contains("FINAL")
    }

    @Test
    fun `unknown table, former table name, or table in another database should remain unavailable`() {
        val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
        val bindings = ClickHouseDatasetBindings(
            fakeClient(tables),
            ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
            sources,
        )
        listOf(
            "custom_absent",
            "crm_member_state_flat",
            "other_db.crm__member__state_flat",
        ).forEach { table ->
            val dataset = memberFlatDataset(table = table)
            assertThrows<QuerySchemaUnavailableException>(table) { compile(dataset, bindings) }
                .message.assert().contains("does not exist")
        }
    }

    @Test
    fun `unreachable ClickHouse should fail with storage unavailable even for a known Sink table`(): Unit =
        runBlocking {
            val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
            val client = fakeClient(tables, AtomicReference(ConnectException("refused")))
            val bindings = ClickHouseDatasetBindings(
                client,
                ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
                sources,
            )
            val dataset = memberFlatDataset()
            val datasets = QueryDatasets(listOf(dataset))
            val catalog = QuerySchemaCatalog(
                storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
                compiler = QueryModelCompiler.of(datasets = datasets),
                datasets = datasets,
            )
            assertThrows<QueryStorageUnavailableException> {
                catalog.schema(dataset.name, QueryModel.DATASET)
            }
        }

    @Test
    fun `all six current Sink table kinds should resolve provisionally on cold start`() {
        val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
        val bindings = ClickHouseDatasetBindings(
            fakeClient(tables),
            ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
            sources,
        )
        listOf(
            "crm__member__state_flat" to null,
            "crm__member__state" to "FINAL",
            "crm__member__state_events" to "FINAL",
            "crm__member__events" to "FINAL",
            "crm__member__state_mv" to null,
            "crm__member__events_mv" to null,
        ).forEach { (table, deduplicate) ->
            val dataset = QueryDataset.of(AggregateType("crm", table)) {
                tenant("tenant_id")
                identity("aggregate_id")
                storage(
                    WowJson.mapper.createObjectNode().put("table", table).apply {
                        deduplicate?.let { put("deduplicate", it) }
                    },
                )
                listOf("tenant_id", "aggregate_id").forEach {
                    field(it) {
                        types(QueryValueType.STRING)
                        nullable(false)
                    }
                }
            }
            compile(dataset, bindings).provisional.assert().describedAs(table).isTrue()
        }
    }

    private companion object {
        const val DATABASE = "crm_db"
    }
}
