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
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

/**
 * The catalog on a ClickHouse server (decision D241): the tables and views of a database as sources (not its
 * materialized views, dot-prefixed internal tables nor `wow_catalog`), their columns, and the `wow_catalog` rows as
 * the Sink writes them (design 08 §8), its `writer` the inserting account; then the catalog service adopting a Wow
 * table from them.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseCatalogIntegrationTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()
    private val catalog = ClickHouseWarehouseCatalog(client, "warehouse", listOf(DATABASE))

    init {
        execute("DROP DATABASE IF EXISTS $DATABASE")
        execute("CREATE DATABASE $DATABASE")
        execute(
            "CREATE TABLE $DATABASE.shop__order__state (id String, tenant_id String, owner_id String, state String) " +
                "ENGINE = ReplacingMergeTree ORDER BY (tenant_id, id)",
        )
        execute(
            "CREATE TABLE $DATABASE.orders (tenant String, phone Nullable(String)) ENGINE = MergeTree ORDER BY tenant"
        )
        execute("CREATE VIEW $DATABASE.orders_view AS SELECT tenant FROM $DATABASE.orders")
        execute(
            "CREATE MATERIALIZED VIEW $DATABASE.orders_mv TO $DATABASE.orders AS SELECT tenant, phone FROM $DATABASE.orders"
        )
        // The table of design 08 §8, as the Sink creates it (ClickHouseCatalog.ddl).
        execute(
            "CREATE TABLE $DATABASE.wow_catalog (`format` UInt32, `database` String, `table` String, " +
                "`table_uuid` UUID, `role` LowCardinality(String), `service` String, `context` String, " +
                "`aggregate` String, `ownership` LowCardinality(String), `tenant_column` String, " +
                "`owner_column` String, `space_column` String, " +
                "`sensitive` Array(Tuple(path String, level String, mask String, event String, revision UInt32)), " +
                "`references` Array(Tuple(path String, context String, aggregate String)), " +
                "`event_revisions` Map(String, UInt32), `fingerprint` String, `columns_hash` String, " +
                "`access` LowCardinality(String), `declared_paths` Array(String), " +
                "`written_at` DateTime64(3, 'UTC') DEFAULT now64(3), `writer` String MATERIALIZED currentUser()) " +
                "ENGINE = ReplacingMergeTree(written_at) ORDER BY (`database`, `table`, fingerprint)",
        )
    }

    @AfterAll
    fun close() {
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    /** Appends the Sink's row of `shop__order__state`, with the table's own uuid and column hash. */
    private fun appendRow(fingerprint: String) {
        val table = checkNotNull(runBlocking { catalog.table(DATABASE, STATE) })
        val hash = CatalogTrust.columnsHash(table.columns)
        execute(
            "INSERT INTO $DATABASE.wow_catalog (format, `database`, `table`, table_uuid, role, service, context, aggregate, " +
                "ownership, tenant_column, owner_column, space_column, sensitive, `references`, event_revisions, " +
                "fingerprint, columns_hash, declared_paths) VALUES (1, '$DATABASE', '$STATE', '${table.uuid}', 'state', 'shop-service', " +
                "'shop', 'order', 'owner', 'tenant_id', 'owner_id', '', " +
                "[('state.phone', 'display', '{\"keepPrefix\":3,\"keepSuffix\":4}', '', 0), " +
                "('body.card', 'SECRET', '', 'order_paid', 2)], [('state.memberId', 'crm', 'member')], " +
                "{'order_paid': 2}, '$fingerprint', '$hash', ['state.memberId', 'state.phone'])",
        )
    }

    @Test
    fun `a table's rows should be found by its uuid, and which tables have the same rows by their definitions`(): Unit =
        runBlocking {
            val db = "spread"
            execute("CREATE DATABASE $db")
            val spread = ClickHouseWarehouseCatalog(client, "warehouse", listOf(db))
            execute("CREATE TABLE $db.wow_catalog AS $DATABASE.wow_catalog")
            execute("CREATE TABLE $db.part (id String) ENGINE = MergeTree ORDER BY id")
            execute("CREATE TABLE $db.whole AS $db.part ENGINE = Distributed('default', '$db', 'part')")
            execute("CREATE TABLE $db.second AS $db.part ENGINE = Distributed('default', '$db', 'part')")
            execute("CREATE TABLE $db.over AS $db.part ENGINE = Distributed('default', '$db', 'second')")
            execute("CREATE TABLE $db.alone (id String) ENGINE = MergeTree ORDER BY id")
            suspend fun sameRows(table: String) = spread.sameRows(db, table).map { it.table }
            spread.sameRows(db, "part").assert().contains(WarehouseTableName(db, "whole"))
            sameRows("part").assert().containsExactlyInAnyOrder("whole", "second", "over")
            sameRows("over").assert().containsExactlyInAnyOrder("second", "part", "whole")
            sameRows("alone").assert().isEmpty()

            suspend fun append(table: String, access: String) {
                val uuid = checkNotNull(spread.table(db, table)).uuid
                execute(
                    "INSERT INTO $db.wow_catalog (format, `database`, `table`, table_uuid, fingerprint, access) " +
                        "VALUES (1, '$db', '$table', '$uuid', '$table', '$access')",
                )
            }
            append("whole", "default")
            val before = spread.catalogChanges(db)
            before.keys.assert().containsExactlyInAnyOrder("whole", "part", "second", "over")
            append("whole", "policy")
            spread.catalogChanges(db).getValue("part").assert().isNotEqualTo(before.getValue("part"))

            append("part", "policy")
            execute("RENAME TABLE $db.part TO $db.renamed")
            spread.catalogRows(db, "renamed").single().table.assert().isEqualTo("part")
            spread.catalogRows(db, "whole").map { it.table }.assert().containsExactly("whole")
        }

    @Test
    fun `the catalog should list the tables and views, read their columns and the Sink's rows`(): Unit = runBlocking {
        catalog.tables(DATABASE).map { it.name }.assert().containsExactly("orders", "orders_view", STATE)
        catalog.tables(DATABASE).first().uuid.assert().hasSize(UUID_LENGTH)
        val orders = checkNotNull(catalog.table(DATABASE, "orders"))
        orders.tableEngine.assert().isEqualTo("MergeTree")
        orders.columns.assert().containsExactly(
            SourceColumn("tenant", "String"),
            SourceColumn("phone", "Nullable(String)")
        )
        catalog.table(DATABASE, "orders_mv").assert().isNull()
        catalog.table(DATABASE, "nothing").assert().isNull()

        appendRow("f-1")
        appendRow("f-1")
        val row = catalog.catalogRows(DATABASE, STATE).single { it.fingerprint == "f-1" }
        row.writer.assert().isEqualTo(container.username)
        row.context.assert().isEqualTo("shop")
        row.ownerColumn.assert().isEqualTo("owner_id")
        row.spaceColumn.assert().isEmpty()
        row.sensitive.assert().containsExactly(
            FieldSensitivity("state.phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4),
            // A level this catalog does not know is read as the highest.
            FieldSensitivity("body.card", SensitivityLevel.CONFIDENTIAL, event = "order_paid", revision = 2),
        )
        row.references.assert().containsExactly(SourceReference("state.memberId", "crm", "member"))
        row.eventRevisions.assert().isEqualTo(mapOf("order_paid" to 2))
        row.declaredPaths.assert().containsExactly("state.memberId", "state.phone")
        // A row whose Sink was told neither POLICY nor DEFAULT says nothing of an access policy; one that says, says so.
        row.access.assert().isEmpty()
        execute(
            "ALTER TABLE $DATABASE.wow_catalog UPDATE access = 'policy' WHERE fingerprint = 'f-1' SETTINGS mutations_sync = 1"
        )
        catalog.catalogRows(DATABASE, STATE).single { it.fingerprint == "f-1" }.access.assert().isEqualTo("policy")
        val changes = catalog.catalogChanges(DATABASE)
        changes.keys.assert().containsExactly(STATE)
        catalog.catalogChanges(DATABASE).assert().isEqualTo(changes)
        // A row that is not the table's last one changes the listing too.
        execute(
            "ALTER TABLE $DATABASE.wow_catalog UPDATE access = 'default' WHERE fingerprint = 'f-1' " +
                "SETTINGS mutations_sync = 1"
        )
        catalog.catalogChanges(DATABASE).assert().isNotEqualTo(changes)
        val table = checkNotNull(catalog.table(DATABASE, STATE))
        CatalogTrust.evaluate(table, listOf(row), TrustedWriters.of(mapOf(container.username to listOf("shop"))))
            .assert().isEqualTo(CatalogTrust.Verdict.Trusted(row))
        catalog.catalogRows("default", STATE).assert().isEmpty()
        catalog.catalogChanges("default").assert().isEmpty()
        catalog.toString().assert().contains("warehouse")
        // An ALTER in the same second as a look shows in the columns' fingerprint, if not in the metadata time.
        execute("CREATE TABLE $DATABASE.altered (id String) ENGINE = MergeTree ORDER BY id")
        val before = catalog.tables(DATABASE).single { it.name == "altered" }
        execute("ALTER TABLE $DATABASE.altered ADD COLUMN note String")
        val after = catalog.tables(DATABASE).single { it.name == "altered" }
        after.columns.assert().isNotEqualTo(before.columns).isNotEmpty()
        execute("DROP TABLE $DATABASE.altered")
    }

    @Test
    fun `a wow_catalog whose writer column is not the inserting account should be refused, naming it`(): Unit =
        runBlocking {
            // #7321: an account that may create a table in a configured database makes its own wow_catalog.
            listOf(
                Triple("`writer` String", "ReplacingMergeTree(written_at)", "a plain `writer` column on Replacing"),
                Triple(
                    "`writer` String MATERIALIZED 'trusted'",
                    "ReplacingMergeTree(written_at)",
                    "MATERIALIZED 'trusted'",
                ),
                Triple("`writer` String MATERIALIZED currentUser()", "MergeTree", "currentUser() on MergeTree."),
                Triple("`author` String", "ReplacingMergeTree(written_at)", "no `writer` column"),
            ).forEachIndexed { index, (writer, engine, found) ->
                val database = "forged_$index"
                execute("DROP DATABASE IF EXISTS $database")
                execute("CREATE DATABASE $database")
                execute(
                    "CREATE TABLE $database.wow_catalog (`format` UInt32, `database` String, `table` String, " +
                        "`written_at` DateTime64(3, 'UTC') DEFAULT now64(3), $writer) " +
                        "ENGINE = $engine ORDER BY (`database`, `table`)",
                )
                val refused = runCatching { catalog.catalogRows(database, STATE) }.exceptionOrNull()
                refused.assert().describedAs(writer).isInstanceOf(IllegalStateException::class.java)
                checkNotNull(refused).message.assert()
                    .contains("`$database`.wow_catalog", "`MATERIALIZED currentUser()`", found)
                execute("DROP DATABASE $database")
            }
        }

    @Test
    fun `the catalog should adopt the Wow table its trusted writer describes`() {
        appendRow("f-catalog")
        startCatalog(
            "wow.clickhouse.endpoint" to container.httpUrl,
            "wow.clickhouse.username" to container.username,
            "wow.clickhouse.password" to container.password,
            "wow.analytics.catalog.databases" to DATABASE,
            "wow.analytics.catalog.connection" to "warehouse",
            "wow.analytics.catalog.trusted-writers.${container.username}" to "shop",
            "wow.analytics.catalog.refresh-interval" to "200ms",
        ).use { node ->
            val id = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, STATE)
            eventually("the Wow table adopted") {
                node.get("/analytics-catalog/source/$id/state", Who.VIEWER).status == OK
            }
            val state = node.state(id)["state"]
            state["kind"].asString().assert().isEqualTo("WOW")
            state["enrichment"]["fingerprint"].asString().assert().isEqualTo("f-catalog")
            state["declaredPaths"].values().map { it.asString() }.assert()
                .containsExactly("state.memberId", "state.phone")
            // An analyst's table drafted from system.columns.
            val orders = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "orders")
            node.command(orders, "draft-source", """{"database":"$DATABASE","table":"orders"}""").assertOk()
            node.state(orders)["state"]["columns"].values().map { it["type"].asString() }.assert()
                .containsExactly("String", "Nullable(String)")
        }
    }

    @Test
    fun `a pre-release wow_catalog without declared_paths should not be read around it`(): Unit = runBlocking {
        val legacyDb = "legacy_catalog_it"
        execute("DROP DATABASE IF EXISTS $legacyDb")
        execute("CREATE DATABASE $legacyDb")
        execute(
            "CREATE TABLE $legacyDb.shop__order__state (id String, tenant_id String, state String) " +
                "ENGINE = ReplacingMergeTree ORDER BY (tenant_id, id)",
        )
        execute(
            "CREATE TABLE $legacyDb.wow_catalog (`format` UInt32, `database` String, `table` String, " +
                "`table_uuid` UUID, `role` LowCardinality(String), `service` String, `context` String, " +
                "`aggregate` String, `ownership` LowCardinality(String), `tenant_column` String, " +
                "`owner_column` String, `space_column` String, " +
                "`sensitive` Array(Tuple(path String, level String, mask String, event String, revision UInt32)), " +
                "`references` Array(Tuple(path String, context String, aggregate String)), " +
                "`event_revisions` Map(String, UInt32), `fingerprint` String, `columns_hash` String, " +
                "`access` LowCardinality(String), `written_at` DateTime64(3, 'UTC') DEFAULT now64(3), " +
                "`writer` String MATERIALIZED currentUser()) " +
                "ENGINE = ReplacingMergeTree(written_at) ORDER BY (`database`, `table`, fingerprint)",
        )
        val legacyCatalog = ClickHouseWarehouseCatalog(client, "warehouse", listOf(legacyDb))
        val table = checkNotNull(legacyCatalog.table(legacyDb, STATE))
        val hash = CatalogTrust.columnsHash(table.columns)
        execute(
            "INSERT INTO $legacyDb.wow_catalog (format, `database`, `table`, table_uuid, role, service, context, " +
                "aggregate, ownership, tenant_column, owner_column, space_column, sensitive, `references`, " +
                "event_revisions, fingerprint, columns_hash, access) VALUES (1, '$legacyDb', '$STATE', " +
                "'${table.uuid}', 'state', 'shop-service', 'shop', 'order', 'tenant', 'tenant_id', '', '', " +
                "[], [], {}, 'f-legacy', '$hash', 'default')",
        )
        assertThrows<Exception> { runBlocking { legacyCatalog.catalogRows(legacyDb, STATE) } }
            .message.assert().contains("declared_paths")
        execute("DROP DATABASE $legacyDb")
    }

    @Test
    fun `cached wow_catalog refreshes immediately after additive access column migration within TTL`(): Unit =
        runBlocking {
            val db = "migrated_catalog_it"
            execute("DROP DATABASE IF EXISTS $db")
            execute("CREATE DATABASE $db")
            try {
                createPreMigrationCatalog(db)
                val migratedCatalog = ClickHouseWarehouseCatalog(client, "warehouse", listOf(db))
                val table = checkNotNull(migratedCatalog.table(db, STATE))
                val hash = CatalogTrust.columnsHash(table.columns)
                execute(
                    "INSERT INTO $db.wow_catalog (format, `database`, `table`, table_uuid, role, service, context, " +
                        "aggregate, ownership, tenant_column, owner_column, space_column, sensitive, `references`, " +
                        "event_revisions, fingerprint, columns_hash, access, declared_paths, written_at) VALUES " +
                        "(1, '$db', '$STATE', '${table.uuid}', 'state', 'shop-service', 'shop', 'order', 'tenant', " +
                        "'tenant_id', '', '', [], [], {}, 'f-mig', '$hash', 'policy', ['state.owner'], " +
                        "'2026-01-01 00:00:00.000')",
                )

                // Warm the 5-minute metadata cache before the additive migration runs.
                migratedCatalog.catalogChanges(db).assert().containsKey(STATE)
                migratedCatalog.catalogRows(db, STATE).single().accessAttributes.assert().isEmpty()

                // Simulate a service upgrading and running ClickHouseCatalog additive migration + writing a new row.
                execute(
                    "ALTER TABLE $db.wow_catalog " +
                        "ADD COLUMN IF NOT EXISTS `access_attributes` " +
                        "Array(Tuple(name String, type String, multiple Bool)) DEFAULT [], " +
                        "ADD COLUMN IF NOT EXISTS `access_policy_mode` LowCardinality(String) DEFAULT '', " +
                        "ADD COLUMN IF NOT EXISTS `access_policy_digest` String DEFAULT '', " +
                        "ADD COLUMN IF NOT EXISTS `access_policy_rule` String DEFAULT ''",
                )
                execute(
                    "INSERT INTO $db.wow_catalog (format, `database`, `table`, table_uuid, role, service, context, " +
                        "aggregate, ownership, tenant_column, owner_column, space_column, sensitive, `references`, " +
                        "event_revisions, fingerprint, columns_hash, access, declared_paths, access_attributes, " +
                        "access_policy_mode, access_policy_digest, access_policy_rule, written_at) VALUES " +
                        "(1, '$db', '$STATE', '${table.uuid}', 'state', 'shop-service', 'shop', 'order', 'tenant', " +
                        "'tenant_id', '', '', [], [], {}, 'f-mig', '$hash', 'policy', ['state.owner'], " +
                        "[('owner', 'string', false), ('salesOwnerId', 'string', false)], " +
                        "'delegated', 'dig-1', '', '2026-01-01 00:01:00.000')",
                )

                // Without restarting or waiting for the 5-minute TTL, catalogChanges + catalogRows observe the new columns.
                migratedCatalog.catalogChanges(db).getValue(STATE).assert().startsWith("2026-01-01 00:01:00.000")
                val row = migratedCatalog.catalogRows(db, STATE).single()
                row.accessAttributes.map { it.name }.assert().containsExactly("owner", "salesOwnerId")
                row.accessPolicyMode.assert().isEqualTo("delegated")
                row.accessPolicyDigest.assert().isEqualTo("dig-1")
            } finally {
                execute("DROP DATABASE IF EXISTS $db")
            }
        }

    @Test
    fun `dot-prefixed internal and temporary tables are excluded from tables and table lookups`(): Unit = runBlocking {
        val dotTables = listOf(".tmp.inner_id.test", ".inner_id.test")
        try {
            dotTables.forEach { table ->
                execute("CREATE TABLE $DATABASE.`$table` (id String) ENGINE = MergeTree ORDER BY id")
            }
            catalog.tables(DATABASE).map { it.name }.assert().containsExactly("orders", "orders_view", STATE)
            dotTables.forEach { table ->
                catalog.table(DATABASE, table).assert().isNull()
            }
            val orders = checkNotNull(catalog.table(DATABASE, "orders"))
            orders.tableEngine.assert().isEqualTo("MergeTree")
        } finally {
            dotTables.forEach { table ->
                execute("DROP TABLE IF EXISTS $DATABASE.`$table`")
            }
        }
    }

    private fun createPreMigrationCatalog(db: String) {
        execute(
            "CREATE TABLE $db.$STATE (id String, tenant_id String, state String) " +
                "ENGINE = ReplacingMergeTree ORDER BY (tenant_id, id)",
        )
        execute(
            "CREATE TABLE $db.wow_catalog (`format` UInt32, `database` String, `table` String, " +
                "`table_uuid` UUID, `role` LowCardinality(String), `service` String, `context` String, " +
                "`aggregate` String, `ownership` LowCardinality(String), `tenant_column` String, " +
                "`owner_column` String, `space_column` String, " +
                "`sensitive` Array(Tuple(path String, level String, mask String, event String, revision UInt32)), " +
                "`references` Array(Tuple(path String, context String, aggregate String)), " +
                "`event_revisions` Map(String, UInt32), `fingerprint` String, `columns_hash` String, " +
                "`access` LowCardinality(String), `declared_paths` Array(String), " +
                "`written_at` DateTime64(3, 'UTC') DEFAULT now64(3), " +
                "`writer` String MATERIALIZED currentUser()) " +
                "ENGINE = ReplacingMergeTree(written_at) ORDER BY (`database`, `table`, fingerprint)",
        )
    }

    private companion object {
        const val DATABASE = "wow_catalog_it"
        const val STATE = "shop__order__state"
        const val UUID_LENGTH = 36
        const val OK = 200
    }
}
