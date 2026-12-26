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

package me.ahoo.wow.spring.boot.query

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasetSource
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.dataset.RoutingDatasetBindings
import me.ahoo.wow.query.freshness.ReadFreshnessSource
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.runtime.freshness.ReadFreshnessSampler
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.spring.boot.store.AcmeStore
import me.ahoo.wow.spring.boot.store.AcmeStoreProvider
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end host wiring tests for [ReadFreshnessAutoConfiguration] and `Wow-Freshness` (#10343):
 * - Snapshots and log-backed events answer `Wow-Freshness: current` once sampled and sealed.
 * - External events store (`query.events.store`) uses its Sink subscription (`current` / `behind` when parked).
 * - ClickHouse-backed dataset resolves via `QueryDatasetSources.sourceOf(dataset)?.aggregate` + `processorOf(..., "clickhouse")`
 *   (including generation 2 `wow.clickhouse-sink@2`), answering `current` when caught up, `behind` when parked, and
 *   `unknown` for an outside table or a sink this node does not run.
 */
class HostReadFreshnessTest {
    private val account = AggregateType(BANK, "account")

    @Test
    fun `snapshots and log-backed events answer Wow-Freshness current over HTTP once caught up`() {
        val host = startHost(
            "wow.stores.main.type" to "memory",
            "wow.log.store" to "main",
            sources = listOf(HostTestApp::class.java),
        )
        host.use {
            val sampler = host.context.getBean(ReadFreshnessSampler::class.java)
            val id = host.post("/bank/account/open-account", """{"owner":"fresh"}""").body!!["ref"]["id"].asString()
            awaitUntil { !host.node.snapshotStatus.rebuilding(account) }
            runBlocking { sampler.sample() }

            val list = """{"kind":"list","filter":{"op":"match-all"}}"""
            val snap = host.post("/bank/account/snapshot/query", list)
            snap.status.assert().isEqualTo(200)
            snap.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")

            val ev = host.post("/bank/account/events/query", """{"kind":"list","filter":{"op":"id","value":"$id"}}""")
            ev.status.assert().isEqualTo(200)
            ev.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")

            val single404 = host.post(
                "/bank/account/snapshot/query",
                """{"kind":"single","filter":{"op":"id","value":"does-not-exist"}}""",
            )
            single404.status.assert().isEqualTo(404)
            single404.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
        }
    }

    @Test
    fun `events routed to a secondary store reflect the store sink freshness`() {
        val host = startHost(
            "wow.stores.main.type" to "memory",
            "wow.stores.search.type" to "search",
            "wow.log.store" to "main",
            "wow.aggregates.[bank.account].query.events.store" to "search",
            sources = listOf(HostTestApp::class.java, SearchStores::class.java, SearchSinks::class.java),
        )
        host.use {
            val sampler = host.context.getBean(ReadFreshnessSampler::class.java)
            val id = host.post("/bank/account/open-account", """{"owner":"es"}""").body!!["ref"]["id"].asString()
            // Wait for search-sink.account checkpoint to catch up, then sample.
            val ctx = host.node.contexts.getValue(BANK)
            val group = CheckpointGroup.of(ctx.group)
            awaitUntil {
                runBlocking { ctx.backends.checkpoints.list(group, "search-sink.account").any { it.position >= 1L } }
            }
            runBlocking { sampler.sample() }

            val list = """{"kind":"list","filter":{"op":"id","value":"$id"}}"""
            host.post("/bank/account/events/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                .assert().isEqualTo("current")

            // Park the aggregate under search-sink.account -> events query reports behind!
            runBlocking {
                val parked = ParkedAggregate.of(
                    subscription = SubscriptionId(BANK, "search-sink.account"),
                    ref = account.ref("default", id),
                    partition = 0,
                    fromVersion = 1,
                    reason = "sink-error",
                    failedAt = 1_000L,
                )
                ctx.backends.ledger.replace(null, parked).assert().isTrue()
                sampler.sample()
            }
            host.post("/bank/account/events/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                .assert().isEqualTo("behind")
        }
    }

    @Test
    fun `datasets resolve ClickHouse generation-2 sink freshness, outside table unknown, and unrun sink unknown`() {
        DatasetFreshnessBeans.sinkProcessor.set("wow.clickhouse-sink@2")
        val host = startHost(
            "wow.stores.main.type" to "memory",
            "wow.log.store" to "main",
            sources = listOf(HostTestApp::class.java, DatasetFreshnessBeans::class.java),
        )
        host.use {
            val sampler = host.context.getBean(ReadFreshnessSampler::class.java)
            val source = host.context.getBean(ReadFreshnessSource::class.java)
            val ctx = host.node.contexts.getValue(BANK)
            val group = CheckpointGroup.of(ctx.group)

            // Empty log + gen-2 sink running: sink dataset is current, outside table is unknown.
            runBlocking { sampler.sample() }
            source.dataset(DatasetFreshnessBeans.SINK_DATASET).assert().isEqualTo(FreshnessSignal.CURRENT)
            source.dataset(DatasetFreshnessBeans.OUTSIDE_DATASET).assert().isEqualTo(FreshnessSignal.UNKNOWN)

            val list = """{"kind":"list","filter":{"op":"match-all"}}"""
            val employee = mapOf("Wow-User" to "erin")
            host.post("/wow/dataset/bank/account_summary/query", list, employee).let { answer ->
                answer.status.assert().isEqualTo(200)
                answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
            }
            host.post("/wow/dataset/bank/outside_table/query", list, employee).let { answer ->
                answer.status.assert().isEqualTo(200)
                answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
            }

            // Advance log + park under wow.clickhouse-sink@2.account -> behind!
            val id = host.post("/bank/account/open-account", """{"owner":"ch"}""").body!!["ref"]["id"].asString()
            runBlocking {
                ctx.backends.checkpoints.saveAll(group, listOf(Checkpoint.of("wow.clickhouse-sink@2.account", 0, 1L)))
                val parked = ParkedAggregate.of(
                    subscription = SubscriptionId(BANK, "wow.clickhouse-sink@2.account"),
                    ref = account.ref("default", id),
                    partition = 0,
                    fromVersion = 1,
                    reason = "ch-parked",
                    failedAt = 1_000L,
                )
                ctx.backends.ledger.replace(null, parked).assert().isTrue()
                sampler.sample()
            }
            host.post("/wow/dataset/bank/account_summary/query", list, employee).let { answer ->
                answer.status.assert().isEqualTo(200)
                answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("behind")
            }

            // When this node does not run the ClickHouse sink (processorOf returns null) -> unknown!
            DatasetFreshnessBeans.sinkProcessor.set(null)
            host.post("/wow/dataset/bank/account_summary/query", list, employee).let { answer ->
                answer.status.assert().isEqualTo(200)
                answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
            }
        }
    }

    @Test
    fun `store whose StoreQueries reads a replica answers Wow-Freshness unknown over HTTP`() {
        ReplicaStoreBeans.isReplica.set(false)
        val host = startHost(
            "wow.stores.main.type" to "replica-test",
            "wow.log.store" to "main",
            sources = listOf(HostTestApp::class.java, ReplicaStoreBeans::class.java),
        )
        host.use {
            val sampler = host.context.getBean(ReadFreshnessSampler::class.java)
            awaitUntil { !host.node.snapshotStatus.rebuilding(account) }
            runBlocking { sampler.sample() }
            val list = """{"kind":"list","filter":{"op":"match-all"}}"""
            host.post("/bank/account/snapshot/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                .assert().isEqualTo("current")
            host.post("/bank/account/events/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                .assert().isEqualTo("current")

            ReplicaStoreBeans.isReplica.set(true)
            runBlocking { sampler.sample() }
            host.post("/bank/account/snapshot/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                .assert().isEqualTo("unknown")
            host.post("/bank/account/events/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                .assert().isEqualTo("unknown")
        }
    }

    @Test
    fun `older-shape snapshot at same revision answers Wow-Freshness behind over HTTP and returns current after rebuild`() {
        SharedShapeStoreBeans.reset()
        val list = """{"kind":"list","filter":{"op":"match-all"}}"""
        val ref = startHost(
            "wow.stores.main.type" to "shape-test",
            "wow.log.store" to "main",
            sources = listOf(HostTestApp::class.java, SharedShapeStoreBeans::class.java),
        ).use { host1 ->
            val opened = host1.post("/bank/account/open-account", """{"owner":"shape"}""").body!!
            val id = opened["ref"]["id"].asString()
            val tenantId = opened["ref"]["tenantId"].asString()
            awaitUntil { !host1.node.snapshotStatus.rebuilding(account) }
            val aggregateRef = account.ref(tenantId, id)
            val store = checkNotNull(host1.node.contexts.getValue(BANK).backends.snapshots).primary
            awaitUntil { runBlocking { store.load(aggregateRef) != null } }
            runBlocking {
                val current = checkNotNull(store.load(aggregateRef))
                val older = current.copyWith(schemaFingerprint = "0000000000000000")
                store.rebuilds.rewrite(older, current.tag).assert().isTrue()
            }
            aggregateRef
        }

        // Restart over the same store: startup shape check detects the older-shape snapshot -> behind over HTTP.
        startHost(
            "wow.stores.main.type" to "shape-test",
            "wow.log.store" to "main",
            "wow.snapshot.maintenance-interval" to "1s",
            sources = listOf(HostTestApp::class.java, SharedShapeStoreBeans::class.java),
        ).use { host2 ->
            awaitUntil { !host2.node.snapshotStatus.rebuilding(account) }
            awaitUntil {
                host2.post("/bank/account/snapshot/query", list).headers.getFirst(WowHeaders.FRESHNESS) == "behind"
            }
            val store = checkNotNull(host2.node.contexts.getValue(BANK).backends.snapshots).primary
            runBlocking {
                val table = checkNotNull(store.rebuilds.table(account))
                store.rebuilds.replace(
                    account,
                    table,
                    table.copyWith(epoch = table.epoch + 1, rebuilding = true),
                ).assert().isTrue()
            }
            awaitUntil {
                runBlocking {
                    val table = store.rebuilds.table(account)
                    val loaded = store.load(ref)
                    table != null && !table.rebuilding && loaded != null &&
                        loaded.schemaFingerprint != "0000000000000000"
                }
            }
            awaitUntil {
                host2.post("/bank/account/snapshot/query", list).headers.getFirst(WowHeaders.FRESHNESS) == "current"
            }
        }
    }

    private fun awaitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        condition().assert().isTrue()
    }

    @Configuration(proxyBeanMethods = false)
    class DatasetFreshnessBeans {
        @Bean
        fun testDatasets(): QueryDatasets = QueryDatasets(listOf(SINK_DATASET, OUTSIDE_DATASET))

        @Bean
        fun testDatasetVisibility(): DatasetVisibility = DatasetVisibility { _, _ -> true }

        @Bean
        fun testDatasetBindings(): QueryBindings<QueryDataset> {
            val delegate = object : QueryBindings<QueryDataset>, QueryDatasetSources {
                private val storage = InMemoryDatasetStorage()

                override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend>? = storage.binding(key)

                override fun sourceOf(dataset: QueryDataset): QueryDatasetSource? = when (dataset.name) {
                    SINK_DATASET.name -> QueryDatasetSource.of(
                        description = "bank__account__state_flat",
                        aggregate = AggregateType(BANK, "account"),
                        id = "id",
                        tenant = "tenant_id",
                    )
                    else -> null
                }
            }
            return RoutingDatasetBindings.of(mapOf("clickhouse" to delegate))
        }

        @Bean
        @Primary
        fun testSinkCheckpoints(): SinkCheckpoints = object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false

            override fun processorOf(type: AggregateType, sinkType: String): String? =
                if (sinkType == "clickhouse" && type == AggregateType(BANK, "account")) sinkProcessor.get() else null
        }

        companion object {
            val sinkProcessor = AtomicReference<String?>("wow.clickhouse-sink@2")

            val SINK_DATASET: QueryDataset = QueryDataset.of(DatasetName.of(BANK, "account_summary")) {
                tenant("tenant_id")
                identity("id")
                lineage(QueryDatasetLineage.DECLARED)
                storage(InMemoryDatasetStorage.binding("account_summary"))
                listOf("id", "tenant_id").forEach { name ->
                    field(name) {
                        types(QueryValueType.STRING)
                        nullable(false)
                    }
                }
            }

            val OUTSIDE_DATASET: QueryDataset = QueryDataset.of(DatasetName.of(BANK, "outside_table")) {
                tenant("tenant_id")
                identity("id")
                lineage(QueryDatasetLineage.NONE)
                storage(InMemoryDatasetStorage.binding("outside_table"))
                listOf("id", "tenant_id").forEach { name ->
                    field(name) {
                        types(QueryValueType.STRING)
                        nullable(false)
                    }
                }
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class SharedShapeStoreBeans {
        @Bean
        fun shapeStoreProvider(): StoreProvider = object : AcmeStoreProvider("shape-test") {
            override fun open(config: StoreConfig): Store = object : AcmeStore(config) {
                override fun openLog(context: String, partitions: Int) =
                    me.ahoo.wow.spi.store.Opened.of<me.ahoo.wow.spi.log.EventLog>(sharedLog)

                override fun openSnapshots(context: String) = me.ahoo.wow.spi.store.Opened.of(
                    me.ahoo.wow.spring.boot.store.QueriedSnapshotStore(sharedSnapshots, queries),
                )

                override fun openCheckpoints() =
                    me.ahoo.wow.spi.store.Opened.of<me.ahoo.wow.spi.subscription.CheckpointStore>(sharedCheckpoints)

                override fun openLedger() =
                    me.ahoo.wow.spi.store.Opened.of<me.ahoo.wow.spi.ledger.FailureLedger>(sharedLedger)
            }
        }

        companion object {
            private var sharedLog = me.ahoo.wow.kernel.memory.InMemoryEventLog(1)
            private var sharedSnapshots = me.ahoo.wow.kernel.memory.InMemorySnapshotStore()
            private var sharedCheckpoints = me.ahoo.wow.kernel.memory.InMemoryCheckpointStore()
            private var sharedLedger = me.ahoo.wow.kernel.memory.InMemoryFailureLedger()

            fun reset() {
                sharedLog = me.ahoo.wow.kernel.memory.InMemoryEventLog(1)
                sharedSnapshots = me.ahoo.wow.kernel.memory.InMemorySnapshotStore()
                sharedCheckpoints = me.ahoo.wow.kernel.memory.InMemoryCheckpointStore()
                sharedLedger = me.ahoo.wow.kernel.memory.InMemoryFailureLedger()
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class ReplicaStoreBeans {
        @Bean
        fun replicaStoreProvider(): StoreProvider = object : AcmeStoreProvider("replica-test") {
            override fun open(config: StoreConfig): Store = object : AcmeStore(config) {
                private val baseQueries = checkNotNull(super.storeQueries)

                override val storeQueries: StoreQueries = object : StoreQueries by baseQueries {
                    override suspend fun readsReplica(): Boolean = isReplica.get()
                }
            }
        }

        companion object {
            val isReplica = AtomicBoolean(false)
        }
    }
}
