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
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasetSource
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.dataset.RoutingDatasetBindings
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.runtime.freshness.ReadFreshnessSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

/**
 * Covers host freshness edge cases (#10343):
 * - Custom application snapshot [QueryBindings] or [EventQueryBackend] fails closed to `unknown`.
 * - Dataset freshness merges `scope.access.aggregate` and `scope.accessSources`, and respects sole non-ClickHouse
 *   [RoutingDatasetBindings] providers when `storage.backend` is omitted.
 * - Real lag past the lag window answers `behind` and recovers to `current` over HTTP across snapshots, events sink,
 *   and dataset sink, and a parked snapshot aggregate answers `behind` over HTTP.
 */
class HostReadFreshnessEdgeCasesTest {
    private val account = AggregateType(BANK, "account")
    private val list = """{"kind":"list","filter":{"op":"match-all"}}"""
    private val employee = mapOf("Wow-User" to "erin")

    @Test
    fun `custom application snapshot QueryBindings and EventQueryBackend fail closed to Wow-Freshness unknown`() {
        val host = startHost(
            "wow.stores.main.type" to "memory",
            "wow.log.store" to "main",
            sources = listOf(HostTestApp::class.java, CustomQueryBackends::class.java),
        )
        host.use {
            val sampler = host.context.getBean(ReadFreshnessSampler::class.java)
            awaitUntil { !host.node.snapshotStatus.rebuilding(account) }
            runBlocking { sampler.sample() }

            host.post("/bank/account/snapshot/query", list).let { answer ->
                answer.status.assert().isEqualTo(200)
                answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
            }
            host.post("/bank/account/events/query", list).let { answer ->
                answer.status.assert().isEqualTo(200)
                answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
            }
        }
    }

    @Test
    fun `dataset freshness merges scope access aggregate and accessSources and resolves sole non-ClickHouse provider`() {
        val host = startHost(
            "wow.stores.main.type" to "memory",
            "wow.log.store" to "main",
            sources = listOf(HostTestApp::class.java, CrossTableDatasetBeans::class.java),
        )
        host.use {
            val sampler = host.context.getBean(ReadFreshnessSampler::class.java)
            val ctx = host.node.contexts.getValue(BANK)
            runBlocking { sampler.sample() }

            // Outside table + healthy access aggregate / accessSources -> unknown; healthy main + healthy access ->
            // current; sole postgres provider -> unknown.
            assertDatasetFreshness(host, "outside_access", "unknown")
            assertDatasetFreshness(host, "outside_wide", "unknown")
            assertDatasetFreshness(host, "healthy_main_access", "current")
            assertDatasetFreshness(host, "sole_postgres", "unknown")

            // Park bank.account under ClickHouse sink -> governed datasets referencing bank.account report behind!
            val id = host.post("/bank/account/open-account", """{"owner":"gov"}""").body!!["ref"]["id"].asString()
            runBlocking {
                val parked = ParkedAggregate.of(
                    subscription = SubscriptionId(BANK, "wow.clickhouse-sink@2.account"),
                    ref = account.ref("default", id),
                    partition = 0,
                    fromVersion = 1,
                    reason = "ch-access-parked",
                    failedAt = 1_000L,
                )
                ctx.backends.ledger.replace(null, parked).assert().isTrue()
                sampler.sample()
            }
            assertDatasetFreshness(host, "outside_access", "behind")
            assertDatasetFreshness(host, "outside_wide", "behind")
            assertDatasetFreshness(host, "healthy_main_access", "behind")
            // Sole postgres provider does not falsely read ClickHouse sink even when ClickHouse is parked!
            assertDatasetFreshness(host, "sole_postgres", "unknown")
        }
    }

    @Test
    fun `sole non-ClickHouse RoutingDatasetBindings with omitted storage backend does not fall back to ClickHouse`() {
        val host = startHost(
            "wow.stores.main.type" to "memory",
            "wow.log.store" to "main",
            sources = listOf(HostTestApp::class.java, SolePostgresDatasetBeans::class.java),
        )
        host.use {
            val sampler = host.context.getBean(ReadFreshnessSampler::class.java)
            runBlocking { sampler.sample() }
            // Even though ClickHouse sink is running and caught up (empty log -> current), the sole provider is
            // postgres and no postgres sink runs -> Wow-Freshness must be unknown, never false current!
            assertDatasetFreshness(host, "omitted_backend", "unknown")
        }
    }

    @Test
    fun `custom application dataset QueryBindings fails closed to unknown even when ClickHouse sink is caught up`() {
        val host = startHost(
            "wow.stores.main.type" to "memory",
            "wow.log.store" to "main",
            sources = listOf(HostTestApp::class.java, CustomDatasetBindingsBeans::class.java),
        )
        host.use {
            val sampler = host.context.getBean(ReadFreshnessSampler::class.java)
            runBlocking { sampler.sample() }
            // Unwrapped application QueryBindings<QueryDataset> (not RoutingDatasetBindings) must fail closed to
            // unknown instead of falsely inheriting the ClickHouse sink's caught-up current status.
            assertDatasetFreshness(host, "custom_app_dataset", "unknown")
        }
    }

    @Test
    fun `parked snapshot aggregate answers behind and recovers to current over HTTP`() {
        val host = startHost(
            "wow.stores.main.type" to "memory",
            "wow.log.store" to "main",
            sources = listOf(HostTestApp::class.java),
        )
        host.use {
            val sampler = host.context.getBean(ReadFreshnessSampler::class.java)
            val ctx = host.node.contexts.getValue(BANK)
            awaitUntil { !host.node.snapshotStatus.rebuilding(account) }
            val id = host.post("/bank/account/open-account", """{"owner":"lag"}""").body!!["ref"]["id"].asString()
            runBlocking {
                val parked = ParkedAggregate.of(
                    subscription = SubscriptionId(BANK, SystemSubscriptions.SNAPSHOT),
                    ref = account.ref("default", id),
                    partition = 0,
                    fromVersion = 1,
                    reason = "snap-parked",
                    failedAt = 1_000L,
                )
                ctx.backends.ledger.replace(null, parked).assert().isTrue()
                sampler.sample()
                host.post("/bank/account/snapshot/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                    .assert().isEqualTo("behind")
                ctx.backends.ledger.replace(parked, null).assert().isTrue()
                sampler.sample()
                host.post("/bank/account/snapshot/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                    .assert().isEqualTo("current")
            }
        }
    }

    @Test
    fun `lag past window reports behind and recovers to current over HTTP for snapshots, events sink, and dataset`() {
        ClockedSamplerBeans.clockNanos.set(0L)
        val host = startHost(
            "wow.node.standby" to "true",
            "wow.stores.main.type" to "memory",
            "wow.stores.search.type" to "search",
            "wow.log.store" to "main",
            "wow.aggregates.[bank.account].query.events.store" to "search",
            sources = listOf(
                HostTestApp::class.java,
                SearchStores::class.java,
                SearchSinks::class.java,
                LagDatasetBeans::class.java,
                ClockedSamplerBeans::class.java,
            ),
        )
        host.use {
            val sampler = host.context.getBean(ReadFreshnessSampler::class.java)
            val ctx = host.node.contexts.getValue(BANK)
            val group = CheckpointGroup.of(ctx.group)
            assertLagAndRecovery(host, sampler, group)
        }
    }

    private fun assertLagAndRecovery(
        host: me.ahoo.wow.spring.boot.Host,
        sampler: ReadFreshnessSampler,
        group: CheckpointGroup,
    ) {
        val ctx = host.node.contexts.getValue(BANK)
        runBlocking {
            // Deterministically record head=0 at t=0 before appending so the background loop never races the test.
            sampler.sample()
            val ref = account.ref("default", "lag-account")
            val partition = Partitioner.partitionOf(ref, ctx.backends.log.partitions)
            val outcome = ctx.backends.log.append(
                EventStreamRecord(
                    ref = ref,
                    version = 1,
                    commandId = "cmd-lag-1",
                    requestId = "req-lag-1",
                    commandType = "OpenAccount",
                    commitTime = 1_000L,
                    scope = Scope.NONE,
                    events = listOf(EventRecord("AccountOpened", 1, "{}")),
                ),
            )
            check(outcome is AppendOutcome.Committed)
            val head = outcome.position.sequence

            // Sample the brand-new event at t=1s: within the 60s lag window, the oldest head (0 at t=0) is still
            // reached by checkpoints -> current (no false behind on a fresh write).
            ClockedSamplerBeans.clockNanos.addAndGet(1.seconds.inWholeNanoseconds)
            sampler.sample()
            host.post("/bank/account/snapshot/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                .assert().isEqualTo("current")

            // Past the 60s lag window with checkpoints still behind head -> all three answer behind over HTTP.
            ClockedSamplerBeans.clockNanos.addAndGet(65.seconds.inWholeNanoseconds)
            sampler.sample()
            host.post("/bank/account/snapshot/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                .assert().isEqualTo("behind")
            host.post("/bank/account/events/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                .assert().isEqualTo("behind")
            assertDatasetFreshness(host, "account_lag", "behind")

            // Advance checkpoints to head -> all three recover to current over HTTP.
            val caughtUp = listOf(
                Checkpoint.of(SystemSubscriptions.SNAPSHOT, partition, head),
                Checkpoint.of("search-sink.account", partition, head),
                Checkpoint.of("wow.clickhouse-sink@2.account", partition, head),
            )
            ctx.backends.checkpoints.saveAll(group, caughtUp)
            ClockedSamplerBeans.clockNanos.addAndGet(10.seconds.inWholeNanoseconds)
            sampler.sample()
            host.post("/bank/account/snapshot/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                .assert().isEqualTo("current")
            host.post("/bank/account/events/query", list).headers.getFirst(WowHeaders.FRESHNESS)
                .assert().isEqualTo("current")
            assertDatasetFreshness(host, "account_lag", "current")
        }
    }

    private fun assertDatasetFreshness(host: me.ahoo.wow.spring.boot.Host, name: String, expected: String) {
        host.post("/wow/dataset/bank/$name/query", list, employee).let { answer ->
            answer.status.assert().describedAs("dataset $name body=${answer.body}").isEqualTo(200)
            answer.headers.getFirst(WowHeaders.FRESHNESS).assert().describedAs("dataset $name").isEqualTo(expected)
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
    class CustomQueryBackends {
        @Bean
        fun customSnapshots(): QueryBindings<AggregateType> = InMemoryQueryStorage()

        @Bean
        fun customEvents(): EventQueryBackend =
            EventQueryBackend(bindings = InMemoryEventQueryStorage.of(InMemoryEventLog(1)))
    }

    @Configuration(proxyBeanMethods = false)
    class CrossTableDatasetBeans {
        @Bean
        fun datasets(): QueryDatasets =
            QueryDatasets(listOf(OUTSIDE_ACCESS, OUTSIDE_WIDE, HEALTHY_MAIN_ACCESS, SOLE_POSTGRES))

        @Bean
        fun datasetVisibility(): DatasetVisibility = DatasetVisibility { _, _ -> true }

        @Bean
        fun datasetBindings(): QueryBindings<QueryDataset> {
            val chDelegate = object : QueryBindings<QueryDataset>, QueryDatasetSources {
                private val storage = InMemoryDatasetStorage()
                override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend>? = storage.binding(key)
                override fun sourceOf(dataset: QueryDataset): QueryDatasetSource? =
                    if (dataset.name == HEALTHY_MAIN_ACCESS.name) {
                        QueryDatasetSource.of(
                            description = "bank__schedule__state_flat",
                            aggregate = AggregateType(BANK, "schedule"),
                            id = "id",
                            tenant = "tenant_id",
                        )
                    } else {
                        null
                    }
            }
            val pgDelegate = object : QueryBindings<QueryDataset>, QueryDatasetSources {
                private val storage = InMemoryDatasetStorage()
                override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend>? = storage.binding(key)
                override fun sourceOf(dataset: QueryDataset): QueryDatasetSource? =
                    if (dataset.name == SOLE_POSTGRES.name) {
                        QueryDatasetSource.of(
                            description = "bank_account",
                            aggregate = AggregateType(BANK, "account"),
                            id = "id",
                            tenant = "tenant_id",
                        )
                    } else {
                        null
                    }
            }
            return RoutingDatasetBindings.of(mapOf("clickhouse" to chDelegate, "postgres" to pgDelegate))
        }

        @Bean
        @Primary
        fun sinkCheckpoints(): SinkCheckpoints = object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false
            override fun processorOf(type: AggregateType, sinkType: String): String? =
                if (sinkType == "clickhouse" && type.context == BANK) "wow.clickhouse-sink@2" else null
        }

        companion object {
            val OUTSIDE_ACCESS: QueryDataset = QueryDataset.of(DatasetName.of(BANK, "outside_access")) {
                tenant("tenant_id")
                identity("id")
                access("bank.account", "account_id")
                lineage(QueryDatasetLineage.NONE)
                storage(InMemoryDatasetStorage.binding("outside_access").put("backend", "clickhouse"))
                listOf("id", "tenant_id", "account_id").forEach { name ->
                    field(name) {
                        types(QueryValueType.STRING)
                        nullable(false)
                    }
                }
            }

            val OUTSIDE_WIDE: QueryDataset = QueryDataset.of(DatasetName.of(BANK, "outside_wide")) {
                tenant("tenant_id")
                identity("id")
                accessSource(
                    QueryDatasetAccessSource(
                        alias = "acc",
                        aggregate = AggregateType(BANK, "account"),
                        accessColumnPrefix = "__access_acc_",
                        rawAccessColumn = "__access_acc_raw",
                        accessRule = AccessRule.Allow,
                        ownership = Ownership.TENANT,
                    ),
                )
                lineage(QueryDatasetLineage.NONE)
                storage(InMemoryDatasetStorage.binding("outside_wide").put("backend", "clickhouse"))
                listOf("id", "tenant_id").forEach { name ->
                    field(name) {
                        types(QueryValueType.STRING)
                        nullable(false)
                    }
                }
            }

            val HEALTHY_MAIN_ACCESS: QueryDataset = QueryDataset.of(DatasetName.of(BANK, "healthy_main_access")) {
                tenant("tenant_id")
                identity("id")
                access("bank.account", "account_id")
                lineage(QueryDatasetLineage.DECLARED)
                storage(InMemoryDatasetStorage.binding("healthy_main_access").put("backend", "clickhouse"))
                listOf("id", "tenant_id", "account_id").forEach { name ->
                    field(name) {
                        types(QueryValueType.STRING)
                        nullable(false)
                    }
                }
            }

            val SOLE_POSTGRES: QueryDataset = QueryDataset.of(DatasetName.of(BANK, "sole_postgres")) {
                tenant("tenant_id")
                identity("id")
                lineage(QueryDatasetLineage.DECLARED)
                storage(InMemoryDatasetStorage.binding("sole_postgres").put("backend", "postgres"))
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
    class SolePostgresDatasetBeans {
        @Bean
        fun datasets(): QueryDatasets = QueryDatasets(listOf(OMITTED_BACKEND))

        @Bean
        fun datasetVisibility(): DatasetVisibility = DatasetVisibility { _, _ -> true }

        @Bean
        fun datasetBindings(): QueryBindings<QueryDataset> {
            val pgDelegate = object : QueryBindings<QueryDataset>, QueryDatasetSources {
                private val storage = InMemoryDatasetStorage()
                override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend>? = storage.binding(key)
                override fun sourceOf(dataset: QueryDataset): QueryDatasetSource =
                    QueryDatasetSource.of(
                        description = "bank_account",
                        aggregate = AggregateType(BANK, "account"),
                        id = "id",
                        tenant = "tenant_id",
                    )
            }
            return RoutingDatasetBindings.of(mapOf("postgres" to pgDelegate))
        }

        @Bean
        @Primary
        fun sinkCheckpoints(): SinkCheckpoints = object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false
            override fun processorOf(type: AggregateType, sinkType: String): String? =
                if (sinkType == "clickhouse" && type == AggregateType(BANK, "account")) "wow.clickhouse-sink@2" else null
        }

        companion object {
            val OMITTED_BACKEND: QueryDataset = QueryDataset.of(DatasetName.of(BANK, "omitted_backend")) {
                tenant("tenant_id")
                identity("id")
                lineage(QueryDatasetLineage.DECLARED)
                storage(InMemoryDatasetStorage.binding("omitted_backend"))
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
    class CustomDatasetBindingsBeans {
        @Bean
        fun datasets(): QueryDatasets = QueryDatasets(listOf(CUSTOM_DATASET))

        @Bean
        fun datasetVisibility(): DatasetVisibility = DatasetVisibility { _, _ -> true }

        @Bean
        fun datasetBindings(): QueryBindings<QueryDataset> = object : QueryBindings<QueryDataset>, QueryDatasetSources {
            private val storage = InMemoryDatasetStorage()
            override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend>? = storage.binding(key)
            override fun sourceOf(dataset: QueryDataset): QueryDatasetSource =
                QueryDatasetSource.of(
                    description = "custom_warehouse_account",
                    aggregate = AggregateType(BANK, "account"),
                    id = "id",
                    tenant = "tenant_id",
                )
        }

        @Bean
        @Primary
        fun sinkCheckpoints(): SinkCheckpoints = object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false
            override fun processorOf(type: AggregateType, sinkType: String): String? =
                if (sinkType == "clickhouse" && type == AggregateType(BANK, "account")) "wow.clickhouse-sink@2" else null
        }

        companion object {
            val CUSTOM_DATASET: QueryDataset = QueryDataset.of(DatasetName.of(BANK, "custom_app_dataset")) {
                tenant("tenant_id")
                identity("id")
                lineage(QueryDatasetLineage.DECLARED)
                storage(InMemoryDatasetStorage.binding("custom_app_dataset"))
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
    class LagDatasetBeans {
        @Bean
        fun datasets(): QueryDatasets = QueryDatasets(listOf(LAG_DATASET))

        @Bean
        fun datasetVisibility(): DatasetVisibility = DatasetVisibility { _, _ -> true }

        @Bean
        fun datasetBindings(): QueryBindings<QueryDataset> {
            val chDelegate = object : QueryBindings<QueryDataset>, QueryDatasetSources {
                private val storage = InMemoryDatasetStorage()
                override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend>? = storage.binding(key)
                override fun sourceOf(dataset: QueryDataset): QueryDatasetSource? =
                    if (dataset.name == LAG_DATASET.name) {
                        QueryDatasetSource.of(
                            description = "bank__account__state_flat",
                            aggregate = AggregateType(BANK, "account"),
                            id = "id",
                            tenant = "tenant_id",
                        )
                    } else {
                        null
                    }
            }
            return RoutingDatasetBindings.of(mapOf("clickhouse" to chDelegate))
        }

        @Bean
        @Primary
        fun sinkCheckpoints(): SinkCheckpoints = object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false
            override fun processorOf(type: AggregateType, sinkType: String): String? = when (sinkType) {
                "clickhouse" -> "wow.clickhouse-sink@2"
                "search" -> "search-sink"
                else -> null
            }
        }

        companion object {
            val LAG_DATASET: QueryDataset = QueryDataset.of(DatasetName.of(BANK, "account_lag")) {
                tenant("tenant_id")
                identity("id")
                lineage(QueryDatasetLineage.DECLARED)
                storage(InMemoryDatasetStorage.binding("account_lag"))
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
    class ClockedSamplerBeans {
        @Bean
        @Primary
        fun clockedSampler(node: ServiceNode): ReadFreshnessSampler = ReadFreshnessSampler(
            node = node,
            extraSubscriptions = { listOf("search-sink.account", "wow.clickhouse-sink@2.account") },
            nanos = clockNanos::get,
        )

        companion object {
            val clockNanos = AtomicLong(0L)
        }
    }
}
