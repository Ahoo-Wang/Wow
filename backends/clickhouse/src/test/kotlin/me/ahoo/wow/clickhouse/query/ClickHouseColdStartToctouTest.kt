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
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.ClickHouseSinks
import me.ahoo.wow.query.dataset.AggregateLogPresence
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkCheckpoints
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic gate-based regression tests for cold-start TOCTOU races between ClickHouse metadata probes, Sink
 * `prepare()` table/view creation, and Sink checkpoint advancement (#11125).
 */
class ClickHouseColdStartToctouTest {
    private val shopOrder = AggregateType("shop", "order")
    private val cols = listOf(
        ClickHouseColumn("tenant_id", "String"),
        ClickHouseColumn("aggregate_id", "String"),
        ClickHouseColumn("access", "String"),
        ClickHouseColumn("access_owner", "Nullable(String)"),
    )
    private val plainTable = ClickHouseTable("bi", "orders", "MergeTree", cols)
    private val viewTable = ClickHouseTable("bi", "shop__order__state_flat", "View", cols)
    private val stateTable = ClickHouseTable("bi", "shop__order__state", "ReplacingMergeTree", cols)
    private val lineage = ClickHouseDatasetSources.SinkTableLineage(
        type = shopOrder,
        alwaysBacking = listOf("shop__order__state"),
        historyBacking = listOf("shop__order__state_events", "shop__order__state_mv"),
    )

    private fun dataset(
        table: String,
        name: DatasetName = DatasetName.of("analytics", "orders"),
        bindAccess: Boolean = false,
    ): QueryDataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("aggregate_id")
        if (bindAccess) access("shop.order", "aggregate_id")
        storage(WowJson.mapper.createObjectNode().put("table", table))
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("aggregate_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
    }

    private fun gatedCheckpoints(
        gate: CompletableDeferred<Unit>,
        advanced: AtomicBoolean,
    ): SinkCheckpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean {
            gate.await()
            return advanced.get()
        }

        override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
    }

    private fun checkpoints(advanced: Boolean, checks: AtomicInteger = AtomicInteger(0)): SinkCheckpoints =
        object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean {
                checks.incrementAndGet()
                return advanced
            }

            override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
        }

    private fun responseOf(lines: List<String>): CompletableFuture<QueryResponse> =
        CompletableFuture.completedFuture(queryResponse(lines))

    private fun queryResponse(lines: List<String>): QueryResponse = mockk(relaxed = true) {
        every { inputStream } returns ByteArrayInputStream(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
    }

    private fun gatedExecutor(
        flatPresent: AtomicBoolean,
        flatSystemTablesQueries: AtomicInteger,
        flatExistsQueries: AtomicInteger,
        firstSystemTablesEmpty: CompletableDeferred<Unit>,
        sinkCreatedFlatView: CompletableFuture<Unit>,
    ): ClickHouseExecutor {
        val client = mockk<Client>(relaxed = true) {
            every { configuration } returns emptyMap()
            every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                val params = secondArg<Map<String, Any>>()
                when {
                    sql.startsWith("EXISTS TABLE ") && "shop__order__state_flat" in sql -> {
                        flatExistsQueries.incrementAndGet()
                        sinkCreatedFlatView.thenApply { queryResponse(listOf("""{"result":1}""")) }
                    }
                    sql.startsWith("EXISTS TABLE ") -> responseOf(listOf("""{"result":1}"""))
                    "FROM system.tables" in sql -> when (params["table"].toString()) {
                        "shop__order__state_flat" -> {
                            flatSystemTablesQueries.incrementAndGet()
                            if (flatPresent.get()) {
                                responseOf(listOf("""{"engine":"View","engine_full":"View"}"""))
                            } else {
                                firstSystemTablesEmpty.complete(Unit)
                                responseOf(emptyList())
                            }
                        }
                        "shop__order__state" -> responseOf(
                            listOf("""{"engine":"ReplacingMergeTree","engine_full":"ReplacingMergeTree"}"""),
                        )
                        else -> responseOf(emptyList())
                    }
                    "FROM system.columns" in sql -> responseOf(
                        cols.map { """{"name":"${it.name}","type":"${it.type}"}""" },
                    )
                    else -> responseOf(emptyList())
                }
            }
        }
        return ClickHouseExecutor(client)
    }

    @Test
    fun `checkRebuilding and readDatasetTable heal cold-start TOCTOU race across checkpoint advance while still refusing genuinely deleted table`() =
        runTest {
            val ds = dataset(table = "bi.shop__order__state_flat", name = DatasetName.of("eshop-ordering", "sales"))
            val storage = ClickHouseDatasetStorage.of(ds, "bi")
            val flatPresent = AtomicBoolean(false)
            val backingPresent = AtomicBoolean(false)
            val advanced = AtomicBoolean(false)
            val flatLookups = AtomicInteger(0)
            val firstLookupObservedAbsent = CompletableDeferred<Unit>()
            val sinkCommittedCheckpoint = CompletableDeferred<Unit>()

            val executor = mockk<ClickHouseExecutor>()
            coEvery { executor.lookupTable("bi", "shop__order__state_flat") } coAnswers {
                flatLookups.incrementAndGet()
                if (flatPresent.get()) {
                    ObjectLookup.Present(viewTable)
                } else {
                    firstLookupObservedAbsent.complete(Unit)
                    ObjectLookup.Absent
                }
            }
            coEvery { executor.lookupTable("bi", "shop__order__state") } answers {
                if (backingPresent.get()) ObjectLookup.Present(stateTable) else ObjectLookup.Absent
            }
            coEvery { executor.tableExists("bi", any()) } answers { backingPresent.get() }

            val coldStart = ColdStartStatus(viewTable, shopOrder, AggregateLogPresence { true })
            val guard = ClickHouseSinkTableGuard(executor, gatedCheckpoints(sinkCommittedCheckpoint, advanced))
            val reader = ClickHouseRelationReader(ds, storage, executor, guard, lineage = lineage)
            val relations = ClickHouseDatasetRelations(ds.datasetName, Duration.ZERO, load = reader::read)
            val backend = ClickHouseDatasetQueryBackend(ds, storage, executor, relations, coldStart = coldStart)

            val check = async { backend.checkRebuilding() }
            firstLookupObservedAbsent.await()
            backingPresent.set(true)
            flatPresent.set(true)
            advanced.set(true)
            sinkCommittedCheckpoint.complete(Unit)

            check.await().assert().isFalse()
            coldStart.rebuilding.assert().isFalse()
            flatLookups.get().assert().isEqualTo(2)

            flatPresent.set(false)
            val beforeControl = flatLookups.get()
            assertThrows<QueryDatasetUnavailableException> { backend.checkRebuilding() }
                .message.assert().contains("were removed")
            flatLookups.get().assert().isEqualTo(beforeControl + 2)

            val hiddenLookups = AtomicInteger(0)
            coEvery { executor.lookupTable("bi", "shop__order__state_flat") } answers {
                if (hiddenLookups.incrementAndGet() == 1) ObjectLookup.Absent else ObjectLookup.Hidden
            }
            assertThrows<QueryDatasetUnavailableException> { reader.read() }
                .message.assert().contains("not readable").doesNotContain("were removed")
        }

    @Test
    fun `readAccessState heals cold-start TOCTOU race across checkpoint advance while still refusing genuinely deleted _state`() =
        runTest {
            val ds = dataset(table = "bi.orders", bindAccess = true)
            val storage = ClickHouseDatasetStorage.of(ds, "bi")
            val statePresent = AtomicBoolean(false)
            val advanced = AtomicBoolean(false)
            val stateLookups = AtomicInteger(0)
            val firstLookupObservedAbsent = CompletableDeferred<Unit>()
            val sinkCommittedCheckpoint = CompletableDeferred<Unit>()

            val executor = mockk<ClickHouseExecutor>()
            coEvery { executor.lookupTable("bi", "orders") } returns ObjectLookup.Present(plainTable)
            coEvery { executor.lookupTable("bi", "shop__order__state") } coAnswers {
                stateLookups.incrementAndGet()
                if (statePresent.get()) {
                    ObjectLookup.Present(stateTable)
                } else {
                    firstLookupObservedAbsent.complete(Unit)
                    ObjectLookup.Absent
                }
            }
            coEvery { executor.tableExists("bi", any()) } answers { statePresent.get() }

            val guard = ClickHouseSinkTableGuard(executor, gatedCheckpoints(sinkCommittedCheckpoint, advanced))
            val reader = ClickHouseRelationReader(
                dataset = ds,
                storage = storage,
                executor = executor,
                guard = guard,
                access = ClickHouseDatasetAccess(ds, "bi", storage),
            )

            val read = async { reader.read() }
            firstLookupObservedAbsent.await()
            statePresent.set(true)
            advanced.set(true)
            sinkCommittedCheckpoint.complete(Unit)

            (read.await().access as StateRead.Readable).table.assert().isSameAs(stateTable)
            stateLookups.get().assert().isEqualTo(2)

            statePresent.set(false)
            assertThrows<QueryDatasetUnavailableException> { reader.read() }
                .message.assert().contains("were removed")

            val flatDs = dataset(table = "bi.shop__order__state_flat", bindAccess = true)
            val flatStorage = ClickHouseDatasetStorage.of(flatDs, "bi")
            val hiddenStateLookups = AtomicInteger(0)
            coEvery { executor.lookupTable("bi", "shop__order__state_flat") } returns ObjectLookup.Present(viewTable)
            coEvery { executor.lookupTable("bi", "shop__order__state") } answers {
                if (hiddenStateLookups.incrementAndGet() == 1) ObjectLookup.Absent else ObjectLookup.Hidden
            }
            val flatReader = ClickHouseRelationReader(
                dataset = flatDs,
                storage = flatStorage,
                executor = executor,
                guard = ClickHouseSinkTableGuard(executor, checkpoints(advanced = true)),
                access = ClickHouseDatasetAccess(flatDs, "bi", flatStorage),
            )
            flatReader.read().access.assert()
                .isEqualTo(StateRead.Hidden("bi", "shop__order__state", confirmedPresent = false))
        }

    @Test
    fun `checkBackingTables heals cold-start TOCTOU race across checkpoint advance while still refusing genuinely deleted backing tables`() =
        runTest {
            val datasetName = DatasetName.of("eshop-ordering", "sales")
            val mvPresent = AtomicBoolean(false)
            val advanced = AtomicBoolean(false)
            val mvProbes = AtomicInteger(0)
            val firstProbeObservedMissing = CompletableDeferred<Unit>()
            val sinkCommittedCheckpoint = CompletableDeferred<Unit>()

            val executor = mockk<ClickHouseExecutor>()
            coEvery { executor.tableExists("bi", "shop__order__state") } returns true
            coEvery { executor.tableExists("bi", "shop__order__state_events") } returns true
            coEvery { executor.tableExists("bi", "shop__order__state_mv") } coAnswers {
                mvProbes.incrementAndGet()
                if (mvPresent.get()) {
                    true
                } else {
                    firstProbeObservedMissing.complete(Unit)
                    false
                }
            }
            val guard = ClickHouseSinkTableGuard(executor, gatedCheckpoints(sinkCommittedCheckpoint, advanced))

            val check = async {
                guard.checkBackingTables(
                    dataset = datasetName,
                    database = "bi",
                    type = shopOrder,
                    always = lineage.alwaysBacking,
                    history = lineage.historyBacking,
                )
            }
            firstProbeObservedMissing.await()
            mvPresent.set(true)
            advanced.set(true)
            sinkCommittedCheckpoint.complete(Unit)

            check.await()
            mvProbes.get().assert().isEqualTo(2)

            mvPresent.set(false)
            val beforeControl = mvProbes.get()
            assertThrows<QueryDatasetUnavailableException> {
                guard.checkBackingTables(
                    dataset = datasetName,
                    database = "bi",
                    type = shopOrder,
                    always = lineage.alwaysBacking,
                    history = lineage.historyBacking,
                )
            }.message.assert().contains("were removed")
            mvProbes.get().assert().isEqualTo(beforeControl + 2)
        }

    @Test
    fun `checkRebuilding through real ClickHouseExecutor heals cold-start view creation between system tables empty and EXISTS TABLE 1`(): Unit =
        runBlocking {
            val ds = dataset(table = "bi.shop__order__state_flat", name = DatasetName.of("eshop-ordering", "sales"))
            val storage = ClickHouseDatasetStorage.of(ds, "bi")
            val flatPresent = AtomicBoolean(false)
            val flatSystemTablesQueries = AtomicInteger(0)
            val flatExistsQueries = AtomicInteger(0)
            val checkpointChecks = AtomicInteger(0)
            val firstSystemTablesEmpty = CompletableDeferred<Unit>()
            val sinkCreatedFlatView = CompletableFuture<Unit>()
            val executor = gatedExecutor(
                flatPresent = flatPresent,
                flatSystemTablesQueries = flatSystemTablesQueries,
                flatExistsQueries = flatExistsQueries,
                firstSystemTablesEmpty = firstSystemTablesEmpty,
                sinkCreatedFlatView = sinkCreatedFlatView,
            )
            val coldStart = ColdStartStatus(viewTable, shopOrder, AggregateLogPresence { true })
            val guard = ClickHouseSinkTableGuard(executor, checkpoints(advanced = false, checks = checkpointChecks))
            val reader = ClickHouseRelationReader(ds, storage, executor, guard, lineage = lineage)
            val relations = ClickHouseDatasetRelations(ds.datasetName, Duration.ZERO, load = reader::read)
            val backend = ClickHouseDatasetQueryBackend(ds, storage, executor, relations, coldStart = coldStart)

            val check = async { backend.checkRebuilding() }
            firstSystemTablesEmpty.await()
            flatPresent.set(true)
            sinkCreatedFlatView.complete(Unit)

            check.await().assert().isFalse()
            coldStart.rebuilding.assert().isFalse()
            flatSystemTablesQueries.get().assert().isEqualTo(2)
            flatExistsQueries.get().assert().isEqualTo(1)
            checkpointChecks.get().assert().isEqualTo(0)
        }
}
