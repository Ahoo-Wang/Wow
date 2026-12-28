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

package me.ahoo.wow.analytics.catalog.client

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.spi.config.WowConfigurationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.health.contributor.Status
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Contract tests for [DatasetCatalogSubscriber]:
 * initial sync, incremental `since`, polling without `If-None-Match` or SSE, `RETIRED` removal, atomic LKG disk cache
 * and cold-start fallback with `degraded=catalog-unreachable`, plus all 3 [DatasetPrecedence] modes.
 */
class DatasetCatalogSubscriberTest {
    private fun fileDataset(name: String, title: String = "From File"): QueryDataset =
        QueryDataset.of(DatasetName.of("shop", name)) {
            tenant("tenant_id")
            title(title)
            field("tenant_id") {}
        }

    @Test
    fun `subscriber should poll without If-None-Match or SSE, ignore equal descriptors, and serve LKG on outage`(
        @TempDir tempDir: Path,
    ) {
        val responseBody = AtomicReference(feedJson(1000L, datasetsJson = descriptorJson("orders", 1)))
        val seenRequests = mutableListOf<SeenFeedRequest>()
        withCatalogServer(responseBody, seenRequests) { port ->
            val options = testOptions(port, tempDir.resolve("catalog-lkg.json"))
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch)
            subscriber.sync().assert().isEqualTo(1)
            subscriber.synced.assert().isTrue()
            subscriber.degraded.assert().isNull()

            val served = datasets[DatasetName.of("shop", "orders")]!!
            served.title.assert().isEqualTo("Orders v1")
            served.backend.assert().isEqualTo("clickhouse")
            served.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_orders_v1")
            served.lineage.assert().isEqualTo(QueryDatasetLineage.DECLARED)
            served.declaration.fields.getValue(QueryField("phone")).maskRule.toString().assert().contains("DISPLAY")

            // Second poll sends since=1000 without If-None-Match; equal descriptor produces zero changes.
            subscriber.sync().assert().isEqualTo(0)
            seenRequests.all { it.path == "/analytics-catalog/publications" }.assert().isTrue()
            seenRequests.all { it.ifNoneMatch == null }.assert().isTrue()
            seenRequests.last().query.assert().contains(
                "since=1000",
                "app=eshop-web",
                "contexts=ordering",
                "tags=retail",
            )

            // Cold-start with unreachable catalog loads LKG snapshot and surfaces degraded=catalog-unreachable.
            val coldDatasets = QueryDatasets()
            val coldSubscriber = DatasetCatalogSubscriber(
                coldDatasets,
                options,
                launch = testCatalogLaunch,
                client = CatalogFeedClient { throw IOException("catalog down") },
            )
            coldSubscriber.initialSync()
            coldSubscriber.servingLkg.assert().isTrue()
            coldSubscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
            coldDatasets[DatasetName.of("shop", "orders")]!!.title.assert().isEqualTo("Orders v1")
        }
    }

    @Test
    fun `subscriber should apply incremental updates and RETIRED tombstones`(
        @TempDir tempDir: Path,
    ) {
        val responseBody = AtomicReference(feedJson(1000L, datasetsJson = descriptorJson("orders", 1)))
        withCatalogServer(responseBody) { port ->
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(
                datasets,
                testOptions(port, tempDir.resolve("lkg.json")),
                launch = testCatalogLaunch,
            )
            subscriber.sync().assert().isEqualTo(1)

            // Incremental update to v2.
            responseBody.set(feedJson(2000L, incremental = true, datasetsJson = descriptorJson("orders", 2)))
            subscriber.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")]!!.title.assert().isEqualTo("Orders v2")

            // A change the feed answers again, beside another or alone, is none (#9857).
            responseBody.set(
                feedJson(
                    2000L,
                    incremental = true,
                    datasetsJson = descriptorJson("orders", 2) + "," + descriptorJson("items", 1),
                ),
            )
            subscriber.sync().assert().isEqualTo(1)
            subscriber.sync().assert().isEqualTo(0)

            // Incremental RETIRED tombstone removes the dataset from QueryDatasets.
            val retiredJson = descriptorJson("orders", 2, status = "RETIRED")
            responseBody.set(feedJson(3000L, incremental = true, datasetsJson = retiredJson))
            subscriber.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")].assert().isNull()
        }
    }

    @Test
    fun `subscriber should enforce FILE_FIRST, CATALOG_FIRST, and REJECT_CONFLICT precedence modes`(): Unit = runBlocking {
        val feed = PublicationFeed(
            channel = "stable",
            cursor = 1000L,
            incremental = false,
            datasets = listOf(
                Publication(
                    name = "shop.orders",
                    context = "shop",
                    dataset = "orders",
                    title = "From Catalog",
                    schema = PublicationSchema(
                        mapOf(
                            "tenant_id" to PublicationField(kind = "scalar", types = listOf("string")),
                        ),
                    ),
                    scope = PublicationScope(tenant = "tenant_id"),
                    storage = PublicationStorage(
                        backend = "clickhouse",
                        table = "wow_datasets.ds_orders_v1",
                    ),
                    catalogVersion = 1,
                    channel = "stable",
                    status = "PUBLISHED",
                ),
            ),
        )
        val fakeClient = CatalogFeedClient { CatalogFeedReading.Read(feed) }
        fun sub(datasets: QueryDatasets, mode: DatasetPrecedence) = DatasetCatalogSubscriber(
            datasets,
            DatasetCatalogOptions(endpoint = "http://catalog", precedence = mode),
            launch = testCatalogLaunch,
            client = fakeClient,
        )

        // FILE_FIRST: file dataset wins, catalog publication is skipped cleanly.
        val fileFirstDatasets = QueryDatasets(listOf(fileDataset("orders", "From File")))
        val fileFirst = sub(fileFirstDatasets, DatasetPrecedence.FILE_FIRST)
        fileFirst.sync().assert().isEqualTo(0)
        // A standing skip, seen again at the next sync.
        fileFirst.sync().assert().isEqualTo(0)
        fileFirstDatasets[DatasetName.of("shop", "orders")]!!.title.assert().isEqualTo("From File")

        // CATALOG_FIRST: catalog dataset replaces file dataset.
        val catalogFirstDatasets = QueryDatasets(listOf(fileDataset("orders", "From File")))
        val catalogFirst = sub(catalogFirstDatasets, DatasetPrecedence.CATALOG_FIRST)
        catalogFirst.sync().assert().isEqualTo(1)
        catalogFirstDatasets[DatasetName.of("shop", "orders")]!!.title.assert().isEqualTo("From Catalog")

        // REJECT_CONFLICT: conflict is rejected and file dataset remains untouched.
        val rejectDatasets = QueryDatasets(listOf(fileDataset("orders", "From File")))
        val reject = sub(rejectDatasets, DatasetPrecedence.REJECT_CONFLICT)
        // The refusal is the sync's outcome: listed, not thrown.
        reject.sync().assert().isEqualTo(0)
        reject.sync().assert().isEqualTo(0)
        reject.synced.assert().isTrue()
        rejectDatasets[DatasetName.of("shop", "orders")]!!.title.assert().isEqualTo("From File")
        reject.refused.keys.assert().containsExactly(DatasetName.of("shop", "orders"))
    }

    @Test
    fun `health indicator should reflect pending, UP, DEGRADED with LKG, and DOWN states and ignore corrupt LKG`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val lkgPath = tempDir.resolve("corrupt-lkg.json")
        val corruptOptions = DatasetCatalogOptions(endpoint = "http://127.0.0.1:1", lkgPath = lkgPath)
        Files.writeString(DatasetCatalogLkgStore.pathFor(lkgPath, corruptOptions), "{not-valid-json")
        val datasets = QueryDatasets()
        val subscriber = DatasetCatalogSubscriber(datasets, corruptOptions, launch = testCatalogLaunch)
        datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.OUT_OF_SERVICE)

        // Unreachable + corrupt LKG -> DOWN with degraded=catalog-unreachable.
        subscriber.initialSync()
        val down = datasetCatalogHealth(subscriber)
        down.status.assert().isEqualTo(Status.DOWN)
        down.details["degraded"].assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
        down.details["servingLkg"].assert().isEqualTo(false)

        // Valid LKG + unreachable -> DEGRADED with degraded=catalog-unreachable and servingLkg=true.
        val validLkg = tempDir.resolve("valid-lkg.json")
        val validOptions = DatasetCatalogOptions(endpoint = "http://127.0.0.1:1", lkgPath = validLkg)
        DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(validLkg, validOptions)).save(
            LkgSnapshot(
                channel = "stable",
                cursor = 500L,
                savedAt = 500L,
                datasets = listOf(
                    Publication(
                        name = "shop.cached",
                        context = "shop",
                        dataset = "cached",
                        title = "Cached",
                        schema = PublicationSchema(
                            mapOf(
                                "tenant_id" to PublicationField(
                                    kind = "scalar",
                                    types = listOf("string"),
                                ),
                            ),
                        ),
                        scope = PublicationScope(tenant = "tenant_id"),
                        storage = PublicationStorage(
                            backend = "clickhouse",
                            table = "wow_datasets.ds_cached_v1",
                        ),
                        catalogVersion = 1,
                        channel = "stable",
                        status = "PUBLISHED",
                    ),
                ),
            ),
        )
        val lkgSubscriber = DatasetCatalogSubscriber(QueryDatasets(), validOptions, launch = testCatalogLaunch)
        lkgSubscriber.initialSync()
        val degraded = datasetCatalogHealth(lkgSubscriber)
        degraded.status.assert().isEqualTo(Status("DEGRADED"))
        degraded.details["degraded"].assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
        degraded.details["servingLkg"].assert().isEqualTo(true)
        degraded.details["savedAt"].assert().isEqualTo(500L)
        degraded.details["datasets"].assert().isEqualTo(1)
    }

    private fun simpleDescriptor(dataset: String, status: String = "PUBLISHED"): Publication =
        Publication(
            name = "shop.$dataset",
            context = "shop",
            dataset = dataset,
            schema = PublicationSchema(
                mapOf("tenant_id" to PublicationField(kind = "scalar", types = listOf("string"))),
            ),
            scope = PublicationScope(tenant = "tenant_id"),
            status = status,
        )

    @Test
    fun `a first feed holding a conflict under reject-conflict syncs, saves its snapshot, lists the refusal (#9804)`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val feed = PublicationFeed(
            channel = "stable",
            cursor = 10L,
            datasets = listOf(simpleDescriptor("orders"), simpleDescriptor("items")),
        )
        val fetched = java.util.concurrent.CopyOnWriteArrayList<Long?>()
        val lkg = tempDir.resolve("catalog-lkg.json")
        val options = DatasetCatalogOptions(
            endpoint = "http://catalog",
            precedence = DatasetPrecedence.REJECT_CONFLICT,
            lkgPath = lkg,
        )
        val datasets = QueryDatasets(listOf(fileDataset("orders")))
        val subscriber = DatasetCatalogSubscriber(
            datasets,
            options,
            launch = testCatalogLaunch,
            client = CatalogFeedClient { since ->
                fetched += since
                CatalogFeedReading.Read(
                    PublicationFeed(
                        channel = feed.channel,
                        cursor = feed.cursor,
                        incremental = since != null,
                        datasets = if (since == null) feed.datasets else emptyList(),
                    ),
                )
            },
        )
        subscriber.initialSync()
        subscriber.synced.assert().isTrue()
        datasets[DatasetName.of("shop", "items")].assert().isNotNull()
        datasets[DatasetName.of("shop", "orders")]!!.title.assert().isEqualTo("From File")
        subscriber.refused.keys.assert().containsExactly(DatasetName.of("shop", "orders"))
        Files.readString(DatasetCatalogLkgStore.pathFor(lkg, options)).assert()
            .contains("shop.items").doesNotContain("shop.orders")
        datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.UP)
        // The next poll is incremental: the full feed is not fetched again at every poll.
        subscriber.sync()
        fetched.assert().containsExactly(null, 10L)
    }

    @Test
    fun `a publication a dataset listener refuses is listed, and the rest of the feed is served and synced (#9804)`():
        Unit = runBlocking {
        val feed = PublicationFeed(
            channel = "stable",
            cursor = 10L,
            datasets = listOf(simpleDescriptor("orders"), simpleDescriptor("items"), simpleDescriptor("lines")),
        )
        val datasets = QueryDatasets()
        // As the engine refuses a dataset of an aggregate this node does not host.
        datasets.listen(
            object : me.ahoo.wow.query.dataset.QueryDatasetListener {
                override fun validate(change: me.ahoo.wow.query.dataset.QueryDatasetChange) {
                    check(
                        change.dataset.name != DatasetName.of("shop", "orders")
                    ) { "shop.orders is no aggregate of this node." }
                    require(
                        change.dataset.name != DatasetName.of("shop", "lines")
                    ) { "shop.lines takes an aggregate's name." }
                }

                override fun apply(change: me.ahoo.wow.query.dataset.QueryDatasetChange) = Unit
            },
        )
        val subscriber = DatasetCatalogSubscriber(
            datasets,
            DatasetCatalogOptions(endpoint = "http://catalog"),
            launch = testCatalogLaunch,
            client = CatalogFeedClient { CatalogFeedReading.Read(feed) },
        )
        subscriber.initialSync()
        subscriber.synced.assert().isTrue()
        subscriber.degraded.assert().isNull()
        datasets[DatasetName.of("shop", "items")].assert().isNotNull()
        datasets[DatasetName.of("shop", "orders")].assert().isNull()
        subscriber.refused[DatasetName.of("shop", "orders")].assert().contains("shop.orders is no aggregate")
        subscriber.refused[DatasetName.of("shop", "lines")].assert().contains("takes an aggregate's name")
        // Standing refusals at the next sync: still listed, nothing else changes.
        subscriber.sync()
        subscriber.refused.keys.assert()
            .containsExactlyInAnyOrder(DatasetName.of("shop", "orders"), DatasetName.of("shop", "lines"))
    }

    @Test
    fun `under catalog-first a retired or vanished publication gives the file's dataset back (#9805)`(): Unit =
        runBlocking {
            val published = PublicationFeed(
                channel = "stable",
                cursor = 10L,
                datasets = listOf(simpleDescriptor("orders")),
            )
            val feeds = ArrayDeque(
                listOf(
                    published,
                    PublicationFeed(
                        channel = "stable",
                        cursor = 11L,
                        incremental = true,
                        datasets = listOf(simpleDescriptor("orders", status = "RETIRED")),
                    ),
                    published,
                    PublicationFeed(channel = "stable", cursor = 12L, datasets = emptyList()),
                ),
            )
            val datasets = QueryDatasets(listOf(fileDataset("orders", "From File")))
            val name = DatasetName.of("shop", "orders")
            val subscriber = DatasetCatalogSubscriber(
                datasets,
                DatasetCatalogOptions(
                    endpoint = "http://catalog",
                    precedence = DatasetPrecedence.CATALOG_FIRST,
                    reconcileInterval = Duration.ZERO,
                ),
                launch = testCatalogLaunch,
                client = CatalogFeedClient { CatalogFeedReading.Read(feeds.removeFirst()) },
            )
            subscriber.sync()
            datasets[name]!!.title.assert().isNotEqualTo("From File")
            // Retired: the file's dataset again, not a 404.
            subscriber.sync()
            datasets[name]!!.title.assert().isEqualTo("From File")
            // Published again, then gone from a full feed: the file's dataset again.
            subscriber.sync()
            datasets[name]!!.title.assert().isNotEqualTo("From File")
            subscriber.sync()
            datasets[name]!!.title.assert().isEqualTo("From File")
        }

    @Test
    fun `health indicator should report UP with and without refused conflicts`(): Unit = runBlocking {
        val okFeed = PublicationFeed(
            channel = "stable",
            cursor = 10L,
            datasets = listOf(simpleDescriptor("orders")),
        )
        val okSubscriber = DatasetCatalogSubscriber(
            QueryDatasets(),
            DatasetCatalogOptions(endpoint = "http://catalog"),
            launch = testCatalogLaunch,
            client = CatalogFeedClient { CatalogFeedReading.Read(okFeed) },
        )
        okSubscriber.sync().assert().isEqualTo(1)
        val up = datasetCatalogHealth(okSubscriber)
        up.status.assert().isEqualTo(Status.UP)
        up.details["datasets"].assert().isEqualTo(1)
        up.details.containsKey("refused").assert().isFalse()

        val call = AtomicInteger(0)
        val conflictSub = DatasetCatalogSubscriber(
            QueryDatasets(listOf(fileDataset("orders"))),
            DatasetCatalogOptions(endpoint = "http://catalog", precedence = DatasetPrecedence.REJECT_CONFLICT),
            launch = testCatalogLaunch,
            client = CatalogFeedClient {
                if (call.incrementAndGet() == 1) {
                    CatalogFeedReading.Read(PublicationFeed(channel = "stable", cursor = 0L))
                } else {
                    CatalogFeedReading.Read(okFeed)
                }
            },
        )
        conflictSub.initialSync()
        conflictSub.sync().assert().isEqualTo(0)
        val upWithRefused = datasetCatalogHealth(conflictSub)
        upWithRefused.status.assert().isEqualTo(Status.UP)
        upWithRefused.details["refused"].assert().isEqualTo(listOf("shop.orders"))
    }

    @Test
    fun `subscriber should reconcile vanished datasets, skip unchanged descriptors, and tolerate LKG write errors`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val nowMs = AtomicReference(1_000L)
        val clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId) = this
            override fun instant(): Instant = Instant.ofEpochMilli(nowMs.get())
        }
        val d1 = simpleDescriptor("a")
        val d2 = simpleDescriptor("b")
        val retiredUnknown = simpleDescriptor("unknown", status = "RETIRED")
        val initial = PublicationFeed(cursor = 1L, datasets = listOf(d1, d2, retiredUnknown))
        val nextFeed = AtomicReference(initial)
        val datasets = QueryDatasets()
        val lkgBase = tempDir.resolve("dir-as-file")
        val options = DatasetCatalogOptions(
            endpoint = "http://catalog",
            reconcileInterval = Duration.ofSeconds(10),
            lkgPath = lkgBase,
        )
        Files.createDirectories(DatasetCatalogLkgStore.pathFor(lkgBase, options))
        val subscriber = DatasetCatalogSubscriber(
            datasets,
            options,
            launch = testCatalogLaunch,
            client = CatalogFeedClient { CatalogFeedReading.Read(nextFeed.get()) },
            clock = clock,
        )
        subscriber.sync().assert().isEqualTo(2)
        nowMs.set(2_000L)
        subscriber.sync().assert().isEqualTo(0)
        nowMs.set(20_000L)
        nextFeed.set(PublicationFeed(cursor = 2L, datasets = listOf(d1)))
        subscriber.sync().assert().isEqualTo(1)
        datasets[DatasetName.of("shop", "b")].assert().isNull()
    }

    @Test
    fun `subscriber background polling and HTTP error handling should remain resilient`(): Unit = runBlocking {
        val attempts = AtomicInteger(0)
        val polling = DatasetCatalogSubscriber(
            QueryDatasets(listOf(fileDataset("orders"))),
            DatasetCatalogOptions(
                endpoint = "http://catalog",
                pollInterval = Duration.ofMillis(20),
                precedence = DatasetPrecedence.REJECT_CONFLICT,
            ),
            launch = testCatalogLaunch,
            client = CatalogFeedClient {
                when (attempts.incrementAndGet()) {
                    1 -> CatalogFeedReading.Read(PublicationFeed(cursor = 0L))
                    2 -> throw java.io.IOException("transient outage")
                    else -> CatalogFeedReading.Read(
                        PublicationFeed(cursor = 3L, datasets = listOf(simpleDescriptor("orders"))),
                    )
                }
            },
        )
        polling.start()
        try {
            val deadline = System.currentTimeMillis() + 2_000L
            while (attempts.get() < 3 && System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(15)
            }
            attempts.get().assert().isGreaterThanOrEqualTo(3)
            polling.isRunning.assert().isTrue()
        } finally {
            polling.stop()
        }
        polling.isRunning.assert().isFalse()

        val seenHeader = AtomicReference<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/analytics-catalog/publications") { exchange ->
                seenHeader.set(exchange.requestHeaders.getFirst("X-Custom-Token"))
                exchange.sendResponseHeaders(500, -1)
                exchange.close()
            }
            start()
        }
        try {
            val httpClient = HttpCatalogFeedClient(
                DatasetCatalogOptions(
                    endpoint = "http://127.0.0.1:${server.address.port}/",
                    headers = mapOf("X-Custom-Token" to "secret-token"),
                ),
            )
            assertThrows<java.io.IOException> { httpClient.fetch(since = null) }
            seenHeader.get().assert().isEqualTo("secret-token")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `host auto-configuration should wire subscriber and refuse invalid settings`(
        @TempDir tempDir: Path,
    ) {
        val failure = assertThrows<Exception> {
            startHost("wow.query.dataset.catalog.enabled" to "true").close()
        }
        generateSequence<Throwable>(failure) { it.cause }
            .filterIsInstance<WowConfigurationException>().first()
            .key.assert().isEqualTo("wow.query.dataset.catalog.endpoint")

        val badPoll = assertThrows<Exception> {
            startHost(
                "wow.query.dataset.catalog.enabled" to "true",
                "wow.query.dataset.catalog.endpoint" to "http://127.0.0.1:1",
                "wow.query.dataset.catalog.poll-interval" to "0s",
            ).close()
        }
        generateSequence<Throwable>(badPoll) { it.cause }
            .filterIsInstance<WowConfigurationException>().first()
            .key.assert().isEqualTo("wow.query.dataset.catalog.poll-interval")

        val badTimeout = assertThrows<Exception> {
            startHost(
                "wow.query.dataset.catalog.enabled" to "true",
                "wow.query.dataset.catalog.endpoint" to "http://127.0.0.1:1",
                "wow.query.dataset.catalog.request-timeout" to "-1s",
            ).close()
        }
        generateSequence<Throwable>(badTimeout) { it.cause }
            .filterIsInstance<WowConfigurationException>().first()
            .key.assert().isEqualTo("wow.query.dataset.catalog.request-timeout")

        val removedSse = assertThrows<Exception> {
            startHost("wow.query.dataset.catalog.sse.enabled" to "true").close()
        }
        generateSequence<Throwable>(removedSse) { it.cause }
            .filterIsInstance<WowConfigurationException>().first()
            .key.assert().isEqualTo("wow.query.dataset.catalog.sse.enabled")

        val lkgPath = tempDir.resolve("host-lkg.json")
        startHost(
            "wow.query.dataset.catalog.enabled" to "true",
            "wow.query.dataset.catalog.endpoint" to "http://127.0.0.1:1",
            "wow.query.dataset.catalog.app" to "bank-service",
            "wow.query.dataset.catalog.contexts[0]" to "bank",
            "wow.query.dataset.catalog.tags[0]" to "finance",
            "wow.query.dataset.catalog.channel" to "canary",
            "wow.query.dataset.catalog.poll-interval" to "10s",
            "wow.query.dataset.catalog.reconcile-interval" to "1m",
            "wow.query.dataset.catalog.request-timeout" to "200ms",
            "wow.query.dataset.catalog.lkg-path" to lkgPath.toString(),
            "wow.query.dataset.precedence" to "catalog-first",
        ).use { host ->
            val subscriber = host.context.getBean(DatasetCatalogSubscriber::class.java)
            val health = host.context.getBean(NodeHealth::class.java)
            subscriber.isRunning.assert().isTrue()
            subscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
            // Stopping the subscriber cancels only its own job and leaves the node healthy.
            subscriber.stop()
            subscriber.isRunning.assert().isFalse()
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)
        }
    }

    @Test
    fun `a failed background poll after a good sync should report DEGRADED with servingLkg false and recover to UP`():
        Unit = runBlocking {
        val allowRecovery = AtomicBoolean(false)
        val firstSync = AtomicBoolean(true)
        val datasets = QueryDatasets()
        val feed = PublicationFeed(cursor = 10L, datasets = listOf(simpleDescriptor("orders")))
        val subscriber = DatasetCatalogSubscriber(
            datasets,
            DatasetCatalogOptions(endpoint = "http://catalog", pollInterval = Duration.ofMillis(20)),
            launch = testCatalogLaunch,
            client = CatalogFeedClient {
                when {
                    firstSync.compareAndSet(true, false) -> CatalogFeedReading.Read(feed)
                    !allowRecovery.get() -> throw IOException("catalog restarting")
                    else -> CatalogFeedReading.Read(feed.copy(incremental = true))
                }
            },
        )
        subscriber.start()
        try {
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.UP)
            val failDeadline = System.currentTimeMillis() + 5_000L
            while (subscriber.degraded == null && System.currentTimeMillis() < failDeadline) {
                kotlinx.coroutines.delay(10)
            }
            val degraded = datasetCatalogHealth(subscriber)
            degraded.status.assert().isEqualTo(Status("DEGRADED"))
            degraded.details["degraded"].assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
            degraded.details["servingLkg"].assert().isEqualTo(false)
            degraded.details["datasets"].assert().isEqualTo(1)
            degraded.details.containsKey("savedAt").assert().isFalse()
            datasets[DatasetName.of("shop", "orders")].assert().isNotNull()

            allowRecovery.set(true)
            val recoverDeadline = System.currentTimeMillis() + 5_000L
            while (subscriber.degraded != null && System.currentTimeMillis() < recoverDeadline) {
                kotlinx.coroutines.delay(10)
            }
            val recovered = datasetCatalogHealth(subscriber)
            recovered.status.assert().isEqualTo(Status.UP)
            recovered.details["datasets"].assert().isEqualTo(1)
        } finally {
            subscriber.stop()
        }
    }

    @Test
    fun `LKG persist failure is surfaced in health as DEGRADED and cleared once a subsequent persist succeeds`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val blocker = tempDir.resolve("lkg-parent-as-file")
        Files.writeString(blocker, "not-a-directory")
        val lkgPath = blocker.resolve("catalog-lkg.json")
        val options = DatasetCatalogOptions(
            endpoint = "http://catalog",
            lkgPath = lkgPath,
            reconcileInterval = Duration.ofMinutes(5),
        )
        val failFetch = AtomicBoolean(false)
        val feed = PublicationFeed(cursor = 10L, datasets = listOf(simpleDescriptor("orders")))
        val subscriber = DatasetCatalogSubscriber(
            QueryDatasets(),
            options,
            launch = testCatalogLaunch,
            client = CatalogFeedClient { since ->
                if (failFetch.get()) throw IOException("catalog down")
                CatalogFeedReading.Read(
                    PublicationFeed(
                        cursor = feed.cursor,
                        incremental = since != null,
                        datasets = if (since == null) feed.datasets else emptyList(),
                    ),
                )
            },
        )

        subscriber.sync().assert().isEqualTo(1)
        subscriber.synced.assert().isTrue()
        subscriber.degraded.assert().isNull()
        val expectedFailure = java.nio.file.FileAlreadyExistsException::class.java.name
        subscriber.lkgPersistFailure.assert().isEqualTo(expectedFailure)

        val lkgDegraded = datasetCatalogHealth(subscriber)
        lkgDegraded.status.assert().isEqualTo(Status("DEGRADED"))
        lkgDegraded.details["degraded"].assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_LKG_PERSIST_FAILED)
        lkgDegraded.details["lkgPersistFailure"].assert().isEqualTo(expectedFailure)
        lkgDegraded.details["lkgPersistFailure"].toString().assert().doesNotContain(blocker.toString())
        lkgDegraded.details["datasets"].assert().isEqualTo(1)

        // If the catalog also becomes unreachable, lkgPersistFailure stays visible alongside catalog-unreachable.
        failFetch.set(true)
        subscriber.initialSync()
        val bothDegraded = datasetCatalogHealth(subscriber)
        bothDegraded.status.assert().isEqualTo(Status("DEGRADED"))
        bothDegraded.details["degraded"].assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
        bothDegraded.details["lkgPersistFailure"].assert().isEqualTo(expectedFailure)

        // Once the disk obstacle is cleared and a subsequent sync succeeds (even with 0 feed changes), health recovers.
        failFetch.set(false)
        Files.delete(blocker)
        subscriber.sync().assert().isEqualTo(0)
        subscriber.lkgPersistFailure.assert().isNull()
        val recovered = datasetCatalogHealth(subscriber)
        recovered.status.assert().isEqualTo(Status.UP)
        recovered.details.containsKey("degraded").assert().isFalse()
        recovered.details.containsKey("lkgPersistFailure").assert().isFalse()
        recovered.details["datasets"].assert().isEqualTo(1)
    }
}
