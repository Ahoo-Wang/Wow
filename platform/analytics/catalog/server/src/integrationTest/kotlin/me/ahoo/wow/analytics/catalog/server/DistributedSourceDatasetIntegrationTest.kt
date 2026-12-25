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
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.api.wire.DevelopmentHeaders.TENANT
import me.ahoo.wow.api.wire.DevelopmentHeaders.USER
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.TimeUnit

/**
 * Verifies catalog dataset compilation and querying over `Distributed` `_state` tables:
 * - A `Distributed` table over a merging local engine with a sorting-key-aligned sharding key compiles with `FINAL`
 *   and returns exact deduplicated rows, counts, and sums while background merges are stopped.
 * - A `Distributed` table over a merging local engine whose sharding key references a column outside the local sorting
 *   key is refused by name when drafting a dataset.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DistributedSourceDatasetIntegrationTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()

    init {
        listOf(DATABASE, VIEWS).forEach { execute("DROP DATABASE IF EXISTS $it") }
        execute("CREATE DATABASE $DATABASE")
        execute("CREATE TABLE $DATABASE.shop__order__state_local $STATE")
        execute(
            "CREATE TABLE $DATABASE.shop__order__state AS $DATABASE.shop__order__state_local ENGINE = " +
                "Distributed('default', `$DATABASE`, `shop__order__state_local`, sipHash64(tenant_id, aggregate_id))",
        )
        execute("CREATE TABLE $DATABASE.shop__misaligned__state_local $STATE")
        execute(
            "CREATE TABLE $DATABASE.shop__misaligned__state AS $DATABASE.shop__misaligned__state_local ENGINE = " +
                "Distributed('default', `$DATABASE`, `shop__misaligned__state_local`, sipHash64(id))",
        )
        execute("CREATE TABLE $DATABASE.shop__invoice__state $STATE")
        execute(
            "CREATE TABLE $DATABASE.shop__merged__state AS $DATABASE.shop__invoice__state " +
                "ENGINE = Merge('$DATABASE', '^shop__invoice__state\$')",
        )
        execute(
            "CREATE TABLE $DATABASE.shop__buffered__state AS $DATABASE.shop__invoice__state " +
                "ENGINE = Buffer('$DATABASE', 'shop__invoice__state', 1, 10, 100, 10000, 1000000, 10000000, 100000000)",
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
        listOf("shop__order__state_local", "shop__misaligned__state_local", "shop__invoice__state").forEach { table ->
            execute("SYSTEM STOP MERGES $DATABASE.$table")
            execute(
                "INSERT INTO $DATABASE.$table (id, tenant_id, aggregate_id, version, command_id, request_id, " +
                    "command_type, commit_time, owner_id, space_id, deleted, access, state, schema_fingerprint, " +
                    "state_numbers, access_as_of, access_as_of_epoch) VALUES " +
                    "('o1@1', 't1', 'o1', 1, 'c1', 'r1', 'create', '2026-01-01 00:00:00.000', 'u1', '', false, '{}', " +
                    "'{\"quantity\":1}', 'fp', {}, 1, 0), " +
                    "('o2@1', 't1', 'o2', 1, 'c2', 'r2', 'create', '2026-01-01 00:00:00.000', 'u1', '', false, '{}', " +
                    "'{\"quantity\":5}', 'fp', {}, 1, 0)",
            )
            execute(
                "INSERT INTO $DATABASE.$table (id, tenant_id, aggregate_id, version, command_id, request_id, " +
                    "command_type, commit_time, owner_id, space_id, deleted, access, state, schema_fingerprint, " +
                    "state_numbers, access_as_of, access_as_of_epoch) VALUES " +
                    "('o1@2', 't1', 'o1', 2, 'c3', 'r3', 'change', '2026-01-01 00:01:00.000', 'u2', '', false, '{}', " +
                    "'{\"quantity\":3}', 'fp', {}, 2, 0)",
            )
        }
        val catalog = ClickHouseWarehouseCatalog(client, "warehouse", listOf(DATABASE))
        listOf("order", "misaligned", "invoice", "merged", "buffered").forEach { aggregate ->
            val name = "shop__${aggregate}__state"
            val table = checkNotNull(runBlocking { catalog.table(DATABASE, name) })
            val hash = CatalogTrust.columnsHash(table.columns)
            val cols = table.columns.joinToString(", ", "[", "]") {
                "('${it.name}', '${it.type.replace("'", "\\'")}')"
            }
            execute(
                "INSERT INTO $DATABASE.wow_catalog (format, `database`, `table`, table_uuid, role, service, " +
                    "context, aggregate, ownership, tenant_column, owner_column, space_column, sensitive, " +
                    "`references`, event_revisions, fingerprint, columns_hash, `columns`, access, declared_paths) VALUES " +
                    "(1, '$DATABASE', '$name', '${table.uuid}', 'state', 'shop-service', 'shop', '$aggregate', " +
                    "'tenant', 'tenant_id', '', '', [], [], {}, 'fp-$aggregate', '$hash', $cols, 'default', ['state.quantity'])",
            )
        }
    }

    @AfterAll
    fun close() {
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private fun startNode(): CatalogNode = startCatalog(
        "wow.clickhouse.endpoint" to container.httpUrl,
        "wow.clickhouse.username" to container.username,
        "wow.clickhouse.password" to container.password,
        "wow.clickhouse.database" to DATABASE,
        "wow.analytics.catalog.connection" to "warehouse",
        "wow.analytics.catalog.databases" to DATABASE,
        "wow.analytics.catalog.trusted-writers.${container.username}" to "shop",
        "wow.analytics.catalog.refresh-interval" to "200ms",
        "wow.analytics.catalog.datasets.database" to VIEWS,
        "wow.analytics.catalog.datasets.refresh-interval" to "100ms",
    )

    private fun queryPublished(node: CatalogNode, aggregate: String): Triple<String, Long, Long> {
        val source = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "shop__${aggregate}__state")
        eventually("the Wow table adopted") {
            node.get("/analytics-catalog/source/$source/state", Who.VIEWER).status == OK
        }
        val name = "${aggregate}_quantity"
        val id = AnalyticsCatalogContext.datasetIdOf("shop", name)
        val definition = """{"sources":[{"alias":"s","sourceId":"$source"}],"subject":"s","columns":[""" +
            """{"name":"order_id","from":"s.aggregate_id"},{"name":"quantity","from":"s.quantity"}],""" +
            """"identity":"order_id"}"""
        node.datasetCommand(
            id,
            "draft-dataset",
            """{"context":"shop","name":"$name","definition":$definition}""",
            Who.EDITOR,
        ).assertOk()
        node.datasetCommand(id, "publish-dataset", "{}", Who.EDITOR).assertOk()

        val path = "/wow/dataset/shop/$name/query"
        val reader = Who(mapOf(USER to "reader", TENANT to "t1"))
        val list = """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"order_id","direction":"asc"}]}"""
        val count = """{"kind":"count","filter":{"op":"match-all"}}"""
        val sum = """{"kind":"aggregate","filter":{"op":"match-all"},"metrics":[{"type":"numeric",""" +
            """"function":"sum","expression":{"type":"field","field":"quantity"},"alias":"total"}]}"""
        eventually("the dataset served") { node.post(path, list, reader).status == OK }

        val rows = node.post(path, list, reader).assertOk().json["list"].values()
            .joinToString { "${it["order_id"].asString()}=${it["quantity"].asString()}" }
        val totalCount = node.post(path, count, reader).assertOk().json["count"].asLong()
        val totalSum = node.post(path, sum, reader).assertOk().json["rows"].values().single()["total"].asLong()
        return Triple(rows, totalCount, totalSum)
    }

    @Test
    fun `a dataset over a sorting-key-aligned Distributed state table should read through FINAL and deduplicate rows`() {
        startNode().use { node ->
            queryPublished(node, "invoice").assert().isEqualTo(Triple("o1=3, o2=5", 2L, 8L))
            queryPublished(node, "order").assert().isEqualTo(Triple("o1=3, o2=5", 2L, 8L))

            val viewQuery = client.queryAll(
                "SELECT create_table_query AS q FROM system.tables WHERE database = '$VIEWS' AND name LIKE '%order_quantity%'",
            ).single().getString("q")
            viewQuery.assert().contains("FINAL")
        }
    }

    @Test
    fun `a dataset over a Distributed state table sharded outside its local sorting key should be refused by name`() {
        startNode().use { node ->
            val source = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "shop__misaligned__state")
            eventually("the misaligned Wow table adopted") {
                node.get("/analytics-catalog/source/$source/state", Who.VIEWER).status == OK
            }
            val id = AnalyticsCatalogContext.datasetIdOf("shop", "misaligned_quantity")
            val definition = """{"sources":[{"alias":"s","sourceId":"$source"}],"subject":"s","columns":[""" +
                """{"name":"order_id","from":"s.aggregate_id"},{"name":"quantity","from":"s.quantity"}],""" +
                """"identity":"order_id"}"""
            val response = node.datasetCommand(
                id,
                "draft-dataset",
                """{"context":"shop","name":"misaligned_quantity","definition":$definition}""",
                Who.EDITOR,
            )
            response.status.assert().isEqualTo(BAD_REQUEST)
            response.text.assert().contains("shop__misaligned__state", "sipHash64(id)", "outside the local sorting key")
        }
    }

    @Test
    fun `a dataset over a real Merge or Buffer table over ReplacingMergeTree should be refused by name`() {
        startNode().use { node ->
            listOf("merged" to "Merge", "buffered" to "Buffer").forEach { (aggregate, engine) ->
                val tableName = "shop__${aggregate}__state"
                val source = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, tableName)
                eventually("the $engine table adopted") {
                    node.get("/analytics-catalog/source/$source/state", Who.VIEWER).status == OK
                }
                val id = AnalyticsCatalogContext.datasetIdOf("shop", "${aggregate}_quantity")
                val definition = """{"sources":[{"alias":"s","sourceId":"$source"}],"subject":"s","columns":[""" +
                    """{"name":"order_id","from":"s.aggregate_id"},{"name":"quantity","from":"s.quantity"}],""" +
                    """"identity":"order_id"}"""
                val response = node.datasetCommand(
                    id,
                    "draft-dataset",
                    """{"context":"shop","name":"${aggregate}_quantity","definition":$definition}""",
                    Who.EDITOR,
                )
                response.status.assert().describedAs(engine).isEqualTo(BAD_REQUEST)
                response.text.assert().describedAs(engine)
                    .contains(tableName, "[$engine]", "read the table behind it instead")
            }
        }
    }

    private companion object {
        const val DATABASE = "wow_distributed_source_it"
        const val VIEWS = "wow_datasets_distributed_it"
        const val OK = 200
        const val BAD_REQUEST = 400

        const val STATE = "(`id` String, `tenant_id` String, `aggregate_id` String, `version` UInt32, " +
            "`command_id` String, `request_id` String, `command_type` LowCardinality(String), " +
            "`commit_time` DateTime64(3, 'UTC'), `owner_id` String, `space_id` String, `deleted` Bool, " +
            "`access` String, `state` String, `schema_fingerprint` String, `state_numbers` Map(String, String), " +
            "`access_as_of` UInt32, `access_as_of_epoch` UInt32, " +
            "`replacing_order` UInt128 MATERIALIZED bitOr(bitShiftLeft(toUInt128(version), 64), " +
            "bitOr(bitShiftLeft(toUInt128(access_as_of), 32), toUInt128(access_as_of_epoch))), " +
            "`quantity` Int64 MATERIALIZED JSONExtract(state, 'quantity', 'Int64')) " +
            "ENGINE = ReplacingMergeTree(replacing_order) ORDER BY (tenant_id, aggregate_id)"
    }
}
