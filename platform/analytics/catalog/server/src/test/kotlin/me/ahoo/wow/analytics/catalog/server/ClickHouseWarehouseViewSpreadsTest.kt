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
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.util.concurrent.CompletableFuture

/** Verifies plain SQL ClickHouse `View` aliasing propagates `sameRows` protection and fails closed when unprovable. */
class ClickHouseWarehouseViewSpreadsTest {
    private val mapper = JsonMapper.builder().build()

    /** One row of `system.tables`, of [database] (`db` by default). */
    private data class Listed(
        val name: String,
        val engine: String,
        val asSelect: String = "",
        val createQuery: String = "",
        val engineFull: String = "",
        val comment: String = "",
        val database: String = "db",
    )

    private fun view(name: String, asSelect: String, comment: String = "") =
        Listed(name, "View", asSelect, comment = comment)

    private fun distributed(name: String, local: String, database: String = "db") =
        Listed(name, "Distributed", engineFull = "Distributed('c', '$database', '$local')")

    private fun name(table: String) = WarehouseTableName("db", table)

    private fun responseOf(body: String): CompletableFuture<QueryResponse> {
        val response = mockk<QueryResponse>(relaxed = true)
        every { response.inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        return CompletableFuture.completedFuture(response)
    }

    /** The catalog of `db` on a server that lists [tables] and, as it says nothing of any other, no `wow_catalog`. */
    private fun catalogOf(vararg tables: Listed): ClickHouseWarehouseCatalog {
        val rows = tables.associate {
            (it.database to it.name) to mapper.writeValueAsString(
                mapOf(
                    "database" to it.database,
                    "name" to it.name,
                    "uuid" to "u-${it.name}",
                    "engine" to it.engine,
                    "engine_full" to it.engineFull,
                    "comment" to it.comment,
                    "sorting_key" to "id",
                    "as_select" to it.asSelect,
                    "create_table_query" to it.createQuery,
                    "modified" to "2026-01-01 00:00:00",
                    "columns" to "1",
                ),
            )
        }
        val dbRows = rows.filterKeys { (db, _) -> db == "db" }.values
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val parameters = secondArg<Map<String, Any>>()
            when {
                "EXISTS TABLE" in sql -> responseOf("""{"result":0}""")
                "FROM system.tables" in sql && "databases" in parameters -> responseOf(dbRows.joinToString("\n"))
                "FROM system.tables" in sql ->
                    responseOf(rows[parameters["database"].toString() to parameters["table"].toString()].orEmpty())
                "FROM system.columns" in sql -> responseOf("""{"name":"id","type":"String"}""")
                else -> error("Unexpected SQL: $sql")
            }
        }
        return ClickHouseWarehouseCatalog(client, "ch", listOf("db"))
    }

    /** Why [table] cannot be read, null when it can, which the lookup of it and the scan for changes say alike. */
    private suspend fun ClickHouseWarehouseCatalog.problemOf(table: String): String? {
        val looked = checkNotNull(table("db", table)) { "No table $table." }
        val scanned = watchSnapshot().getValue("db").also { it.failure.assert().isNull() }
            .tables.single { it.name == table }
        val problem = looked.readProblem
        (looked.readMode == TableReadMode.UNSUPPORTED).assert().describedAs(table).isEqualTo(problem != null)
        scanned.readState.assert().describedAs(table)
            .isEqualTo(if (problem == null) looked.readMode.name else "${TableReadMode.UNSUPPORTED}:$problem")
        return problem
    }

    @Test
    fun `plain SQL views propagate sameRows to underlying tables transitively without linking joined siblings`(): Unit =
        runBlocking {
            val catalog = catalogOf(
                Listed("shop__order__state_local", "MergeTree"),
                distributed("shop__order__state_dist", "shop__order__state_local"),
                view("orders_alias", "SELECT * FROM db.shop__order__state_dist FINAL"),
                view("orders_alias_v2", "SELECT * FROM orders_alias"),
                Listed("table_a", "MergeTree"),
                Listed("table_b", "MergeTree"),
                view("joined_view", "SELECT a.id FROM db.table_a AS a INNER JOIN db.table_b AS b ON a.id = b.id"),
            )

            catalog.sameRows("db", "orders_alias").assert().containsExactlyInAnyOrder(
                name("shop__order__state_dist"),
                name("shop__order__state_local"),
            )
            catalog.sameRows("db", "orders_alias_v2").assert().containsExactlyInAnyOrder(
                name("orders_alias"),
                name("shop__order__state_dist"),
                name("shop__order__state_local"),
            )
            catalog.sameRows("db", "joined_view").assert().containsExactlyInAnyOrder(name("table_a"), name("table_b"))
            // Directed view edges must not transitively connect two unrelated tables joined by a view.
            catalog.sameRows("db", "table_a").assert().doesNotContain(name("table_b"))
            listOf("orders_alias", "orders_alias_v2", "joined_view").forEach { catalog.problemOf(it).assert().isNull() }
        }

    @Test
    fun `plain SQL view referencing a table function or external database is classified as UNSUPPORTED`(): Unit =
        runBlocking {
            val catalog = catalogOf(
                view("remote_view", "SELECT * FROM remote('host', 'db', 'shop__order__state')"),
                view("external_view", "SELECT * FROM outside_db.shop__order__state"),
                distributed("whole", "shop__order__state", database = "outside_db"),
                view("over_whole", "SELECT * FROM db.whole"),
            )

            catalog.problemOf("remote_view").assert().contains("table function [remote]")
            catalog.problemOf("external_view").assert()
                .contains("[outside_db.shop__order__state]", "a database the catalog does not read")
            catalog.problemOf("over_whole").assert()
                .contains("[db.whole]", "[outside_db.shop__order__state]", "a database the catalog does not read")
        }

    @Test
    fun `a view that only takes a set from a table should have its claims, and be refused where it cannot be traced`(): Unit =
        runBlocking {
            val conditions = listOf(
                "id IN (db.orders)",
                "id GLOBAL IN (db.orders)",
                "id NOT IN (db.orders)",
                "(x > 1) AND if(id IN (db.orders), 1, 0)",
                "globalNullIn(id, db.orders)",
                "id IN (SELECT id FROM db.orders)",
            )
            val views = conditions.mapIndexed { index, condition ->
                view("v$index", "SELECT id FROM db.customers WHERE $condition")
            }
            val catalog = catalogOf(
                Listed("customers", "MergeTree"),
                Listed("orders", "ReplacingMergeTree"),
                view("far", "SELECT id FROM db.customers WHERE id IN (wow.orders)"),
                view("values", "SELECT id FROM db.customers WHERE id IN (1, 2, 3)"),
                *views.toTypedArray(),
            )

            views.forEach {
                catalog.sameRows("db", it.name).assert().describedAs(it.asSelect)
                    .containsExactlyInAnyOrder(name("customers"), name("orders"))
                catalog.problemOf(it.name).assert().describedAs(it.asSelect).isNull()
            }
            catalog.problemOf("far").assert().contains("[wow.orders]", "a database the catalog does not read")
            catalog.sameRows("db", "values").assert().containsExactly(name("customers"))
            catalog.problemOf("values").assert().isNull()
        }

    @Test
    fun `a view that looks rows up in a dictionary or a Join table should be refused, and one over it`(): Unit = runBlocking {
        listOf(
            "dictGet" to "dictGet('db.orders_dict', 'owner', id)",
            "dictHas" to "dictHas('db.orders_dict', id)",
            "dictIsIn" to "dictIsIn('db.orders_dict', id, 1)",
            "joinGet" to "if(id = 1, joinGet('db.orders_j', 'owner', id), '')",
            "joinGetOrNull" to "joinGetOrNull('db.orders_j', 'owner', id)",
        ).forEach { (function, call) ->
            val catalog = catalogOf(
                Listed("customers", "MergeTree"),
                view("lookup", "SELECT id, $call AS owner FROM db.customers"),
                view("over_lookup", "SELECT * FROM db.lookup"),
            )
            catalog.problemOf("lookup").assert().contains("reads external rows through [$function]")
            catalog.problemOf("over_lookup").assert().contains("[db.lookup]", "reads external rows through [$function]")
        }
    }

    @Test
    fun `a view over a table the account may not see should be refused, by itself and through other tables`(): Unit =
        runBlocking {
            val views = arrayOf(
                view("direct", "SELECT * FROM db.hidden"),
                view("through_view", "SELECT * FROM db.direct"),
                distributed("whole", "hidden"),
                view("through_whole", "SELECT * FROM db.whole"),
            )
            val hidden = catalogOf(*views)
            hidden.problemOf("direct").assert()
                .isEqualTo("reads [db.hidden], which the catalog cannot see; grant SHOW TABLES on it")
            hidden.problemOf("through_view").assert().contains("[db.direct]", "[db.hidden]", "grant SHOW TABLES")
            hidden.problemOf("through_whole").assert().contains("[db.whole]", "[db.hidden]", "grant SHOW TABLES")

            val granted = catalogOf(*views, Listed("hidden", "MergeTree"))
            listOf("direct", "through_view", "through_whole").forEach { granted.problemOf(it).assert().isNull() }
        }

    @Test
    fun `a table of an engine that may read others is refused, and so is every view over it`(): Unit = runBlocking {
        listOf(
            "Merge" to "Merge('db', 'shop__order__state_.*')",
            "Buffer" to "Buffer('db', 'shop__order__state', 16, 10, 100, 10000, 1000000, 10000000, 100000000)",
            "Alias" to "Alias('db', 'shop__order__state')",
            "StorageProxy" to "",
            "LiveView" to "",
            "WindowView" to "",
            "Dictionary" to "Dictionary(`db.orders_dict`)",
            "Join" to "Join(ANY, LEFT, id)",
            "URL" to "URL('http://host/orders', 'CSV')",
        ).forEach { (engine, engineFull) ->
            val catalog = catalogOf(
                Listed("shop__order__state", engine, engineFull = engineFull),
                view("plain", "SELECT * FROM db.shop__order__state"),
                view("over_plain", "SELECT * FROM db.plain"),
                view("shop__order__state_flat", "SELECT * FROM db.shop__order__state FINAL", SINK_COMMENT),
            )
            listOf("shop__order__state", "plain", "over_plain", "shop__order__state_flat").forEach {
                catalog.problemOf(it).assert().describedAs("$engine: $it")
                    .contains("[$engine]", "underlying storage cannot be verified")
            }
            // However far the view is from it, the table named is the one that cannot be read through.
            catalog.problemOf("over_plain").assert().describedAs(engine).contains("reads [db.shop__order__state]")
        }
    }

    @Test
    fun `a Distributed table whose local table is outside the configured databases should be refused directly`(): Unit =
        runBlocking {
            val catalog = catalogOf(
                Listed(
                    name = "whole",
                    engine = "Distributed",
                    engineFull = "Distributed('c', 'far', 'part', sipHash64(id))",
                ),
                Listed(name = "part", engine = "MergeTree", database = "far"),
                view("over_whole", "SELECT * FROM db.whole"),
            )
            catalog.problemOf("whole").assert().contains("[far.part]", "a database the catalog does not read")
            catalog.problemOf("over_whole").assert()
                .contains("[db.whole]", "[far.part]", "a database the catalog does not read")
        }

    @Test
    fun `a view over a materialized view should be over the table that one writes to, or the ones it selects from`(): Unit =
        runBlocking {
            val catalog = catalogOf(
                Listed("orders", "ReplacingMergeTree"),
                Listed("daily", "MergeTree"),
                Listed(
                    "own_mv",
                    "MaterializedView",
                    "SELECT id FROM db.orders",
                    "CREATE MATERIALIZED VIEW db.own_mv (`id` String) ENGINE = MergeTree ORDER BY id AS SELECT id FROM db.orders",
                ),
                Listed(
                    "to_mv",
                    "MaterializedView",
                    "SELECT id FROM db.orders",
                    "CREATE MATERIALIZED VIEW db.to_mv TO db.daily (`id` String) AS SELECT id FROM db.orders",
                ),
                Listed(
                    "far_mv",
                    "MaterializedView",
                    "SELECT id FROM wow.orders",
                    "CREATE MATERIALIZED VIEW db.far_mv ENGINE = MergeTree ORDER BY id AS SELECT id FROM wow.orders",
                ),
                view("over_own", "SELECT * FROM db.own_mv"),
                view("over_to", "SELECT * FROM db.to_mv"),
                view("over_far", "SELECT * FROM db.far_mv"),
            )
            catalog.sameRows("db", "over_own").assert().containsExactly(name("orders"))
            catalog.sameRows("db", "over_to").assert().containsExactly(name("daily"))
            listOf("over_own", "over_to").forEach { catalog.problemOf(it).assert().describedAs(it).isNull() }
            catalog.problemOf("over_far").assert()
                .contains("[db.far_mv]", "[wow.orders]", "a database the catalog does not read")
        }

    @Test
    fun `a flat view of the Sink whose definition the server does not show should be refused like any other`(): Unit =
        runBlocking {
            val catalog = catalogOf(
                Listed("shop__order__state", "ReplacingMergeTree"),
                view("shop__order__state_flat", "", SINK_COMMENT),
                Listed("shop__member__state", "ReplacingMergeTree"),
                view("shop__member__state_flat", "SELECT * FROM db.shop__member__state FINAL", SINK_COMMENT),
                Listed("shop__forged__state", "ReplacingMergeTree"),
                view("shop__forged__state_flat", "SELECT * FROM wow.orders", SINK_COMMENT),
            )
            catalog.problemOf("shop__order__state_flat").assert()
                .isEqualTo("has a definition the catalog is not shown")
            catalog.problemOf("shop__member__state_flat").assert().isNull()
            // Anyone who may create a view may write the comment: it vouches for no other table the view reads.
            catalog.problemOf("shop__forged__state_flat").assert().contains("[wow.orders]")
        }

    private companion object {
        const val SINK_COMMENT = "wow-sink-format:1"
    }
}
