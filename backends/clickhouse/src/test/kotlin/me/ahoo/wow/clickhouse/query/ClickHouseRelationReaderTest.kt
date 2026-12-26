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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.ClickHouseSinks
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.dataset.AggregateLogPresence
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkCheckpoints
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies [ClickHouseRelationReader] lookup-matrix rows (dataset table, bound access `_state`, unbound `_state_flat`
 * backing `_state`, `Distributed` `_state_local` absent vs hidden, consecutive-query 409 consistency, and cold-start
 * boundaries).
 */
class ClickHouseRelationReaderTest {
    private val cols = listOf(
        ClickHouseColumn("tenant_id", "String"),
        ClickHouseColumn("aggregate_id", "String"),
        ClickHouseColumn("access", "String"),
        ClickHouseColumn("access_owner", "Nullable(String)"),
    )
    private val plainTable = ClickHouseTable("bi", "orders", "MergeTree", cols)
    private val viewTable = ClickHouseTable("bi", "shop__order__state_flat", "View", cols)
    private val stateTable = ClickHouseTable("bi", "shop__order__state", "ReplacingMergeTree", cols)

    private fun dataset(
        table: String = "bi.orders",
        name: DatasetName = DatasetName.of("analytics", "orders"),
        bindAccess: Boolean = false,
        deduplicate: String? = null,
    ): QueryDataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("aggregate_id")
        if (bindAccess) access("shop.order", "aggregate_id")
        val storageNode = WowJson.mapper.createObjectNode().put("table", table)
        if (deduplicate != null) storageNode.put("deduplicate", deduplicate)
        storage(storageNode)
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("aggregate_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
    }

    private fun checkpoints(advanced: Boolean): SinkCheckpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced
        override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
    }

    private fun responseOf(lines: List<String>): CompletableFuture<QueryResponse> {
        val response = mockk<QueryResponse>(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
        }
        return CompletableFuture.completedFuture(response)
    }

    private fun fakeClient(
        tableRows: (table: String) -> List<String>,
        existsError: (sql: String) -> ServerException? = { null },
        countFailure: () -> ServerException? = { null },
        count: Long = 1L,
    ): ClickHouseExecutor {
        val client = mockk<Client>(relaxed = true) {
            every { configuration } returns emptyMap()
            every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                val params = secondArg<Map<String, Any>>()
                when {
                    sql.startsWith("EXISTS TABLE ") -> existsError(sql)?.let { CompletableFuture.failedFuture(it) }
                        ?: responseOf(listOf("""{"result":0}"""))
                    "FROM system.tables" in sql -> responseOf(tableRows(params["table"].toString()))
                    "FROM system.columns" in sql -> responseOf(
                        cols.map { """{"name":"${it.name}","type":"${it.type}"}""" },
                    )
                    sql.startsWith("SELECT count()") -> countFailure()?.let { CompletableFuture.failedFuture(it) }
                        ?: responseOf(listOf("""{"total":$count}"""))
                    else -> responseOf(emptyList())
                }
            }
        }
        return ClickHouseExecutor(client)
    }

    @Test
    fun `dataset table lookup enforces Present with 0 columns, Absent, and Hidden rows`(): Unit = runBlocking {
        val ds = dataset(table = "bi.custom_orders")
        val storage = ClickHouseDatasetStorage.of(ds, "bi")
        val executor = mockk<ClickHouseExecutor>()
        val reader = ClickHouseRelationReader(ds, storage, executor, ClickHouseSinkTableGuard(executor, null))

        coEvery { executor.lookupTable("bi", "custom_orders") } returns ObjectLookup.Present(
            ClickHouseTable("bi", "custom_orders", "MergeTree", emptyList()),
        )
        assertThrows<QueryDatasetUnavailableException> { reader.read() }
            .message.assert().contains("not readable").doesNotContain("custom_orders")

        coEvery { executor.lookupTable("bi", "custom_orders") } returns ObjectLookup.Hidden
        assertThrows<QueryDatasetUnavailableException> { reader.read() }
            .message.assert().contains("not readable").doesNotContain("custom_orders")

        coEvery { executor.lookupTable("bi", "custom_orders") } returns ObjectLookup.Absent
        val missing = assertThrows<ClickHouseTableMissingException> { reader.read() }
        missing.matches("bi", "custom_orders").assert().isTrue()
        missing.matches("bi", "other").assert().isFalse()
    }

    @Test
    fun `access _state with GRANT SHOW TABLES only validates FINAL, yields confirmed Hidden for inlined view, and 409 otherwise`(): Unit =
        runBlocking {
            val showTablesOnlyState = ClickHouseTable("bi", "shop__order__state", "ReplacingMergeTree", emptyList())
            val invalidShowTablesState = ClickHouseTable("bi", "shop__order__state", "MergeTree", emptyList())

            val flatDs = dataset(table = "bi.shop__order__state_flat", bindAccess = true)
            val flatStorage = ClickHouseDatasetStorage.of(flatDs, "bi")
            val executor = mockk<ClickHouseExecutor>()
            coEvery { executor.lookupTable("bi", "shop__order__state_flat") } returns ObjectLookup.Present(viewTable)
            coEvery { executor.lookupTable("bi", "shop__order__state") } returns ObjectLookup.Present(
                showTablesOnlyState,
            )
            val flatReader = ClickHouseRelationReader(
                dataset = flatDs,
                storage = flatStorage,
                executor = executor,
                guard = ClickHouseSinkTableGuard(executor, null),
                access = ClickHouseDatasetAccess(flatDs, "bi", flatStorage),
            )
            flatReader.read().access.assert()
                .isEqualTo(StateRead.Hidden("bi", "shop__order__state", confirmedPresent = true))

            coEvery { executor.lookupTable("bi", "shop__order__state") } returns ObjectLookup.Present(
                invalidShowTablesState,
            )
            assertThrows<QuerySchemaValidationException> { flatReader.read() }
                .message.assert().contains("shop__order__state", "MergeTree")

            val distHiddenLocal = ClickHouseTable(
                database = "bi",
                name = "shop__order__state",
                engine = "Distributed",
                columns = emptyList(),
                engineFull = "Distributed('c', 'bi', 'shop__order__state_local', sipHash64(tenant_id, aggregate_id))",
                localEngine = null,
                localSortingKey = null,
                absentLocalTarget = null,
            )
            coEvery { executor.lookupTable("bi", "shop__order__state") } returns ObjectLookup.Present(distHiddenLocal)
            assertThrows<QuerySchemaValidationException> { flatReader.read() }
                .message.assert().contains("local table cannot be inspected")

            val customDs = dataset(table = "bi.orders", bindAccess = true)
            val customStorage = ClickHouseDatasetStorage.of(customDs, "bi")
            coEvery { executor.lookupTable("bi", "orders") } returns ObjectLookup.Present(plainTable)
            coEvery { executor.lookupTable("bi", "shop__order__state") } returns ObjectLookup.Present(
                showTablesOnlyState,
            )
            val customReader = ClickHouseRelationReader(
                dataset = customDs,
                storage = customStorage,
                executor = executor,
                guard = ClickHouseSinkTableGuard(executor, null),
                access = ClickHouseDatasetAccess(customDs, "bi", customStorage),
            )
            assertThrows<QueryDatasetUnavailableException> { customReader.read() }
                .message.assert().contains("not readable")
        }

    @Test
    fun `missing access _state never triggers cold-start provisional empty answer`(): Unit = runBlocking {
        val ds = dataset(table = "bi.shop__order__state_flat", bindAccess = true)
        val storage = ClickHouseDatasetStorage.of(ds, "bi")
        val coldStart = ColdStartStatus(viewTable, AggregateType("shop", "order"), AggregateLogPresence.NONE)
        val executor = mockk<ClickHouseExecutor>()
        coEvery { executor.lookupTable("bi", "shop__order__state_flat") } returns ObjectLookup.Present(viewTable)
        coEvery { executor.lookupTable("bi", "shop__order__state") } returns ObjectLookup.Absent
        val reader = ClickHouseRelationReader(
            dataset = ds,
            storage = storage,
            executor = executor,
            guard = ClickHouseSinkTableGuard(executor, checkpoints(advanced = false)),
            access = ClickHouseDatasetAccess(ds, "bi", storage),
        )
        val relations = ClickHouseDatasetRelations(ds.datasetName, Duration.ZERO, load = reader::read)
        val adapter = ClickHouseQuerySchemaAdapter(ds, storage, relations, coldStart = coldStart)
        assertThrows<QuerySchemaUnavailableException> { ClickHouseQueryFixtures.schema(adapter, ds) }
            .message.assert().contains("bi.shop__order__state")

        val backend = ClickHouseDatasetQueryBackend(
            dataset = ds,
            storage = storage,
            executor = executor,
            relations = relations,
            access = ClickHouseDatasetAccess(ds, "bi", storage),
            coldStart = coldStart,
        )
        val provisionalSchema = ClickHouseQueryFixtures.schema(
            ClickHouseQuerySchemaAdapter(
                ds,
                storage,
                ClickHouseDatasetRelations(ds.datasetName, Duration.ZERO) {
                    throw ClickHouseTableMissingException("bi", "shop__order__state_flat")
                },
                coldStart = coldStart,
            ),
            ds,
        )
        provisionalSchema.provisional.assert().isTrue()
        assertThrows<QuerySchemaUnavailableException> {
            backend.count(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), provisionalSchema))
        }.message.assert().contains("bi.shop__order__state")
        assertThrows<QuerySchemaUnavailableException> { backend.checkRebuilding() }
            .message.assert().contains("bi.shop__order__state")
    }

    @Test
    fun `unbound view backing _state dropped answers 409 on both first and second consecutive queries and logs missing _state`(): Unit =
        runBlocking {
            val ds = dataset(
                table = "bi.shop__order__state_flat",
                name = DatasetName.of("analytics", "unbound_view_drop"),
                bindAccess = false,
            )
            val storage = ClickHouseDatasetStorage.of(ds, "bi")
            val dropped = AtomicBoolean(false)
            val err60 = ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "Table does not exist", 404, "q-60")
            val executor = fakeClient(
                tableRows = { table ->
                    when (table) {
                        "shop__order__state_flat" -> listOf("""{"engine":"View","engine_full":"View"}""")
                        "shop__order__state" -> if (dropped.get()) {
                            emptyList()
                        } else {
                            listOf("""{"engine":"ReplacingMergeTree","engine_full":"ReplacingMergeTree"}""")
                        }
                        else -> emptyList()
                    }
                },
                countFailure = { if (dropped.get()) err60 else null },
            )
            val reader = ClickHouseRelationReader(ds, storage, executor, ClickHouseSinkTableGuard(executor, null))
            val relations = ClickHouseDatasetRelations(ds.datasetName, Duration.ofMinutes(5), load = reader::read)
            val schema = ClickHouseQueryFixtures.schema(ClickHouseQuerySchemaAdapter(ds, storage, relations), ds)
            val backend = ClickHouseDatasetQueryBackend(ds, storage, executor, relations)
            val query = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema)
            backend.count(query).assert().isEqualTo(1L)

            dropped.set(true)
            val warnings = captureUnavailableWarnings {
                repeat(2) {
                    val failure = assertThrows<QueryDatasetUnavailableException> { backend.count(query) }
                    failure.message.assert()
                        .contains("source table or database")
                        .doesNotContain("bi", "shop__order__state", "shop__order__state_flat")
                }
            }
            warnings.any { "[bi.shop__order__state]" in it && "[bi.shop__order__state_flat]" in it }.assert().isTrue()

            val mockExec = mockk<ClickHouseExecutor>()
            coEvery { mockExec.lookupTable("bi", "shop__order__state_flat") } returns ObjectLookup.Present(viewTable)
            coEvery { mockExec.lookupTable("bi", "shop__order__state") } returns ObjectLookup.Hidden
            val hiddenRel = ClickHouseRelationReader(ds, storage, mockExec, ClickHouseSinkTableGuard(mockExec, null))
                .read()
            hiddenRel.backing.assert().isEqualTo(StateRead.Hidden("bi", "shop__order__state", confirmedPresent = false))
            hiddenRel.hidden.assert().isEqualTo(StateRead.Hidden("bi", "shop__order__state", confirmedPresent = false))
        }

    @Test
    fun `Distributed _state with dropped _state_local answers 409 across consecutive queries while hidden _state_local stays validation error`(): Unit =
        runBlocking {
            val localDropped = AtomicBoolean(false)
            val localHidden = AtomicBoolean(false)
            val err60 = ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "Table does not exist", 404, "q-60")
            val err497 = ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "denied", 403, "q-497")
            val distRow = """{"engine":"Distributed","engine_full":"Distributed('c', 'bi', 'shop__order__state_local', sipHash64(tenant_id, aggregate_id))"}"""
            val localRow = """{"engine":"ReplicatedReplacingMergeTree","sorting_key":"tenant_id, aggregate_id"}"""
            val executor = fakeClient(
                tableRows = { table ->
                    when (table) {
                        "orders" -> listOf("""{"engine":"MergeTree","engine_full":"MergeTree"}""")
                        "shop__order__state" -> listOf(distRow)
                        "shop__order__state_local" -> if (localDropped.get() || localHidden.get()) {
                            emptyList()
                        } else {
                            listOf(localRow)
                        }
                        else -> emptyList()
                    }
                },
                existsError = { sql -> if (localHidden.get() && "shop__order__state_local" in sql) err497 else null },
                countFailure = { if (localDropped.get()) err60 else null },
                count = 2L,
            )
            val ds = dataset(table = "bi.orders", name = DatasetName.of("analytics", "dist_drop"), bindAccess = true)
            val storage = ClickHouseDatasetStorage.of(ds, "bi")
            val access = ClickHouseDatasetAccess(ds, "bi", storage)
            val guard = ClickHouseSinkTableGuard(executor, null)
            val reader = ClickHouseRelationReader(ds, storage, executor, guard, access = access)
            val relations = ClickHouseDatasetRelations(ds.datasetName, Duration.ofMinutes(5), load = reader::read)
            val schema = ClickHouseQueryFixtures.schema(ClickHouseQuerySchemaAdapter(ds, storage, relations), ds)
            val coldStart = ColdStartStatus(plainTable, AggregateType("shop", "order"), AggregateLogPresence.NONE)
            val backend = ClickHouseDatasetQueryBackend(ds, storage, executor, relations, access, coldStart = coldStart)
            val query = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema)
            backend.count(query).assert().isEqualTo(2L)

            localDropped.set(true)
            (executor.lookupTable("bi", "shop__order__state") as ObjectLookup.Present).value
                .absentLocalTarget.assert().isEqualTo("bi" to "shop__order__state_local")
            val warnings = captureUnavailableWarnings {
                repeat(2) {
                    assertThrows<QueryDatasetUnavailableException> { backend.count(query) }.message.assert()
                        .contains("source table or database")
                        .doesNotContain("bi", "shop__order__state", "shop__order__state_local")
                }
                assertThrows<QueryDatasetUnavailableException> { backend.checkRebuilding() }
                    .message.assert().contains("source table or database")
                assertThrows<QueryDatasetUnavailableException> {
                    ClickHouseQueryFixtures.schema(ClickHouseQuerySchemaAdapter(ds, storage, relations), ds)
                }.message.assert().contains("source table or database")
            }
            warnings.any { "[bi.shop__order__state_local]" in it && "[bi.shop__order__state]" in it }.assert().isTrue()

            localDropped.set(false)
            localHidden.set(true)
            (executor.lookupTable("bi", "shop__order__state") as ObjectLookup.Present).value
                .absentLocalTarget.assert().isNull()
            assertThrows<QuerySchemaValidationException> { reader.read() }
                .message.assert().contains("local table cannot be inspected")
        }

    @Test
    fun `dataset own Distributed table with FINAL and absent local target answers 409 during schema compilation`(): Unit =
        runBlocking {
            val ownDistDs = dataset(
                table = "bi.shop__order__state",
                name = DatasetName.of("analytics", "own_dist_final"),
                deduplicate = "FINAL",
            )
            val ownDistStorage = ClickHouseDatasetStorage.of(ownDistDs, "bi")
            val absentDist = ClickHouseTable(
                database = "bi",
                name = "shop__order__state",
                engine = "Distributed",
                columns = cols,
                engineFull = "Distributed('c', 'bi', 'shop__order__state_local', sipHash64(tenant_id, aggregate_id))",
                absentLocalTarget = "bi" to "shop__order__state_local",
            )
            val ownDistRelations = ClickHouseDatasetRelations(ownDistDs.datasetName, Duration.ZERO) {
                ClickHouseDatasetRelation(absentDist)
            }
            val warnings = captureUnavailableWarnings {
                assertThrows<QueryDatasetUnavailableException> {
                    ClickHouseQueryFixtures.schema(
                        ClickHouseQuerySchemaAdapter(ownDistDs, ownDistStorage, ownDistRelations),
                        ownDistDs,
                    )
                }.message.assert()
                    .contains("source table or database")
                    .doesNotContain("bi", "shop__order__state", "shop__order__state_local")
            }
            warnings.any { "[bi.shop__order__state_local]" in it && "[bi.shop__order__state]" in it }.assert().isTrue()
        }

    @Test
    fun `bound dataset reading _state directly reuses the dataset table and checks history backing once`(): Unit =
        runBlocking {
            val stateDs = dataset(table = "bi.shop__order__state", bindAccess = true)
            val storage = ClickHouseDatasetStorage(
                "bi",
                "shop__order__state",
                ClickHouseDatasetStorage.Deduplicate.FINAL,
            )
            val lookups = AtomicInteger(0)
            val executor = mockk<ClickHouseExecutor>()
            coEvery { executor.lookupTable("bi", "shop__order__state") } answers {
                lookups.incrementAndGet()
                ObjectLookup.Present(stateTable)
            }
            coEvery { executor.tableExists("bi", any()) } returns true
            val lineage = ClickHouseDatasetSources.SinkTableLineage(
                type = AggregateType("shop", "order"),
                alwaysBacking = emptyList(),
                historyBacking = listOf("shop__order__state_events", "shop__order__state_mv"),
            )
            val reader = ClickHouseRelationReader(
                dataset = stateDs,
                storage = storage,
                executor = executor,
                guard = ClickHouseSinkTableGuard(executor, checkpoints(advanced = true)),
                lineage = lineage,
                access = ClickHouseDatasetAccess(stateDs, "bi", storage),
            )
            val rel = reader.read()
            (rel.access as StateRead.Readable).table.assert().isSameAs(stateTable)
            lookups.get().assert().isEqualTo(1)

            val noLineageReader = ClickHouseRelationReader(
                dataset = stateDs,
                storage = storage,
                executor = executor,
                guard = ClickHouseSinkTableGuard(executor, checkpoints(advanced = true)),
                lineage = null,
                access = ClickHouseDatasetAccess(stateDs, "bi", storage),
            )
            (noLineageReader.read().access as StateRead.Readable).table.assert().isSameAs(stateTable)
        }

    private suspend fun captureUnavailableWarnings(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(QueryDatasetUnavailableException::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }
}
