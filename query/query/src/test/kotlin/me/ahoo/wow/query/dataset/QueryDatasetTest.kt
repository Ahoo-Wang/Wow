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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.SnapshotQueryModelProfile
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.spec.SystemField
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

class QueryDatasetTest {
    @Test
    fun `builder declares the profile columns, fields and their sensitivity`() {
        val dataset = orders()
        dataset.name.assert().isEqualTo(ORDERS)
        dataset.scope.tenant.assert().isEqualTo(QueryField("tenant_id"))
        dataset.identity.assert().isEqualTo(QueryField("order_id"))
        dataset.declaration.fields.getValue(QueryField("phone")).maskRule
            .assert().isEqualTo(
                DeclarationValue.Set(MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.Keep(suffix = 4)))
            )
        dataset.declaration.fields.getValue(QueryField("city")).maskRule.assert().isEqualTo(DeclarationValue.Unset)
    }

    @Test
    fun `a dataset must declare its tenant and every column it names`() {
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(ORDERS) { field("city") { types(QueryValueType.STRING) } }
        }
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(ORDERS) {
                tenant("tenant_id")
                identity("missing")
                field("tenant_id") { types(QueryValueType.STRING) }
            }
        }
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(ORDERS) {
                tenant("tenant_id")
                field("tenant_id") { types(QueryValueType.STRING) }
                sensitive("missing", SensitivityLevel.DISPLAY)
            }
        }
    }

    @Test
    fun `the profile maps system fields to the dataset's own columns and carries no other`() {
        val profile = orders().profile
        profile.model.assert().isEqualTo(QueryModel.DATASET)
        profile.payloadField.assert().isNull()
        profile.systemField(SystemField.IDENTITY).assert().isEqualTo(QueryField("order_id"))
        profile.systemField(SystemField.TENANT_ID).assert().isEqualTo(QueryField("tenant_id"))
        profile.systemField(SystemField.OWNER_ID).assert().isEqualTo(QueryField("owner_id"))
        profile.systemField(SystemField.SPACE_ID).assert().isNull()
        profile.systemField(SystemField.AGGREGATE_ID).assert().isNull()
        profile.systemField(SystemField.DELETED).assert().isNull()
        profile.eventTimeField.assert().isEqualTo(QueryField("updated_at"))
        profile.cursorUniqueKey.assert().containsExactly(QueryField("tenant_id"), QueryField("order_id"))
        profile.defaultScope(MatchAllFilter).assert().isEqualTo(MatchAllFilter)
        profile.assert().isEqualTo(orders().profile)
    }

    @Test
    fun `datasets answer each dataset model's profile and fields`() {
        val datasets = QueryDatasets(listOf(orders()))
        val context = QuerySchemaContext(QueryModelRef.Dataset(ORDERS))
        val snapshotRef = QueryModelRef.Snapshot(AggregateType("analytics", "orders"))
        datasets.profile(context).assert().isInstanceOf(DatasetQueryModelProfile::class.java)
        datasets.profile(QuerySchemaContext(snapshotRef)).assert().isSameAs(SnapshotQueryModelProfile)
        datasets.profile(QuerySchemaContext(QueryModelRef.Dataset(OTHER))).assert().isNull()
        runBlocking {
            datasets.schemaSource.load(context).assert().containsExactly(orders().declaration)
            datasets.schemaSource.load(QuerySchemaContext(snapshotRef)).assert().isEmpty()
            datasets.schemaSource.load(QuerySchemaContext(QueryModelRef.Dataset(OTHER))).assert().isEmpty()
        }
        assertThrows<IllegalArgumentException> { QueryDatasets(listOf(orders(), orders())) }
    }

    @Test
    fun `a dataset name follows DatasetName rules while scope access parses dotted aggregate names`() {
        DatasetName.parse("analytics.orders").assert().isEqualTo(ORDERS)
        listOf("orders", ".orders", "analytics.", "shop.v2.sales", "1bad.sales", "shop.1bad").forEach { name ->
            assertThrows<IllegalArgumentException> { DatasetName.parse(name) }
        }
        val dottedAccess = QueryDataset.of(DatasetName.of("analytics", "orders")) {
            tenant("tenant_id")
            access("shop.v2.order", "order_id")
            field("tenant_id") {}
            field("order_id") {}
        }
        dottedAccess.scope.access!!.aggregate.assert().isEqualTo(AggregateType("shop.v2", "order"))
        val parsed = QueryDataset.parse(
            DatasetName.of("analytics", "orders"),
            """{ "scope": { "tenant": "t", "access": { "aggregate": "shop.v2.order", "id": "o" } }, "fields": { "t": {}, "o": {} } }""",
        )
        parsed.scope.access!!.aggregate.assert().isEqualTo(AggregateType("shop.v2", "order"))
    }

    @Test
    fun `datasets and dataset files accept DatasetName and refuse invalid filenames`(@TempDir config: Path) {
        val ordersName = DatasetName.of("analytics", "orders")
        val datasets = QueryDatasets(listOf(orders()))
        datasets[ordersName].assert().isEqualTo(orders())
        datasets.remove(ordersName).assert().isTrue()
        datasets[ordersName].assert().isNull()

        write(config, "analytics.orders", """{ "scope": { "tenant": "t" }, "fields": { "t": {} } }""")
        val loader = files(config)
        loader.load(ordersName).name.assert().isEqualTo(ordersName)
        loader.loadAll(listOf(ordersName))[ordersName].assert().isNotNull()

        listOf("orders", ".sales", "shop.1bad", "shop.v2.sales").forEach { stem ->
            val dir = config.resolve("bad-$stem")
            write(dir, stem, """{ "scope": { "tenant": "t" }, "fields": { "t": {} } }""")
            assertThrows<IllegalArgumentException> { files(dir).loadDirectory() }.message.assert()
                .contains("$stem.json")
                .contains("{context}.{dataset}.json")
                .contains("Rename")
        }
    }

    @Test
    fun `a dataset document declares the profile, the storage binding and sensitive fields`() {
        val dataset = QueryDataset.parse(
            ORDERS,
            """
            {
              "title": "Orders",
              "identity": "order_id",
              "eventTime": "updated_at",
              "scope": { "tenant": "tenant_id", "owner": "owner_id", "space": "space_id" },
              "storage": { "table": "bi_db.orders" },
              "fields": {
                "order_id": { "types": ["string"], "nullable": false, "description": "The order" },
                "region": { "types": ["string"], "nullable": false },
                "tenant_id": { "types": ["string"] },
                "owner_id": { "types": ["string"] },
                "space_id": { "types": ["string"] },
                "status": { "types": ["string"], "enum": [{ "value": "PAID", "description": "Paid" }, { "value": "NEW" }] },
                "updated_at": { "types": ["string"], "semantic": { "type": "temporal-date" } },
                "lines": { "kind": "array", "items": { "kind": "object", "properties": { "sku": { "types": ["string"] } } } },
                "attributes": { "kind": "object", "values": { "types": ["string"] } },
                "phone": { "types": ["string"], "sensitive": { "level": "confidential", "keepPrefix": 3, "keepSuffix": 4 } }
              }
            }
            """.trimIndent(),
        )
        dataset.title.assert().isEqualTo("Orders")
        dataset.identity.assert().isEqualTo(QueryField("order_id"))
        dataset.eventTime.assert().isEqualTo(QueryField("updated_at"))
        dataset.scope.owner.assert().isEqualTo(QueryField("owner_id"))
        dataset.scope.space.assert().isEqualTo(QueryField("space_id"))
        dataset.storage.get("table").stringValue().assert().isEqualTo("bi_db.orders")
        val fields = dataset.declaration.fields
        fields.getValue(QueryField("phone")).maskRule.assert().isEqualTo(
            DeclarationValue.Set(MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.Keep(prefix = 3, suffix = 4))),
        )
        fields.getValue(
            QueryField("phone")
        ).valueTypes.assert().isEqualTo(DeclarationValue.Set(setOf(QueryValueType.STRING)))
        fields.getValue(QueryField("order_id")).description.assert().isEqualTo(DeclarationValue.Set("The order"))
        fields.getValue(QueryField("order_id")).nullable.assert().isEqualTo(DeclarationValue.Set(false))
        fields.getValue(QueryField("updated_at")).semanticType.assert().isEqualTo(DeclarationValue.Set(Temporal.Date))
        val status = fields.getValue(QueryField("status"))
        checkNotNull(
            (status.enumValues as DeclarationValue.Set).value
        ).map { it.stringValue() }.assert().containsExactly("PAID", "NEW")
        (status.enumDescriptions as DeclarationValue.Set).value.values.assert().containsExactly("Paid")
        val lines = fields.getValue(QueryField("lines"))
        lines.kind.assert().isEqualTo(DeclarationValue.Set(QueryValueKind.ARRAY))
        val items = checkNotNull((lines.items as DeclarationValue.Set).value)
        (items.properties as DeclarationValue.Set).value.keys.assert().containsExactly("sku")
        (
            fields.getValue(
                QueryField("attributes")
            ).additionalProperties as DeclarationValue.Set
            ).value.assert().isNotNull()
    }

    @Test
    fun `a dataset without a tenant column is declared tenantless`(@TempDir config: Path) {
        write(config, "analytics.erp", """{ "scope": { "tenantless": true }, "fields": { "sku": {} } }""")
        val dataset = files(config).load(DatasetName.of("analytics", "erp"))
        dataset.scope.tenantless.assert().isTrue()
        dataset.scope.tenant.assert().isNull()
        dataset.scope.fields.assert().isEmpty()
        dataset.profile.fixedTenantId.assert().isEqualTo(Caller.DEFAULT_TENANT)
        dataset.profile.systemField(SystemField.TENANT_ID).assert().isNull()
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(ORDERS) { field("sku") { types(QueryValueType.STRING) } }
        }.message.assert().contains("tenantless")
        assertThrows<IllegalArgumentException> { QueryDatasetScope(QueryField("t"), tenantless = true) }
        QueryDataset.of(ORDERS) {
            tenantless()
            field("sku") { types(QueryValueType.STRING) }
        }.scope.tenantless.assert().isTrue()
        orders().scope.fixedTenantId.assert().isNull()
        orders().profile.fixedTenantId.assert().isNull()
    }

    @Test
    fun `the scope's former platform key is an unknown property`() {
        assertThrows<IllegalArgumentException> {
            QueryDataset.parse(ORDERS, """{ "scope": { "platform": true }, "fields": { "sku": {} } }""")
        }.message.assert().isEqualTo("Unknown dataset scope properties: [platform].")
    }

    @Test
    fun `a dataset file is read from the working directory`(@TempDir config: Path) {
        write(
            config,
            "analytics.orders",
            """{ "title": "Orders", "scope": { "tenant": "t" }, "storage": { "table": "orders" }, "fields": { "t": {} } }""",
        )
        val files = files(config)
        files.directory.assert().isEqualTo(config.resolve("wow").resolve("dataset"))
        val dataset = files.load(ORDERS)
        dataset.title.assert().isEqualTo("Orders")
        dataset.storage.get("table").stringValue().assert().isEqualTo("orders")
    }

    @Test
    fun `a dataset file is refused when it is malformed or missing`(@TempDir config: Path) {
        val invalid = mapOf(
            "unknown" to """{ "scope": { "tenant": "t" }, "fields": { "t": {} }, "table": "x" }""",
            "notenant" to """{ "scope": {}, "fields": { "t": {} } }""",
            "badlevel" to """{ "scope": { "tenant": "t" }, "fields": { "t": { "sensitive": { "level": "HIGH" } } } }""",
            "badkeep" to """{ "scope": { "tenant": "t" }, "fields": { "t": { "sensitive": { "level": "display", "keepPrefix": -1 } } } }""",
            "undeclared" to """{ "scope": { "tenant": "missing" }, "fields": { "t": {} } }""",
            "notjson" to """{ "scope": """,
        )
        invalid.forEach { (name, json) -> write(config, "analytics.$name", json) }
        invalid.keys.forEach { name ->
            assertThrows<QuerySchemaUnavailableException> { files(config).load(DatasetName.of("analytics", name)) }
                .cause.assert().isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThrows<QuerySchemaUnavailableException> { files(config).load(OTHER) }
        assertThrows<IllegalArgumentException> { DatasetName.of("a/b", "x") }
    }

    @Test
    fun `the working directory file replaces the classpath one`(@TempDir config: Path) {
        files(config).load(CLASSPATH_ORDERS).title.assert().isEqualTo("From the classpath")
        write(
            config,
            "analytics.classpath_orders",
            """{ "title": "From config", "scope": { "tenant": "t" }, "fields": { "t": {} } }""",
        )
        val loaded = files(config).loadAll(listOf(CLASSPATH_ORDERS))
        loaded[CLASSPATH_ORDERS]!!.title.assert().isEqualTo("From config")
    }

    @Test
    fun `every dataset file of the working directory is loaded`(@TempDir config: Path) {
        files(config).loadDirectory().all.assert().isEmpty()
        write(config, "shop.sales", """{ "scope": { "tenant": "t" }, "fields": { "t": {} } }""")
        write(config, "analytics.orders", """{ "scope": { "tenant": "t" }, "fields": { "t": {} } }""")
        Files.writeString(config.resolve("wow/dataset/notes.txt"), "not a dataset")
        Files.createDirectories(config.resolve("wow/dataset/nested.json"))
        files(config).loadDirectory().all.map { it.name }.assert()
            .containsExactly(ORDERS, DatasetName.of("shop", "sales"))
    }

    @Test
    fun `a dataset file states its lineage, its source's unless it says none`() {
        val document = """{ "scope": { "tenant": "t" }, "fields": { "t": {} }%s }"""
        QueryDataset.parse(ORDERS, document.format("")).lineage.assert().isEqualTo(QueryDatasetLineage.SOURCE)
        QueryDataset.parse(ORDERS, document.format(""", "lineage": "source"""")).lineage
            .assert().isEqualTo(QueryDatasetLineage.SOURCE)
        val none = QueryDataset.parse(ORDERS, document.format(""", "lineage": "none""""))
        none.lineage.assert().isEqualTo(QueryDatasetLineage.NONE)
        // A dataset unavailable for a while keeps its lineage, and it tells datasets apart.
        none.withUnavailable("needs revision").lineage.assert().isEqualTo(QueryDatasetLineage.NONE)
        none.assert().isNotEqualTo(QueryDataset.parse(ORDERS, document.format("")))
        none.toString().assert().contains("lineage=NONE")
        QueryDataset.of(ORDERS) {
            tenant("t")
            field("t") {}
            lineage(QueryDatasetLineage.DECLARED)
        }.lineage.assert().isEqualTo(QueryDatasetLineage.DECLARED)
    }

    @Test
    fun `every malformed part of a dataset file is refused`() {
        val scope = """"scope": { "tenant": "t" }"""
        val fields = """"fields": { "t": {} }"""
        val invalid = listOf(
            """[]""",
            """{ $scope, "fields": [] }""",
            """{ "scope": [], $fields }""",
            """{ "scope": { "tenant": "t", "region": "r" }, $fields }""",
            """{ $scope, $fields, "storage": [] }""",
            """{ "scope": { "tenant": "t", "tenantless": true }, $fields }""",
            """{ "scope": { "tenantless": false }, $fields }""",
            """{ "scope": { "tenantless": "yes" }, $fields }""",
            // Tag columns are no longer bound: a scope that names them is refused.
            """{ "scope": { "tenant": "t", "tags": { "region": "t" } }, $fields }""",
            """{ "scope": { "tenant": "t", "access": [] }, $fields }""",
            """{ "scope": { "tenant": "t", "access": { "id": "t" } }, $fields }""",
            """{ "scope": { "tenant": "t", "access": { "aggregate": 1, "id": "t" } }, $fields }""",
            """{ "scope": { "tenant": "t", "access": { "aggregate": "order", "id": "t" } }, $fields }""",
            """{ "scope": { "tenant": "t", "access": { "aggregate": "shop.order" } }, $fields }""",
            """{ "scope": { "tenant": "t", "access": { "aggregate": "shop.order", "id": "t", "x": 1 } }, $fields }""",
            // The aggregate id column is one of the dataset's.
            """{ "scope": { "tenant": "t", "access": { "aggregate": "shop.order", "id": "o" } }, $fields }""",
            """{ "scope": { "tenant": 1 }, $fields }""",
            """{ $scope, "fields": { "t": 1 } }""",
            """{ $scope, $fields, "title": 1 }""",
            """{ $scope, $fields, "identity": 1 }""",
            """{ $scope, "fields": { "t": { "sensitive": 1 } } }""",
            """{ $scope, "fields": { "t": { "sensitive": { "level": "display", "strategy": "x" } } } }""",
            """{ $scope, "fields": { "t": { "sensitive": { "level": 1 } } } }""",
            """{ $scope, "fields": { "t": { "sensitive": { "level": "display", "keepSuffix": "1" } } } }""",
            """{ $scope, "fields": { "t": { "unknown": true } } }""",
            """{ $scope, "fields": { "t": { "kind": "union" } } }""",
            """{ $scope, "fields": { "t": { "kind": 1 } } }""",
            """{ $scope, "fields": { "t": { "types": [] } } }""",
            """{ $scope, "fields": { "t": { "types": "string" } } }""",
            """{ $scope, "fields": { "t": { "types": ["object"] } } }""",
            """{ $scope, "fields": { "t": { "types": [1] } } }""",
            """{ $scope, "fields": { "t": { "nullable": "yes" } } }""",
            """{ $scope, "fields": { "t": { "description": 1 } } }""",
            """{ $scope, "fields": { "t": { "enum": [] } } }""",
            """{ $scope, "fields": { "t": { "enum": ["A"] } } }""",
            """{ $scope, "fields": { "t": { "enum": [{ "description": "A" }] } } }""",
            """{ $scope, "fields": { "t": { "enum": [{ "value": "A", "other": 1 }] } } }""",
            """{ $scope, "fields": { "t": { "enum": [{ "value": "A", "description": 1 }] } } }""",
            """{ $scope, "fields": { "t": { "enum": [{ "value": "A" }, { "value": "A" }] } } }""",
            """{ $scope, "fields": { "t": { "semantic": "DATE" } } }""",
            """{ $scope, "fields": { "t": { "semantic": { "type": "NOT_A_TYPE" } } } }""",
            """{ $scope, "fields": { "t": { "properties": [] } } }""",
            """{ $scope, "fields": { "t": { "properties": { "a.b": {} } } } }""",
            """{ $scope, "fields": { "t": { "properties": { "a": 1 } } } }""",
            """{ $scope, "fields": { "t": { "items": [] } } }""",
            """{ $scope, "fields": { "t": { "values": 1 } } }""",
            // A file states its source's lineage or none, never the analytics catalog's own.
            """{ $scope, $fields, "lineage": "declared" }""",
            """{ $scope, $fields, "lineage": "NONE" }""",
            """{ $scope, $fields, "lineage": 1 }""",
        )
        invalid.forEach { json ->
            assertThrows<IllegalArgumentException>(json) { QueryDataset.parse(ORDERS, json) }
        }
    }

    @Test
    fun `a dataset's rows may be an aggregate's, whose access policy decides them`() {
        val dataset = QueryDataset.parse(
            ORDERS,
            """
            {
              "scope": { "tenant": "t", "access": { "aggregate": "shop.order", "id": "order_id" } },
              "fields": { "t": {}, "order_id": { "types": ["string"], "nullable": false } }
            }
            """.trimIndent(),
        )
        val access = QueryDatasetAccess.of(AggregateType("shop", "order"), QueryField("order_id"))
        dataset.scope.access.assert().isEqualTo(access)
        dataset.scope.fields.assert().containsExactly(QueryField("t"), QueryField("order_id"))
        dataset.scope.toString().assert().contains("access=QueryDatasetAccess(aggregate=shop.order, id=order_id)")
        val order = AggregateType("shop", "order")
        access.hashCode().assert().isEqualTo(QueryDatasetAccess.of(order, QueryField("order_id")).hashCode())
        access.assert().isNotEqualTo(QueryDatasetAccess.of(AggregateType("shop", "cart"), QueryField("order_id")))
        access.assert().isNotEqualTo(QueryDatasetAccess.of(order, QueryField("t")))
        access.assert().isNotEqualTo("shop.order")
        val built = QueryDataset.of(ORDERS) {
            tenant("t")
            access("shop.order", "order_id")
            field("t") { types(QueryValueType.STRING) }
            field("order_id") { types(QueryValueType.STRING) }
        }
        built.scope.assert().isEqualTo(dataset.scope)
    }

    @Test
    fun `a dataset declared twice on the classpath is refused`(@TempDir first: Path, @TempDir second: Path) {
        listOf(first, second).forEach { root ->
            val directory = Files.createDirectories(root.resolve("META-INF/wow/dataset"))
            Files.writeString(
                directory.resolve("analytics.twice.json"),
                """{ "scope": { "tenant": "t" }, "fields": { "t": {} } }""",
            )
        }
        URLClassLoader(arrayOf(first.toUri().toURL(), second.toUri().toURL()), null).use { loader ->
            val files = QueryDatasetFiles(first.resolve("none"), loader)
            assertThrows<IllegalArgumentException> { files.load(DatasetName.of("analytics", "twice")) }
                .message.assert().contains("more than once")
        }
    }

    @Test
    fun `the builder sets every profile fact and the storage binding`() {
        val storage = WowJson.mapper.createObjectNode().put("table", "orders")
        val dataset = QueryDataset.of(ORDERS) {
            tenant("tenant_id")
            owner("owner_id")
            space("space_id")
            title("Orders")
            storage(storage)
            field("tenant_id") { types(QueryValueType.STRING) }
            field("owner_id") { types(QueryValueType.STRING) }
            field("space_id") { types(QueryValueType.STRING) }
            field("region_id") { types(QueryValueType.STRING) }
        }
        dataset.scope.fields.assert().containsExactly(
            QueryField("tenant_id"),
            QueryField("owner_id"),
            QueryField("space_id"),
        )
        dataset.title.assert().isEqualTo("Orders")
        dataset.storage.assert().isEqualTo(storage)
        dataset.profile.systemField(SystemField.SPACE_ID).assert().isEqualTo(QueryField("space_id"))
        dataset.profile.identityField.assert().isNull()
        dataset.profile.eventTimeField.assert().isNull()
        dataset.profile.systemDeclaration.fields.assert().isEmpty()
        dataset.profile.toString().assert().contains("analytics")
        dataset.profile.hashCode().assert().isEqualTo(dataset.hashCode())
        dataset.profile.assert().isNotEqualTo(orders().profile).isNotEqualTo(SnapshotQueryModelProfile)
        assertThrows<IllegalArgumentException> {
            QueryDataset(ORDERS, QueryDatasetScope(QueryField("tenant_id")), QuerySchemaDeclaration(emptyMap()))
        }
    }

    @Test
    fun `parse wraps malformed semantic types in IllegalArgumentException naming the semantic path`() {
        val badFieldSemantic = """
            {
              "scope": { "tenant": "tenant_id" },
              "lineage": "none",
              "fields": {
                "tenant_id": { "types": ["string"] },
                "elapsed": {
                  "types": ["integer"],
                  "semantic": { "type": "duration", "timeUnit": "MILLIS" }
                }
              }
            }
        """.trimIndent()
        val fieldFailure = assertThrows<IllegalArgumentException> { QueryDataset.parse(ORDERS, badFieldSemantic) }
        fieldFailure.message.assert().contains("elapsed.semantic")

        val badMetricSemantic = """
            {
              "scope": { "tenant": "tenant_id" },
              "lineage": "none",
              "fields": {
                "tenant_id": { "types": ["string"] },
                "elapsed": { "types": ["integer"] }
              },
              "metrics": [
                {
                  "name": "avg_elapsed",
                  "metric": { "type": "count", "alias": "avg_elapsed" },
                  "semantic": { "type": "duration", "timeUnit": "MILLIS" }
                }
              ]
            }
        """.trimIndent()
        val metricFailure = assertThrows<IllegalArgumentException> { QueryDataset.parse(ORDERS, badMetricSemantic) }
        metricFailure.message.assert().contains("metrics[0].semantic")
    }

    private fun files(config: Path) = QueryDatasetFiles(config)

    private fun write(config: Path, key: String, json: String) {
        val directory = Files.createDirectories(config.resolve("wow").resolve("dataset"))
        Files.writeString(directory.resolve("$key.json"), json)
    }

    companion object {
        val ORDERS = DatasetName.of("analytics", "orders")
        val OTHER = DatasetName.of("analytics", "missing")
        val CLASSPATH_ORDERS = DatasetName.of("analytics", "classpath_orders")

        /** The orders dataset, its `phone` column sensitive at [phone]. */
        fun orders(phone: SensitivityLevel = SensitivityLevel.CONFIDENTIAL): QueryDataset = QueryDataset.of(ORDERS) {
            tenant("tenant_id")
            owner("owner_id")
            identity("order_id")
            eventTime("updated_at")
            field("order_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("tenant_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("owner_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("city") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("amount") {
                types(QueryValueType.DECIMAL)
                nullable(false)
            }
            field("updated_at") {
                types(QueryValueType.INTEGER)
                nullable(false)
                temporalEpoch()
            }
            field("phone") {
                types(QueryValueType.STRING)
                nullable(true)
            }
            sensitive("phone", phone, QueryMask.Keep(suffix = 4))
        }
    }
}
