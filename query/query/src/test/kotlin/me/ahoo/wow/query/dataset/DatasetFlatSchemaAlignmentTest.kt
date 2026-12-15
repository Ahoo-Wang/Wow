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

package me.ahoo.wow.query.dataset

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.descriptor.QueryModelDescriptor
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.NumericFormat
import me.ahoo.wow.query.schema.QueryDeprecation
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.TimeSpan
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.TimeUnit

/**
 * Tests dataset flat-schema subset alignment:
 * - DSL helpers: `decimal`, `money`, `moneyByField`, `duration`, and `index`.
 * - JSON dataset documents: field `title`, `aliases`, `deprecated`, and root `indexes`.
 */
class DatasetFlatSchemaAlignmentTest {
    private val ordersName = AggregateType("shop", "orders")

    private suspend fun compile(
        dataset: QueryDataset,
        storage: InMemoryDatasetStorage,
    ): Pair<QueryModelDescriptor, DefaultQueryGateway> {
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val schema = catalog.provider(dataset.name, QueryModel.DATASET).schema()
        val gateway = DefaultQueryGateway(
            dataset.name,
            storage.binding(dataset)!!.backend,
            FixedQueryModelSchemaProvider(schema),
            model = QueryModel.DATASET,
        )
        return gateway.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS) to gateway
    }

    private fun richDslDataset(storage: InMemoryDatasetStorage): QueryDataset = QueryDataset.of(ordersName) {
        tenant("tenant_id")
        identity("id")
        lineage(QueryDatasetLineage.NONE)
        storage(storage.put("orders", emptyList()))
        field("id") { types(QueryValueType.STRING) }
        field("tenant_id") { types(QueryValueType.STRING) }
        field("currency") { types(QueryValueType.STRING) }
        field("unit_price") {
            title("Unit Price")
            types(QueryValueType.DECIMAL)
            decimal(4)
        }
        field("total_cny") {
            types(QueryValueType.INTEGER)
            money("CNY")
        }
        field("total_jpy") {
            types(QueryValueType.INTEGER)
            money("JPY")
        }
        field("total_custom") {
            types(QueryValueType.INTEGER)
            money("USD", scale = 3)
        }
        field("total_local") {
            types(QueryValueType.INTEGER)
            moneyByField("currency", scale = 2)
        }
        field("processing_ms") {
            types(QueryValueType.INTEGER)
            duration()
        }
        field("sla_seconds") {
            types(QueryValueType.INTEGER)
            duration(TimeUnit.SECONDS)
        }
        index("idx_tenant_price", "tenant_id", "unit_price")
        index("idx_tenant_sla_desc", listOf("tenant_id", "sla_seconds"), descending = setOf("sla_seconds"))
    }

    private fun jsonOrdersDocument(storageNode: ObjectNode): String =
        """
        {
          "title": "Orders",
          "identity": "id",
          "scope": { "tenant": "tenant_id" },
          "lineage": "none",
          "storage": ${QueryJson.mapper.writeValueAsString(storageNode)},
          "indexes": [
            { "name": "idx_status_created", "keys": ["status", "created_at"], "descending": ["created_at"] },
            { "name": "idx_legacy", "keys": ["legacy_code"] }
          ],
          "fields": {
            "id": { "types": ["string"], "nullable": false, "title": "Order ID" },
            "tenant_id": { "types": ["string"], "nullable": false },
            "status": {
              "types": ["string"],
              "title": "Order Status",
              "aliases": ["order_status", "state_code"]
            },
            "legacy_code": {
              "types": ["string"],
              "deprecated": { "message": "Use status instead" }
            },
            "created_at": {
              "types": ["integer"],
              "deprecated": true
            }
          }
        }
        """.trimIndent()

    @Test
    fun `DSL supports decimal, money, moneyByField, duration, and index with descriptor round-trip`() = runTest {
        val storage = InMemoryDatasetStorage()
        val dataset = richDslDataset(storage)

        dataset.declaration.indexes.assert().containsExactly(
            QueryIndexDeclaration("idx_tenant_price", listOf("tenant_id", "unit_price")),
            QueryIndexDeclaration("idx_tenant_sla_desc", listOf("tenant_id", "sla_seconds"), setOf("sla_seconds")),
        )
        dataset.withUnavailable("syncing").declaration.indexes.assert().isEqualTo(dataset.declaration.indexes)
        val backendStorage = QueryJson.mapper.readTree("""{"backend":"clickhouse","table":"t"}""") as ObjectNode
        val withBackend = QueryDataset.of(ordersName) {
            tenant("tenant_id")
            storage(backendStorage)
            field("tenant_id") { types(QueryValueType.STRING) }
            index("idx_t", "tenant_id")
        }
        withBackend.withoutStorageBackend().declaration.indexes.assert().isEqualTo(withBackend.declaration.indexes)

        val (descriptor, gateway) = compile(dataset, storage)
        val byPath = descriptor.fields.associateBy { it.path }

        byPath["unit_price"]!!.title.assert().isEqualTo("Unit Price")
        byPath["unit_price"]!!.semantic.assert().isEqualTo(NumericFormat.Decimal(4))
        byPath["unit_price"]!!.exactNumber.assert().isEqualTo(true)
        byPath["total_cny"]!!.semantic.assert().isEqualTo(NumericFormat.Money(currency = "CNY", scale = 2))
        byPath["total_cny"]!!.exactNumber.assert().isEqualTo(true)
        byPath["total_jpy"]!!.semantic.assert().isEqualTo(NumericFormat.Money(currency = "JPY", scale = 0))
        byPath["total_custom"]!!.semantic.assert().isEqualTo(NumericFormat.Money(currency = "USD", scale = 3))
        byPath["total_local"]!!.semantic.assert().isEqualTo(NumericFormat.Money(currencyField = "currency", scale = 2))
        byPath["total_local"]!!.exactNumber.assert().isEqualTo(true)
        byPath["processing_ms"]!!.semantic.assert().isEqualTo(TimeSpan(TimeUnit.MILLISECONDS))
        byPath["processing_ms"]!!.exactNumber.assert().isNull()
        byPath["sla_seconds"]!!.semantic.assert().isEqualTo(TimeSpan(TimeUnit.SECONDS))

        gateway.recordSchema().definition.indexes.assert().containsAll(dataset.declaration.indexes)
        val json = QueryJson.mapper.writeValueAsString(descriptor)
        QueryJson.mapper.readValue(json, QueryModelDescriptor::class.java).assert().isEqualTo(descriptor)
    }

    @Test
    fun `JSON dataset document parses field title, aliases, deprecated, and root indexes into descriptor and admission`() =
        runTest {
            val storage = InMemoryDatasetStorage()
            val row = QueryJson.mapper.readTree(
                """{"id":"o-1","tenant_id":"t-1","status":"PAID","legacy_code":"L1","created_at":1000}""",
            ) as ObjectNode
            val parsed = QueryDataset.parse(ordersName, jsonOrdersDocument(storage.put("orders_json", listOf(row))))

            parsed.declaration.indexes.assert().containsExactly(
                QueryIndexDeclaration("idx_status_created", listOf("status", "created_at"), setOf("created_at")),
                QueryIndexDeclaration("idx_legacy", listOf("legacy_code")),
            )

            val (descriptor, gateway) = compile(parsed, storage)
            val byPath = descriptor.fields.associateBy { it.path }

            byPath["id"]!!.title.assert().isEqualTo("Order ID")
            byPath["status"]!!.title.assert().isEqualTo("Order Status")
            byPath["status"]!!.aliases.assert().containsExactly("order_status", "state_code")
            byPath["legacy_code"]!!.deprecated.assert().isEqualTo(QueryDeprecation("Use status instead"))
            byPath["created_at"]!!.deprecated.assert().isEqualTo(QueryDeprecation())
            gateway.recordSchema().definition.indexes.assert().containsAll(parsed.declaration.indexes)

            val results = gateway.listResult(
                ListQuery(EqualFilter(QueryField("order_status"), "PAID")),
                QueryCaller.IN_PROCESS,
            )
            results.list.size.assert().isEqualTo(1)
            results.list.single()["id"].asString().assert().isEqualTo("o-1")

            val sourceDataset = QueryDataset.parse(
                ordersName,
                """{"identity":"id","scope":{"tenant":"tenant_id"},"lineage":"source",""" +
                    """"indexes":[{"name":"idx_status","keys":["status"]}],""" +
                    """"fields":{"id":{"types":["string"]},"tenant_id":{"types":["string"]},"status":{"types":["string"]}}}""",
            )
            val resolved = DatasetLineages(
                sources = QueryDatasetSources {
                    QueryDatasetSource(description = "table", tenant = "tenant_id", columns = emptyMap())
                },
                strategies = MaskStrategyResolver.NONE,
                governs = { false },
                hosts = { false },
            ).resolve(sourceDataset)
            resolved.declaration.indexes.assert().isEqualTo(sourceDataset.declaration.indexes)
        }

    @Test
    fun `invalid JSON title, aliases, deprecated, and indexes fail closed`() {
        val scope = """"scope":{"tenant":"t"}"""
        val baseFields = """"fields":{"t":{"types":["string"]},"status":{"types":["string"]}}"""
        listOf(
            """{$scope,"fields":{"t":{"types":["string"],"title":123}}}""",
            """{$scope,"fields":{"t":{"types":["string"],"aliases":"not-array"}}}""",
            """{$scope,"fields":{"t":{"types":["string"],"aliases":[]}}}""",
            """{$scope,"fields":{"t":{"types":["string"],"aliases":[123]}}}""",
            """{$scope,"fields":{"t":{"types":["string"],"aliases":["  "]}}}""",
            """{$scope,"fields":{"t":{"types":["string"],"aliases":["a","a"]}}}""",
            """{$scope,"fields":{"t":{"types":["string"]},"status":{"types":["string"],"aliases":["t"]}}}""",
            """{$scope,"fields":{"t":{"types":["string"],"aliases":["x"]},"status":{"types":["string"],"aliases":["x"]}}}""",
            """{$scope,"fields":{"t":{"types":["string"],"deprecated":false}}}""",
            """{$scope,"fields":{"t":{"types":["string"],"deprecated":"yes"}}}""",
            """{$scope,"fields":{"t":{"types":["string"],"deprecated":{"message":123}}}}""",
            """{$scope,"fields":{"t":{"types":["string"],"deprecated":{"message":"  "}}}}""",
            """{$scope,"fields":{"t":{"types":["string"],"deprecated":{"extra":true}}}}""",
            """{$scope,$baseFields,"indexes":"not-array"}""",
            """{$scope,$baseFields,"indexes":[123]}""",
            """{$scope,$baseFields,"indexes":[{"name":"idx_1","keys":["t"],"extra":true}]}""",
            """{$scope,$baseFields,"indexes":[{"name":"bad-name","keys":["t"]}]}""",
            """{$scope,$baseFields,"indexes":[{"name":"idx_1","keys":[]}]}""",
            """{$scope,$baseFields,"indexes":[{"name":"idx_1","keys":[123]}]}""",
            """{$scope,$baseFields,"indexes":[{"name":"idx_1","keys":["missing_col"]}]}""",
            """{$scope,$baseFields,"indexes":[{"name":"idx_1","keys":["t"],"descending":"t"}]}""",
            """{$scope,$baseFields,"indexes":[{"name":"idx_1","keys":["t","status"],"descending":["status","status"]}]}""",
            """{$scope,$baseFields,"indexes":[{"name":"idx_1","keys":["t"],"descending":["t"]}]}""",
            """{$scope,$baseFields,"indexes":[{"name":"idx_1","keys":["t"]},{"name":"idx_1","keys":["status"]}]}""",
        ).forEach { doc ->
            assertThrows<IllegalArgumentException> {
                QueryDataset.parse(AggregateType("shop", "invalid"), doc)
            }
        }
    }

    @Test
    fun `DSL rejects invalid decimal, money, moneyByField, and index declarations`() {
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(ordersName) {
                tenant("t")
                field("t") { decimal(-1) }
            }
        }
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(ordersName) {
                tenant("t")
                field("t") { money("INVALID") }
            }
        }
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(ordersName) {
                tenant("t")
                field("t") { moneyByField("bad field", 2) }
            }
        }
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(ordersName) {
                tenant("t")
                field("t") { types(QueryValueType.STRING) }
                index("idx_missing", "not_declared")
            }
        }
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(ordersName) {
                tenant("t")
                field("t") { types(QueryValueType.STRING) }
                index("dup", "t")
                index("dup", "t")
            }
        }
    }
}
