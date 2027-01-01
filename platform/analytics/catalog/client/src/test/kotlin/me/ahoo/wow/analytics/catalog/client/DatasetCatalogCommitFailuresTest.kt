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

package me.ahoo.wow.analytics.catalog.client

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.springframework.boot.health.contributor.Status
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Contract tests for listener commit-phase failures ([QueryDatasets.failedCommits]) in [DatasetCatalogSubscriber]:
 * a failed commit must not be marked applied, must degrade [datasetCatalogHealth] with class names only, must be retried
 * on the next sync, must still remove or restore file datasets on retirement/vanishing, and must avoid spinning full
 * polls on removal failures, which any poll retries (#11582).
 */
class DatasetCatalogCommitFailuresTest {
    private val now = AtomicLong(1_000_000L)
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = Instant.ofEpochMilli(now.get())
    }

    private fun testSubscriberOptions(
        precedence: DatasetPrecedence = DatasetPrecedence.FILE_FIRST,
    ): DatasetCatalogOptions = DatasetCatalogOptions(
        endpoint = "http://127.0.0.1:8080",
        pollInterval = Duration.ofSeconds(5),
        reconcileInterval = Duration.ofMinutes(5),
        precedence = precedence,
    )

    private fun fileDataset(name: String = "orders"): QueryDataset =
        QueryDataset.of(DatasetName.of("shop", name)) {
            tenant("tenant_id")
            title("From File")
            field("tenant_id") {}
        }

    private fun publication(
        name: String = "orders",
        version: Int = 1,
        status: String = "PUBLISHED",
    ): Publication = Publication(
        name = "shop.$name",
        context = "shop",
        dataset = name,
        title = "Orders v$version",
        schema = PublicationSchema(
            mapOf(
                "tenant_id" to PublicationField(),
                "amount" to PublicationField(),
            ),
        ),
        scope = PublicationScope(tenant = "tenant_id"),
        storage = PublicationStorage(backend = "clickhouse", table = "wow_datasets.ds_shop_${name}_v$version"),
        catalogVersion = version,
        status = status,
        updatedAt = version * 1_000L,
    )

    @Test
    fun `listener commit failure on put should degrade health, retry on next sync, and recover`(): Unit = runBlocking {
        val failCommit = AtomicBoolean(true)
        val datasets = QueryDatasets()
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) = Unit

                override fun prepare(change: QueryDatasetChange): () -> Unit = {
                    if (failCommit.get()) {
                        throw IllegalStateException("secret client gateway commit boom")
                    }
                }
            },
        )
        val seenSince = mutableListOf<Long?>()
        val pub = publication()
        val client = CatalogFeedClient { since ->
            seenSince += since
            CatalogFeedReading.Read(
                feed = PublicationFeed(cursor = now.get(), datasets = listOf(pub)),
                unread = emptyList(),
            )
        }
        val subscriber = DatasetCatalogSubscriber(
            datasets = datasets,
            options = testSubscriberOptions(),
            launch = testCatalogLaunch,
            client = client,
            clock = clock,
        )

        // First sync fails during listener commit: must NOT mark applied, must degrade health without raw message.
        subscriber.sync().assert().isEqualTo(0)
        subscriber.appliedCount.assert().isEqualTo(0)
        subscriber.commitFailures.assert().isEqualTo(1L)
        subscriber.refused.keys.assert().containsExactly(DatasetName.of("shop", "orders"))

        val degraded = datasetCatalogHealth(subscriber)
        degraded.status.assert().isEqualTo(Status("DEGRADED"))
        degraded.details["commitFailures"].assert().isEqualTo(1L)
        degraded.details["failedCommits"].assert().isEqualTo(
            mapOf("shop.orders" to IllegalStateException::class.java.name),
        )
        degraded.details.toString().assert().doesNotContain("secret client gateway commit boom")

        // Next poll (even before reconcileInterval) forces a full sync to retry and recover to UP.
        failCommit.set(false)
        now.addAndGet(5_000L)
        subscriber.sync().assert().isEqualTo(1)
        seenSince.assert().containsExactly(null, null)
        subscriber.appliedCount.assert().isEqualTo(1)
        subscriber.refused.assert().isEmpty()
        subscriber.failedCommits.assert().isEmpty()

        val recovered = datasetCatalogHealth(subscriber)
        recovered.status.assert().isEqualTo(Status.UP)
        recovered.details["commitFailures"].assert().isEqualTo(1L)
        recovered.details.containsKey("failedCommits").assert().isFalse()
        recovered.details["datasets"].assert().isEqualTo(1)
    }

    @Test
    fun `listener commit failure on removal should degrade health without spinning full polls and stay reported`(): Unit =
        runBlocking {
            val failRemove = AtomicBoolean(false)
            val datasets = QueryDatasets()
            datasets.listen(
                object : QueryDatasetListener {
                    override fun apply(change: QueryDatasetChange) = Unit

                    override fun prepare(change: QueryDatasetChange): () -> Unit = {
                        if (failRemove.get() && change is QueryDatasetChange.Removed) {
                            throw IllegalStateException("secret remove commit boom")
                        }
                    }
                },
            )
            val seenSince = mutableListOf<Long?>()
            var currentFeed = listOf(publication())
            val client = CatalogFeedClient { since ->
                seenSince += since
                CatalogFeedReading.Read(
                    feed = PublicationFeed(cursor = now.get(), datasets = currentFeed),
                    unread = emptyList(),
                )
            }
            val subscriber = DatasetCatalogSubscriber(
                datasets = datasets,
                options = testSubscriberOptions(),
                launch = testCatalogLaunch,
                client = client,
                clock = clock,
            )

            subscriber.sync().assert().isEqualTo(1)
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.UP)

            // Retire the dataset with a failing commit listener: health degrades, and next poll stays incremental.
            failRemove.set(true)
            currentFeed = listOf(publication(status = "RETIRED"))
            now.addAndGet(5_000L)
            subscriber.sync().assert().isEqualTo(0)

            val degraded = datasetCatalogHealth(subscriber)
            degraded.status.assert().isEqualTo(Status("DEGRADED"))
            degraded.details["failedCommits"].assert().isEqualTo(
                mapOf("shop.orders" to IllegalStateException::class.java.name),
            )
            degraded.details.toString().assert().doesNotContain("secret remove commit boom")

            // Poll before reconcileInterval stays incremental (does not spin full polls for an unretryable removal).
            currentFeed = emptyList()
            now.addAndGet(5_000L)
            subscriber.sync().assert().isEqualTo(0)
            seenSince.last().assert().isNotNull()

            // Full reconcile after reconcileInterval keeps the failed removal visible until resolved.
            now.addAndGet(Duration.ofMinutes(6).toMillis())
            subscriber.sync().assert().isEqualTo(0)
            seenSince.last().assert().isNull()
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status("DEGRADED"))
            subscriber.refused.keys.assert().containsExactly(DatasetName.of("shop", "orders"))

            // Publishing cleanly again clears the failure and returns health to UP.
            failRemove.set(false)
            currentFeed = listOf(publication(version = 2))
            now.addAndGet(5_000L)
            subscriber.sync().assert().isEqualTo(1)
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.UP)
            subscriber.refused.assert().isEmpty()
        }

    @Test
    fun `uncommitted dataset should still be removed on RETIRED or vanish from full feed`(): Unit = runBlocking {
        val failCommit = AtomicBoolean(true)
        val datasets = QueryDatasets()
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) = Unit

                override fun prepare(change: QueryDatasetChange): () -> Unit = {
                    if (failCommit.get()) {
                        throw IllegalStateException("secret put commit boom")
                    }
                }
            },
        )
        var currentFeed = listOf(publication("orders"), publication("items"))
        val client = CatalogFeedClient {
            CatalogFeedReading.Read(
                feed = PublicationFeed(cursor = now.get(), datasets = currentFeed),
                unread = emptyList(),
            )
        }
        val subscriber = DatasetCatalogSubscriber(
            datasets = datasets,
            options = testSubscriberOptions(),
            launch = testCatalogLaunch,
            client = client,
            clock = clock,
        )

        // Both fail commit on initial put: neither is applied, both are in registry and failedCommits.
        subscriber.sync().assert().isEqualTo(0)
        subscriber.appliedCount.assert().isEqualTo(0)
        datasets[DatasetName.of("shop", "orders")].assert().isNotNull()
        datasets[DatasetName.of("shop", "items")].assert().isNotNull()
        datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status("DEGRADED"))

        // Retire `orders` via RETIRED tombstone and let `items` vanish from the forced full feed: both must leave!
        failCommit.set(false)
        currentFeed = listOf(publication("orders", status = "RETIRED"))
        now.addAndGet(5_000L)
        subscriber.sync().assert().isEqualTo(2)
        datasets[DatasetName.of("shop", "orders")].assert().isNull()
        datasets[DatasetName.of("shop", "items")].assert().isNull()
        subscriber.failedCommits.assert().isEmpty()
        subscriber.refused.assert().isEmpty()
        datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.UP)
    }

    @Test
    fun `catalog-first uncommitted dataset should restore file dataset on RETIRED and vanish, retrying failed restore`(): Unit =
        runBlocking {
            val failCommit = AtomicBoolean(true)
            val datasets = QueryDatasets(listOf(fileDataset("orders"), fileDataset("items")))
            datasets.listen(
                object : QueryDatasetListener {
                    override fun apply(change: QueryDatasetChange) = Unit

                    override fun prepare(change: QueryDatasetChange): () -> Unit = {
                        if (failCommit.get()) {
                            throw IllegalStateException("secret catalog-first boom")
                        }
                    }
                },
            )
            var currentFeed = listOf(publication("orders"), publication("items"))
            val client = CatalogFeedClient {
                CatalogFeedReading.Read(
                    feed = PublicationFeed(cursor = now.get(), datasets = currentFeed),
                    unread = emptyList(),
                )
            }
            val subscriber = DatasetCatalogSubscriber(
                datasets = datasets,
                options = testSubscriberOptions(precedence = DatasetPrecedence.CATALOG_FIRST),
                launch = testCatalogLaunch,
                client = client,
                clock = clock,
            )

            // Initial put of catalog publications fails commit.
            subscriber.sync().assert().isEqualTo(0)
            subscriber.appliedCount.assert().isEqualTo(0)
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status("DEGRADED"))

            // First retirement/vanish attempt while listener still fails: file restoration also fails commit and stays retryable.
            currentFeed = listOf(publication("orders", status = "RETIRED"))
            now.addAndGet(5_000L)
            subscriber.sync().assert().isEqualTo(0)
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status("DEGRADED"))

            // Once listener stops failing, next poll forces full reconcile and cleanly restores both file datasets.
            failCommit.set(false)
            currentFeed = emptyList()
            now.addAndGet(5_000L)
            subscriber.sync().assert().isEqualTo(2)
            datasets[DatasetName.of("shop", "orders")]!!.title.assert().isEqualTo("From File")
            datasets[DatasetName.of("shop", "items")]!!.title.assert().isEqualTo("From File")
            subscriber.failedCommits.assert().isEmpty()
            subscriber.refused.assert().isEmpty()
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.UP)
        }

    @Test
    fun `listener commit failure on withheld publication should not mark applied and should recover`(): Unit =
        runBlocking {
            val failCommit = AtomicBoolean(true)
            val datasets = QueryDatasets()
            datasets.listen(
                object : QueryDatasetListener {
                    override fun apply(change: QueryDatasetChange) = Unit

                    override fun prepare(change: QueryDatasetChange): () -> Unit = {
                        if (failCommit.get()) {
                            throw IllegalStateException("secret withhold commit boom")
                        }
                    }
                },
            )
            val unreadablePub = publication().apply { captureUnknown("futureProtection", "strict") }
            val client = CatalogFeedClient {
                CatalogFeedReading.Read(
                    feed = PublicationFeed(cursor = now.get(), datasets = listOf(unreadablePub)),
                    unread = emptyList(),
                )
            }
            val subscriber = DatasetCatalogSubscriber(
                datasets = datasets,
                options = testSubscriberOptions(),
                launch = testCatalogLaunch,
                client = client,
                clock = clock,
            )

            subscriber.sync().assert().isEqualTo(0)
            subscriber.appliedCount.assert().isEqualTo(0)
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status("DEGRADED"))
            datasetCatalogHealth(subscriber).details.toString().assert().doesNotContain("secret withhold commit boom")

            failCommit.set(false)
            now.addAndGet(5_000L)
            subscriber.sync().assert().isEqualTo(1)
            subscriber.appliedCount.assert().isEqualTo(1)
            subscriber.failedCommits.assert().isEmpty()
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.UP)
        }

    @Test
    fun `listener commit failure on unread publication placeholder should retry on next sync and recover`(): Unit =
        runBlocking {
            val failCommit = AtomicBoolean(true)
            val datasets = QueryDatasets()
            datasets.listen(
                object : QueryDatasetListener {
                    override fun apply(change: QueryDatasetChange) = Unit

                    override fun prepare(change: QueryDatasetChange): () -> Unit = {
                        if (failCommit.get()) {
                            throw IllegalStateException("secret unread commit boom")
                        }
                    }
                },
            )
            val unread = UnreadPublication(DatasetName.of("shop", "orders"), "unsupported schema")
            val client = CatalogFeedClient {
                CatalogFeedReading.Read(
                    feed = PublicationFeed(cursor = now.get(), datasets = emptyList()),
                    unread = listOf(unread),
                )
            }
            val subscriber = DatasetCatalogSubscriber(
                datasets = datasets,
                options = testSubscriberOptions(),
                launch = testCatalogLaunch,
                client = client,
                clock = clock,
            )

            // First sync puts unavailable placeholder, commit fails -> DEGRADED, not marked unreadable.
            subscriber.sync().assert().isEqualTo(0)
            subscriber.failedCommits.assert().isEqualTo(
                mapOf(DatasetName.of("shop", "orders") to IllegalStateException::class.java.name),
            )
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status("DEGRADED"))
            datasetCatalogHealth(subscriber).details.toString().assert().doesNotContain("secret unread commit boom")

            // Next sync retries the placeholder despite datasets[name].unavailable already matching, and recovers to UP.
            failCommit.set(false)
            now.addAndGet(5_000L)
            subscriber.sync().assert().isEqualTo(1)
            subscriber.failedCommits.assert().isEmpty()
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.UP)
            datasets[DatasetName.of("shop", "orders")]!!.unavailable.assert().isEqualTo(
                DatasetCatalogSubscriber.UNREADABLE_PUBLICATION,
            )
        }

    @Test
    fun `a refused withdrawal in prepare should be retried and not stop the rest of the feed`(): Unit = runBlocking {
        val refuseRemove = AtomicBoolean(false)
        val datasets = QueryDatasets()
        datasets.listen(
            object : QueryDatasetListener {
                override fun validate(change: QueryDatasetChange) {
                    if (refuseRemove.get() && change is QueryDatasetChange.Removed) {
                        error("listener refused removal in prepare")
                    }
                }

                override fun apply(change: QueryDatasetChange) = Unit
            },
        )
        var currentFeed = listOf(publication("orders"))
        val client = CatalogFeedClient {
            CatalogFeedReading.Read(
                feed = PublicationFeed(cursor = now.get(), datasets = currentFeed),
                unread = emptyList(),
            )
        }
        val subscriber = DatasetCatalogSubscriber(
            datasets = datasets,
            options = testSubscriberOptions(),
            launch = testCatalogLaunch,
            client = client,
            clock = clock,
        )
        subscriber.sync().assert().isEqualTo(1)

        // First withdrawal refused in prepare: must not throw/abort feed, must not keep the dataset served, must keep the
        // removal tracked as not followed, other dataset applied.
        refuseRemove.set(true)
        currentFeed = listOf(publication("orders", status = "RETIRED"), publication("items"))
        now.addAndGet(5_000L)
        subscriber.sync().assert().isEqualTo(1)
        datasets[DatasetName.of("shop", "items")].assert().isNotNull()
        datasets[DatasetName.of("shop", "orders")].assert().isNull()
        subscriber.refused.keys.assert().containsExactly(DatasetName.of("shop", "orders"))
        subscriber.failedCommits.keys.assert().containsExactly(DatasetName.of("shop", "orders"))

        // Once listener accepts removal, next sync makes it again and every listener follows it.
        refuseRemove.set(false)
        currentFeed = emptyList()
        now.addAndGet(5_000L)
        subscriber.sync().assert().isEqualTo(1)
        datasets[DatasetName.of("shop", "orders")].assert().isNull()
        subscriber.refused.assert().isEmpty()
        subscriber.failedCommits.assert().isEmpty()
    }

    @Test
    fun `a full reconciliation should recover from a future-skewed cursor`(): Unit = runBlocking {
        val datasets = QueryDatasets()
        val seenSince = mutableListOf<Long?>()
        var feedCursor = now.get() + Duration.ofHours(2).toMillis()
        val client = CatalogFeedClient { since ->
            seenSince += since
            CatalogFeedReading.Read(
                feed = PublicationFeed(cursor = feedCursor, datasets = listOf(publication("orders"))),
                unread = emptyList(),
            )
        }
        val subscriber = DatasetCatalogSubscriber(
            datasets = datasets,
            options = testSubscriberOptions(),
            launch = testCatalogLaunch,
            client = client,
            clock = clock,
        )
        subscriber.sync()
        // Advance past reconcileInterval with future record gone (normal feed cursor).
        now.addAndGet(Duration.ofMinutes(6).toMillis())
        feedCursor = now.get()
        subscriber.sync()
        // Next incremental poll must use the recovered normal cursor, not the future one.
        now.addAndGet(5_000L)
        subscriber.sync()
        seenSince.last().assert().isEqualTo(feedCursor)
    }

    @Test
    fun `when full feeds are refused, an incremental poll still delivers withdrawals without removing other datasets`(): Unit =
        runBlocking {
            val datasets = QueryDatasets()
            var fullRefused = false
            var incrementalFeed = emptyList<Publication>()
            val client = CatalogFeedClient { since ->
                if (since == null && fullRefused) {
                    throw java.io.IOException("HTTP 503 full feed unavailable")
                }
                val list = if (since == null) listOf(publication("orders"), publication("items")) else incrementalFeed
                CatalogFeedReading.Read(
                    feed = PublicationFeed(
                        cursor = now.get(),
                        incremental = since != null,
                        datasets = list,
                    ),
                    unread = emptyList(),
                )
            }
            val subscriber = DatasetCatalogSubscriber(
                datasets = datasets,
                options = testSubscriberOptions(),
                launch = testCatalogLaunch,
                client = client,
                clock = clock,
            )
            subscriber.sync().assert().isEqualTo(2)

            // Full reconcile is due and refused: subscriber falls back to incremental, delivers RETIRED for orders,
            // keeps items, keeps degraded visible, and keeps full reconcile due.
            fullRefused = true
            incrementalFeed = listOf(publication("orders", status = "RETIRED"))
            now.addAndGet(Duration.ofMinutes(6).toMillis())
            subscriber.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")].assert().isNull()
            datasets[DatasetName.of("shop", "items")].assert().isNotNull()
            subscriber.degraded.assert().isNotNull()
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status("DEGRADED"))
        }
}
