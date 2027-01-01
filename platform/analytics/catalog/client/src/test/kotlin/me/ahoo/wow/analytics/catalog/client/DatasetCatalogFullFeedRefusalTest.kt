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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.health.contributor.Status
import java.io.IOException
import java.net.ConnectException
import java.net.http.HttpTimeoutException
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * A node whose catalog refuses the full feed, as while its snapshots are rebuilding or behind, and still answers what
 * changed: it follows the changes, removes nothing for being absent, and asks for the full feed until it comes.
 */
class DatasetCatalogFullFeedRefusalTest {
    private var now = 1_000_000L
    private val clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }

    /** What the full feed fails with; null while the catalog answers it. */
    private var refusal: Exception? = null
    private var all: List<Publication> = emptyList()
    private var changed: List<Publication> = emptyList()
    private var unread: List<UnreadPublication> = emptyList()
    private var unnamed = 0
    private val seenSince = mutableListOf<Long?>()
    private val datasets = QueryDatasets()

    private fun following(datasets: QueryDatasets = this.datasets, lkg: Path? = null) = DatasetCatalogSubscriber(
        datasets = datasets,
        options = options(lkg),
        launch = testCatalogLaunch,
        client = CatalogFeedClient { since ->
            seenSince += since
            if (since == null) refusal?.let { throw it }
            CatalogFeedReading.Read(
                feed = PublicationFeed(
                    cursor = now,
                    incremental = since != null,
                    datasets = if (since == null) all else changed,
                ),
                unread = unread,
                unnamed = unnamed,
            )
        },
        clock = clock,
    )

    private fun options(lkg: Path?) = DatasetCatalogOptions(
        endpoint = "http://catalog",
        reconcileInterval = Duration.ofMinutes(5),
        lkgPath = lkg,
    )

    private fun saved(lkg: Path): LkgSnapshot? =
        DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(lkg, options(lkg))).load()

    private fun served(datasets: QueryDatasets = this.datasets) = datasets.all.map { it.name.name }

    private fun later(by: Duration = Duration.ofSeconds(5)) {
        now += by.toMillis()
    }

    @Test
    fun `a node should follow the changes until the full feed comes, and say meanwhile that it does not`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val lkg = tempDir.resolve("lkg.json")
        val subscriber = following(lkg = lkg)
        all = listOf(shopPublication("orders"), shopPublication("items"))
        subscriber.sync().assert().isEqualTo(2)
        val cursor = now

        refusal = IOException("returned HTTP 503")
        changed = listOf(shopPublication("orders", status = STATUS_RETIRED), shopPublication("lines"))
        later(Duration.ofMinutes(6))
        subscriber.sync().assert().isEqualTo(2)
        seenSince.assert().containsExactly(null, null, cursor)
        served().assert().containsExactlyInAnyOrder("items", "lines")
        datasetCatalogHealth(subscriber).let {
            it.status.assert().isEqualTo(Status("DEGRADED"))
            it.details["degraded"].assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
        }
        // A restart does not serve what was withdrawn meanwhile.
        saved(lkg)!!.datasets.map { it.dataset }.assert().containsExactlyInAnyOrder("items", "lines")

        // Each poll asks for the full feed first, however little time went by, and goes on from the last change.
        val next = now
        changed = emptyList()
        later()
        subscriber.sync().assert().isEqualTo(0)
        seenSince.takeLast(2).assert().containsExactly(null, next)
        subscriber.degraded.assert().isNotNull()

        refusal = null
        all = listOf(shopPublication("lines"))
        later()
        subscriber.sync().assert().isEqualTo(1)
        served().assert().containsExactly("lines")
        datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.UP)
        later()
        subscriber.sync()
        seenSince.last().assert().isNotNull()
    }

    @Test
    fun `a catalog that is not reached, or gives no feed, should not be asked again in the same poll`(): Unit =
        runBlocking {
            val subscriber = following()
            all = listOf(shopPublication("orders"))
            subscriber.sync()
            later(Duration.ofMinutes(6))
            listOf(
                HttpTimeoutException("timed out"),
                ConnectException("refused"),
                IllegalStateException("no feed"),
            ).forEach { failure ->
                refusal = failure
                seenSince.clear()
                assertThrows<Exception> { subscriber.sync() }.assert().isSameAs(failure)
                seenSince.assert().describedAs(failure.toString()).containsExactly(null)
            }
            served().assert().containsExactly("orders")
        }

    @Test
    fun `a node whose changes fail too should fail the poll and keep what it serves`(): Unit = runBlocking {
        val down = CatalogFeedClient { since ->
            seenSince += since
            refusal?.let { throw it }
            CatalogFeedReading.Read(PublicationFeed(cursor = now, datasets = all))
        }
        val subscriber = DatasetCatalogSubscriber(datasets, options(null), testCatalogLaunch, down, clock)
        all = listOf(shopPublication("orders"))
        subscriber.sync()
        refusal = IOException("returned HTTP 503")
        later(Duration.ofMinutes(6))
        assertThrows<IOException> { subscriber.sync() }
        served().assert().containsExactly("orders")
        subscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
    }

    @Test
    fun `a node that starts should take the changes only on top of a copy it saved`(@TempDir tempDir: Path): Unit =
        runBlocking {
            val lkg = tempDir.resolve("lkg.json")
            all = listOf(shopPublication("orders"), shopPublication("items"))
            following(lkg = lkg).sync()
            val cursor = now
            refusal = IOException("returned HTTP 503")
            changed = listOf(shopPublication("orders", status = STATUS_RETIRED))
            seenSince.clear()

            // Without a copy there is nothing the changes would complete.
            val bare = following(QueryDatasets())
            bare.initialSync()
            seenSince.assert().containsExactly(null)
            datasetCatalogHealth(bare).status.assert().isEqualTo(Status.DOWN)

            val restarted = QueryDatasets()
            val subscriber = following(restarted, lkg)
            subscriber.initialSync()
            subscriber.servingLkg.assert().isTrue()
            served(restarted).assert().containsExactlyInAnyOrder("orders", "items")
            later()
            subscriber.sync().assert().isEqualTo(1)
            seenSince.last().assert().isEqualTo(cursor)
            served(restarted).assert().containsExactly("items")
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status("DEGRADED"))
        }

    @Test
    fun `a set no full feed completed should not replace the copy saved, though changes are followed`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val lkg = tempDir.resolve("lkg.json")
        all = listOf(shopPublication("orders"), shopPublication("items"))
        following(lkg = lkg).sync()

        // Started again on a full feed one publication of which names no dataset: the node does not serve that one.
        val restarted = QueryDatasets()
        val subscriber = following(restarted, lkg)
        all = listOf(shopPublication("items"))
        unnamed = 1
        subscriber.sync()
        unnamed = 0
        refusal = IOException("returned HTTP 503")
        changed = listOf(shopPublication("lines"))
        later()
        subscriber.sync().assert().isEqualTo(1)
        served(restarted).assert().containsExactlyInAnyOrder("items", "lines")
        saved(lkg)!!.datasets.map { it.dataset }.assert().containsExactlyInAnyOrder("orders", "items")

        refusal = null
        all = listOf(shopPublication("items"), shopPublication("lines"))
        later()
        subscriber.sync()
        saved(lkg)!!.datasets.map { it.dataset }.assert().containsExactlyInAnyOrder("items", "lines")
    }

    @Test
    fun `a node that starts from the copy of an empty catalog should take the changes on top of it`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val lkg = tempDir.resolve("lkg.json")
        DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(lkg, options(lkg)))
            .save(LkgSnapshot(cursor = 0L, savedAt = now))
        refusal = IOException("returned HTTP 503")
        changed = listOf(shopPublication("orders"))
        val subscriber = following(lkg = lkg)
        subscriber.initialSync()
        subscriber.servingLkg.assert().isTrue()
        seenSince.assert().containsExactly(null)

        later()
        subscriber.sync().assert().isEqualTo(1)
        seenSince.assert().containsExactly(null, null, 0L)
        served().assert().containsExactly("orders")
        datasetCatalogHealth(subscriber).let {
            it.status.assert().isEqualTo(Status("DEGRADED"))
            it.details["degraded"].assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
        }
    }

    @Test
    fun `a cursor ahead of the catalog's clock should be taken back though the full feed stays refused`(): Unit =
        runBlocking {
            // The catalog's clock, two hours ahead at first, and its changes by their time.
            var ahead = Duration.ofHours(2).toMillis()
            val changes = mutableListOf<Pair<Long, Publication>>()
            val catalog = CatalogFeedClient { since ->
                seenSince += since
                if (since == null) refusal?.let { throw it }
                CatalogFeedReading.Read(
                    PublicationFeed(
                        cursor = now + ahead,
                        incremental = since != null,
                        datasets = if (since == null) all else changes.filter { it.first >= since }.map { it.second },
                    ),
                )
            }
            val subscriber = DatasetCatalogSubscriber(datasets, options(null), testCatalogLaunch, catalog, clock)
            all = listOf(shopPublication("orders"), shopPublication("items"))
            subscriber.sync().assert().isEqualTo(2)
            val skewed = now + ahead

            ahead = 0L
            refusal = IOException("returned HTTP 503")
            later(Duration.ofMinutes(6))
            subscriber.sync().assert().isEqualTo(0)
            seenSince.assert().containsExactly(null, null, skewed)
            val normal = now

            later()
            changes += now to shopPublication("orders", status = STATUS_RETIRED)
            later()
            subscriber.sync().assert().isEqualTo(1)
            seenSince.takeLast(2).assert().containsExactly(null, normal)
            served().assert().containsExactly("items")
            subscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
        }

    private val orders = DatasetName.of("shop", "orders")

    /** What becomes of a publication a listener fails to commit: it is served, withheld, or one the node cannot read. */
    enum class Uncommitted { SERVED, WITHHELD, UNREAD }

    private fun publish(uncommitted: Uncommitted) {
        when (uncommitted) {
            Uncommitted.SERVED -> changed = listOf(shopPublication("orders"))
            Uncommitted.WITHHELD ->
                changed = listOf(shopPublication("orders").apply { captureUnknown("futureProtection", "strict") })
            Uncommitted.UNREAD -> unread = listOf(UnreadPublication(orders, "unsupported schema"))
        }
    }

    @ParameterizedTest
    @EnumSource(Uncommitted::class)
    fun `a publication a listener failed to commit should be made again by a poll that says nothing of it`(
        uncommitted: Uncommitted,
    ): Unit = runBlocking {
        var failing = false
        val listened = QueryDatasets().apply {
            listen(
                object : QueryDatasetListener {
                    override fun apply(change: QueryDatasetChange) = check(!failing) { "failed" }
                },
            )
        }
        val subscriber = following(listened)
        all = listOf(shopPublication("items"))
        subscriber.sync().assert().isEqualTo(1)

        refusal = IOException("returned HTTP 503")
        failing = true
        publish(uncommitted)
        later(Duration.ofMinutes(6))
        subscriber.sync().assert().isEqualTo(0)
        subscriber.failedCommits.keys.assert().containsExactly(orders)

        // The polls go on from a later change, which no margin takes back to this one.
        changed = emptyList()
        unread = emptyList()
        later(Duration.ofMinutes(1))
        subscriber.sync().assert().isEqualTo(0)
        subscriber.commitFailures.assert().isEqualTo(2L)
        failing = false
        later(Duration.ofMinutes(1))
        subscriber.sync().assert().isEqualTo(1)
        seenSince.last().assert().isNotNull()
        subscriber.failedCommits.assert().isEmpty()
        served(listened).assert().containsExactlyInAnyOrder("orders", "items")
        val withheld = uncommitted != Uncommitted.SERVED
        (listened[orders]!!.unavailable != null).assert().isEqualTo(withheld)
        (orders in subscriber.refused).assert().isEqualTo(withheld)
        later()
        subscriber.sync().assert().isEqualTo(0)
    }

    @Test
    fun `a node without the full feed should name the datasets a listener kept it from withdrawing`(): Unit =
        runBlocking {
            var refusing = false
            val listened = QueryDatasets().apply {
                listen(
                    object : QueryDatasetListener {
                        override fun validate(change: QueryDatasetChange) {
                            check(!refusing) { "secret gateway refusal" }
                        }

                        override fun apply(change: QueryDatasetChange) = Unit
                    },
                )
            }
            val subscriber = following(listened)
            all = listOf(shopPublication("orders"))
            subscriber.sync().assert().isEqualTo(1)

            refusal = IOException("returned HTTP 503")
            refusing = true
            changed = listOf(shopPublication("orders", status = STATUS_RETIRED))
            later(Duration.ofMinutes(6))
            subscriber.sync().assert().isEqualTo(0)
            datasetCatalogHealth(subscriber).let {
                it.status.assert().isEqualTo(Status("DEGRADED"))
                it.details["degraded"].assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
                it.details["refused"].assert().isEqualTo(listOf("shop.orders"))
                it.details.toString().assert().doesNotContain("secret")
            }
        }

    @Test
    fun `503 on page 1 or page 2 of a due full sync falls back to paginated incremental in the same round`(
        @TempDir tempDir: Path,
    ) {
        val lkg = tempDir.resolve("fallback-lkg.json")
        var failPage = 0
        val requests = mutableListOf<SeenFeedRequest>()
        withCatalogHandler(
            seenRequests = requests,
            respond = { req ->
                val since = queryParam(req.query, "since")
                val after = queryParam(req.query, "after")
                if (since == null) {
                    when {
                        failPage == 1 && after == null -> 503 to ""
                        failPage == 2 && after == null ->
                            200 to feedJson(2000L, datasetsJson = descriptorJson("partial_only", 1), next = "fp2")
                        failPage == 2 && after == "fp2" -> 503 to ""
                        else -> 200 to feedJson(
                            1000L,
                            datasetsJson = "${descriptorJson("orders", 1)},${descriptorJson("items", 1)}",
                        )
                    }
                } else {
                    when (after) {
                        null -> 200 to feedJson(
                            if (failPage == 1) 1500L else 2500L,
                            incremental = true,
                            datasetsJson = descriptorJson("orders", 1, status = STATUS_RETIRED),
                            next = "inc2",
                        )
                        else -> 200 to feedJson(
                            if (failPage == 1) 1500L else 2500L,
                            incremental = true,
                            datasetsJson = descriptorJson(if (failPage == 1) "lines" else "totals", 1),
                            next = null,
                        )
                    }
                }
            },
        ) { port ->
            val opts = testOptions(port, lkg).copy(reconcileInterval = Duration.ZERO)
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(datasets, opts, launch = testCatalogLaunch)
            subscriber.sync().assert().isEqualTo(2)
            datasets.all.map { it.name.name }.assert().containsExactlyInAnyOrder("orders", "items")

            // 503 on page 1 of due full sync -> falls back to 2-page incremental in same round.
            failPage = 1
            subscriber.sync().assert().isEqualTo(2)
            datasets.all.map { it.name.name }.assert().containsExactlyInAnyOrder("items", "lines")
            subscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)

            // 503 on page 2 of due full sync -> page 1's partial_only is discarded; 2-page incremental runs in same round.
            failPage = 2
            subscriber.sync().assert().isEqualTo(1)
            datasets.all.map { it.name.name }.assert().containsExactlyInAnyOrder("items", "lines", "totals")
            datasets[DatasetName.of("shop", "partial_only")].assert().isNull()
            subscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
        }
    }
}
