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
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.client.CONFORMANCE_DATASET
import me.ahoo.wow.analytics.catalog.client.PublicationConformance
import me.ahoo.wow.analytics.catalog.client.PublicationHost
import me.ahoo.wow.analytics.catalog.client.PublicationNews
import me.ahoo.wow.analytics.catalog.client.PublicationRead
import me.ahoo.wow.analytics.catalog.client.conformanceTitle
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
import me.ahoo.wow.query.dataset.QueryDatasets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** The catalog's own node, [DatasetPublicationWatcher], is held to the table of every host of publications. */
class DatasetPublicationConformanceTest : PublicationConformance() {
    /** A dataset file takes precedence over the catalog's publication on the catalog's own nodes, always. */
    override val servesCatalogFirst: Boolean = false

    override fun host(datasets: QueryDatasets, catalogFirst: Boolean): PublicationHost = Node(datasets)

    private class Node(datasets: QueryDatasets) : PublicationHost {
        private var now = 1_000_000L
        private var rows: List<Snapshot<DatasetState>> = emptyList()

        /** What the snapshots say of themselves: behind, they do not say which datasets there are. */
        private var freshness = ReadFreshness.CURRENT
        private val api: NodeQueryApi = run {
            val unbounded = mockk<TrustedQueries>()
            every { unbounded.observing(any()) } answers {
                firstArg<FreshnessListener>().read(freshness)
                unbounded
            }
            every { unbounded.snapshots(DatasetState::class.java).list(any()) } answers {
                flowOf(*rows.toTypedArray())
            }
            mockk { every { trusted().unbounded() } returns unbounded }
        }
        private val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = Instant.ofEpochMilli(now)
        }
        private val watcher =
            DatasetPublicationWatcher({ api }, datasets, POLL, RECONCILE, testCatalogServerLaunch, clock)

        override val refused: Map<DatasetName, String> get() = watcher.refused

        override fun read(news: PublicationNews, read: PublicationRead): Int {
            rows = listOfNotNull(stateOf(news)?.let(::snapshotOf))
            // One that was due and could not be made stays due at the next read.
            freshness = if (read == PublicationRead.COMPLETE) ReadFreshness.CURRENT else ReadFreshness.BEHIND
            now += if (read == PublicationRead.INCREMENTAL) POLL.toMillis() else RECONCILE.toMillis()
            return runBlocking { watcher.sync() }
        }

        private fun snapshotOf(state: DatasetState): Snapshot<DatasetState> {
            val ref = AnalyticsCatalogContract.Dataset.TYPE
                .ref(AnalyticsCatalogContext.TENANT_ID, CONFORMANCE_DATASET.toString())
            return Snapshot.of(ref, state.current, Scope.NONE, emptyMap(), false, null, 0, now, state)
        }
    }

    private companion object {
        val POLL: Duration = Duration.ofSeconds(5)
        val RECONCILE: Duration = Duration.ofMinutes(5)

        /** An access policy no node can apply. */
        val UNREADABLE_ACCESS = PublishedDatasetAccessSource(
            alias = "o",
            context = "shop",
            aggregate = "order",
            policyMode = "declarative",
            policyRule = "{}",
        )

        /** KPIs that cannot be read: their artifact makes no publication. */
        val BROKEN_METRICS = object : AbstractList<DatasetMetric>() {
            override val size: Int = 1

            override fun get(index: Int): DatasetMetric = error("unsupported schema")
        }

        /** The dataset the catalog says [news] of; null when it mentions none. */
        fun stateOf(news: PublicationNews): DatasetState? = when (news) {
            PublicationNews.V1 -> published(1)
            PublicationNews.V2 -> published(2)
            PublicationNews.V3 -> published(3)
            PublicationNews.UNAVAILABLE -> published(2).apply {
                onSourcing(DatasetNeedsRevision(listOf("a source changed"), serving = false))
            }
            PublicationNews.UNDECODABLE -> published(2) { it.copy(accessSources = listOf(UNREADABLE_ACCESS)) }
            PublicationNews.UNREAD -> published(2) { it.copy(metrics = BROKEN_METRICS) }
            PublicationNews.RETIRED -> published(1).apply { onSourcing(DatasetRetired(1)) }
            PublicationNews.NOTHING -> null
        }

        /** The dataset published up to [version], the last of which is [changed]. */
        fun published(version: Int, changed: (DatasetArtifact) -> DatasetArtifact = { it }): DatasetState {
            val definition =
                DatasetDefinition(listOf(DatasetSource("o", "s")), "o", listOf(DatasetColumn("note", from = "o.n")))
            val drafted =
                DatasetDrafted(CONFORMANCE_DATASET.context, CONFORMANCE_DATASET.name, definition, listOf("s"))
            return DatasetState().apply {
                onSourcing(drafted)
                (1..version).forEach { each ->
                    val artifact = artifact(each).let { if (each == version) changed(it) else it }
                    onSourcing(DatasetPublished(artifact, definition))
                }
            }
        }

        fun artifact(version: Int) = DatasetArtifact(
            context = CONFORMANCE_DATASET.context,
            name = CONFORMANCE_DATASET.name,
            version = version,
            database = "wow_datasets",
            view = "ds_shop_orders_v$version",
            ddl = "CREATE OR REPLACE VIEW ...",
            scope = DatasetScope(tenant = "tenant_id"),
            fields = listOf(DatasetField("note")),
            sources = listOf("s"),
            title = conformanceTitle(version),
            sourceColumns = emptyList(),
        )
    }
}
