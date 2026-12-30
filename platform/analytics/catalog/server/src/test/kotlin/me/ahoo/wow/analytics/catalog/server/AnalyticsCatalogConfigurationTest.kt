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
import com.clickhouse.client.api.ServerException
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetWarehouse
import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableInfo
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.SnapshotQueries
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.cosec.CoSecCommandAuthorizer
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.platform.console.ConsoleProperties
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.test.answeringCommandClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.Status
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.http.client.ReactorResourceFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture

@OptIn(ExperimentalWowApi::class, InternalWowApi::class) // The host's settings, as the configuration reads them.
class AnalyticsCatalogConfigurationTest {
    private val configuration = AnalyticsCatalogConfiguration()

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> provider(value: T?): ObjectProvider<T> = (mockk<ObjectProvider<T>>()).also {
        every { it.ifAvailable } returns value
        every { it.ifUnique } returns value
        every { it.getObject() } answers { checkNotNull(value) }
    }

    private fun environment(vararg properties: Pair<String, Any>) = StandardEnvironment().apply {
        propertySources.addFirst(MapPropertySource("test", mapOf(*properties)))
    }

    @Test
    fun `the service's ClickHouse client should be one of the endpoint and credentials of wow clickhouse`() {
        val environment = environment(
            "wow.clickhouse.endpoint" to "http://127.0.0.1:1",
            "wow.clickhouse.username" to "catalog",
        )
        configuration.analyticsCatalogClickHouseClient(environment).use { client ->
            client.assert().isNotNull()
        }
        assertThrows<IllegalArgumentException> { configuration.analyticsCatalogClickHouseClient(environment()) }
            .message.assert().contains("wow.clickhouse.endpoint")
    }

    @Test
    fun `the catalog should be ClickHouse's over the configured databases, or none without a client`() {
        val clickhouse = environment("wow.clickhouse.database" to "wow")
        configuration.warehouseCatalog(provider<Client>(null), AnalyticsCatalogProperties(), clickhouse)
            .assert().isSameAs(WarehouseCatalog.NONE)
        val client = mockk<Client>()
        val defaulted = configuration.warehouseCatalog(provider(client), AnalyticsCatalogProperties(), clickhouse)
        defaulted.databases.assert().containsExactly("wow")
        // Without wow.clickhouse.database, ClickHouse's own default database.
        configuration.warehouseCatalog(provider(client), AnalyticsCatalogProperties(), environment())
            .databases.assert().containsExactly("default")
        defaulted.engine.assert().isEqualTo("clickhouse")
        val listed = configuration.warehouseCatalog(
            provider(client),
            AnalyticsCatalogProperties(connection = "dw", databases = mutableListOf("a", " ", "b")),
            clickhouse,
        )
        listed.connection.assert().isEqualTo("dw")
        listed.databases.assert().containsExactly("a", "b")
    }

    @Test
    fun `the accounts trusted for a context should be the writers the grants are held to`() {
        val client = mockk<Client>()
        val nobody = AnalyticsCatalogProperties(trustedWriters = linkedMapOf("idle" to mutableListOf()))
        val watcher = configuration.catalogInserterWatcher(
            provider(client),
            WarehouseCatalog.NONE,
            nobody,
            provider(mockk<ServiceNode>()),
            provider<HostBackends>(null),
        )
        // Nobody is trusted: it asks the server nothing, which this client would refuse.
        runBlocking { watcher.look() }.assert().isEmpty()
        val trusting = AnalyticsCatalogProperties(trustedWriters = linkedMapOf("sink" to mutableListOf("shop")))
        val asked = mutableListOf<Any?>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any()) } answers {
            val sql = firstArg<String>()
            asked += secondArg<Map<String, Any>>()["databases"]
            val body = if ("EXISTS TABLE" in sql) """{"result":0}""" + "\n" else ""
            CompletableFuture.completedFuture(
                mockk<QueryResponse>(relaxed = true) {
                    every { inputStream } answers { ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)) }
                },
            )
        }
        val catalog = ClickHouseWarehouseCatalog(client, "dw", listOf("a", "b"))
        runBlocking {
            configuration.catalogInserterWatcher(
                provider(client),
                catalog,
                trusting,
                provider(mockk<ServiceNode>()),
                provider<HostBackends>(null),
            ).look()
        }.assert().isEmpty()
        asked.assert().contains(listOf("a", "b"))
    }

    /** Backends whose catalog context keeps its leases in [leases]. */
    @OptIn(WowSpi::class)
    private fun backendsOf(leases: LeaseStore, context: String = AnalyticsCatalogContext.NAME): HostBackends {
        val stores = mockk<ContextBackends>()
        every { stores.leases } returns leases
        return mockk<HostBackends>().also { every { it.contexts } returns mapOf(context to stores) }
    }

    private fun nodeOf(service: String, id: String): ServiceNode = mockk<ServiceNode>().also {
        every { it.service } returns service
        every { it.node } returns id
    }

    @Test
    @OptIn(WowSpi::class)
    fun `watchers compete on dedicated maintenance leases independent of log partition ownership`(): Unit =
        runBlocking {
            val leases = me.ahoo.wow.kernel.memory.InMemoryLeaseStore()
            val n1 = nodeOf("catalog", "n1")
            val n2 = nodeOf("catalog", "n2")
            val backends = backendsOf(leases)
            val watchGroup = AnalyticsCatalogConfiguration.WATCH_LEASE_GROUP
            val insertersGroup = AnalyticsCatalogConfiguration.INSERTERS_LEASE_GROUP
            val ttl = AnalyticsCatalogConfiguration.watchLeaseTtl(Duration.ofSeconds(30))
            ttl.assert().isEqualTo(Duration.ofSeconds(90))
            val minTtl = AnalyticsCatalogConfiguration.watchLeaseTtl(Duration.ofSeconds(1))
            minTtl.assert().isEqualTo(Duration.ofSeconds(30))

            // Even if n2 holds log partition 0 (e.g. with watch.enabled=false), n1 acquires the dedicated watch lease.
            val logGroup = LeaseGroup.of("catalog", AnalyticsCatalogContext.NAME)
            leases.acquire(logGroup, 0, "n2", kotlin.time.Duration.parse("60s")).assert().isNotNull()

            AnalyticsCatalogConfiguration.acquireWatchLease(n1, backends, watchGroup, ttl).assert().isTrue()
            AnalyticsCatalogConfiguration.acquireWatchLease(n2, backends, watchGroup, ttl).assert().isFalse()
            // The inserters watcher uses its own independent lease group.
            AnalyticsCatalogConfiguration.acquireWatchLease(n2, backends, insertersGroup, ttl).assert().isTrue()
            AnalyticsCatalogConfiguration.acquireWatchLease(n1, backends, insertersGroup, ttl).assert().isFalse()

            // Releasing the watch lease lets n2 take over immediately.
            AnalyticsCatalogConfiguration.releaseWatchLease(n1, backends, watchGroup)
            AnalyticsCatalogConfiguration.acquireWatchLease(n2, backends, watchGroup, ttl).assert().isTrue()

            // A failing lease store propagates its error.
            val failingLeases = mockk<LeaseStore>()
            coEvery { failingLeases.acquire(any(), any(), any(), any()) } throws
                IllegalStateException("the lease store is down")
            assertThrows<IllegalStateException> {
                AnalyticsCatalogConfiguration.acquireWatchLease(n1, backendsOf(failingLeases), watchGroup, ttl)
            }

            // Without a lease store of the catalog's there is no other node to know of.
            AnalyticsCatalogConfiguration.acquireWatchLease(n1, null, watchGroup, ttl).assert().isTrue()
            AnalyticsCatalogConfiguration.acquireWatchLease(n1, backendsOf(leases, "another"), watchGroup, ttl)
                .assert().isTrue()
            AnalyticsCatalogConfiguration.releaseWatchLease(n1, null, watchGroup)
        }

    @Test
    @OptIn(WowSpi::class)
    fun `both watchers should ask the warehouse nothing on a node that does not hold their lease`(): Unit = runBlocking {
        val leases = mockk<LeaseStore>()
        coEvery { leases.acquire(any(), any(), any(), any()) } returns null
        val node = provider(nodeOf("catalog", "n1"))
        val backends = provider(backendsOf(leases))
        // Neither client, catalog nor query API has an answer: any question fails the look.
        val catalog = mockk<WarehouseCatalog>()
        every { catalog.databases } returns listOf("db")
        val properties = AnalyticsCatalogProperties(trustedWriters = linkedMapOf("sink" to mutableListOf("shop")))

        configuration.catalogInserterWatcher(provider(mockk<Client>()), catalog, properties, node, backends)
            .also { it.look().assert().isEmpty() }
            .healthSnapshot().assert().isEqualTo(CatalogInserterWatcher.HealthSnapshot())
        val standbyWatcher = configuration.catalogWatcher(
            catalog,
            provider(mockk<CommandClient>()),
            properties,
            provider(mockk<NodeQueryApi>()),
            node,
            backends,
            TrustedWriters.NONE,
        )
        standbyWatcher.look().assert().isEqualTo(0)
        standbyWatcher.healthSnapshot().assert().isEqualTo(CatalogWatcher.HealthSnapshot(watching = false))
        val standbyHealth = AnalyticsCatalogConfiguration.catalogWatchHealth(
            standbyWatcher.healthSnapshot(),
            null,
        )
        standbyHealth.status.assert().isEqualTo(Status.UP)
        standbyHealth.details["watching"].assert().isEqualTo(false)
        standbyHealth.details.containsKey("lastSuccess").assert().isFalse()

        val watchLeaseGroup = LeaseGroup.of("catalog", AnalyticsCatalogConfiguration.WATCH_LEASE_GROUP)
        val insertersLeaseGroup = LeaseGroup.of("catalog", AnalyticsCatalogConfiguration.INSERTERS_LEASE_GROUP)
        coVerify(exactly = 1) { leases.acquire(watchLeaseGroup, 0, "n1", any()) }
        coVerify(exactly = 1) { leases.acquire(insertersLeaseGroup, 0, "n1", any()) }
    }

    @Test
    fun `the datasets should be published into the configured database and served with their metrics`() {
        configuration.datasetWarehouse(provider<Client>(null)).assert().isSameAs(DatasetWarehouse.NONE)
        configuration.datasetWarehouse(provider(mockk<Client>())).assert()
            .isInstanceOf(ClickHouseDatasetWarehouse::class.java)
        val properties = AnalyticsCatalogProperties()
        properties.datasets.database = "bi"
        properties.datasets.retention = Duration.ofDays(1)
        properties.requirePublicationApproval = true
        properties.requireSourceApproval = true
        val policy = configuration.datasetPolicy(properties)
        policy.database.assert().isEqualTo("bi")
        policy.approvePublications.assert().isTrue()
        policy.approveSources.assert().isTrue()
        val registry = SimpleMeterRegistry()
        val watcher = configuration.datasetPublicationWatcher(
            provider(mockk<NodeQueryApi>()),
            QueryDatasets(),
            properties,
            provider(registry),
            provider(mockk<ServiceNode>()),
        )
        registry.get("wow.analytics.catalog.datasets.sync.age").gauge().value().isNaN().assert().isTrue()
        registry.get("wow.analytics.catalog.datasets.publication.lag").gauge().value().assert().isEqualTo(0.0)
        registry.get("wow.analytics.catalog.datasets.refused").gauge().value().assert().isEqualTo(0.0)
        configuration.datasetPublicationsHealthIndicator(watcher).health(false)!!.status.assert()
            .isEqualTo(Status.OUT_OF_SERVICE)
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "analytics-catalog",
                    aggregates = listOf(AggregateManifest("dataset", state = StateManifest("#/\$defs/Dataset"))),
                ),
            ),
        )
        runBlocking {
            configuration.knownAggregates(provider(mockk<NodeQueryApi>()), provider(manifest))
                .taken("analytics-catalog", "dataset").assert().isTrue()
        }
        configuration.datasetPublicationWatcher(
            provider(mockk<NodeQueryApi>()),
            QueryDatasets(),
            properties,
            provider<io.micrometer.core.instrument.MeterRegistry>(null),
            provider(mockk<ServiceNode>()),
        ).synced.assert().isFalse()
    }

    @Test
    @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
    fun `the catalog's roles should decide only where CoSec does not authorize the commands, as its settings say`(): Unit = runBlocking {
        configuration.analyticsCatalogAuthorizer(provider<CoSecCommandAuthorizer>(null)).assert()
            .isInstanceOf(AnalyticsCatalogAuthorizer::class.java)
        // With CoSec authorizing them, its policies decide alone: the roles have no objection.
        configuration.analyticsCatalogAuthorizer(provider(mockk<CoSecCommandAuthorizer>())).assert()
            .isSameAs(CommandAuthorizer.ALLOW_ALL)
        // A console is told the same: it rules out by role only where the roles decide.
        suspend fun rolesDecide(cosec: CoSecCommandAuthorizer?) = configuration.catalogSettingsRoute(
            WarehouseCatalog.NONE,
            AnalyticsCatalogProperties(),
            provider(cosec),
        ).settings(mockk()).rolesDecide
        rolesDecide(null).assert().isTrue()
        rolesDecide(mockk()).assert().isFalse()
        configuration.trustedWriters(
            AnalyticsCatalogProperties(trustedWriters = mutableMapOf("w" to mutableListOf("c")))
        )
            .trusts("w", "c").assert().isTrue()
    }

    @Test
    fun `the watcher should go on after a failed look, and stop`() {
        var looks = 0
        val failing = object : WarehouseCatalog by WarehouseCatalog.NONE {
            override val databases: List<String> = listOf("db")

            override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> {
                looks++
                error("the warehouse is down")
            }
        }
        val watcher = CatalogWatcher(
            failing,
            { mockk<CommandClient>() },
            Duration.ofMillis(10),
            CatalogSources { _, _ -> emptySet() },
            testCatalogServerLaunch,
        )
        watcher.phase.assert().isEqualTo(org.springframework.context.SmartLifecycle.DEFAULT_PHASE)
        watcher.isRunning.assert().isFalse()
        watcher.start()
        eventually("two failed looks") { looks >= 2 }
        watcher.isRunning.assert().isTrue()
        watcher.stop()
        watcher.isRunning.assert().isFalse()
    }

    @Test
    fun `console view-store router should work with or without a ReactorResourceFactory bean`() {
        val lifecycle = configuration.analyticsCatalogRelayLifecycle()
        val factory = ReactorResourceFactory().apply {
            isUseGlobalResources = false
            afterPropertiesSet()
        }
        try {
            listOf(provider<ReactorResourceFactory>(null), provider(factory)).forEach { resourceFactory ->
                configuration.analyticsCatalogConsoleViewStoreRouter(
                    ConsoleProperties(),
                    resourceFactory,
                    StandardEnvironment(),
                    lifecycle,
                ).assert().isNotNull()
            }
        } finally {
            factory.destroy()
        }
    }

    private fun testCatalogWatcher(
        catalog: WarehouseCatalog = WarehouseCatalog.NONE,
        commands: () -> CommandClient = { mockk<CommandClient>() },
        interval: Duration = Duration.ofSeconds(1),
        clock: () -> Long = System::nanoTime,
        wallClock: Clock = Clock.systemUTC(),
    ): CatalogWatcher = CatalogWatcher(
        catalog = catalog,
        commands = commands,
        interval = interval,
        sources = CatalogSources { _, _ -> emptySet() },
        launch = testCatalogServerLaunch,
        clock = clock,
        wallClock = wallClock,
    )

    @Test
    fun `catalogWatch health indicator reports DEGRADED for failing databases and tables and recovers to UP`(): Unit =
        runBlocking {
            var nowNanos = 0L
            val fixedAt = Instant.parse("2026-12-25T14:00:00Z")
            var failDbA = true
            var failTables = false
            var rev = "1"
            val catalog = object : WarehouseCatalog by WarehouseCatalog.NONE {
                override val connection: String = "ch"
                override val databases: List<String> = listOf("db_a", "db_b")

                override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> = mapOf(
                    "db_a" to if (failDbA) {
                        DatabaseWatchSnapshot(emptyList(), emptyMap(), IllegalStateException("raw db_a secret message"))
                    } else {
                        DatabaseWatchSnapshot(
                            listOf("bad", "boom").map { WarehouseTableInfo(it, "u-$it-db_a", "MergeTree", rev) },
                            emptyMap(),
                        )
                    },
                    "db_b" to DatabaseWatchSnapshot(
                        listOf("bad", "boom").map { WarehouseTableInfo(it, "u-$it-db_b", "MergeTree", rev) },
                        emptyMap(),
                    ),
                )
            }
            val commands = answeringCommandClient { call ->
                val cmd = call.request.command as SyncSource
                val ref = AnalyticsCatalogContract.Source.ref(call.caller!!.tenantId, call.request.aggregateId!!)
                when {
                    failTables && cmd.database == "db_b" && cmd.table == "bad" ->
                        call.rejected("analytics.source.bad", ref = ref)
                    failTables && cmd.database == "db_b" && cmd.table == "boom" ->
                        throw IllegalStateException("raw table secret message")
                    else -> call.committed(ref = ref)
                }
            }
            val watcher = testCatalogWatcher(
                catalog = catalog,
                commands = { commands },
                clock = { nowNanos },
                wallClock = Clock.fixed(fixedAt, ZoneOffset.UTC),
            )
            val indicator = configuration.catalogWatchHealthIndicator(watcher, provider<CatalogInserterWatcher>(null))
            indicator.health(true)!!.status.assert().isEqualTo(Status.UP)

            assertThrows<IllegalStateException> { runBlocking { watcher.look() } }
            val dbFailed = indicator.health(true)!!
            dbFailed.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
            dbFailed.details["failingDatabases"].assert().isEqualTo(
                mapOf("db_a" to IllegalStateException::class.java.name),
            )
            dbFailed.details.toString().assert().doesNotContain("raw db_a secret message")
            dbFailed.details.containsKey("lastSuccess").assert().isFalse()

            failDbA = false
            failTables = true
            rev = "2"
            watcher.look()
            val tableFailed = indicator.health(true)!!
            tableFailed.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
            tableFailed.details["lastSuccess"].assert().isEqualTo(fixedAt.toString())
            tableFailed.details["failingTables"].assert().isEqualTo(
                mapOf("db_b.bad" to "analytics.source.bad", "db_b.boom" to IllegalStateException::class.java.name),
            )
            tableFailed.details.toString().assert().doesNotContain("raw table secret message")

            failTables = false
            nowNanos += Duration.ofSeconds(1).toNanos()
            watcher.look()
            val recovered = indicator.health(true)!!
            recovered.status.assert().isEqualTo(Status.UP)
            recovered.details["lastSuccess"].assert().isEqualTo(fixedAt.toString())
            recovered.details.containsKey("failingTables").assert().isFalse()
            recovered.details.containsKey("grantsReadable").assert().isFalse()
        }

    @Test
    fun `catalogWatch health indicator reports DEGRADED for unreadable grants or untrusted inserters and recovers to UP`(): Unit =
        runBlocking {
            val watcher = testCatalogWatcher()
            val cleanGrant =
                """{"user_name":"sink","role_name":null,"database":"db_a","table":null,"column":null,"is_partial_revoke":0}"""
            val rogueGrant =
                """{"user_name":"rogue","role_name":null,"database":"db_a","table":null,"column":null,"is_partial_revoke":0}"""
            var grantsFailure: Exception? = null
            var grantsBody = cleanGrant
            val clickHouse = mockk<Client> {
                every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                    val sql = firstArg<String>()
                    grantsFailure?.let { return@answers CompletableFuture.failedFuture(it) }
                    val body = when {
                        "system.grants" in sql -> grantsBody
                        "system.role_grants" in sql -> ""
                        else -> """{"database":"db_a"}"""
                    }
                    val response = mockk<QueryResponse>(relaxed = true)
                    every { response.inputStream } returns ByteArrayInputStream(body.toByteArray())
                    CompletableFuture.completedFuture(response)
                }
            }
            val inserterWatcher =
                CatalogInserterWatcher(clickHouse, listOf("db_a"), setOf("sink"), testCatalogServerLaunch)
            val indicator = configuration.catalogWatchHealthIndicator(watcher, provider(inserterWatcher))

            indicator.health(true)!!.let { health ->
                health.status.assert().isEqualTo(Status.UP)
                health.details.containsKey("grantsReadable").assert().isFalse()
            }

            grantsFailure = IllegalStateException(
                "secret grant failure",
                ServerException(497, "secret privilege msg", 403, "q"),
            )
            inserterWatcher.look()
            val unreadable = indicator.health(true)!!
            unreadable.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
            unreadable.details["grantsReadable"].assert().isEqualTo(false)
            unreadable.details["grantsError"].assert().isEqualTo("ACCESS_DENIED")
            unreadable.details.toString().assert().doesNotContain("secret grant failure")
            unreadable.details.toString().assert().doesNotContain("secret privilege msg")

            grantsFailure = null
            grantsBody = "$cleanGrant\n$rogueGrant"
            inserterWatcher.look()
            val untrusted = indicator.health(true)!!
            untrusted.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
            untrusted.details["grantsReadable"].assert().isEqualTo(true)
            untrusted.details.containsKey("grantsError").assert().isFalse()
            untrusted.details["untrustedInserterDatabases"].assert().isEqualTo(listOf("db_a"))

            grantsBody = cleanGrant
            inserterWatcher.look()
            val recovered = indicator.health(true)!!
            recovered.status.assert().isEqualTo(Status.UP)
            recovered.details["grantsReadable"].assert().isEqualTo(true)
            recovered.details.containsKey("untrustedInserterDatabases").assert().isFalse()
        }

    @Test
    fun `catalogWatch health indicator is absent when watch is disabled and present when enabled`() {
        startCatalog("wow.analytics.catalog.watch.enabled" to false).use { node ->
            node.context.containsBean("catalogWatcher").assert().isFalse()
            node.context.containsBean("catalogWatchHealthIndicator").assert().isFalse()
        }
        startCatalog("wow.analytics.catalog.watch.enabled" to true).use { node ->
            node.context.containsBean("catalogWatcher").assert().isTrue()
            node.context.containsBean("catalogWatchHealthIndicator").assert().isTrue()
        }
    }

    @Test
    fun `catalogInserters health indicator is present when ClickHouse endpoint is configured even if watch is disabled`() {
        startCatalog(
            "wow.analytics.catalog.watch.enabled" to false,
            "wow.clickhouse.endpoint" to "http://127.0.0.1:1",
        ).use { node ->
            node.context.containsBean("catalogWatcher").assert().isFalse()
            node.context.containsBean("catalogWatchHealthIndicator").assert().isFalse()
            node.context.containsBean("catalogInserterWatcher").assert().isTrue()
            node.context.containsBean("catalogInsertersHealthIndicator").assert().isTrue()
        }
    }

    @Test
    fun `catalogInserters health indicator is absent without a ClickHouse endpoint, as the watcher is`() {
        startCatalog("wow.analytics.catalog.watch.enabled" to false).use { node ->
            node.context.containsBean("catalogInserterWatcher").assert().isFalse()
            node.context.containsBean("catalogInsertersHealthIndicator").assert().isFalse()
        }
    }

    /** What a server answers of the insert grants: the rows of its tables, or a failure of all of them or of a probe. */
    private class InsertersServer {
        private val json = JsonMapper.builder().build()
        var databases = listOf("db_a")
        var accounts = listOf("sink")

        @Volatile
        var failure: Exception? = null
        var probeFailure: Exception? = null

        fun rows(sql: String): List<JsonNode> {
            failure?.let { throw it }
            return when {
                "EXISTS TABLE" in sql -> {
                    probeFailure?.let { throw it }
                    listOf("""{"result":0}""")
                }
                "system.grants" in sql -> accounts.map {
                    """{"user_name":"$it","role_name":null,"database":"db_a","table":null,"column":null,""" +
                        """"is_partial_revoke":0}"""
                }
                "system.role_grants" in sql -> emptyList()
                else -> databases.map { """{"database":"$it"}""" }
            }.map { json.readTree(it) }
        }
    }

    private fun insertersOf(server: InsertersServer, interval: Duration = Duration.ofMinutes(5)) =
        CatalogInserterWatcher(
            databases = listOf("db_a"),
            trusted = setOf("sink"),
            launch = testCatalogServerLaunch,
            interval = interval,
            metadataTtl = Duration.ZERO,
            readRows = { sql, _ -> server.rows(sql) },
        )

    @Test
    fun `catalogInserters health indicator reports DEGRADED for what the inserters' watcher finds and recovers to UP`():
        Unit = runBlocking {
        val server = InsertersServer()
        val watcher = insertersOf(server)
        val indicator = configuration.catalogInsertersHealthIndicator(watcher)
        suspend fun looked(): Health {
            watcher.look()
            return indicator.health(true)!!.also { it.details.toString().assert().doesNotContain("secret") }
        }
        // Nothing read yet, and then nobody but the Sink.
        indicator.health(true)!!.let {
            it.status.assert().isEqualTo(Status.UP)
            it.details.assert().isEmpty()
        }
        looked().status.assert().isEqualTo(Status.UP)

        val denied = ServerException(497, "secret privilege", 403, "q")
        server.failure = IllegalStateException("secret grants", denied)
        looked().let {
            it.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
            it.details.assert().isEqualTo(mapOf("grantsReadable" to false, "grantsError" to "ACCESS_DENIED"))
        }
        server.failure = null
        server.accounts = listOf("sink", "etl")
        looked().let {
            it.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
            it.details.assert()
                .isEqualTo(mapOf("grantsReadable" to true, "untrustedInserterDatabases" to listOf("db_a")))
        }
        server.accounts = listOf("sink")
        looked().status.assert().isEqualTo(Status.UP)

        // The table is not listed any more: a probe says whether it is hidden, or fails.
        server.databases = emptyList()
        server.probeFailure = denied
        looked().let {
            it.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
            it.details["hiddenCatalogDatabases"].assert().isEqualTo(listOf("db_a"))
        }
        server.probeFailure = IllegalStateException("secret probe")
        looked().let {
            it.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
            it.details["failingCatalogDatabases"].assert().isEqualTo(listOf("db_a"))
        }
        server.probeFailure = null
        looked().status.assert().isEqualTo(Status.UP)
    }

    @Test
    fun `catalogInserters health indicator reports a look cancelled by another as DEGRADED and recovers to UP`() {
        val server = InsertersServer().also { it.failure = CancellationException("secret cancel") }
        val watcher = insertersOf(server, Duration.ofMillis(10))
        val indicator = configuration.catalogInsertersHealthIndicator(watcher)
        watcher.start()
        try {
            eventually("catalogInserters reports the cancelled look", Duration.ofSeconds(2)) {
                indicator.health(true)!!.status == AnalyticsCatalogConfiguration.DEGRADED
            }
            indicator.health(true)!!.details.assert().isEqualTo(
                mapOf("grantsReadable" to false, "grantsError" to CancellationException::class.java.name),
            )
            server.failure = null
            eventually("catalogInserters recovers to UP", Duration.ofSeconds(2)) {
                indicator.health(true)!!.status == Status.UP
            }
        } finally {
            watcher.stop()
        }
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `datasetReferenceActions bean wires Observer beans so unreadable peer Manifests emit PEER_MANIFEST`(): Unit =
        runBlocking {
            val definition = DatasetDefinition(emptyList(), "i", emptyList())
            val artifact = DatasetArtifact(
                context = "shop",
                name = "invoices",
                version = 1,
                database = "wow_datasets",
                view = "ds_shop_invoices_v1",
                ddl = "",
                scope = DatasetScope(tenant = "tenant", owner = "owner_id"),
                fields = listOf(DatasetField("member", reference = DatasetReference("crm", "member"))),
                sources = emptyList(),
                sourceColumns = emptyList(),
            )
            val dataset = DatasetState().apply {
                onSourcing(DatasetDrafted("shop", "invoices", definition, emptyList()))
                onSourcing(DatasetPublished(artifact, definition))
            }
            val snapshots = mockk<SnapshotQueries<DatasetState>> {
                every { type } returns AnalyticsCatalogContract.Dataset.TYPE
                coEvery { state(any()) } returns mockk<Snapshot<DatasetState>> { every { state } returns dataset }
            }
            val queries = mockk<NodeQueryApi> {
                every { trusted().snapshots(DatasetState::class.java) } returns snapshots
            }
            val client = mockk<WowClient> {
                every { manifestPeers } returns setOf("crm")
                coEvery { manifestOf("crm", any()) } throws java.io.IOException("secret peer down")
            }
            val seen = mutableListOf<NodeStepFailed>()
            val observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    if (event is NodeStepFailed) seen += event
                }
            }
            val served = QueryDatasets(
                listOf(PublishedDatasetDescriptors.toQueryDataset(PublishedDatasetDescriptors.fromArtifact(artifact))),
            )
            val actions = configuration.datasetReferenceActions(
                mockk<ObjectProvider<NodeQueryApi>> { every { getObject() } returns queries },
                mockk<ObjectProvider<WowClient>> { every { getObject() } returns client },
                mockk<ObjectProvider<Observer>> { every { orderedStream() } returns java.util.stream.Stream.of(observer) },
                served = served,
                visibility = mockk<ObjectProvider<DatasetVisibility>> { every { ifAvailable } returns null },
                readers = mockk<ObjectProvider<ReadAuthorizer>> { every { orderedStream() } returns java.util.stream.Stream.empty() },
                policies = mockk<ObjectProvider<DatasetPolicyResolver>> {
                    every { orderedStream() } returns java.util.stream.Stream.empty()
                },
            )
            actions.actionsOf("shop.invoices", Caller.of(tenantId = "t1", subject = "mary"))!!
                .fields.single().commands.assert().isEmpty()
            seen.assert().containsExactly(
                NodeStepFailed(NodeStepFailed.Step.PEER_MANIFEST, "crm", java.io.IOException::class.java.name),
            )
        }
}
