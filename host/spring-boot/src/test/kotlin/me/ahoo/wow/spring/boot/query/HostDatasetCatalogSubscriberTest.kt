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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.spring.boot.query

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.dataset.CatalogDatasetPublications
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.observability.HealthAutoConfiguration
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.health.contributor.Status
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Contract tests for [HostDatasetCatalogSubscriber]:
 * initial sync, incremental `since`, `ETag`/`If-None-Match` 304, `RETIRED` removal, atomic LKG disk cache and
 * cold-start fallback with `degraded=catalog-unreachable`, plus all 3 [DatasetPrecedence] modes.
 */
class HostDatasetCatalogSubscriberTest {
    private fun fileDataset(name: String, title: String = "From File"): QueryDataset =
        QueryDataset.of(AggregateType("shop", name)) {
            tenant("tenant_id")
            title(title)
            field("tenant_id") {}
        }

    private fun feedJson(
        cursor: Long,
        incremental: Boolean = false,
        datasetsJson: String,
    ): String = """{"channel":"stable","cursor":$cursor,"incremental":$incremental,"datasets":[$datasetsJson]}"""

    private fun descriptorJson(
        name: String = "orders",
        version: Int = 1,
        status: String = "PUBLISHED",
        title: String = "Orders v$version",
        unavailable: String? = null,
    ): String {
        val phoneField = """"phone":{"kind":"scalar","types":["string"],"nullable":true,""" +
            """"sensitive":{"level":"display","keepPrefix":3,"keepSuffix":0}}"""
        val dateField = """"created_on":{"kind":"scalar","types":["string"],"nullable":false,""" +
            """"semantic":{"type":"TEMPORAL_DATE"}}"""
        val refField = """"member_id":{"kind":"scalar","types":["string"],"nullable":false,""" +
            """"semantic":{"type":"REFERENCE","contextName":"crm","aggregateName":"member"}}"""
        val storageJson = """"storage":{"backend":"clickhouse",""" +
            """"table":"wow_datasets.ds_shop_${name}_v$version","deduplicate":"NONE"}"""
        val unavailableField = unavailable?.let { """"unavailable":"$it",""" }.orEmpty()
        val scopeJson = """"scope":{"tenant":"tenant_id","tenantless":false},""" +
            """"identity":"member_id","eventTime":"created_on""""
        val metaJson = """"accessSources":[],"metrics":[],"catalogVersion":$version,""" +
            """"channel":"stable","etag":"$version-abc""""
        return buildString {
            append("""{"name":"shop.$name","context":"shop","dataset":"$name","title":"$title",""")
            append(""""schema":{"fields":{"tenant_id":{"kind":"scalar","types":["string"],"nullable":false},""")
            append("$phoneField,$dateField,$refField}},")
            append("$scopeJson,")
            append("$storageJson,")
            append("$metaJson,")
            append(""""status":"$status","servingMode":"APP_EMBEDDED",$unavailableField""")
            append(""""tags":["retail"],"updatedAt":${version * 1000L}}""")
        }
    }

    private fun withCatalogServer(
        responseBody: AtomicReference<String>,
        responseEtag: AtomicReference<String>,
        seenRequests: MutableList<Pair<String, String?>>,
        block: suspend (port: Int) -> Unit,
    ) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/analytics-catalog/publications") { exchange ->
                val query = exchange.requestURI.rawQuery.orEmpty()
                val ifNoneMatch = exchange.requestHeaders.getFirst("If-None-Match")
                seenRequests += query to ifNoneMatch
                val etag = responseEtag.get()
                if (ifNoneMatch == etag) {
                    exchange.responseHeaders.add("ETag", etag)
                    exchange.responseHeaders.add("Cache-Control", "private, no-cache")
                    exchange.sendResponseHeaders(304, -1)
                } else {
                    val bytes = responseBody.get().toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.responseHeaders.add("ETag", etag)
                    exchange.responseHeaders.add("Cache-Control", "private, no-cache")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                exchange.close()
            }
            start()
        }
        try {
            block(server.address.port)
        } finally {
            server.stop(0)
        }
    }

    private fun testOptions(port: Int, lkgPath: Path): HostDatasetCatalogOptions =
        HostDatasetCatalogOptions(
            endpoint = "http://127.0.0.1:$port",
            app = "eshop-web",
            contexts = listOf("ordering"),
            tags = listOf("retail"),
            channel = "stable",
            pollInterval = Duration.ofSeconds(30),
            reconcileInterval = Duration.ofMinutes(5),
            requestTimeout = Duration.ofSeconds(5),
            lkgPath = lkgPath,
            precedence = DatasetPrecedence.FILE_FIRST,
        )

    @Test
    fun `subscriber should fetch publications, honor ETag 304, and serve LKG on cold-start outage`(
        @TempDir tempDir: Path,
    ) {
        val responseBody = AtomicReference(feedJson(1000L, datasetsJson = descriptorJson("orders", 1)))
        val responseEtag = AtomicReference("\"1000-v1\"")
        val seenRequests = mutableListOf<Pair<String, String?>>()
        withCatalogServer(responseBody, responseEtag, seenRequests) { port ->
            val options = testOptions(port, tempDir.resolve("catalog-lkg.json"))
            val datasets = QueryDatasets()
            val subscriber = HostDatasetCatalogSubscriber(datasets, options)
            subscriber.sync().assert().isEqualTo(1)
            subscriber.synced.assert().isTrue()
            subscriber.degraded.assert().isNull()

            val served = datasets[AggregateType("shop", "orders")]!!
            served.title.assert().isEqualTo("Orders v1")
            served.backend.assert().isEqualTo("clickhouse")
            served.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_orders_v1")
            served.lineage.assert().isEqualTo(QueryDatasetLineage.DECLARED)
            served.declaration.fields.getValue(QueryField("phone")).maskRule.toString().assert().contains("DISPLAY")

            // Second poll sends since=1000 and If-None-Match; 304 produces zero changes.
            subscriber.sync().assert().isEqualTo(0)
            seenRequests.last().first.assert().contains(
                "since=1000",
                "app=eshop-web",
                "contexts=ordering",
                "tags=retail",
            )
            seenRequests.last().second.assert().isEqualTo("\"1000-v1\"")

            // Cold-start with unreachable endpoint loads LKG snapshot and surfaces degraded=catalog-unreachable.
            val coldDatasets = QueryDatasets()
            val coldSubscriber = HostDatasetCatalogSubscriber(
                coldDatasets,
                options.copy(endpoint = "http://127.0.0.1:1"),
            )
            coldSubscriber.initialSync()
            coldSubscriber.servingLkg.assert().isTrue()
            coldSubscriber.degraded.assert().isEqualTo(HostDatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
            coldDatasets[AggregateType("shop", "orders")]!!.title.assert().isEqualTo("Orders v1")
        }
    }

    @Test
    fun `subscriber should apply incremental updates and RETIRED tombstones`(
        @TempDir tempDir: Path,
    ) {
        val responseBody = AtomicReference(feedJson(1000L, datasetsJson = descriptorJson("orders", 1)))
        val responseEtag = AtomicReference("\"1000-v1\"")
        val seenRequests = mutableListOf<Pair<String, String?>>()
        withCatalogServer(responseBody, responseEtag, seenRequests) { port ->
            val datasets = QueryDatasets()
            val subscriber = HostDatasetCatalogSubscriber(datasets, testOptions(port, tempDir.resolve("lkg.json")))
            subscriber.sync().assert().isEqualTo(1)

            // Incremental update to v2.
            responseBody.set(feedJson(2000L, incremental = true, datasetsJson = descriptorJson("orders", 2)))
            responseEtag.set("\"2000-v2\"")
            subscriber.sync().assert().isEqualTo(1)
            datasets[AggregateType("shop", "orders")]!!.title.assert().isEqualTo("Orders v2")

            // A change the feed answers again, beside another or alone, is none (#9857).
            responseBody.set(
                feedJson(
                    2000L,
                    incremental = true,
                    datasetsJson = descriptorJson("orders", 2) + "," + descriptorJson("items", 1),
                ),
            )
            responseEtag.set("\"2000-late\"")
            subscriber.sync().assert().isEqualTo(1)
            responseEtag.set("\"2000-again\"")
            subscriber.sync().assert().isEqualTo(0)

            // Incremental RETIRED tombstone removes the dataset from QueryDatasets.
            val retiredJson = descriptorJson("orders", 2, status = "RETIRED")
            responseBody.set(feedJson(3000L, incremental = true, datasetsJson = retiredJson))
            responseEtag.set("\"3000-retired\"")
            subscriber.sync().assert().isEqualTo(1)
            datasets[AggregateType("shop", "orders")].assert().isNull()
        }
    }

    @Test
    fun `subscriber should enforce FILE_FIRST, CATALOG_FIRST, and REJECT_CONFLICT precedence modes`(): Unit = runBlocking {
        val feed = CatalogDatasetPublications.Feed(
            channel = "stable",
            cursor = 1000L,
            incremental = false,
            datasets = listOf(
                CatalogDatasetPublications.Descriptor(
                    name = "shop.orders",
                    context = "shop",
                    dataset = "orders",
                    title = "From Catalog",
                    schema = CatalogDatasetPublications.Schema(
                        mapOf(
                            "tenant_id" to CatalogDatasetPublications.Field(kind = "scalar", types = listOf("string")),
                        ),
                    ),
                    scope = CatalogDatasetPublications.Scope(tenant = "tenant_id"),
                    storage = CatalogDatasetPublications.Storage(
                        backend = "clickhouse",
                        table = "wow_datasets.ds_orders_v1",
                    ),
                    catalogVersion = 1,
                    channel = "stable",
                    etag = "1-abc",
                    status = "PUBLISHED",
                ),
            ),
        )
        val fakeClient = CatalogFeedClient { _, _ -> CatalogFeedResult.Updated(feed, "\"1000-abc\"") }

        // FILE_FIRST: file dataset wins, catalog publication is skipped cleanly.
        val fileFirstDatasets = QueryDatasets(listOf(fileDataset("orders", "From File")))
        val fileFirst = HostDatasetCatalogSubscriber(
            fileFirstDatasets,
            HostDatasetCatalogOptions(endpoint = "http://catalog", precedence = DatasetPrecedence.FILE_FIRST),
            client = fakeClient,
        )
        fileFirst.sync().assert().isEqualTo(0)
        // A standing skip, seen again at the next sync.
        fileFirst.sync().assert().isEqualTo(0)
        fileFirstDatasets[AggregateType("shop", "orders")]!!.title.assert().isEqualTo("From File")

        // CATALOG_FIRST: catalog dataset replaces file dataset.
        val catalogFirstDatasets = QueryDatasets(listOf(fileDataset("orders", "From File")))
        val catalogFirst = HostDatasetCatalogSubscriber(
            catalogFirstDatasets,
            HostDatasetCatalogOptions(endpoint = "http://catalog", precedence = DatasetPrecedence.CATALOG_FIRST),
            client = fakeClient,
        )
        catalogFirst.sync().assert().isEqualTo(1)
        catalogFirstDatasets[AggregateType("shop", "orders")]!!.title.assert().isEqualTo("From Catalog")

        // REJECT_CONFLICT: conflict is rejected and file dataset remains untouched.
        val rejectDatasets = QueryDatasets(listOf(fileDataset("orders", "From File")))
        val reject = HostDatasetCatalogSubscriber(
            rejectDatasets,
            HostDatasetCatalogOptions(endpoint = "http://catalog", precedence = DatasetPrecedence.REJECT_CONFLICT),
            client = fakeClient,
        )
        // The refusal is the sync's outcome: listed, not thrown.
        reject.sync().assert().isEqualTo(0)
        reject.sync().assert().isEqualTo(0)
        reject.synced.assert().isTrue()
        rejectDatasets[AggregateType("shop", "orders")]!!.title.assert().isEqualTo("From File")
        reject.refused.keys.assert().containsExactly(AggregateType("shop", "orders"))
    }

    @Test
    fun `health indicator should reflect pending, UP, DEGRADED with LKG, and DOWN states and ignore corrupt LKG`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val lkgPath = tempDir.resolve("corrupt-lkg.json")
        Files.writeString(lkgPath, "{not-valid-json")
        val datasets = QueryDatasets()
        val subscriber = HostDatasetCatalogSubscriber(
            datasets,
            HostDatasetCatalogOptions(endpoint = "http://127.0.0.1:1", lkgPath = lkgPath),
        )
        HealthAutoConfiguration.datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.OUT_OF_SERVICE)

        // Unreachable + corrupt LKG -> DOWN with degraded=catalog-unreachable.
        subscriber.initialSync()
        val down = HealthAutoConfiguration.datasetCatalogHealth(subscriber)
        down.status.assert().isEqualTo(Status.DOWN)
        down.details["degraded"].assert().isEqualTo(HostDatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
        down.details["servingLkg"].assert().isEqualTo(false)

        // Valid LKG + unreachable -> DEGRADED with degraded=catalog-unreachable and servingLkg=true.
        val validLkg = tempDir.resolve("valid-lkg.json")
        DatasetCatalogLkgStore(validLkg).save(
            CatalogDatasetPublications.LkgSnapshot(
                channel = "stable",
                cursor = 500L,
                savedAt = 500L,
                datasets = listOf(
                    CatalogDatasetPublications.Descriptor(
                        name = "shop.cached",
                        context = "shop",
                        dataset = "cached",
                        title = "Cached",
                        schema = CatalogDatasetPublications.Schema(
                            mapOf(
                                "tenant_id" to CatalogDatasetPublications.Field(
                                    kind = "scalar",
                                    types = listOf("string"),
                                ),
                            ),
                        ),
                        scope = CatalogDatasetPublications.Scope(tenant = "tenant_id"),
                        storage = CatalogDatasetPublications.Storage(
                            backend = "clickhouse",
                            table = "wow_datasets.ds_cached_v1",
                        ),
                        catalogVersion = 1,
                        channel = "stable",
                        etag = "1-x",
                        status = "PUBLISHED",
                    ),
                ),
            ),
        )
        val lkgSubscriber = HostDatasetCatalogSubscriber(
            QueryDatasets(),
            HostDatasetCatalogOptions(endpoint = "http://127.0.0.1:1", lkgPath = validLkg),
        )
        lkgSubscriber.initialSync()
        val degraded = HealthAutoConfiguration.datasetCatalogHealth(lkgSubscriber)
        degraded.status.assert().isEqualTo(HealthAutoConfiguration.DEGRADED)
        degraded.details["degraded"].assert().isEqualTo(HostDatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
        degraded.details["servingLkg"].assert().isEqualTo(true)
        degraded.details["datasets"].assert().isEqualTo(1)
    }

    private fun simpleDescriptor(dataset: String, status: String = "PUBLISHED"): CatalogDatasetPublications.Descriptor =
        CatalogDatasetPublications.Descriptor(
            name = "shop.$dataset",
            context = "shop",
            dataset = dataset,
            schema = CatalogDatasetPublications.Schema(
                mapOf("tenant_id" to CatalogDatasetPublications.Field(kind = "scalar", types = listOf("string"))),
            ),
            scope = CatalogDatasetPublications.Scope(tenant = "tenant_id"),
            status = status,
        )

    @Test
    fun `a first feed holding a conflict under reject-conflict syncs, saves its snapshot, lists the refusal (#9804)`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val feed = CatalogDatasetPublications.Feed(
            channel = "stable",
            cursor = 10L,
            datasets = listOf(simpleDescriptor("orders"), simpleDescriptor("items")),
        )
        val fetched = java.util.concurrent.CopyOnWriteArrayList<Pair<Long?, String?>>()
        val lkg = tempDir.resolve("catalog-lkg.json")
        val datasets = QueryDatasets(listOf(fileDataset("orders")))
        val subscriber = HostDatasetCatalogSubscriber(
            datasets,
            HostDatasetCatalogOptions(
                endpoint = "http://catalog",
                precedence = DatasetPrecedence.REJECT_CONFLICT,
                lkgPath = lkg,
            ),
            client = CatalogFeedClient { since, ifNoneMatch ->
                fetched += since to ifNoneMatch
                CatalogDatasetPublications.Feed(
                    channel = feed.channel,
                    cursor = feed.cursor,
                    incremental = since != null,
                    datasets = if (since == null) feed.datasets else emptyList(),
                ).let { CatalogFeedResult.Updated(it, "\"e1\"") }
            },
        )
        subscriber.initialSync()
        subscriber.synced.assert().isTrue()
        datasets[AggregateType("shop", "items")].assert().isNotNull()
        datasets[AggregateType("shop", "orders")]!!.title.assert().isEqualTo("From File")
        subscriber.refused.keys.assert().containsExactly(AggregateType("shop", "orders"))
        java.nio.file.Files.readString(lkg).assert().contains("shop.items").doesNotContain("shop.orders")
        HealthAutoConfiguration.datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.UP)
        // The next poll is incremental: the full feed is not fetched again at every poll.
        subscriber.sync()
        fetched.assert().containsExactly(null to null, 10L to "\"e1\"")
    }

    @Test
    fun `a publication a dataset listener refuses is listed, and the rest of the feed is served and synced (#9804)`():
        Unit = runBlocking {
        val feed = CatalogDatasetPublications.Feed(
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
                        change.dataset.name != AggregateType("shop", "orders")
                    ) { "shop.orders is no aggregate of this node." }
                    require(
                        change.dataset.name != AggregateType("shop", "lines")
                    ) { "shop.lines takes an aggregate's name." }
                }

                override fun apply(change: me.ahoo.wow.query.dataset.QueryDatasetChange) = Unit
            },
        )
        val subscriber = HostDatasetCatalogSubscriber(
            datasets,
            HostDatasetCatalogOptions(endpoint = "http://catalog"),
            client = CatalogFeedClient { _, _ -> CatalogFeedResult.Updated(feed, "\"e1\"") },
        )
        subscriber.initialSync()
        subscriber.synced.assert().isTrue()
        subscriber.degraded.assert().isNull()
        datasets[AggregateType("shop", "items")].assert().isNotNull()
        datasets[AggregateType("shop", "orders")].assert().isNull()
        subscriber.refused[AggregateType("shop", "orders")].assert().contains("shop.orders is no aggregate")
        subscriber.refused[AggregateType("shop", "lines")].assert().contains("takes an aggregate's name")
        // Standing refusals at the next sync: still listed, nothing else changes.
        subscriber.sync()
        subscriber.refused.keys.assert()
            .containsExactlyInAnyOrder(AggregateType("shop", "orders"), AggregateType("shop", "lines"))
    }

    @Test
    fun `under catalog-first a retired or vanished publication gives the file's dataset back (#9805)`(): Unit =
        runBlocking {
            val published = CatalogDatasetPublications.Feed(
                channel = "stable",
                cursor = 10L,
                datasets = listOf(simpleDescriptor("orders")),
            )
            val feeds = ArrayDeque(
                listOf(
                    published,
                    CatalogDatasetPublications.Feed(
                        channel = "stable",
                        cursor = 11L,
                        incremental = true,
                        datasets = listOf(simpleDescriptor("orders", status = "RETIRED")),
                    ),
                    published,
                    CatalogDatasetPublications.Feed(channel = "stable", cursor = 12L, datasets = emptyList()),
                ),
            )
            val datasets = QueryDatasets(listOf(fileDataset("orders", "From File")))
            val name = AggregateType("shop", "orders")
            val subscriber = HostDatasetCatalogSubscriber(
                datasets,
                HostDatasetCatalogOptions(
                    endpoint = "http://catalog",
                    precedence = DatasetPrecedence.CATALOG_FIRST,
                    reconcileInterval = Duration.ZERO,
                ),
                client = CatalogFeedClient { _, _ -> CatalogFeedResult.Updated(feeds.removeFirst(), null) },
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
        val okFeed = CatalogDatasetPublications.Feed(
            channel = "stable",
            cursor = 10L,
            datasets = listOf(simpleDescriptor("orders")),
        )
        val okSubscriber = HostDatasetCatalogSubscriber(
            QueryDatasets(),
            HostDatasetCatalogOptions(endpoint = "http://catalog"),
            client = CatalogFeedClient { _, _ -> CatalogFeedResult.Updated(okFeed, "\"e1\"") },
        )
        okSubscriber.sync().assert().isEqualTo(1)
        val up = HealthAutoConfiguration.datasetCatalogHealth(okSubscriber)
        up.status.assert().isEqualTo(Status.UP)
        up.details["datasets"].assert().isEqualTo(1)
        up.details.containsKey("refused").assert().isFalse()

        val call = AtomicInteger(0)
        val conflictSub = HostDatasetCatalogSubscriber(
            QueryDatasets(listOf(fileDataset("orders"))),
            HostDatasetCatalogOptions(endpoint = "http://catalog", precedence = DatasetPrecedence.REJECT_CONFLICT),
            client = CatalogFeedClient { _, _ ->
                if (call.incrementAndGet() == 1) {
                    CatalogFeedResult.NotModified
                } else {
                    CatalogFeedResult.Updated(okFeed, "\"e1\"")
                }
            },
        )
        conflictSub.initialSync()
        conflictSub.sync().assert().isEqualTo(0)
        val upWithRefused = HealthAutoConfiguration.datasetCatalogHealth(conflictSub)
        upWithRefused.status.assert().isEqualTo(Status.UP)
        (upWithRefused.details["refused"] as Map<*, *>).keys.assert().containsExactly("shop.orders")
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
        val initial = CatalogDatasetPublications.Feed(cursor = 1L, datasets = listOf(d1, d2, retiredUnknown))
        val nextFeed = AtomicReference(initial)
        val datasets = QueryDatasets()
        val lkgDir = tempDir.resolve("dir-as-file").also { Files.createDirectories(it) }
        val subscriber = HostDatasetCatalogSubscriber(
            datasets,
            HostDatasetCatalogOptions(
                endpoint = "http://catalog",
                reconcileInterval = Duration.ofSeconds(10),
                lkgPath = lkgDir,
            ),
            client = CatalogFeedClient { _, _ -> CatalogFeedResult.Updated(nextFeed.get(), "\"etag\"") },
            clock = clock,
        )
        subscriber.sync().assert().isEqualTo(2)
        nowMs.set(2_000L)
        subscriber.sync().assert().isEqualTo(0)
        nowMs.set(20_000L)
        nextFeed.set(CatalogDatasetPublications.Feed(cursor = 2L, datasets = listOf(d1)))
        subscriber.sync().assert().isEqualTo(1)
        datasets[AggregateType("shop", "b")].assert().isNull()
    }

    @Test
    fun `subscriber background polling and HTTP error handling should remain resilient`(): Unit = runBlocking {
        val attempts = AtomicInteger(0)
        val polling = HostDatasetCatalogSubscriber(
            QueryDatasets(listOf(fileDataset("orders"))),
            HostDatasetCatalogOptions(
                endpoint = "http://catalog",
                pollInterval = Duration.ofMillis(20),
                precedence = DatasetPrecedence.REJECT_CONFLICT,
            ),
            client = CatalogFeedClient { _, _ ->
                when (attempts.incrementAndGet()) {
                    1 -> CatalogFeedResult.NotModified
                    2 -> throw java.io.IOException("transient outage")
                    else -> CatalogFeedResult.Updated(
                        CatalogDatasetPublications.Feed(cursor = 3L, datasets = listOf(simpleDescriptor("orders"))),
                        null,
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
                HostDatasetCatalogOptions(
                    endpoint = "http://127.0.0.1:${server.address.port}/",
                    headers = mapOf("X-Custom-Token" to "secret-token"),
                ),
            )
            assertThrows<java.io.IOException> { httpClient.fetch(since = null, ifNoneMatch = null) }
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
            val subscriber = host.context.getBean(HostDatasetCatalogSubscriber::class.java)
            subscriber.isRunning.assert().isTrue()
            subscriber.degraded.assert().isEqualTo(HostDatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
        }
    }
}
