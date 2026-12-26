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
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

/** What the catalog reads of a `wow_catalog` that several accounts write, on a server that may create accounts. */
@OptIn(InternalWowApi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseCatalogWritersIntegrationTest {
    private val container =
        WowContainers.newClickHouse().withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1").also { it.start() }
    private val client = clientOf(container.username, container.password)

    private fun clientOf(user: String, password: String, vararg settings: Pair<String, String>): Client =
        Client.Builder().addEndpoint(container.httpUrl).setUsername(user).setPassword(password)
            .apply { settings.forEach { (name, value) -> serverSetting(name, value) } }.build()

    private fun execute(sql: String, by: Client = client) {
        by.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private suspend fun ClickHouseWarehouseCatalog.okSnapshot(database: String) =
        watchSnapshot().getValue(database).also { it.failure.assert().isNull() }

    init {
        execute("CREATE DATABASE $DB")
        execute("CREATE TABLE $DB.$TABLE (id String) ENGINE = MergeTree ORDER BY id")
    }

    private fun rowOf(uuid: String, fingerprint: String, access: String, second: Int) =
        "INSERT INTO $DB.wow_catalog (format, `database`, `table`, table_uuid, fingerprint, access, written_at) " +
            "VALUES (1, '$DB', '$TABLE', '$uuid', '$fingerprint', '$access', '2026-12-01 10:00:0$second')"

    @AfterAll
    fun close() {
        client.close()
        container.stop()
    }

    private fun createCatalog(key: String) {
        execute("DROP TABLE IF EXISTS $DB.wow_catalog SYNC")
        execute(
            "CREATE TABLE $DB.wow_catalog (`format` UInt32, `database` String, `table` String, `table_uuid` UUID, " +
                "`role` LowCardinality(String), `service` String, `context` String, `aggregate` String, " +
                "`ownership` LowCardinality(String), `tenant_column` String, `owner_column` String, " +
                "`space_column` String, " +
                "`sensitive` Array(Tuple(path String, level String, mask String, event String, revision UInt32)), " +
                "`references` Array(Tuple(path String, context String, aggregate String)), " +
                "`event_revisions` Map(String, UInt32), `fingerprint` String, `columns_hash` String, " +
                "`columns` Array(Tuple(name String, type String)), " +
                "`access` LowCardinality(String), `declared_paths` Array(String), " +
                "`access_attributes` Array(Tuple(name String, type String, multiple Bool)), " +
                "`access_policy_mode` LowCardinality(String), `access_policy_digest` String, " +
                "`access_policy_rule` String, `path_types` String, " +
                "`written_at` DateTime64(3, 'UTC') DEFAULT now64(3), `writer` String MATERIALIZED currentUser()) " +
                "ENGINE = ReplacingMergeTree(written_at) ORDER BY ($key)",
        )
    }

    @Test
    fun `each account's last row of a content should be read, whatever the table's sorting key`(): Unit = runBlocking {
        execute("CREATE USER $OTHER IDENTIFIED BY '$OTHER'")
        val other = clientOf(OTHER, OTHER)
        val catalog = ClickHouseWarehouseCatalog(client, "warehouse", listOf(DB))
        val uuid = checkNotNull(catalog.table(DB, TABLE)).uuid
        fun row(access: String, second: Int) = rowOf(uuid, "f", access, second)
        suspend fun read() = catalog.catalogRows(DB, TABLE).associate { it.writer to it.access }
        for (key in listOf("`database`, `table`, fingerprint", "`database`, `table`, fingerprint, writer")) {
            createCatalog(key)
            // Not merged yet, the parts hold every row: what a merge of the first key drops is gone for good.
            execute("SYSTEM STOP MERGES $DB.wow_catalog")
            execute("GRANT INSERT ON $DB.wow_catalog TO $OTHER")
            execute(row("default", 1))
            execute(row("policy", 2))
            read().assert().describedAs(key).isEqualTo(mapOf(container.username to "policy"))
            val changes = catalog.okSnapshot(DB).changes
            catalog.okSnapshot(DB).changes.assert().isEqualTo(changes)
            execute(row("default", 3), by = other)
            read().assert().describedAs(key)
                .isEqualTo(mapOf(container.username to "policy", OTHER to "default"))
            catalog.okSnapshot(DB).changes.assert().describedAs(key).isNotEqualTo(changes)
            // Of two rows one account wrote at once, the one that asks for more.
            execute(row("policy", 4), by = other)
            execute(row("default", 4), by = other)
            read().assert().describedAs(key).isEqualTo(mapOf(container.username to "policy", OTHER to "policy"))
        }
        execute("SYSTEM START MERGES $DB.wow_catalog")
        execute("OPTIMIZE TABLE $DB.wow_catalog FINAL")
        read().keys.assert().containsExactlyInAnyOrder(container.username, OTHER)
        other.close()
    }

    @Test
    fun `a profile that cuts a read short or answers it from a cache should hide no row`(): Unit = runBlocking {
        createCatalog("`database`, `table`, fingerprint, writer")
        execute("SYSTEM STOP MERGES $DB.wow_catalog")
        val uuid = checkNotNull(ClickHouseWarehouseCatalog(client, "warehouse", listOf(DB)).table(DB, TABLE)).uuid
        execute(rowOf(uuid, "f-1", "default", 1))
        clientOf(container.username, container.password, "use_query_cache" to "1").use { caching ->
            val catalog = ClickHouseWarehouseCatalog(caching, "warehouse", listOf(DB))
            val before = catalog.okSnapshot(DB).changes
            execute(rowOf(uuid, "f-2", "policy", 2))
            catalog.okSnapshot(DB).changes.assert().isNotEqualTo(before)
            catalog.catalogRows(DB, TABLE).map { it.access }.assert().containsExactlyInAnyOrder("default", "policy")
        }
        val cut = arrayOf("max_rows_to_read" to "1", "read_overflow_mode" to "break", "max_threads" to "1")
        clientOf(container.username, container.password, *cut).use { cutting ->
            val catalog = ClickHouseWarehouseCatalog(cutting, "warehouse", listOf(DB))
            assertThrows<Exception> { runBlocking { catalog.catalogRows(DB, TABLE) } }
                .message.assert().contains("max_rows_to_read")
        }
        // On the former key, where FINAL would answer one of the two accounts' rows.
        createCatalog("`database`, `table`, fingerprint")
        execute("SYSTEM STOP MERGES $DB.wow_catalog")
        execute("CREATE USER profiled IDENTIFIED BY 'profiled'")
        execute("GRANT INSERT ON $DB.wow_catalog TO profiled")
        execute(rowOf(uuid, "f", "policy", 1))
        clientOf("profiled", "profiled").use { execute(rowOf(uuid, "f", "default", 2), by = it) }
        execute(
            "INSERT INTO $DB.wow_catalog (format, `database`, `table`, table_uuid, fingerprint, access, sensitive) VALUES " +
                "(1, '$DB', '$TABLE', '$uuid', 'marked', 'default', [('state.phone', 'display', '', '', 0)])",
        )
        mapOf(
            "final" to "1",
            "limit" to "1",
            "offset" to "1",
            "additional_table_filters" to "{'$DB.wow_catalog': 'access != ''policy'''}",
            "additional_result_filter" to "access != 'policy'",
            "output_format_json_named_tuples_as_objects" to "0",
        ).forEach { (name, value) ->
            clientOf(container.username, container.password, name to value).use { profiled ->
                val read = ClickHouseWarehouseCatalog(profiled, "warehouse", listOf(DB)).catalogRows(DB, TABLE)
                read.map { it.access }.assert().describedAs(name)
                    .containsExactlyInAnyOrder("policy", "default", "default")
                read.flatMap { it.sensitive }.single().path.assert().describedAs(name).isEqualTo("state.phone")
            }
        }
        // Every mode the server knows is sent.
        val modes = client.queryAll("SELECT name FROM system.settings WHERE name LIKE '%overflow_mode%'")
            .map { it.getString("name") }
        ClickHouseCatalogProtocol.READ_SETTINGS.keys.assert().containsAll(modes)
    }

    private fun insertCatalogRow(
        uuid: String,
        fingerprint: String,
        access: String,
        second: Int,
        pathTypes: String = "",
        sensitive: String = "[]",
        by: Client = client,
    ) {
        execute(
            "INSERT INTO $DB.wow_catalog (format, `database`, `table`, table_uuid, context, aggregate, `columns`, " +
                "sensitive, fingerprint, access, path_types, written_at) VALUES " +
                "(1, '$DB', '$TABLE', '$uuid', 'shop', 'order', [('id', 'String')], $sensitive, '$fingerprint', " +
                "'$access', '$pathTypes', '2026-12-01 10:00:0$second')",
            by = by,
        )
    }

    @Test
    fun `malformed path_types and sensitive mask rows are refused per-row without blocking sibling policy claims`(): Unit =
        runBlocking {
            createCatalog("`database`, `table`, fingerprint, writer")
            execute("CREATE USER IF NOT EXISTS rogue_pt IDENTIFIED BY 'rogue_pt'")
            execute("GRANT INSERT ON $DB.wow_catalog TO rogue_pt")
            val catalog = ClickHouseWarehouseCatalog(client, "warehouse", listOf(DB))
            val table = checkNotNull(catalog.table(DB, TABLE))

            // Rolling-upgrade empty path_types syncs cleanly with empty pathTypes.
            insertCatalogRow(table.uuid, "fp-empty", "default", second = 1)
            val clean = catalog.catalogRows(DB, TABLE)
            clean.single().pathTypes.assert().isEmpty()
            clean.single().parseProblems.assert().isEmpty()

            // Untrusted writer inserts malformed path_types & mask rows carrying policy claims: catalogRows still
            // returns every row so governedBy policy claims are not blocked.
            clientOf("rogue_pt", "rogue_pt").use { rogue ->
                insertCatalogRow(
                    table.uuid,
                    "fp-rogue-bad",
                    "policy",
                    second = 2,
                    pathTypes = "{corrupt-secret-token",
                    by = rogue,
                )
                insertCatalogRow(
                    table.uuid,
                    "fp-rogue-bad-mask",
                    "policy",
                    second = 4,
                    sensitive = "[('state.phone', 'display', '{corrupt-mask-secret', '', 0)]",
                    by = rogue,
                )
            }
            // Trusted writer inserting malformed path_types or sensitive mask becomes a RefusedRow.
            insertCatalogRow(table.uuid, "fp-trusted-bad", "default", second = 3, pathTypes = "{trusted-secret-token")
            insertCatalogRow(
                table.uuid,
                "fp-trusted-bad-mask",
                "default",
                second = 5,
                sensitive = "[('state.ssn', 'confidential', '{trusted-mask-secret', '', 0)]",
            )
            val rows = catalog.catalogRows(DB, TABLE)
            rows.size.assert().isEqualTo(5)
            val writers = TrustedWriters.of(mapOf(container.username to listOf("shop")))
            val verdict = CatalogTrust.evaluate(table, rows, writers) as CatalogTrust.Verdict.Trusted
            verdict.row.fingerprint.assert().isEqualTo("fp-empty")
            val refusedByFp = verdict.refusedTrusted.associateBy { it.row.fingerprint }
            refusedByFp.keys.assert().containsExactlyInAnyOrder("fp-trusted-bad", "fp-trusted-bad-mask")
            refusedByFp.getValue("fp-trusted-bad").reason.assert()
                .contains(DB, TABLE, container.username, "path_types")
                .doesNotContain("trusted-secret-token")
            refusedByFp.getValue("fp-trusted-bad-mask").reason.assert()
                .contains(DB, TABLE, container.username, "sensitive", "mask")
                .doesNotContain("trusted-mask-secret")
            CatalogTrust.governedBy(DB, TABLE, table.uuid, rows).single().assert()
                .contains("rogue_pt", "access policy")
        }

    @Test
    fun `untrusted row with 50k+ event_revisions map key does not abort catalogRows or hide policy claims`(): Unit =
        runBlocking {
            createCatalog("`database`, `table`, fingerprint, writer")
            execute("CREATE USER IF NOT EXISTS rogue_huge IDENTIFIED BY 'rogue_huge'")
            execute("GRANT INSERT ON $DB.wow_catalog TO rogue_huge")
            val catalog = ClickHouseWarehouseCatalog(client, "warehouse", listOf(DB))
            val table = checkNotNull(catalog.table(DB, TABLE))
            insertCatalogRow(table.uuid, "fp-valid", "default", second = 1)
            clientOf("rogue_huge", "rogue_huge").use { rogue ->
                execute(
                    "INSERT INTO $DB.wow_catalog (format, `database`, `table`, table_uuid, context, aggregate, `columns`, " +
                        "event_revisions, fingerprint, access, written_at) VALUES " +
                        "(1, '$DB', '$TABLE', '${table.uuid}', 'shop', 'order', [('id', 'String')], " +
                        "map(repeat('e', 50001), toUInt32(1)), 'fp-rogue-huge-key', 'policy', '2026-12-01 10:00:06')",
                    by = rogue,
                )
            }
            val rows = catalog.catalogRows(DB, TABLE)
            rows.size.assert().isEqualTo(2)
            rows.first { it.fingerprint == "fp-rogue-huge-key" }.eventRevisions.assert()
                .isEqualTo(mapOf("e".repeat(50_001) to 1))
            val writers = TrustedWriters.of(mapOf(container.username to listOf("shop")))
            val verdict = CatalogTrust.evaluate(table, rows, writers) as CatalogTrust.Verdict.Trusted
            verdict.row.fingerprint.assert().isEqualTo("fp-valid")
            CatalogTrust.governedBy(DB, TABLE, table.uuid, rows).single().assert()
                .contains("rogue_huge", "access policy")
        }

    private companion object {
        const val DB = "by_writer"
        const val TABLE = "shop__order__state"
        const val OTHER = "other_account"
    }
}
