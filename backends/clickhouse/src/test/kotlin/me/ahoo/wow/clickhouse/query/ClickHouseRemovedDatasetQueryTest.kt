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
import com.clickhouse.client.api.ServerException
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
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.sink.CatalogFixtures
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkProvider
import me.ahoo.wow.clickhouse.sink.ClickHouseSinks
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.RebuildingAware
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.dataset.AggregateLogPresence
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkCheckpoints
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit coverage of [ClickHouseDatasetBindings] and [ClickHouseSinkTableGuard] refusal when Sink tables or backing
 * objects are removed or unreadable (#10433), including precedence over `#10344` cold-start rebuilding answers.
 */
class ClickHouseRemovedDatasetQueryTest {
    private val sources = ClickHouseDatasetSources(CatalogFixtures.MANIFEST, DATABASE)
    private val opts = ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ZERO)
    private val flatCols = listOf(
        ClickHouseColumn("aggregate_id", "String"),
        ClickHouseColumn("tenant_id", "String"),
        ClickHouseColumn("commit_time", "DateTime64(3, 'UTC')"),
        ClickHouseColumn("phone", "String"),
    )

    private fun responseOf(lines: List<String>): CompletableFuture<QueryResponse> {
        val body = lines.joinToString("\n")
        val response = mockk<QueryResponse>(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        }
        return CompletableFuture.completedFuture(response)
    }

    private fun fakeClient(
        tables: AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>,
        deniedExists: Set<String> = emptySet(),
        queryFailure: AtomicReference<Exception?> = AtomicReference(null),
        countResult: Long = 0L,
    ): Client = mockk(relaxed = true) {
        every { configuration } returns emptyMap()
        every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val params = secondArg<Map<String, Any>>()
            when {
                sql.startsWith("SELECT version()") -> responseOf(listOf("""{"version":"25.3.1.1"}"""))
                sql.startsWith("EXISTS TABLE ") -> {
                    val parts = sql.removePrefix("EXISTS TABLE ").split(".").map { it.trim('`') }
                    val (db, name) = parts[0] to parts[1]
                    if (name in deniedExists) {
                        CompletableFuture.failedFuture(
                            ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "Not enough privileges", 403, "q-1"),
                        )
                    } else {
                        val present = if ((db to name) in tables.get()) 1 else 0
                        responseOf(listOf("""{"result":$present}"""))
                    }
                }
                "FROM system.tables" in sql -> {
                    val key = params["database"].toString() to params["table"].toString()
                    responseOf(tables.get()[key]?.let { listOf("""{"engine":"${it.first}"}""") }.orEmpty())
                }
                "FROM system.columns" in sql -> {
                    val key = params["database"].toString() to params["table"].toString()
                    val cols = tables.get()[key]?.second.orEmpty()
                    responseOf(cols.map { """{"name":"${it.name}","type":"${it.type}"}""" })
                }
                sql.startsWith("SELECT count() AS total") -> {
                    queryFailure.get()?.let { return@answers CompletableFuture.failedFuture(it) }
                    responseOf(listOf("""{"total":$countResult}"""))
                }
                else -> {
                    queryFailure.get()?.let { return@answers CompletableFuture.failedFuture(it) }
                    responseOf(emptyList())
                }
            }
        }
    }

    private fun memberFlatDataset(
        table: String = "crm__member__state_flat",
        extra: QueryDatasetBuilder.() -> Unit = {},
    ): QueryDataset = QueryDataset.of(DatasetName.of("crm", "member_flat")) {
        tenant("tenant_id")
        identity("aggregate_id")
        storage(WowJson.mapper.createObjectNode().put("table", table))
        field("aggregate_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("commit_time") {
            types(QueryValueType.STRING)
            nullable(false)
            semantic(Temporal.Date)
        }
        field("phone") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        extra()
    }

    private fun compile(dataset: QueryDataset, bindings: ClickHouseDatasetBindings): QueryModelSchema = runBlocking {
        val datasets = QueryDatasets(listOf(dataset))
        QueryModelCompiler.of(datasets = datasets)
            .compile(QuerySchemaContext(QueryModelRef.Dataset(dataset.name)), bindings.binding(dataset)!!.storage)
            .schema()
    }

    private fun queryOnlyCheckpoints(history: Boolean?): SinkCheckpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false
        override fun processorOf(type: AggregateType, sinkType: String): String? = null
        override fun settingOf(type: AggregateType, sinkType: String, key: String): String? =
            if (sinkType == ClickHouseSinkProvider.TYPE && key == ClickHouseSinkProvider.HISTORY_ENABLED.key) {
                history?.toString()
            } else {
                null
            }
    }

    @Test
    fun `missing Sink table under an advanced checkpoint or on a node without the sink answers 409 (#10433)`() {
        val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
        val dataset = memberFlatDataset()

        val coldCheckpoints = object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false
            override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
        }
        val coldBindings = ClickHouseDatasetBindings(
            fakeClient(tables),
            opts,
            sources,
            sinkCheckpoints = coldCheckpoints
        )
        compile(dataset, coldBindings).provisional.assert().isTrue()

        val advancedCheckpoints = object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = true
            override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
        }
        val advancedBindings = ClickHouseDatasetBindings(
            fakeClient(tables),
            opts,
            sources,
            sinkCheckpoints = advancedCheckpoints
        )
        assertThrows<QueryDatasetUnavailableException> { compile(dataset, advancedBindings) }

        val noSinkBindings = ClickHouseDatasetBindings(
            fakeClient(tables),
            opts,
            sources,
            sinkCheckpoints = queryOnlyCheckpoints(null)
        )
        assertThrows<QueryDatasetUnavailableException> { compile(dataset, noSinkBindings) }
    }

    @Test
    fun `409 for removed or unreadable table runs before #10344 provisional rebuilding empty answer (#10433)`(): Unit =
        runBlocking {
            val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
            val logs = AggregateLogPresence { true }
            val advanced = AtomicBoolean(false)
            val checkpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
                override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
            }
            val dataset = memberFlatDataset()
            val bindings = ClickHouseDatasetBindings(fakeClient(tables), opts, sources, logs, checkpoints)

            // Cold start with commits in log and checkpoint == 0: provisional rebuilding 0 (#10344).
            val provisional = compile(dataset, bindings)
            provisional.provisional.assert().isTrue()
            provisional.rebuilding.assert().isTrue()

            // Once checkpoint advances past 0, a missing table answers 409 rather than rebuilding 0 —
            // on compile(), on a query using the earlier provisional schema, and on checkRebuilding().
            advanced.set(true)
            assertThrows<QueryDatasetUnavailableException> { compile(dataset, bindings) }
            val backend = bindings.binding(dataset)!!.backend
            assertThrows<QueryDatasetUnavailableException> {
                backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 10), provisional))
            }.message.assert().contains("were removed")
            assertThrows<QueryDatasetUnavailableException> {
                (backend as RebuildingAware).checkRebuilding()
            }

            // Missing grant (497 ACCESS_DENIED) with commits in log also answers 409 unreadable rather than rebuilding.
            advanced.set(false)
            val deniedBindings = ClickHouseDatasetBindings(
                fakeClient(tables, deniedExists = setOf("crm__member__state_flat")),
                opts,
                sources,
                logs,
                checkpoints,
            )
            assertThrows<QueryDatasetUnavailableException> { compile(dataset, deniedBindings) }
                .message.assert().contains("not readable")
        }

    @Test
    fun `missing backing object answers 409 while ACCESS_DENIED on backing objects counts as present (#10433)`() {
        val tables = AtomicReference(
            mapOf((DATABASE to "crm__member__state_flat") to ("View" to flatCols)),
        )
        val advancedCheckpoints = object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = true
            override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
        }
        val dataset = memberFlatDataset()

        val missingBacking = ClickHouseDatasetBindings(
            fakeClient(tables),
            opts,
            sources,
            sinkCheckpoints = advancedCheckpoints
        )
        assertThrows<QueryDatasetUnavailableException> { compile(dataset, missingBacking) }

        val restricted = ClickHouseDatasetBindings(
            fakeClient(
                tables,
                deniedExists = setOf("crm__member__state", "crm__member__state_events", "crm__member__state_mv"),
            ),
            opts,
            sources,
            sinkCheckpoints = advancedCheckpoints,
        )
        compile(dataset, restricted).provisional.assert().isFalse()
    }

    @Test
    fun `query-only node without history key serves valid history=false tables and refuses partial history or missing _state (#10433)`(): Unit =
        runBlocking {
            val tables = AtomicReference(
                mapOf(
                    (DATABASE to "crm__member__state_flat") to ("View" to flatCols),
                    (DATABASE to "crm__member__state") to ("ReplacingMergeTree" to flatCols),
                ),
            )
            val dataset = memberFlatDataset()
            val unsetBindings = ClickHouseDatasetBindings(
                fakeClient(tables, countResult = 3L),
                opts,
                sources,
                sinkCheckpoints = queryOnlyCheckpoints(null),
            )
            val schema = compile(dataset, unsetBindings)
            schema.provisional.assert().isFalse()
            unsetBindings.binding(dataset)!!.backend
                .countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 10), schema))
                .count.assert().isEqualTo(3L)

            val historyTrueBindings = ClickHouseDatasetBindings(
                fakeClient(tables),
                opts,
                sources,
                sinkCheckpoints = queryOnlyCheckpoints(true),
            )
            assertThrows<QueryDatasetUnavailableException> { compile(dataset, historyTrueBindings) }

            // Unset key on query-only node with only _state_mv missing -> 409.
            tables.set(
                mapOf(
                    (DATABASE to "crm__member__state_flat") to ("View" to flatCols),
                    (DATABASE to "crm__member__state") to ("ReplacingMergeTree" to flatCols),
                    (DATABASE to "crm__member__state_events") to ("ReplacingMergeTree" to flatCols),
                ),
            )
            assertThrows<QueryDatasetUnavailableException> { compile(dataset, unsetBindings) }
                .message.assert().contains("were removed")

            // Unset key on query-only node with only _state_events missing -> 409; explicit history=false -> 200.
            tables.set(
                mapOf(
                    (DATABASE to "crm__member__state_flat") to ("View" to flatCols),
                    (DATABASE to "crm__member__state") to ("ReplacingMergeTree" to flatCols),
                    (DATABASE to "crm__member__state_mv") to ("MaterializedView" to flatCols),
                ),
            )
            assertThrows<QueryDatasetUnavailableException> { compile(dataset, unsetBindings) }
                .message.assert().contains("were removed")
            val historyFalseBindings = ClickHouseDatasetBindings(
                fakeClient(tables, countResult = 3L),
                opts,
                sources,
                sinkCheckpoints = queryOnlyCheckpoints(false),
            )
            compile(dataset, historyFalseBindings).provisional.assert().isFalse()

            // Dropping _state itself still refuses with 409 even when history.enabled is unset on the query-only node.
            tables.set(mapOf((DATABASE to "crm__member__state_flat") to ("View" to flatCols)))
            assertThrows<QueryDatasetUnavailableException> { compile(dataset, unsetBindings) }
        }

    @Test
    fun `missing grant on dataset own table or access _state answers 409 unreadable rather than removed or empty (#10433)`(): Unit =
        runBlocking {
            val tables = AtomicReference<Map<Pair<String, String>, Pair<String, List<ClickHouseColumn>>>>(emptyMap())
            val coldSinkCheckpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false
                override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
            }
            val dataset = memberFlatDataset()

            val deniedOwn = ClickHouseDatasetBindings(
                fakeClient(tables, deniedExists = setOf("crm__member__state_flat")),
                opts,
                sources,
                sinkCheckpoints = coldSinkCheckpoints,
            )
            val ownError = assertThrows<QueryDatasetUnavailableException> { compile(dataset, deniedOwn) }
            ownError.message.assert().contains("not readable").doesNotContain("were removed")

            val boundDataset = memberFlatDataset(table = "custom_view") {
                access("crm.member", "aggregate_id")
            }
            tables.set(mapOf((DATABASE to "custom_view") to ("MergeTree" to flatCols)))

            val advancedCheckpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = true
                override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
            }
            val removedAccessBindings = ClickHouseDatasetBindings(
                fakeClient(tables),
                opts,
                sources,
                sinkCheckpoints = advancedCheckpoints,
            )
            assertThrows<QueryDatasetUnavailableException> {
                compile(boundDataset, removedAccessBindings)
            }.message.assert().contains("were removed")

            val deniedAccessBindings = ClickHouseDatasetBindings(
                fakeClient(tables, deniedExists = setOf("crm__member__state")),
                opts,
                sources,
                sinkCheckpoints = coldSinkCheckpoints,
            )
            assertThrows<QueryDatasetUnavailableException> {
                compile(boundDataset, deniedAccessBindings)
            }.message.assert().contains("not readable")
        }

    @Test
    fun `UNKNOWN_TABLE during cached query invalidates metadata without clearing current and answers 409 (#10433)`(): Unit =
        runBlocking {
            val tables = AtomicReference(
                mapOf(
                    (DATABASE to "crm__member__state_flat") to ("View" to flatCols),
                    (DATABASE to "crm__member__state") to ("ReplacingMergeTree" to flatCols),
                    (DATABASE to "crm__member__state_events") to ("ReplacingMergeTree" to flatCols),
                    (DATABASE to "crm__member__state_mv") to ("MaterializedView" to flatCols),
                ),
            )
            val queryFailure = AtomicReference<Exception?>(null)
            val advancedCheckpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = true
                override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
            }
            val dataset = memberFlatDataset()
            val bindings = ClickHouseDatasetBindings(
                fakeClient(tables, queryFailure = queryFailure),
                ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ofMinutes(5)),
                sources,
                sinkCheckpoints = advancedCheckpoints,
            )
            val schema = compile(dataset, bindings)
            val backend = bindings.binding(dataset)!!.backend

            tables.set(emptyMap())
            queryFailure.set(
                ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "Table does not exist", 404, "q-60")
            )

            assertThrows<QueryDatasetUnavailableException> {
                backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 10), schema))
            }.message.assert().contains("were removed")
            assertThrows<QueryDatasetUnavailableException> {
                backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).toList()
            }
            assertThrows<QueryDatasetUnavailableException> {
                backend.paged(QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter, total = TotalMode.NONE), schema))
            }
            assertThrows<QueryDatasetUnavailableException> {
                backend.aggregate(
                    QueryAdmission.Trusted.aggregate(
                        AggregationQuery(
                            groupBy = listOf(AggregationGroup.Terms(QueryField("tenant_id"), "tenant")),
                            metrics = listOf(AggregationMetric.Count("n")),
                        ),
                        schema,
                    ),
                ).toList()
            }
        }

    @Test
    fun `plain bound table whose access _state disappears after compile answers 409 when Sink advanced and unavailable when cold`(): Unit =
        runBlocking {
            val stateCols = flatCols + listOf(
                ClickHouseColumn("access", "String"),
                ClickHouseColumn("access_owner", "Nullable(String)"),
            )
            val boundDataset = memberFlatDataset(table = "custom_view") {
                access("crm.member", "aggregate_id")
            }
            val err60 = ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "Table does not exist", 404, "q-60")

            suspend fun runScenario(advanced: Boolean): Throwable {
                val tables = AtomicReference(
                    mapOf(
                        (DATABASE to "custom_view") to ("MergeTree" to flatCols),
                        (DATABASE to "crm__member__state") to ("ReplacingMergeTree" to stateCols),
                        (DATABASE to "crm__member__state_events") to ("ReplacingMergeTree" to stateCols),
                        (DATABASE to "crm__member__state_mv") to ("MaterializedView" to stateCols),
                    ),
                )
                val queryFailure = AtomicReference<Exception?>(null)
                val checkpoints = object : SinkCheckpoints {
                    override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced
                    override fun processorOf(type: AggregateType, sinkType: String): String =
                        ClickHouseSinks.processorOf(2)
                }
                val bindings = ClickHouseDatasetBindings(
                    fakeClient(tables, queryFailure = queryFailure),
                    ClickHouseDatasetOptions(database = DATABASE, metadataTtl = Duration.ofMinutes(5)),
                    sources,
                    sinkCheckpoints = checkpoints,
                )
                val schema = compile(boundDataset, bindings)
                val backend = bindings.binding(boundDataset)!!.backend

                // Drop _state after schema compilation while custom_view stays intact.
                tables.set(mapOf((DATABASE to "custom_view") to ("MergeTree" to flatCols)))
                queryFailure.set(err60)
                return assertThrows {
                    backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 10), schema))
                }
            }

            val removed = runScenario(advanced = true) as QueryDatasetUnavailableException
            removed.message.assert().contains("were removed")
            val cold = runScenario(advanced = false)
            cold.assert().isInstanceOf(QuerySchemaUnavailableException::class.java)
            cold.message.assert().contains("crm__member__state")
        }

    private companion object {
        const val DATABASE = "analytics"
    }
}
