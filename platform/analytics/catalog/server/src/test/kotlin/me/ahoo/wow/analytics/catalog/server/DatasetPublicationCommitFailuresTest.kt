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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.health.contributor.Status
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

/**
 * What becomes of a publication a listener of the node's datasets, such as its gateways, fails to commit
 * ([QueryDatasets.failedCommits]): the watcher takes it for no change applied, makes it again and says so in its health
 * until every listener followed (#11582).
 */
class DatasetPublicationCommitFailuresTest {
    /** When the listener stands in the way of a change: before it is made, or once it is. */
    enum class Hindrance { PREPARE, COMMIT }

    private var rows: List<Snapshot<DatasetState>> = emptyList()
    private var freshness = ReadFreshness.CURRENT
    private val api: NodeQueryApi = run {
        val unbounded = mockk<TrustedQueries>()
        every { unbounded.observing(any()) } answers {
            firstArg<FreshnessListener>().read(freshness)
            unbounded
        }
        every { unbounded.snapshots(DatasetState::class.java).list(any()) } answers { flowOf(*rows.toTypedArray()) }
        mockk { every { trusted().unbounded() } returns unbounded }
    }
    private var now = 1_000_000L
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }

    /** Whether the listener fails each commit. */
    private var failing = false

    /** Whether the listener refuses each change. */
    private var refusing = false

    /** Whether the listener takes a dataset that is unavailable. */
    private var takesUnavailable = true
    private val datasets = QueryDatasets().also {
        it.listen(
            object : QueryDatasetListener {
                override fun validate(change: QueryDatasetChange) {
                    check(!refusing) { "secret gateway refusal" }
                    val unavailable = change !is QueryDatasetChange.Removed && change.dataset.unavailable != null
                    check(takesUnavailable || !unavailable) {
                        "secret gateway refusal of an unavailable dataset"
                    }
                }

                override fun apply(change: QueryDatasetChange) = check(!failing) { "secret gateway failure" }
            },
        )
    }

    /** Has the listener stand in the way of every change at [hindrance], or of none. */
    private fun hinder(hindrance: Hindrance?) {
        refusing = hindrance == Hindrance.PREPARE
        failing = hindrance == Hindrance.COMMIT
    }
    private val watcher = DatasetPublicationWatcher(
        { api },
        datasets,
        Duration.ofSeconds(5),
        Duration.ofMinutes(5),
        testCatalogServerLaunch,
        clock,
    )
    private val indicator = AnalyticsCatalogConfiguration().datasetPublicationsHealthIndicator(watcher)

    private fun health() = indicator.health(true)!!.also { it.details.toString().assert().doesNotContain("secret") }

    /** The dataset `shop.orders`, last changed now, at [version]. */
    private fun orders(
        version: Int,
        retired: Boolean = false,
        metrics: List<DatasetMetric> = emptyList(),
    ): Snapshot<DatasetState> {
        val definition =
            DatasetDefinition(listOf(DatasetSource("o", "s")), "o", listOf(DatasetColumn("note", from = "o.n")))
        val state = DatasetState().apply {
            onSourcing(DatasetDrafted("shop", "orders", definition, listOf("s")))
            (1..version).forEach { onSourcing(DatasetPublished(artifact(it, metrics), definition)) }
            if (retired) onSourcing(DatasetRetired(version))
        }
        val ref = AnalyticsCatalogContract.Dataset.TYPE.ref(AnalyticsCatalogContext.TENANT_ID, ORDERS.toString())
        return Snapshot.of(ref, version, Scope.NONE, emptyMap(), false, null, 0, now, state)
    }

    private fun artifact(version: Int, metrics: List<DatasetMetric>) = DatasetArtifact(
        context = "shop",
        name = "orders",
        version = version,
        database = "wow_datasets",
        view = "ds_shop_orders_v$version",
        ddl = "CREATE OR REPLACE VIEW ...",
        scope = DatasetScope(tenant = "tenant_id"),
        fields = listOf(DatasetField("note")),
        sources = listOf("s"),
        sourceColumns = emptyList(),
        metrics = metrics,
    )

    @Test
    fun `a dataset whose commit failed is put again at the next read, and its health recovers once it commits`(): Unit =
        runBlocking {
            rows = listOf(orders(1))
            watcher.sync().assert().isEqualTo(1)
            health().let {
                it.status.assert().isEqualTo(Status.UP)
                it.details.keys.assert().doesNotContain("commitFailures", "failedCommits")
            }

            failing = true
            rows = listOf(orders(2))
            watcher.sync().assert().isEqualTo(0)
            watcher.refused.assert().isEqualTo(mapOf(ORDERS to FAILURE))
            watcher.failedCommits.assert().isEqualTo(mapOf(ORDERS to FAILURE))
            health().let {
                it.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
                it.details["commitFailures"].assert().isEqualTo(1L)
                it.details["failedCommits"].assert().isEqualTo(mapOf("shop.orders" to FAILURE))
            }
            // Not taken for applied: the same publication is put at each read, and so is the version before it.
            watcher.sync().assert().isEqualTo(0)
            watcher.commitFailures.assert().isEqualTo(2L)

            failing = false
            rows = listOf(orders(1))
            watcher.sync().assert().isEqualTo(1)
            datasets[ORDERS]!!.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_orders_v1")
            watcher.refused.assert().isEmpty()
            health().let {
                it.status.assert().isEqualTo(Status.UP)
                it.details["commitFailures"].assert().isEqualTo(2L)
                it.details.containsKey("failedCommits").assert().isFalse()
            }
            watcher.sync().assert().isEqualTo(0)
        }

    @Test
    fun `a dataset whose only commit failed still leaves the node once it is retired`(): Unit = runBlocking {
        failing = true
        rows = listOf(orders(1))
        watcher.sync().assert().isEqualTo(0)
        datasets[ORDERS].assert().isNotNull()

        failing = false
        rows = listOf(orders(1, retired = true))
        watcher.sync().assert().isEqualTo(1)
        datasets[ORDERS].assert().isNull()
        watcher.refused.assert().isEmpty()
        watcher.failedCommits.assert().isEmpty()
    }

    @Test
    fun `a removal a listener did not follow should be made again at the next read that would remove it`(): Unit =
        runBlocking {
            // Retired, which each read lists, or gone from the datasets, which a reconcile finds.
            listOf(listOf(orders(1, retired = true)), emptyList()).forEach { removed ->
                failing = false
                rows = listOf(orders(1))
                now += Duration.ofMinutes(5).toMillis()
                watcher.sync().assert().isEqualTo(1)

                failing = true
                rows = removed
                now += Duration.ofMinutes(5).toMillis()
                watcher.sync().assert().isEqualTo(0)
                datasets[ORDERS].assert().isNull()
                health().status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)

                failing = false
                now += Duration.ofMinutes(5).toMillis()
                watcher.sync().assert().isEqualTo(1)
                watcher.failedCommits.assert().isEmpty()
                watcher.refused.assert().isEmpty()
                health().status.assert().isEqualTo(Status.UP)
                watcher.sync().assert().isEqualTo(0)
            }
        }

    @Test
    fun `a removal or a withholding a listener did not follow stays refused until the dataset is served again`(): Unit =
        runBlocking {
            rows = listOf(orders(1))
            watcher.sync().assert().isEqualTo(1)

            failing = true
            rows = listOf(orders(1, retired = true))
            watcher.sync().assert().isEqualTo(0)
            datasets[ORDERS].assert().isNull()
            // Neither the next read of the retired dataset nor a reconcile without it forgets the failure.
            watcher.sync().assert().isEqualTo(0)
            now += Duration.ofMinutes(5).toMillis()
            rows = emptyList()
            watcher.sync().assert().isEqualTo(0)
            watcher.refused.keys.assert().containsExactly(ORDERS)
            health().status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)

            // A withholding the listener does not follow is made again at the next read.
            rows = listOf(orders(2, metrics = listOf(UNREADABLE)))
            watcher.sync().assert().isEqualTo(0)
            datasets[ORDERS]!!.unavailable.assert().isEqualTo(DatasetPublicationWatcher.UNREADABLE_PUBLICATION)
            watcher.failedCommits.keys.assert().containsExactly(ORDERS)

            failing = false
            watcher.sync().assert().isEqualTo(1)
            watcher.failedCommits.assert().isEmpty()
            // Followed now, and refused still, for what the node cannot read.
            watcher.refused.keys.assert().containsExactly(ORDERS)
            rows = listOf(orders(3))
            watcher.sync().assert().isEqualTo(1)
            watcher.refused.assert().isEmpty()
            health().status.assert().isEqualTo(Status.UP)
        }

    private fun assertGone() {
        datasets[ORDERS].assert().isNull()
        watcher.refused.assert().isEmpty()
        watcher.failedCommits.assert().isEmpty()
    }

    @ParameterizedTest
    @EnumSource(Hindrance::class)
    fun `a dataset found gone, which a listener kept, should leave at the next read, though that lists none`(
        hindrance: Hindrance,
    ): Unit = runBlocking {
        // The next read is of the changes alone: a full one is not due, or cannot be made.
        listOf(ReadFreshness.CURRENT, ReadFreshness.REBUILDING, ReadFreshness.BEHIND).forEach { next ->
            freshness = ReadFreshness.CURRENT
            rows = listOf(orders(1))
            now += RECONCILE
            watcher.sync().assert().isEqualTo(1)

            hinder(hindrance)
            rows = emptyList()
            now += RECONCILE
            watcher.sync().assert().isEqualTo(0)
            watcher.refused.keys.assert().containsExactly(ORDERS)

            hinder(null)
            freshness = next
            now += if (next == ReadFreshness.CURRENT) 5_000L else RECONCILE
            watcher.sync().assert().describedAs(next.wire).isEqualTo(1)
            assertGone()
            watcher.sync().assert().isEqualTo(0)
        }
    }

    @ParameterizedTest
    @EnumSource(Hindrance::class)
    fun `a retired dataset a listener kept should be removed again at every read until it leaves`(
        hindrance: Hindrance,
    ): Unit = runBlocking {
        rows = listOf(orders(1))
        watcher.sync().assert().isEqualTo(1)

        freshness = ReadFreshness.REBUILDING
        hinder(hindrance)
        rows = listOf(orders(1, retired = true))
        now += RECONCILE
        watcher.sync().assert().isEqualTo(0)
        rows = emptyList()
        now += RECONCILE
        watcher.sync().assert().isEqualTo(0)
        watcher.refused.keys.assert().containsExactly(ORDERS)

        hinder(null)
        now += 5_000
        watcher.sync().assert().isEqualTo(1)
        assertGone()
    }

    @ParameterizedTest
    @EnumSource(Hindrance::class)
    fun `a dataset served anew should not leave for a removal a listener kept from being made`(
        hindrance: Hindrance,
    ): Unit = runBlocking {
        rows = listOf(orders(1))
        watcher.sync().assert().isEqualTo(1)
        hinder(hindrance)
        rows = emptyList()
        now += RECONCILE
        watcher.sync().assert().isEqualTo(0)

        hinder(null)
        rows = listOf(orders(2))
        now += 5_000
        watcher.sync().assert().isEqualTo(1)
        rows = emptyList()
        now += 5_000
        watcher.sync().assert().isEqualTo(0)
        datasets[ORDERS]!!.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_orders_v2")
        watcher.refused.assert().isEmpty()
        health().status.assert().isEqualTo(Status.UP)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a dataset whose commit failed should be put again by a read that lists none, though not all can be read`(
        withheld: Boolean,
    ): Unit = runBlocking {
        rows = listOf(orders(1))
        watcher.sync().assert().isEqualTo(1)

        freshness = ReadFreshness.BEHIND
        failing = true
        rows = listOf(orders(2, metrics = if (withheld) listOf(UNREADABLE) else emptyList()))
        now += RECONCILE
        watcher.sync().assert().isEqualTo(0)
        rows = emptyList()
        now += RECONCILE
        watcher.sync().assert().isEqualTo(0)
        watcher.commitFailures.assert().isEqualTo(2L)
        watcher.failedCommits.keys.assert().containsExactly(ORDERS)

        failing = false
        now += 5_000
        watcher.sync().assert().isEqualTo(1)
        watcher.failedCommits.assert().isEmpty()
        if (withheld) {
            datasets[ORDERS]!!.unavailable.assert().isEqualTo(DatasetPublicationWatcher.UNREADABLE_PUBLICATION)
            watcher.refused.keys.assert().containsExactly(ORDERS)
        } else {
            datasets[ORDERS]!!.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_orders_v2")
            watcher.refused.assert().isEmpty()
        }
        watcher.sync().assert().isEqualTo(0)
    }

    @Test
    fun `a dataset whose commit failed and that is gone since should be removed, not put again`(): Unit = runBlocking {
        failing = true
        rows = listOf(orders(1))
        watcher.sync().assert().isEqualTo(0)

        failing = false
        rows = emptyList()
        now += RECONCILE
        watcher.sync().assert().isEqualTo(1)
        assertGone()
        watcher.sync().assert().isEqualTo(0)
    }

    @ParameterizedTest
    @EnumSource(Hindrance::class)
    fun `a dataset withheld that a listener kept should leave at the next read, refused still for why it is withheld`(
        hindrance: Hindrance,
    ): Unit = runBlocking {
        rows = listOf(orders(1))
        watcher.sync().assert().isEqualTo(1)

        // The listener takes no unavailable dataset, so the node removes the name instead, which it does not take yet.
        takesUnavailable = false
        hinder(hindrance)
        rows = listOf(orders(2, metrics = listOf(UNREADABLE)))
        now += 5_000
        watcher.sync().assert().isEqualTo(0)
        val why = watcher.refused
        why.keys.assert().containsExactly(ORDERS)

        rows = emptyList()
        now += 60_000
        watcher.sync().assert().isEqualTo(0)
        hinder(null)
        now += 5_000
        watcher.sync().assert().isEqualTo(1)
        datasets[ORDERS].assert().isNull()
        watcher.failedCommits.assert().isEmpty()
        watcher.refused.assert().isEqualTo(why)
    }

    /** A watcher of [datasets] whose every read answers the snapshot [read] gives, or none when it is null. */
    private fun watching(
        datasets: QueryDatasets,
        read: suspend () -> Snapshot<DatasetState>?,
    ): DatasetPublicationWatcher {
        val unbounded = mockk<TrustedQueries>()
        every { unbounded.observing(any()) } answers {
            firstArg<FreshnessListener>().read(ReadFreshness.CURRENT)
            unbounded
        }
        every { unbounded.snapshots(DatasetState::class.java).list(any()) } answers {
            flow { read()?.let { emit(it) } }
        }
        val queries = mockk<NodeQueryApi> { every { trusted().unbounded() } returns unbounded }
        return DatasetPublicationWatcher(
            { queries },
            datasets,
            Duration.ofSeconds(5),
            Duration.ofMinutes(5),
            testCatalogServerLaunch,
            clock,
        )
    }

    @Test
    fun `a sync that failed should not hide that the one after it succeeded`(): Unit = runBlocking {
        val releaseFirst = CompletableDeferred<Unit>()
        val reads = AtomicInteger(0)
        val served = QueryDatasets()
        val ordered = watching(served) {
            if (reads.incrementAndGet() == 1) {
                releaseFirst.await()
                throw IOException("secret store outage")
            }
            orders(1)
        }
        withTimeout(WAIT_MS) {
            val failed = async(start = CoroutineStart.UNDISPATCHED) {
                assertThrows<IOException> { ordered.sync() }
            }
            // Unconfined, it goes on as soon as the first lets it, and ends before the first says any more.
            val succeeded = async(Dispatchers.Unconfined) { ordered.sync() }
            reads.get().assert().isEqualTo(1)
            releaseFirst.complete(Unit)
            failed.await()
            succeeded.await().assert().isEqualTo(1)
        }
        reads.get().assert().isEqualTo(2)
        served[ORDERS].assert().isNotNull()
        ordered.synced.assert().isTrue()
        ordered.lastError.assert().isNull()
    }

    @Test
    fun `a sync that fails should record what it failed with, a cancellation that is not its caller's too`(): Unit =
        runBlocking {
            listOf(IOException("secret store outage"), CancellationException("secret timeout")).forEach { failure ->
                val failing = watching(QueryDatasets()) { throw failure }
                assertThrows<Exception> { failing.sync() }
                failing.lastError.assert().isEqualTo(failure.javaClass.name)
            }

            // Its caller's own says nothing of the read.
            val reading = CompletableDeferred<Unit>()
            val cancelled = watching(QueryDatasets()) {
                reading.complete(Unit)
                awaitCancellation()
            }
            val sync = launch { cancelled.sync() }
            withTimeout(WAIT_MS) {
                reading.await()
                sync.cancelAndJoin()
            }
            cancelled.lastError.assert().isNull()
        }

    @Test
    fun `concurrent sync calls serialize so overlapping retirement and republish never lose dataset tracking`(): Unit =
        runBlocking {
            val enteredFirst = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val reads = AtomicInteger(0)
            val concurrentDatasets = QueryDatasets()
            val concurrentWatcher = watching(concurrentDatasets) {
                when (reads.incrementAndGet()) {
                    1 -> orders(1)
                    2 -> {
                        enteredFirst.complete(Unit)
                        releaseFirst.await()
                        orders(1, retired = true)
                    }
                    3 -> orders(2)
                    else -> null
                }
            }

            concurrentWatcher.sync().assert().isEqualTo(1)
            concurrentDatasets[ORDERS].assert().isNotNull()

            now += 5_000
            withTimeout(WAIT_MS) {
                val retireSync = async(Dispatchers.Default) { concurrentWatcher.sync() }
                enteredFirst.await()
                // It runs here until it has to wait: were it not for the first, it would be done by now.
                val republishSync = async(start = CoroutineStart.UNDISPATCHED) { concurrentWatcher.sync() }
                republishSync.isCompleted.assert().isFalse()
                reads.get().assert().isEqualTo(2)
                releaseFirst.complete(Unit)
                retireSync.await().assert().isEqualTo(1)
                republishSync.await().assert().isEqualTo(1)
            }

            concurrentDatasets[ORDERS]!!.storage["table"].asString().assert()
                .isEqualTo("wow_datasets.ds_shop_orders_v2")

            // A subsequent full reconcile returning empty must still know orders is tracked and remove it.
            now += RECONCILE
            concurrentWatcher.sync().assert().isEqualTo(1)
            concurrentDatasets[ORDERS].assert().isNull()
        }

    private companion object {
        val ORDERS: DatasetName = DatasetName.of("shop", "orders")
        val FAILURE: String = IllegalStateException::class.java.name

        /** A KPI that makes this node withhold the dataset. */
        val UNREADABLE = DatasetMetric("p_bad", DatasetMetricKind.PERCENTILE, field = "note", quantile = 1.5)

        /** How long after a full read the next one is due. */
        val RECONCILE: Long = Duration.ofMinutes(5).toMillis()

        /** How long syncs that wait for each other may take before the test gives them up. */
        const val WAIT_MS: Long = 10_000L
    }
}
