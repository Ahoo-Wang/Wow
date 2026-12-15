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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetServingMode
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetStorage
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

@OptIn(ExperimentalWowApi::class)
class PublishedDatasetDescriptorsTest {
    private fun sampleArtifact(): DatasetArtifact = DatasetArtifact(
        context = "shop",
        name = "sales",
        version = 2,
        database = "wow_datasets",
        view = "ds_shop_sales_abc_v2",
        ddl = "CREATE OR REPLACE VIEW wow_datasets.ds_shop_sales_abc_v2 AS SELECT 1",
        select = "SELECT 1",
        title = "Sales",
        scope = DatasetScope(tenant = "tenant_id", owner = "owner_id", space = "space_id"),
        identity = "order_id",
        eventTime = "paid_at",
        sources = listOf("warehouse:db:orders"),
        fields = listOf(
            DatasetField("order_id", reference = DatasetReference("shop", "order")),
            DatasetField("paid_at", title = "Paid At"),
            DatasetField("qty"),
            DatasetField("amount"),
            DatasetField("active"),
            DatasetField("labels"),
            DatasetField("raw_map"),
            DatasetField("no_type"),
            DatasetField("phone", sensitivity = DatasetSensitivity(SensitivityLevel.DISPLAY, 3, 2)),
        ),
        columns = listOf(
            SourceColumn("tenant_id", "LowCardinality(String)"),
            SourceColumn("owner_id", "String"),
            SourceColumn("space_id", "String"),
            SourceColumn("order_id", "UUID"),
            SourceColumn("paid_at", "DateTime64(3)"),
            SourceColumn("qty", "Nullable(UInt64)"),
            SourceColumn("amount", "Decimal(18, 2)"),
            SourceColumn("active", "Bool"),
            SourceColumn("labels", "Array(LowCardinality(String))"),
            SourceColumn("raw_map", "Map(String, String)"),
            SourceColumn("phone", "Nullable(String)"),
        ),
    )

    @Test
    fun `should translate ClickHouse column types into storage-neutral schema fields and round-trip into QueryDataset`() {
        val descriptor = PublishedDatasetDescriptors.fromArtifact(
            artifact = sampleArtifact(),
            channel = DatasetDistribution.CANARY_CHANNEL,
            status = DatasetStatus.PUBLISHED,
            servingMode = DatasetServingMode.APP_EMBEDDED,
            tags = setOf("sales", "retail"),
            updatedAt = 1234L,
        )
        descriptor.name.assert().isEqualTo("shop.sales")
        descriptor.catalogVersion.assert().isEqualTo(2)
        descriptor.channel.assert().isEqualTo("canary")
        descriptor.etag.assert().startsWith("2-")
        descriptor.storage.assert().isEqualTo(
            PublishedDatasetStorage(
                backend = PublishedDatasetStorage.CLICKHOUSE_BACKEND,
                table = "wow_datasets.ds_shop_sales_abc_v2",
                deduplicate = PublishedDatasetStorage.DEDUPLICATE_NONE,
            ),
        )
        descriptor.schema.fields.getValue("order_id").semantic.assert()
            .isEqualTo(PublishedDatasetSemantic.reference("shop", "order"))
        descriptor.schema.fields.getValue("paid_at").semantic.assert().isEqualTo(PublishedDatasetSemantic.DATE)
        descriptor.schema.fields.getValue("qty").types.assert().containsExactly("integer")
        descriptor.schema.fields.getValue("qty").nullable.assert().isEqualTo(true)
        descriptor.schema.fields.getValue("amount").types.assert().containsExactly("decimal")
        descriptor.schema.fields.getValue("active").types.assert().containsExactly("boolean")
        descriptor.schema.fields.getValue("labels").kind.assert().isEqualTo(QueryValueKind.ARRAY)
        descriptor.schema.fields.getValue("raw_map").kind.assert().isNull()
        descriptor.schema.fields.getValue("no_type").kind.assert().isNull()

        val withFinal = descriptor.copy(
            storage = descriptor.storage.copy(deduplicate = PublishedDatasetStorage.DEDUPLICATE_FINAL),
        )
        val queryDataset = PublishedDatasetDescriptors.toQueryDataset(withFinal)
        queryDataset.storage["table"].asString().assert().isEqualTo("wow_datasets.ds_shop_sales_abc_v2")
        queryDataset.storage["deduplicate"].asString().assert().isEqualTo("FINAL")
        queryDataset.scope.space.assert().isEqualTo(QueryField("space_id"))
        queryDataset.declaration.fields.getValue(QueryField("phone")).maskRule.toString().assert().contains("DISPLAY")
    }

    @Test
    fun `fromState should handle DRAFT, NEEDS_REVISION unavailable, and unmapped channels cleanly`() {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", "s")),
            subject = "o",
            columns = listOf(DatasetColumn("note", from = "o.note")),
        )
        val draft = DatasetState().apply {
            onSourcing(DatasetDrafted("shop", "orders", definition, listOf("s")))
        }
        PublishedDatasetDescriptors.fromState(draft).assert().isNull()

        val artifact = DatasetArtifact(
            context = "shop",
            name = "orders",
            version = 1,
            database = "wow_datasets",
            view = "ds_shop_orders_v1",
            ddl = "CREATE VIEW ...",
            scope = DatasetScope(tenant = "tenant_id"),
            fields = listOf(DatasetField("note")),
            sources = listOf("s"),
        )
        val needsRevision = DatasetState().apply {
            onSourcing(DatasetDrafted("shop", "orders", definition, listOf("s")))
            onSourcing(DatasetPublished(artifact, definition))
            onSourcing(DatasetNeedsRevision(listOf("source broken"), serving = false))
        }
        val revDesc = PublishedDatasetDescriptors.fromState(needsRevision)!!
        revDesc.status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
        revDesc.unavailable.assert().isEqualTo(DatasetPublicationWatcher.NEEDS_REVISION)

        // Canary-only channel returns null when queried for stable.
        val canaryOnly = DatasetState().apply {
            onSourcing(DatasetDrafted("shop", "orders", definition, listOf("s")))
            onSourcing(DatasetPublished(artifact, definition))
            onSourcing(
                DatasetDistributionConfigured(
                    DatasetDistribution(
                        targets = DatasetDistributionTargets(apps = setOf("a")),
                        channels = mapOf("canary" to 1),
                    ),
                ),
            )
        }
        PublishedDatasetDescriptors.fromState(canaryOnly, channel = "stable").assert().isNull()
        PublishedDatasetDescriptors.fromState(canaryOnly, channel = "canary")!!.catalogVersion.assert().isEqualTo(1)

        // Verify If-None-Match wildcard matching and auxiliary DTO construction.
        DatasetPublicationsRoute.matchesIfNoneMatch(listOf("*"), "\"1-abc\"").assert().isTrue()
        DatasetPublicationsRoute.matchesIfNoneMatch(listOf("\"0-old\", W/\"1-abc\""), "\"1-abc\"").assert().isTrue()
        DatasetPublicationsRoute.matchesIfNoneMatch(listOf("\"0-old\""), "\"1-abc\"").assert().isFalse()
        PublishedDatasetAccessSource("o", "shop", "order").alias.assert().isEqualTo("o")
        PublishedDatasetMetric(name = "gmv", metric = "SUM", field = "amount").name.assert().isEqualTo("gmv")
    }
}
