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

import com.clickhouse.client.api.Client
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetWarehouseException
import me.ahoo.wow.analytics.catalog.domain.dataset.Described
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.api.wire.DevelopmentHeaders.OWNER
import me.ahoo.wow.api.wire.DevelopmentHeaders.TENANT
import me.ahoo.wow.api.wire.DevelopmentHeaders.USER
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

/**
 * A wide table end to end on a ClickHouse server: a Wow table the catalog adopts from its trusted
 * `wow_catalog` row and an analyst's table, joined, published into the datasets' database and queried through the
 * dataset route, each sensitive value masked as its source says, each tenant reading its own rows; then retired.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetPublicationIntegrationTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()

    init {
        listOf(DATABASE, VIEWS, SCOPED_VIEWS, RETYPED_VIEWS, PARTIAL_VIEWS).forEach {
            execute("DROP DATABASE IF EXISTS $it")
        }
        execute("CREATE DATABASE $DATABASE")
        execute(
            "CREATE TABLE $DATABASE.shop__order__state (id String, tenant_id String, owner_id String, version UInt32, " +
                "state String) ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, id)",
        )
        execute(
            "CREATE TABLE $DATABASE.customers (tenant String, id String, name String, phone Nullable(String)) " +
                "ENGINE = MergeTree ORDER BY (tenant, id)",
        )
        execute(
            "CREATE TABLE $DATABASE.wow_catalog (`format` UInt32, `database` String, `table` String, " +
                "`table_uuid` UUID, `role` LowCardinality(String), `service` String, `context` String, " +
                "`aggregate` String, `ownership` LowCardinality(String), `tenant_column` String, " +
                "`owner_column` String, `space_column` String, " +
                "`sensitive` Array(Tuple(path String, level String, mask String, event String, revision UInt32)), " +
                "`references` Array(Tuple(path String, context String, aggregate String)), " +
                "`event_revisions` Map(String, UInt32), `fingerprint` String, `columns_hash` String, " +
                "`columns` Array(Tuple(name String, type String)), " +
                "`access` LowCardinality(String), `declared_paths` Array(String), " +
                "`access_attributes` Array(Tuple(name String, type String, multiple Bool)), " +
                "`access_policy_mode` LowCardinality(String), `access_policy_digest` String, " +
                "`access_policy_rule` String, `path_types` String, " +
                "`written_at` DateTime64(3, 'UTC') DEFAULT now64(3), `writer` String MATERIALIZED currentUser()) " +
                "ENGINE = ReplacingMergeTree(written_at) ORDER BY (`database`, `table`, fingerprint, writer)",
        )
        execute(
            "INSERT INTO $DATABASE.shop__order__state VALUES " +
                "('o1', 't1', 'u1', 1, '{\"customerId\":\"c1\",\"phone\":\"13800000000\"}'), " +
                "('o1', 't1', 'u1', 2, '{\"customerId\":\"c1\",\"phone\":\"13912345678\"}'), " +
                "('o2', 't2', 'u2', 1, '{\"customerId\":\"c1\",\"phone\":\"13700000000\"}')",
        )
        execute(
            "INSERT INTO $DATABASE.customers VALUES ('t1', 'u1', 'Ann', '15011112222'), " +
                "('t2', 'u2', 'Bob', '15033334444')",
        )
    }

    @AfterAll
    fun close() {
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private fun appendRow() {
        val uuid = client.queryAll(
            "SELECT toString(uuid) AS uuid FROM system.tables WHERE database = '$DATABASE' AND name = 'shop__order__state'",
        ).single().getString("uuid")
        val columns = runBlocking {
            checkNotNull(
                ClickHouseWarehouseCatalog(client, "warehouse", listOf(DATABASE))
                    .table(DATABASE, "shop__order__state"),
            ).columns
        }
        val cols = columns.joinToString(", ", "[", "]") { "('${it.name}', '${it.type}')" }
        execute(
            "INSERT INTO $DATABASE.wow_catalog (format, `database`, `table`, table_uuid, role, service, context, " +
                "aggregate, ownership, tenant_column, owner_column, space_column, sensitive, `references`, " +
                "event_revisions, fingerprint, columns_hash, `columns`, access, declared_paths) VALUES (1, '$DATABASE', " +
                "'shop__order__state', '$uuid', 'state', 'shop-service', 'shop', 'order', 'owner', 'tenant_id', " +
                "'owner_id', '', [('state.phone', 'display', '{\"keepPrefix\":3,\"keepSuffix\":4}', '', 0)], [], {}, " +
                // No access policy of the orders: the default rule reads their rows, which the catalog's datasets may.
                "'f-1', '${CatalogTrust.columnsHash(columns)}', $cols, 'default', ['state.customerId', 'state.phone'])",
        )
    }

    private fun start(views: String) = startCatalog(
        "wow.clickhouse.endpoint" to container.httpUrl,
        "wow.clickhouse.username" to container.username,
        "wow.clickhouse.password" to container.password,
        "wow.clickhouse.database" to DATABASE,
        "wow.analytics.catalog.databases" to DATABASE,
        "wow.analytics.catalog.connection" to "warehouse",
        "wow.analytics.catalog.trusted-writers.${container.username}" to "shop",
        "wow.analytics.catalog.refresh-interval" to "200ms",
        "wow.analytics.catalog.datasets.database" to views,
        "wow.analytics.catalog.datasets.refresh-interval" to "100ms",
    )

    @Test
    fun `a scope's column should be masked and limited as its source marks it, and still scope the rows`() {
        execute("CREATE TABLE $DATABASE.visits (tenant String, owner UInt64, id String) ENGINE = MergeTree ORDER BY id")
        execute("INSERT INTO $DATABASE.visits VALUES ('t-one', 139, 'v1'), ('t-one', 150, 'v2'), ('t-two', 139, 'v3')")
        start(SCOPED_VIEWS).use { node ->
            val visits = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "visits")
            node.command(visits, "draft-source", """{"database":"$DATABASE","table":"visits"}""").assertOk()
            node.command(visits, "revise-source", """{"tenantColumn":"tenant","ownerColumn":"owner"}""").assertOk()
            node.command(
                visits,
                "review-source-sensitivity",
                """{"fields":[{"path":"tenant","level":"display","keepPrefix":2},{"path":"id"},""" +
                    """{"path":"owner","level":"confidential"}]}""",
            ).assertOk()
            node.command(visits, "mark-source-reviewed", "{}", Who.APPROVER, ifMatch = node.sourceVersionTag(visits))
                .assertOk()
            val id = AnalyticsCatalogContext.datasetIdOf("shop", "visits")
            val definition = """{"sources":[{"alias":"v","sourceId":"$visits"}],"subject":"v",""" +
                """"columns":[{"name":"visit_id","from":"v.id"}],"identity":"visit_id"}"""
            node.datasetCommand(
                id,
                "draft-dataset",
                """{"context":"shop","name":"visits","definition":$definition}""",
                Who.EDITOR,
            ).assertOk()
            node.datasetCommand(id, "publish-dataset", "{}", Who.EDITOR).assertOk()

            val path = "/wow/dataset/shop/visits/query"
            fun query(kind: String, filter: String = """{"op":"match-all"}""") =
                """{"kind":"$kind","filter":$filter,"sort":[{"field":"visit_id","direction":"asc"}]}"""
            val tenant = Who(mapOf(USER to "reader", TENANT to "t-one"))
            val owner = Who(tenant.headers + (OWNER to "139"))
            eventually("the dataset served") { node.post(path, query("list"), tenant).status == OK }
            val rows = node.post(path, query("list"), tenant).assertOk().json["list"].values().toList()
            rows.map { it["visit_id"].asString() }.assert().containsExactly("v1", "v2")
            val page = node.post(path, query("paged"), tenant).assertOk().json["list"].values().toList()
            page.assert().hasSize(2)
            (rows + page).forEach { row ->
                row["tenant_id"].asString().assert().startsWith("t-").isNotEqualTo("t-one")
                row["owner_id"].asString().assert().doesNotContain("139").doesNotContain("150")
            }
            // The scope compares what is stored: an owner reads its own rows of its own tenant.
            node.post(path, query("list"), owner).assertOk().json["list"].values().map { it["visit_id"].asString() }
                .toList().assert().containsExactly("v1")
            listOf(
                """{"op":"eq","field":"owner_id","value":"139"}""",
                """{"op":"owner-id","value":"139"}""",
                """{"op":"eq","field":"tenant_id","value":"t-one"}""",
            ).forEach { node.post(path, query("list", it), tenant).status.assert().isEqualTo(BAD_REQUEST) }
            // A position holds the tenant: read by page.
            node.post(path, query("cursor"), tenant).status.assert().isEqualTo(BAD_REQUEST)
            node.post(path, query("list").replace("\"visit_id\"", "\"tenant_id\""), tenant).status.assert()
                .isEqualTo(BAD_REQUEST)
            val record = node.get(path, tenant).assertOk().json["record"]
            record["paging"].values().map { it.asString() }.toList().assert().doesNotContain("cursor")
            record["stream"]["resumable"].asBoolean().assert().isFalse()
        }
    }

    @Test
    @Suppress("LongMethod") // A dataset's life from publication to retirement, in the order it is lived.
    fun `a wide table over a Wow table and an analyst's table should be published, queried masked, and retired`() {
        appendRow()
        start(VIEWS).use { node ->
            val orders = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "shop__order__state")
            eventually("the Wow table adopted") {
                node.get("/analytics-catalog/source/$orders/state", Who.VIEWER).status == OK
            }
            val customers = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "customers")
            node.command(customers, "draft-source", """{"database":"$DATABASE","table":"customers"}""").assertOk()
            node.command(customers, "revise-source", """{"tenantColumn":"tenant"}""").assertOk()
            node.command(
                customers,
                "review-source-sensitivity",
                """{"fields":[{"path":"tenant"},{"path":"id"},{"path":"name"},""" +
                    """{"path":"phone","level":"display","keepPrefix":3}]}""",
            ).assertOk()
            node.command(
                customers,
                "mark-source-reviewed",
                "{}",
                Who.APPROVER,
                ifMatch = node.sourceVersionTag(customers),
            ).assertOk()

            val id = AnalyticsCatalogContext.datasetIdOf("shop", "order_customers")
            val definition = """{"sources":[{"alias":"o","sourceId":"$orders"},{"alias":"c","sourceId":"$customers"}],""" +
                """"subject":"o","joins":[{"alias":"c","kind":"LEFT","on":[{"left":"o.tenant_id","right":"c.tenant"},""" +
                """{"left":"o.state.undeclaredId","right":"c.id"}]}],"columns":[{"name":"order_id","from":"o.id"},""" +
                """{"name":"order_phone","from":"o.state.phone"},{"name":"customer","from":"c.name"},""" +
                """{"name":"customer_phone","from":"c.phone"}],"identity":"order_id"}"""
            // An undeclared JSON sub-path join key on a Wow source is refused.
            node.datasetCommand(
                id,
                "draft-dataset",
                """{"context":"shop","name":"order_customers","definition":$definition}""",
                Who.EDITOR,
            ).assertProblem(BAD_REQUEST, "analytics.catalog.definition-invalid")
            val keyed = definition.replace(
                """{"left":"o.state.undeclaredId","right":"c.id"}""",
                """{"left":"o.owner_id","right":"c.id"}""",
            )
            // An undeclared sub-path of the Wow source's JSON column is refused (#7829).
            val undeclared = keyed.replace("o.state.phone", "o.state.secret")
            node.datasetCommand(
                id,
                "draft-dataset",
                """{"context":"shop","name":"order_customers","definition":$undeclared}""",
                Who.EDITOR,
            ).assertProblem(BAD_REQUEST, "analytics.catalog.definition-invalid")
            node.datasetCommand(
                id,
                "draft-dataset",
                """{"context":"shop","name":"order_customers","definition":$keyed}""",
                Who.EDITOR,
            ).assertOk()
            node.datasetCommand(id, "publish-dataset", "{}", Who.EDITOR).assertOk()
            client.queryAll("SELECT name FROM system.tables WHERE database = '$VIEWS'").map { it.getString("name") }
                .single().assert().matches("ds_shop_order_customers_[0-9a-f]{32}_v1")

            val query = """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"order_id","direction":"asc"}]}"""
            // A reader of tenant t1 with no role of the catalog: the datasets are the data plane's.
            val t1 = Who(mapOf(USER to "reader", TENANT to "t1"))
            eventually("the dataset served") { node.post(QUERY, query, t1).status == OK }
            val rows = node.post(QUERY, query, t1).assertOk().json["list"].values().toList()
            rows.map { it["order_id"].asString() }.assert().containsExactly("o1")
            val row = rows.single()
            row["customer"].asString().assert().isEqualTo("Ann")
            // Masked as their sources say: the Wow value by its path's mask, the analyst's by its column's.
            row["order_phone"].asString().assert().startsWith("139").endsWith("5678").isNotEqualTo("13912345678")
            row["customer_phone"].asString().assert().startsWith("150").isNotEqualTo("15011112222")
            val t2 = Who(mapOf(USER to "reader", TENANT to "t2"))
            // The catalog itself stays the catalog's roles': anyone else is refused it (UI-35).
            node.sources(t1).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            node.post(QUERY, query, t2).assertOk().json["list"].values().map { it["order_id"].asString() }.toList()
                .assert().containsExactly("o2")

            // A source's schema changes under the published view: its queries are refused, plainly, not failed.
            execute("ALTER TABLE $DATABASE.customers DROP COLUMN phone")
            eventually("the dataset needing revision") { node.post(QUERY, query, t1).status == CONFLICT }
            node.post(QUERY, query, t1).assertProblem(CONFLICT, "wow.query.dataset-unavailable").json["detail"]
                .asString().assert().contains("needs revision").doesNotContain("phone")
            node.dataset(id)["state"]["status"].asString().assert().isEqualTo("NEEDS_REVISION")
            // Revised without the column and published: served again.
            node.datasetCommand(
                id,
                "revise-dataset",
                """{"definition":${keyed.replace(""",{"name":"customer_phone","from":"c.phone"}""", "")}}""",
                Who.EDITOR,
            ).assertOk()
            node.datasetCommand(id, "publish-dataset", "{}", Who.EDITOR).assertOk()
            eventually("the revision served") { node.post(QUERY, query, t1).status == OK }
            node.post(QUERY, query, t1).assertOk().json["list"].values().single()
                .has("customer_phone").assert().isFalse()

            node.datasetCommand(id, "retire-dataset", "{}", Who.EDITOR).assertOk()
            eventually("the dataset no longer served") { node.post(QUERY, query, t1).status == NOT_FOUND }
            // The views stay for the retention.
            client.queryAll("SELECT name FROM system.tables WHERE database = '$VIEWS'").assert().hasSize(2)
        }
    }

    /** A table [name] whose `value` is of the type [was], then [value] of the type [now], and a dataset that [read]s it. */
    private class Retyped(
        val name: String,
        val was: String,
        val now: String,
        val value: String,
        val read: String,
        /** What the view made for [was] gives of [now], and what the dataset answers once it is published again. */
        val former: String,
        val today: String,
    ) {
        val source = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, name)
        val id = AnalyticsCatalogContext.datasetIdOf("shop", name)
        val path = "/wow/dataset/shop/$name/query"
    }

    /** ClickHouse casts a column to the type the view was made with, and says nothing (#10400). */
    @Test
    fun `a number or a time of another type now should be answered from no view made before`() {
        val tables = listOf(
            Retyped("fractions", "Int64", "Float64", "2.75", "n.value", former = "2", today = "2.75"),
            Retyped("cents", "Decimal(9, 2)", "Decimal(9, 4)", "0.0125", "n.value", former = "0.01", today = "0.0125"),
            Retyped(
                "supplies",
                "Int64",
                "Int256",
                "'9223372036854775808'",
                "n.value + 1",
                former = "-9223372036854775807",
                today = "9223372036854775809",
            ),
            Retyped(
                "moments",
                "DateTime('UTC')",
                "DateTime64(3, 'UTC')",
                "'2026-01-01 00:00:00.999'",
                "n.value",
                former = "2026-01-01 00:00:00",
                today = "2026-01-01T00:00:00.999Z",
            ),
        )
        fun make(table: Retyped, type: String, value: String) {
            execute(
                "CREATE OR REPLACE TABLE $DATABASE.${table.name} (tenant String, value $type) " +
                    "ENGINE = MergeTree ORDER BY tenant",
            )
            execute("INSERT INTO $DATABASE.${table.name} VALUES ('t1', $value)")
        }
        tables.forEach { make(it, it.was, "1") }
        start(RETYPED_VIEWS).use { node ->
            val reader = Who(mapOf(USER to "reader", TENANT to "t1"))
            fun answer(table: Retyped) =
                node.post(table.path, """{"kind":"list","filter":{"op":"match-all"},"limit":1}""", reader)
            tables.forEach { table ->
                listOf(
                    "draft-source" to """{"database":"$DATABASE","table":"${table.name}"}""",
                    "revise-source" to """{"tenantColumn":"tenant"}""",
                    "review-source-sensitivity" to """{"fields":[{"path":"tenant"}]}""",
                ).forEach { (command, body) -> node.command(table.source, command, body).assertOk() }
                node.command(table.source, "mark-source-reviewed", "{}", ifMatch = "\"3\"").assertOk()
                val definition = """{"sources":[{"alias":"n","sourceId":"${table.source}"}],"subject":"n",""" +
                    """"columns":[{"name":"value","expression":"${table.read}"}]}"""
                node.datasetCommand(
                    table.id,
                    "draft-dataset",
                    """{"context":"shop","name":"${table.name}","definition":$definition}""",
                    Who.EDITOR,
                ).assertOk()
                node.datasetCommand(table.id, "publish-dataset", "{}", Who.EDITOR).assertOk()
                eventually("${table.name} served") { answer(table).status == OK }
            }
            tables.forEach { make(it, it.now, it.value) }
            tables.forEach { table ->
                val view = node.dataset(table.id)["state"]["versions"][0]["artifact"]["view"].asString()
                client.queryAll("SELECT toString(value) AS value FROM $RETYPED_VIEWS.$view").single()
                    .getString("value").assert().describedAs(table.name).isEqualTo(table.former)
                eventually("the former view of ${table.name} no longer served") { answer(table).status == CONFLICT }
                node.datasetCommand(table.id, "publish-dataset", "{}", Who.EDITOR).assertOk()
                eventually("${table.name} served again") { answer(table).status == OK }
                answer(table).json["list"].values().single()["value"].asString()
                    .assert().describedAs(table.name).isEqualTo(table.today)
                // The new version records the types the table has now: there is nothing more to publish.
                node.datasetCommand(table.id, "publish-dataset", "{}", Who.EDITOR).assertOk()
                node.dataset(table.id)["state"]["versions"].size().assert().describedAs(table.name).isEqualTo(2)
            }
        }
    }

    @Test
    fun `a view with a column a dataset cannot serve should be refused and dropped`(): Unit = runBlocking {
        val warehouse = ClickHouseDatasetWarehouse(client)
        val artifact = DatasetArtifact(
            context = "shop",
            name = "maps",
            version = 1,
            database = VIEWS,
            view = "ds_shop_maps_v1",
            ddl = "CREATE OR REPLACE VIEW `$VIEWS`.`ds_shop_maps_v1` AS SELECT 't' AS tenant_id, map('a', 1) AS m",
            scope = DatasetScope(tenant = "tenant_id"),
            fields = listOf(DatasetField("m")),
            sources = emptyList(),
            sourceColumns = emptyList(),
        )
        assertThrows<DatasetWarehouseException> { warehouse.create(artifact) }.message
            .assert().contains("m Map(String, UInt8)")
        client.queryAll("SELECT name FROM system.tables WHERE database = '$VIEWS' AND name = 'ds_shop_maps_v1'")
            .assert().isEmpty()
        assertThrows<DatasetWarehouseException> { warehouse.create(artifact.copy(ddl = "CREATE VIEW nonsense")) }
        val created = warehouse.create(
            artifact.copy(
                ddl = "CREATE OR REPLACE VIEW `$VIEWS`.`ds_shop_maps_v1` AS SELECT 't' AS tenant_id, ['a'] AS m"
            ),
        )
        created.map { it.type }.assert().containsExactly("String", "Array(String)")
        warehouse.describe("SELECT * FROM `$VIEWS`.`ds_shop_maps_v1`").assert().isEqualTo(Described.Columns(created))
        (warehouse.describe("SELECT 1 AS one, toString(now()) AS at") as Described.Columns).columns.map { it.type }
            .assert().containsExactly("UInt8", "String")
        (warehouse.describe("SELECT nothing FROM `$VIEWS`.`ds_shop_maps_v1`") as Described.Refused).reason
            .assert().contains("nothing")
        warehouse.drop(VIEWS, listOf("ds_shop_maps_v1", "ds_shop_none_v1"))
    }

    private fun registerAnalystTable(node: CatalogNode, table: String, reviewedFields: String): String {
        val src = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, table)
        node.command(src, "draft-source", """{"database":"$DATABASE","table":"$table"}""").assertOk()
        node.command(src, "revise-source", """{"tenantColumn":"tenant"}""").assertOk()
        node.command(src, "review-source-sensitivity", """{"fields":$reviewedFields}""").assertOk()
        node.command(src, "mark-source-reviewed", "{}", Who.APPROVER, ifMatch = node.sourceVersionTag(src)).assertOk()
        return src
    }

    @Test
    fun `changing a bound source to ReplacingMergeTree while another source is under review stops serving until reviewed`() {
        execute(
            "CREATE TABLE $DATABASE.partial_a (tenant String, id String, amt Int64) " +
                "ENGINE = MergeTree ORDER BY (tenant, id)",
        )
        execute(
            "CREATE TABLE $DATABASE.partial_b (tenant String, id String, label String) " +
                "ENGINE = MergeTree ORDER BY (tenant, id)",
        )
        execute("INSERT INTO $DATABASE.partial_a VALUES ('t1', 'a1', 10)")
        execute("INSERT INTO $DATABASE.partial_b VALUES ('t1', 'a1', 'L1')")
        start(PARTIAL_VIEWS).use { node ->
            val srcA = registerAnalystTable(node, "partial_a", """[{"path":"tenant"},{"path":"id"}]""")
            val srcB = registerAnalystTable(
                node,
                "partial_b",
                """[{"path":"tenant"},{"path":"id"},{"path":"label"}]""",
            )
            val id = AnalyticsCatalogContext.datasetIdOf("shop", "partial_final")
            val def = """{"sources":[{"alias":"a","sourceId":"$srcA"},{"alias":"b","sourceId":"$srcB"}],""" +
                """"subject":"a","joins":[{"alias":"b","kind":"LEFT","on":[{"left":"a.tenant","right":"b.tenant"},""" +
                """{"left":"a.id","right":"b.id"}]}],"columns":[{"name":"row_id","from":"a.id"},""" +
                """{"name":"amt","from":"a.amt"},{"name":"label","from":"b.label"}],"identity":"row_id"}"""
            node.datasetCommand(
                id,
                "draft-dataset",
                """{"context":"shop","name":"partial_final","definition":$def}""",
                Who.EDITOR,
            ).assertOk()
            node.datasetCommand(id, "publish-dataset", "{}", Who.EDITOR).assertOk()

            val path = "/wow/dataset/shop/partial_final/query"
            val reader = Who(mapOf(USER to "reader", TENANT to "t1"))
            val query = """{"kind":"list","filter":{"op":"match-all"},"limit":5}"""
            eventually("partial_final served") { node.post(path, query, reader).status == OK }

            execute("ALTER TABLE $DATABASE.partial_b ADD COLUMN extra String DEFAULT ''")
            eventually("source B moved to DRAFT") {
                node.get("/analytics-catalog/source/$srcB/state", Who.VIEWER).json["state"]["status"].asString() == "DRAFT"
            }
            execute(
                "CREATE OR REPLACE TABLE $DATABASE.partial_a (tenant String, id String, amt Int64) " +
                    "ENGINE = ReplacingMergeTree ORDER BY (tenant, id)",
            )
            execute("INSERT INTO $DATABASE.partial_a VALUES ('t1', 'a1', 10)")
            eventually("partial_final answers 409 while B is under review") {
                node.post(path, query, reader).status == CONFLICT
            }

            node.command(
                srcB,
                "review-source-sensitivity",
                """{"fields":[{"path":"tenant"},{"path":"id"},{"path":"label"},{"path":"extra"}]}""",
            ).assertOk()
            node.command(srcB, "mark-source-reviewed", "{}", Who.APPROVER, ifMatch = node.sourceVersionTag(srcB))
                .assertOk()
            eventually("partial_final serves next version") {
                node.post(path, query, reader).status == OK &&
                    node.dataset(id)["state"]["current"].asInt() == 2
            }
        }
    }

    private companion object {
        const val DATABASE = "wow_dataset_publication_it"
        const val VIEWS = "wow_datasets_it"
        const val SCOPED_VIEWS = "wow_datasets_scoped_it"
        const val RETYPED_VIEWS = "wow_datasets_retyped_it"
        const val PARTIAL_VIEWS = "wow_datasets_partial_it"
        const val QUERY = "/wow/dataset/shop/order_customers/query"
        const val OK = 200
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
    }
}
