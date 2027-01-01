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
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * A publication whose protection this node cannot read is served unavailable, whatever was served under its name; any
 * other refusal leaves the version served before it.
 */
class DatasetCatalogProtectionTest {
    private fun fileDataset(name: String, title: String = "From File"): QueryDataset =
        QueryDataset.of(DatasetName.of("shop", name)) {
            tenant("tenant_id")
            title(title)
            field("tenant_id") {}
        }

    private fun simpleDescriptor(dataset: String, status: String = "PUBLISHED"): Publication =
        Publication(
            name = "shop.$dataset",
            context = "shop",
            dataset = dataset,
            schema = PublicationSchema(
                mapOf("tenant_id" to PublicationField(kind = "scalar", types = listOf("string"))),
            ),
            scope = PublicationScope(tenant = "tenant_id"),
            status = status,
        )

    private fun unreadable(title: String? = null) = simpleDescriptor("orders").copy(
        title = title,
        catalogVersion = 2,
        accessSources = listOf(
            PublicationAccessSource(
                "o",
                "shop",
                "order",
                policyMode = "declarative",
                policyRule = "{}"
            ),
        ),
    )

    private val orders = DatasetName.of("shop", "orders")

    private fun following(
        datasets: QueryDatasets,
        vararg publications: Publication,
        lkg: Path? = null,
        precedence: DatasetPrecedence = DatasetPrecedence.FILE_FIRST,
    ): DatasetCatalogSubscriber {
        val feeds = ArrayDeque(publications.toList())
        return DatasetCatalogSubscriber(
            datasets,
            DatasetCatalogOptions(endpoint = "http://catalog", lkgPath = lkg, precedence = precedence),
            launch = testCatalogLaunch,
            client = CatalogFeedClient { since ->
                val next = feeds.removeFirstOrNull() ?: throw IOException("unreachable")
                CatalogFeedReading.Read(
                    PublicationFeed(incremental = since != null, datasets = listOf(next)),
                )
            },
        )
    }

    @Test
    fun `a publication whose protection cannot be read is served unavailable until one it can read (#10127)`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val lkg = tempDir.resolve("lkg.json")
        val datasets = QueryDatasets()
        val readable = simpleDescriptor("orders")
        val subscriber =
            following(datasets, readable, unreadable(), unreadable(), readable, readable, unreadable(), lkg = lkg)
        subscriber.sync()
        datasets[orders]!!.unavailable.assert().isNull()
        // The same unreadable publication at the next sync stays refused and unavailable.
        repeat(2) {
            subscriber.sync()
            datasets[orders]!!.unavailable.assert().isEqualTo("this node cannot read its protection")
            subscriber.refused.keys.assert().containsExactly(orders)
        }
        repeat(2) {
            subscriber.sync()
            datasets[orders]!!.unavailable.assert().isNull()
            subscriber.refused.assert().isEmpty()
        }
        subscriber.sync()

        // A restart without the catalog: the snapshot holds the publication, refused again, and no version before it.
        val restarted = QueryDatasets()
        val offline = following(restarted, lkg = lkg)
        offline.initialSync()
        offline.servingLkg.assert().isTrue()
        restarted[orders]!!.unavailable.assert().isEqualTo("this node cannot read its protection")
        offline.refused.keys.assert().containsExactly(orders)
    }

    @Test
    fun `a withheld dataset keeps its own refusal after another, leaves with a full feed, and its snapshot is written again`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val datasets = QueryDatasets()
        val unnamed = simpleDescriptor("orders").copy(catalogVersion = 3, identity = "undeclared")
        val feeds = ArrayDeque(listOf(unreadable(), unnamed, unreadable(), unreadable(), null))
        val parent = tempDir.resolve("lkg")
        java.nio.file.Files.writeString(parent, "a file where the directory goes")
        val lkg = parent.resolve("lkg.json")
        val options = DatasetCatalogOptions(
            endpoint = "http://catalog",
            lkgPath = lkg,
            reconcileInterval = Duration.ofMinutes(5),
        )
        val subscriber = DatasetCatalogSubscriber(
            datasets,
            options,
            launch = testCatalogLaunch,
            client = CatalogFeedClient { since ->
                val next = feeds.removeFirst()
                CatalogFeedReading.Read(
                    PublicationFeed(incremental = since != null, datasets = listOfNotNull(next)),
                )
            },
            clock = clock,
        )
        subscriber.sync()
        val reason = subscriber.refused.getValue(orders)
        datasets[orders]!!.unavailable.assert().isEqualTo("this node cannot read its protection")
        subscriber.sync()
        subscriber.refused.getValue(orders).assert().contains("undeclared")
        datasets[orders]!!.unavailable.assert().isEqualTo("this node cannot read its publication")
        // No change, but the snapshot misses the publication: it is written once it can be.
        subscriber.sync()
        subscriber.refused.getValue(orders).assert().isEqualTo(reason)
        java.nio.file.Files.delete(parent)
        subscriber.sync()
        java.nio.file.Files.readString(DatasetCatalogLkgStore.pathFor(lkg, options)).assert().contains("shop.orders")
        now += Duration.ofMinutes(6).toMillis()
        subscriber.sync()
        datasets[orders].assert().isNull()
        subscriber.refused.assert().isEmpty()
    }

    private var now = 1_000L
    private val clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }

    @Test
    fun `under catalog-first an unreadable publication withholds the file's dataset, and its end gives it back`(): Unit =
        runBlocking {
            val datasets = QueryDatasets(listOf(fileDataset("orders", "From File")))
            val retired = simpleDescriptor("orders", status = "RETIRED")
            val subscriber =
                following(datasets, unreadable(), retired, precedence = DatasetPrecedence.CATALOG_FIRST)
            subscriber.sync()
            datasets[orders]!!.unavailable.assert().isNotNull()
            subscriber.sync()
            datasets[orders]!!.title.assert().isEqualTo("From File")
            datasets[orders]!!.unavailable.assert().isNull()
            subscriber.refused.assert().isEmpty()
        }

    @Test
    fun `listener refusals leave the version served before, while undecodable publications withhold or drop it`() {
        for (refusal in listOf<(String) -> Throwable>(::IllegalArgumentException, ::IllegalStateException)) {
            val datasets = QueryDatasets()
            datasets.listen(
                object : QueryDatasetListener {
                    override fun validate(change: QueryDatasetChange) {
                        val unservable = change.dataset.title == "unservable" || change.dataset.unavailable != null
                        if (unservable && change !is QueryDatasetChange.Removed) {
                            throw refusal("No backend serves it.")
                        }
                    }

                    override fun apply(change: QueryDatasetChange) = Unit
                },
            )
            val unservable = simpleDescriptor("orders").copy(title = "unservable", catalogVersion = 2)
            val unnamed = simpleDescriptor("orders").copy(catalogVersion = 3, identity = "undeclared")
            val readable = simpleDescriptor("orders")
            val subscriber = following(datasets, readable, unservable, unnamed, readable, unreadable(), readable)
            runBlocking {
                subscriber.sync()
                val served = datasets[orders]!!
                // Listener refusal on datasets.put leaves the previously served version intact.
                subscriber.sync()
                datasets[orders].assert().isSameAs(served)
                subscriber.refused.keys.assert().containsExactly(orders)
                // Undecodable publication (undeclared identity) is withheld and dropped when unavailable is also refused.
                subscriber.sync()
                datasets[orders].assert().isNull()
                subscriber.refused.keys.assert().containsExactly(orders)
                // Readable publication restores serving.
                subscriber.sync()
                datasets[orders]!!.unavailable.assert().isNull()
                subscriber.refused.assert().isEmpty()
                // Unreadable protection is also withheld and dropped when unavailable is refused.
                subscriber.sync()
                datasets[orders].assert().isNull()
                subscriber.refused.keys.assert().containsExactly(orders)
                subscriber.sync()
                datasets[orders]!!.unavailable.assert().isNull()
                subscriber.refused.assert().isEmpty()
            }
        }
    }

    @Test
    fun `an uncompilable v2 publication is withheld across LKG restart and restored by v3`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val lkg = tempDir.resolve("lkg.json")
        val datasets = QueryDatasets()
        val v1 = simpleDescriptor("orders")
        val v2Broken = v1.copy(
            catalogVersion = 2,
            schema = PublicationSchema(
                mapOf(
                    "tenant_id" to PublicationField(kind = "scalar", types = listOf("string")),
                    "tags" to PublicationField(kind = "array"),
                ),
            ),
        )
        val v3Fixed = v1.copy(catalogVersion = 3, title = "Orders v3")
        val subscriber = following(datasets, v1, v2Broken, v3Fixed, lkg = lkg)

        subscriber.sync()
        datasets[orders]!!.unavailable.assert().isNull()

        subscriber.sync()
        datasets[orders]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PUBLICATION)
        subscriber.refused.keys.assert().containsExactly(orders)

        val restarted = QueryDatasets()
        val offline = following(restarted, lkg = lkg)
        offline.initialSync()
        offline.servingLkg.assert().isTrue()
        restarted[orders]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PUBLICATION)
        offline.refused.keys.assert().containsExactly(orders)

        subscriber.sync()
        datasets[orders]!!.unavailable.assert().isNull()
        datasets[orders]!!.title.assert().isEqualTo("Orders v3")
        subscriber.refused.assert().isEmpty()
    }

    @Test
    fun `LKG round trip preserves redact sensitivity and typed MetricFilter operands`(@TempDir tempDir: Path): Unit =
        runBlocking {
            val lkg = tempDir.resolve("lkg.json")
            val datasets = QueryDatasets()
            val descriptor = simpleDescriptor("orders").copy(
                schema = PublicationSchema(
                    mapOf(
                        "tenant_id" to PublicationField(kind = "scalar", types = listOf("string")),
                        "salary" to PublicationField(
                            kind = "scalar",
                            types = listOf("integer"),
                            sensitive = PublicationSensitivity("confidential", redact = true),
                        ),
                        "tier" to PublicationField(kind = "scalar", types = listOf("integer")),
                        "paid" to PublicationField(kind = "scalar", types = listOf("boolean")),
                    ),
                ),
                metrics = listOf(
                    PublicationMetric(
                        name = "tier_one",
                        metric = "count",
                        filter = PublicationMetricFilter(field = "tier", value = 1),
                    ),
                    PublicationMetric(
                        name = "paid_orders",
                        metric = "count",
                        filter = PublicationMetricFilter(field = "paid", value = true),
                    ),
                ),
            )
            following(datasets, descriptor, lkg = lkg).sync()

            val restarted = QueryDatasets()
            val offline = following(restarted, lkg = lkg)
            offline.initialSync()
            offline.servingLkg.assert().isTrue()
            val served = restarted[orders]!!
            val salaryRule = (
                served.declaration.fields.getValue(me.ahoo.wow.api.query.QueryField("salary")).maskRule
                    as me.ahoo.wow.query.schema.DeclarationValue.Set
                ).value
            salaryRule.mask.assert().isEqualTo(me.ahoo.wow.query.schema.QueryMask.REDACT)
            val filters = served.metrics.associate { it.name to it.metric.filter }
            (filters.getValue("tier_one") as me.ahoo.wow.api.query.EqualFilter).value.assert().isEqualTo(1)
            (filters.getValue("paid_orders") as me.ahoo.wow.api.query.EqualFilter).value.assert().isEqualTo(true)
        }

    @Test
    fun `LKG round trip preserves unknown Field, Sensitivity, and MetricFilter properties cleanly across restart`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val lkg = tempDir.resolve("lkg.json")
        val unknownFieldName = DatasetName.of("shop", "with_props")
        val unknownSensitiveName = DatasetName.of("shop", "with_strategy")
        val collisionFieldName = DatasetName.of("shop", "with_collision")
        val metricFilterName = DatasetName.of("shop", "with_metric_filter")
        fun doc(dataset: String, fields: String, metrics: String = "[]") = """
            {"name":"shop.$dataset","context":"shop","dataset":"$dataset","scope":{"tenant":"tenant_id"},
             "storage":{"backend":"clickhouse","table":"wow_datasets.$dataset"},
             "schema":{"fields":{"tenant_id":{"types":["string"]},$fields}},"metrics":$metrics}
        """.trimIndent()
        val entries = listOf(
            doc("with_props", """"profile":{"kind":"object","properties":{"phone":{"types":["string"]}}}"""),
            doc(
                "with_strategy",
                """"phone":{"types":["string"],"sensitive":{"level":"confidential","strategy":"t"}}""",
            ),
            doc("with_collision", """"phone":{"types":["string"],"unknownProperties":{"types":5}}"""),
            doc(
                "with_metric_filter",
                """"status":{"types":["string"]}""",
                """[{"name":"all_orders","metric":"count"},
                    {"name":"bad_op","metric":"count","filter":{"field":"status","operator":"NOT_IN","values":["X"]}}]""",
            ),
        ).joinToString(",")
        val parsed = CatalogFeedReading.read(
            """{"channel":"stable","cursor":10,"incremental":false,"datasets":[$entries],"next":null}""".toByteArray(),
        )
        parsed.unread.assert().isEmpty()

        val datasets = QueryDatasets()
        val subscriber = following(datasets, *parsed.feed.datasets.toTypedArray(), lkg = lkg)
        repeat(4) { subscriber.sync() }
        listOf(unknownFieldName, unknownSensitiveName, collisionFieldName).forEach { name ->
            datasets[name]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PROTECTION)
            subscriber.refused.keys.assert().contains(name)
        }
        datasets[metricFilterName]!!.unavailable.assert().isNull()
        datasets[metricFilterName]!!.metrics.map { it.name }.assert().containsExactly("all_orders")

        val restarted = QueryDatasets()
        val offline = following(restarted, lkg = lkg)
        offline.initialSync()
        offline.servingLkg.assert().isTrue()
        listOf(unknownFieldName, unknownSensitiveName, collisionFieldName).forEach { name ->
            restarted[name]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PROTECTION)
            offline.refused.keys.assert().contains(name)
        }
        restarted[metricFilterName]!!.unavailable.assert().isNull()
        restarted[metricFilterName]!!.metrics.map { it.name }.assert().containsExactly("all_orders")
    }

    @Test
    fun `declarative policy rule with overflowing float exponent is withheld with value-free refusal (#11556)`(): Unit =
        runBlocking {
            val overflowingToken = "1e2147483648"
            val publication = simpleDescriptor("orders").copy(
                catalogVersion = 2,
                accessSources = listOf(
                    PublicationAccessSource(
                        alias = "o",
                        context = "shop",
                        aggregate = "order",
                        policyMode = "declarative",
                        policyRule = """{"type":"comparison","attribute":"tier","valueType":"int","operator":"equal","value":{"type":"literal","value":$overflowingToken}}""",
                    ),
                ),
            )
            val decoded = PublicationCodec.decode(publication) as DecodedPublication.Withheld
            decoded.protection.assert().isTrue()
            decoded.reason.assert()
                .contains("Invalid AccessRule JSON", "tools.jackson.", "line 1, column ")
                .doesNotContain(overflowingToken)
            decoded.cause::class.java.assert().isEqualTo(IllegalArgumentException::class.java)
            decoded.cause.cause.assert().isNull()

            val datasets = QueryDatasets()
            val subscriber = following(datasets, publication)
            subscriber.sync()
            datasets[orders]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PROTECTION)
            subscriber.refused.getValue(orders).assert()
                .contains("Invalid AccessRule JSON", "tools.jackson.")
                .doesNotContain(overflowingToken)
        }
}
