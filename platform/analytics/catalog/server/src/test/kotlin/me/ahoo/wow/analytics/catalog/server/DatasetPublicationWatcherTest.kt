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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetChannelPromoted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.client.PublicationApplier
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.CursorPage
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class DatasetPublicationWatcherTest {
    private var rows: List<Snapshot<DatasetState>> = emptyList()
    private val queries = mutableListOf<ListQuery>()
    private val api = mockk<NodeQueryApi> {
        every { trusted().unbounded().observing(any()).snapshots(DatasetState::class.java).list(any()) } answers {
            queries += firstArg<ListQuery>()
            flowOf(*rows.toTypedArray())
        }
    }
    private var now = 1_000_000L
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }
    private val file = QueryDataset.of(DatasetName.of("shop", "filed")) {
        tenant("tenant_id")
        field("tenant_id") {}
    }
    private val datasets = QueryDatasets(listOf(file))
    private val watcher = DatasetPublicationWatcher(
        { api },
        datasets,
        Duration.ofSeconds(5),
        Duration.ofMinutes(5),
        testCatalogServerLaunch,
        clock,
    )

    @Test
    fun `a node should serve each published version, read incrementally, and drop what is retired or gone`(): Unit =
        runBlocking {
            watcher.synced.assert().isFalse()
            watcher.syncAge().isNaN().assert().isTrue()
            rows = listOf(row("orders", 1, at = 900_000L))
            watcher.sync().assert().isEqualTo(1)
            watcher.synced.assert().isTrue()
            // The first read reads every dataset; its changes are not lag.
            queries.last().filter.operator.assert().isEqualTo(FilterOperator.MATCH_ALL)
            watcher.lag.assert().isEqualTo(Duration.ZERO)
            val served = datasets[DatasetName.of("shop", "orders")]!!
            served.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_orders_v1")
            served.scope.tenant.assert().isEqualTo(QueryField("tenant_id"))
            served.scope.owner.assert().isEqualTo(QueryField("owner_id"))
            served.identity.assert().isEqualTo(QueryField("note"))
            served.title.assert().isEqualTo("Orders")
            // Its protection is compiled from wow_catalog's, approved: the node serves it as declared (#6587).
            served.lineage.assert().isEqualTo(QueryDatasetLineage.DECLARED)
            served.declaration.fields.keys.assert()
                .containsExactlyInAnyOrder(
                    QueryField("tenant_id"),
                    QueryField("owner_id"),
                    QueryField("phone"),
                    QueryField("note")
                )
            served.declaration.fields.getValue(QueryField("phone")).maskRule.toString().assert().contains("DISPLAY")

            // The next reads are incremental, from the newest change seen less the clocks' margin.
            now += 5_000
            watcher.sync().assert().isEqualTo(0)
            queries.last().filter.operator.assert().isEqualTo(FilterOperator.GTE)
            (queries.last().filter as GreaterThanOrEqualFilter).value.assert().isEqualTo(900_000L - 30_000L)
            watcher.syncAge().assert().isEqualTo(0.0)
            rows = listOf(row("orders", 2, at = now - 2_000))
            watcher.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")]!!.storage["table"].asString().assert()
                .isEqualTo("wow_datasets.ds_shop_orders_v2")
            watcher.lag.assert().isEqualTo(Duration.ofSeconds(2))
            now += 1_000
            watcher.syncAge().assert().isEqualTo(1.0)

            // A dataset file of the same name takes precedence; a retired dataset is no longer served.
            rows = listOf(row("filed", 1, at = now), row("orders", 2, at = now, retired = true))
            watcher.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "filed")].assert().isSameAs(file)
            datasets[DatasetName.of("shop", "orders")].assert().isNull()
            watcher.sync().assert().isEqualTo(0)

            // A dataset gone from the snapshots leaves at the next full read.
            rows = listOf(row("orders", 3, at = now))
            watcher.sync().assert().isEqualTo(1)
            rows = emptyList()
            watcher.sync().assert().isEqualTo(0)
            now += Duration.ofMinutes(5).toMillis()
            watcher.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")].assert().isNull()
        }

    /** What the watcher's applier of publications warns of while [block] runs. */
    private suspend fun warnings(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(PublicationApplier::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }

    @Test
    fun `a dataset file that takes precedence over a publication should be said once, not at every read`(): Unit =
        runBlocking {
            rows = listOf(row("filed", 1, at = now))
            val said = warnings {
                watcher.sync().assert().isEqualTo(0)
                // The newest change: each poll reads it again, and so does the next full read.
                now += 5_000
                watcher.sync().assert().isEqualTo(0)
                now += Duration.ofMinutes(5).toMillis()
                watcher.sync().assert().isEqualTo(0)
            }
            said.assert().hasSize(1)
            said.single().assert().contains("filed").contains("dataset file")
            datasets[DatasetName.of("shop", "filed")].assert().isSameAs(file)

            // Retired, it gives way to no file; published again, it does, and that is said again.
            warnings {
                rows = listOf(row("filed", 1, at = now, retired = true))
                watcher.sync().assert().isEqualTo(0)
            }.assert().isEmpty()
            warnings {
                rows = listOf(row("filed", 2, at = now))
                watcher.sync().assert().isEqualTo(0)
                watcher.sync().assert().isEqualTo(0)
            }.assert().hasSize(1)
        }

    @Test
    fun `the feed should answer a change of an earlier time that became readable after the cursor moved past it`(): Unit =
        runBlocking {
            // Answers what the read asks for, as the store does.
            every {
                api.trusted().unbounded().observing(any()).snapshots(DatasetState::class.java).list(any())
            } answers {
                val since = when (val filter = firstArg<ListQuery>().filter) {
                    is GreaterThanOrEqualFilter -> filter.value as Long
                    is GreaterThanFilter -> filter.value as Long + 1
                    else -> Long.MIN_VALUE
                }
                rows.filter { it.lastEventTime >= since }.asFlow()
            }
            coEvery {
                api.trusted().unbounded().observing(any()).snapshots(DatasetState::class.java).cursor(any())
            } answers {
                val since = when (val filter = firstArg<CursorQuery>().filter) {
                    is GreaterThanOrEqualFilter -> filter.value as Long
                    is GreaterThanFilter -> filter.value as Long + 1
                    else -> Long.MIN_VALUE
                }
                CursorPage.of(rows.filter { it.lastEventTime >= since }, null)
            }
            coEvery {
                api.trusted().unbounded().snapshots(DatasetState::class.java)
                    .dynamic(ObjectNode::class.java)
                    .single(any<SingleQuery>())
            } answers {
                rows.maxOfOrNull { it.lastEventTime }?.let { newest ->
                    WowJson.mapper.createObjectNode().put("lastEventTime", newest)
                }
            }
            val route = DatasetPublicationsRoute { api }
            suspend fun poll(since: Long) = route.publications(
                call = mockk<RouteCall>(),
                app = null,
                contexts = null,
                tags = null,
                channel = null,
                since = since,
                limit = null,
                after = null,
            )
            rows = listOf(row("items", 1, at = 103_000L))
            poll(since = 90_000L).cursor.assert().isEqualTo(103_000L)
            // Committed before it, readable after it.
            rows = listOf(row("orders", 1, at = 100_000L, retired = true)) + rows
            val late = poll(since = 103_000L)
            late.cursor.assert().isEqualTo(103_000L)
            late.datasets.map { it.name to it.status }.assert().containsExactly(
                "shop.items" to DatasetStatus.PUBLISHED.name,
                "shop.orders" to DatasetStatus.RETIRED.name,
            )
            // Older than the margin: the next full read's.
            val beyond = poll(since = 130_001L)
            beyond.datasets.map { it.name }.assert().containsExactly("shop.items")
            // The cursor never goes back to the changes answered again.
            beyond.cursor.assert().isEqualTo(130_001L)
        }

    @Test
    fun `a dataset needing revision should be served while its version holds, and unavailable once it does not`(): Unit =
        runBlocking {
            rows = listOf(row("orders", 1, at = now, revision = true))
            watcher.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")]!!.unavailable.assert().isNull()
            rows = listOf(row("orders", 1, at = now, revision = false))
            watcher.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")]!!.unavailable.assert().isEqualTo("needs revision")
            watcher.sync().assert().isEqualTo(0)
            rows = listOf(row("orders", 1, at = now))
            watcher.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")]!!.unavailable.assert().isNull()
        }

    @Test
    fun `a dataset whose current version stopped should serve the version stable is pinned to, unless it is that one`(): Unit =
        runBlocking {
            rows = listOf(row("orders", 2, at = now, revision = false, stableChannelVersion = 1))
            watcher.sync().assert().isEqualTo(1)
            val served = datasets[DatasetName.of("shop", "orders")]!!
            served.unavailable.assert().isNull()
            served.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_orders_v1")
            rows = listOf(row("orders", 2, at = now, revision = false, stableChannelVersion = 2))
            watcher.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")]!!.unavailable.assert().isEqualTo("needs revision")
        }

    @Test
    fun `a tenantless dataset without identity should be served without a tenant`() {
        val artifact = artifact("regions", 1).copy(
            scope = DatasetScope(tenantless = true),
            identity = null,
            eventTime = "month",
            title = null,
            fields = listOf(
                DatasetField("month"),
                DatasetField("name", sensitivity = DatasetSensitivity()),
                DatasetField(
                    "member",
                    reference = me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference("crm", "member")
                ),
            ),
        )
        val dataset = DatasetPublicationWatcher.datasetOf(artifact)
        dataset.scope.tenantless.assert().isTrue()
        dataset.eventTime.assert().isEqualTo(QueryField("month"))
        dataset.declaration.fields.getValue(QueryField("name")).maskRule.toString().assert().doesNotContain("DISPLAY")
        dataset.declaration.fields.getValue(QueryField("member")).semanticType.toString().assert()
            .contains("contextName=crm").contains("aggregateName=member")
    }

    @Test
    fun `one refused publication should be logged and recorded while other publications, retirements and removals still apply`(): Unit =
        runBlocking {
            val ownAggregate = AnalyticsCatalogContract.Dataset.TYPE
            val ownDataset = DatasetName.of(ownAggregate.context, ownAggregate.name)
            QuerySchemaCatalog(aggregates = listOf(ownAggregate), datasets = datasets)

            // First full sync: a refused dataset sits before a valid one.
            rows = listOf(
                row("dataset", 1, at = 900_000L, context = AnalyticsCatalogContext.NAME),
                row("orders", 1, at = 910_000L),
                row("legacy", 1, at = 920_000L),
            )
            watcher.sync().assert().isEqualTo(2)
            watcher.synced.assert().isTrue()
            datasets[ownDataset].assert().isNull()
            datasets[DatasetName.of("shop", "orders")].assert().isNotNull()
            datasets[DatasetName.of("shop", "legacy")].assert().isNotNull()
            watcher.refused.keys.assert().containsExactly(ownDataset)
            watcher.refused.getValue(ownDataset).assert().contains("must not take the name of an aggregate")
            val health = AnalyticsCatalogConfiguration().datasetPublicationsHealthIndicator(watcher).health(true)!!
            health.status.assert().isEqualTo(org.springframework.boot.health.contributor.Status.UP)
            health.details["refused"].assert().isEqualTo(listOf(ownDataset.toString()))

            // Incremental sync advances past the watermark and still applies later publications and retirements.
            now += 5_000
            rows = listOf(
                row("dataset", 1, at = 900_000L, context = AnalyticsCatalogContext.NAME),
                row("orders", 2, at = now - 1_000),
                row("legacy", 1, at = now, retired = true),
            )
            watcher.sync().assert().isEqualTo(2)
            queries.last().filter.operator.assert().isEqualTo(FilterOperator.GTE)
            datasets[DatasetName.of("shop", "orders")]!!.storage["table"].asString().assert()
                .isEqualTo("wow_datasets.ds_shop_orders_v2")
            datasets[DatasetName.of("shop", "legacy")].assert().isNull()
            watcher.refused.keys.assert().containsExactly(ownDataset)

            // Retiring the refused dataset clears it from refused; full reconcile removals also still run.
            now += Duration.ofMinutes(5).toMillis()
            rows = listOf(row("dataset", 1, at = now, context = AnalyticsCatalogContext.NAME, retired = true))
            watcher.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")].assert().isNull()
            watcher.refused.assert().isEmpty()
        }

    @Test
    fun `a full reconcile should clear disappeared refused rows while keeping refused removals recorded`(): Unit =
        runBlocking {
            var rejectPut = true
            var rejectRemove = false
            val flaky = DatasetName.of("shop", "flaky")
            val sticky = DatasetName.of("shop", "sticky")
            datasets.listen(
                object : QueryDatasetListener {
                    override fun validate(change: QueryDatasetChange) {
                        if (rejectPut && change !is QueryDatasetChange.Removed && change.dataset.name == flaky) {
                            error("listener refused put")
                        }
                        if (rejectRemove && change is QueryDatasetChange.Removed && change.dataset.name == sticky) {
                            error("listener refused remove")
                        }
                    }

                    override fun apply(change: QueryDatasetChange) = Unit
                },
            )
            rows = listOf(row("flaky", 1, at = now), row("sticky", 1, at = now))
            watcher.sync().assert().isEqualTo(1)
            watcher.refused.assert().isEqualTo(mapOf(flaky to "listener refused put"))
            // Full reconcile with `flaky` gone and `sticky`'s removal refused: `flaky` clears, and `sticky` leaves all the
            // same, listed until its listener follows.
            rejectRemove = true
            now += Duration.ofMinutes(5).toMillis()
            rows = emptyList()
            watcher.sync().assert().isEqualTo(0)
            datasets[sticky].assert().isNull()
            watcher.refused.assert().isEqualTo(mapOf(sticky to IllegalStateException::class.java.name))
            // Once the refusal clears, the next full reconcile has `sticky`'s removal followed and accepts `flaky`.
            rejectPut = false
            rejectRemove = false
            now += Duration.ofMinutes(5).toMillis()
            rows = listOf(row("flaky", 1, at = now))
            watcher.sync().assert().isEqualTo(2)
            datasets[sticky].assert().isNull()
            datasets[flaky].assert().isNotNull()
            watcher.refused.assert().isEmpty()
        }

    @Test
    fun `a dataset with catalogHosted false should not be served on the catalog node and should be removed if previously served`(): Unit =
        runBlocking {
            rows = listOf(row("orders", 1, at = now))
            watcher.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")].assert().isNotNull()

            now += 1_000
            rows = listOf(row("orders", 1, at = now, catalogHosted = false))
            watcher.sync().assert().isEqualTo(1)
            datasets[DatasetName.of("shop", "orders")].assert().isNull()

            // Already removed: syncing again is a no-op.
            watcher.sync().assert().isEqualTo(0)
        }

    @Test
    fun `watcher propagates distribution tags and re-applies distribution-only changes without a new publish`(): Unit =
        runBlocking {
            val orders = DatasetName.of("shop", "orders")
            rows = listOf(row("orders", 1, at = now, tags = setOf("insights", "crm")))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders]!!.tags.assert().containsExactly("crm", "insights")

            // Unchanged version and tags: no-op.
            now += 1_000
            watcher.sync().assert().isEqualTo(0)

            // Distribution-only update changing tags on the same version re-applies immediately.
            now += 1_000
            rows = listOf(row("orders", 1, at = now, tags = setOf("finance")))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders]!!.tags.assert().containsExactly("finance")

            // Clearing tags on the same version also re-applies immediately.
            now += 1_000
            rows = listOf(row("orders", 1, at = now, tags = emptySet()))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders]!!.tags.assert().isEmpty()

            // Promoting stable channel to another published version updates the served table while preserving tags.
            now += 1_000
            rows = listOf(row("orders", 2, at = now, tags = setOf("crm"), stableChannelVersion = 1))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders]!!.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_orders_v1")
            datasets[orders]!!.tags.assert().containsExactly("crm")

            now += 1_000
            rows = listOf(row("orders", 2, at = now, tags = setOf("crm"), stableChannelVersion = 2))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders]!!.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_orders_v2")
            datasets[orders]!!.tags.assert().containsExactly("crm")

            // Toggling catalogHosted false -> true removes and restores the dataset with its tags.
            now += 1_000
            rows = listOf(row("orders", 2, at = now, catalogHosted = false, tags = setOf("crm")))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders].assert().isNull()

            now += 1_000
            rows = listOf(row("orders", 2, at = now, catalogHosted = true, tags = setOf("crm", "ops")))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders]!!.tags.assert().containsExactly("crm", "ops")
        }

    @Test
    fun `a node serves the newest publication or withholds the dataset when a newer version cannot be decoded`(): Unit =
        runBlocking {
            val orders = DatasetName.of("shop", "orders")
            rows = listOf(row("orders", 1, at = now))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders]!!.unavailable.assert().isNull()

            // Newer version with an unreadable declarative access policy must withhold v1 rather than leave it live.
            now += 1_000
            val unreadableAccess = listOf(
                PublishedDatasetAccessSource(
                    alias = "o",
                    context = "shop",
                    aggregate = "order",
                    policyMode = "declarative",
                    policyRule = """{"type":"future-rule"}""",
                ),
            )
            rows = listOf(row("orders", 2, at = now, accessSources = unreadableAccess))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders]!!.unavailable.assert().isEqualTo(DatasetPublicationWatcher.UNREADABLE_PROTECTION)
            watcher.refused.keys.assert().containsExactly(orders)

            // Repeated poll of the same withheld version is a no-op and keeps the refusal recorded.
            now += 1_000
            watcher.sync().assert().isEqualTo(0)
            datasets[orders]!!.unavailable.assert().isEqualTo(DatasetPublicationWatcher.UNREADABLE_PROTECTION)
            watcher.refused.keys.assert().containsExactly(orders)

            // Newer version with an out-of-range percentile quantile also withholds the dataset as unreadable publication.
            now += 1_000
            val badMetric = listOf(
                DatasetMetric(name = "p_bad", kind = DatasetMetricKind.PERCENTILE, field = "note", quantile = 1.5),
            )
            rows = listOf(row("orders", 3, at = now, metrics = badMetric))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders]!!.unavailable.assert().isEqualTo(DatasetPublicationWatcher.UNREADABLE_PUBLICATION)

            // A readable version restores live serving and clears refused.
            now += 1_000
            rows = listOf(row("orders", 4, at = now))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders]!!.unavailable.assert().isNull()
            datasets[orders]!!.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_orders_v4")
            watcher.refused.assert().isEmpty()

            // A brand-new dataset whose first publication is withheld gets an unavailable placeholder directly,
            // and a NEEDS_REVISION withheld dataset preserves NEEDS_REVISION as its unavailable reason.
            val fresh = DatasetName.of("shop", "fresh_withheld")
            val revising = DatasetName.of("shop", "revising_withheld")
            rows = listOf(
                row("orders", 4, at = now),
                row("fresh_withheld", 1, at = now, accessSources = unreadableAccess),
                row("revising_withheld", 1, at = now, revision = false, accessSources = unreadableAccess),
            )
            watcher.sync().assert().isEqualTo(2)
            datasets[fresh]!!.unavailable.assert().isEqualTo(DatasetPublicationWatcher.UNREADABLE_PROTECTION)
            datasets[revising]!!.unavailable.assert().isEqualTo(DatasetPublicationWatcher.NEEDS_REVISION)
        }

    @Test
    fun `withholding falls back to removal when putting the unavailable dataset is refused by a listener`(): Unit =
        runBlocking {
            val orders = DatasetName.of("shop", "orders")
            var rejectRemove = false
            datasets.listen(
                object : QueryDatasetListener {
                    override fun validate(change: QueryDatasetChange) {
                        if (change !is QueryDatasetChange.Removed && change.dataset.unavailable != null) {
                            error("unavailable refused")
                        }
                        if (rejectRemove && change is QueryDatasetChange.Removed && change.dataset.name == orders) {
                            error("remove refused")
                        }
                    }

                    override fun apply(change: QueryDatasetChange) = Unit
                },
            )
            rows = listOf(row("orders", 1, at = now))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders].assert().isNotNull()

            // When both unavailable put and fallback remove are refused, the dataset leaves all the same, and its removal is
            // owed so a later retirement makes it again.
            rejectRemove = true
            now += 1_000
            val unreadableAccess = listOf(
                PublishedDatasetAccessSource(
                    alias = "o",
                    context = "shop",
                    aggregate = "order",
                    policyMode = "declarative",
                    policyRule = "{}",
                ),
            )
            rows = listOf(row("orders", 2, at = now, accessSources = unreadableAccess))
            watcher.sync().assert().isEqualTo(0)
            datasets[orders].assert().isNull()
            watcher.refused.keys.assert().containsExactly(orders)
            watcher.failedCommits.keys.assert().containsExactly(orders)

            // Once the listener follows removals, retiring has it follow this one.
            rejectRemove = false
            now += 1_000
            rows = listOf(row("orders", 2, at = now, retired = true))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders].assert().isNull()
            watcher.refused.assert().isEmpty()

            // When unavailable put is refused and fallback remove succeeds, the dataset is withdrawn immediately.
            now += 1_000
            rows = listOf(row("orders", 3, at = now))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders].assert().isNotNull()

            now += 1_000
            rows = listOf(row("orders", 4, at = now, accessSources = unreadableAccess))
            watcher.sync().assert().isEqualTo(1)
            datasets[orders].assert().isNull()
            watcher.refused.keys.assert().containsExactly(orders)
        }

    @Test
    fun `a failing publication in one dataset does not abort sync for later datasets in the same pass`(): Unit =
        runBlocking {
            val bad = DatasetName.of("shop", "broken")
            val good = DatasetName.of("shop", "healthy")
            val badMetric = listOf(
                DatasetMetric(name = "p_bad", kind = DatasetMetricKind.PERCENTILE, field = "note", quantile = 1.5),
            )
            rows = listOf(
                row("broken", 1, at = now, metrics = badMetric),
                row("healthy", 1, at = now + 100),
            )
            watcher.sync().assert().isEqualTo(2)
            watcher.synced.assert().isTrue()
            watcher.lastSuccess.assert().isEqualTo(now)
            datasets[bad]!!.unavailable.assert().isEqualTo(DatasetPublicationWatcher.UNREADABLE_PUBLICATION)
            datasets[good]!!.unavailable.assert().isNull()
            datasets[good]!!.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_healthy_v1")
            watcher.refused.keys.assert().containsExactly(bad)
        }

    @Test
    fun `wrapped fatal JVM error from dataset listener escapes put, withhold, and remove during sync`(): Unit =
        runBlocking {
            var failOn: String? = "put"
            datasets.listen(
                object : QueryDatasetListener {
                    override fun validate(change: QueryDatasetChange) {
                        when (failOn) {
                            "put" -> if (change !is QueryDatasetChange.Removed && change.dataset.unavailable == null) {
                                throw IllegalStateException("wrapped", OutOfMemoryError("put-oom"))
                            }
                            "withhold" -> if (change !is QueryDatasetChange.Removed && change.dataset.unavailable != null) {
                                throw IllegalStateException("wrapped", OutOfMemoryError("withhold-oom"))
                            }
                            "remove" -> if (change is QueryDatasetChange.Removed) {
                                throw IllegalStateException("wrapped", OutOfMemoryError("remove-oom"))
                            }
                        }
                    }

                    override fun apply(change: QueryDatasetChange) = Unit
                },
            )
            rows = listOf(row("orders", 1, at = now))
            assertThrows<OutOfMemoryError> { watcher.sync() }.message.assert().isEqualTo("put-oom")

            failOn = null
            watcher.sync().assert().isEqualTo(1)

            failOn = "withhold"
            now += 1_000
            val unreadableAccess = listOf(
                PublishedDatasetAccessSource(
                    alias = "o",
                    context = "shop",
                    aggregate = "order",
                    policyMode = "declarative",
                    policyRule = "{}",
                ),
            )
            rows = listOf(row("orders", 2, at = now, accessSources = unreadableAccess))
            assertThrows<OutOfMemoryError> { watcher.sync() }.message.assert().isEqualTo("withhold-oom")

            failOn = "remove"
            now += 1_000
            rows = listOf(row("orders", 2, at = now, retired = true))
            assertThrows<OutOfMemoryError> { watcher.sync() }.message.assert().isEqualTo("remove-oom")
        }

    @Test
    fun `the watcher should start and stop`() {
        rows = emptyList()
        watcher.start()
        watcher.isRunning.assert().isTrue()
        watcher.stop()
        watcher.isRunning.assert().isFalse()
    }

    @Test
    fun `post-synced background sync failures mark datasetPublications health DEGRADED and recover to UP`(): Unit =
        runBlocking {
            var failSync = false
            val flakyApi = mockk<NodeQueryApi> {
                every { trusted().unbounded().observing(any()).snapshots(DatasetState::class.java).list(any()) } answers {
                    if (failSync) throw java.io.IOException("secret store outage message")
                    flowOf(*rows.toTypedArray())
                }
            }
            val flakyWatcher = DatasetPublicationWatcher(
                { flakyApi },
                QueryDatasets(),
                Duration.ofMillis(10),
                Duration.ofMinutes(5),
                testCatalogServerLaunch,
                clock,
            )
            val indicator = AnalyticsCatalogConfiguration().datasetPublicationsHealthIndicator(flakyWatcher)

            // Initial sync succeeds -> UP.
            rows = listOf(row("orders", 1, at = now))
            flakyWatcher.sync().assert().isEqualTo(1)
            indicator.health(true)!!.status.assert().isEqualTo(org.springframework.boot.health.contributor.Status.UP)

            // Subsequent background sync failure -> DEGRADED with exception class name only.
            failSync = true
            flakyWatcher.start()
            try {
                eventually("datasetPublications reports DEGRADED on background sync failure", Duration.ofSeconds(2)) {
                    indicator.health(true)!!.status == AnalyticsCatalogConfiguration.DEGRADED
                }
                val degraded = indicator.health(true)!!
                degraded.details["lastError"].assert().isEqualTo(java.io.IOException::class.java.name)
                degraded.details.toString().assert().doesNotContain("secret store outage message")

                // Recovery clears lastError and returns to UP.
                failSync = false
                eventually("datasetPublications recovers to UP", Duration.ofSeconds(2)) {
                    indicator.health(true)!!.status == org.springframework.boot.health.contributor.Status.UP
                }
                indicator.health(true)!!.details.containsKey("lastError").assert().isFalse()
            } finally {
                flakyWatcher.stop()
            }
        }

    @Test
    fun `a QueryDatasetListener commit failure should degrade datasetPublications health instead of reporting UP`():
        Unit = runBlocking {
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) = Unit

                override fun prepare(change: QueryDatasetChange): () -> Unit = {
                    throw IllegalStateException("secret gateway commit failure")
                }
            },
        )
        rows = listOf(row("orders", 1, at = now))
        watcher.sync()
        val health = AnalyticsCatalogConfiguration().datasetPublicationsHealthIndicator(watcher).health(true)!!
        health.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
        health.details.toString().assert().doesNotContain("secret gateway commit failure")
        watcher.refused.keys.assert().contains(DatasetName.of("shop", "orders"))
    }

    private fun artifact(name: String, version: Int, context: String = "shop") = DatasetArtifact(
        context = context,
        name = name,
        version = version,
        database = "wow_datasets",
        view = "ds_${context}_${name}_v$version",
        ddl = "CREATE OR REPLACE VIEW ...",
        scope = DatasetScope(tenant = "tenant_id", owner = "owner_id"),
        fields = listOf(
            DatasetField("phone", title = "Phone", sensitivity = DatasetSensitivity(SensitivityLevel.DISPLAY, 3)),
            DatasetField("note"),
        ),
        sources = listOf("s"),
        title = "Orders",
        // The catalog's binder refuses a sensitive identity, and so does the node (#7810).
        identity = "note",
        sourceColumns = emptyList(),
    )

    private fun row(
        name: String,
        version: Int,
        at: Long,
        retired: Boolean = false,
        revision: Boolean? = null,
        context: String = "shop",
        catalogHosted: Boolean = true,
        tags: Set<String> = emptySet(),
        stableChannelVersion: Int? = null,
        accessSources: List<PublishedDatasetAccessSource> = emptyList(),
        metrics: List<DatasetMetric> = emptyList(),
    ): Snapshot<DatasetState> {
        val definition =
            DatasetDefinition(listOf(DatasetSource("o", "s")), "o", listOf(DatasetColumn("phone", from = "o.p")))
        val state = DatasetState().apply {
            onSourcing(DatasetDrafted(context, name, definition, listOf("s")))
            (1..version).map { v ->
                val base = artifact(name, v, context)
                if (v == version) base.copy(accessSources = accessSources, metrics = metrics) else base
            }
                .forEach { onSourcing(DatasetPublished(it, definition)) }
            if (!catalogHosted || tags.isNotEmpty()) {
                onSourcing(
                    DatasetDistributionConfigured(
                        DatasetDistribution(
                            targets = DatasetDistributionTargets(catalogHosted = catalogHosted, tags = tags),
                        ),
                    ),
                )
            }
            if (stableChannelVersion != null) {
                onSourcing(DatasetChannelPromoted(DatasetDistribution.STABLE_CHANNEL, stableChannelVersion))
            }
            if (retired) onSourcing(DatasetRetired(version))
            revision?.let { onSourcing(DatasetNeedsRevision(listOf("a source changed"), serving = it)) }
        }
        val type = AnalyticsCatalogContract.Dataset.TYPE
        return Snapshot.of(
            type.ref(
                AnalyticsCatalogContext.TENANT_ID,
                "$context.$name"
            ),
            version, Scope.NONE, emptyMap(), false, null, 0, at, state
        )
    }
}
