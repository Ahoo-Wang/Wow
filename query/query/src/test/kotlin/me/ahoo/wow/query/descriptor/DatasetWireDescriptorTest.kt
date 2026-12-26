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

package me.ahoo.wow.query.descriptor

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.MaskStrategy
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DefaultDatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.EffectiveDataset
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.NumericFormat
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Reference
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Tests for S2-D1b Contract 2 (`QueryModelDescriptor` top-level `metrics` & `access`,
 * `FieldDescriptor` `exactNumber`/`group`/`tenantField`/`sensitivity`) aligned 1:1 with `wow-client`.
 */
class DatasetWireDescriptorTest {
    private suspend fun compile(dataset: QueryDataset, storage: InMemoryDatasetStorage): QueryModelDescriptor {
        val datasets = QueryDatasets(listOf(dataset))
        val storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets)
        val schema = QuerySchemaCatalog(
            storages = storages,
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        ).schema(QueryModelRef.Dataset(dataset.name))
        val gateway = DefaultQueryGateway(
            QueryModelRef.Dataset(dataset.name),
            checkNotNull(storage.binding(dataset)).backend,
            FixedQueryModelSchemaProvider(schema),
        )
        return gateway.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS, 20)
    }

    private fun richOrdersDataset(storage: InMemoryDatasetStorage): QueryDataset =
        QueryDataset.of(DatasetName.of("shop", "orders")) {
            tenant("tenant_id")
            identity("id")
            title("Orders")
            description("Order analytics wide table")
            tags("finance", "orders")
            access("shop.order", "order_id")
            lineage(QueryDatasetLineage.NONE)
            storage(storage.put("orders", emptyList()))
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
            field("order_tenant_id") { types(QueryValueType.STRING) }
            field("order_id") {
                types(QueryValueType.STRING)
                reference("shop", "order", tenantField = "order_tenant_id")
            }
            field("amount_cents") {
                types(QueryValueType.INTEGER)
                semantic(NumericFormat.Money(currency = "CNY", scale = 2))
            }
            field("qty") { types(QueryValueType.INTEGER) }
            field("phone") { types(QueryValueType.STRING) }
            field("email") { types(QueryValueType.STRING) }
            field("badge") { types(QueryValueType.STRING) }
            field("redacted_note") { types(QueryValueType.STRING) }
            sensitive("phone", SensitivityLevel.DISPLAY)
            sensitive("email", SensitivityLevel.DISPLAY, QueryMask.Keep.of(prefix = 1, suffix = 4))
            sensitive("redacted_note", SensitivityLevel.CONFIDENTIAL, QueryMask.REDACT)
            sensitive(
                "badge",
                SensitivityLevel.CONFIDENTIAL,
                QueryMask.Strategy.of("com.example.BadgeMask"),
                MaskStrategyResolver.of(mapOf("com.example.BadgeMask" to MaskStrategy { "***" })),
            )
            fieldGroup("order_id", "order")
            fieldGroup("amount_cents", "money")
            exactNumber("amount_cents", true)
            exactNumber("qty", false)
            metric(
                SemanticMetricDescriptor.of(
                    name = "gmv",
                    metric = AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("amount_cents")),
                        "gmv",
                    ),
                    title = "Gross Merchandise Value",
                    description = "Sum of order amounts",
                    semantic = NumericFormat.Money(currency = "CNY", scale = 2),
                    group = "revenue",
                ),
            )
        }

    @Test
    fun `dataset descriptor exposes top-level metrics, access, exactNumber, group, Reference tenantField, and SensitivityDescriptor`() =
        runTest {
            val storage = InMemoryDatasetStorage()
            val descriptor = compile(richOrdersDataset(storage), storage)

            descriptor.analysis.metrics.assert().contains("count", "numeric")
            descriptor.metrics.assert().isNotNull()
            descriptor.metrics!!.single().name.assert().isEqualTo("gmv")
            descriptor.metrics.single().group.assert().isEqualTo("revenue")

            descriptor.access.assert().isNotNull()
            descriptor.access!!.scoped.assert().isTrue()
            descriptor.access.maskedColumns.assert().containsExactly("badge", "email", "phone", "redacted_note")

            val byPath = descriptor.fields.associateBy { it.path }
            byPath["amount_cents"]!!.exactNumber.assert().isEqualTo(true)
            byPath["amount_cents"]!!.group.assert().isEqualTo("money")
            byPath["qty"]!!.exactNumber.assert().isEqualTo(false)
            byPath["id"]!!.exactNumber.assert().isNull()

            val ref = byPath["order_id"]!!.semantic as Reference
            ref.contextName.assert().isEqualTo("shop")
            ref.aggregateName.assert().isEqualTo("order")
            ref.tenantField.assert().isEqualTo("order_tenant_id")
            byPath["order_id"]!!.group.assert().isEqualTo("order")

            byPath["phone"]!!.sensitivity.assert()
                .isEqualTo(SensitivityDescriptor(SensitivityLevel.DISPLAY, false, false, false, "full"))
            byPath["email"]!!.sensitivity.assert()
                .isEqualTo(SensitivityDescriptor(SensitivityLevel.DISPLAY, false, false, false, "keep"))
            byPath["badge"]!!.sensitivity.assert()
                .isEqualTo(SensitivityDescriptor(SensitivityLevel.CONFIDENTIAL, false, false, false, "custom"))
            byPath["redacted_note"]!!.sensitivity.assert()
                .isEqualTo(SensitivityDescriptor(SensitivityLevel.CONFIDENTIAL, false, false, false, "redact"))

            val json = QueryJson.mapper.writeValueAsString(descriptor)
            val tree = QueryJson.mapper.readTree(json)
            tree["metrics"][0]["name"].asString().assert().isEqualTo("gmv")
            tree["access"]["scoped"].booleanValue().assert().isTrue()
            tree["access"]["maskedColumns"].size().assert().isEqualTo(4)
            QueryJson.mapper.readValue(json, QueryModelDescriptor::class.java).assert().isEqualTo(descriptor)
        }

    @Test
    fun `dataset JSON parser reads description, tags, metrics, field group, exactNumber, and reference tenantField`() =
        runTest {
            val storage = InMemoryDatasetStorage()
            storage.put("orders", emptyList())
            val parsed = QueryDataset.parse(
                DatasetName.of("shop", "orders"),
                """
                {
                  "title": "Orders",
                  "description": "Parsed orders",
                  "tags": ["finance", "orders"],
                  "identity": "id",
                  "scope": { "tenant": "tenant_id" },
                  "storage": { "table": "orders" },
                  "lineage": "none",
                  "metrics": [
                    {
                      "name": "order_count",
                      "title": "Order Count",
                      "description": "Total orders",
                      "group": "volume",
                      "metric": { "type": "count", "alias": "order_count" },
                      "semantic": { "type": "decimal", "scale": 0 }
                    }
                  ],
                  "fields": {
                    "id": { "types": ["string"], "nullable": false },
                    "tenant_id": { "types": ["string"], "nullable": false },
                    "order_tenant_id": { "types": ["string"] },
                    "order_id": {
                      "types": ["string"],
                      "group": "order",
                      "semantic": {
                        "type": "reference",
                        "contextName": "shop",
                        "aggregateName": "order",
                        "tenantField": "order_tenant_id"
                      }
                    },
                    "total_cents": {
                      "types": ["integer"],
                      "group": "money",
                      "exactNumber": true
                    }
                  }
                }
                """.trimIndent(),
            )
            parsed.description.assert().isEqualTo("Parsed orders")
            parsed.tags.assert().containsExactly("finance", "orders")
            parsed.metrics.single().name.assert().isEqualTo("order_count")
            parsed.withUnavailable("rebuilding").tags.assert().containsExactly("finance", "orders")

            val descriptor = compile(parsed, storage)
            val byPath = descriptor.fields.associateBy { it.path }
            byPath["total_cents"]!!.exactNumber.assert().isEqualTo(true)
            byPath["total_cents"]!!.group.assert().isEqualTo("money")
            (byPath["order_id"]!!.semantic as Reference).tenantField.assert().isEqualTo("order_tenant_id")
            descriptor.metrics!!.single().title.assert().isEqualTo("Order Count")
            descriptor.access.assert().isNull()
        }

    @Test
    fun `invalid reference tenantField and dataset metadata fail closed`() = runTest {
        val storage = InMemoryDatasetStorage()
        val missingTenant = QueryDataset.of(DatasetName.of("shop", "bad_ref")) {
            tenant("tenant_id")
            identity("id")
            lineage(QueryDatasetLineage.NONE)
            storage(storage.put("bad_ref", emptyList()))
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
            field("order_id") {
                types(QueryValueType.STRING)
                reference("shop", "order", tenantField = "missing_tenant_col")
            }
        }
        assertThrows<QuerySchemaConflictException> { compile(missingTenant, storage) }

        assertThrows<IllegalArgumentException> {
            QueryDataset.of(DatasetName.of("shop", "bad_tag")) {
                tenant("tenant_id")
                tags("   ")
                field("tenant_id") { types(QueryValueType.STRING) }
            }
        }
        assertThrows<IllegalArgumentException> {
            SemanticMetricDescriptor.of(" ", AggregationMetric.Count("c"))
        }
        val m1 = SemanticMetricDescriptor.of("gmv", AggregationMetric.Count("gmv"), group = "rev")
        val m2 = SemanticMetricDescriptor.of("gmv", AggregationMetric.Count("gmv"), group = "rev")
        m1.assert().isEqualTo(m2)
        m1.hashCode().assert().isEqualTo(m2.hashCode())
        m1.toString().assert().contains("gmv")
        m1.equals("other").assert().isFalse()
        m1.equals(SemanticMetricDescriptor.of("other", AggregationMetric.Count("gmv"))).assert().isFalse()

        val access = DatasetAccessDescriptor(
            scoped = true,
            maskedColumns = listOf("phone"),
        )
        val accessJson = QueryJson.mapper.writeValueAsString(access)
        QueryJson.mapper.readValue(accessJson, DatasetAccessDescriptor::class.java).assert().isEqualTo(access)
        assertThrows<IllegalArgumentException> {
            SensitivityDescriptor(
                SensitivityLevel.DISPLAY,
                comparable = false,
                aggregationFilterable = true,
            )
        }
    }

    @Test
    fun `dataset JSON parser rejects malformed description, tags, metrics, group, and exactNumber`() {
        val base = """"scope":{"tenant":"t"},"fields":{"t":{"types":["string"]}}"""
        listOf(
            """{$base,"description":123}""",
            """{$base,"tags":"not-array"}""",
            """{$base,"tags":[123]}""",
            """{$base,"tags":["  "]}""",
            """{$base,"metrics":"not-array"}""",
            """{$base,"metrics":[123]}""",
            """{$base,"metrics":[{"name":"c","metric":{"type":"count","alias":"c"},"extra":1}]}""",
            """{$base,"metrics":[{"name":" ","metric":{"type":"count","alias":"c"}}]}""",
            """{$base,"metrics":[{"name":"c"}]}""",
            """{$base,"metrics":[{"name":"c","metric":"bad"}]}""",
            """{$base,"metrics":[{"name":"c","metric":{"type":"count","alias":"c"},"title":1}]}""",
            """{$base,"metrics":[{"name":"c","metric":{"type":"count","alias":"c"},"description":1}]}""",
            """{$base,"metrics":[{"name":"c","metric":{"type":"count","alias":"c"},"group":1}]}""",
            """{$base,"metrics":[{"name":"c","metric":{"type":"count","alias":"c"},"semantic":"bad"}]}""",
            """{"scope":{"tenant":"t"},"fields":{"t":{"types":["string"],"group":123}}}""",
            """{"scope":{"tenant":"t"},"fields":{"t":{"types":["string"],"group":" "}}}""",
            """{"scope":{"tenant":"t"},"fields":{"t":{"types":["string"],"exactNumber":"yes"}}}""",
        ).forEach { doc ->
            assertThrows<IllegalArgumentException> { QueryDataset.parse(DatasetName.of("shop", "bad"), doc) }
        }
        val withSemantic = QueryDataset.parse(
            DatasetName.of("shop", "ok_metric"),
            """{$base,"metrics":[{"name":"c","metric":{"type":"count","alias":"c"},"semantic":{"type":"money","currency":"USD","scale":2}}]}""",
        )
        withSemantic.metrics.single().semantic.assert().isEqualTo(NumericFormat.Money(currency = "USD", scale = 2))
    }

    @Test
    fun `QueryDataset builder helpers and DatasetQueryGateway describeVersion handle edge cases`() = runTest {
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(DatasetName.of("shop", "dup_metric")) {
                tenant("t")
                field("t") { types(QueryValueType.STRING) }
                metric(SemanticMetricDescriptor.of("m", AggregationMetric.Count("m")))
                metric(SemanticMetricDescriptor.of("m", AggregationMetric.Count("m")))
            }
        }
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(DatasetName.of("shop", "blank_group")) {
                tenant("t")
                field("t") { types(QueryValueType.STRING) }
                fieldGroup("t", " ")
            }
        }
        val built = QueryDataset.of(DatasetName.of("shop", "built")) {
            tenant("t")
            tags(listOf("a", "b"))
            field("t") { types(QueryValueType.STRING) }
            field("n") { types(QueryValueType.INTEGER) }
            field("partial_ref") {
                types(QueryValueType.STRING)
                semantic(Reference(contextNameField = "t", aggregateNameField = "t"))
            }
            exactNumber("n")
        }
        built.tags.assert().containsExactly("a", "b")
        built.exactNumbers[QueryField("n")].assert().isEqualTo(true)

        val storage = InMemoryDatasetStorage()
        val orders = richOrdersDataset(storage)
        val binding = storage.binding(orders)!!
        listOf(
            QueryDatasetUnavailableException(orders.name, "rebuilding"),
            QuerySchemaUnavailableException("table missing"),
            QueryStorageUnavailableException(),
            StorageUnavailableException("down"),
        ).forEach { failure ->
            val gateway = DefaultDatasetQueryGateway(
                orders,
                binding.backend,
                object : QueryModelSchemaProvider {
                    override suspend fun schema(): QueryModelSchema = throw failure
                },
            )
            gateway.describeVersion(QueryEntry.HTTP, EffectiveDataset.unrestricted(orders), null).assert().isNull()
        }
    }
}
