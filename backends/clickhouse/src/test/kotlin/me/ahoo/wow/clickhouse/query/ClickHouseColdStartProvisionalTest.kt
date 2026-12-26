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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.sink.CatalogFixtures
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.RebuildingAware
import me.ahoo.wow.query.backend.RebuildingTracker
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.dataset.AggregateLogPresence
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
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
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayInputStream
import java.net.ConnectException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
        rows: AtomicReference<List<String>> = AtomicReference(emptyList()),
    ): Client = mockk(relaxed = true) {
        every { configuration } returns emptyMap()
        every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val params = secondArg<Map<String, Any>>()
            failure.get()?.let { return@answers CompletableFuture.failedFuture(it) }
            when {
                sql.startsWith("SELECT version()") -> responseOf(listOf("""{"version":"25.3.1.1"}"""))
                sql.startsWith("EXISTS TABLE ") -> {
                    val parts = sql.removePrefix("EXISTS TABLE ").split(".").map { it.trim('`') }
                    val present = if ((parts[0] to parts[1]) in tables.get()) 1 else 0
                    responseOf(listOf("""{"result":$present}"""))
                }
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
                sql.startsWith("SELECT count() AS total FROM") -> responseOf(listOf("""{"total":${rows.get().size}}"""))
                sql.startsWith("SELECT ") && tables.get().isNotEmpty() -> responseOf(rows.get())
                else -> error("Unexpected SQL executed against missing table: $sql")
            }
        }
    }

    private fun memberFlatDataset(
        table: String = "crm__member__state_flat",
        deduplicate: String? = null,
        extra: QueryDatasetBuilder.() -> Unit = {},
    ): QueryDataset = QueryDataset.of(DatasetName.of("crm", "member_flat")) {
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
            .compile(QuerySchemaContext(QueryModelRef.Dataset(dataset.name)), bindings.binding(dataset)!!.storage)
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

        val flatCols = listOf(
            ClickHouseColumn("aggregate_id", "String"),
            ClickHouseColumn("tenant_id", "String"),
            ClickHouseColumn("commit_time", "DateTime64(3, 'UTC')"),
            ClickHouseColumn("phone", "String"),
        )
        tables.set(
            mapOf(
                (DATABASE to "crm__member__state_flat") to ("View" to flatCols),
                (DATABASE to "crm__member__state") to ("ReplacingMergeTree" to flatCols),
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
    fun `bindings wire backing _state FINAL validation for unbound, cross-DB, and drifted _state_flat views`(): Unit =
        runBlocking {
            val flatCols = listOf(
                ClickHouseColumn("aggregate_id", "String"),
                ClickHouseColumn("tenant_id", "String"),
                ClickHouseColumn("commit_time", "DateTime64(3, 'UTC')"),
                ClickHouseColumn("phone", "String"),
            )
            val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
            val bindings = ClickHouseDatasetBindings(
                fakeClient(tables),
                ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
                sources,
            )

            // 1. Unbound view in default DB whose backing _state is non-merging MergeTree -> compile refused.
            tables.set(
                mapOf(
                    (DATABASE to "crm__member__state_flat") to ("View" to flatCols),
                    (DATABASE to "crm__member__state") to ("MergeTree" to flatCols),
                ),
            )
            assertThrows<QuerySchemaValidationException> { compile(memberFlatDataset(), bindings) }
                .message.assert().contains("crm__member__state", "MergeTree")

            // 2. Cross-DB view whose backing _state in other_db is MergeTree (even when default DB _state is valid) -> refused.
            tables.set(
                mapOf(
                    (DATABASE to "crm__member__state") to ("ReplacingMergeTree" to flatCols),
                    ("other_db" to "crm__member__state_flat") to ("View" to flatCols),
                    ("other_db" to "crm__member__state") to ("MergeTree" to flatCols),
                ),
            )
            val crossDb = memberFlatDataset(table = "other_db.crm__member__state_flat")
            assertThrows<QuerySchemaValidationException> { compile(crossDb, bindings) }
                .message.assert().contains("crm__member__state", "MergeTree")

            // 3. Compiled against valid _state, then _state changes to MergeTree -> runtime countBounded is refused.
            val dataset = memberFlatDataset()
            val binding = checkNotNull(bindings.binding(dataset))
            tables.set(
                mapOf(
                    (DATABASE to "crm__member__state_flat") to ("View" to flatCols),
                    (DATABASE to "crm__member__state") to ("ReplacingMergeTree" to flatCols),
                ),
            )
            val compiled = compile(dataset, bindings)
            tables.set(
                mapOf(
                    (DATABASE to "crm__member__state_flat") to ("View" to flatCols),
                    (DATABASE to "crm__member__state") to ("MergeTree" to flatCols),
                ),
            )
            assertThrows<QuerySchemaValidationException> {
                binding.backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), compiled))
            }.message.assert().contains("crm__member__state", "MergeTree")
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
                catalog.schema(QueryModelRef.Dataset(dataset.name))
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
            val dataset = QueryDataset.of(DatasetName.of("crm", table)) {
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

    private fun memberFlatTable(): Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>> {
        val cols = listOf(
            ClickHouseColumn("aggregate_id", "String"),
            ClickHouseColumn("tenant_id", "String"),
            ClickHouseColumn("commit_time", "DateTime64(3, 'UTC')"),
            ClickHouseColumn("phone", "String"),
        )
        return mapOf(
            (DATABASE to "crm__member__state_flat") to ("View" to cols),
            (DATABASE to "crm__member__state") to ("ReplacingMergeTree" to cols),
        )
    }

    @Test
    fun `known Sink table missing while the log holds commits should mark rebuilding and answer inexact 0 until created`(): Unit =
        runBlocking {
            val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
            val rows = AtomicReference<List<String>>(emptyList())
            val checks = AtomicInteger(0)
            val logs = AggregateLogPresence { type ->
                type.assert().isEqualTo(AggregateType("crm", "member"))
                checks.incrementAndGet()
                true
            }
            val bindings = ClickHouseDatasetBindings(
                fakeClient(tables, rows = rows),
                ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
                sources,
                logs,
            )
            val dataset = memberFlatDataset()
            val binding = checkNotNull(bindings.binding(dataset))
            val provisional = compile(dataset, bindings)
            provisional.provisional.assert().isTrue()
            provisional.rebuilding.assert().isTrue()

            val backend = binding.backend
            val aware = backend as RebuildingAware
            aware.isRebuilding().assert().isTrue()
            backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), provisional))
                .assert().isEqualTo(CountResult(0, exact = false))
            val exactPage = QueryAdmission.Trusted.paged(
                PagedQuery(MatchAllFilter, total = TotalMode.EXACT),
                provisional,
            )
            backend.paged(exactPage).let { page ->
                page.list.assert().isEmpty()
                page.total.assert().isEqualTo(0L)
                page.exact.assert().isFalse()
            }
            val uncountedPage = QueryAdmission.Trusted.paged(
                PagedQuery(MatchAllFilter, total = TotalMode.NONE),
                provisional,
            )
            backend.paged(uncountedPage).let { page ->
                page.list.assert().isEmpty()
                page.total.assert().isNull()
                page.exact.assert().isFalse()
            }
            // Once the log reports a commit, it is not polled again while the table remains missing.
            checks.get().assert().isEqualTo(1)

            // Once the Sink creates the table and writes a row, rebuilding clears and counts are exact again.
            tables.set(memberFlatTable())
            rows.set(
                listOf(
                    """{"aggregate_id":"m-1","tenant_id":"t-1","commit_time":"2026-01-01T00:00:00Z","phone":"100","__total":1}""",
                ),
            )
            backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), provisional))
                .assert().isEqualTo(CountResult(1, exact = true))
            aware.isRebuilding().assert().isFalse()
            aware.checkRebuilding().assert().isFalse()
            val established = compile(dataset, bindings)
            established.provisional.assert().isFalse()
            established.rebuilding.assert().isFalse()
        }

    @Test
    fun `in-process dataset queries should answer exact 0 on empty log and inexact 0 once a commit exists until created`(): Unit =
        runBlocking {
            val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
            val rows = AtomicReference<List<String>>(emptyList())
            val hasCommit = AtomicBoolean(false)
            val bindings = ClickHouseDatasetBindings(
                fakeClient(tables, rows = rows),
                ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
                sources,
                AggregateLogPresence { hasCommit.get() },
            )
            val dataset = memberFlatDataset()
            val datasets = QueryDatasets(listOf(dataset))
            val engine = QueryEngine.Builder(CatalogFixtures.MANIFEST).datasets(datasets, bindings).build()
            val api = InProcessQueryApi(engine, ReadModels(emptyList()))
            val queries = api.trusted().datasets(DatasetName.of("crm", "member_flat"), ObjectNode::class.java)

            // Case 1: empty log -> exact 0.
            queries.count(CountQuery(MatchAllFilter, 5)).assert().isEqualTo(CountResult(0, exact = true))
            queries.paged(PagedQuery(MatchAllFilter, total = TotalMode.EXACT)).let { page ->
                page.list.assert().isEmpty()
                page.total.assert().isEqualTo(0L)
                page.exact.assert().isTrue()
            }

            // Case 2: a commit lands in the log while the ClickHouse table is still missing -> inexact 0 immediately.
            hasCommit.set(true)
            queries.count(CountQuery(MatchAllFilter, 5)).assert().isEqualTo(CountResult(0, exact = false))
            queries.paged(PagedQuery(MatchAllFilter, total = TotalMode.EXACT)).let { page ->
                page.list.assert().isEmpty()
                page.total.assert().isEqualTo(0L)
                page.exact.assert().isFalse()
            }

            // Case 3: once the Sink creates the table and writes its row -> exact 1.
            tables.set(memberFlatTable())
            rows.set(
                listOf(
                    """{"aggregate_id":"m-1","tenant_id":"t-1","commit_time":"2026-01-01T00:00:00Z","phone":"100","__total":1}""",
                ),
            )
            queries.count(CountQuery(MatchAllFilter, 5)).assert().isEqualTo(CountResult(1, exact = true))
            queries.paged(PagedQuery(MatchAllFilter, total = TotalMode.EXACT)).let { page ->
                page.list.size.assert().isEqualTo(1)
                page.total.assert().isEqualTo(1L)
                page.exact.assert().isTrue()
            }
        }

    @Test
    fun `interleaved query seeing table creation must not turn an earlier missing-table query into exact 0 (#10344)`(): Unit =
        runBlocking {
            val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
            val rows = AtomicReference<List<String>>(emptyList())
            val bindings = ClickHouseDatasetBindings(
                fakeClient(tables, rows = rows),
                ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
                sources,
                AggregateLogPresence { true },
            )
            val dataset = memberFlatDataset()
            val binding = checkNotNull(bindings.binding(dataset))
            val aware = binding.backend as RebuildingAware
            // Compile provisional schema with rebuilding=false so Query A relies solely on its per-query flag.
            val emptyBindings = ClickHouseDatasetBindings(
                fakeClient(tables, rows = rows),
                ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
                sources,
                AggregateLogPresence.NONE,
            )
            val provisional = compile(dataset, emptyBindings)
            provisional.rebuilding.assert().isFalse()

            val afterQueryAMarked = CompletableDeferred<Unit>()
            val releaseQueryA = CompletableDeferred<Unit>()
            val pausedBackend = object : QueryBackend by binding.backend, RebuildingAware by aware {
                override suspend fun count(query: AdmittedQuery<CountQuery>): Long {
                    val total = binding.backend.count(query)
                    if (total == 0L) {
                        // Pause AFTER Query A has marked rebuilding=true and returned 0 from backend.count.
                        afterQueryAMarked.complete(Unit)
                        releaseQueryA.await()
                    }
                    return total
                }
            }

            val queryA = async {
                pausedBackend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), provisional))
            }
            afterQueryAMarked.await()
            aware.isRebuilding().assert().isTrue()

            // Meanwhile the table appears and Query B runs to completion, clearing the shared rebuilding flag.
            tables.set(memberFlatTable())
            rows.set(
                listOf(
                    """{"aggregate_id":"m-1","tenant_id":"t-1","commit_time":"2026-01-01T00:00:00Z","phone":"100","__total":1}""",
                ),
            )
            val resultB = pausedBackend.countBounded(
                QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), provisional),
            )
            resultB.assert().isEqualTo(CountResult(1, exact = true))
            aware.isRebuilding().assert().isFalse()

            // Query A resumes into countBounded after shared isRebuilding() is already false: must stay exact=false.
            releaseQueryA.complete(Unit)
            queryA.await().assert().isEqualTo(CountResult(0, exact = false))
        }

    @Test
    fun `missing Sink table with committed log marks the active RebuildingTracker and stops once created (#10344)`(): Unit =
        runBlocking {
            val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
            val rows = AtomicReference<List<String>>(emptyList())
            val bindings = ClickHouseDatasetBindings(
                fakeClient(tables, rows = rows),
                ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
                sources,
                AggregateLogPresence { true },
            )
            val dataset = memberFlatDataset()
            val binding = checkNotNull(bindings.binding(dataset))
            val provisional = compile(dataset, bindings)

            val missingCountTracker = RebuildingTracker()
            withContext(missingCountTracker) {
                binding.backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), provisional))
            }.assert().isEqualTo(CountResult(0, exact = false))
            missingCountTracker.rebuilding.assert().isTrue()

            val missingListTracker = RebuildingTracker()
            withContext(missingListTracker) {
                binding.backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), provisional)).toList()
            }.assert().isEmpty()
            missingListTracker.rebuilding.assert().isTrue()

            tables.set(memberFlatTable())
            rows.set(
                listOf(
                    """{"aggregate_id":"m-1","tenant_id":"t-1","commit_time":"2026-01-01T00:00:00Z","phone":"100","__total":1}""",
                ),
            )
            val presentTracker = RebuildingTracker()
            withContext(presentTracker) {
                binding.backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), provisional))
            }.assert().isEqualTo(CountResult(1, exact = true))
            presentTracker.rebuilding.assert().isFalse()
        }

    @Test
    fun `checkRebuilding and isRebuilding reflect cold-start missing table, present table, and non-Sink datasets (#10344)`(): Unit =
        runBlocking {
            val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
            val hasCommits = AtomicBoolean(false)
            val sinkBindings = ClickHouseDatasetBindings(
                fakeClient(tables),
                ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
                sources,
                AggregateLogPresence { hasCommits.get() },
            )
            val sinkBackend = checkNotNull(sinkBindings.binding(memberFlatDataset())).backend as RebuildingAware
            sinkBackend.isRebuilding().assert().isFalse()
            sinkBackend.checkRebuilding().assert().isFalse()

            hasCommits.set(true)
            sinkBackend.checkRebuilding().assert().isTrue()
            sinkBackend.isRebuilding().assert().isTrue()

            tables.set(memberFlatTable())
            sinkBackend.checkRebuilding().assert().isFalse()
            sinkBackend.isRebuilding().assert().isFalse()

            // Non-Sink dataset has no cold-start status: always false.
            val nonSinkBindings = ClickHouseDatasetBindings(
                fakeClient(tables),
                ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
                sources,
                AggregateLogPresence { true },
            )
            val nonSinkDataset = memberFlatDataset(table = "manual_analytics_view")
            val nonSinkBackend = checkNotNull(nonSinkBindings.binding(nonSinkDataset)).backend as RebuildingAware
            nonSinkBackend.isRebuilding().assert().isFalse()
            nonSinkBackend.checkRebuilding().assert().isFalse()
        }

    @Test
    fun `non-provisional query on a missing Sink table throws QuerySchemaUnavailableException (#10344)`(): Unit =
        runBlocking {
            val tables = AtomicReference(memberFlatTable())
            val bindings = ClickHouseDatasetBindings(
                fakeClient(tables),
                ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO),
                sources,
                AggregateLogPresence { true },
            )
            val dataset = memberFlatDataset()
            val binding = checkNotNull(bindings.binding(dataset))
            val established = compile(dataset, bindings)
            established.provisional.assert().isFalse()

            tables.set(emptyMap())
            assertThrows<QuerySchemaUnavailableException> {
                binding.backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), established))
            }
        }

    private companion object {
        const val DATABASE = "crm_db"
    }
}
