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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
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
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.springframework.boot.health.contributor.Status
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * What becomes of a publication a listener of the node's datasets, such as its gateways, fails to commit
 * ([QueryDatasets.failedCommits]): the watcher takes it for no change applied, makes it again and says so in its health
 * until every listener followed (#11582).
 */
class DatasetPublicationCommitFailuresTest {
    private var rows: List<Snapshot<DatasetState>> = emptyList()
    private val api = mockk<NodeQueryApi> {
        every { trusted().unbounded().observing(any()).snapshots(DatasetState::class.java).list(any()) } answers {
            flowOf(*rows.toTypedArray())
        }
    }
    private var now = 1_000_000L
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }

    /** Whether the listener fails each commit. */
    private var failing = false
    private val datasets = QueryDatasets().also {
        it.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) = check(!failing) { "secret gateway failure" }
            },
        )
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
            val unreadable = DatasetMetric("p_bad", DatasetMetricKind.PERCENTILE, field = "note", quantile = 1.5)
            rows = listOf(orders(2, metrics = listOf(unreadable)))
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

    private companion object {
        val ORDERS: DatasetName = DatasetName.of("shop", "orders")
        val FAILURE: String = IllegalStateException::class.java.name
    }
}
