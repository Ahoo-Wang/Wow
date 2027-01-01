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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.health.contributor.Status
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * A dataset the node must stop serving, or serve less of, and that a listener of its datasets keeps it from: tried again
 * at the next sync, whether the listener refuses the change or fails to commit it.
 */
class DatasetCatalogWithdrawalRetryTest {
    /** When a listener stands in the way of a change: before it is made, or once it is. */
    enum class Hindrance { PREPARE, COMMIT }

    private val orders = DatasetName.of("shop", "orders")
    private var now = 1_000_000L
    private val clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }

    private var refuses: (QueryDatasetChange) -> Boolean = { false }
    private var fails: (QueryDatasetChange) -> Boolean = { false }
    private var feed: List<Publication> = emptyList()
    private var unread: List<UnreadPublication> = emptyList()
    private val seenSince = mutableListOf<Long?>()

    private fun following(datasets: QueryDatasets, precedence: DatasetPrecedence = DatasetPrecedence.FILE_FIRST) =
        DatasetCatalogSubscriber(
            datasets = datasets,
            options = DatasetCatalogOptions(
                endpoint = "http://catalog",
                reconcileInterval = Duration.ofMinutes(5),
                precedence = precedence,
            ),
            launch = testCatalogLaunch,
            client = CatalogFeedClient { since ->
                seenSince += since
                CatalogFeedReading.Read(
                    PublicationFeed(cursor = now, incremental = since != null, datasets = feed),
                    unread,
                )
            },
            clock = clock,
        )

    private fun listened(vararg files: QueryDataset) = QueryDatasets(files.toList()).apply {
        listen(
            object : QueryDatasetListener {
                override fun validate(change: QueryDatasetChange) = check(!refuses(change)) { "refused" }

                override fun apply(change: QueryDatasetChange) = check(!fails(change)) { "failed" }
            },
        )
    }

    /** Has the listener stand in the way of the changes [of] matches, at [hindrance]; the others it refuses stay. */
    private fun hinder(hindrance: Hindrance, of: (QueryDatasetChange) -> Boolean) {
        val refused = refuses
        when (hindrance) {
            Hindrance.PREPARE -> refuses = { refused(it) || of(it) }
            Hindrance.COMMIT -> fails = of
        }
    }

    private suspend fun DatasetCatalogSubscriber.poll(): Int {
        now += 5_000L
        return sync()
    }

    private fun assertRecovered(subscriber: DatasetCatalogSubscriber) {
        subscriber.failedCommits.assert().isEmpty()
        datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status.UP)
    }

    @Test
    fun `a removal a listener failed to commit should be made again at the next poll, which stays incremental`(): Unit =
        runBlocking {
            val datasets = listened()
            val subscriber = following(datasets)
            feed = listOf(shopPublication())
            subscriber.sync().assert().isEqualTo(1)

            fails = { it is QueryDatasetChange.Removed }
            feed = listOf(shopPublication(status = STATUS_RETIRED))
            subscriber.poll().assert().isEqualTo(0)
            datasets[orders].assert().isNull()
            datasetCatalogHealth(subscriber).status.assert().isEqualTo(Status("DEGRADED"))

            fails = { false }
            feed = emptyList()
            subscriber.poll().assert().isEqualTo(1)
            seenSince.last().assert().isNotNull()
            subscriber.refused.assert().isEmpty()
            assertRecovered(subscriber)
            subscriber.poll().assert().isEqualTo(0)
        }

    @ParameterizedTest
    @EnumSource(Hindrance::class)
    fun `a file's dataset a listener kept from being served again should be at the next poll`(
        hindrance: Hindrance,
    ): Unit = runBlocking {
        val file = QueryDataset.of(orders) {
            tenant("tenant_id")
            title("From File")
            field("tenant_id") {}
        }
        val datasets = listened(file)
        val subscriber = following(datasets, DatasetPrecedence.CATALOG_FIRST)
        feed = listOf(shopPublication())
        subscriber.sync().assert().isEqualTo(1)

        hinder(hindrance) { it.dataset.title == "From File" }
        feed = listOf(shopPublication(status = STATUS_RETIRED), shopPublication("items"))
        // The rest of the feed goes on.
        subscriber.poll().assert().isEqualTo(1)
        datasets[DatasetName.of("shop", "items")].assert().isNotNull()
        subscriber.refused.keys.assert().containsExactly(orders)

        refuses = { false }
        fails = { false }
        feed = emptyList()
        subscriber.poll().assert().isEqualTo(1)
        seenSince.last().assert().isNotNull()
        datasets[orders]!!.title.assert().isEqualTo("From File")
        subscriber.refused.assert().isEmpty()
        assertRecovered(subscriber)
    }

    @ParameterizedTest
    @EnumSource(Hindrance::class)
    fun `a dataset published again should be withdrawn no more`(hindrance: Hindrance): Unit = runBlocking {
        val datasets = listened()
        val subscriber = following(datasets)
        feed = listOf(shopPublication())
        subscriber.sync()
        hinder(hindrance) { it is QueryDatasetChange.Removed }
        feed = listOf(shopPublication(status = STATUS_RETIRED))
        subscriber.poll().assert().isEqualTo(0)

        feed = listOf(shopPublication(version = 2))
        subscriber.poll().assert().isEqualTo(1)
        feed = emptyList()
        subscriber.poll().assert().isEqualTo(0)
        datasets[orders]!!.title.assert().isEqualTo("orders v2")
        subscriber.refused.assert().isEmpty()
        assertRecovered(subscriber)
    }

    /** What a listener that takes no unavailable dataset refuses: the node removes the name instead. */
    private val unavailable = { change: QueryDatasetChange ->
        change !is QueryDatasetChange.Removed && change.dataset.unavailable != null
    }

    @ParameterizedTest
    @EnumSource(Hindrance::class)
    fun `a withheld dataset a listener kept from being removed should be at the next poll`(
        hindrance: Hindrance,
    ): Unit = runBlocking {
        val datasets = listened()
        val subscriber = following(datasets)
        feed = listOf(shopPublication())
        subscriber.sync().assert().isEqualTo(1)

        refuses = unavailable
        hinder(hindrance) { it is QueryDatasetChange.Removed }
        feed = listOf(shopPublication(version = 2).apply { captureUnknown("futureProtection", "strict") })
        subscriber.poll().assert().isEqualTo(0)
        // Not taken for withheld: the node, or a listener, may serve what was served before.
        subscriber.appliedCount.assert().isEqualTo(0)
        subscriber.refused.keys.assert().containsExactly(orders)

        refuses = unavailable
        fails = { false }
        subscriber.poll().assert().isEqualTo(1)
        seenSince.last().assert().isNull()
        datasets[orders].assert().isNull()
        subscriber.appliedCount.assert().isEqualTo(1)
        subscriber.refused.keys.assert().containsExactly(orders)
        assertRecovered(subscriber)
        subscriber.poll().assert().isEqualTo(0)
    }

    @ParameterizedTest
    @EnumSource(Hindrance::class)
    fun `a dataset whose publication does not read, kept from being removed, should be at the next poll`(
        hindrance: Hindrance,
    ): Unit = runBlocking {
        val datasets = listened()
        val subscriber = following(datasets)
        feed = listOf(shopPublication())
        subscriber.sync().assert().isEqualTo(1)

        refuses = unavailable
        hinder(hindrance) { it is QueryDatasetChange.Removed }
        feed = emptyList()
        unread = listOf(UnreadPublication(orders, "unsupported schema"))
        subscriber.poll().assert().isEqualTo(0)
        subscriber.refused.keys.assert().containsExactly(orders)

        refuses = unavailable
        fails = { false }
        subscriber.poll().assert().isEqualTo(1)
        datasets[orders].assert().isNull()
        subscriber.refused.getValue(orders).assert().contains("unsupported schema")
        assertRecovered(subscriber)
    }
}
