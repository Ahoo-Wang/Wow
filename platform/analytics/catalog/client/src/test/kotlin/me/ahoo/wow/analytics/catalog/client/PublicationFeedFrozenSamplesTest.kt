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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.policy.AccessRuleJson
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText

/**
 * What the catalog of each minor answered on its publication feed, and the copy a node of it saved, as this version
 * reads them (`frozen/<x.Y.0>/publication-feed.json` and `lkg-snapshot.json`, [FrozenSamples]). A node runs beside a
 * catalog of another minor, and starts from a copy the version before it saved: a member renamed on both sides at once
 * would pass every other test and fail here.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class PublicationFeedFrozenSamplesTest {
    /** First: under the update switch it writes the directory the next tests read. */
    @Test
    @Order(1)
    fun `the feed and the saved copy should be the current minor's frozen samples`(@TempDir directory: Path) {
        val saved = directory.resolve(LKG_FILE)
        DatasetCatalogLkgStore(saved).save(LKG_10_0_0)
        FrozenSamples.verifyOrUpdate(
            linkedMapOf(
                FEED_FILE to rendered(FEED_10_0_0),
                LKG_FILE to rendered(WowJson.mapper.readTree(saved.readText())),
            ),
        )
    }

    @Test
    @Order(2)
    fun `every frozen feed should be read whole and served as it was published`() {
        frozen().forEach { directory ->
            val release = directory.name
            val expected = feedOf(release)
            val read = CatalogFeedReading.read(directory.resolve(FEED_FILE).readBytes())
            read.unread.assert().describedAs("$release unread").isEmpty()
            read.feed.assert().describedAs("$release feed").isEqualTo(expected)
            read.feed.datasets.map { it.status }.assert().describedAs("$release statuses")
                .containsExactly("PUBLISHED", "NEEDS_REVISION", "RETIRED")
            verifyServed(release, read.feed.datasets)
        }
    }

    @Test
    @Order(3)
    fun `every frozen copy a node saved should load, of schema version 1, and serve the same datasets`() {
        frozen().forEach { directory ->
            val release = directory.name
            val snapshot = checkNotNull(DatasetCatalogLkgStore(directory.resolve(LKG_FILE)).load()) { "$release copy" }
            snapshot.schemaVersion.assert().describedAs("$release schemaVersion").isEqualTo(1)
            snapshot.channel.assert().describedAs("$release channel").isEqualTo("canary")
            snapshot.cursor.assert().describedAs("$release cursor").isEqualTo(42L)
            snapshot.savedAt.assert().describedAs("$release savedAt").isEqualTo(1_767_225_600_000L)
            snapshot.assert().describedAs("$release copy").isEqualTo(copyOf(release))
            verifyServed(release, snapshot.datasets)
        }
    }

    private fun frozen(): List<Path> = FrozenSamples.directories().also {
        it.assert().describedAs("Versioned frozen directories").isNotEmpty()
    }

    /** What a node serves of the [publications] every minor so far has published: literals, whatever wrote them. */
    private fun verifyServed(release: String, publications: List<Publication>) {
        val orders = servedOf(publications.single { it.name == "shop.orders" })
        orders.skippedMetrics.assert().describedAs("$release skipped KPIs").isEmpty()
        verifyDataset(release, orders.dataset)
        verifyFields(release, orders.dataset)
        verifyAccess(release, orders.dataset)
        verifyMetrics(release, orders.dataset)

        val visits = servedOf(publications.single { it.name == "shop.visits" }).dataset
        visits.scope.tenantless.assert().describedAs("$release tenantless").isTrue()
        visits.scope.accessSources.assert().describedAs("$release ungoverned").isEmpty()
        visits.unavailable.assert().describedAs("$release unavailable").isEqualTo("needs revision")
        visits.storage.has("deduplicate").assert().describedAs("$release deduplicate").isFalse()
    }

    private fun servedOf(publication: Publication): DecodedPublication.Servable {
        val decoded = PublicationCodec.decode(publication)
        check(decoded is DecodedPublication.Servable) { (decoded as DecodedPublication.Withheld).reason }
        return decoded
    }

    private fun verifyDataset(release: String, dataset: QueryDataset) {
        dataset.name.assert().describedAs(release).isEqualTo(DatasetName.of("shop", "orders"))
        dataset.title.assert().describedAs(release).isEqualTo("Orders")
        dataset.description.assert().describedAs(release).isEqualTo("One row per order")
        dataset.identity?.path.assert().describedAs(release).isEqualTo("order_id")
        dataset.eventTime?.path.assert().describedAs(release).isEqualTo("created_at")
        dataset.unavailable.assert().describedAs(release).isNull()
        dataset.tags.assert().describedAs(release).containsExactly("finance", "retail")
        dataset.storage.assert().describedAs(release).isEqualTo(
            WowJson.mapper.readTree(
                """{"backend":"clickhouse","table":"wow_datasets.ds_shop_orders_v3","deduplicate":"LAST_EVENT"}""",
            ),
        )
        with(dataset.scope) {
            tenantless.assert().describedAs(release).isFalse()
            tenant?.path.assert().describedAs(release).isEqualTo("tenant_id")
            owner?.path.assert().describedAs(release).isEqualTo("owner_id")
            space?.path.assert().describedAs(release).isEqualTo("space_id")
        }
    }

    private fun verifyFields(release: String, dataset: QueryDataset) {
        val fields = dataset.declaration.fields.mapKeys { (field, _) -> field.path }
        fields.keys.assert().describedAs("$release fields").containsExactly(
            "tenant_id", "owner_id", "space_id", "order_id", "created_on", "created_at", "paid_on", "amount", "currency",
            "shipping", "weight", "lead_time", "status", "tags", "phone", "card",
        )
        fields.mapValues { (_, field) -> (field.semanticType as? DeclarationValue.Set)?.value }
            .filterValues { it != null }.assert().describedAs("$release semantics").isEqualTo(
                mapOf(
                    "order_id" to semanticTypeOf { reference("shop", "order", tenantField = "tenant_id") },
                    "created_on" to Temporal.Date,
                    "created_at" to Temporal.Epoch.of(TimeUnit.SECONDS),
                    "paid_on" to Temporal.Formatted.of("yyyy-MM-dd"),
                    "amount" to semanticTypeOf { money("CNY", 2) },
                    "shipping" to semanticTypeOf { moneyByField("currency", 2) },
                    "weight" to semanticTypeOf { decimal(3) },
                    "lead_time" to semanticTypeOf { duration(TimeUnit.MINUTES) },
                ),
            )
        fields.mapValues { (_, field) -> (field.maskRule as? DeclarationValue.Set)?.value?.let { it.level to it.mask } }
            .filterValues { it != null }.assert().describedAs("$release protection").isEqualTo(
                mapOf(
                    "phone" to (SensitivityLevel.DISPLAY to QueryMask.Keep.of(3, 4)),
                    "card" to (SensitivityLevel.CONFIDENTIAL to QueryMask.REDACT),
                ),
            )
        with(fields.getValue("amount")) {
            stated(kind).assert().describedAs(release).isEqualTo(QueryValueKind.SCALAR)
            stated(valueTypes).assert().describedAs(release).isEqualTo(setOf(QueryValueType.DECIMAL))
            stated(nullable).assert().describedAs(release).isEqualTo(true)
            stated(title).assert().describedAs(release).isEqualTo("Amount")
            stated(description).assert().describedAs(release).isEqualTo("What the buyer pays")
        }
        stated(fields.getValue("tenant_id").nullable).assert().describedAs(release).isEqualTo(false)
        with(fields.getValue("status")) {
            stated(enumValues).orEmpty().map { it.asString() }.assert().describedAs(release)
                .containsExactly("PAID", "SHIPPED")
            stated(enumDescriptions).mapKeys { (value, _) -> value.asString() }.assert().describedAs(release)
                .isEqualTo(mapOf("PAID" to "Paid"))
        }
        with(fields.getValue("tags")) {
            stated(kind).assert().describedAs(release).isEqualTo(QueryValueKind.ARRAY)
            stated(checkNotNull(stated(items)).valueTypes).assert().describedAs(release)
                .isEqualTo(setOf(QueryValueType.STRING))
        }
        dataset.fieldGroups.assert().describedAs(release).isEqualTo(mapOf(QueryField("amount") to "finance"))
        dataset.exactNumbers.assert().describedAs(release).isEqualTo(mapOf(QueryField("amount") to true))
    }

    private fun <T> stated(declared: DeclarationValue<T>): T = (declared as DeclarationValue.Set).value

    private fun verifyAccess(release: String, dataset: QueryDataset) {
        val (primary, joined) = dataset.scope.accessSources
        with(primary) {
            alias.assert().describedAs(release).isEqualTo("o")
            aggregate.assert().describedAs(release).isEqualTo(AggregateType("shop", "order"))
            role.assert().describedAs(release).isEqualTo(DatasetAccessSourceRole.PRIMARY)
            mode.assert().describedAs(release).isEqualTo(DatasetJoinAccessMode.RESTRICT)
            allowUnmatched.assert().describedAs(release).isFalse()
            accessColumnPrefix.assert().describedAs(release).isEqualTo("__access_o_")
            rawAccessColumn.assert().describedAs(release).isEqualTo("__access_o__raw")
            dependentColumns.assert().describedAs(release).isEqualTo(setOf("order_id"))
            ownership.assert().describedAs(release).isEqualTo(Ownership.OWNER)
            service.assert().describedAs(release).isEqualTo("shop-service")
            AccessRuleJson.toCanonicalJson(checkNotNull(accessRule)).assert().describedAs(release).isEqualTo(RULE)
        }
        with(joined) {
            alias.assert().describedAs(release).isEqualTo("c")
            aggregate.assert().describedAs(release).isEqualTo(AggregateType("crm", "customer"))
            role.assert().describedAs(release).isEqualTo(DatasetAccessSourceRole.LEFT)
            mode.assert().describedAs(release).isEqualTo(DatasetJoinAccessMode.MASK_COLUMNS)
            allowUnmatched.assert().describedAs(release).isTrue()
            dependentColumns.assert().describedAs(release).isEqualTo(setOf("phone"))
            ownership.assert().describedAs(release).isEqualTo(Ownership.TENANT)
            service.assert().describedAs(release).isEqualTo("crm-service")
            // A delegated policy: its own service decides, so the node is given no rule.
            accessRule.assert().describedAs(release).isNull()
        }
    }

    private fun verifyMetrics(release: String, dataset: QueryDataset) {
        val metrics = dataset.metrics.associateBy { it.name }
        metrics.keys.assert().describedAs("$release KPIs").containsExactly("paid_orders", "gmv", "p95", "currencies")
        val paid = metrics.getValue("paid_orders")
        paid.title.assert().describedAs(release).isEqualTo("Paid orders")
        paid.description.assert().describedAs(release).isEqualTo("Orders paid and not shipped")
        with((paid.metric as AggregationMetric.Count).filter as EqualFilter) {
            field.path.assert().describedAs(release).isEqualTo("status")
            value.assert().describedAs(release).isEqualTo("PAID")
        }
        val gmv = metrics.getValue("gmv")
        gmv.group.assert().describedAs(release).isEqualTo("revenue")
        gmv.semantic.assert().describedAs(release).isEqualTo(semanticTypeOf { money("CNY", 2) })
        with(gmv.metric as AggregationMetric.Numeric) {
            function.assert().describedAs(release).isEqualTo(AggregationFunction.SUM)
            (filter as InFilter).values.assert().describedAs(release).isEqualTo(listOf("PAID", "SHIPPED"))
        }
        (metrics.getValue("p95").metric as AggregationMetric.Percentile).percentile.assert()
            .describedAs(release).isEqualTo(95.0)
        metrics.getValue("currencies").metric.assert().describedAs(release)
            .isInstanceOf(AggregationMetric.DistinctCount::class.java)
    }

    private fun rendered(value: Any): String =
        WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n"

    private companion object {
        const val FEED_FILE = "publication-feed.json"
        const val LKG_FILE = "lkg-snapshot.json"

        /** An auditor, or whoever claims the row's region, as [AccessRuleJson] writes it, and its digest. */
        const val RULE = """{"rules":[{"role":"auditor","type":"has-role"},{"attribute":"region","operator":"equal",""" +
            """"type":"comparison","value":{"name":"region","type":"caller-claim"},"valueType":"string"}],"type":"any-of"}"""
        const val RULE_DIGEST = "7c26420824d890c005588f5da47d96afc775e36ff0bff936bc6fb322f118181a"

        private fun text(semantic: PublicationSemantic? = null, sensitive: PublicationSensitivity? = null) =
            PublicationField(kind = "scalar", types = listOf("string"), semantic = semantic, sensitive = sensitive)

        private fun number(type: String, semantic: PublicationSemantic) =
            PublicationField(kind = "scalar", types = listOf(type), semantic = semantic)

        private val ORDERS_FIELDS: Map<String, PublicationField> = linkedMapOf(
            "tenant_id" to text().copy(nullable = false),
            "owner_id" to text(),
            "space_id" to text(),
            "order_id" to text(
                PublicationSemantic(
                    "REFERENCE",
                    contextName = "shop",
                    aggregateName = "order",
                    tenantField = "tenant_id",
                ),
            ),
            "created_on" to text(PublicationSemantic("TEMPORAL_DATE")),
            "created_at" to number("integer", PublicationSemantic("TEMPORAL_EPOCH", timeUnit = "SECONDS")),
            "paid_on" to text(PublicationSemantic("TEMPORAL_FORMATTED", pattern = "yyyy-MM-dd")),
            "amount" to number("decimal", PublicationSemantic("MONEY", currency = "CNY", scale = 2)).copy(
                nullable = true,
                title = "Amount",
                description = "What the buyer pays",
                group = "finance",
                exactNumber = true,
            ),
            "currency" to text(),
            "shipping" to number("decimal", PublicationSemantic("MONEY", currencyField = "currency", scale = 2)),
            "weight" to number("decimal", PublicationSemantic("DECIMAL", scale = 3)),
            "lead_time" to number("integer", PublicationSemantic("DURATION", timeUnit = "MINUTES")),
            "status" to text().copy(
                enumValues = listOf(PublicationEnumValue("PAID", "Paid"), PublicationEnumValue("SHIPPED")),
            ),
            "tags" to PublicationField(kind = "array", items = text()),
            "phone" to text(sensitive = PublicationSensitivity("display", keepPrefix = 3, keepSuffix = 4)),
            "card" to text(sensitive = PublicationSensitivity("confidential", redact = true)),
        )

        private val ORDERS_SOURCES = listOf(
            PublicationAccessSource(
                alias = "o",
                context = "shop",
                aggregate = "order",
                role = "PRIMARY",
                accessMode = "RESTRICT",
                allowUnmatched = false,
                accessColumnPrefix = "__access_o_",
                rawAccessColumn = "__access_o__raw",
                dependentColumns = listOf("order_id"),
                ownership = "owner",
                policyMode = "declarative",
                policyDigest = RULE_DIGEST,
                policyRule = RULE,
                service = "shop-service",
            ),
            PublicationAccessSource(
                alias = "c",
                context = "crm",
                aggregate = "customer",
                joinKind = "LEFT",
                role = "LEFT",
                accessMode = "MASK_COLUMNS",
                accessColumnPrefix = "__access_c_",
                rawAccessColumn = "__access_c__raw",
                dependentColumns = listOf("phone"),
                ownership = "tenant",
                policyMode = "delegated",
                service = "crm-service",
            ),
        )

        private val ORDERS_METRICS = listOf(
            PublicationMetric(
                name = "paid_orders",
                title = "Paid orders",
                description = "Orders paid and not shipped",
                metric = "count",
                filter = PublicationMetricFilter("status", value = "PAID"),
            ),
            PublicationMetric(
                name = "gmv",
                metric = "sum",
                field = "amount",
                filter = PublicationMetricFilter("status", values = listOf("PAID", "SHIPPED")),
                semantic = PublicationSemantic("MONEY", currency = "CNY", scale = 2),
                group = "revenue",
            ),
            PublicationMetric(name = "p95", metric = "percentile", field = "amount", quantile = 0.95),
            PublicationMetric(name = "currencies", metric = "distinct_count", field = "currency"),
        )

        /** Every member a publication has, with every semantic, protection, scope, source and KPI it can hold. */
        private val ORDERS = Publication(
            name = "shop.orders",
            context = "shop",
            dataset = "orders",
            title = "Orders",
            description = "One row per order",
            schema = PublicationSchema(ORDERS_FIELDS),
            scope = PublicationScope(tenant = "tenant_id", owner = "owner_id", space = "space_id"),
            identity = "order_id",
            eventTime = "created_at",
            storage = PublicationStorage("clickhouse", "wow_datasets.ds_shop_orders_v3", "LAST_EVENT"),
            accessSources = ORDERS_SOURCES,
            metrics = ORDERS_METRICS,
            catalogVersion = 3,
            channel = "canary",
            tags = linkedSetOf("retail", "finance"),
            updatedAt = 1_767_225_500_000L,
        )

        /** One of no tenant column that serves nothing until its next version. */
        private val VISITS = Publication(
            name = "shop.visits",
            context = "shop",
            dataset = "visits",
            schema = PublicationSchema(mapOf("visitor" to text())),
            scope = PublicationScope(tenantless = true),
            storage = PublicationStorage("clickhouse", "wow_datasets.ds_shop_visits_v1"),
            catalogVersion = 1,
            channel = "canary",
            status = "NEEDS_REVISION",
            unavailable = "needs revision",
            updatedAt = 1_767_225_400_000L,
        )

        /** What 10.0.0 answered: a later minor writes a feed of its own, and this one stays as it is. */
        private val FEED_10_0_0 = PublicationFeed(
            channel = "canary",
            cursor = 42L,
            incremental = true,
            datasets = listOf(
                ORDERS,
                VISITS,
                Publication(name = "shop.legacy", context = "shop", dataset = "legacy", status = "RETIRED"),
            ),
        )

        /** What a node of 10.0.0 saved: what it applied, which a retired dataset is no part of. */
        private val LKG_10_0_0 = LkgSnapshot(
            channel = "canary",
            cursor = 42L,
            savedAt = 1_767_225_600_000L,
            datasets = listOf(ORDERS, VISITS),
        )

        fun feedOf(release: String): PublicationFeed = when (release) {
            "10.0.0" -> FEED_10_0_0
            else -> error("No expectations of the frozen publication feed of $release: add them beside 10.0.0's.")
        }

        fun copyOf(release: String): LkgSnapshot = when (release) {
            "10.0.0" -> LKG_10_0_0
            else -> error("No expectations of the frozen LKG copy of $release: add them beside 10.0.0's.")
        }
    }
}
