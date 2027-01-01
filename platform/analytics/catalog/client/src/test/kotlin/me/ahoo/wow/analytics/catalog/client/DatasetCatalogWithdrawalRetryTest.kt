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

import kotlinx.coroutines.CancellationException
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
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.health.contributor.Status
import java.nio.file.Path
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

    /** What the listener throws of a change before it is made, other than its refusals. */
    private var throws: (QueryDatasetChange) -> Exception? = { null }
    private var feed: List<Publication> = emptyList()
    private var unread: List<UnreadPublication> = emptyList()
    private val seenSince = mutableListOf<Long?>()

    private fun options(precedence: DatasetPrecedence = DatasetPrecedence.FILE_FIRST, lkg: Path? = null) =
        DatasetCatalogOptions(
            endpoint = "http://catalog",
            reconcileInterval = Duration.ofMinutes(5),
            lkgPath = lkg,
            precedence = precedence,
        )

    private fun following(
        datasets: QueryDatasets,
        precedence: DatasetPrecedence = DatasetPrecedence.FILE_FIRST,
        lkg: Path? = null,
    ) = DatasetCatalogSubscriber(
        datasets = datasets,
        options = options(precedence, lkg),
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

    /** The publications of the copy saved at [lkg]. */
    private fun saved(lkg: Path): List<Publication> =
        DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(lkg, options(lkg = lkg))).load()!!.datasets

    private fun fileOrders(): QueryDataset = QueryDataset.of(orders) {
        tenant("tenant_id")
        title("From File")
        field("tenant_id") {}
    }

    /** A publication of `orders` this node cannot read the protection of. */
    private fun undecodable(version: Int): Publication =
        shopPublication(version = version).apply { captureUnknown("futureProtection", "strict") }

    private fun listened(vararg files: QueryDataset) = QueryDatasets(files.toList()).apply {
        listen(
            object : QueryDatasetListener {
                override fun validate(change: QueryDatasetChange) {
                    throws(change)?.let { throw it }
                    check(!refuses(change)) { "refused" }
                }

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
        val datasets = listened(fileOrders())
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
        feed = listOf(undecodable(version = 2))
        subscriber.poll().assert().isEqualTo(0)
        // Not taken for withheld: a listener may serve what was served before.
        datasets[orders].assert().isNull()
        subscriber.appliedCount.assert().isEqualTo(0)
        subscriber.refused.keys.assert().containsExactly(orders)

        refuses = unavailable
        fails = { false }
        subscriber.poll().assert().isEqualTo(1)
        // Any poll makes it again: none is a full one for it.
        seenSince.last().assert().isNotNull()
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

    /** Has [subscriber], which serves `orders`, withhold it for what the feed says, where the listener takes neither. */
    private suspend fun keepFromDropping(subscriber: DatasetCatalogSubscriber, hindrance: Hindrance) {
        refuses = unavailable
        hinder(hindrance) { it is QueryDatasetChange.Removed }
        subscriber.poll().assert().isEqualTo(0)
        feed = emptyList()
        unread = emptyList()
    }

    /** Has the listener take every removal, and no unavailable dataset still. */
    private fun letDrop() {
        refuses = unavailable
        fails = { false }
    }

    @ParameterizedTest
    @EnumSource(Hindrance::class)
    fun `a withheld dataset should be dropped again by polls that say nothing of it, none of them a full one`(
        hindrance: Hindrance,
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val lkg = tempDir.resolve("lkg.json")
        val datasets = listened()
        val subscriber = following(datasets, lkg = lkg)
        feed = listOf(shopPublication())
        subscriber.sync().assert().isEqualTo(1)
        saved(lkg).map { it.catalogVersion }.assert().containsExactly(1)
        seenSince.clear()

        val withheld = undecodable(version = 2)
        feed = listOf(withheld)
        keepFromDropping(subscriber, hindrance)
        // What a listener may serve still is not what a restart serves.
        saved(lkg).assert().isEmpty()
        subscriber.poll().assert().isEqualTo(0)
        saved(lkg).assert().isEmpty()

        letDrop()
        subscriber.poll().assert().isEqualTo(1)
        seenSince.assert().hasSize(3).doesNotContainNull()
        datasets[orders].assert().isNull()
        // Withheld now, and refused for that, not for what the listener refused.
        saved(lkg).map { it.catalogVersion }.assert().containsExactly(2)
        subscriber.refused.getValue(orders).assert()
            .contains((PublicationCodec.decode(withheld) as DecodedPublication.Withheld).reason)
        assertRecovered(subscriber)
        subscriber.poll().assert().isEqualTo(0)
    }

    @ParameterizedTest
    @EnumSource(Hindrance::class)
    fun `a dataset whose publication does not read should be dropped again by a poll that says nothing of it`(
        hindrance: Hindrance,
    ): Unit = runBlocking {
        val datasets = listened()
        val subscriber = following(datasets)
        feed = listOf(shopPublication())
        subscriber.sync().assert().isEqualTo(1)
        feed = emptyList()
        unread = listOf(UnreadPublication(orders, "unsupported schema"))
        keepFromDropping(subscriber, hindrance)

        letDrop()
        subscriber.poll().assert().isEqualTo(1)
        seenSince.last().assert().isNotNull()
        datasets[orders].assert().isNull()
        subscriber.appliedCount.assert().isEqualTo(0)
        subscriber.refused.getValue(orders).assert().contains("unsupported schema")
        assertRecovered(subscriber)
    }

    @ParameterizedTest
    @EnumSource(Hindrance::class)
    fun `a dataset to drop should be served once it is published anew, and leave once it is retired`(
        hindrance: Hindrance,
    ): Unit = runBlocking {
        val datasets = listened()
        val subscriber = following(datasets)
        feed = listOf(shopPublication())
        subscriber.sync()
        feed = listOf(undecodable(version = 2))
        keepFromDropping(subscriber, hindrance)
        feed = listOf(shopPublication(version = 3))
        subscriber.poll().assert().isEqualTo(1)
        feed = emptyList()
        letDrop()
        subscriber.poll().assert().isEqualTo(0)
        datasets[orders]!!.title.assert().isEqualTo("orders v3")
        subscriber.refused.assert().isEmpty()
        assertRecovered(subscriber)

        feed = listOf(undecodable(version = 4))
        keepFromDropping(subscriber, hindrance)
        letDrop()
        feed = listOf(shopPublication(version = 4, status = STATUS_RETIRED))
        subscriber.poll().assert().isEqualTo(1)
        datasets[orders].assert().isNull()
        subscriber.refused.assert().isEmpty()
        assertRecovered(subscriber)
    }

    @Test
    fun `a publication a listener refuses should not bring back what the one before it withheld`(): Unit = runBlocking {
        val datasets = listened()
        val subscriber = following(datasets)
        feed = listOf(shopPublication())
        subscriber.sync()
        feed = listOf(undecodable(version = 2))
        keepFromDropping(subscriber, Hindrance.PREPARE)
        datasets[orders].assert().isNull()
        subscriber.failedCommits.keys.assert().containsExactly(orders)

        // The drop is made again in the sync that refuses the publication after it, which is what is listed then.
        refuses = { it !is QueryDatasetChange.Removed }
        feed = listOf(shopPublication(version = 3))
        subscriber.poll().assert().isEqualTo(1)
        subscriber.failedCommits.assert().isEmpty()
        feed = emptyList()
        subscriber.poll().assert().isEqualTo(0)
        datasets[orders].assert().isNull()
        subscriber.refused.assert().isEqualTo(mapOf(orders to "refused"))
    }

    /** What the feed has the node do with the dataset `orders` it serves. */
    enum class Change { PUT, WITHHOLD, UNREAD, REMOVE, RESTORE_FILE }

    private fun publish(change: Change) {
        feed = when (change) {
            Change.PUT -> listOf(shopPublication(version = 2))
            Change.WITHHOLD -> listOf(undecodable(version = 2))
            Change.UNREAD -> emptyList()
            Change.REMOVE, Change.RESTORE_FILE -> listOf(shopPublication(status = STATUS_RETIRED))
        }
        unread = if (change == Change.UNREAD) listOf(UnreadPublication(orders, "unsupported schema")) else emptyList()
    }

    @ParameterizedTest
    @EnumSource(Change::class)
    fun `a cancellation or a fatal error should end the sync, not be taken for a listener's refusal`(
        change: Change,
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        listOf(
            CancellationException("cancelled"),
            IllegalStateException(OutOfMemoryError("fatal")),
            IllegalArgumentException("refused").apply { addSuppressed(OutOfMemoryError("fatal")) },
        ).forEachIndexed { index, thrown ->
            val lkg = tempDir.resolve("lkg-$index.json")
            val restores = change == Change.RESTORE_FILE
            val datasets = if (restores) listened(fileOrders()) else listened()
            val precedence = if (restores) DatasetPrecedence.CATALOG_FIRST else DatasetPrecedence.FILE_FIRST
            val subscriber = following(datasets, precedence, lkg)
            feed = listOf(shopPublication())
            unread = emptyList()
            subscriber.sync().assert().isEqualTo(1)
            val cursor = now

            var asked = 0
            throws = {
                asked++
                thrown
            }
            publish(change)
            val ended = assertThrows<Throwable> { subscriber.poll() }
            if (thrown is CancellationException) {
                ended.assert().isSameAs(thrown)
            } else {
                ended.assert().isInstanceOf(OutOfMemoryError::class.java)
            }
            // Nothing is tried in place of the change, and nothing of it is kept.
            asked.assert().describedAs(thrown.toString()).isEqualTo(1)
            datasets[orders]!!.title.assert().isEqualTo("orders v1")
            subscriber.refused.assert().isEmpty()
            saved(lkg).map { it.catalogVersion }.assert().containsExactly(1)

            // The next poll starts from where the last whole one ended.
            throws = { null }
            subscriber.poll().assert().describedAs(thrown.toString()).isEqualTo(1)
            seenSince.last().assert().isEqualTo(cursor)
        }
    }

    @Test
    fun `a listener's refusal of any kind should leave the other datasets of the feed to be served`(): Unit =
        runBlocking {
            val datasets = listened()
            val subscriber = following(datasets)
            throws = { change ->
                UnsupportedOperationException("no such dataset here").takeIf { change.dataset.name == orders }
            }
            feed = listOf(shopPublication(), shopPublication("items"))
            subscriber.sync().assert().isEqualTo(1)
            datasets[orders].assert().isNull()
            datasets[DatasetName.of("shop", "items")].assert().isNotNull()
            subscriber.refused.keys.assert().containsExactly(orders)

            throws = { null }
            subscriber.poll().assert().isEqualTo(1)
            datasets[orders].assert().isNotNull()
            subscriber.refused.assert().isEmpty()
        }

    @Test
    fun `explicit unavailable publication refused in prepare should remove dataset rather than keeping older version served`(): Unit =
        runBlocking {
            val datasets = listened()
            val subscriber = following(datasets)
            feed = listOf(shopPublication(version = 1))
            subscriber.sync().assert().isEqualTo(1)
            datasets[orders]!!.unavailable.assert().isNull()

            refuses = unavailable
            feed = listOf(shopPublication(version = 1).copy(status = "NEEDS_REVISION", unavailable = "needs revision"))
            subscriber.poll().assert().isEqualTo(1)
            datasets[orders].assert().isNull()
            subscriber.refused.keys.assert().containsExactly(orders)
        }

    @Test
    fun `pending removal should still be retried while replacement publication keeps failing prepare`(): Unit =
        runBlocking {
            val datasets = listened()
            val listenerRemovals = mutableListOf<DatasetName>()
            datasets.listen(
                object : QueryDatasetListener {
                    override fun apply(change: QueryDatasetChange) {
                        if (change is QueryDatasetChange.Removed) listenerRemovals += change.dataset.name
                    }
                },
            )
            val subscriber = following(datasets)
            feed = listOf(shopPublication(version = 1))
            subscriber.sync().assert().isEqualTo(1)

            fails = { it is QueryDatasetChange.Removed }
            feed = listOf(shopPublication(version = 1, status = STATUS_RETIRED))
            subscriber.poll().assert().isEqualTo(0)
            subscriber.failedCommits.keys.assert().containsExactly(orders)

            // Removal listener stops failing, while replacement v2 fails prepare repeatedly.
            fails = { false }
            refuses = { it !is QueryDatasetChange.Removed }
            listenerRemovals.clear()
            feed = listOf(shopPublication(version = 2))
            subscriber.poll()
            datasets[orders].assert().isNull()
            subscriber.failedCommits.assert().isEmpty()
            listenerRemovals.assert().containsExactly(orders)
            subscriber.refused.keys.assert().containsExactly(orders)
        }
}
