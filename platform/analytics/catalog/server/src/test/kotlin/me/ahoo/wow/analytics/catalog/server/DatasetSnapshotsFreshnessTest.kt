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

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.CursorPage
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.SnapshotQueries
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.kernel.route.MalformedRouteRequestException
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.health.contributor.Status
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The publication feed and the node's own watcher over datasets' snapshots that are rebuilding or behind, which may
 * leave out a dataset that is there, and over a change dated ahead of the node's clock.
 */
class DatasetSnapshotsFreshnessTest {
    private var rows: List<Snapshot<DatasetState>> = emptyList()
    private var freshness = ReadFreshness.CURRENT

    /** The time each read asked for the changes since; null for one of every dataset. */
    private val asked = mutableListOf<Long?>()
    private val api: NodeQueryApi = run {
        val unbounded = mockk<TrustedQueries>()
        val snapshots = mockk<SnapshotQueries<DatasetState>>()
        val dynamic = mockk<RowQueries<ObjectNode>>()
        every { unbounded.observing(any()) } answers {
            firstArg<FreshnessListener>().read(freshness)
            unbounded
        }
        every { unbounded.snapshots(DatasetState::class.java) } returns snapshots
        every { snapshots.dynamic(ObjectNode::class.java) } returns dynamic
        // As a store answers it: every dataset, or those changed since.
        every { snapshots.list(any()) } answers {
            val since = (firstArg<ListQuery>().filter as? GreaterThanOrEqualFilter)?.value as Long?
            asked += since
            rows.filter { since == null || it.lastEventTime >= since }.asFlow()
        }
        coEvery { snapshots.cursor(any()) } answers {
            val query = firstArg<CursorQuery>()
            val since = (query.filter as? GreaterThanOrEqualFilter)?.value as Long?
            asked += since
            val ordered = rows
                .filter { since == null || it.lastEventTime >= since }
                .sortedWith(compareBy({ it.ref.tenantId }, { it.ref.id }))
            val startIndex = query.cursor?.toIntOrNull()?.let { it + 1 } ?: 0
            val pageSize = query.size ?: 100
            val slice = ordered.drop(startIndex).take(pageSize)
            val next = if (startIndex + slice.size < ordered.size) {
                (startIndex + slice.size - 1).toString()
            } else {
                null
            }
            CursorPage.of(slice, next)
        }
        coEvery { dynamic.single(any<SingleQuery>()) } answers {
            rows.maxOfOrNull { it.lastEventTime }?.let { newest ->
                WowJson.mapper.createObjectNode().put("lastEventTime", newest)
            }
        }
        mockk { every { trusted().unbounded() } returns unbounded }
    }

    private var now = 1_000_000L
    private val clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }
    private val datasets = QueryDatasets()
    private val watcher = DatasetPublicationWatcher(
        { api },
        datasets,
        Duration.ofSeconds(5),
        Duration.ofMinutes(5),
        testCatalogServerLaunch,
        clock,
    )

    private suspend fun poll(
        since: Long? = null,
        limit: Int? = null,
        after: String? = null,
    ): PublicationFeed = DatasetPublicationsRoute(
        { api },
        clock,
    ).publications(
        call = mockk<RouteCall>(),
        app = null,
        contexts = null,
        tags = null,
        channel = null,
        since = since,
        limit = limit,
        after = after,
    )

    private fun served() = datasets.all.map { it.name.name }

    private fun row(name: String, at: Long, retired: Boolean = false): Snapshot<DatasetState> {
        val definition =
            DatasetDefinition(listOf(DatasetSource("o", "s")), "o", listOf(DatasetColumn("note", from = "o.n")))
        val artifact = DatasetArtifact(
            context = "shop",
            name = name,
            version = 1,
            database = "wow_datasets",
            view = "ds_shop_${name}_v1",
            ddl = "CREATE OR REPLACE VIEW ...",
            scope = DatasetScope(tenant = "tenant_id"),
            fields = listOf(DatasetField("note")),
            sources = listOf("s"),
            sourceColumns = emptyList(),
        )
        val state = DatasetState().apply {
            onSourcing(DatasetDrafted("shop", name, definition, listOf("s")))
            onSourcing(DatasetPublished(artifact, definition))
            if (retired) onSourcing(DatasetRetired(1))
        }
        val ref = AnalyticsCatalogContract.Dataset.TYPE.ref(AnalyticsCatalogContext.TENANT_ID, "shop.$name")
        return Snapshot.of(ref, 1, Scope.NONE, emptyMap(), false, null, 0, at, state)
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["REBUILDING", "BEHIND"])
    fun `the full feed should be refused while a dataset may be missing, and the incremental one answered`(
        given: ReadFreshness,
    ): Unit = runBlocking {
        rows = listOf(row("orders", at = now - 1_000, retired = true), row("items", at = now - 500))
        freshness = given
        assertThrows<StorageUnavailableException> { poll() }.message.assert().contains(given.wire)
        poll(since = now - 2_000).datasets.map { it.name to it.status }.assert()
            .containsExactly("shop.items" to "PUBLISHED", "shop.orders" to "RETIRED")
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["CURRENT", "UNKNOWN"])
    fun `the full feed should be answered where no dataset is known to be missing`(given: ReadFreshness): Unit =
        runBlocking {
            rows = listOf(row("orders", at = now - 1_000, retired = true), row("items", at = now - 500))
            freshness = given
            val feed = poll()
            feed.datasets.map { it.name }.assert().containsExactly("shop.items")
            feed.cursor.assert().isEqualTo(now - 500)
        }

    @Test
    fun `the feed's cursor should never be past the node's clock`(): Unit = runBlocking {
        rows = listOf(row("orders", at = now + Duration.ofHours(2).toMillis()))
        poll().cursor.assert().isEqualTo(now)
        poll(since = now + Duration.ofHours(3).toMillis()).cursor.assert().isEqualTo(now)
        rows = emptyList()
        poll().cursor.assert().isEqualTo(0L)
    }

    @Test
    fun `omitting limit and after answers up to 100 datasets whole and refuses 101 with 400 on limit`(): Unit =
        runBlocking {
            rows = (1..100).map { index -> row("ds_%03d".format(index), at = now - 100) }
            val hundred = poll()
            hundred.datasets.assert().hasSize(100)
            hundred.next.assert().isNull()

            rows = (1..101).map { index -> row("ds_%03d".format(index), at = now - 100) }
            val refused = assertThrows<MalformedRouteRequestException> { poll() }
            refused.parameter.assert().isEqualTo("limit")

            val page1 = poll(limit = 100)
            page1.datasets.assert().hasSize(100)
            page1.next.assert().isNotNull()
            val page2 = poll(limit = 100, after = page1.next)
            page2.datasets.assert().hasSize(1)
            page2.next.assert().isNull()
        }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["REBUILDING", "BEHIND"])
    fun `snapshots turning rebuilding or behind on page 2 refuse the full feed and allow incremental`(
        given: ReadFreshness,
    ): Unit = runBlocking {
        rows = listOf(row("a_orders", at = now - 1_000), row("b_items", at = now - 500))
        freshness = ReadFreshness.CURRENT
        val fullPage1 = poll(limit = 1)
        fullPage1.next.assert().isNotNull()
        val incPage1 = poll(since = now - 2_000, limit = 1)
        incPage1.next.assert().isNotNull()

        freshness = given
        assertThrows<StorageUnavailableException> { poll(limit = 1, after = fullPage1.next) }
            .message.assert().contains(given.wire)
        val incPage2 = poll(since = now - 2_000, limit = 1, after = incPage1.next)
        incPage2.datasets.map { it.name }.assert().containsExactly("shop.b_items")
    }

    @Test
    fun `changes during pagination and earlier timestamps on unread datasets are never missed, and slower page clocks cap cursor`():
        Unit = runBlocking {
        val start = now
        rows = listOf(row("a_first", at = start - 5_000), row("b_second", at = start - 2_000))
        val page1 = poll(limit = 1)
        page1.datasets.map { it.name }.assert().containsExactly("shop.a_first")
        page1.cursor.assert().isEqualTo(start - 2_000)

        // 60 s into pagination (> CLOCK_MARGIN): a_first changes and b_second gets an earlier lastEventTime.
        val afterUpdate = start + Duration.ofSeconds(60).toMillis()
        now = afterUpdate
        rows = listOf(row("a_first", at = afterUpdate), row("b_second", at = start - 10_000))
        val page2 = poll(limit = 1, after = page1.next)
        page2.datasets.map { it.name }.assert().containsExactly("shop.b_second")
        page2.cursor.assert().isEqualTo(start - 2_000)
        page2.next.assert().isNull()

        // Polling incrementally from the final cursor returns the concurrent update to a_first.
        val incremental = poll(since = page2.cursor, limit = 10)
        incremental.datasets.map { it.name }.assert().contains("shop.a_first")

        // A later page served by a catalog node with a slower clock never returns a cursor ahead of its clock.
        now = start - 5_000
        val slowerClockPage2 = poll(limit = 1, after = page1.next)
        slowerClockPage2.cursor.assert().isEqualTo(start - 5_000)
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["REBUILDING", "BEHIND"])
    fun `a synced node should follow the changes and remove nothing for being absent, until it may read all`(
        given: ReadFreshness,
    ): Unit = runBlocking {
        rows = listOf(row("orders", at = now), row("items", at = now))
        watcher.sync().assert().isEqualTo(2)
        val watermark = now

        // `items` is missing from the snapshots, and `orders` was retired since.
        freshness = given
        now += Duration.ofMinutes(5).toMillis()
        rows = listOf(row("orders", at = now, retired = true))
        watcher.sync().assert().isEqualTo(1)
        served().assert().containsExactly("items")
        asked.takeLast(2).assert().containsExactly(null, watermark - MARGIN)
        watcher.lastError.assert().isEqualTo(StorageUnavailableException::class.java.name)
        health().assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)

        // Asked for in full again at the next read, not at the next reconcile, and said until it is read.
        now += 5_000
        watcher.sync().assert().isEqualTo(0)
        asked.takeLast(2).first().assert().isNull()
        watcher.lastError.assert().isNotNull()

        freshness = ReadFreshness.CURRENT
        now += 5_000
        rows = emptyList()
        watcher.sync().assert().isEqualTo(1)
        datasets[DatasetName.of("shop", "items")].assert().isNull()
        watcher.lastError.assert().isNull()
        health().assert().isEqualTo(Status.UP)
        now += 5_000
        watcher.sync()
        asked.last().assert().isNotNull()
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["REBUILDING", "BEHIND"])
    fun `a node that never read the datasets should not take part of them for all`(given: ReadFreshness): Unit =
        runBlocking {
            rows = listOf(row("orders", at = now))
            freshness = given
            assertThrows<StorageUnavailableException> { watcher.sync() }
            watcher.synced.assert().isFalse()
            watcher.lastError.assert().isEqualTo(StorageUnavailableException::class.java.name)
            served().assert().isEmpty()

            freshness = ReadFreshness.UNKNOWN
            watcher.sync().assert().isEqualTo(1)
            watcher.synced.assert().isTrue()
            watcher.lastError.assert().isNull()
        }

    @Test
    fun `a change dated ahead should hide no later one, and a full read should take the reads back`(): Unit =
        runBlocking {
            val first = now
            rows = listOf(row("orders", at = now + Duration.ofHours(2).toMillis()))
            watcher.sync().assert().isEqualTo(1)
            now += 5_000
            rows = rows + row("items", at = now)
            watcher.sync().assert().isEqualTo(1)
            asked.last().assert().isEqualTo(first - MARGIN)

            // The change dated ahead is gone: the next reads start from the newest one left, or from none.
            now += Duration.ofMinutes(5).toMillis()
            rows = listOf(row("items", at = first))
            watcher.sync()
            now += 5_000
            watcher.sync()
            asked.last().assert().isEqualTo(first - MARGIN)
            now += Duration.ofMinutes(5).toMillis()
            rows = emptyList()
            watcher.sync()
            now += 5_000
            watcher.sync()
            asked.last().assert().isEqualTo(-MARGIN)
        }

    private fun health(): Status =
        AnalyticsCatalogConfiguration().datasetPublicationsHealthIndicator(watcher).health(true)!!.status

    private companion object {
        val MARGIN: Long = DatasetPublicationWatcher.CLOCK_MARGIN.toMillis()
    }
}
