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

@file:OptIn(WowSpi::class, InternalWowApi::class)

package me.ahoo.wow.analytics.catalog.server

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetModel
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.testing.MemoryDatasetWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouseConfiguration
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.query.dsl.singleQuery
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.store.StoreTypes
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.store.HostBackends
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Memory backends whose `Dataset` snapshot writes can be held back on a gate while `Source` snapshot writes go
 * straight through, reproducing the publish-vs-source-change race (#10388) deterministically.
 */
@Configuration(proxyBeanMethods = false)
private class HeldDatasetSnapshotBackends {
    @Bean
    fun memoryQueryStorage(): InMemoryQueryStorage = InMemoryQueryStorage()

    @Bean
    fun heldDatasetSnapshots(): HeldDatasetSnapshots = HeldDatasetSnapshots()

    @Bean
    fun heldBackends(
        properties: WowProperties,
        queries: InMemoryQueryStorage,
        held: HeldDatasetSnapshots,
    ): HostBackends {
        val checkpoints = InMemoryCheckpointStore()
        val leases = InMemoryLeaseStore()
        val ledger = InMemoryFailureLedger()
        val reservations = InMemoryReservationStore()
        return HostBackends(StoreTypes.MEMORY) { context, _ ->
            ContextBackends.of(
                InMemoryEventLog(properties.log.partitions ?: WowProperties.DEFAULT_PARTITIONS, context),
                checkpoints,
                leases,
                ledger,
                held.wrap(InMemorySnapshotStore(), queries),
                reservations,
                InMemoryTimerStore(),
            )
        }
    }
}

private class HeldDatasetSnapshots {
    @Volatile
    private var gate: CompletableDeferred<Unit>? = null

    @Volatile
    private var blocked: CompletableDeferred<Unit> = CompletableDeferred()

    fun hold() {
        blocked = CompletableDeferred()
        gate = CompletableDeferred()
    }

    suspend fun awaitBlocked() {
        withTimeout(WAIT_TIMEOUT_MS) { blocked.await() }
    }

    fun release() {
        gate?.complete(Unit)
        gate = null
    }

    fun wrap(store: SnapshotStore, queries: InMemoryQueryStorage): SnapshotStore = object : SnapshotStore by store {
        private suspend fun saveOne(snapshot: SnapshotRecord): SnapshotSaveOutcome {
            if (snapshot.ref.type == DatasetModel.TYPE) {
                gate?.let { active ->
                    blocked.complete(Unit)
                    active.await()
                }
            }
            return store.save(snapshot).also { outcome -> if (outcome.written) queries.save(snapshot) }
        }

        override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome = saveOne(snapshot)

        override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
            val outcomes = arrayOfNulls<SnapshotSaveOutcome>(snapshots.size)
            val deferred = ArrayList<Pair<Int, SnapshotRecord>>()
            snapshots.forEachIndexed { index, snapshot ->
                if (snapshot.ref.type == DatasetModel.TYPE && gate != null) {
                    deferred += index to snapshot
                } else {
                    outcomes[index] = saveOne(snapshot)
                }
            }
            if (deferred.isNotEmpty()) {
                val active = gate
                if (active != null) {
                    blocked.complete(Unit)
                    active.await()
                }
                deferred.forEach { (index, snapshot) ->
                    outcomes[index] = store.save(snapshot).also { outcome ->
                        if (outcome.written) queries.save(snapshot)
                    }
                }
            }
            return outcomes.map { checkNotNull(it) }
        }

        override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by store.rebuilds {
            override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean =
                store.rebuilds.rewrite(snapshot, before).also { written -> if (written) queries.rewrite(snapshot) }
        }
    }

    companion object {
        private const val WAIT_TIMEOUT_MS = 10_000L
    }
}

/**
 * Reproduces the race between dataset publication and source schema drift (#10388): if a source changes and
 * `DatasetRecompilation.onSourceChanged` runs before the newly published dataset reaches the datasets' snapshot store,
 * the dataset must still be recompiled once its snapshot catches up instead of remaining `PUBLISHED` over a dropped
 * column.
 */
class DatasetRecompilationRaceTest {
    @Test
    fun `a dataset published while its snapshot lags behind a concurrent source change should still be recompiled`() {
        startRaceNode().use { node ->
            val table = table("invoices", "tenant" to "String", "id" to "String", "note" to "Nullable(String)")
            val sourceId = node.registerSource(table)
            val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "invoices")
            val datasetRef = DatasetModel.TYPE.ref(AnalyticsCatalogContext.TENANT_ID, datasetId)
            val definition = DatasetDefinition(
                sources = listOf(DatasetSource("i", sourceId)),
                subject = "i",
                columns = listOf(DatasetColumn("id", "i.id"), DatasetColumn("note", "i.note")),
            )

            node.withHeldDatasetSnapshots {
                val commands = node.context.getBean(CommandClient::class.java)
                runBlocking {
                    commands.of(EDITOR).wait(
                        DraftDataset("shop", "invoices", definition).toCommandRequest(to = datasetRef) {
                            wait(WaitPlan.COMMITTED)
                        },
                    )
                    commands.of(EDITOR).wait(
                        PublishDataset.toCommandRequest(to = datasetRef) { wait(WaitPlan.COMMITTED) },
                    )
                    awaitBlocked()
                    node.datasetSnapshotVersion(datasetRef).assert().isNull()
                    node.dropColumnAndSync(sourceId, table, "note")
                }
                node.dataset(datasetId)["state"]["status"].asString().assert().isEqualTo("PUBLISHED")
            }

            eventually("dataset transitions to NEEDS_REVISION after snapshot catches up") {
                node.dataset(datasetId)["state"]["status"].asString() == "NEEDS_REVISION"
            }
        }
    }

    @Test
    fun `a dataset revised to read a new source while its snapshot lags behind a source change should be recompiled`() {
        startRaceNode().use { node ->
            val orders = table("orders", "tenant" to "String", "id" to "String", "customer_id" to "String")
            val customers = table("customers", "tenant" to "String", "id" to "String", "tier" to "Nullable(String)")
            val ordersId = node.registerSource(orders)
            val customersId = node.registerSource(customers)
            val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "orders")
            val datasetRef = DatasetModel.TYPE.ref(AnalyticsCatalogContext.TENANT_ID, datasetId)
            val v1 = DatasetDefinition(
                sources = listOf(DatasetSource("o", ordersId)),
                subject = "o",
                columns = listOf(DatasetColumn("id", "o.id")),
            )
            val v2 = DatasetDefinition(
                sources = listOf(DatasetSource("o", ordersId), DatasetSource("c", customersId)),
                subject = "o",
                joins = listOf(
                    DatasetJoin(
                        alias = "c",
                        kind = DatasetJoinKind.LEFT,
                        on = listOf(
                            DatasetJoinKey("o.tenant", "c.tenant"),
                            DatasetJoinKey("o.customer_id", "c.id"),
                        ),
                    ),
                ),
                columns = listOf(DatasetColumn("id", "o.id"), DatasetColumn("tier", "c.tier")),
            )

            val commands = node.context.getBean(CommandClient::class.java)
            runBlocking {
                commands.of(EDITOR).wait(DraftDataset("shop", "orders", v1).toCommandRequest(to = datasetRef))
                commands.of(EDITOR).wait(PublishDataset.toCommandRequest(to = datasetRef))
                node.datasetSnapshotVersion(datasetRef).assert().isEqualTo(2)
            }

            node.withHeldDatasetSnapshots {
                runBlocking {
                    commands.of(EDITOR).wait(
                        ReviseDataset(v2).toCommandRequest(to = datasetRef) { wait(WaitPlan.COMMITTED) },
                    )
                    commands.of(EDITOR).wait(
                        PublishDataset.toCommandRequest(to = datasetRef) { wait(WaitPlan.COMMITTED) },
                    )
                    awaitBlocked()
                    node.datasetSnapshotVersion(datasetRef).assert().isEqualTo(2)
                    node.dropColumnAndSync(customersId, customers, "tier")
                }
                node.dataset(datasetId)["state"]["status"].asString().assert().isEqualTo("PUBLISHED")
            }

            eventually("revised dataset transitions to NEEDS_REVISION after snapshot catches up") {
                node.dataset(datasetId)["state"]["status"].asString() == "NEEDS_REVISION"
            }
        }
    }

    @Test
    fun `one dataset getting no warehouse verdict leaves its sibling dataset recompiled`() {
        startRaceNode().use { node ->
            val table = table("orders_shared", "tenant" to "String", "id" to "String", "phone" to "String")
            val sourceId = node.registerSource(table)
            val blockedId = AnalyticsCatalogContext.datasetIdOf("shop", "blocked_orders")
            val siblingId = AnalyticsCatalogContext.datasetIdOf("shop", "sibling_orders")
            val blockedDef = DatasetDefinition(
                sources = listOf(DatasetSource("o", sourceId)),
                subject = "o",
                columns = listOf(DatasetColumn("id", "o.id"), DatasetColumn("phone", "o.phone")),
            )
            val siblingDef = DatasetDefinition(
                sources = listOf(DatasetSource("o", sourceId)),
                subject = "o",
                columns = listOf(DatasetColumn("id", "o.id"), DatasetColumn("phone", "o.phone")),
            )
            val commands = node.context.getBean(CommandClient::class.java)
            val blockedRef = DatasetModel.TYPE.ref(AnalyticsCatalogContext.TENANT_ID, blockedId)
            val siblingRef = DatasetModel.TYPE.ref(AnalyticsCatalogContext.TENANT_ID, siblingId)
            runBlocking {
                commands.of(
                    EDITOR
                ).wait(DraftDataset("shop", "blocked_orders", blockedDef).toCommandRequest(to = blockedRef))
                commands.of(EDITOR).wait(PublishDataset.toCommandRequest(to = blockedRef))
                commands.of(
                    EDITOR
                ).wait(DraftDataset("shop", "sibling_orders", siblingDef).toCommandRequest(to = siblingRef))
                commands.of(EDITOR).wait(PublishDataset.toCommandRequest(to = siblingRef))
            }

            // Make warehouse unavailable only when creating the blocked dataset's next view.
            val views = node.context.getBean(MemoryDatasetWarehouse::class.java)
            views.unavailableOnCreate = { artifact -> artifact.name == "blocked_orders" }

            // Tighten sensitivity on phone: sibling recompiles to v2, while blocked stops serving without blocking sibling.
            node.command(
                sourceId,
                "review-source-sensitivity",
                """{"fields":[{"path":"tenant"},{"path":"id"},{"path":"phone","level":"confidential"}]}""",
            ).assertOk()
            node.command(
                sourceId,
                "mark-source-reviewed",
                "{}",
                Who.APPROVER,
                ifMatch = node.sourceVersionTag(sourceId),
            ).assertOk()

            eventually("sibling dataset auto-recompiles to version 2 while blocked dataset is deferred") {
                node.dataset(siblingId)["state"]["current"].asInt() == 2 &&
                    node.dataset(blockedId)["state"]["status"].asString() == "NEEDS_REVISION" &&
                    !node.dataset(blockedId)["state"]["stillServing"].asBoolean()
            }
        }
    }

    private fun startRaceNode(): CatalogNode = startCatalog(
        "wow.analytics.catalog.watch.enabled" to "false",
        "wow.subscription.retry.max-attempts" to "100",
        "wow.subscription.retry.max-backoff" to "200ms",
        sources = listOf(MemoryWarehouseConfiguration::class.java, HeldDatasetSnapshotBackends::class.java),
    )

    private fun table(name: String, vararg columns: Pair<String, String>): WarehouseTable = WarehouseTable(
        MemoryWarehouse.DATABASE,
        name,
        "u-$name",
        "MergeTree",
        columns.map { (column, type) -> SourceColumn(column, type) },
        TableReadMode.DIRECT,
    )

    private fun CatalogNode.registerSource(table: WarehouseTable): String {
        context.getBean(MemoryWarehouse::class.java).put(table)
        val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, table.name)
        command(sourceId, "draft-source", """{"database":"${table.database}","table":"${table.name}"}""").assertOk()
        command(sourceId, "revise-source", """{"tenantColumn":"tenant"}""").assertOk()
        val fields = table.columns.joinToString(",") { """{"path":"${it.name}"}""" }
        command(sourceId, "review-source-sensitivity", """{"fields":[$fields]}""").assertOk()
        command(sourceId, "mark-source-reviewed", "{}", Who.APPROVER, ifMatch = sourceVersionTag(sourceId)).assertOk()
        return sourceId
    }

    private suspend fun CatalogNode.datasetSnapshotVersion(ref: AggregateRef): Int? =
        context.getBean(NodeQueryApi::class.java).trusted().snapshots<DatasetState>().single(
            singleQuery {
                filter {
                    tenantId(ref.tenantId)
                    aggregateId(ref.id)
                }
            },
        )?.version

    private suspend fun CatalogNode.dropColumnAndSync(sourceId: String, table: WarehouseTable, column: String) {
        val warehouse = context.getBean(MemoryWarehouse::class.java)
        val commands = context.getBean(CommandClient::class.java)
        warehouse.put(table.copy(columns = table.columns.filterNot { it.name == column }))
        commands.of(CatalogWatcher.CALLER).wait(
            SyncSource(table.database, table.name).toCommandRequest(aggregateId = sourceId) {
                wait(WaitPlan.of(Hop.handled("DatasetRecompilation.onSourceChanged")))
            },
        )
    }

    private inline fun CatalogNode.withHeldDatasetSnapshots(block: HeldDatasetSnapshots.() -> Unit) {
        val held = context.getBean(HeldDatasetSnapshots::class.java)
        held.hold()
        try {
            held.block()
        } finally {
            held.release()
        }
    }

    private companion object {
        val EDITOR: Caller = Caller.of(
            tenantId = AnalyticsCatalogContext.TENANT_ID,
            scope = Scope.NONE,
            subject = "eve",
            roles = listOf(AnalyticsCatalogRoles.EDITOR),
        )
    }
}
