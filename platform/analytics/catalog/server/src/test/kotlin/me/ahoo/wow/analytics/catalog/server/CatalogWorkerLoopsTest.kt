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

@file:OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableInfo
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.test.answeringCommandClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration.Companion.seconds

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
    fun `CatalogInserterWatcher round runs on Dispatchers IO and a LinkageError marks liveness DOWN naming the loop`(): Unit =
        runBlocking {
            startQuietCatalog().use { catalogNode ->
                val node = catalogNode.context.getBean(ServiceNode::class.java)
                val health = catalogNode.context.getBean(NodeHealth::class.java)
                val dispatcher = AtomicReference<ContinuationInterceptor?>()
                val watcher = CatalogInserterWatcher(
                    databases = listOf("db"),
                    trusted = setOf("sink"),
                    launch = node::launchWorker,
                    interval = Duration.ofMillis(10),
                    readRows = { _, _ ->
                        dispatcher.set(currentCoroutineContext()[ContinuationInterceptor])
                        throw LinkageError("catalog inserter linkage")
                    },
                )
                watcher.start()
                try {
                    awaitLivenessDown(health)
                    dispatcher.get().assert().isEqualTo(Dispatchers.IO)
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
                    every { trusted().unbounded().observing(any()).snapshots(DatasetState::class.java).list(any()) } answers {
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
                every { trusted().unbounded().observing(any()).snapshots(DatasetState::class.java).list(any()) } returns flow {}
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
                    every { trusted().unbounded().observing(any()).snapshots(DatasetState::class.java).list(any()) } throws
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
                    // The node's own lease store: alone in its service, it owns the partition whose owner checks.
                    providerOf(catalogNode.context.getBean(HostBackends::class.java)),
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

    @Test
    fun `blocking ClickHouse query in CatalogWatcher interrupts promptly when watcher and node stop`(): Unit =
        runBlocking {
            val entered = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            val blockingClient = mockk<Client> {
                every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                    entered.countDown()
                    try {
                        CountDownLatch(1).await()
                    } catch (e: InterruptedException) {
                        interrupted.countDown()
                        throw e
                    }
                    CompletableFuture()
                }
            }
            val catalogNode = startQuietCatalog()
            val node = catalogNode.context.getBean(ServiceNode::class.java)
            val watcher = CatalogWatcher(
                catalog = ClickHouseWarehouseCatalog(blockingClient, "ch", listOf("db")),
                commands = { mockk<CommandClient>() },
                interval = Duration.ofSeconds(30),
                sources = CatalogSources { _, _ -> emptySet() },
                launch = node::launchWorker,
            )
            watcher.start()
            entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            withTimeout(5.seconds) {
                watcher.stop()
                catalogNode.close()
            }
            interrupted.await(2, TimeUnit.SECONDS).assert().isTrue()
        }

    @Test
    fun `blocking ClickHouse query in CatalogInserterWatcher interrupts promptly when watcher and node stop`(): Unit =
        runBlocking {
            val entered = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            val blockingClient = mockk<Client> {
                every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                    entered.countDown()
                    try {
                        CountDownLatch(1).await()
                    } catch (e: InterruptedException) {
                        interrupted.countDown()
                        throw e
                    }
                    CompletableFuture()
                }
            }
            val catalogNode = startQuietCatalog()
            val node = catalogNode.context.getBean(ServiceNode::class.java)
            val watcher = CatalogInserterWatcher(
                client = blockingClient,
                databases = listOf("db"),
                trusted = setOf("sink"),
                launch = node::launchWorker,
                interval = Duration.ofSeconds(30),
            )
            watcher.start()
            entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            withTimeout(5.seconds) {
                watcher.stop()
                catalogNode.close()
            }
            interrupted.await(2, TimeUnit.SECONDS).assert().isTrue()
        }

    @Test
    fun `wrapped fatal JVM error escapes ClickHouseWarehouseCatalog batched watch scan without falling back`(): Unit =
        runBlocking {
            val calls = AtomicInteger(0)
            val client = mockk<Client> {
                every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                    calls.incrementAndGet()
                    CompletableFuture.failedFuture(IOException("wrapped", OutOfMemoryError("scan-watch-oom")))
                }
            }
            val warehouse = ClickHouseWarehouseCatalog(client, "ch", listOf("db1", "db2"))
            assertThrows<OutOfMemoryError> {
                warehouse.watchSnapshot()
            }.message.assert().isEqualTo("scan-watch-oom")
            calls.get().assert().isEqualTo(1)
        }

    @Test
    fun `readJsonRows stops on mid-stream interruption and unwraps CompletionException`(): Unit = runBlocking {
        val interruptingBody = object : java.io.InputStream() {
            private val bytes = """{"database":"a"}""" + "\n" + """{"database":"b"}""" + "\n"
            private var pos = 0

            override fun read(): Int {
                if (pos >= bytes.length) return -1
                if (pos == bytes.indexOf('\n') + 1) {
                    Thread.currentThread().interrupt()
                }
                return bytes[pos++].code
            }
        }
        val interruptingClient = mockk<Client> {
            every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns
                CompletableFuture.completedFuture(
                    mockk<QueryResponse>(relaxed = true) {
                        every { inputStream } returns interruptingBody
                    },
                )
        }
        assertThrows<CancellationException> {
            ClickHouseDatasetWarehouse.readJsonRows(interruptingClient, "SELECT 1", emptyMap())
        }

        val wrappedClient = mockk<Client> {
            every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns
                CompletableFuture.failedFuture(
                    java.util.concurrent.CompletionException(IllegalStateException("unwrapped-boom")),
                )
        }
        assertThrows<IllegalStateException> {
            ClickHouseDatasetWarehouse.readJsonRows(wrappedClient, "SELECT 1", emptyMap())
        }.message.assert().isEqualTo("unwrapped-boom")
    }

    @Test
    fun `foreign CancellationException in each catalog server loop retries without marking liveness DOWN`(): Unit =
        runBlocking {
            startQuietCatalog().use { catalogNode ->
                val node = catalogNode.context.getBean(ServiceNode::class.java)
                val health = catalogNode.context.getBean(NodeHealth::class.java)
                val attempts = List(3) { AtomicInteger(0) }
                val loops = listOf(
                    CatalogWatcher(
                        object : WarehouseCatalog by WarehouseCatalog.NONE {
                            override val databases: List<String> = listOf("db")
                            override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> {
                                if (attempts[0].incrementAndGet() == 1) throw CancellationException("foreign")
                                return emptyMap()
                            }
                        },
                        { mockk<CommandClient>() },
                        Duration.ofMillis(10),
                        CatalogSources { _, _ -> emptySet() },
                        node::launchWorker,
                    ),
                    CatalogInserterWatcher(
                        listOf("db"),
                        setOf("sink"),
                        node::launchWorker,
                        Duration.ofMillis(10),
                    ) { _, _ ->
                        if (attempts[1].incrementAndGet() == 1) throw CancellationException("foreign")
                        emptyList()
                    },
                    DatasetPublicationWatcher(
                        {
                            mockk<NodeQueryApi> {
                                every { trusted().unbounded().observing(any()).snapshots(DatasetState::class.java).list(any()) } answers {
                                    flow {
                                        if (attempts[2].incrementAndGet() == 1) throw CancellationException("foreign")
                                    }
                                }
                            }
                        },
                        QueryDatasets(),
                        Duration.ofMillis(10),
                        Duration.ofMinutes(5),
                        node::launchWorker,
                    ),
                )
                loops.forEach { it.start() }
                try {
                    val deadline = System.currentTimeMillis() + 5_000L
                    while (attempts.any { it.get() < 2 } && System.currentTimeMillis() < deadline) {
                        delay(10)
                    }
                    attempts.forEach { it.get().assert().isGreaterThanOrEqualTo(2) }
                    health.liveness().status.assert().isEqualTo(HealthStatus.UP)
                } finally {
                    loops.forEach { it.stop() }
                }
            }
        }

    @Test
    fun `foreign CancellationException in DatasetUpgradeRecompiler retries without marking liveness DOWN`(): Unit =
        runBlocking {
            startQuietCatalog().use { catalogNode ->
                val node = catalogNode.context.getBean(ServiceNode::class.java)
                val health = catalogNode.context.getBean(NodeHealth::class.java)
                val listingAttempts = AtomicInteger(0)
                val commandAttempts = AtomicInteger(0)
                val loops = listOf(
                    DatasetUpgradeRecompiler(
                        PublishedDatasets {
                            if (listingAttempts.incrementAndGet() == 1) throw CancellationException("foreign listing")
                            emptySet()
                        },
                        { answeringCommandClient { it.committed() } },
                        node::launchWorker,
                        retry = Duration.ofMillis(10),
                        settle = Duration.ofMinutes(5),
                    ),
                    DatasetUpgradeRecompiler(
                        PublishedDatasets { setOf("shop.orders") },
                        {
                            answeringCommandClient {
                                if (commandAttempts.incrementAndGet() == 1) throw CancellationException("foreign cmd")
                                it.committed()
                            }
                        },
                        node::launchWorker,
                        retry = Duration.ofMillis(10),
                        settle = Duration.ofMinutes(5),
                    ),
                )
                loops.forEach { it.start() }
                try {
                    val deadline = System.currentTimeMillis() + 5_000L
                    while ((listingAttempts.get() < 2 || commandAttempts.get() < 2) &&
                        System.currentTimeMillis() < deadline
                    ) {
                        delay(10)
                    }
                    listingAttempts.get().assert().isGreaterThanOrEqualTo(2)
                    commandAttempts.get().assert().isGreaterThanOrEqualTo(2)
                    health.liveness().status.assert().isEqualTo(HealthStatus.UP)
                } finally {
                    loops.forEach { it.stop() }
                }
            }
        }
}
