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

@file:OptIn(InternalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableInfo
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.test.answeringCommandClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor

/** Worker-liveness, IO-dispatcher, fatal-propagation, and start idempotency tests for the catalog server loops. */
class CatalogWorkerLoopsTest {
    private fun startQuietCatalog(): CatalogNode = startCatalog(
        "wow.analytics.catalog.watch.enabled" to false,
    )

    private suspend fun awaitLivenessDown(health: NodeHealth) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (health.liveness().status == HealthStatus.UP && System.currentTimeMillis() < deadline) {
            delay(10)
        }
    }

    @Test
    fun `CatalogWatcher round runs on Dispatchers IO and a LinkageError marks liveness DOWN naming the loop`(): Unit =
        runBlocking {
            startQuietCatalog().use { catalogNode ->
                val node = catalogNode.context.getBean(ServiceNode::class.java)
                val health = catalogNode.context.getBean(NodeHealth::class.java)
                val dispatcher = AtomicReference<ContinuationInterceptor?>()
                val warehouse = object : WarehouseCatalog by WarehouseCatalog.NONE {
                    override val databases: List<String> = listOf("db")

                    override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> {
                        dispatcher.set(currentCoroutineContext()[ContinuationInterceptor])
                        throw LinkageError("catalog watcher linkage")
                    }
                }
                val watcher = CatalogWatcher(
                    catalog = warehouse,
                    commands = { mockk<CommandClient>() },
                    interval = Duration.ofMillis(10),
                    sources = CatalogSources { _, _ -> emptySet() },
                    launch = node::launchWorker,
                )
                watcher.start()
                try {
                    awaitLivenessDown(health)
                    dispatcher.get().assert().isEqualTo(Dispatchers.IO)
                    val liveness = health.liveness()
                    liveness.status.assert().isEqualTo(HealthStatus.DOWN)
                    @Suppress("UNCHECKED_CAST")
                    val ended = liveness.details["ended"] as Map<String, Any?>
                    ended["loop"].assert().isEqualTo(CatalogWatcher.WORKER)
                    ended["error"].assert().isEqualTo(LinkageError::class.java.name)
                } finally {
                    watcher.stop()
                }
            }
        }

    @Test
    fun `CatalogInserterWatcher round runs off Default dispatcher and a LinkageError marks liveness DOWN naming the loop`(): Unit =
        runBlocking {
            startQuietCatalog().use { catalogNode ->
                val node = catalogNode.context.getBean(ServiceNode::class.java)
                val health = catalogNode.context.getBean(NodeHealth::class.java)
                val ranOnVirtualThread = AtomicBoolean(false)
                val client = mockk<Client> {
                    every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                        ranOnVirtualThread.set(Thread.currentThread().isVirtual)
                        throw LinkageError("catalog inserter linkage")
                    }
                }
                val watcher = CatalogInserterWatcher(
                    client = client,
                    databases = listOf("db"),
                    trusted = setOf("sink"),
                    launch = node::launchWorker,
                    interval = Duration.ofMillis(10),
                )
                watcher.start()
                try {
                    awaitLivenessDown(health)
                    ranOnVirtualThread.get().assert().isTrue()
                    val liveness = health.liveness()
                    liveness.status.assert().isEqualTo(HealthStatus.DOWN)
                    @Suppress("UNCHECKED_CAST")
                    val ended = liveness.details["ended"] as Map<String, Any?>
                    ended["loop"].assert().isEqualTo(CatalogInserterWatcher.WORKER)
                    ended["error"].assert().isEqualTo(LinkageError::class.java.name)
                } finally {
                    watcher.stop()
                }
            }
        }

    @Test
    fun `DatasetPublicationWatcher round runs on Dispatchers IO and a LinkageError marks liveness DOWN naming the loop`(): Unit =
        runBlocking {
            startQuietCatalog().use { catalogNode ->
                val node = catalogNode.context.getBean(ServiceNode::class.java)
                val health = catalogNode.context.getBean(NodeHealth::class.java)
                val dispatcher = AtomicReference<ContinuationInterceptor?>()
                val api = mockk<NodeQueryApi> {
                    every { trusted().unbounded().snapshots(DatasetState::class.java).list(any()) } answers {
                        flow {
                            dispatcher.set(currentCoroutineContext()[ContinuationInterceptor])
                            throw LinkageError("dataset publication linkage")
                        }
                    }
                }
                val watcher = DatasetPublicationWatcher(
                    queries = { api },
                    datasets = QueryDatasets(),
                    interval = Duration.ofMillis(10),
                    reconcileInterval = Duration.ofMinutes(5),
                    launch = node::launchWorker,
                )
                watcher.start()
                try {
                    awaitLivenessDown(health)
                    dispatcher.get().assert().isEqualTo(Dispatchers.IO)
                    val liveness = health.liveness()
                    liveness.status.assert().isEqualTo(HealthStatus.DOWN)
                    @Suppress("UNCHECKED_CAST")
                    val ended = liveness.details["ended"] as Map<String, Any?>
                    ended["loop"].assert().isEqualTo(DatasetPublicationWatcher.WORKER)
                    ended["error"].assert().isEqualTo(LinkageError::class.java.name)
                } finally {
                    watcher.stop()
                }
            }
        }

    @Test
    fun `calling start twice on each catalog server watcher is idempotent`() {
        assertIdempotentStart { launch ->
            CatalogWatcher(
                WarehouseCatalog.NONE,
                { mockk<CommandClient>() },
                Duration.ofSeconds(30),
                CatalogSources { _, _ -> emptySet() },
                launch,
            )
        }
        assertIdempotentStart { launch ->
            CatalogInserterWatcher(mockk<Client>(), emptyList(), emptySet(), launch, Duration.ofSeconds(30))
        }
        assertIdempotentStart { launch ->
            val api = mockk<NodeQueryApi> {
                every { trusted().unbounded().snapshots(DatasetState::class.java).list(any()) } returns flow {}
            }
            DatasetPublicationWatcher({ api }, QueryDatasets(), Duration.ofSeconds(30), Duration.ofMinutes(5), launch)
        }
    }

    private fun assertIdempotentStart(
        build: (launch: (String, suspend () -> Boolean) -> kotlinx.coroutines.Job) ->
        org.springframework.context.SmartLifecycle,
    ) {
        val launches = AtomicInteger(0)
        val lifecycle = build { name, round ->
            launches.incrementAndGet()
            testCatalogServerLaunch(name, round)
        }
        lifecycle.start()
        lifecycle.start()
        try {
            launches.get().assert().isEqualTo(1)
        } finally {
            lifecycle.stop()
        }
    }

    @Test
    fun `wrapped fatal JVM errors escape CatalogWatcher look`(): Unit = runBlocking {
        val oomSnapshot = object : WarehouseCatalog by WarehouseCatalog.NONE {
            override val databases: List<String> = listOf("db")
            override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> =
                throw IOException("wrapped", OutOfMemoryError("watch-snap-oom"))
        }
        assertThrows<OutOfMemoryError> {
            CatalogWatcher(
                oomSnapshot,
                { mockk<CommandClient>() },
                Duration.ofSeconds(1),
                CatalogSources { _, _ -> emptySet() },
                testCatalogServerLaunch,
            ).look()
        }.message.assert().isEqualTo("watch-snap-oom")

        val oomDbSnapshot = object : WarehouseCatalog by WarehouseCatalog.NONE {
            override val databases: List<String> = listOf("db")
            override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> = mapOf(
                "db" to DatabaseWatchSnapshot(
                    emptyList(),
                    emptyMap(),
                    IOException("wrapped", OutOfMemoryError("watch-db-oom")),
                ),
            )
        }
        assertThrows<OutOfMemoryError> {
            CatalogWatcher(
                oomDbSnapshot,
                { mockk<CommandClient>() },
                Duration.ofSeconds(1),
                CatalogSources { _, _ -> emptySet() },
                testCatalogServerLaunch,
            ).look()
        }.message.assert().isEqualTo("watch-db-oom")

        val oneTable = object : WarehouseCatalog by WarehouseCatalog.NONE {
            override val connection: String = "ch"
            override val databases: List<String> = listOf("db")
            override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> = mapOf(
                "db" to DatabaseWatchSnapshot(
                    listOf(WarehouseTableInfo("orders", "u-1", "MergeTree", "0")),
                    emptyMap(),
                ),
            )
        }
        assertThrows<OutOfMemoryError> {
            CatalogWatcher(
                oneTable,
                { mockk<CommandClient>() },
                Duration.ofSeconds(1),
                CatalogSources { _, _ -> throw IOException("wrapped", OutOfMemoryError("watch-sources-oom")) },
                testCatalogServerLaunch,
            ).look()
        }.message.assert().isEqualTo("watch-sources-oom")

        val oomCommands = answeringCommandClient {
            throw IOException("wrapped", OutOfMemoryError("watch-cmd-oom"))
        }
        assertThrows<OutOfMemoryError> {
            CatalogWatcher(
                oneTable,
                { oomCommands },
                Duration.ofSeconds(1),
                CatalogSources { _, _ -> emptySet() },
                testCatalogServerLaunch,
            ).look()
        }.message.assert().isEqualTo("watch-cmd-oom")
    }

    @Test
    fun `wrapped fatal JVM errors escape CatalogInserterWatcher look`(): Unit = runBlocking {
        val oomGrantsClient = mockk<Client> {
            every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns
                CompletableFuture.failedFuture(IOException("wrapped", OutOfMemoryError("inserter-look-oom")))
        }
        assertThrows<OutOfMemoryError> {
            CatalogInserterWatcher(
                oomGrantsClient,
                listOf("db"),
                setOf("sink"),
                testCatalogServerLaunch,
            ).look()
        }.message.assert().isEqualTo("inserter-look-oom")

        val oomProbeClient = mockk<Client> {
            every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                if ("EXISTS TABLE" in sql) {
                    CompletableFuture.failedFuture(IOException("wrapped", OutOfMemoryError("inserter-probe-oom")))
                } else {
                    val response = mockk<QueryResponse>(relaxed = true)
                    every { response.inputStream } returns ByteArrayInputStream(ByteArray(0))
                    CompletableFuture.completedFuture(response)
                }
            }
        }
        assertThrows<OutOfMemoryError> {
            CatalogInserterWatcher(
                oomProbeClient,
                listOf("db"),
                setOf("sink"),
                testCatalogServerLaunch,
            ).look()
        }.message.assert().isEqualTo("inserter-probe-oom")
    }

    @Test
    fun `wrapped fatal JVM error escapes DatasetPublicationWatcher background sync to mark liveness DOWN`(): Unit =
        runBlocking {
            startQuietCatalog().use { catalogNode ->
                val node = catalogNode.context.getBean(ServiceNode::class.java)
                val health = catalogNode.context.getBean(NodeHealth::class.java)
                val failingApi = mockk<NodeQueryApi> {
                    every { trusted().unbounded().snapshots(DatasetState::class.java).list(any()) } throws
                        IOException("wrapped", OutOfMemoryError("pub-sync-oom"))
                }
                val watcher = DatasetPublicationWatcher(
                    queries = { failingApi },
                    datasets = QueryDatasets(),
                    interval = Duration.ofMillis(10),
                    reconcileInterval = Duration.ofMinutes(5),
                    launch = node::launchWorker,
                )
                watcher.start()
                try {
                    awaitLivenessDown(health)
                    health.liveness().status.assert().isEqualTo(HealthStatus.DOWN)
                } finally {
                    watcher.stop()
                }
            }
        }

    @Test
    fun `AnalyticsCatalogConfiguration wires catalogInserterWatcher onto ServiceNode launchWorker`(): Unit =
        runBlocking {
            startQuietCatalog().use { catalogNode ->
                val node = catalogNode.context.getBean(ServiceNode::class.java)
                val health = catalogNode.context.getBean(NodeHealth::class.java)
                val client = mockk<Client> {
                    every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } throws
                        LinkageError("config-inserter-linkage")
                }
                val catalog = object : WarehouseCatalog by WarehouseCatalog.NONE {
                    override val databases: List<String> = listOf("db")
                }
                val properties = AnalyticsCatalogProperties(
                    trustedWriters = linkedMapOf("sink" to mutableListOf("shop")),
                )
                val watcher = AnalyticsCatalogConfiguration().catalogInserterWatcher(
                    providerOf(client),
                    catalog,
                    properties,
                    providerOf(node),
                )
                watcher.start()
                try {
                    awaitLivenessDown(health)
                    val liveness = health.liveness()
                    liveness.status.assert().isEqualTo(HealthStatus.DOWN)
                    @Suppress("UNCHECKED_CAST")
                    val ended = liveness.details["ended"] as Map<String, Any?>
                    ended["loop"].assert().isEqualTo(CatalogInserterWatcher.WORKER)
                    ended["error"].assert().isEqualTo(LinkageError::class.java.name)
                } finally {
                    watcher.stop()
                }
            }
        }

    private fun <T : Any> providerOf(value: T): org.springframework.beans.factory.ObjectProvider<T> = mockk {
        every { getObject() } returns value
        every { ifAvailable } returns value
        every { ifUnique } returns value
    }
}
