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
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.test.answeringCommandClient
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.time.Duration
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
                "`columns` Array(Tuple(name String, type String)), " +
                "`access` LowCardinality(String), `declared_paths` Array(String), " +
                "`access_attributes` Array(Tuple(name String, type String, multiple Bool)), " +
                "`access_policy_mode` LowCardinality(String), `access_policy_digest` String, " +
                "`access_policy_rule` String, `path_types` String, " +
                "`written_at` DateTime64(3, 'UTC') DEFAULT now64(3), `writer` String MATERIALIZED currentUser()) " +
                "ENGINE = ReplacingMergeTree(written_at) ORDER BY (`database`, `table`, fingerprint, writer)",
        )
    }

    @AfterAll
    fun close() {
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private suspend fun ClickHouseWarehouseCatalog.okSnapshot(database: String) =
        watchSnapshot().getValue(database).also { it.failure.assert().isNull() }

    /** Appends the Sink's row of `shop__order__state`, with the table's own uuid, column hash, and column list. */
    private fun appendRow(fingerprint: String) {
        val table = checkNotNull(runBlocking { catalog.table(DATABASE, STATE) })
        val hash = CatalogTrust.columnsHash(table.columns)
        val cols = table.columns.joinToString(", ", "[", "]") { "('${it.name}', '${it.type}')" }
        execute(
            "INSERT INTO $DATABASE.wow_catalog (format, `database`, `table`, table_uuid, role, service, context, aggregate, " +
                "ownership, tenant_column, owner_column, space_column, sensitive, `references`, event_revisions, " +
                "fingerprint, columns_hash, `columns`, declared_paths) VALUES (1, '$DATABASE', '$STATE', '${table.uuid}', 'state', 'shop-service', " +
                "'shop', 'order', 'owner', 'tenant_id', 'owner_id', '', " +
                "[('state.phone', 'display', '{\"keepPrefix\":3,\"keepSuffix\":4}', '', 0), " +
                "('body.card', 'SECRET', '', 'order_paid', 2)], [('state.memberId', 'crm', 'member')], " +
                "{'order_paid': 2}, '$fingerprint', '$hash', $cols, ['state.memberId', 'state.phone'])",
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
            val before = spread.okSnapshot(db).changes
            before.keys.assert().containsExactlyInAnyOrder("whole", "part", "second", "over")
            append("whole", "policy")
            spread.okSnapshot(db).changes.getValue("part").assert().isNotEqualTo(before.getValue("part"))

            append("part", "policy")
            execute("RENAME TABLE $db.part TO $db.renamed")
            val renamed = checkNotNull(spread.table(db, "renamed"))
            spread.catalogRows(db, "renamed").single().table.assert().isEqualTo("part")
            spread.catalogRows(db, "renamed", renamed.uuid).single().table.assert().isEqualTo("part")
            spread.catalogRows(db, "whole").map { it.table }.assert().containsExactly("whole")
        }

    @Test
    fun `watchSnapshot batches multi-database metadata, detects same-second ALTERs, and propagates Distributed changes`(): Unit =
        runBlocking {
            val dbA = "watch_snap_a"
            val dbB = "watch_snap_b"
            execute("DROP DATABASE IF EXISTS $dbA")
            execute("DROP DATABASE IF EXISTS $dbB")
            execute("CREATE DATABASE $dbA")
            execute("CREATE DATABASE $dbB")
            try {
                execute("CREATE TABLE $dbA.wow_catalog AS $DATABASE.wow_catalog")
                execute("CREATE TABLE $dbA.part (id String) ENGINE = MergeTree ORDER BY id")
                execute("CREATE TABLE $dbA.whole AS $dbA.part ENGINE = Distributed('default', '$dbA', 'part')")
                execute(
                    "CREATE MATERIALIZED VIEW $dbA.part_mv TO $dbA.part AS SELECT id FROM $dbA.part",
                )
                execute("CREATE TABLE $dbB.remote AS $dbA.part ENGINE = Distributed('default', '$dbA', 'part')")
                execute("CREATE TABLE $dbB.plain (id String) ENGINE = MergeTree ORDER BY id")

                val multi = ClickHouseWarehouseCatalog(client, "warehouse", listOf(dbA, dbB))
                val initial = multi.watchSnapshot()
                initial.getValue(dbA).failure.assert().isNull()
                initial.getValue(dbB).failure.assert().isNull()
                initial.getValue(dbA).tables.map { it.name }.assert().containsExactly("part", "whole")
                initial.getValue(dbB).tables.map { it.name }.assert().containsExactly("plain", "remote")

                val wholeUuid = checkNotNull(multi.table(dbA, "whole")).uuid
                execute(
                    "INSERT INTO $dbA.wow_catalog (format, `database`, `table`, table_uuid, fingerprint, access) " +
                        "VALUES (1, '$dbA', 'whole', '$wholeUuid', 'whole', 'policy')",
                )
                val afterCatalog = multi.watchSnapshot()
                afterCatalog.getValue(dbA).failure.assert().isNull()
                afterCatalog.getValue(dbB).failure.assert().isNull()
                afterCatalog.getValue(dbA).changes.keys.assert().containsExactlyInAnyOrder("whole", "part")
                afterCatalog.getValue(dbB).changes.keys.assert().containsExactly("remote")

                val beforeColumns = afterCatalog.getValue(dbB).tables.single { it.name == "plain" }.columns
                execute("ALTER TABLE $dbB.plain ADD COLUMN note String DEFAULT ''")
                val afterAlter = multi.okSnapshot(dbB).tables.single { it.name == "plain" }.columns
                afterAlter.assert().isNotEqualTo(beforeColumns)

                // UUID-only wow_catalog claim (different table name, same table_uuid) attaches uuid=... to the live
                // table's change token for both an analyst table (no own row) and a default-access Wow table.
                val partUuid = checkNotNull(multi.table(dbA, "part")).uuid
                execute(
                    "INSERT INTO $dbA.wow_catalog (format, `database`, `table`, table_uuid, fingerprint, access) " +
                        "VALUES (1, '$dbA', 'part_former_name', '$partUuid', 'fp-uuid-claim', 'policy')",
                )
                val afterUuidClaim = multi.watchSnapshot().getValue(dbA)
                afterUuidClaim.failure.assert().isNull()
                afterUuidClaim.changes["part"].assert().isNotNull()
                afterUuidClaim.changes.getValue("part").assert().contains("uuid=")

                // Even when a table also has its own default-access row, a UUID-only claim under another name keeps uuid=.
                execute(
                    "INSERT INTO $dbA.wow_catalog (format, `database`, `table`, table_uuid, fingerprint, access) " +
                        "VALUES (1, '$dbA', 'part', '$partUuid', 'fp-part-own', 'default')",
                )
                val afterOwnAndUuid = multi.watchSnapshot().getValue(dbA)
                afterOwnAndUuid.failure.assert().isNull()
                afterOwnAndUuid.changes.getValue("part").assert().contains("|uuid=")
            } finally {
                execute("DROP DATABASE IF EXISTS $dbA")
                execute("DROP DATABASE IF EXISTS $dbB")
            }
        }

    @Test
    fun `watchSnapshot clears columns fingerprint when a column name contains a newline`(): Unit = runBlocking {
        val db = "watch_snap_weird_col"
        execute("DROP DATABASE IF EXISTS $db")
        execute("CREATE DATABASE $db")
        try {
            execute("CREATE TABLE $db.weird_col (`a String\nb` Int8) ENGINE = MergeTree ORDER BY tuple()")
            val single = ClickHouseWarehouseCatalog(client, "warehouse", listOf(db))
            val weirdInfo = single.okSnapshot(db).tables.single { it.name == "weird_col" }
            weirdInfo.columns.assert().isEmpty()
        } finally {
            execute("DROP DATABASE IF EXISTS $db")
        }
    }

    @Test
    fun `the catalog should list the tables and views, read their columns and the Sink's rows`(): Unit = runBlocking {
        val listedTables = catalog.okSnapshot(DATABASE).tables
        listedTables.map { it.name }.assert().containsExactly("orders", "orders_view", STATE)
        listedTables.first().uuid.assert().hasSize(UUID_LENGTH)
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
        val changes = catalog.okSnapshot(DATABASE).changes
        changes.keys.assert().containsExactly(STATE)
        catalog.okSnapshot(DATABASE).changes.assert().isEqualTo(changes)
        // A row that is not the table's last one changes the listing too.
        execute(
            "ALTER TABLE $DATABASE.wow_catalog UPDATE access = 'default' WHERE fingerprint = 'f-1' " +
                "SETTINGS mutations_sync = 1"
        )
        catalog.okSnapshot(DATABASE).changes.assert().isNotEqualTo(changes)
        val table = checkNotNull(catalog.table(DATABASE, STATE))
        CatalogTrust.evaluate(table, listOf(row), TrustedWriters.of(mapOf(container.username to listOf("shop"))))
            .assert().isEqualTo(CatalogTrust.Verdict.Trusted(row))
        catalog.catalogRows("default", STATE).assert().isEmpty()
        ClickHouseWarehouseCatalog(client, "warehouse", listOf("default"))
            .okSnapshot("default").changes.assert().isEmpty()
        catalog.toString().assert().contains("warehouse")
        // An ALTER in the same second as a look shows in the columns' fingerprint, if not in the metadata time.
        execute("CREATE TABLE $DATABASE.altered (id String) ENGINE = MergeTree ORDER BY id")
        val before = catalog.okSnapshot(DATABASE).tables.single { it.name == "altered" }
        execute("ALTER TABLE $DATABASE.altered ADD COLUMN note String")
        val after = catalog.okSnapshot(DATABASE).tables.single { it.name == "altered" }
        after.columns.assert().isNotEqualTo(before.columns).isNotEmpty()
        execute("DROP TABLE $DATABASE.altered")
    }

    @Test
    fun `the digests ClickHouse lists should be the catalog's own, so a restart syncs only what changed`(): Unit =
        runBlocking {
            val db = "held_sources"
            execute("DROP DATABASE IF EXISTS $db")
            execute("CREATE DATABASE $db")
            execute("CREATE TABLE $db.wow_catalog AS $DATABASE.wow_catalog")
            execute(
                "CREATE TABLE $db.orders (id String, `net amount` Nullable(Decimal(18, 2)), " +
                    "line Tuple(sku String, count UInt8)) ENGINE = ReplacingMergeTree ORDER BY id",
            )
            val watched = ClickHouseWarehouseCatalog(client, "warehouse", listOf(db))
            val table = checkNotNull(watched.table(db, "orders"))
            fun append(fingerprint: String) = execute(
                "INSERT INTO $db.wow_catalog (format, `database`, `table`, table_uuid, context, fingerprint, access) " +
                    "VALUES (1, '$db', 'orders', '${table.uuid}', 'shop', '$fingerprint', 'default')",
            )
            val held = HeldCatalogSource(
                table = "orders",
                tableUuid = table.uuid,
                tableEngine = table.tableEngine,
                readState = table.readMode.name,
                columnsHash = CatalogTrust.columnsHash(table.columns),
                kind = SourceKind.WOW,
                enrichment = WowEnrichment(
                    service = "shop-service",
                    context = "shop",
                    aggregate = "order",
                    role = "state",
                    ownership = "tenant",
                    fingerprint = "fp-1",
                    writer = container.username,
                    writtenAt = "",
                    access = "default",
                ),
            )
            val commands = answeringCommandClient { call ->
                val tenantId = call.caller!!.tenantId
                call.committed(ref = AnalyticsCatalogContract.Source.ref(tenantId, call.request.aggregateId!!))
            }
            val sources = object : CatalogSources {
                override suspend fun present(connection: String, database: String): Set<String> = setOf("orders")

                override suspend fun held(connection: String, database: String): Map<String, HeldCatalogSource?> =
                    mapOf("orders" to held)
            }
            suspend fun syncedAtStart(): Int = CatalogWatcher(
                watched,
                { commands },
                Duration.ofSeconds(1),
                sources,
                testCatalogServerLaunch,
                trustedWriters = TrustedWriters.of(mapOf(container.username to listOf("shop"))),
            ).look()

            append("fp-1")
            watched.okSnapshot(db).tables.single().columns.assert().isEqualTo(held.columnsHash)
            syncedAtStart().assert().isEqualTo(0)
            // The Sink refreshes its row: the time it was written is another, what it says is not.
            append("fp-1")
            syncedAtStart().assert().isEqualTo(0)
            // Another release's row beside it, or other columns, and the source has to be synced.
            append("fp-2")
            syncedAtStart().assert().isEqualTo(1)
            execute("ALTER TABLE $db.wow_catalog DELETE WHERE fingerprint = 'fp-2' SETTINGS mutations_sync = 1")
            syncedAtStart().assert().isEqualTo(0)
            execute("ALTER TABLE $db.orders ADD COLUMN note String")
            syncedAtStart().assert().isEqualTo(1)
            execute("DROP DATABASE $db")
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

    @Suppress("LongParameterList")
    private fun insertTrustRow(
        db: String,
        tbl: String,
        uuid: String,
        fingerprint: String,
        cols: List<SourceColumn>,
        sensitiveSql: String,
        access: String,
        writtenAt: String,
        policyRule: String = "",
    ) {
        val colsSql = cols.joinToString(", ", "[", "]") { "('${it.name}', '${it.type}')" }
        val mode = if (policyRule.isNotEmpty()) "declarative" else ""
        val digest = if (policyRule.isNotEmpty()) "digest-r2" else ""
        val attrs = if (policyRule.isNotEmpty()) "[('dept', 'string', false)]" else "[]"
        execute(
            "INSERT INTO $db.wow_catalog (format, `database`, `table`, table_uuid, role, service, context, " +
                "aggregate, ownership, tenant_column, owner_column, space_column, sensitive, `references`, " +
                "event_revisions, fingerprint, columns_hash, `columns`, access, declared_paths, " +
                "access_attributes, access_policy_mode, access_policy_digest, access_policy_rule, written_at) " +
                "VALUES (1, '$db', '$tbl', '$uuid', 'state', 'shop-service', 'shop', 'trust_order', 'owner', " +
                "'tenant_id', 'owner_id', '', $sensitiveSql, [], {}, '$fingerprint', " +
                "'${CatalogTrust.columnsHash(cols)}', $colsSql, '$access', ['state.phone'], " +
                "$attrs, '$mode', '$digest', '$policyRule', '$writtenAt')",
        )
    }

    @Test
    @Suppress("LongMethod")
    fun `removed columns, operator-added columns, rollback, and stale release writes should follow column-list trust and monotonic access rules`() {
        val db = "wow_catalog_trust_it"
        val tbl = "shop__trust_order__state"
        execute("DROP DATABASE IF EXISTS $db")
        execute("CREATE DATABASE $db")
        try {
            execute("CREATE TABLE $db.wow_catalog AS $DATABASE.wow_catalog")
            execute(
                "CREATE TABLE $db.$tbl (" +
                    "id String, tenant_id String, owner_id String, state String, " +
                    "note Nullable(String), phone String, access String, access_dept Nullable(String)" +
                    ") ENGINE = ReplacingMergeTree ORDER BY (tenant_id, id)",
            )
            val trustCatalog = ClickHouseWarehouseCatalog(client, "warehouse", listOf(db))
            val uuid = checkNotNull(runBlocking { trustCatalog.table(db, tbl) }).uuid
            val base = listOf(
                SourceColumn("id", "String"),
                SourceColumn("tenant_id", "String"),
                SourceColumn("owner_id", "String"),
                SourceColumn("state", "String"),
                SourceColumn("access", "String"),
                SourceColumn("access_dept", "Nullable(String)"),
            )
            val r1Cols = base + listOf(SourceColumn("note", "Nullable(String)"), SourceColumn("phone", "String"))
            val r2Cols = base + listOf(SourceColumn("phone", "String"), SourceColumn("card", "String"))
            val r2Sensitive = "[('phone', 'display', '{\"keepPrefix\":3,\"keepSuffix\":4}', '', 0), " +
                "('card', 'confidential', '', '', 0)]"

            insertTrustRow(db, tbl, uuid, "fp-r1", r1Cols, "[]", "default", "2026-10-19 10:00:00.000")
            startCatalog(
                "wow.clickhouse.endpoint" to container.httpUrl,
                "wow.clickhouse.username" to container.username,
                "wow.clickhouse.password" to container.password,
                "wow.analytics.catalog.databases" to db,
                "wow.analytics.catalog.connection" to "warehouse",
                "wow.analytics.catalog.trusted-writers.${container.username}" to "shop",
                "wow.analytics.catalog.refresh-interval" to "200ms",
            ).use { node ->
                val id = AnalyticsCatalogContext.sourceIdOf("warehouse", db, tbl)
                eventually("R1 adopted") {
                    node.get("/analytics-catalog/source/$id/state", Who.VIEWER).status == OK &&
                        node.state(id)["state"]["enrichment"]["fingerprint"].asString() == "fp-r1"
                }

                // Release 2 removes `note`, adds sensitive `card`, marks `phone`, and operator adds `extra_col`.
                execute("ALTER TABLE $db.$tbl ADD COLUMN card String, ADD COLUMN extra_col UInt64")
                insertTrustRow(db, tbl, uuid, "fp-r2", r2Cols, r2Sensitive, "policy", "2026-10-19 10:05:00.000", """{"op":"eq"}""")
                eventually("R2 adopted despite retained note and operator extra_col, with live R1 conflict") {
                    node.state(id)["state"]["enrichment"]["fingerprint"].asString() == "fp-r2" &&
                        node.state(id)["state"]["governedBy"].values().isNotEmpty()
                }
                val r2State = node.state(id)["state"]
                r2State["describedColumns"].values().map { it["name"].asString() }.assert()
                    .contains("phone", "card")
                    .doesNotContain("note", "extra_col")
                r2State["sensitivity"].values().map { it["path"].asString() }.assert().contains("phone", "card")

                // Stale Release 1 node refreshes at 10:10 -> R2 stays adopted and conflict stays active.
                insertTrustRow(db, tbl, uuid, "fp-r1", r1Cols, "[]", "default", "2026-10-19 10:10:00.000")
                // Running R2 refreshes at 11:00 (> 45m after R1's last write): R1 aged out, conflict clears!
                insertTrustRow(db, tbl, uuid, "fp-r2", r2Cols, r2Sensitive, "policy", "2026-10-19 11:00:00.000", """{"op":"eq"}""")
                eventually("R2 refresh after R1 ages out clears conflict") {
                    node.state(id)["state"]["enrichment"]["fingerprint"].asString() == "fp-r2" &&
                        node.state(id)["state"]["governedBy"].values().isEmpty()
                }

                // Same-rule rollback to R1-like schema (without `card`) adopts cleanly while keeping `card` protected.
                val phoneMark = "[('phone', 'display', '{\"keepPrefix\":3,\"keepSuffix\":4}', '', 0)]"
                insertTrustRow(db, tbl, uuid, "fp-r1-same-rule", r1Cols, phoneMark, "policy", "2026-10-19 11:05:00.000", """{"op":"eq"}""")
                eventually("same-rule rollback adopted") {
                    node.state(id)["state"]["enrichment"]["fingerprint"].asString() == "fp-r1-same-rule"
                }
                val rolledBack = node.state(id)["state"]
                rolledBack["describedColumns"].values().map { it["name"].asString() }.assert()
                    .contains("note", "phone")
                    .doesNotContain("card", "extra_col")
                rolledBack["pending"].values().map { it.asString() }.assert().contains("card")

                // Completed rollback back to superseded fp-r1 (different rule) adopts cleanly once newer rows age out (> 45m).
                insertTrustRow(db, tbl, uuid, "fp-r1", r1Cols, "[]", "default", "2026-10-19 12:00:00.000")
                eventually("completed rollback to superseded fp-r1 adopts cleanly") {
                    node.state(id)["state"]["enrichment"]["fingerprint"].asString() == "fp-r1" &&
                        node.state(id)["state"]["governedBy"].values().isEmpty()
                }
            }
        } finally {
            execute("DROP DATABASE IF EXISTS $db")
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
                "`columns` Array(Tuple(name String, type String)), " +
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
    fun `a pre-release wow_catalog without the access columns should be refused, naming one`(): Unit =
        runBlocking {
            val db = "legacy_access_catalog_it"
            execute("DROP DATABASE IF EXISTS $db")
            execute("CREATE DATABASE $db")
            try {
                createPreMigrationCatalog(db)
                val legacyCatalog = ClickHouseWarehouseCatalog(client, "warehouse", listOf(db))
                val table = checkNotNull(legacyCatalog.table(db, STATE))
                val hash = CatalogTrust.columnsHash(table.columns)
                execute(
                    "INSERT INTO $db.wow_catalog (format, `database`, `table`, table_uuid, role, service, context, " +
                        "aggregate, ownership, tenant_column, owner_column, space_column, sensitive, `references`, " +
                        "event_revisions, fingerprint, columns_hash, access, declared_paths, written_at) VALUES " +
                        "(1, '$db', '$STATE', '${table.uuid}', 'state', 'shop-service', 'shop', 'order', 'tenant', " +
                        "'tenant_id', '', '', [], [], {}, 'f-legacy', '$hash', 'policy', ['state.owner'], " +
                        "'2026-01-01 00:00:00.000')",
                )

                assertThrows<Exception> { runBlocking { legacyCatalog.catalogRows(db, STATE) } }
                    .message.assert().contains("access_attributes")
            } finally {
                execute("DROP DATABASE IF EXISTS $db")
            }
        }

    @Test
    fun `dot-prefixed internal and temporary tables are excluded from watchSnapshot and table lookups`(): Unit =
        runBlocking {
            val dotTables = listOf(".tmp.inner_id.test", ".inner_id.test")
            try {
                dotTables.forEach { table ->
                    execute("CREATE TABLE $DATABASE.`$table` (id String) ENGINE = MergeTree ORDER BY id")
                }
                catalog.okSnapshot(DATABASE).tables.map { it.name }.assert()
                    .containsExactly("orders", "orders_view", STATE)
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
                "`columns` Array(Tuple(name String, type String)), " +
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
