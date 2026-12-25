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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetAccessRole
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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetStorage
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.query.dataset.CatalogDatasetPublications
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.policy.AccessRuleJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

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
        sourceColumns = emptyList(),
    )

    @Test
    fun `should translate ClickHouse column types into storage-neutral schema fields and round-trip into QueryDataset`() {
        val descriptor = PublishedDatasetDescriptors.fromArtifact(
            artifact = sampleArtifact(),
            channel = DatasetDistribution.CANARY_CHANNEL,
            status = DatasetStatus.PUBLISHED,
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
    @OptIn(InternalWowApi::class) // The conversion a subscribing host reads the feed by.
    fun `a scope's protected column should be one field, sensitive, in the feed and for a host that reads it`() {
        val space = DatasetField("space_id", sensitivity = DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 1))
        val sample = sampleArtifact()
        val descriptor = PublishedDatasetDescriptors.fromArtifact(sample.copy(fields = listOf(space) + sample.fields))
        descriptor.schema.fields.filterValues { it.sensitive != null }.keys.assert()
            .containsExactlyInAnyOrder("space_id", "phone")
        val feed = WowJson.mapper.writeValueAsBytes(descriptor)
        val host = CatalogDatasetPublications.toQueryDataset(
            WowJson.mapper.readValue(feed, CatalogDatasetPublications.Descriptor::class.java),
        )
        listOf(PublishedDatasetDescriptors.toQueryDataset(descriptor), host).forEach { dataset ->
            dataset.scope.space.assert().isEqualTo(QueryField("space_id"))
            val fields = dataset.declaration.fields
            fields.getValue(QueryField("space_id")).maskRule.toString().assert().contains("DISPLAY")
            fields.getValue(QueryField("owner_id")).maskRule.toString().assert().doesNotContain("DISPLAY")
        }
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
            sourceColumns = listOf(SourceColumn("s/note", "String")),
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

        PublishedDatasetAccessSource("o", "shop", "order").alias.assert().isEqualTo("o")
        PublishedDatasetMetric(name = "gmv", metric = "SUM", field = "amount").name.assert().isEqualTo("gmv")
    }

    @Test
    fun `fromState returns null for RETIRED and withdrawal carries dataset name alone`() {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", "s")),
            subject = "o",
            columns = listOf(DatasetColumn("note", from = "o.note")),
        )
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
            sourceColumns = listOf(SourceColumn("s/note", "String")),
        )
        val retired = DatasetState().apply {
            onSourcing(DatasetDrafted("shop", "orders", definition, listOf("s")))
            onSourcing(DatasetPublished(artifact, definition))
            onSourcing(me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired(1))
        }
        PublishedDatasetDescriptors.fromState(retired).assert().isNull()
        val withdrawal = PublishedDatasetDescriptors.withdrawal(retired, channel = "canary", updatedAt = 99L)
        withdrawal.name.assert().isEqualTo("shop.orders")
        withdrawal.status.assert().isEqualTo(DatasetStatus.RETIRED)
        withdrawal.channel.assert().isEqualTo("canary")
        withdrawal.updatedAt.assert().isEqualTo(99L)
        withdrawal.storage.table.assert().isEmpty()
        withdrawal.schema.fields.assert().isEmpty()
        withdrawal.accessSources.assert().isEmpty()
    }

    private data class SampleOrder(val id: String)

    private val sampleOrderRule = accessPolicy<SampleOrder> {
        read(AccessAttribute.single<SampleOrder, String>("region", String::class.java) eq callerClaim("dept"))
        write(denyAll())
    }.readRule!!

    @Test
    fun `accessSources should round-trip into QueryDataset with declarative IR while hiding __access_ columns from schema`() {
        val orderRule = sampleOrderRule
        val artifact = sampleArtifact().copy(
            accessSources = listOf(
                PublishedDatasetAccessSource(
                    alias = "o",
                    context = "shop",
                    aggregate = "order",
                    role = DatasetAccessRole.PRIMARY,
                    accessMode = JoinAccessMode.RESTRICT,
                    accessColumnPrefix = "__access_o_",
                    rawAccessColumn = "__access_o__raw",
                    attributes = listOf(SourceAccessAttribute("region", "string", false)),
                    dependentColumns = listOf("order_id", "amount"),
                    ownership = "owner",
                    policyMode = "declarative",
                    policyDigest = AccessRuleJson.digest(orderRule),
                    policyRule = AccessRuleJson.toCanonicalJson(orderRule),
                    service = "shop-service",
                ),
                PublishedDatasetAccessSource(
                    alias = "c",
                    context = "crm",
                    aggregate = "customer",
                    role = DatasetAccessRole.LEFT,
                    accessMode = JoinAccessMode.MASK_COLUMNS,
                    allowUnmatched = true,
                    accessColumnPrefix = "__access_c_",
                    rawAccessColumn = "__access_c__raw",
                    dependentColumns = listOf("phone"),
                    ownership = "tenant",
                    policyMode = "delegated",
                    service = "crm-service",
                ),
                PublishedDatasetAccessSource(
                    alias = "r",
                    context = "ref",
                    aggregate = "country",
                    role = DatasetAccessRole.INNER,
                    accessMode = JoinAccessMode.REFERENCE_ONLY,
                ),
            ),
        )
        val descriptor = PublishedDatasetDescriptors.fromArtifact(artifact)
        descriptor.schema.fields.keys.none { it.startsWith("__access_") }.assert().isTrue()
        val sources = PublishedDatasetDescriptors.toQueryDataset(descriptor).scope.accessSources
        sources.size.assert().isEqualTo(3)
        sources[0].aggregate.assert().isEqualTo(AggregateType("shop", "order"))
        sources[0].role.assert().isEqualTo(DatasetAccessSourceRole.PRIMARY)
        sources[0].accessRule.assert().isEqualTo(orderRule)
        sources[1].mode.assert().isEqualTo(DatasetJoinAccessMode.MASK_COLUMNS)
        sources[1].accessRule.assert().isNull()
        sources[1].ownership.assert().isEqualTo(Ownership.TENANT)
        sources[2].role.assert().isEqualTo(DatasetAccessSourceRole.INNER)
        sources[2].mode.assert().isEqualTo(DatasetJoinAccessMode.REFERENCE_ONLY)
        sources[2].accessColumnPrefix.assert().isNull()
        sources.map { it.service }.assert().containsExactly("shop-service", "crm-service", null)
    }

    @Test
    fun `ClickHouseWarehouseCatalog catalogRowOf should parse access_attributes and policy metadata`() {
        val node = WowJson.mapper.readTree(
            """
            {
              "database": "default",
              "table": "shop__order__state_flat",
              "table_uuid": "00000000-0000-0000-0000-000000000001",
              "role": "state_flat",
              "service": "eshop",
              "context": "shop",
              "aggregate": "order",
              "ownership": "owner",
              "tenant_column": "tenant_id",
              "owner_column": "owner_id",
              "space_column": "space_id",
              "sensitive": [],
              "references": [],
              "event_revisions": {},
              "fingerprint": "fp1",
              "columns_hash": "ch1",
              "written_at": "2026-12-15 00:00:00.000",
              "writer": "sink",
              "access": "policy",
              "declared_paths": ["amount"],
              "access_attributes": [
                {"name": "region", "type": "string", "multiple": false},
                {"name": "tags", "type": "string", "multiple": true}
              ],
              "access_policy_mode": "declarative",
              "access_policy_digest": "abc123",
              "access_policy_rule": "{\"kind\":\"allow\"}"
            }
            """.trimIndent(),
        )
        val row = ClickHouseWarehouseCatalog.catalogRowOf(node)
        row.accessAttributes.assert().containsExactly(
            SourceAccessAttribute("region", "string", false),
            SourceAccessAttribute("tags", "string", true),
        )
        row.accessPolicyMode.assert().isEqualTo("declarative")
        row.accessPolicyDigest.assert().isEqualTo("abc123")
        row.accessPolicyRule.assert().isEqualTo("{\"kind\":\"allow\"}")
    }

    private fun semanticField(
        type: String,
        semantic: me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic,
        enumValues: List<me.ahoo.wow.analytics.catalog.api.dataset.DatasetEnumValue> = emptyList(),
    ) = me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetField(
        types = listOf(type),
        enumValues = enumValues,
        semantic = PublishedDatasetSemantic.from(semantic),
    )

    private fun richDescriptorFields() = mapOf(
        "tenant_id" to me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetField(
            types = listOf("string"),
            nullable = false,
        ),
        "d_date" to semanticField("string", me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.temporalDate()),
        "d_epoch" to semanticField(
            "integer",
            me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.temporalEpoch("SECONDS"),
        ),
        "d_fmt" to semanticField(
            "string",
            me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.temporalFormatted("yyyy-MM-dd"),
        ),
        "d_dec" to semanticField("decimal", me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.decimal(4)),
        "d_money" to semanticField(
            "decimal",
            me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.money(currency = "CNY", scale = 2),
        ).copy(group = "finance", exactNumber = true),
        "d_dur" to semanticField(
            "integer",
            me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.duration("MILLISECONDS"),
        ),
        "d_ref" to semanticField(
            "string",
            me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.reference("shop", "order", "tenant_id"),
            listOf(me.ahoo.wow.analytics.catalog.api.dataset.DatasetEnumValue("A", "Alpha")),
        ),
    )

    @Test
    fun `toQueryDataset decodes all PublishedDatasetSemantic variants and enumValues`() {
        val descriptor = me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetDescriptor(
            name = "shop.rich",
            context = "shop",
            dataset = "rich",
            channel = "stable",
            catalogVersion = 1,
            etag = "e1",
            status = DatasetStatus.PUBLISHED,
            title = "Rich",
            description = "Rich semantic dataset",
            tags = setOf("sales"),
            scope = DatasetScope(tenant = "tenant_id"),
            storage = PublishedDatasetStorage("clickhouse", "wow_datasets.ds_shop_rich_v1"),
            metrics = listOf(
                PublishedDatasetMetric(
                    name = "gmv",
                    title = "GMV",
                    metric = "sum",
                    field = "d_money",
                    semantic = PublishedDatasetSemantic.from(
                        me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.money(
                            currency = "CNY",
                            scale = 2,
                        ),
                    ),
                    group = "revenue",
                ),
                PublishedDatasetMetric(
                    name = "order_cnt",
                    metric = "count",
                    filter = me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricFilter(
                        field = "d_ref",
                        value = "A",
                    ),
                ),
            ),
            schema = me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSchema(richDescriptorFields()),
        )
        val queryDataset = PublishedDatasetDescriptors.toQueryDataset(descriptor)
        queryDataset.description.assert().isEqualTo("Rich semantic dataset")
        queryDataset.tags.assert().containsExactly("sales")
        queryDataset.fieldGroups.assert().isEqualTo(mapOf(QueryField("d_money") to "finance"))
        queryDataset.exactNumbers.assert().isEqualTo(mapOf(QueryField("d_money") to true))
        queryDataset.metrics.map { it.name }.assert().containsExactly("gmv", "order_cnt")
        queryDataset.declaration.fields.keys.map { it.path }.assert()
            .containsExactlyInAnyOrder("tenant_id", "d_date", "d_epoch", "d_fmt", "d_dec", "d_money", "d_dur", "d_ref")
        listOf("d_money", "d_dur", "d_dec").forEach { name ->
            (
                queryDataset.declaration.fields.getValue(QueryField(name)).semanticType
                is me.ahoo.wow.query.schema.DeclarationValue.Set
                ).assert().isTrue()
        }
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `golden publication produces equal QueryDataset on catalog node and remote host`() {
        val descriptor = me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetDescriptor(
            name = "shop.rich",
            context = "shop",
            dataset = "rich",
            channel = "stable",
            catalogVersion = 1,
            etag = "e1",
            status = DatasetStatus.PUBLISHED,
            title = "Rich",
            description = "Rich semantic dataset",
            tags = setOf("sales"),
            scope = DatasetScope(tenant = "tenant_id"),
            storage = PublishedDatasetStorage("clickhouse", "wow_datasets.ds_shop_rich_v1"),
            metrics = listOf(
                PublishedDatasetMetric(
                    name = "p95",
                    metric = "percentile",
                    field = "d_money",
                    quantile = 0.95,
                ),
            ),
            schema = me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSchema(richDescriptorFields()),
        )
        val catalogDataset = PublishedDatasetDescriptors.toQueryDataset(descriptor)
        val hostDataset = CatalogDatasetPublications.toQueryDataset(
            WowJson.mapper.readValue(
                WowJson.mapper.writeValueAsBytes(descriptor),
                CatalogDatasetPublications.Descriptor::class.java,
            ),
        )
        catalogDataset.name.assert().isEqualTo(hostDataset.name)
        catalogDataset.scope.assert().isEqualTo(hostDataset.scope)
        catalogDataset.storage.assert().isEqualTo(hostDataset.storage)
        catalogDataset.declaration.assert().isEqualTo(hostDataset.declaration)
        catalogDataset.metrics.assert().isEqualTo(hostDataset.metrics)
        catalogDataset.tags.assert().isEqualTo(hostDataset.tags)
        catalogDataset.fieldGroups.assert().isEqualTo(hostDataset.fieldGroups)
        catalogDataset.exactNumbers.assert().isEqualTo(hostDataset.exactNumbers)
    }
}
